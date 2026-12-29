"""Cron: schedule parsing, store, scheduler (missed-merge, no re-entry, delivery), tools."""
from __future__ import annotations

import asyncio
from datetime import UTC, datetime, timedelta

import pytest

from coloop.core.loop import AgentLoop
from coloop.cron.schedule import ScheduleError, parse
from coloop.cron.scheduler import CronScheduler, count_missed
from coloop.cron.store import CronStore
from coloop.llm.base import FakeProvider
from coloop.llm.router import ModelRouter
from coloop.sessions.repo import SessionStore
from coloop.tools.base import ToolContext
from coloop.tools.builtin import cron_tool, register_all
from coloop.tools.registry import ToolRegistry

T0 = datetime(2026, 12, 28, 8, 59, 30, tzinfo=UTC)  # a Monday


@pytest.mark.parametrize("expr,after,expected", [
    ("* * * * *", T0, datetime(2026, 12, 28, 9, 0, tzinfo=UTC)),
    ("*/15 * * * *", T0, datetime(2026, 12, 28, 9, 0, tzinfo=UTC)),
    ("30 9 * * 1-5", T0, datetime(2026, 12, 28, 9, 30, tzinfo=UTC)),
    ("0 9 * * sat", T0, datetime(2027, 1, 2, 9, 0, tzinfo=UTC)),
    ("0 0 1 * *", T0, datetime(2027, 1, 1, 0, 0, tzinfo=UTC)),
    ("@daily", T0, datetime(2026, 12, 29, 0, 0, tzinfo=UTC)),
    ("0 12 * * 7", T0, datetime(2027, 1, 3, 12, 0, tzinfo=UTC)),  # 7 == Sunday
])
def test_cron_next(expr, after, expected):
    assert parse(expr).next_after(after) == expected


def test_timezone_and_every_and_once():
    nxt = parse("0 9 * * *").next_after(T0, "Asia/Shanghai")  # 09:00 Shanghai = 01:00 UTC
    assert nxt.astimezone(UTC) == datetime(2026, 12, 29, 1, 0, tzinfo=UTC)
    assert parse("every 30m").next_after(T0) == T0 + timedelta(minutes=30)
    once = parse("@once 2026-12-31T09:00+08:00")
    assert once.next_after(T0) == datetime(2026, 12, 31, 1, 0, tzinfo=UTC)
    assert once.next_after(datetime(2027, 1, 1, tzinfo=UTC)) is None


@pytest.mark.parametrize("bad", ["", "* * *", "61 * * * *", "every 10s", "every 0m", "*/0 * * * *", "@once soon",
                                 "0 25 * * *", "x * * * *"])
def test_invalid_schedules(bad):
    with pytest.raises(ScheduleError):
        parse(bad)


def test_describe():
    assert parse("every 2h").describe() == "每 2 小时"
    assert parse("*/5 * * * *").describe() == "cron */5 * * * *"


def _env(tmp_path, script, delay=0.0):
    store = SessionStore.open(tmp_path / "s.db")
    reg = ToolRegistry()
    register_all(reg, cron=True)
    p = FakeProvider(script)
    loop = AgentLoop(ModelRouter(primary=("f:m", p), fallback=[]), reg, tmp_path, store=store)
    cron = CronStore(store)
    loop.cron = cron
    return loop, cron, p


def test_store_add_list_remove_and_validation(tmp_path):
    _, cron, _ = _env(tmp_path, [])
    j = cron.add("every 1m", "报告时间", name="tick")
    assert j.next_run_at and cron.get(j.id[:4]).id == j.id
    assert [x.id for x in cron.list()] == [j.id]
    with pytest.raises(ScheduleError):
        cron.add("@once 2000-01-01T00:00", "past")
    with pytest.raises(ScheduleError):
        cron.add("every 1m", "  ")
    assert cron.set_enabled(j.id, False).enabled is False
    assert cron.remove(j.id) and not cron.list()


async def test_scheduler_runs_due_job_and_delivers(tmp_path):
    loop, cron, p = _env(tmp_path, [["现在是 9 点"]])
    job = cron.add("* * * * *", "报告时间", delivery={"channel": "webhook", "peer_id": "default"})
    sent = []

    async def deliver(j, text):
        sent.append((j.id, text))
        return "webhook:default ok"

    events = []

    async def observe(phase, payload):
        events.append(phase)

    s = CronScheduler(loop, cron, deliver=deliver, observer=observe)
    due_at = datetime.fromisoformat(job.next_run_at) + timedelta(seconds=1)
    assert await s.tick(due_at) == [job.id]
    await asyncio.wait_for(asyncio.gather(*s.running.values()), 5)
    assert sent == [(job.id, "现在是 9 点")]
    run = cron.runs(job.id)[0]
    assert run["status"] == "ok" and run["delivered"] == "webhook:default ok" and run["output"] == "现在是 9 点"
    assert "Scheduled task" in p.calls[0].messages[-1]["content"] and "报告时间" in p.calls[0].messages[-1]["content"]
    sess = loop.store.conn.execute("SELECT kind FROM sessions WHERE id = ?", (run["session_id"],)).fetchone()
    assert sess["kind"] == "cron"
    after = cron.get(job.id)
    assert after.last_status == "ok" and datetime.fromisoformat(after.next_run_at) > due_at
    assert events == ["start", "end"]


