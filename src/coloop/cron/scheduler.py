"""Cron scheduler: ticks every ``tick_s``, runs due jobs in dedicated ``kind=cron`` sessions.

* Missed fires (machine asleep, gateway down) collapse into a single catch-up run; the next fire is
  computed from *now*, never replayed one by one.
* A job never overlaps itself: while it runs, later ticks skip it.
* The result is delivered through ``deliver(job, text)`` when the job has a delivery target, and is
  always kept in ``cron_runs`` for ``coloop cron logs``.
"""
from __future__ import annotations

import asyncio
import logging
import uuid
from collections.abc import Awaitable, Callable
from datetime import UTC, datetime
from typing import Any

from coloop.core.events import RunFailed, RunFinished
from coloop.core.loop import AgentLoop, RunContext
from coloop.cron.schedule import parse
from coloop.cron.store import CronJob, CronStore, _zero

log = logging.getLogger("coloop.cron")

Deliver = Callable[[CronJob, str], Awaitable[str | None]]  # returns a short delivery note or None
Observer = Callable[[str, dict[str, Any]], Awaitable[None]]


def count_missed(job: CronJob, now: datetime) -> int:
    """How many scheduled fires were skipped before ``now`` (beyond the one being run)."""
    if not job.next_run_at:
        return 0
    sched = parse(job.schedule, min_interval=_zero())
    t = datetime.fromisoformat(job.next_run_at)
    missed = 0
    while missed < 1000:
        nxt = sched.next_after(t, job.timezone)
        if nxt is None or nxt > now:
            break
        missed += 1
        t = nxt
    return missed


class CronScheduler:
    def __init__(
        self,
        loop: AgentLoop,
        store: CronStore,
        *,
        deliver: Deliver | None = None,
        observer: Observer | None = None,
        tick_s: float = 15.0,
        run_timeout_s: float = 900.0,
        workspace: Any = None,
        loop_factory: Callable[[CronJob], AgentLoop] | None = None,
    ):
        self.loop = loop
        self.store = store
        self.deliver = deliver
        self.observer = observer
        self.tick_s = tick_s
        self.run_timeout_s = run_timeout_s
        self.workspace = workspace or loop.workspace
        self.loop_factory = loop_factory
        self.running: dict[str, asyncio.Task] = {}
        self._task: asyncio.Task | None = None
        self._stopping = False

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._run_forever(), name="cron-scheduler")

    async def stop(self, grace_s: float = 5.0) -> None:
        self._stopping = True
        if self._task is not None:
            self._task.cancel()
        if self.running:
            await asyncio.wait(list(self.running.values()), timeout=grace_s)
            for t in self.running.values():
                t.cancel()

    async def _run_forever(self) -> None:
        while not self._stopping:
            try:
                await self.tick()
            except Exception:
                log.exception("cron tick failed")
            await asyncio.sleep(self.tick_s)

    async def tick(self, now: datetime | None = None) -> list[str]:
        """Start every due job that isn't already running. Returns the started job ids."""
        now = now or datetime.now(UTC)
        started = []
        for job in self.store.due(now):
            if job.id in self.running:
                continue  # no re-entry
            self.running[job.id] = asyncio.create_task(self._run_job(job, now, count_missed(job, now)))
            started.append(job.id)
        return started

    async def run_now(self, job_id: str) -> dict[str, Any]:
        job = self.store.get(job_id)
        if job is None:
            raise KeyError(job_id)
        if job.id in self.running:
            return {"jobId": job.id, "status": "already_running"}
        task = asyncio.create_task(self._run_job(job, datetime.now(UTC), 0, manual=True))
        self.running[job.id] = task
        return await task

    def _session_id(self, job: CronJob) -> str:
        return f"cron-{job.id}" if job.session_mode == "persistent" else f"cron-{job.id}-{uuid.uuid4().hex[:8]}"

    def _prompt(self, job: CronJob) -> str:
        header = (f"[Scheduled task “{job.name}” ({job.schedule}) — running unattended; nobody can answer "
                  "questions or approve risky commands. Do the task and reply with the result.]")
        parts = [header]
        reg = self.loop.skills
        for name in job.skills:
            skill = reg.get(name) if reg is not None else None
            if skill is not None:
                parts.append(f"<skill name=\"{name}\">\n{skill.body()}\n</skill>")
        parts.append(job.prompt)
        return "\n\n".join(parts)

    async def _run_job(self, job: CronJob, now: datetime, missed: int, manual: bool = False) -> dict[str, Any]:
        loop = self.loop_factory(job) if self.loop_factory else self.loop
        run_id = uuid.uuid4().hex
        sid = self._session_id(job)
        if manual:
            log_id = self._start_manual(job, run_id, sid)
        else:
            log_id = self.store.mark_started(job, run_id, sid, missed, now)
        store = loop.store
        if store is not None:
            store.ensure_session(sid, workspace=self.workspace, title=f"⏰ {job.name}", kind="cron", key=f"cron:{job.id}")
        rc = RunContext(run_id=run_id, session_id=sid, workspace=self.workspace,
                        permission_mode=loop.config.permissions.mode, model_override=job.model)
        if job.session_mode == "persistent" and store is not None:
            from coloop.core.loop import restore_session

            restore_session(store, rc)
            rc.run_id = run_id
        await self._notify("start", {"jobId": job.id, "runId": run_id, "sessionKey": sid, "missed": missed})
        status, text = "error", ""
        try:
            async with asyncio.timeout(self.run_timeout_s):
                async for ev in loop.run(rc, self._prompt(job)):
                    if isinstance(ev, RunFinished):
                        status, text = "ok", ev.text
                    elif isinstance(ev, RunFailed):
                        status, text = "error", ev.error
                    elif ev.kind == "run_aborted":
                        status, text = "aborted", "aborted"
        except TimeoutError:
            status, text = "timeout", f"timed out after {self.run_timeout_s:.0f}s"
        except Exception as exc:
            log.exception("cron job %s crashed", job.id)
            status, text = "error", f"{type(exc).__name__}: {exc}"
        delivered = None
        if job.delivery and self.deliver is not None:
            body = text if status == "ok" else f"⚠ 定时任务「{job.name}」{status}: {text}"
            try:
                delivered = await self.deliver(job, body)
            except Exception as exc:  # noqa: BLE001
                delivered = f"failed: {exc}"
                log.warning("cron delivery for %s failed: %s", job.id, exc)
        self.store.mark_finished(log_id, job.id, status, text, delivered)
        self.running.pop(job.id, None)
        result = {"jobId": job.id, "runId": run_id, "sessionKey": sid, "status": status, "text": text,
                  "delivered": delivered, "missed": missed}
        await self._notify("end", result)
        return result

    def _start_manual(self, job: CronJob, run_id: str, sid: str) -> int:
        from coloop.sessions.db import now_iso

        with self.store.store._lock:
            cur = self.store.conn.execute(
                "INSERT INTO cron_runs(job_id, run_id, session_id, started_at, missed) VALUES(?,?,?,?,0)",
                (job.id, run_id, sid, now_iso()))
            self.store.conn.execute("UPDATE cron_jobs SET last_run_at = ?, last_status = 'running' WHERE id = ?",
                                    (now_iso(), job.id))
        return int(cur.lastrowid)

    async def _notify(self, phase: str, payload: dict[str, Any]) -> None:
        if self.observer is not None:
            try:
                await self.observer(phase, payload)
            except Exception:
                log.debug("cron observer failed", exc_info=True)
