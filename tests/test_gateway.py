"""Gateway: runtime queue modes, approvals over events, and the real WS server (uvicorn)."""
from __future__ import annotations

import asyncio
import json
import socket
from pathlib import Path

import pytest

pytest.importorskip("fastapi")
import uvicorn

from coloop.core.loop import AgentLoop
from coloop.gateway.app import create_app
from coloop.gateway.client import GatewayClient, GatewayError
from coloop.gateway.protocol import EVENTS, METHODS, history_items
from coloop.gateway.runtime import Gateway
from coloop.llm.base import FakeProvider, TextDelta, ToolCallFinished
from coloop.llm.router import ModelRouter
from coloop.sessions.repo import SessionStore
from coloop.tools.approval import ApprovalService
from coloop.tools.builtin import register_all
from coloop.tools.registry import ToolRegistry

TOKEN = "test-token-123"


class SlowProvider(FakeProvider):
    """FakeProvider that pauses between deltas, so runs overlap in time."""

    def __init__(self, script, delay=0.05):
        super().__init__(script)
        self.delay = delay

    async def stream(self, req):
        async for ev in super().stream(req):
            await asyncio.sleep(self.delay)
            yield ev


def _gateway(tmp_path: Path, script, delay=0.0, store=True) -> Gateway:
    reg = ToolRegistry()
    register_all(reg)
    p = SlowProvider(script, delay) if delay else FakeProvider(script)
    st = SessionStore.open(tmp_path / "state.db") if store else None
    loop = AgentLoop(ModelRouter(primary=("hunyuan:hy4", p), fallback=[]), reg, tmp_path, store=st,
                     approvals=ApprovalService(store=st))
    return Gateway(loop, workspace=tmp_path, collect_window_s=0.3)


class Sink:
    def __init__(self, name="c"):
        self.id = name
        self.frames: list[dict] = []

    async def send(self, frame):
        self.frames.append(frame)

    def agent(self, stream=None):
        return [f["payload"] for f in self.frames if f["event"] == "agent"
                and (stream is None or f["payload"]["stream"] == stream)]


async def _client(gw, name="c"):
    sink = Sink(name)
    info = gw.attach(sink, name)
    return sink, info


# ---------------------------------------------------------------- runtime
async def test_followup_runs_in_order_and_two_subscribers_see_same_events(tmp_path):
    gw = _gateway(tmp_path, [["first ", "reply"], ["second ", "reply"]], delay=0.02)
    a, ia = await _client(gw, "a")
    b, ib = await _client(gw, "b")
    r1 = await gw.chat_send(ia, {"sessionKey": "s1", "text": "one"})
    ib.subscriptions.add("s1")
    r2 = await gw.chat_send(ib, {"sessionKey": "s1", "text": "two"})
    assert r2["queued"] == 1
    s1 = await gw.wait_run(r1["runId"], 5)
    s2 = await gw.wait_run(r2["runId"], 5)
    assert (s1["text"], s2["text"]) == ("first reply", "second reply")
    ends = [p["runId"] for p in a.agent("lifecycle") if p["phase"] == "end"]
    assert ends == [r1["runId"], r2["runId"]]  # strictly sequential
    assert a.agent() == b.agent()  # identical stream for both subscribers
    seqs = [f["seq"] for f in a.frames]
    assert seqs == sorted(seqs)


async def test_unsubscribed_client_gets_no_agent_events(tmp_path):
    gw = _gateway(tmp_path, [["hi"]])
    a, ia = await _client(gw, "a")
    other, _ = await _client(gw, "other")
    r = await gw.chat_send(ia, {"sessionKey": "s1", "text": "x"})
    await gw.wait_run(r["runId"], 5)
    assert a.agent() and not other.agent()


async def test_idempotency_key_dedupes(tmp_path):
    gw = _gateway(tmp_path, [["once"], ["twice"]])
    _, ia = await _client(gw)
    r1 = await gw.chat_send(ia, {"sessionKey": "s", "text": "x", "idempotencyKey": "k1"})
    r2 = await gw.chat_send(ia, {"sessionKey": "s", "text": "x", "idempotencyKey": "k1"})
    assert r2["duplicate"] and r2["runId"] == r1["runId"]
    await gw.wait_run(r1["runId"], 5)
    assert len(gw.loop.store.load_messages("s")) == 2


