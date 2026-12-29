"""Async WebSocket client for the gateway protocol (CLI ``--remote``, ``gateway status``, tests)."""
from __future__ import annotations

import asyncio
import contextlib
import json
import logging
import uuid
from collections.abc import Awaitable, Callable
from typing import Any

import websockets

from coloop import __version__
from coloop.gateway.protocol import PROTOCOL_VERSION

log = logging.getLogger("coloop.gateway.client")
EventHandler = Callable[[dict[str, Any]], Awaitable[None] | None]


class GatewayError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(f"{code}: {message}")
        self.code = code
        self.message = message


class GatewayClient:
    def __init__(self, url: str, token: str, name: str = "cli"):
        self.url = url
        self.token = token
        self.name = name
        self.hello: dict[str, Any] = {}
        self._ws: Any = None
        self._pending: dict[str, asyncio.Future] = {}
        self._handlers: list[EventHandler] = []
        self._reader: asyncio.Task | None = None
        self.events: asyncio.Queue[dict[str, Any]] = asyncio.Queue()
        self.closed = asyncio.Event()
        self._tasks: set[asyncio.Task] = set()

    def on_event(self, handler: EventHandler) -> None:
        self._handlers.append(handler)

    async def connect(self, timeout: float = 10.0) -> dict[str, Any]:
        self._ws = await asyncio.wait_for(websockets.connect(self.url, max_size=16 * 1024 * 1024), timeout)
        rid = "c1"
        await self._ws.send(json.dumps({"type": "req", "id": rid, "method": "connect", "params": {
            "token": self.token, "client": {"name": self.name, "version": __version__}, "protocol": PROTOCOL_VERSION}}))
        while True:  # events may arrive before our response; keep them
            frame = json.loads(await asyncio.wait_for(self._ws.recv(), timeout))
            if frame.get("type") == "res" and frame.get("id") == rid:
                break
            if frame.get("type") == "event":
                await self.events.put(frame)
        if not frame.get("ok"):
            err = frame.get("error") or {}
            with contextlib.suppress(Exception):
                await self._ws.close()
            raise GatewayError(err.get("code", "error"), err.get("message", "connect failed"))
        self.hello = frame.get("payload") or {}
        self._reader = asyncio.create_task(self._read())
        return self.hello

    async def _read(self) -> None:
        try:
            async for raw in self._ws:
                frame = json.loads(raw)
                if frame.get("type") == "res":
                    fut = self._pending.pop(frame.get("id"), None)
                    if fut is not None and not fut.done():
                        fut.set_result(frame)
                elif frame.get("type") == "event":
                    await self.events.put(frame)
                    for h in self._handlers:
                        self._dispatch(h, frame)
        except websockets.ConnectionClosed:
            pass
        finally:
            self.closed.set()
            for fut in self._pending.values():
                if not fut.done():
                    fut.set_exception(GatewayError("closed", "connection closed"))
            self._pending.clear()

    def _dispatch(self, handler: EventHandler, frame: dict[str, Any]) -> None:
        """Run a handler without blocking the reader: a handler may itself call ``request()``,
        whose response only arrives once the reader keeps reading. Async handlers become tasks
        (created in arrival order, so per-handler ordering is preserved); errors are logged."""
        try:
            r = handler(frame)
        except Exception:
            log.exception("gateway event handler failed")
            return
        if asyncio.iscoroutine(r):
            task = asyncio.ensure_future(r)
            self._tasks.add(task)
            task.add_done_callback(self._handler_done)

    def _handler_done(self, task: asyncio.Task) -> None:
        self._tasks.discard(task)
        if not task.cancelled() and task.exception() is not None:
            log.error("gateway event handler failed: %r", task.exception())

    async def request(self, method: str, params: dict[str, Any] | None = None, timeout: float | None = 30.0) -> Any:
        if self._ws is None or self.closed.is_set():
            raise GatewayError("closed", "not connected")
        rid = uuid.uuid4().hex[:12]
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        self._pending[rid] = fut
        await self._ws.send(json.dumps({"type": "req", "id": rid, "method": method, "params": params or {}},
                                       ensure_ascii=False))
        frame = await asyncio.wait_for(fut, timeout)
        if not frame.get("ok"):
            err = frame.get("error") or {}
            raise GatewayError(err.get("code", "error"), err.get("message", ""))
        return frame.get("payload")

    async def close(self) -> None:
        if self._ws is not None:
            with contextlib.suppress(Exception):
                await self._ws.close()
        if self._reader is not None:
            with contextlib.suppress(Exception):
                await self._reader


def ws_url(host: str, port: int) -> str:
    h = "127.0.0.1" if host in ("0.0.0.0", "::", "") else host
    return f"ws://{h}:{port}/ws"