async def test_missed_fires_collapse_into_one_run(tmp_path):
    loop, cron, p = _env(tmp_path, [["caught up"], ["never"]])
    job = cron.add("* * * * *", "x")
    s = CronScheduler(loop, cron)
    later = datetime.fromisoformat(job.next_run_at) + timedelta(hours=1, seconds=5)  # asleep for an hour
    assert count_missed(job, later) == 60
    await s.tick(later)
    await asyncio.wait_for(asyncio.gather(*s.running.values()), 5)
    assert len(p.calls) == 1 and cron.runs(job.id)[0]["missed"] == 60
    assert datetime.fromisoformat(cron.get(job.id).next_run_at) > later  # recomputed from now, not replayed
    assert await s.tick(later + timedelta(seconds=10)) == []


async def test_no_reentry_while_running(tmp_path):
    loop, cron, _ = _env(tmp_path, [])
    job = cron.add("* * * * *", "slow")
    gate = asyncio.Event()

    class Slow(FakeProvider):
        async def stream(self, req):
            await gate.wait()
            async for ev in super().stream(req):
                yield ev

    loop.router = ModelRouter(primary=("f:m", Slow([["done"]])), fallback=[])
    s = CronScheduler(loop, cron)
    t = datetime.fromisoformat(job.next_run_at) + timedelta(seconds=1)
    assert await s.tick(t) == [job.id]
    loop.store.conn.execute("UPDATE cron_jobs SET next_run_at = ?", ((t - timedelta(minutes=5)).isoformat(),))
    assert await s.tick(t + timedelta(minutes=2)) == []  # still running → skipped
    gate.set()
    await asyncio.wait_for(asyncio.gather(*s.running.values()), 5)


async def test_once_job_disables_itself_and_failures_are_recorded(tmp_path):
    loop, cron, _ = _env(tmp_path, [])
    at = (datetime.now(UTC) + timedelta(minutes=5)).replace(microsecond=0)
    job = cron.add(f"@once {at.isoformat()}", "one shot")

    async def boom(j, text):
        raise RuntimeError("no route")

    s = CronScheduler(loop, cron, deliver=boom)  # provider script is empty → run fails
    cron.store.conn.execute("UPDATE cron_jobs SET delivery_json = '{\"channel\":\"x\",\"peer_id\":\"y\"}'")
    await s.tick(at + timedelta(seconds=1))
    await asyncio.wait_for(asyncio.gather(*s.running.values()), 5)
    j = cron.get(job.id)
    assert j.enabled is False and j.next_run_at is None
    run = cron.runs(job.id)[0]
    assert run["status"] == "error" and run["delivered"].startswith("failed")


async def test_run_now(tmp_path):
    loop, cron, _ = _env(tmp_path, [["manual ok"]])
    job = cron.add("0 3 * * *", "nightly")
    s = CronScheduler(loop, cron)
    r = await s.run_now(job.id)
    assert r["status"] == "ok" and r["text"] == "manual ok"
    assert cron.get(job.id).next_run_at == job.next_run_at  # manual runs don't move the schedule


async def test_cron_tools(tmp_path):
    _loop, cron, _ = _env(tmp_path, [])
    ctx = ToolContext(run_id="r", session_id="s", agent_id="main", workspace=tmp_path, extra={"cron": cron})
    out = await cron_tool.cron_add(ctx, cron_tool.CronAddArgs(schedule="every 1m", prompt="ping",
                                                              deliver_to="webhook:ops"))
    assert out.startswith("created cron job") and "webhook:ops" in out
    job = cron.list()[0]
    assert job.delivery == {"channel": "webhook", "peer_id": "ops"} and job.created_by == "agent:s"
    assert "error" in await cron_tool.cron_add(ctx, cron_tool.CronAddArgs(schedule="every 10s", prompt="x"))
    assert job.id in await cron_tool.cron_list(ctx, cron_tool.CronListArgs())
    ctx.extra["untrusted"] = True
    assert "refused" in await cron_tool.cron_add(ctx, cron_tool.CronAddArgs(schedule="every 5m", prompt="x"))
    assert (await cron_tool.cron_remove(ctx, cron_tool.CronRemoveArgs(job_id=job.id))).startswith("removed")
