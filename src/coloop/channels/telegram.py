"""Telegram channel: Bot API long polling (no public URL needed).

* Authorization: chat ids in ``allow_from`` are accepted; anyone else gets a 6-digit pairing code that the
  owner approves from the gateway (``channels.pair``), after which the chat is allowed.
* Streaming: the reply message is created once and edited at most every ``edit_interval_s``; texts over
  4096 chars are split.
* Approvals: risky tool calls arrive as a message with inline buttons (allow once / allow session / deny).
"""
from __future__ import annotations

import asyncio
import contextlib
import logging
import secrets
import time
from typing import Any

import httpx

from coloop.channels.base import ChannelAdapter, Inbound, InboundFn, Outbound

log = logging.getLogger("coloop.channels.telegram")
MAX_LEN = 4096


class TelegramChannel(ChannelAdapter):
    name = "telegram"
    supports_edit = True

    def __init__(self, token: str, allow_from: list[str] | None = None, api_base: str = "https://api.telegram.org",
                 client: httpx.AsyncClient | None = None, poll_timeout: int = 30, poll: bool = True):
        self.token = token
        self.allowed: set[str] = {str(x) for x in (allow_from or [])}
        self.api = f"{api_base.rstrip('/')}/bot{token}"
        self._client = client
        self.poll_timeout = poll_timeout
        self.poll_enabled = poll  # False: updates are fed via handle_update() (tests, webhook mode)
        self._offset = 0
        self._task: asyncio.Task | None = None
        self._inbound: InboundFn | None = None
        self.pending_pairs: dict[str, str] = {}  # code -> chat id
        self.on_callback: Any = None  # async (chat_id, data) -> str | None   (approval buttons)

    async def _call(self, method: str, **params: Any) -> Any:
        assert self._client is not None
        r = await self._client.post(f"{self.api}/{method}", json=params,
                                    timeout=self.poll_timeout + 10 if method == "getUpdates" else 15)
        data = r.json()
        if not data.get("ok"):
            raise RuntimeError(f"telegram {method}: {data.get('description', r.status_code)}")
        return data["result"]

    async def start(self, inbound: InboundFn) -> None:
        self._inbound = inbound
        if self._client is None:
            self._client = httpx.AsyncClient()
        if self.poll_enabled:
            self._task = asyncio.create_task(self._poll(), name="telegram-poll")

    async def stop(self) -> None:
        if self._task is not None:
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._task
        if self._client is not None:
            await self._client.aclose()

    async def _poll(self) -> None:
        backoff = 1.0
        while True:
            try:
                started = time.monotonic()
                updates = await self._call("getUpdates", offset=self._offset, timeout=self.poll_timeout,
                                           allowed_updates=["message", "callback_query"])
                backoff = 1.0
                if not updates and time.monotonic() - started < 1.0:
                    await asyncio.sleep(1.0)  # server ignored the long-poll timeout: don't spin
                for u in updates:
                    self._offset = max(self._offset, int(u["update_id"]) + 1)
                    await self.handle_update(u)
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001 - network hiccups: back off and keep polling
                log.warning("telegram poll failed: %s", exc)
                await asyncio.sleep(backoff)
                backoff = min(60.0, backoff * 2)

    async def handle_update(self, u: dict[str, Any]) -> None:
        if cq := u.get("callback_query"):
            chat = str(cq.get("message", {}).get("chat", {}).get("id", ""))
            note = None
            if chat in self.allowed and self.on_callback is not None:
                note = await self.on_callback(chat, str(cq.get("data") or ""))
            with contextlib.suppress(Exception):
                await self._call("answerCallbackQuery", callback_query_id=cq["id"], text=note or "")
            return
        m = u.get("message") or {}
        text = m.get("text")
        if not text:
            return
        chat = str(m["chat"]["id"])
        sender = str((m.get("from") or {}).get("id", chat))
        if chat not in self.allowed:
            code = next((c for c, cid in self.pending_pairs.items() if cid == chat), None)
            if code is None:
                code = f"{secrets.randbelow(1_000_000):06d}"
                self.pending_pairs[code] = chat
                log.warning("telegram: chat %s wants access; approve with pairing code %s", chat, code)
            await self.send(chat, Outbound(f"这个会话尚未授权。请让 Coloop 的主人在网关上批准配对码：{code}"))
            return
        ptype = "dm" if m["chat"].get("type") == "private" else "group"
        assert self._inbound is not None
        await self._inbound(Inbound("telegram", chat, sender, text, ptype, raw=m))

    def approve_pairing(self, code: str) -> str | None:
        chat = self.pending_pairs.pop(code.strip(), None)
        if chat:
            self.allowed.add(chat)
        return chat

    async def send(self, peer_id: str, msg: Outbound) -> str | None:
        if msg.kind == "typing":
            with contextlib.suppress(Exception):
                await self._call("sendChatAction", chat_id=peer_id, action="typing")
            return None
        text = msg.text or "…"
        markup = None
        if msg.buttons:
            markup = {"inline_keyboard": [[{"text": label, "callback_data": data} for label, data in msg.buttons]]}
        if msg.kind == "edit" and msg.message_id:
            with contextlib.suppress(RuntimeError):  # "message is not modified" etc.
                await self._call("editMessageText", chat_id=peer_id, message_id=int(msg.message_id),
                                 text=text[:MAX_LEN])
            return msg.message_id
        first_id = None
        for i in range(0, len(text), MAX_LEN):
            params: dict[str, Any] = {"chat_id": peer_id, "text": text[i:i + MAX_LEN]}
            if markup and i + MAX_LEN >= len(text):
                params["reply_markup"] = markup
            res = await self._call("sendMessage", **params)
            first_id = first_id or str(res["message_id"])
        return first_id
