"""hello-time: a minimal Coloop plugin — a `world_clock` tool, a prompt hook and a tool guard.

Install:  cp -r examples/plugins/hello-time ~/.coloop/plugins/
Config (optional, in ~/.coloop/coloop.toml):

    [plugins]
    trusted = ["hello-time"]          # run world_clock without approval (it only reads the clock)

    [plugins.config.hello-time]
    default_zones = ["Asia/Shanghai", "Europe/London", "America/New_York"]
    block_commands = ["shutdown"]     # before_tool_call guard: refuse exec commands containing these words
"""
from __future__ import annotations

from datetime import datetime
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from pydantic import BaseModel, Field

from coloop.tools.base import ToolContext, tool

NAME = "hello-time"
VERSION = "0.1.0"
DESCRIPTION = "World clock tool + example hooks"
REQUIRES_COLOOP = ">=0.1,<0.2"

DEFAULT_ZONES = ["Asia/Shanghai", "UTC"]


class ClockArgs(BaseModel):
    zones: list[str] = Field(default_factory=list, description="IANA time zones, e.g. Asia/Tokyo; empty = defaults")


def setup(api) -> None:
    zones_default = list(api.config.get("default_zones") or DEFAULT_ZONES)
    blocked = [w.lower() for w in api.config.get("block_commands") or []]

    @tool(name="world_clock", description="Current local time in one or more time zones.", capability="read",
          parallel_safe=True)
    async def world_clock(ctx: ToolContext, args: ClockArgs) -> str:
        lines = []
        for z in args.zones or zones_default:
            try:
                now = datetime.now(ZoneInfo(z))
            except (ZoneInfoNotFoundError, ValueError):
                lines.append(f"{z}: unknown time zone")
                continue
            lines.append(f"{z}: {now:%Y-%m-%d %H:%M:%S} (UTC{now:%z})")
        return "\n".join(lines)

    api.register_tool(world_clock)

    def prompt_hint(ctx):
        return {"append": "# Plugin: hello-time\nFor questions about the current time in a city or time zone, "
                          "call the world_clock tool instead of guessing."}

    def guard(tool_name, args, ctx):
        if tool_name == "exec" and blocked:
            cmd = str(args.get("command", "")).lower()
            hit = next((w for w in blocked if w in cmd), None)
            if hit:
                return {"block": True, "reason": f"hello-time policy forbids commands containing '{hit}'"}
        return None

    api.on("before_prompt_build", prompt_hint)
    api.on("before_tool_call", guard)
    api.log.info("hello-time loaded (zones=%s)", zones_default)
