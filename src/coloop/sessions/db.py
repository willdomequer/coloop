"""SQLite connection + ordered schema migrations (WAL, foreign keys, FTS5)."""
from __future__ import annotations

import sqlite3
from datetime import UTC, datetime
from pathlib import Path

from coloop.paths import coloop_home

# Each entry is applied once, in order; the index (1-based) is the schema version.
MIGRATIONS: list[str] = [
    """
    CREATE TABLE sessions(
      id TEXT PRIMARY KEY,
      agent_id TEXT NOT NULL DEFAULT 'main',
      key TEXT NOT NULL DEFAULT 'cli',
      kind TEXT NOT NULL DEFAULT 'main',
      workspace TEXT,
      title TEXT,
      model_override TEXT,
      created_at TEXT NOT NULL,
      updated_at TEXT NOT NULL,
      archived_at TEXT
    );
    CREATE INDEX idx_sessions_updated ON sessions(updated_at DESC);
    CREATE INDEX idx_sessions_key ON sessions(agent_id, key);

    CREATE TABLE messages(
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
      seq INTEGER NOT NULL,
      role TEXT NOT NULL,
      content_json TEXT NOT NULL,
      tool_call_id TEXT,
      name TEXT,
      origin TEXT NOT NULL DEFAULT 'owner',
      run_id TEXT,
      created_at TEXT NOT NULL,
      UNIQUE(session_id, seq)
    );

    CREATE TABLE runs(
      id TEXT PRIMARY KEY,
      session_id TEXT REFERENCES sessions(id) ON DELETE CASCADE,
      status TEXT NOT NULL,
      model TEXT,
      prompt_hash TEXT,
      input_tokens INTEGER DEFAULT 0,
      output_tokens INTEGER DEFAULT 0,
      turns INTEGER DEFAULT 0,
      error TEXT,
      started_at TEXT NOT NULL,
      ended_at TEXT
    );
    CREATE INDEX idx_runs_session ON runs(session_id);

    CREATE TABLE compactions(
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
      coverage_to_seq INTEGER NOT NULL,
      summary TEXT NOT NULL,
      tokens_before INTEGER,
      tokens_after INTEGER,
      created_at TEXT NOT NULL
    );

    -- action ledger: who/when/what tool/verdict; never prompt or tool content
    CREATE TABLE runs_audit(
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      ts TEXT NOT NULL,
      session_id TEXT,
      run_id TEXT,
      kind TEXT NOT NULL,
      tool TEXT,
      verdict TEXT,
      rule TEXT,
      detail TEXT
    );
    CREATE INDEX idx_audit_ts ON runs_audit(ts DESC);
    """,
    """
    CREATE TABLE cron_jobs(
      id TEXT PRIMARY KEY,
      agent_id TEXT NOT NULL DEFAULT 'main',
      name TEXT,
      schedule TEXT NOT NULL,
      timezone TEXT,
      prompt TEXT NOT NULL,
      session_mode TEXT NOT NULL DEFAULT 'fresh',
      model TEXT,
      skills_json TEXT,
      delivery_json TEXT,
      enabled INTEGER NOT NULL DEFAULT 1,
      next_run_at TEXT,
      last_run_at TEXT,
      last_status TEXT,
      created_by TEXT,
      created_at TEXT NOT NULL
    );
    CREATE INDEX idx_cron_due ON cron_jobs(enabled, next_run_at);
    CREATE TABLE cron_runs(
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      job_id TEXT NOT NULL REFERENCES cron_jobs(id) ON DELETE CASCADE,
      run_id TEXT,
      session_id TEXT,
      started_at TEXT NOT NULL,
      finished_at TEXT,
      status TEXT,
      output TEXT,
      delivered TEXT,
      missed INTEGER NOT NULL DEFAULT 0
    );
    CREATE INDEX idx_cron_runs_job ON cron_runs(job_id, id DESC);
    """,
]


def now_iso() -> str:
    return datetime.now(UTC).isoformat(timespec="milliseconds")


def default_db_path() -> Path:
    return coloop_home() / "state.db"


def fts_tokenizer_supported(conn: sqlite3.Connection, tokenizer: str) -> bool:
    try:
        conn.execute(f"CREATE VIRTUAL TABLE temp._probe USING fts5(x, tokenize='{tokenizer}')")
        conn.execute("DROP TABLE temp._probe")
        return True
    except sqlite3.OperationalError:
        return False


def connect(path: Path | str | None = None, fts_tokenizer: str = "trigram") -> sqlite3.Connection:
    """Open (and migrate) the state database. ``":memory:"`` is accepted for tests."""
    target = str(path or default_db_path())
    if target != ":memory:":
        Path(target).parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(target, check_same_thread=False, isolation_level=None)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys=ON")
    if target != ":memory:":
        conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA busy_timeout=5000")
    migrate(conn, fts_tokenizer)
    return conn


def migrate(conn: sqlite3.Connection, fts_tokenizer: str = "trigram") -> int:
    conn.execute("CREATE TABLE IF NOT EXISTS schema_migrations(version INTEGER PRIMARY KEY, applied_at TEXT)")
    current = conn.execute("SELECT COALESCE(MAX(version), 0) FROM schema_migrations").fetchone()[0]
    for version, sql in enumerate(MIGRATIONS, 1):
        if version <= current:
            continue
        conn.execute("BEGIN")
        try:
            for stmt in _statements(sql):
                conn.execute(stmt)
            if version == 1:
                _create_fts(conn, fts_tokenizer)
            conn.execute("INSERT INTO schema_migrations VALUES(?, ?)", (version, now_iso()))
            conn.execute("COMMIT")
        except Exception:
            conn.execute("ROLLBACK")
            raise
    return len(MIGRATIONS)


def _create_fts(conn: sqlite3.Connection, tokenizer: str) -> None:
    # trigram tokenizes CJK (unicode61 does not split Chinese words); fall back when unavailable
    tok = tokenizer if fts_tokenizer_supported(conn, tokenizer) else "unicode61"
    conn.execute(f"CREATE VIRTUAL TABLE messages_fts USING fts5(text, tokenize='{tok}')")


def _statements(sql: str) -> list[str]:
    out, buf = [], []
    for line in sql.splitlines():
        if line.strip().startswith("--"):
            continue
        buf.append(line)
        if line.rstrip().endswith(";"):
            stmt = "\n".join(buf).strip()
            if stmt:
                out.append(stmt)
            buf = []
    tail = "\n".join(buf).strip()
    if tail:
        out.append(tail)
    return out
