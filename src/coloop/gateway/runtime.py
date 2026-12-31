"""Gateway runtime: the one authority over sessions, runs, queues, approvals and event fan-out.

Transport-agnostic: a ``Connection`` is anything with ``id`` and ``async send(frame)``; the FastAPI
WebSocket endpoint (``gateway/app.py``) and tests both plug in here.

Queue modes for a message arriving while the session is busy:

* ``followup`` (default): run after the current run finishes, in arrival order;
* ``steer``: injected into the current run at its next safe point (before the next model call);
* ``collect``: buffered; merged into one message on ``chat.flush`` or after ``collect_window_s`` of quiet;
* ``interrupt``: abort the current run, then run this message next.
"""
from __future__ import annotations

import asyncio
import contextvars
import logging
import time
import uuid
from collections import deque
from dataclasses import dataclass, field
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, Protocol

from coloop import __version__
from coloop.core.events import RunAborted, RunFailed, RunFinished
from coloop.core.loop import AgentLoop, RunContext, restore_session
from coloop.gateway.protocol import (
    PROTOCOL_VERSION,
    QUEUE_MODES,
    SERVER_NAME,
    ProtocolError,
    agent_payload,
    event_frame,
    history_items,
)
from coloop.llm.router import ModelRouter
from coloop.security.policy import PERMISSION_MODES, normalize_mode
from coloop.tools.approval import ALLOW_ONCE, ALLOW_SESSION, DENY, ApprovalRequest

log = logging.getLogger("coloop.gateway")

# session of the run currently executing in this task (tool calls inherit it), for clarify routing
_current_session: contextvars.ContextVar[str | None] = contextvars.ContextVar("coloop_session", default=None)


class Connection(Protocol):
    id: str

    async def send(self, frame: dict[str, Any]) -> None: ...


@dataclass
class ClientInfo:
    conn: Connection
    name: str = "client"
    version: str = ""
    subscriptions: set[str] = field(default_factory=set)
    connected_at: float = field(default_factory=time.time)


@dataclass
class _Queued:
    run_id: str
    text: str


@dataclass
class SessionRuntime:
    key: str
    rc: RunContext
    queue: deque[_Queued] = field(default_factory=deque)
    collect: list[str] = field(default_factory=list)
    collect_timer: asyncio.TimerHandle | None = None
    current_run: str | None = None
    abort: asyncio.Event | None = None
    worker: asyncio.Task | None = None
    wake: asyncio.Event = field(default_factory=asyncio.Event)

    @property
    def status(self) -> str:
        return "running" if self.current_run else ("queued" if self.queue else "idle")


@dataclass
class _Pending:
    kind: str  # approval | clarify
    session_key: str
    payload: dict[str, Any]
    future: asyncio.Future


def _now() -> str:
    return datetime.now(UTC).isoformat()


