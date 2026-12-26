"""SessionStore: sessions, transcripts, runs, checkpoints and the audit ledger over SQLite."""
from __future__ import annotations

import json
import re
import sqlite3
import threading
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from coloop.sessions.db import connect, now_iso


@dataclass(slots=True)
class SessionInfo:
    id: str
    title: str
    workspace: str | None
    created_at: str
    updated_at: str
    message_count: int
    model_override: str | None = None


@dataclass(slots=True)
class CheckpointRow:
    coverage_to_seq: int
    summary: str
    tokens_before: int | None
    tokens_after: int | None
    created_at: str


@dataclass(slots=True)
class SearchHit:
    session_id: str
    seq: int
    role: str
    snippet: str
    run_id: str | None = None
    created_at: str = ""
    title: str = ""


def _snippet(text: str, terms: list[str], width: int = 160) -> str:
    """A window of ``text`` around the first matched term, matches wrapped in « » (rare in real text)."""
    flat = " ".join(text.split())
    low = flat.lower()
    pos = min((p for p in (low.find(t.lower()) for t in terms) if p >= 0), default=0)
    start = max(0, pos - width // 3)
    piece = flat[start:start + width]
    for t in sorted(terms, key=len, reverse=True):
        piece = re.sub(re.escape(t), lambda m: f"«{m.group(0)}»", piece, flags=re.IGNORECASE)
    return ("…" if start else "") + piece + ("…" if start + width < len(flat) else "")


def new_session_id() -> str:
    return uuid.uuid4().hex


def message_text(msg: dict[str, Any]) -> str:
    """Plain text used for full-text search (content + tool call names/arguments)."""
    parts: list[str] = []
    content = msg.get("content")
    if isinstance(content, str):
        parts.append(content)
    elif isinstance(content, list):
        for block in content:
            if isinstance(block, dict) and isinstance(block.get("text"), str):
                parts.append(block["text"])
    for tc in msg.get("tool_calls") or []:
        fn = tc.get("function") or {}
        parts.append(f"{fn.get('name', '')} {fn.get('arguments', '')}")
    return "\n".join(p for p in parts if p)


class SessionStore:
    """Single-writer store. All writes go through one connection guarded by a lock."""

    def __init__(self, conn: sqlite3.Connection):
        self.conn = conn
        self._lock = threading.Lock()

    @classmethod
    def open(cls, path: Path | str | None = None, fts_tokenizer: str = "trigram") -> SessionStore:
        return cls(connect(path, fts_tokenizer))

    def close(self) -> None:
        self.conn.close()

    # ------------------------------------------------------------------ sessions
    def ensure_session(
        self,
        session_id: str,
        *,
        workspace: Path | str | None = None,
        title: str | None = None,
        agent_id: str = "main",
        key: str = "cli",
        kind: str = "main",
    ) -> None:
        ts = now_iso()
        with self._lock:
            self.conn.execute(
                "INSERT OR IGNORE INTO sessions(id, agent_id, key, kind, workspace, title, created_at, updated_at)"
                " VALUES(?,?,?,?,?,?,?,?)",
                (session_id, agent_id, key, kind, str(workspace) if workspace else None, title, ts, ts),
            )
            if title:
                self.conn.execute(
                    "UPDATE sessions SET title=? WHERE id=? AND (title IS NULL OR title='')", (title, session_id)
                )

    def get_session(self, session_id: str) -> SessionInfo | None:
        rows = self._session_rows("WHERE s.id = ?", (session_id,), 1)
        return rows[0] if rows else None

    def find_session(self, prefix: str) -> SessionInfo | None:
        """Exact id, or a unique id prefix."""
        exact = self.get_session(prefix)
        if exact:
            return exact
        rows = self._session_rows("WHERE s.id LIKE ? AND s.archived_at IS NULL", (prefix + "%",), 2)
        return rows[0] if len(rows) == 1 else None

    def list_sessions(self, limit: int = 20, workspace: Path | str | None = None) -> list[SessionInfo]:
        """Most recently updated non-empty sessions (optionally for one workspace)."""
        where = "WHERE s.archived_at IS NULL AND EXISTS (SELECT 1 FROM messages m WHERE m.session_id = s.id)"
        params: list[Any] = []
        if workspace is not None:
            where += " AND s.workspace = ?"
            params.append(str(workspace))
        return self._session_rows(where, tuple(params), limit)

    def latest_session(self, workspace: Path | str | None = None) -> SessionInfo | None:
        rows = self.list_sessions(limit=1, workspace=workspace)
        return rows[0] if rows else None

    def set_model_override(self, session_id: str, model: str | None) -> None:
        with self._lock:
            self.conn.execute("UPDATE sessions SET model_override=? WHERE id=?", (model, session_id))

    def delete_session(self, session_id: str) -> None:
        with self._lock:
            self.conn.execute("BEGIN")
            self.conn.execute(
                "DELETE FROM messages_fts WHERE rowid IN (SELECT id FROM messages WHERE session_id=?)", (session_id,)
            )
            self.conn.execute("DELETE FROM sessions WHERE id=?", (session_id,))
            self.conn.execute("COMMIT")

    def _session_rows(self, where: str, params: tuple, limit: int) -> list[SessionInfo]:
        sql = (
            "SELECT s.id, s.title, s.workspace, s.created_at, s.updated_at, s.model_override,"
            " (SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) AS n"
            f" FROM sessions s {where} ORDER BY s.updated_at DESC LIMIT ?"
        )
        rows = self.conn.execute(sql, (*params, limit)).fetchall()
        return [
            SessionInfo(r["id"], r["title"] or "", r["workspace"], r["created_at"], r["updated_at"], r["n"],
                        r["model_override"])
            for r in rows
        ]

    # ------------------------------------------------------------------ messages
    def append_message(
        self, session_id: str, msg: dict[str, Any], run_id: str | None = None, origin: str = "owner"
    ) -> int:
        """Append one message; returns its seq (1-based, monotonic within the session)."""
        ts = now_iso()
        with self._lock:
            self.conn.execute("BEGIN")
            try:
                seq = self.conn.execute(
                    "SELECT COALESCE(MAX(seq), 0) + 1 FROM messages WHERE session_id=?", (session_id,)
                ).fetchone()[0]
                cur = self.conn.execute(
                    "INSERT INTO messages(session_id, seq, role, content_json, tool_call_id, name, origin, run_id,"
                    " created_at) VALUES(?,?,?,?,?,?,?,?,?)",
                    (
                        session_id, seq, msg.get("role", "user"), json.dumps(msg, ensure_ascii=False),
                        msg.get("tool_call_id"), msg.get("name"), origin, run_id, ts,
                    ),
                )
                text = message_text(msg)
                if text:
                    self.conn.execute("INSERT INTO messages_fts(rowid, text) VALUES(?, ?)", (cur.lastrowid, text))
                self.conn.execute("UPDATE sessions SET updated_at=? WHERE id=?", (ts, session_id))
                self.conn.execute("COMMIT")
            except Exception:
                self.conn.execute("ROLLBACK")
                raise
        return seq

    # AgentLoop recorder protocol
    def append(self, session_id: str, msg: dict[str, Any], run_id: str | None = None) -> int:
        return self.append_message(session_id, msg, run_id=run_id)

    def load_messages(self, session_id: str) -> list[dict[str, Any]]:
        rows = self.conn.execute(
            "SELECT content_json FROM messages WHERE session_id=? ORDER BY seq", (session_id,)
        ).fetchall()
        return [json.loads(r[0]) for r in rows]

    def search_messages(
        self, query: str, limit: int = 20, session_id: str | None = None, exclude_run_id: str | None = None,
        exclude_session_id: str | None = None,
    ) -> list[SearchHit]:
        """Full-text search over raw transcripts (including compacted-away turns).

        Terms are ANDed. Terms of 3+ chars use the FTS index (trigram); shorter ones (e.g. two-character
        Chinese words, which trigram cannot match) fall back to a substring scan.
        """
        terms = [t for t in query.split() if t.strip()]
        if not terms:
            return []
        fts = [t for t in terms if len(t) >= 3]
        short = [t for t in terms if len(t) < 3]
        sql = ("SELECT m.id, m.session_id, m.seq, m.role, m.run_id, m.created_at, m.content_json, s.title"
               " FROM messages m JOIN sessions s ON s.id = m.session_id")
        where: list[str] = []
        params: list[Any] = []
        if fts:
            sql += " JOIN messages_fts f ON f.rowid = m.id"
            where.append("messages_fts MATCH ?")
            params.append(" AND ".join('"' + t.replace('"', '""') + '"' for t in fts))
        for t in short:
            where.append("m.content_json LIKE ? ESCAPE '\\'")
            params.append("%" + t.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
        where.append("m.role IN ('user', 'assistant', 'tool')")
        for col, val, op in (("m.session_id", session_id, "="), ("m.run_id", exclude_run_id, "IS NOT"),
                             ("m.session_id", exclude_session_id, "!=")):
            if val:
                where.append(f"{col} {op} ?")
                params.append(val)
        sql += " WHERE " + " AND ".join(where) + " ORDER BY m.id DESC LIMIT ?"
        params.append(limit)
        try:
            rows = self.conn.execute(sql, params).fetchall()
        except sqlite3.OperationalError:
            return []
        hits = []
        for r in rows:
            text = message_text(json.loads(r["content_json"]))
            hits.append(SearchHit(r["session_id"], r["seq"], r["role"], _snippet(text, terms), r["run_id"],
                                  r["created_at"], r["title"] or ""))
        return hits

    # ------------------------------------------------------------------ runs
    def start_run(self, run_id: str, session_id: str, model: str | None, prompt_hash: str | None = None) -> None:
        with self._lock:
            self.conn.execute(
                "INSERT OR REPLACE INTO runs(id, session_id, status, model, prompt_hash, started_at)"
                " VALUES(?,?,?,?,?,?)",
                (run_id, session_id, "running", model, prompt_hash, now_iso()),
            )

    def finish_run(
        self, run_id: str, status: str, input_tokens: int = 0, output_tokens: int = 0, turns: int = 0,
        error: str | None = None,
    ) -> None:
        with self._lock:
            self.conn.execute(
                "UPDATE runs SET status=?, input_tokens=?, output_tokens=?, turns=?, error=?, ended_at=? WHERE id=?",
                (status, input_tokens, output_tokens, turns, error, now_iso(), run_id),
            )

    def session_usage(self, session_id: str) -> dict[str, int]:
        r = self.conn.execute(
            "SELECT COUNT(*), COALESCE(SUM(input_tokens),0), COALESCE(SUM(output_tokens),0), COALESCE(SUM(turns),0)"
            " FROM runs WHERE session_id=?",
            (session_id,),
        ).fetchone()
        return {"runs": r[0], "input_tokens": r[1], "output_tokens": r[2], "turns": r[3]}

    # ------------------------------------------------------------------ compactions
    def add_compaction(
        self, session_id: str, coverage_to_seq: int, summary: str, tokens_before: int, tokens_after: int
    ) -> None:
        with self._lock:
            self.conn.execute(
                "INSERT INTO compactions(session_id, coverage_to_seq, summary, tokens_before, tokens_after, created_at)"
                " VALUES(?,?,?,?,?,?)",
                (session_id, coverage_to_seq, summary, tokens_before, tokens_after, now_iso()),
            )

    def latest_compaction(self, session_id: str) -> CheckpointRow | None:
        r = self.conn.execute(
            "SELECT coverage_to_seq, summary, tokens_before, tokens_after, created_at FROM compactions"
            " WHERE session_id=? ORDER BY id DESC LIMIT 1",
            (session_id,),
        ).fetchone()
        return CheckpointRow(*r) if r else None

    def compaction_count(self, session_id: str) -> int:
        return self.conn.execute("SELECT COUNT(*) FROM compactions WHERE session_id=?", (session_id,)).fetchone()[0]

    # ------------------------------------------------------------------ audit
    def audit(
        self, kind: str, *, session_id: str | None = None, run_id: str | None = None, tool: str | None = None,
        verdict: str | None = None, rule: str | None = None, detail: str | None = None,
    ) -> None:
        with self._lock:
            self.conn.execute(
                "INSERT INTO runs_audit(ts, session_id, run_id, kind, tool, verdict, rule, detail)"
                " VALUES(?,?,?,?,?,?,?,?)",
                (now_iso(), session_id, run_id, kind, tool, verdict, rule, (detail or "")[:200] or None),
            )

    def list_audit(self, limit: int = 50) -> list[dict[str, Any]]:
        rows = self.conn.execute("SELECT * FROM runs_audit ORDER BY id DESC LIMIT ?", (limit,)).fetchall()
        return [dict(r) for r in rows]
