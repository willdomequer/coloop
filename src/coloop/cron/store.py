"""Persistence for cron jobs and their run log (tables created by sessions/db.py migration 2)."""
from __future__ import annotations

import json
import uuid
from dataclasses import dataclass, field
from datetime import UTC, datetime
from typing import Any

from coloop.cron.schedule import ScheduleError, parse
from coloop.sessions.db import now_iso


@dataclass
class CronJob:
    id: str
    schedule: str
    prompt: str
    name: str = ""
    timezone: str | None = None
    session_mode: str = "fresh"  # fresh: new session per run | persistent: one session per job
    model: str | None = None
    skills: list[str] = field(default_factory=list)
    delivery: dict[str, Any] | None = None  # {"channel": "webhook", "peer_id": "..."}
    enabled: bool = True
    next_run_at: str | None = None
    last_run_at: str | None = None
    last_status: str | None = None
    created_by: str | None = None
    created_at: str = ""

    def to_dict(self) -> dict[str, Any]:
        d = dict(self.__dict__)
        d["describe"] = parse(self.schedule, min_interval=_zero()).describe()
        return d


def _zero():
    from datetime import timedelta

    return timedelta(0)


def _row(r: Any) -> CronJob:
    return CronJob(
        id=r["id"], schedule=r["schedule"], prompt=r["prompt"], name=r["name"] or "", timezone=r["timezone"],
        session_mode=r["session_mode"], model=r["model"], skills=json.loads(r["skills_json"] or "[]"),
        delivery=json.loads(r["delivery_json"]) if r["delivery_json"] else None, enabled=bool(r["enabled"]),
        next_run_at=r["next_run_at"], last_run_at=r["last_run_at"], last_status=r["last_status"],
        created_by=r["created_by"], created_at=r["created_at"],
    )


def compute_next(job: CronJob, after: datetime | None = None) -> str | None:
    after = after or datetime.now(UTC)
    nxt = parse(job.schedule, min_interval=_zero()).next_after(after, job.timezone)
    return nxt.astimezone(UTC).isoformat(timespec="seconds") if nxt else None


class CronStore:
    def __init__(self, store: Any):
        self.store = store  # SessionStore (shares its connection and write lock)

    @property
    def conn(self):
        return self.store.conn

    def add(self, schedule: str, prompt: str, *, name: str = "", timezone: str | None = None,
            session_mode: str = "fresh", model: str | None = None, skills: list[str] | None = None,
            delivery: dict[str, Any] | None = None, created_by: str | None = None,
            min_interval=None) -> CronJob:
        kw = {} if min_interval is None else {"min_interval": min_interval}
        parse(schedule, **kw)  # validate (raises ScheduleError)
        if session_mode not in ("fresh", "persistent"):
            raise ScheduleError("session_mode must be fresh or persistent")
        if not prompt.strip():
            raise ScheduleError("prompt is required")
        job = CronJob(id=uuid.uuid4().hex[:10], schedule=" ".join(schedule.split()), prompt=prompt.strip(),
                      name=name.strip() or prompt.strip()[:40], timezone=timezone, session_mode=session_mode,
                      model=model, skills=list(skills or []), delivery=delivery, created_by=created_by,
                      created_at=now_iso())
        job.next_run_at = compute_next(job)
        if job.next_run_at is None:
            raise ScheduleError("schedule never fires (one-shot time is in the past)")
        with self.store._lock:
            self.conn.execute(
                "INSERT INTO cron_jobs(id, name, schedule, timezone, prompt, session_mode, model, skills_json,"
                " delivery_json, enabled, next_run_at, created_by, created_at) VALUES(?,?,?,?,?,?,?,?,?,1,?,?,?)",
                (job.id, job.name, job.schedule, job.timezone, job.prompt, job.session_mode, job.model,
                 json.dumps(job.skills), json.dumps(job.delivery) if job.delivery else None, job.next_run_at,
                 job.created_by, job.created_at))
        return job

    def get(self, job_id: str) -> CronJob | None:
        rows = self.conn.execute("SELECT * FROM cron_jobs WHERE id = ? OR id LIKE ? ORDER BY id LIMIT 2",
                                 (job_id, job_id + "%")).fetchall()
        exact = [r for r in rows if r["id"] == job_id]
        if exact:
            return _row(exact[0])
        return _row(rows[0]) if len(rows) == 1 else None

    def list(self) -> list[CronJob]:
        return [_row(r) for r in self.conn.execute("SELECT * FROM cron_jobs ORDER BY created_at")]

    def due(self, now: datetime) -> list[CronJob]:
        rows = self.conn.execute(
            "SELECT * FROM cron_jobs WHERE enabled = 1 AND next_run_at IS NOT NULL AND next_run_at <= ?"
            " ORDER BY next_run_at", (now.astimezone(UTC).isoformat(timespec="seconds"),)).fetchall()
        return [_row(r) for r in rows]

    def remove(self, job_id: str) -> bool:
        job = self.get(job_id)
        if job is None:
            return False
        with self.store._lock:
            self.conn.execute("DELETE FROM cron_jobs WHERE id = ?", (job.id,))
        return True

    def set_enabled(self, job_id: str, enabled: bool) -> CronJob | None:
        job = self.get(job_id)
        if job is None:
            return None
        nxt = compute_next(job) if enabled else job.next_run_at
        with self.store._lock:
            self.conn.execute("UPDATE cron_jobs SET enabled = ?, next_run_at = ? WHERE id = ?",
                              (int(enabled), nxt, job.id))
        return self.get(job.id)

    def mark_started(self, job: CronJob, run_id: str, session_id: str, missed: int, now: datetime) -> int:
        """Record a run start and advance next_run_at from *now* (missed fires collapse into this one)."""
        nxt = compute_next(job, now)
        with self.store._lock:
            self.conn.execute("UPDATE cron_jobs SET next_run_at = ?, last_run_at = ?, last_status = 'running',"
                              " enabled = CASE WHEN ? IS NULL THEN 0 ELSE enabled END WHERE id = ?",
                              (nxt, now_iso(), nxt, job.id))
            cur = self.conn.execute("INSERT INTO cron_runs(job_id, run_id, session_id, started_at, missed)"
                                    " VALUES(?,?,?,?,?)", (job.id, run_id, session_id, now_iso(), missed))
        return int(cur.lastrowid)

    def mark_finished(self, log_id: int, job_id: str, status: str, output: str, delivered: str | None) -> None:
        with self.store._lock:
            self.conn.execute("UPDATE cron_runs SET finished_at = ?, status = ?, output = ?, delivered = ?"
                              " WHERE id = ?", (now_iso(), status, output[:20000], delivered, log_id))
            self.conn.execute("UPDATE cron_jobs SET last_status = ? WHERE id = ?", (status, job_id))

    def runs(self, job_id: str, limit: int = 20) -> list[dict[str, Any]]:
        rows = self.conn.execute("SELECT * FROM cron_runs WHERE job_id = ? ORDER BY id DESC LIMIT ?",
                                 (job_id, limit)).fetchall()
        return [dict(r) for r in rows]