class Gateway:
    def __init__(
        self,
        loop: AgentLoop,
        *,
        workspace: Path,
        provider_factory: Any = None,
        model_lister: Any = None,
        max_concurrent_runs: int = 4,
        collect_window_s: float = 4.0,
    ):
        self.loop = loop
        self.workspace = workspace.resolve()
        self.provider_factory = provider_factory
        self.model_lister = model_lister
        self.collect_window_s = collect_window_s
        self.clients: dict[str, ClientInfo] = {}
        self.sessions: dict[str, SessionRuntime] = {}
        self.pending: dict[str, _Pending] = {}
        self.runs: dict[str, asyncio.Future] = {}  # run_id -> final summary
        self._idem: dict[str, dict[str, Any]] = {}
        self._seq = 0
        self._slots = asyncio.Semaphore(max_concurrent_runs)
        self.started_at = time.time()
        self.draining = False
        self.scheduler: Any = None  # cron.scheduler.CronScheduler
        self.channels: Any = None  # channels.router.ChannelRouter
        if loop.approvals is not None:
            loop.approvals.handler = self._approval_handler
        loop.clarify_handler = self._clarify_handler

    # ------------------------------------------------------------------ connections
    def attach(self, conn: Connection, name: str = "client", version: str = "") -> ClientInfo:
        """Register a client. Call ``announce()`` after the connect response has been sent."""
        info = ClientInfo(conn, name, version)
        self.clients[conn.id] = info
        return info

    async def announce(self) -> None:
        await self._broadcast_all("presence", self._presence())

    async def detach(self, conn: Connection) -> None:
        if self.clients.pop(conn.id, None) is not None:
            await self._broadcast_all("presence", self._presence())

    def _presence(self) -> dict[str, Any]:
        return {"clients": [{"id": c.conn.id, "name": c.name} for c in self.clients.values()]}

    def hello(self) -> dict[str, Any]:
        return {"server": SERVER_NAME, "version": __version__, "protocol": PROTOCOL_VERSION, "agents": ["main"],
                "model": self.loop.config.model.primary, "permissionMode": self._default_mode(),
                "workspace": str(self.workspace), "queueModes": list(QUEUE_MODES)}

    # ------------------------------------------------------------------ event fan-out
    def _next_seq(self) -> int:
        self._seq += 1
        return self._seq

    async def _send(self, info: ClientInfo, frame: dict[str, Any]) -> None:
        try:
            await info.conn.send(frame)
        except Exception:
            log.debug("send to %s failed", info.conn.id, exc_info=True)

    async def _broadcast(self, session_key: str, event: str, payload: dict[str, Any]) -> None:
        frame = event_frame(event, payload, self._next_seq())
        targets = [c for c in self.clients.values() if session_key in c.subscriptions]
        await asyncio.gather(*(self._send(c, frame) for c in targets))

    async def _broadcast_all(self, event: str, payload: dict[str, Any]) -> None:
        frame = event_frame(event, payload, self._next_seq())
        await asyncio.gather(*(self._send(c, frame) for c in list(self.clients.values())))

    async def _session_changed(self, rt: SessionRuntime) -> None:
        await self._broadcast_all("session", {"sessionKey": rt.key, "status": rt.status,
                                              "queued": len(rt.queue), "collecting": len(rt.collect)})

    # ------------------------------------------------------------------ sessions
    def _default_mode(self) -> str:
        return normalize_mode(self.loop.config.permissions.mode)

    def _runtime(self, key: str | None, create: bool = True) -> SessionRuntime:
        if not key:
            raise ProtocolError("bad_request", "sessionKey is required")
        rt = self.sessions.get(key)
        if rt is not None:
            return rt
        store = self.loop.store
        rc = RunContext(run_id="", session_id=key, workspace=self.workspace, permission_mode=self._default_mode())
        if store is not None and store.get_session(key) is not None:
            restore_session(store, rc)
        elif not create:
            raise ProtocolError("not_found", f"unknown session {key}")
        rt = SessionRuntime(key, rc)
        self.sessions[key] = rt
        return rt

    def _resolve_key(self, key: str | None) -> str | None:
        """Accept a full id or an unambiguous stored prefix."""
        if not key or key in self.sessions or self.loop.store is None:
            return key
        info = self.loop.store.find_session(key)
        return info.id if info else key

    # ------------------------------------------------------------------ chat
    async def chat_send(self, client: ClientInfo | None, params: dict[str, Any]) -> dict[str, Any]:
        if self.draining:
            raise ProtocolError("draining", "gateway is shutting down")
        text = str(params.get("text") or "").strip()
        if not text:
            raise ProtocolError("bad_request", "text is required")
        mode = params.get("mode") or "followup"
        if mode not in QUEUE_MODES:
            raise ProtocolError("bad_request", f"mode must be one of {', '.join(QUEUE_MODES)}")
        idem = params.get("idempotencyKey")
        if idem and idem in self._idem:
            return {**self._idem[idem], "duplicate": True}
        key = self._resolve_key(params.get("sessionKey")) or uuid.uuid4().hex
        rt = self._runtime(key)
        if client is not None:
            client.subscriptions.add(key)

        busy = rt.current_run is not None
        result: dict[str, Any] = {"sessionKey": key, "acceptedAt": _now(), "mode": mode}
        if mode == "steer" and busy:
            rt.rc.inbox.append(text)
            result.update(runId=rt.current_run, steered=True)
        elif mode == "collect":
            rt.collect.append(text)
            self._arm_collect(rt)
            result.update(collected=len(rt.collect))
        else:
            item = _Queued(uuid.uuid4().hex, text)
            self.runs[item.run_id] = asyncio.get_running_loop().create_future()
            if mode == "interrupt":
                rt.queue.appendleft(item)
                if busy and rt.abort is not None:
                    rt.abort.set()
            else:
                rt.queue.append(item)
            result.update(runId=item.run_id, queued=len(rt.queue) - 1 if not busy else len(rt.queue))
            self._ensure_worker(rt)
        if idem:
            self._idem[idem] = result
        await self._session_changed(rt)
        return result

    def _arm_collect(self, rt: SessionRuntime) -> None:
        if rt.collect_timer is not None:
            rt.collect_timer.cancel()
        loop = asyncio.get_running_loop()
        rt.collect_timer = loop.call_later(
            self.collect_window_s, lambda: asyncio.ensure_future(self.flush_collect(rt.key)))

    async def flush_collect(self, key: str) -> dict[str, Any]:
        rt = self._runtime(key, create=False)
        if rt.collect_timer is not None:
            rt.collect_timer.cancel()
            rt.collect_timer = None
        if not rt.collect:
            return {"sessionKey": key, "runId": None}
        text = "\n\n".join(rt.collect)
        rt.collect.clear()
        item = _Queued(uuid.uuid4().hex, text)
        self.runs[item.run_id] = asyncio.get_running_loop().create_future()
        rt.queue.append(item)
        self._ensure_worker(rt)
        await self._session_changed(rt)
        return {"sessionKey": key, "runId": item.run_id, "merged": text.count("\n\n") + 1}

    def _ensure_worker(self, rt: SessionRuntime) -> None:
        rt.wake.set()
        if rt.worker is None or rt.worker.done():
            rt.worker = asyncio.create_task(self._worker(rt), name=f"session-{rt.key[:8]}")

    async def _worker(self, rt: SessionRuntime) -> None:
        """One worker per session: runs are strictly sequential within a session."""
        while rt.queue:
            item = rt.queue.popleft()
            async with self._slots:  # global concurrency cap across sessions
                await self._execute(rt, item)

    async def _execute(self, rt: SessionRuntime, item: _Queued) -> None:
        rt.current_run = item.run_id
        rt.abort = asyncio.Event()
        rt.rc.run_id = item.run_id
        rt.rc.permission_mode = rt.rc.permission_mode or self._default_mode()
        await self._session_changed(rt)
        token = _current_session.set(rt.key)
        summary: dict[str, Any] = {"runId": item.run_id, "sessionKey": rt.key, "status": "aborted", "text": ""}
        try:
            async for ev in self.loop.run(rt.rc, item.text, abort=rt.abort):
                name, payload = agent_payload(ev, rt.key)
                await self._broadcast(rt.key, name, payload)
                if isinstance(ev, RunFinished):
                    summary.update(status="ok", text=ev.text, usage=ev.usage)
                elif isinstance(ev, RunFailed):
                    summary.update(status="error", error=ev.error)
                elif isinstance(ev, RunAborted):
                    summary.update(status="aborted")
        except Exception as exc:
            log.exception("run %s crashed", item.run_id)
            summary.update(status="error", error=f"{type(exc).__name__}: {exc}")
            await self._broadcast(rt.key, "agent", {"runId": item.run_id, "sessionKey": rt.key,
                                                    "stream": "lifecycle", "phase": "error",
                                                    "error": summary["error"]})
        finally:
            _current_session.reset(token)
            rt.rc.inbox.clear()  # steer text that never reached a safe point is dropped with the run
            rt.current_run = None
            rt.abort = None
            fut = self.runs.get(item.run_id)
            if fut is not None and not fut.done():
                fut.set_result(summary)
            await self._session_changed(rt)

    async def chat_abort(self, params: dict[str, Any]) -> dict[str, Any]:
        rt = self._runtime(self._resolve_key(params.get("sessionKey")), create=False)
        dropped = 0
        if params.get("clearQueue"):
            dropped = len(rt.queue)
            for it in rt.queue:
                fut = self.runs.get(it.run_id)
                if fut is not None and not fut.done():
                    fut.set_result({"runId": it.run_id, "sessionKey": rt.key, "status": "cancelled", "text": ""})
            rt.queue.clear()
        aborted = rt.current_run
        if rt.abort is not None:
            rt.abort.set()
        await self._session_changed(rt)
        return {"aborted": aborted, "dropped": dropped}

    async def wait_run(self, run_id: str, timeout: float | None = None) -> dict[str, Any]:
        fut = self.runs.get(run_id)
        if fut is None:
            raise ProtocolError("not_found", f"unknown run {run_id}")
        try:
            return await asyncio.wait_for(asyncio.shield(fut), timeout)
        except TimeoutError:
            return {"runId": run_id, "status": "running"}

    def history(self, key: str) -> dict[str, Any]:
        rt = self._runtime(self._resolve_key(key), create=False)
        rc = rt.rc
        pending = [p.payload for p in self.pending.values() if p.session_key == rt.key]
        info = self.loop.store.get_session(rt.key) if self.loop.store is not None else None
        return {
            "sessionKey": rt.key, "title": info.title if info else "", "items": history_items(rc.history),
            "status": rt.status, "currentRun": rt.current_run, "queued": len(rt.queue),
            "pending": pending, "todos": rc.todos, "stateVersion": len(rc.history),
            "usage": dict(rc.totals), "contextTokens": self.loop.context_tokens(rc),
            "window": self.loop.window(rc), "permissionMode": rc.permission_mode,
            "compacted": rc.checkpoint.covered if rc.checkpoint else 0,
        }

    def list_sessions(self, limit: int = 50) -> list[dict[str, Any]]:
        out: dict[str, dict[str, Any]] = {}
        if self.loop.store is not None:
            for si in self.loop.store.list_sessions(limit=limit):
                out[si.id] = {"sessionKey": si.id, "title": si.title or "", "updatedAt": si.updated_at,
                              "messages": si.message_count, "workspace": si.workspace, "status": "idle"}
        for key, rt in self.sessions.items():
            row = out.setdefault(key, {"sessionKey": key, "title": "", "updatedAt": _now(),
                                       "messages": len(rt.rc.history), "workspace": str(self.workspace)})
            row["status"] = rt.status
        return sorted(out.values(), key=lambda r: r["updatedAt"], reverse=True)[:limit]

    async def delete_session(self, key: str) -> None:
        rt = self.sessions.pop(key, None)
        if rt is not None and rt.abort is not None:
            rt.abort.set()
        if self.loop.store is not None:
            self.loop.store.delete_session(key)
        if self.loop.approvals is not None:
            self.loop.approvals.reset_session(key)
        await self._broadcast_all("session", {"sessionKey": key, "status": "deleted"})

    async def compact(self, key: str, guidance: str | None) -> dict[str, Any]:
        rt = self._runtime(self._resolve_key(key), create=False)
        if rt.current_run:
            raise ProtocolError("busy", "session is running; compact after it finishes")
        before = self.loop.context_tokens(rt.rc)
        cp = await self.loop.compact(rt.rc, guidance=guidance)
        if cp is None:
            return {"compacted": False}
        after = self.loop.context_tokens(rt.rc)
        await self._broadcast(rt.key, "compaction", {"sessionKey": rt.key, "runId": None,
                                                     "beforeTokens": before, "afterTokens": after})
        return {"compacted": True, "covered": cp.covered, "beforeTokens": before, "afterTokens": after}

    # ------------------------------------------------------------------ approvals / clarify
    def _root_session(self, session_id: str) -> str:
        mgr = getattr(self.loop, "subagents", None)
        return mgr.root_session(session_id) if mgr is not None else session_id

    async def _approval_handler(self, req: ApprovalRequest) -> str:
        # a sub-agent's approval surfaces in the session the user is actually watching
        key = self._root_session(req.session_id)
        payload = {"approvalId": req.id, "sessionKey": key, "runId": req.run_id, "callId": req.call_id,
                   "tool": req.tool, "command": req.command, "summary": req.summary, "reason": req.reason,
                   "rule": req.rule, "options": list(req.options)}
        if key != req.session_id:
            payload["subSession"] = req.session_id
            payload["summary"] = f"[子任务] {req.summary}"
        answer = await self._ask("approval", req.id, key, payload)
        return answer if answer in (ALLOW_ONCE, ALLOW_SESSION) else DENY

    async def _clarify_handler(self, question: str, options: list[str]) -> str | None:
        key = _current_session.get()
        if key is None:
            return None
        cid = uuid.uuid4().hex[:12]
        payload = {"clarifyId": cid, "sessionKey": key, "question": question, "options": options}
        try:
            return await asyncio.wait_for(self._ask("clarify", cid, key, payload),
                                          timeout=self.loop.config.permissions.approval_timeout_s)
        except TimeoutError:
            return None

    async def _ask(self, kind: str, pid: str, key: str, payload: dict[str, Any]) -> Any:
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        self.pending[pid] = _Pending(kind, key, payload, fut)
        rt = self.sessions.get(key)
        abort = rt.abort if rt is not None else None
        await self._broadcast(key, kind, {**payload, "phase": "request"})
        waiters = {fut}
        abort_task = asyncio.ensure_future(abort.wait()) if abort is not None else None
        if abort_task is not None:
            waiters.add(abort_task)
        try:
            await asyncio.wait(waiters, return_when=asyncio.FIRST_COMPLETED)
            answer = fut.result() if fut.done() else None  # aborted while waiting → deny / no answer
        finally:
            if abort_task is not None:
                abort_task.cancel()
            self.pending.pop(pid, None)
            if not fut.done():
                fut.cancel()
        await self._broadcast(key, kind, {**payload, "phase": "resolved", "answer": answer})
        return answer

    def respond(self, kind: str, pid: str, answer: Any) -> None:
        p = self.pending.get(pid)
        if p is None or p.kind != kind:
            raise ProtocolError("not_found", f"no pending {kind} {pid} (already answered or expired)")
        if kind == "approval" and answer not in p.payload.get("options", ()):
            raise ProtocolError("bad_request", f"choice must be one of {p.payload.get('options')}")
        if not p.future.done():
            p.future.set_result(answer)

    # ------------------------------------------------------------------ config / models
    def config_view(self) -> dict[str, Any]:
        cfg = self.loop.config
        return {
            "model": {"primary": cfg.model.primary, "fallback": list(cfg.model.fallback)},
            "permissions": {"mode": self._default_mode(), "modes": PERMISSION_MODES,
                            "approvalTimeoutS": cfg.permissions.approval_timeout_s},
            "context": cfg.context.model_dump(), "memory": cfg.memory.model_dump(),
            "skills": cfg.skills.model_dump(), "agent": cfg.agent.model_dump(),
            "gateway": {"bind": cfg.gateway.bind, "port": cfg.gateway.port, "token": "***"},
            "workspace": str(self.workspace),
        }

    async def config_set(self, params: dict[str, Any]) -> dict[str, Any]:
        key, value = params.get("key"), params.get("value")
        cfg = self.loop.config
        if key == "model.primary":
            self.switch_model(str(value))
        elif key == "permissions.mode":
            mode = str(value).lower().replace("-", "_")
            if mode not in PERMISSION_MODES:
                raise ProtocolError("bad_request", f"mode must be one of {', '.join(PERMISSION_MODES)}")
            cfg.permissions.mode = mode
            sk = params.get("sessionKey")
            targets = [self._runtime(sk)] if sk else list(self.sessions.values())
            for rt in targets:
                rt.rc.permission_mode = mode  # frozen per run: applies from the next run
        else:
            raise ProtocolError("bad_request", "settable keys: model.primary, permissions.mode")
        if params.get("persist"):
            from coloop.config import load_config, save_config

            disk = load_config()
            disk.model.primary = cfg.model.primary
            disk.permissions.mode = cfg.permissions.mode
            save_config(disk)
        view = self.config_view()
        await self._broadcast_all("gateway", {"phase": "config", "config": view})
        return view

    def switch_model(self, spec: str) -> None:
        from coloop.llm.providers import ProviderConfigError, make_provider, resolve_spec

        spec = resolve_spec(spec, self.loop.config.model.primary)
        factory = self.provider_factory or make_provider
        try:
            provider = factory(spec)
        except ProviderConfigError as exc:
            raise ProtocolError("bad_request", str(exc)) from exc
        old = self.loop.router
        self.loop.router = ModelRouter(primary=(spec, provider), fallback=[f for f in old.fallback if f[0] != spec],
                                       max_retries=old.max_retries, backoff_base=old.backoff_base)
        self.loop.config.model.primary = spec

    async def models(self) -> list[dict[str, Any]]:
        from coloop.llm.providers import known_models, list_models, provider_name

        spec = self.loop.config.model.primary
        lister = self.model_lister or (lambda s: list_models(s, timeout=8))
        try:
            models = await asyncio.wait_for(lister(spec), timeout=10)
        except Exception:  # noqa: BLE001
            models = None
        models = models or known_models(spec)
        prov = provider_name(spec)
        out = [{"spec": f"{prov}:{m.id}", "id": m.id, "description": m.description,
                "contextLength": m.context_length, "current": f"{prov}:{m.id}" == spec} for m in models]
        if not any(o["current"] for o in out):
            out.insert(0, {"spec": spec, "id": spec.split(":", 1)[-1], "description": "", "contextLength": None,
                           "current": True})
        return out

    # ------------------------------------------------------------------ status / lifecycle
    def status(self) -> dict[str, Any]:
        return {
            "server": SERVER_NAME, "version": __version__, "uptimeS": round(time.time() - self.started_at, 1),
            "clients": len(self.clients), "draining": self.draining, "model": self.loop.config.model.primary,
            "sessions": {k: {"status": rt.status, "queued": len(rt.queue)} for k, rt in self.sessions.items()
                         if rt.status != "idle"},
            "pending": len(self.pending),
        }

    async def start_services(self, tick_s: float = 15.0, run_timeout_s: float = 900.0) -> None:
        """Start cron + channels and fire ``gateway_start`` hooks (called from the app lifespan)."""
        if self.loop.cron is not None and self.scheduler is None:
            from coloop.cron.scheduler import CronScheduler

            self.scheduler = CronScheduler(self.loop, self.loop.cron, deliver=self._deliver, observer=self._cron_event,
                                           tick_s=tick_s, run_timeout_s=run_timeout_s, workspace=self.workspace)
            self.scheduler.start()
        if self.channels is not None:
            await self.channels.start()
        if self.loop.hooks is not None:
            await self.loop.hooks.call("gateway_start", {"workspace": str(self.workspace)})

    async def _deliver(self, job: Any, text: str) -> str | None:
        d = job.delivery or {}
        if self.channels is None:
            raise RuntimeError("no channels are enabled for delivery")
        return await self.channels.deliver(str(d.get("channel")), str(d.get("peer_id") or "default"), text)

    async def _cron_event(self, phase: str, payload: dict[str, Any]) -> None:
        await self._broadcast_all("cron", {"phase": phase, **payload})

    async def shutdown(self, grace_s: float = 10.0) -> None:
        """Stop accepting work, let running turns finish within ``grace_s``, then abort the rest."""
        self.draining = True
        await self._broadcast_all("gateway", {"phase": "draining"})
        if self.scheduler is not None:
            await self.scheduler.stop(grace_s=min(grace_s, 5))
        if self.channels is not None:
            await self.channels.stop()
        if self.loop.hooks is not None:
            await self.loop.hooks.call("gateway_stop", {})
        workers = [rt.worker for rt in self.sessions.values() if rt.worker and not rt.worker.done()]
        for rt in self.sessions.values():
            rt.queue.clear()
            if rt.collect_timer is not None:
                rt.collect_timer.cancel()
        if workers:
            _, still = await asyncio.wait(workers, timeout=grace_s)
            for rt in self.sessions.values():
                if rt.abort is not None:
                    rt.abort.set()
            if still:
                await asyncio.wait(still, timeout=5)
        for fut in self.runs.values():
            if not fut.done():
                fut.set_result({"status": "cancelled"})
        await self._broadcast_all("gateway", {"phase": "stop"})


