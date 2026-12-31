-- v1: sessions, transcripts, runs, checkpoints, audit ledger (same tables as the Python edition)
CREATE TABLE IF NOT EXISTS sessions(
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
CREATE INDEX IF NOT EXISTS idx_sessions_updated ON sessions(updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_sessions_key ON sessions(agent_id, key);

CREATE TABLE IF NOT EXISTS messages(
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

CREATE TABLE IF NOT EXISTS runs(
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
CREATE INDEX IF NOT EXISTS idx_runs_session ON runs(session_id);

CREATE TABLE IF NOT EXISTS compactions(
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
  coverage_to_seq INTEGER NOT NULL,
  summary TEXT NOT NULL,
  tokens_before INTEGER,
  tokens_after INTEGER,
  created_at TEXT NOT NULL
);

-- action ledger: who/when/what tool/verdict; never prompt or tool content
CREATE TABLE IF NOT EXISTS runs_audit(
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
CREATE INDEX IF NOT EXISTS idx_audit_ts ON runs_audit(ts DESC);
