"""Bridges channel adapters to the gateway.

Each external conversation ``(channel, peer_id)`` maps to one gateway session ``ch-<channel>-<peer>``.
The router attaches to the gateway as an in-process client, subscribes to those sessions and turns gateway
events into channel messages:

* assistant deltas → one reply message, edited at most every ``edit_interval_s`` (adapters with edit
  support) or sent once at the end;
* approval requests → a message with buttons (telegram) or, for channels without buttons, a text prompt
  answered by replying ``允许`` / ``拒绝`` (any other reply denies);
* ``deliver(channel, peer, text)`` for cron results.
"""
from __future__ import annotations

import contextlib
import logging
import re
import time
from dataclasses import dataclass, field
from typing import Any

from coloop.channels.base import ChannelAdapter, Inbound, Outbound

log = logging.getLogger("coloop.channels")
_SAFE = re.compile(r"[^A-Za-z0-9_.-]")


def session_key(channel: str, peer_id: str) -> str:
    return f"ch-{channel}-{_SAFE.sub('_', peer_id)[:64]}"


@dataclass
class _Reply:
    channel: str
    peer: str
    text: str = ""
    message_id: str | None = None
    last_edit: float = 0.0
    tools: list[str] = field(default_factory=list)


class ChannelRouter:
    def __init__(self, gateway: Any, adapters: dict[str, ChannelAdapter], edit_interval_s: float = 1.2):
        self.gw = gateway
        self.adapters = adapters
        self.edit_interval_s = edit_interval_s
        self.id = "channels"
        self.peers: dict[str, tuple[str, str]] = {}  # session key -> (channel, peer)
        self.replies: dict[str, _Reply] = {}  # run id -> reply being streamed
        self.pending: dict[str, str] = {}  # session key -> approvalId awaiting a text answer
        self._client: Any = None

    # ---------------------------------------------------------------- lifecycle
    async def start(self) -> None:
        self._client = self.gw.attach(self, "channels")
        for name, adapter in self.adapters.items():
            if hasattr(adapter, "on_callback"):
                adapter.on_callback = self._on_button
            try:
                await adapter.start(self.on_inbound)
                log.info("channel %s started", name)
            except Exception:
                log.exception("channel %s failed to start", name)

    async def stop(self) -> None:
        for adapter in self.adapters.values():
            with contextlib.suppress(Exception):
                await adapter.stop()
        with contextlib.suppress(Exception):
            await self.gw.detach(self)

    # ---------------------------------------------------------------- inbound
    async def on_inbound(self, msg: Inbound) -> None:
        key = session_key(msg.channel, msg.peer_id)
        self.peers[key] = (msg.channel, msg.peer_id)
        self._client.subscriptions.add(key)
        hooks = getattr(self.gw.loop, "hooks", None)
        text = msg.text
        if hooks is not None and hooks.has("message_received"):
            for _owner, r in await hooks.call("message_received", text, {"channel": msg.channel, "peer": msg.peer_id}):
                if isinstance(r, dict) and r.get("cancel"):
                    return
                if isinstance(r, dict) and isinstance(r.get("text"), str):
                    text = r["text"]
        if key in self.pending:  # a text answer to an approval prompt
            aid = self.pending.pop(key)
            choice = "allow_once" if text.strip().lower() in ("允许", "同意", "yes", "y", "allow", "ok") else "deny"
            with contextlib.suppress(Exception):
                self.gw.respond("approval", aid, choice)
            return
        if text.strip() in ("/new", "/reset"):
            await self.gw.delete_session(key)
            await self._send(msg.channel, msg.peer_id, Outbound("已开始新会话", done=True))
            return
        if text.strip() == "/stop":
            with contextlib.suppress(Exception):
                await self.gw.chat_abort({"sessionKey": key})
            return
        rt = self.gw.sessions.get(key)
        mode = "steer" if rt is not None and rt.current_run else "followup"
        await self.gw.chat_send(self._client, {"sessionKey": key, "text": text, "mode": mode})
        await self._send(msg.channel, msg.peer_id, Outbound("", kind="typing"))

    async def _on_button(self, peer_id: str, data: str) -> str | None:
        # data: "ap:<approvalId>:<choice>"
        parts = data.split(":")
        if len(parts) == 3 and parts[0] == "ap":
            try:
                self.gw.respond("approval", parts[1], parts[2])
                return {"allow_once": "已允许", "allow_session": "本会话已允许", "deny": "已拒绝"}.get(parts[2], "ok")
            except Exception as exc:  # noqa: BLE001
                return str(getattr(exc, "message", exc))[:60]
        return None

    # ---------------------------------------------------------------- gateway events (Connection protocol)
    async def send(self, frame: dict[str, Any]) -> None:
        ev, p = frame.get("event"), frame.get("payload") or {}
        key = p.get("sessionKey")
        if key not in self.peers:
            return
        channel, peer = self.peers[key]
        if ev == "agent":
            await self._agent(channel, peer, p)
        elif ev == "approval" and p.get("phase") == "request":
            await self._approval(channel, peer, key, p)
        elif ev == "clarify" and p.get("phase") == "request":
            with contextlib.suppress(Exception):  # channels answer clarify with "no answer" for now
                self.gw.respond("clarify", p["clarifyId"], None)

    async def _agent(self, channel: str, peer: str, p: dict[str, Any]) -> None:
        run, stream, phase = p.get("runId", ""), p.get("stream"), p.get("phase")
        adapter = self.adapters[channel]
        rep = self.replies.setdefault(run, _Reply(channel, peer))
        if stream == "assistant":
            rep.text += p.get("delta", "")
            if adapter.supports_edit and time.monotonic() - rep.last_edit >= self.edit_interval_s:
                await self._flush(rep, final=False)
        elif stream == "tool" and phase == "start":
            rep.tools.append(p.get("name", ""))
        elif stream == "lifecycle" and phase in ("end", "error", "aborted"):
            if phase == "end":
                rep.text = p.get("text") or rep.text
            elif phase == "error":
                rep.text = f"{rep.text}\n\n⚠ 出错：{p.get('error', '')}".strip()
            else:
                rep.text = f"{rep.text}\n\n（已中断）".strip()
            await self._flush(rep, final=True)
            self.replies.pop(run, None)

    async def _flush(self, rep: _Reply, final: bool) -> None:
        adapter = self.adapters[rep.channel]
        text = rep.text
        hooks = getattr(self.gw.loop, "hooks", None)
        if final and hooks is not None and hooks.has("message_sending"):
            for _owner, r in await hooks.call("message_sending", text, {"channel": rep.channel, "peer": rep.peer}):
                if isinstance(r, dict) and r.get("cancel"):
                    return
                if isinstance(r, dict) and isinstance(r.get("text"), str):
                    text = r["text"]
        if not text.strip():
            return
        rep.last_edit = time.monotonic()
        if adapter.supports_edit:
            if rep.message_id is None:
                rep.message_id = await self._send(rep.channel, rep.peer, Outbound(text, done=final))
            else:
                await self._send(rep.channel, rep.peer,
                                 Outbound(text, kind="edit", message_id=rep.message_id, done=final))
        elif final:
            await self._send(rep.channel, rep.peer, Outbound(text, kind="final", done=True))

    async def _approval(self, channel: str, peer: str, key: str, p: dict[str, Any]) -> None:
        cmd = p.get("command") or p.get("summary") or p.get("tool")
        text = f"⚠ 需要确认（{p.get('tool')}）\n{cmd}\n原因：{p.get('reason')}"
        adapter = self.adapters[channel]
        if getattr(adapter, "on_callback", None) is not None:
            labels = {"allow_once": "允许本次", "allow_session": "本会话允许", "deny": "拒绝"}
            buttons = [(labels.get(o, o), f"ap:{p['approvalId']}:{o}") for o in p.get("options", [])]
            await self._send(channel, peer, Outbound(text, buttons=buttons, done=True))
        else:
            self.pending[key] = p["approvalId"]
            await self._send(channel, peer, Outbound(text + "\n回复「允许」执行，其他任何回复视为拒绝。", done=True))

    async def _send(self, channel: str, peer: str, msg: Outbound) -> str | None:
        try:
            return await self.adapters[channel].send(peer, msg)
        except Exception as exc:  # noqa: BLE001
            log.warning("send to %s:%s failed: %s", channel, peer, exc)
            return None

    # ---------------------------------------------------------------- cron delivery
    async def deliver(self, channel: str, peer: str, text: str) -> str:
        adapter = self.adapters.get(channel)
        if adapter is None:
            raise RuntimeError(f"channel {channel!r} is not enabled")
        await adapter.send(peer, Outbound(text, kind="final", done=True))
        return f"{channel}:{peer} ok"