async def dispatch(gw: Gateway, client: ClientInfo, method: str, params: dict[str, Any]) -> Any:
    """Route one request (everything except ``connect``) to the gateway."""
    if method == "health":
        return {"ok": True}
    if method == "status":
        return gw.status()
    if method == "chat.send":
        return await gw.chat_send(client, params)
    if method == "chat.abort":
        return await gw.chat_abort(params)
    if method == "chat.flush":
        return await gw.flush_collect(gw._resolve_key(params.get("sessionKey")) or "")
    if method == "chat.history":
        key = gw._resolve_key(params.get("sessionKey")) or ""
        client.subscriptions.add(key)
        return gw.history(key)
    if method == "sessions.subscribe":
        key = gw._resolve_key(params.get("sessionKey")) or ""
        gw._runtime(key, create=False)
        client.subscriptions.add(key)
        return {"sessionKey": key}
    if method == "sessions.list":
        return {"sessions": gw.list_sessions(int(params.get("limit") or 50))}
    if method in ("sessions.create", "sessions.reset"):
        key = uuid.uuid4().hex
        gw._runtime(key)
        client.subscriptions.add(key)
        return {"sessionKey": key}
    if method == "sessions.delete":
        await gw.delete_session(gw._resolve_key(params.get("sessionKey")) or "")
        return {}
    if method == "sessions.compact":
        return await gw.compact(params.get("sessionKey") or "", params.get("guidance"))
    if method == "agent.wait":
        t = params.get("timeoutMs")
        return await gw.wait_run(str(params.get("runId") or ""), t / 1000 if t else None)
    if method == "approval.respond":
        gw.respond("approval", str(params.get("approvalId") or ""), params.get("choice"))
        return {}
    if method == "approval.list_pending":
        return {"pending": [p.payload for p in gw.pending.values() if p.kind == "approval"]}
    if method == "clarify.respond":
        gw.respond("clarify", str(params.get("clarifyId") or ""), params.get("answer"))
        return {}
    if method == "config.get":
        return gw.config_view()
    if method == "config.set":
        return await gw.config_set(params)
    if method == "models.list":
        return {"models": await gw.models()}
    if method == "skills.list":
        reg = gw.loop.skills
        if reg is None:
            return {"skills": [], "enabled": False}
        reg.scan(set(gw.loop.registry.names()))
        return {"enabled": True, "skills": [
            {"name": s.name, "description": s.description, "source": s.source, "available": s.available,
             "missingTools": s.missing_tools, "path": str(s.path)} for s in reg.skills.values()],
            "errors": list(reg.errors)}
    if method == "skills.view":
        reg = gw.loop.skills
        s = reg.get(str(params.get("name") or "")) if reg is not None else None
        if s is None:
            raise ProtocolError("not_found", "unknown skill")
        return {"name": s.name, "body": s.body(), "files": s.files(), "source": s.source}
    if method == "memory.list":
        mem = gw.loop.memory
        if mem is None:
            return {"enabled": False}
        return {"enabled": True, "root": str(mem.root), "stats": mem.stats(), "entries": [
            {"target": t, "content": e.content, "origin": e.origin, "importance": e.importance,
             "created": e.created.isoformat() if e.created else None}
            for t in ("user", "memory") for e in mem.entries(t)]}
    if method == "memory.search":
        mem = gw.loop.memory
        if mem is None:
            return {"results": []}
        return {"results": [
            {"content": r.entry.content, "origin": r.entry.origin, "file": r.entry.path.name, "score": round(r.score, 3)}
            for r in mem.search(str(params.get("query") or ""), int(params.get("k") or 10))]}
    if method.startswith("cron."):
        return await _cron(gw, method, params)
    if method == "plugins.list":
        pm = getattr(gw.loop, "plugins", None)
        return {"plugins": [dict(p.__dict__) for p in (pm.plugins if pm else [])],
                "hookErrors": list(pm.hooks.errors[-20:]) if pm else []}
    if method == "channels.list":
        ch = gw.channels
        out = []
        for name, a in (ch.adapters.items() if ch else []):
            row = {"name": name, "edit": a.supports_edit}
            if callable(getattr(a, "status", None)):
                row["status"] = str(a.status())
            if hasattr(a, "pending_pairs"):
                row["pendingPairs"] = [{"code": c, "chat": chat} for c, chat in a.pending_pairs.items()]
                row["allowed"] = sorted(a.allowed)
            out.append(row)
        return {"channels": out}
    if method == "channels.pair":
        a = gw.channels.adapters.get(str(params.get("channel") or "telegram")) if gw.channels else None
        if a is None or not hasattr(a, "approve_pairing"):
            raise ProtocolError("not_found", "channel does not support pairing")
        chat = a.approve_pairing(str(params.get("code") or ""))
        if chat is None:
            raise ProtocolError("not_found", "unknown pairing code")
        return {"approved": chat}
    raise ProtocolError("unknown_method", f"unknown method {method!r}")