async def test_interrupt_aborts_current_and_runs_next(tmp_path):
    gw = _gateway(tmp_path, [["a"] * 200, ["urgent done"]], delay=0.01)
    _sink, info = await _client(gw)
    r1 = await gw.chat_send(info, {"sessionKey": "s", "text": "long"})
    await asyncio.sleep(0.1)
    r2 = await gw.chat_send(info, {"sessionKey": "s", "text": "stop, do this", "mode": "interrupt"})
    assert (await gw.wait_run(r1["runId"], 5))["status"] == "aborted"
    assert (await gw.wait_run(r2["runId"], 5))["text"] == "urgent done"


async def test_steer_injects_into_running_run(tmp_path):
    gw = _gateway(tmp_path, [[ToolCallFinished("c1", "exec", {"command": "sleep 0.3"})], ["adjusted"]])
    sink, info = await _client(gw)
    r1 = await gw.chat_send(info, {"sessionKey": "s", "text": "do it"})
    await asyncio.sleep(0.1)
    st = await gw.chat_send(info, {"sessionKey": "s", "text": "use python instead", "mode": "steer"})
    assert st["steered"] and st["runId"] == r1["runId"]
    assert (await gw.wait_run(r1["runId"], 5))["text"] == "adjusted"
    assert [p["text"] for p in sink.agent("steer")] == ["use python instead"]
    second_req = gw.loop.router.primary[1].calls[1]
    assert second_req.messages[-1] == {"role": "user", "content": "use python instead"}


async def test_steer_when_idle_behaves_like_followup(tmp_path):
    gw = _gateway(tmp_path, [["ok"]])
    _, info = await _client(gw)
    r = await gw.chat_send(info, {"sessionKey": "s", "text": "hi", "mode": "steer"})
    assert (await gw.wait_run(r["runId"], 5))["text"] == "ok"


async def test_collect_merges_on_flush_and_timeout(tmp_path):
    gw = _gateway(tmp_path, [["merged ok"], ["timer ok"]])
    _, info = await _client(gw)
    await gw.chat_send(info, {"sessionKey": "s", "text": "part 1", "mode": "collect"})
    await gw.chat_send(info, {"sessionKey": "s", "text": "part 2", "mode": "collect"})
    f = await gw.flush_collect("s")
    assert f["merged"] == 2
    await gw.wait_run(f["runId"], 5)
    assert gw.loop.router.primary[1].calls[0].messages[-1]["content"] == "part 1\n\npart 2"
    await gw.chat_send(info, {"sessionKey": "s", "text": "later", "mode": "collect"})
    for _ in range(40):
        await asyncio.sleep(0.05)
        if len(gw.loop.router.primary[1].calls) == 2:
            break
    assert gw.loop.router.primary[1].calls[1].messages[-1]["content"] == "later"


async def test_approval_routed_as_event_and_answered(tmp_path):
    victim = tmp_path / "v.txt"
    victim.write_text("x")
    gw = _gateway(tmp_path, [[ToolCallFinished("c1", "exec", {"command": "rm v.txt"})], ["deleted"]])
    sink, info = await _client(gw)
    r = await gw.chat_send(info, {"sessionKey": "s", "text": "rm"})
    for _ in range(50):
        await asyncio.sleep(0.02)
        if gw.pending:
            break
    (pid, p), = gw.pending.items()
    assert p.payload["command"] == "rm v.txt" and p.payload["options"] == ["allow_once", "allow_session", "deny"]
    assert gw.history("s")["pending"][0]["approvalId"] == pid  # reconnecting clients can see it
    with pytest.raises(Exception, match="choice must be"):
        gw.respond("approval", pid, "yolo")
    gw.respond("approval", pid, "allow_once")
    assert (await gw.wait_run(r["runId"], 5))["text"] == "deleted"
    assert not victim.exists()
    phases = [f["payload"]["phase"] for f in sink.frames if f["event"] == "approval"]
    assert phases == ["request", "resolved"]


async def test_abort_while_waiting_for_approval_denies(tmp_path):
    (tmp_path / "v.txt").write_text("x")
    gw = _gateway(tmp_path, [[ToolCallFinished("c1", "exec", {"command": "rm v.txt"})], ["never"]])
    _, info = await _client(gw)
    r = await gw.chat_send(info, {"sessionKey": "s", "text": "rm"})
    for _ in range(50):
        await asyncio.sleep(0.02)
        if gw.pending:
            break
    await gw.chat_abort({"sessionKey": "s"})
    assert (await gw.wait_run(r["runId"], 5))["status"] == "aborted"
    assert (tmp_path / "v.txt").exists() and not gw.pending


