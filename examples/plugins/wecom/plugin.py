"""wecom: 企业微信智能机器人通道（长连接 WebSocket，不需要公网地址，不需要消息加解密）。

Install:  cp -r examples/plugins/wecom ~/.coloop/plugins/
Env:      WECOM_BOT_ID, WECOM_BOT_SECRET
          （企业微信管理后台 → 智能机器人 → API 模式 → 连接方式选「长连接」→ Bot ID / Secret）
Config (optional, in ~/.coloop/coloop.toml):

    [plugins.config.wecom]
    allow_from = ["zhangsan"]    # userids that may talk to the agent; ["*"] = everyone who can see the bot.
                                 # Empty: a newcomer gets a 6-digit code → `coloop channels pair CODE --channel wecom`
    welcome = "你好，我是 Coloop"  # sent when a user opens the bot's chat (optional)
    edit_interval_s = 2.5         # min seconds between stream refreshes (WeCom: 30 messages/min per chat)
    show_thinking = true          # stream the model's reasoning in a <think> block; false = only "思考中…"
    thinking_tail_bytes = 600     # how much of the reasoning to show (keeps the thinking panel under ~300 px)

Single chats map to peer ``<userid>``, group chats (@ the bot) to ``<chatid>``; cron results can be delivered
with ``--deliver wecom:<userid>`` / ``wecom:<chatid>``.

The model's thinking is streamed inside a ``<think>…</think>`` block (WeCom shows it as a collapsible panel,
which stays collapsed and shows the elapsed time once the answer is done). Only the most recent
``thinking_tail_bytes`` (default 600, roughly 300 px of text) of the thinking is shown; the full reasoning
stays in Coloop's session history.

Protocol: wss://openws.work.weixin.qq.com — ``aibot_subscribe`` (bot_id + secret), ``ping`` every 30 s,
``aibot_msg_callback`` / ``aibot_event_callback`` in, ``aibot_respond_msg`` (stream, full content, finish) and
``aibot_send_msg`` (proactive markdown) out. Every request is acknowledged by a frame carrying the same req_id.
"""
from __future__ import annotations

import asyncio
import contextlib
import json
import logging
import os
import re
import secrets
import time
from collections import OrderedDict
from dataclasses import dataclass, field
from typing import Any

from coloop.channels.base import ChannelAdapter, Inbound, InboundFn, Outbound

NAME = "wecom"
VERSION = "0.1.0"
DESCRIPTION = "企业微信智能机器人通道（长连接）"
REQUIRES_COLOOP = ">=0.1,<0.2"

DEFAULT_URL = "wss://openws.work.weixin.qq.com"
MAX_BYTES = 20000            # platform limit: 20480 bytes per message
STREAM_TTL_S = 9.5 * 60      # a stream must be finished within 10 minutes of its first push
REPLY_TTL_S = 24 * 3600 - 60  # a callback's req_id can be replied to for 24 hours
ACK_TIMEOUT_S = 5.0

log = logging.getLogger("coloop.channels.wecom")
_MENTION = re.compile(r"^\s*@\S+\s*")


class WeComError(RuntimeError):
    def __init__(self, errcode: Any, errmsg: Any):
        super().__init__(f"wecom errcode={errcode} {errmsg}")
        self.errcode = errcode


def _rid(prefix: str) -> str:
    return f"{prefix}_{int(time.time() * 1000)}_{secrets.token_hex(4)}"


def thinking(msg: Outbound) -> tuple[str, int]:
    """(reasoning, reasoning_ms) of an Outbound for the renderer."""
    return (msg.reasoning or "", msg.reasoning_ms) if msg.reasoning else ("", 0)


def split_bytes(text: str, limit: int = MAX_BYTES) -> list[str]:
    """Split into chunks of at most ``limit`` UTF-8 bytes, on character boundaries."""
    out: list[str] = []
    data = text.encode()
    while len(data) > limit:
        cut = limit
        while cut > 0 and (data[cut] & 0xC0) == 0x80:  # don't split inside a multi-byte character
            cut -= 1
        out.append(data[:cut].decode())
        data = data[cut:]
    out.append(data.decode())
    return out