async def _cron(gw: Gateway, method: str, params: dict[str, Any]) -> Any:
    from coloop.cron.schedule import ScheduleError

    cron = gw.loop.cron
    if cron is None:
        raise ProtocolError("unavailable", "cron is disabled (needs session storage)")
    if method == "cron.list":
        running = set(gw.scheduler.running) if gw.scheduler else set()
        return {"jobs": [{**j.to_dict(), "running": j.id in running} for j in cron.list()]}
    if method == "cron.add":
        d = params.get("deliverTo")
        delivery = None
        if d:
            ch, _, peer = str(d).partition(":")
            delivery = {"channel": ch, "peer_id": peer or "default"}
        try:
            job = cron.add(str(params.get("schedule") or ""), str(params.get("prompt") or ""),
                           name=str(params.get("name") or ""), timezone=params.get("timezone") or None,
                           session_mode=str(params.get("sessionMode") or "fresh"), model=params.get("model") or None,
                           skills=list(params.get("skills") or []), delivery=delivery, created_by="user")
        except ScheduleError as exc:
            raise ProtocolError("bad_request", str(exc)) from exc
        return job.to_dict()
    job_id = str(params.get("id") or "")
    if method == "cron.remove":
        if not cron.remove(job_id):
            raise ProtocolError("not_found", f"no job {job_id}")
        return {}
    if method == "cron.toggle":
        job = cron.set_enabled(job_id, bool(params.get("enabled", True)))
        if job is None:
            raise ProtocolError("not_found", f"no job {job_id}")
        return job.to_dict()
    if method == "cron.run":
        if gw.scheduler is None:
            raise ProtocolError("unavailable", "scheduler is not running")
        try:
            return await gw.scheduler.run_now(job_id)
        except KeyError as exc:
            raise ProtocolError("not_found", f"no job {job_id}") from exc
    if method == "cron.logs":
        return {"runs": cron.runs(job_id, int(params.get("limit") or 20))}
    raise ProtocolError("unknown_method", method)
