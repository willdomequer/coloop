"""Cron tools: let the agent schedule, list and remove recurring tasks."""
from __future__ import annotations

from pydantic import BaseModel, Field

from coloop.cron.schedule import ScheduleError
from coloop.tools.base import ToolContext, tool


class CronAddArgs(BaseModel):
    schedule: str = Field(description="5-field cron ('0 9 * * 1-5'), 'every 30m' (min 1 minute), or '@once 2026-12-31T09:00'")
    prompt: str = Field(description="what the agent should do each time; must be self-contained (no chat history)")
    name: str = ""
    timezone: str | None = Field(None, description="IANA tz, e.g. Asia/Shanghai (default: gateway local time)")
    deliver_to: str | None = Field(None, description="optional 'channel:peer', e.g. 'telegram:12345' or 'webhook:default'")
    session_mode: str = Field("fresh", description="fresh (default) or persistent (keeps history across runs)")


class CronListArgs(BaseModel):
    pass


class CronRemoveArgs(BaseModel):
    job_id: str


def _store(ctx: ToolContext):
    cron = ctx.extra.get("cron")
    if cron is None:
        raise RuntimeError("cron is not available (needs session storage)")
    return cron


@tool(name="cron_add", description="Create a scheduled agent task (runs unattended at the given schedule).",
      capability="agent", parallel_safe=False)
async def cron_add(ctx: ToolContext, args: CronAddArgs) -> str:
    if ctx.extra.get("untrusted"):
        return "error: refused — this turn used network content; ask the user to confirm the schedule in a new message"
    delivery = None
    if args.deliver_to:
        channel, _, peer = args.deliver_to.partition(":")
        delivery = {"channel": channel.strip(), "peer_id": peer.strip() or "default"}
    try:
        job = _store(ctx).add(args.schedule, args.prompt, name=args.name, timezone=args.timezone,
                              session_mode=args.session_mode, delivery=delivery, created_by=f"agent:{ctx.session_id}")
    except ScheduleError as exc:
        return f"error: {exc}"
    where = f", results delivered to {args.deliver_to}" if delivery else ", results kept in `coloop cron logs`"
    return f"created cron job {job.id} ({job.schedule}); next run at {job.next_run_at} UTC{where}"


@tool(name="cron_list", description="List scheduled tasks.", capability="agent", parallel_safe=True)
async def cron_list(ctx: ToolContext, args: CronListArgs) -> str:
    jobs = _store(ctx).list()
    if not jobs:
        return "no scheduled tasks"
    return "\n".join(
        f"- {j.id} [{'on' if j.enabled else 'off'}] {j.schedule} — {j.name}; next {j.next_run_at or '-'}; "
        f"last {j.last_status or '-'}" for j in jobs)


@tool(name="cron_remove", description="Delete a scheduled task by id.", capability="agent", parallel_safe=False)
async def cron_remove(ctx: ToolContext, args: CronRemoveArgs) -> str:
    return f"removed {args.job_id}" if _store(ctx).remove(args.job_id) else f"error: no job {args.job_id!r}"