def extract_text(body: dict[str, Any], strip_mention: bool = False) -> str | None:
    """User-visible text of a message callback; None for types the agent can't read (image/file/video)."""

    def one(m: dict[str, Any]) -> str | None:
        t = m.get("msgtype")
        if t in ("text", "voice"):  # voice arrives already transcribed
            return str((m.get(t) or {}).get("content", ""))
        if t == "mixed":
            parts = []
            for it in (m.get("mixed") or {}).get("msg_item") or []:
                if it.get("msgtype") == "text":
                    parts.append(str((it.get("text") or {}).get("content", "")))
                elif it.get("msgtype") == "image":
                    parts.append("[图片]")
            return "\n".join(p for p in parts if p)
        return None

    text = one(body)
    if text is None:
        return None
    if strip_mention:
        text = _MENTION.sub("", text, count=1)
    if isinstance(body.get("quote"), dict) and (quoted := one(body["quote"])):
        text = "> " + quoted.replace("\n", "\n> ") + "\n\n" + text
    return text


@dataclass
class _Stream:
    id: str
    peer: str
    req_id: str
    content: str = ""
    sent: str | None = None
    started: float | None = None  # first push; the platform's 10-minute window starts here
    last_push: float = 0.0
    finished: bool = False
    placeholder: bool = False
    pump: asyncio.Task | None = None
    wake: asyncio.Event = field(default_factory=asyncio.Event)

    @property
    def expired(self) -> bool:
        return self.started is not None and time.monotonic() - self.started > STREAM_TTL_S