async def test_clarify_routed_to_clients(tmp_path):
    gw = _gateway(tmp_path, [[ToolCallFinished("c1", "clarify", {"question": "哪个分支？", "options": ["main"]})],
                             ["用 main"]])
    sink, info = await _client(gw)
    r = await gw.chat_send(info, {"sessionKey": "s", "text": "merge"})
    for _ in range(50):
        await asyncio.sleep(0.02)
        if gw.pending:
            break
    (cid, p), = gw.pending.items()
    assert p.kind == "clarify" and p.payload["question"] == "哪个分支？"
    gw.respond("clarify", cid, "main")
    await gw.wait_run(r["runId"], 5)
    tool_end = next(x for x in sink.agent("tool") if x["phase"] == "end")
    assert tool_end["preview"] == "User answered: main"


async def test_history_restores_from_store_after_restart(tmp_path):
    gw = _gateway(tmp_path, [[ToolCallFinished("c1", "read_file", {"path": "a.txt"})], ["done"]])
    (tmp_path / "a.txt").write_text("hello")
    _, info = await _client(gw)
    r = await gw.chat_send(info, {"sessionKey": "s", "text": "read"})
    await gw.wait_run(r["runId"], 5)
    gw2 = Gateway(AgentLoop(gw.loop.router, gw.loop.registry, tmp_path, store=gw.loop.store), workspace=tmp_path)
    h = gw2.history("s")
    assert [i["role"] for i in h["items"]] == ["user", "tool", "assistant"]
    assert h["items"][1]["name"] == "read_file" and h["items"][1]["ok"] is True
    assert gw2.list_sessions()[0]["sessionKey"] == "s"


async def test_draining_rejects_new_work(tmp_path):
    gw = _gateway(tmp_path, [["x"]])
    _, info = await _client(gw)
    await gw.shutdown(grace_s=0.1)
    with pytest.raises(Exception, match="shutting down"):
        await gw.chat_send(info, {"sessionKey": "s", "text": "x"})


async def test_config_set_mode_and_model(tmp_path):
    gw = _gateway(tmp_path, [["x"]])
    gw.provider_factory = lambda spec: FakeProvider([["y"]])
    view = await gw.config_set({"key": "permissions.mode", "value": "read-only"})
    assert view["permissions"]["mode"] == "read_only" and view["gateway"]["token"] == "***"
    view = await gw.config_set({"key": "model.primary", "value": "hy4-flash"})
    assert view["model"]["primary"] == "hunyuan:hy4-flash"
    with pytest.raises(Exception, match="settable keys"):
        await gw.config_set({"key": "gateway.token", "value": "x"})


def test_history_items_merges_tool_results():
    items = history_items([
        {"role": "user", "content": "q"},
        {"role": "assistant", "content": None, "tool_calls": [
            {"id": "c1", "function": {"name": "exec", "arguments": '{"command":"ls"}'}}]},
        {"role": "tool", "tool_call_id": "c1", "content": "error: nope"},
        {"role": "assistant", "content": "a"},
    ])
    assert items == [{"role": "user", "text": "q"},
                     {"role": "tool", "callId": "c1", "name": "exec", "args": '{"command":"ls"}', "ok": False,
                      "preview": "error: nope"},
                     {"role": "assistant", "text": "a"}]


def test_protocol_snapshot():
    """If this fails, update frontend/src/api/protocol.ts to match, then the snapshot."""
    assert METHODS == (
        "connect", "health", "status",
        "chat.send", "chat.abort", "chat.history", "chat.flush",
        "sessions.list", "sessions.create", "sessions.subscribe", "sessions.reset", "sessions.delete",
        "sessions.compact", "agent.wait",
        "approval.respond", "approval.list_pending", "clarify.respond",
        "config.get", "config.set", "models.list",
        "skills.list", "skills.view", "memory.list", "memory.search",
        "cron.list", "cron.add", "cron.remove", "cron.toggle", "cron.run", "cron.logs",
        "plugins.list", "channels.list", "channels.pair",
    )
    assert EVENTS == ("agent", "approval", "clarify", "compaction", "session", "presence", "gateway", "cron")
    ts = Path(__file__).resolve().parents[1] / "frontend" / "src" / "api" / "protocol.ts"
    if ts.exists():
        text = ts.read_text()
        for m in METHODS:
            assert f'"{m}"' in text, f"protocol.ts is missing method {m}"


