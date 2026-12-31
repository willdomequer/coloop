-- v2: scheduled jobs and their run log
CREATE TABLE IF NOT EXISTS cron_jobs(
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
CREATE INDEX IF NOT EXISTS idx_cron_due ON cron_jobs(enabled, next_run_at);
CREATE TABLE IF NOT EXISTS cron_runs(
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
CREATE INDEX IF NOT EXISTS idx_cron_runs_job ON cron_runs(job_id, id DESC);