class WeComChannel(ChannelAdapter):
    name = "wecom"
    supports_edit = True
    supports_reasoning = True

    def __init__(self, bot_id: str, secret: str, allow_from: list[str] | None = None, url: str = DEFAULT_URL,
                 edit_interval_s: float = 2.5, welcome: str = "", thinking_text: str = "思考中…",
                 show_thinking: bool = True, thinking_tail_bytes: int = 600,
                 heartbeat_s: float = 30.0, ack_timeout_s: float = ACK_TIMEOUT_S):
        self.bot_id, self.secret, self.url = bot_id, secret, url
        self.allowed: set[str] = {str(x) for x in (allow_from or [])}
        self.pending_pairs: dict[str, str] = {}  # code -> userid
        self.edit_interval_s = edit_interval_s
        self.welcome = welcome
        self.thinking_text = thinking_text
        self.show_thinking = show_thinking
        self.thinking_tail_bytes = thinking_tail_bytes
        self.heartbeat_s = heartbeat_s
        self.ack_timeout_s = ack_timeout_s
        self.connected = asyncio.Event()
        self.kicked = False      # another connection subscribed with the same bot: don't fight it
        self.auth_error = ""     # bad credentials: retrying would only trip the subscribe rate limit
        self._inbound: InboundFn | None = None
        self._ws: Any = None
        self._task: asyncio.Task | None = None
        self._worker: asyncio.Task | None = None
        self._frames: asyncio.Queue[dict[str, Any]] = asyncio.Queue()
        self._acks: dict[str, asyncio.Future] = {}
        self._locks: dict[str, asyncio.Lock] = {}
        self._ctx: dict[str, tuple[str, float]] = {}  # peer -> (latest callback req_id, monotonic time)
        self._streams: dict[str, _Stream] = {}        # unfinished streams by id
        self._placeholder: dict[str, str] = {}        # peer -> "thinking…" stream waiting for the reply
        self._seen: OrderedDict[str, None] = OrderedDict()
        self._stopping = False

    # ---------------------------------------------------------------- lifecycle
    async def start(self, inbound: InboundFn) -> None:
        self._inbound = inbound
        self._stopping = False
        self._worker = asyncio.create_task(self._work(), name="wecom-dispatch")
        self._task = asyncio.create_task(self._run(), name="wecom-ws")

    async def stop(self) -> None:
        self._stopping = True
        for t in (self._task, self._worker):
            if t is not None:
                t.cancel()
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await t
        if self._ws is not None:
            with contextlib.suppress(Exception):
                await self._ws.close()

    async def _run(self) -> None:
        import websockets  # gateway extra

        backoff = 1.0
        while not (self._stopping or self.kicked or self.auth_error):
            since = time.monotonic()
            try:
                async with websockets.connect(self.url, ping_interval=None, close_timeout=5) as ws:
                    self._ws = ws
                    reader = asyncio.create_task(self._read(ws))
                    try:
                        await self._request({"cmd": "aibot_subscribe", "headers": {"req_id": _rid("aibot_subscribe")},
                                             "body": {"bot_id": self.bot_id, "secret": self.secret}})
                    except WeComError as exc:
                        self.auth_error = str(exc)
                        log.error("wecom subscribe rejected (%s); check WECOM_BOT_ID / WECOM_BOT_SECRET", exc)
                        reader.cancel()
                        break
                    log.info("wecom connected")
                    self.connected.set()
                    beat = asyncio.create_task(self._heartbeat(ws))
                    try:
                        await reader
                    finally:
                        beat.cancel()
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001 - network trouble: back off and reconnect
                log.warning("wecom connection failed: %s", exc)
            finally:
                self._ws = None
                self.connected.clear()
                self._fail_pending()
            if self._stopping or self.kicked or self.auth_error:
                break
            if time.monotonic() - since > 60:
                backoff = 1.0
            await asyncio.sleep(backoff)
            backoff = min(60.0, backoff * 2)

    async def _read(self, ws: Any) -> None:
        async for raw in ws:
            try:
                frame = json.loads(raw)
            except ValueError:
                continue
            if frame.get("cmd") in ("aibot_msg_callback", "aibot_event_callback"):
                self._frames.put_nowait(frame)  # handled off the reader so handlers may await acks
                continue
            fut = self._acks.pop(str((frame.get("headers") or {}).get("req_id", "")), None)
            if fut is not None and not fut.done():
                fut.set_result(frame)

    async def _heartbeat(self, ws: Any) -> None:
        missed = 0
        while True:
            await asyncio.sleep(self.heartbeat_s)
            try:
                await self._request({"cmd": "ping", "headers": {"req_id": _rid("ping")}})
                missed = 0
            except Exception:  # noqa: BLE001
                missed += 1
                if missed >= 2:
                    log.warning("wecom heartbeat lost; reconnecting")
                    await ws.close()
                    return

    def _fail_pending(self) -> None:
        for fut in self._acks.values():
            if not fut.done():
                fut.set_exception(ConnectionError("wecom connection closed"))
        self._acks.clear()

    async def _request(self, frame: dict[str, Any]) -> dict[str, Any]:
        ws = self._ws
        if ws is None:
            raise ConnectionError("wecom: not connected")
        rid = frame["headers"]["req_id"]
        fut = asyncio.get_running_loop().create_future()
        self._acks[rid] = fut
        try:
            await ws.send(json.dumps(frame, ensure_ascii=False))
            ack = await asyncio.wait_for(fut, self.ack_timeout_s)
        finally:
            if self._acks.get(rid) is fut:
                del self._acks[rid]
        if ack.get("errcode", 0) != 0:
            raise WeComError(ack.get("errcode"), ack.get("errmsg"))
        return ack

    async def _reply(self, req_id: str, body: dict[str, Any], cmd: str = "aibot_respond_msg") -> None:
        # acks are matched by req_id only, so replies to one callback must go out one at a time
        lock = self._locks.setdefault(req_id, asyncio.Lock())
        async with lock:
            await self._request({"cmd": cmd, "headers": {"req_id": req_id}, "body": body})

    # ---------------------------------------------------------------- inbound
    async def _work(self) -> None:
        while True:
            frame = await self._frames.get()
            try:
                await self._dispatch(frame)
            except Exception:
                log.exception("wecom: failed to handle %s", frame.get("cmd"))

    async def _dispatch(self, frame: dict[str, Any]) -> None:
        body = frame.get("body") or {}
        rid = str((frame.get("headers") or {}).get("req_id", ""))
        if frame.get("cmd") == "aibot_event_callback":
            etype = (body.get("event") or {}).get("eventtype")
            if etype == "disconnected_event":
                self.kicked = True
                log.error("wecom: another connection subscribed with this bot; this one stops (restart to take over)")
            elif etype == "enter_chat" and self.welcome:
                with contextlib.suppress(Exception):
                    await self._reply(rid, {"msgtype": "text", "text": {"content": self.welcome}},
                                      "aibot_respond_welcome_msg")
            return
        msgid = str(body.get("msgid") or "")
        if msgid:
            if msgid in self._seen:  # the platform may deliver a callback twice
                return
            self._seen[msgid] = None
            while len(self._seen) > 1000:
                self._seen.popitem(last=False)
        sender = str((body.get("from") or {}).get("userid", ""))
        group = body.get("chattype") == "group"
        peer = str(body.get("chatid") or sender) if group else sender
        if not peer:
            return
        self._ctx[peer] = (rid, time.monotonic())
        self._prune()
        if "*" not in self.allowed and sender not in self.allowed:
            code = next((c for c, uid in self.pending_pairs.items() if uid == sender), None)
            if code is None:
                code = f"{secrets.randbelow(1_000_000):06d}"
                self.pending_pairs[code] = sender
                log.warning("wecom: user %s wants access; approve with `coloop channels pair %s --channel wecom`",
                            sender, code)
            await self._new_message(peer, f"你还没有使用权限。请让 Coloop 的主人在网关上批准配对码：{code}", done=True)
            return
        text = extract_text(body, strip_mention=group)
        if text is None:
            await self._new_message(peer, "暂时只支持文字和语音消息。", done=True)
            return
        if not text.strip():
            return
        assert self._inbound is not None
        await self._inbound(Inbound("wecom", peer, sender, text, "group" if group else "dm", raw=body))

    def status(self) -> str:
        if self.auth_error:
            return f"auth failed: {self.auth_error}"
        if self.kicked:
            return "stopped: this bot connected elsewhere"
        return "connected" if self.connected.is_set() else "connecting"

    def approve_pairing(self, code: str) -> str | None:
        uid = self.pending_pairs.pop(code.strip(), None)
        if uid:
            self.allowed.add(uid)
        return uid

    def _prune(self) -> None:
        now = time.monotonic()
        for peer in [p for p, (_, at) in self._ctx.items() if now - at > REPLY_TTL_S]:
            del self._ctx[peer]
        if len(self._locks) > 1000:
            live = {rid for rid, _ in self._ctx.values()} | {s.req_id for s in self._streams.values()}
            for rid in [r for r, lk in self._locks.items() if r not in live and not lk.locked()]:
                del self._locks[rid]

    # ---------------------------------------------------------------- outbound
    def _live_req(self, peer: str) -> str | None:
        ctx = self._ctx.get(peer)
        return ctx[0] if ctx and time.monotonic() - ctx[1] < REPLY_TTL_S else None

    async def send(self, peer_id: str, msg: Outbound) -> str | None:
        if msg.kind == "typing":
            await self._typing(peer_id)
            return None
        if msg.kind == "final":  # proactive delivery (cron): not tied to a user message
            await self._push_markdown(peer_id, msg.text)
            return None
        if msg.kind == "edit" and msg.message_id:
            st = self._streams.get(msg.message_id)
            if st is None:  # already finished (or expired): only the last version is worth a new message
                return await self._new_message(peer_id, msg.text, True, *thinking(msg)) if msg.done else msg.message_id
            return await self._update(st, msg.text, msg.done, *thinking(msg))
        sid = self._placeholder.pop(peer_id, None)
        if sid and (st := self._streams.get(sid)) is not None:  # reuse the "thinking…" bubble
            st.placeholder = False
            return await self._update(st, msg.text, msg.done, *thinking(msg))
        return await self._new_message(peer_id, msg.text, msg.done, *thinking(msg))

    async def _typing(self, peer: str) -> None:
        if not self.thinking_text or any(s.peer == peer for s in self._streams.values()):
            return  # a reply is already on screen for this chat
        rid = self._live_req(peer)
        if rid is None:
            return
        st = self._make(peer, rid)
        st.placeholder = True
        self._placeholder[peer] = st.id
        st.content = self.render("", "", self.thinking_text, 0, False)
        try:
            await self._push(st, st.content, finish=False)
        except Exception as exc:  # noqa: BLE001
            log.debug("wecom typing failed: %s", exc)
            self._drop(st)

    def _make(self, peer: str, req_id: str) -> _Stream:
        st = _Stream(_rid("stream"), peer, req_id)
        self._streams[st.id] = st
        return st

    def _drop(self, st: _Stream) -> None:
        st.finished = True
        st.wake.set()
        self._streams.pop(st.id, None)
        if self._placeholder.get(st.peer) == st.id:
            del self._placeholder[st.peer]

    def render(self, text: str, reasoning: str, status: str, reasoning_ms: int, done: bool) -> str:
        """Stream content: the folded ``<think>`` block (recent tail of the reasoning) followed by the answer."""
        if not (self.show_thinking and reasoning):
            return text or status
        tail = reasoning[-self.thinking_tail_bytes:].lstrip()
        if done:
            secs = max(reasoning_ms / 1000, 0.1)
            think = f"{tail}\n\n已完成思考，用时 {secs:.1f} 秒"
            body = text or status
        else:
            think, body = f"{tail}\n\n{status}" if status else tail, text
        return f"<think>{think}</think>" + (f"\n\n{body}" if body else "")

    async def _new_message(self, peer: str, text: str, done: bool, reasoning: str = "", reasoning_ms: int = 0
                           ) -> str | None:
        rid = self._live_req(peer)
        if rid is None:  # nobody wrote in the last 24 h: only a proactive push is possible
            if done:
                await self._push_markdown(peer, self.render("", "", text, 0, True))
            return None
        return await self._update(self._make(peer, rid), text, done, reasoning, reasoning_ms)

    async def _update(self, st: _Stream, text: str, done: bool, reasoning: str = "", reasoning_ms: int = 0) -> str:
        thinking_now = not done and not text.strip()  # no answer yet: keep the "思考中…" status visible
        content = self.render(text, reasoning, self.thinking_text if thinking_now else "", reasoning_ms, done)
        st.content = content
        if st.expired:  # the platform has closed it; the final text goes into a fresh message
            self._drop(st)
            if done:
                await self._new_message(st.peer, text, True, reasoning, reasoning_ms)
            return st.id
        if not done:
            if st.pump is None or st.pump.done():
                st.pump = asyncio.create_task(self._pump(st))
            return st.id
        st.finished = True
        st.wake.set()
        if st.pump is not None:
            with contextlib.suppress(Exception):
                await st.pump
        try:
            chunks = split_bytes(content)
            await self._push(st, chunks[0], finish=True)
            for extra in chunks[1:]:
                await self._push(_Stream(_rid("stream"), st.peer, st.req_id), extra, finish=True)
        except WeComError as exc:  # e.g. the stream timed out server-side: fall back to a proactive push
            log.warning("wecom stream reply failed (%s); pushing instead", exc)
            await self._push_markdown(st.peer, content)
        finally:
            self._drop(st)
        return st.id

    async def _pump(self, st: _Stream) -> None:
        """Push the latest content of an unfinished stream, at most once per ``edit_interval_s``."""
        while not st.finished:
            wait = st.last_push + self.edit_interval_s - time.monotonic()
            if wait > 0:
                st.wake.clear()
                with contextlib.suppress(asyncio.TimeoutError):
                    await asyncio.wait_for(st.wake.wait(), wait)
                continue
            if st.content == st.sent or st.expired:
                return
            try:
                await self._push(st, split_bytes(st.content)[0], finish=False)
            except Exception as exc:  # noqa: BLE001 - the final update will retry
                log.debug("wecom stream refresh failed: %s", exc)
                return

    async def _push(self, st: _Stream, content: str, finish: bool) -> None:
        st.last_push = time.monotonic()
        if st.started is None:
            st.started = st.last_push
        await self._reply(st.req_id, {"msgtype": "stream", "stream": {"id": st.id, "finish": finish,
                                                                      "content": content}})
        st.sent = content

    async def _push_markdown(self, peer: str, text: str) -> None:
        for chunk in split_bytes(text):
            await self._request({"cmd": "aibot_send_msg", "headers": {"req_id": _rid("aibot_send_msg")},
                                 "body": {"chatid": peer, "msgtype": "markdown", "markdown": {"content": chunk}}})


def setup(api) -> None:
    cfg = api.config
    bot_id = os.environ.get(cfg.get("bot_id_env", "WECOM_BOT_ID"), "")
    secret = os.environ.get(cfg.get("secret_env", "WECOM_BOT_SECRET"), "")
    if not bot_id or not secret:
        raise RuntimeError("set WECOM_BOT_ID and WECOM_BOT_SECRET (企业微信智能机器人 → API 模式 → 长连接)")
    api.register_channel("wecom", WeComChannel(
        bot_id, secret,
        allow_from=list(cfg.get("allow_from") or []),
        url=str(cfg.get("url") or DEFAULT_URL),
        edit_interval_s=float(cfg.get("edit_interval_s", 2.5)),
        welcome=str(cfg.get("welcome") or ""),
        thinking_text=str(cfg.get("thinking_text", "思考中…")),
        show_thinking=bool(cfg.get("show_thinking", True)),
        thinking_tail_bytes=int(cfg.get("thinking_tail_bytes", 600)),
    ))