# ---------------------------------------------------------------- real server
def _free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


@pytest.fixture
async def server(tmp_path):
    started = {}

    async def start(script, delay=0.02):
        gw = _gateway(tmp_path, script, delay)
        port = _free_port()
        cfg = uvicorn.Config(create_app(gw, TOKEN, dist=tmp_path / "no-dist"), host="127.0.0.1", port=port,
                             log_level="error", lifespan="on")
        srv = uvicorn.Server(cfg)
        task = asyncio.create_task(srv.serve())
        for _ in range(100):
            await asyncio.sleep(0.02)
            if srv.started:
                break
        started.update(srv=srv, task=task)
        return gw, f"ws://127.0.0.1:{port}/ws", port

    yield start
    if started:
        started["srv"].should_exit = True
        await asyncio.wait_for(started["task"], 10)


async def test_ws_bad_token_rejected(server):
    _, url, _ = await server([["x"]])
    with pytest.raises(GatewayError) as ei:
        await GatewayClient(url, "wrong").connect()
    assert ei.value.code == "unauthorized"
    import websockets

    async with websockets.connect(url) as ws:  # first frame not connect → protocol error + close
        await ws.send(json.dumps({"type": "req", "id": "1", "method": "chat.send", "params": {}}))
        assert json.loads(await ws.recv())["error"]["code"] == "bad_frame"
        with pytest.raises(websockets.ConnectionClosed):
            await ws.recv()


async def test_ws_two_clients_same_stream_and_followup_order(server):
    _gw, url, _port = await server([["alpha ", "one"], ["beta ", "two"]])
    a, b = GatewayClient(url, TOKEN, "a"), GatewayClient(url, TOKEN, "b")
    hello = await a.connect()
    await b.connect()
    assert hello["protocol"] == 1 and hello["server"] == "coloop"
    key = (await a.request("sessions.create"))["sessionKey"]
    await b.request("sessions.subscribe", {"sessionKey": key})
    r1, r2 = await asyncio.gather(
        a.request("chat.send", {"sessionKey": key, "text": "first"}),
        b.request("chat.send", {"sessionKey": key, "text": "second"}),
    )
    w1 = await a.request("agent.wait", {"runId": r1["runId"], "timeoutMs": 5000})
    w2 = await a.request("agent.wait", {"runId": r2["runId"], "timeoutMs": 5000})
    assert {w1["text"], w2["text"]} == {"alpha one", "beta two"}
    await asyncio.sleep(0.2)

    def agent_events(c):
        out = []
        while not c.events.empty():
            f = c.events.get_nowait()
            if f["event"] == "agent":
                out.append(f["payload"])
        return out

    ea, eb = agent_events(a), agent_events(b)
    assert ea == eb and len(ea) >= 8
    order = [p["runId"] for p in ea if p["stream"] == "lifecycle" and p["phase"] == "end"]
    starts = [p["runId"] for p in ea if p["stream"] == "lifecycle" and p["phase"] == "start"]
    assert order == starts  # second run starts only after the first ended (followup)
    first_end = next(i for i, p in enumerate(ea) if p.get("phase") == "end")
    second_start = [i for i, p in enumerate(ea) if p.get("phase") == "start"][1]
    assert second_start > first_end
    hist = await b.request("chat.history", {"sessionKey": key})
    assert [i["role"] for i in hist["items"]] == ["user", "assistant", "user", "assistant"]
    with pytest.raises(GatewayError, match="unknown_method"):
        await a.request("nope")
    await a.close()
    await b.close()


async def test_ws_approval_round_trip(server, tmp_path):
    (tmp_path / "v.txt").write_text("x")
    _gw, url, _ = await server([[ToolCallFinished("c1", "exec", {"command": "rm v.txt"})], ["gone"]])
    c = GatewayClient(url, TOKEN)
    await c.connect()
    key = (await c.request("sessions.create"))["sessionKey"]
    r = await c.request("chat.send", {"sessionKey": key, "text": "rm"})
    ev = None
    for _ in range(100):
        f = await asyncio.wait_for(c.events.get(), 5)
        if f["event"] == "approval" and f["payload"]["phase"] == "request":
            ev = f["payload"]
            break
    assert ev and ev["command"] == "rm v.txt"
    await c.request("approval.respond", {"approvalId": ev["approvalId"], "choice": "deny"})
    w = await c.request("agent.wait", {"runId": r["runId"], "timeoutMs": 5000})
    assert w["text"] == "gone" and (tmp_path / "v.txt").exists()
    await c.close()


async def test_http_health_and_placeholder(server):
    import httpx

    _, _, port = await server([["x"]])
    async with httpx.AsyncClient() as h:
        assert (await h.get(f"http://127.0.0.1:{port}/api/health")).json()["ok"] is True
        assert "Gateway is running" in (await h.get(f"http://127.0.0.1:{port}/")).text



# ---------------------------------------------------------------- remote CLI
async def test_remote_repl_send_render_and_approve(server, tmp_path):
    from rich.console import Console

    from coloop.tui.remote import RemoteRepl

    (tmp_path / "v.txt").write_text("x")
    gw, url, _ = await server([[ToolCallFinished("c1", "exec", {"command": "rm v.txt"})], ["已删除"]])
    c = GatewayClient(url, TOKEN, "cli")
    await c.connect()
    r = RemoteRepl(c, console=Console(record=True, width=120, color_system=None))
    r.interactive = False  # approvals are answered with deny in non-interactive mode
    prompts = asyncio.create_task(r._answer_prompts())
    await asyncio.wait_for(r._send("删掉 v.txt"), 10)
    prompts.cancel()
    out = r.console.export_text()
    assert "⏺ exec" in out and "⚠ 需要确认" in out and "rm v.txt" in out and "✗ 已拒绝" in out
    assert "已删除" in out and "turns" in out
    assert (tmp_path / "v.txt").exists()
    assert r.session_key and gw.sessions[r.session_key].rc.history[0]["content"] == "删掉 v.txt"
    assert await r._command("/usage") and "1 次运行" in r.console.export_text()
    assert await r._command("/foo") and "未知命令" in r.console.export_text()
    assert not await r._command("/exit")
    await c.close()


# ---------------------------------------------------------------- M4: cron + webhook through the app
async def test_gateway_cron_rpc_and_webhook_route(server, tmp_path):
    import httpx

    from coloop.channels.router import ChannelRouter
    from coloop.channels.webhook import WebhookChannel, sign
    from coloop.cron.store import CronStore

    gw, url, port = await server([["webhook reply"], ["cron says hi"]])
    gw.loop.cron = CronStore(gw.loop.store)
    posted = []

    def outbound(req):
        posted.append(json.loads(req.content))
        return httpx.Response(200)

    wh = WebhookChannel("k", "http://hook.test/out", client=httpx.AsyncClient(transport=httpx.MockTransport(outbound)))
    gw.channels = ChannelRouter(gw, {"webhook": wh})
    await gw.start_services(tick_s=0.05)
    c = GatewayClient(url, TOKEN)
    await c.connect()
    # webhook in → run → webhook out
    body = json.dumps({"peer_id": "p1", "text": "hello"}).encode()
    async with httpx.AsyncClient() as h:
        bad = await h.post(f"http://127.0.0.1:{port}/api/channels/webhook", content=body)
        ok = await h.post(f"http://127.0.0.1:{port}/api/channels/webhook", content=body,
                          headers={"X-Coloop-Signature": sign("k", body)})
    assert bad.status_code == 401 and ok.status_code == 202
    for _ in range(100):
        await asyncio.sleep(0.02)
        if posted:
            break
    assert posted[0]["text"] == "webhook reply"
    # cron via RPC, delivered to webhook
    job = await c.request("cron.add", {"schedule": "every 1m", "prompt": "say hi", "deliverTo": "webhook:p1"})
    with pytest.raises(GatewayError, match="at least"):
        await c.request("cron.add", {"schedule": "every 5s", "prompt": "x"})
    gw.loop.store.conn.execute("UPDATE cron_jobs SET next_run_at = '2000-01-01T00:00:00+00:00'")
    ev = None
    for _ in range(200):
        f = await asyncio.wait_for(c.events.get(), 5)
        if f["event"] == "cron" and f["payload"]["phase"] == "end":
            ev = f["payload"]
            break
    assert ev and ev["status"] == "ok" and ev["text"] == "cron says hi" and ev["delivered"] == "webhook:p1 ok"
    assert posted[-1] == {**posted[-1], "peer_id": "p1", "text": "cron says hi"}
    logs = await c.request("cron.logs", {"id": job["id"]})
    assert logs["runs"][0]["status"] == "ok"
    assert (await c.request("cron.list"))["jobs"][0]["last_status"] == "ok"
    await c.request("cron.remove", {"id": job["id"]})
    assert (await c.request("cron.list"))["jobs"] == []
    await c.close()


async def test_gateway_forwards_subagent_events(server, tmp_path):
    from coloop.subagents.spawn import SubagentManager

    class Routed(FakeProvider):
        async def stream(self, req):
            self.calls.append(req)
            if "You are a sub-agent" in req.messages[0]["content"]:
                yield TextDelta("child done")
            elif any(m.get("role") == "tool" for m in req.messages):
                yield TextDelta("parent done")
            else:
                yield ToolCallFinished("d", "delegate_task", {"tasks": ["sub job"]})

    gw, url, _ = await server([])
    gw.loop.router = ModelRouter(primary=("f:m", Routed([])), fallback=[])
    from coloop.subagents.spawn import delegate_task

    gw.loop.registry.register(delegate_task)
    gw.loop.subagents = SubagentManager()
    c = GatewayClient(url, TOKEN)
    await c.connect()
    key = (await c.request("sessions.create"))["sessionKey"]
    r = await c.request("chat.send", {"sessionKey": key, "text": "delegate it"})
    w = await c.request("agent.wait", {"runId": r["runId"], "timeoutMs": 5000})
    assert w["text"] == "parent done"
    await asyncio.sleep(0.1)
    subs = []
    while not c.events.empty():
        f = c.events.get_nowait()
        if f["event"] == "agent" and f["payload"]["stream"] == "subagent":
            subs.append(f["payload"])
    assert subs and subs[0]["task"] == "sub job" and subs[0]["depth"] == 1
    assert any(s["child"].get("phase") == "end" and s["child"].get("text") == "child done" for s in subs)
    await c.close()


async def test_subagent_approval_surfaces_in_parent_session(tmp_path):
    from coloop.subagents.spawn import SubagentManager, delegate_task

    (tmp_path / "v.txt").write_text("x")

    class Routed(FakeProvider):
        async def stream(self, req):
            child = "You are a sub-agent" in req.messages[0]["content"]
            done = any(m.get("role") == "tool" for m in req.messages)
            if child and not done:
                yield ToolCallFinished("c", "exec", {"command": "rm v.txt"})
            elif child:
                yield TextDelta("child removed it")
            elif done:
                yield TextDelta("parent done")
            else:
                yield ToolCallFinished("d", "delegate_task", {"tasks": ["remove v.txt"]})

    gw = _gateway(tmp_path, [])
    gw.loop.router = ModelRouter(primary=("f:m", Routed([])), fallback=[])
    gw.loop.registry.register(delegate_task)
    gw.loop.subagents = SubagentManager()
    sink, info = await _client(gw)
    r = await gw.chat_send(info, {"sessionKey": "parent", "text": "go"})
    for _ in range(100):
        await asyncio.sleep(0.02)
        if gw.pending:
            break
    (pid, p), = gw.pending.items()
    assert p.session_key == "parent" and p.payload["sessionKey"] == "parent"
    assert p.payload["subSession"].startswith("sub-") and p.payload["summary"].startswith("[子任务]")
    assert any(f["event"] == "approval" for f in sink.frames)  # the parent's subscriber saw it
    gw.respond("approval", pid, "allow_once")
    assert (await gw.wait_run(r["runId"], 5))["text"] == "parent done"
    assert not (tmp_path / "v.txt").exists()


async def test_client_event_handler_may_send_requests(server, tmp_path):
    """Regression: a handler that answers an approval must not deadlock the client's reader."""
    (tmp_path / "v.txt").write_text("x")
    _gw, url, _ = await server([[ToolCallFinished("c1", "exec", {"command": "rm v.txt"})], ["gone"]])
    c = GatewayClient(url, TOKEN)
    await c.connect()

    async def auto_approve(f):
        p = f["payload"]
        if f["event"] == "approval" and p.get("phase") == "request":
            await c.request("approval.respond", {"approvalId": p["approvalId"], "choice": "allow_once"})

    def broken(f):
        raise RuntimeError("handler bug must not kill the reader")

    c.on_event(broken)
    c.on_event(auto_approve)
    key = (await c.request("sessions.create"))["sessionKey"]
    r = await c.request("chat.send", {"sessionKey": key, "text": "rm"})
    w = await c.request("agent.wait", {"runId": r["runId"], "timeoutMs": 5000}, timeout=10)
    assert w["text"] == "gone" and not (tmp_path / "v.txt").exists() and not c.closed.is_set()
    await c.close()
