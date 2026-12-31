"""The example WeCom (企业微信) channel plugin, against a local fake of the long-connection protocol."""
from __future__ import annotations

import asyncio
import importlib.util
import json
import secrets
import sys
from pathlib import Path

import pytest

websockets = pytest.importorskip("websockets")
pytest.importorskip("fastapi")

from websockets.asyncio.server import serve

from coloop.channels.base import Outbound
from coloop.channels.router import ChannelRouter
from coloop.core.loop import AgentLoop
from coloop.gateway.runtime import Gateway
from coloop.llm.base import FakeProvider, ReasoningDelta, TextDelta, ToolCallFinished
from coloop.llm.router import ModelRouter
from coloop.sessions.repo import SessionStore
from coloop.tools.approval import ApprovalService
from coloop.tools.builtin import register_all
from coloop.tools.registry import ToolRegistry

PLUGIN = Path(__file__).resolve().parents[1] / "examples" / "plugins" / "wecom" / "plugin.py"
_spec = importlib.util.spec_from_file_location("coloop_example_wecom", PLUGIN)
wecom = importlib.util.module_from_spec(_spec)
sys.modules[_spec.name] = wecom  # as the plugin loader does (dataclasses need it)
_spec.loader.exec_module(wecom)


class FakeWeCom:
    """wss://openws.work.weixin.qq.com stand-in: acks every request, records frames, pushes callbacks."""

    def __init__(self, auth_ok: bool = True):
        self.auth_ok = auth_ok
        self.frames: list[dict] = []
        self.connections = 0
        self.ws = None
        self.subscribed = asyncio.Event()

    async def handler(self, ws):
        self.connections += 1
        self.ws = ws
        async for raw in ws:
            f = json.loads(raw)
            self.frames.append(f)
            rid = f["headers"]["req_id"]
            ok = f["cmd"] != "aibot_subscribe" or (self.auth_ok and f["body"] == {"bot_id": "BOT", "secret": "SEC"})
            await ws.send(json.dumps({"headers": {"req_id": rid}, "errcode": 0 if ok else 40058,
                                      "errmsg": "ok" if ok else "invalid secret"}))
            if f["cmd"] == "aibot_subscribe" and ok:
                self.subscribed.set()

    async def push(self, body: dict, cmd: str = "aibot_msg_callback") -> str:
        rid = f"cb_{secrets.token_hex(4)}"
        await self.ws.send(json.dumps({"cmd": cmd, "headers": {"req_id": rid}, "body": body}, ensure_ascii=False))
        return rid

    def sent(self, cmd: str = "aibot_respond_msg") -> list[dict]:
        return [f for f in self.frames if f["cmd"] == cmd]


def text_msg(user: str, text: str, msgid: str | None = None, chatid: str | None = None) -> dict:
    body = {"msgid": msgid or secrets.token_hex(6), "aibotid": "BOT", "chattype": "group" if chatid else "single",
            "from": {"userid": user}, "msgtype": "text", "text": {"content": text}}
    if chatid:
        body["chatid"] = chatid
    return body


async def _server(fake: FakeWeCom):
    srv = await serve(fake.handler, "127.0.0.1", 0)
    return srv, f"ws://127.0.0.1:{srv.sockets[0].getsockname()[1]}"


async def _until(cond, timeout: float = 5.0):
    for _ in range(int(timeout / 0.02)):
        if cond():
            return
        await asyncio.sleep(0.02)
    raise AssertionError("condition not met in time")


def _gateway(tmp_path, provider):
    reg = ToolRegistry()
    register_all(reg)
    st = SessionStore.open(tmp_path / "s.db")
    loop = AgentLoop(ModelRouter(primary=("f:m", provider), fallback=[]), reg, tmp_path, store=st,
                     approvals=ApprovalService(store=st))
    return Gateway(loop, workspace=tmp_path)


class Slow(FakeProvider):
    async def stream(self, req):
        async for ev in super().stream(req):
            await asyncio.sleep(0.03)
            yield ev


async def _settle(gw, key):
    await _until(lambda: (rt := gw.sessions.get(key)) is not None and rt.current_run is None and not rt.queue)
    await asyncio.sleep(0.1)


def test_split_bytes_and_extract_text():
    text = "中" * 9000  # 27000 bytes
    parts = wecom.split_bytes(text)
    assert "".join(parts) == text and all(len(p.encode()) <= wecom.MAX_BYTES for p in parts) and len(parts) == 2
    assert wecom.split_bytes("") == [""]
    assert wecom.extract_text({"msgtype": "voice", "voice": {"content": "语音转文字"}}) == "语音转文字"
    mixed = {"msgtype": "mixed", "mixed": {"msg_item": [{"msgtype": "text", "text": {"content": "看这个"}},
                                                         {"msgtype": "image", "image": {"url": "u"}}]}}
    assert wecom.extract_text(mixed) == "看这个\n[图片]"
    assert wecom.extract_text({"msgtype": "image", "image": {"url": "u"}}) is None
    quoted = {"msgtype": "text", "text": {"content": "@Coloop 总结一下"},
              "quote": {"msgtype": "text", "text": {"content": "第一行\n第二行"}}}
    assert wecom.extract_text(quoted, strip_mention=True) == "> 第一行\n> 第二行\n\n总结一下"


async def test_wecom_streamed_reply_through_gateway(tmp_path):
    fake = FakeWeCom()
    srv, url = await _server(fake)
    gw = _gateway(tmp_path, Slow([[TextDelta(c) for c in "一二三四五六七八九十"]]))
    ch = wecom.WeComChannel("BOT", "SEC", allow_from=["alice"], url=url, edit_interval_s=0.05)
    router = ChannelRouter(gw, {"wecom": ch}, edit_interval_s=0.01)
    await router.start()
    await asyncio.wait_for(fake.subscribed.wait(), 5)
    rid = await fake.push(text_msg("alice", "数数"))
    await _settle(gw, "ch-wecom-alice")
    replies = fake.sent()
    assert replies and all(r["headers"]["req_id"] == rid for r in replies)
    streams = [r["body"]["stream"] for r in replies]
    assert {s["id"] for s in streams} == {streams[0]["id"]}  # the "thinking" bubble became the answer
    assert streams[0]["content"] == "思考中…" and not streams[0]["finish"]
    assert [s["finish"] for s in streams].count(True) == 1 and streams[-1]["finish"]
    assert streams[-1]["content"] == "一二三四五六七八九十"
    assert len(streams) >= 3  # at least one intermediate refresh
    assert gw.loop.store.get_session("ch-wecom-alice") is not None
    await router.stop()
    srv.close()


async def test_wecom_approval_by_text_reply(tmp_path):
    (tmp_path / "v.txt").write_text("x")
    fake = FakeWeCom()
    srv, url = await _server(fake)
    gw = _gateway(tmp_path, FakeProvider([[ToolCallFinished("c1", "exec", {"command": "rm v.txt"})], ["已删除"]]))
    ch = wecom.WeComChannel("BOT", "SEC", allow_from=["*"], url=url, edit_interval_s=0.05)
    router = ChannelRouter(gw, {"wecom": ch})
    await router.start()
    await asyncio.wait_for(fake.subscribed.wait(), 5)
    await fake.push(text_msg("bob", "删掉 v.txt"))
    await _until(lambda: any("需要确认" in r["body"]["stream"]["content"] for r in fake.sent()))
    prompt = next(r["body"]["stream"] for r in fake.sent() if "需要确认" in r["body"]["stream"]["content"])
    assert prompt["finish"] and "rm v.txt" in prompt["content"] and "允许" in prompt["content"]
    rid2 = await fake.push(text_msg("bob", "允许执行"))
    await _settle(gw, "ch-wecom-bob")
    assert not (tmp_path / "v.txt").exists()
    last = fake.sent()[-1]
    assert last["body"]["stream"] == {**last["body"]["stream"], "finish": True, "content": "已删除"}
    assert last["headers"]["req_id"] == rid2
    assert any(r["body"]["stream"]["content"] == "已允许，继续执行。" for r in fake.sent())
    # no stream is left unfinished
    opened = {r["body"]["stream"]["id"] for r in fake.sent()}
    finished = {r["body"]["stream"]["id"] for r in fake.sent() if r["body"]["stream"]["finish"]}
    assert opened == finished
    await router.stop()
    srv.close()


async def test_wecom_pairing_group_mention_dedupe_and_unsupported():
    fake = FakeWeCom()
    srv, url = await _server(fake)
    got = []

    async def inbound(msg):
        got.append(msg)

    ch = wecom.WeComChannel("BOT", "SEC", url=url, welcome="欢迎使用")
    await ch.start(inbound)
    await asyncio.wait_for(fake.subscribed.wait(), 5)
    # stranger → pairing code, nothing reaches the agent
    await fake.push(text_msg("bob", "hi"))
    await _until(lambda: fake.sent())
    code = next(iter(ch.pending_pairs))
    assert code in fake.sent()[-1]["body"]["stream"]["content"] and fake.sent()[-1]["body"]["stream"]["finish"]
    assert not got and ch.approve_pairing(code) == "bob" and "bob" in ch.allowed
    # group @mention: peer is the chat id, the mention is stripped; a re-delivered msgid is dropped
    body = text_msg("bob", "@Coloop 你好", msgid="m1", chatid="g1")
    await fake.push(body)
    await fake.push(body)
    await _until(lambda: got)
    await asyncio.sleep(0.1)
    assert len(got) == 1 and (got[0].peer_id, got[0].sender_id, got[0].text, got[0].peer_type) == \
        ("g1", "bob", "你好", "group")
    # unsupported type → polite reply
    await fake.push({"msgid": "m2", "chattype": "single", "from": {"userid": "bob"}, "msgtype": "file",
                     "file": {"url": "u"}})
    await _until(lambda: "只支持文字" in fake.sent()[-1]["body"]["stream"]["content"])
    # enter_chat → welcome via aibot_respond_welcome_msg with the event's req_id
    rid = await fake.push({"msgid": "e1", "chattype": "single", "from": {"userid": "bob"}, "msgtype": "event",
                           "event": {"eventtype": "enter_chat"}}, cmd="aibot_event_callback")
    await _until(lambda: fake.sent("aibot_respond_welcome_msg"))
    w = fake.sent("aibot_respond_welcome_msg")[0]
    assert w["headers"]["req_id"] == rid and w["body"]["text"]["content"] == "欢迎使用"
    await ch.stop()
    srv.close()


async def test_wecom_proactive_push_split_and_expired_stream(monkeypatch):
    fake = FakeWeCom()
    srv, url = await _server(fake)
    ch = wecom.WeComChannel("BOT", "SEC", allow_from=["*"], url=url, thinking_text="")

    async def inbound(msg):
        pass

    await ch.start(inbound)
    await asyncio.wait_for(fake.subscribed.wait(), 5)
    # cron delivery: aibot_send_msg markdown, split by bytes
    await ch.send("u1", Outbound("中" * 9000, kind="final", done=True))
    pushes = fake.sent("aibot_send_msg")
    assert [p["body"]["chatid"] for p in pushes] == ["u1", "u1"]
    assert "".join(p["body"]["markdown"]["content"] for p in pushes) == "中" * 9000
    # new message without any conversation in the last 24 h → proactive push only when done
    assert await ch.send("u2", Outbound("partial")) is None and len(fake.sent("aibot_send_msg")) == 2
    # a stream older than the platform's 10 minutes: the final text goes out as a fresh message
    await fake.push(text_msg("u3", "hi"))
    await _until(lambda: "u3" in ch._ctx)
    sid = await ch.send("u3", Outbound("第一版"))
    await _until(lambda: fake.sent())
    monkeypatch.setattr(wecom, "STREAM_TTL_S", 0.0)
    await ch.send("u3", Outbound("最终版", kind="edit", message_id=sid, done=True))
    last = fake.sent()[-1]["body"]["stream"]
    assert last["id"] != sid and last["finish"] and last["content"] == "最终版"
    await ch.stop()
    srv.close()


async def test_wecom_heartbeat_reconnect_and_kicked():
    fake = FakeWeCom()
    srv, url = await _server(fake)
    ch = wecom.WeComChannel("BOT", "SEC", url=url, heartbeat_s=0.05)

    async def inbound(msg):
        pass

    await ch.start(inbound)
    await asyncio.wait_for(fake.subscribed.wait(), 5)
    await _until(lambda: len(fake.sent("ping")) >= 2)
    # server drops the connection → client reconnects and subscribes again
    fake.subscribed.clear()
    await fake.ws.close()
    await asyncio.wait_for(fake.subscribed.wait(), 5)
    await _until(ch.connected.is_set)
    assert fake.connections == 2
    assert ch.status() == "connected"
    # another instance took over → disconnected_event, then close: no reconnect
    await fake.push({"msgid": "d1", "msgtype": "event", "event": {"eventtype": "disconnected_event"},
                     "from": {"userid": ""}}, cmd="aibot_event_callback")
    await _until(lambda: ch.kicked)
    await fake.ws.close()
    await asyncio.wait_for(ch._task, 5)
    await asyncio.sleep(0.2)
    assert fake.connections == 2 and ch.status().startswith("stopped")
    await ch.stop()
    srv.close()


async def test_wecom_bad_credentials_stop_retrying():
    fake = FakeWeCom(auth_ok=False)
    srv, url = await _server(fake)
    ch = wecom.WeComChannel("BOT", "WRONG", url=url)

    async def inbound(msg):
        pass

    await ch.start(inbound)
    await asyncio.wait_for(ch._task, 5)
    assert "40058" in ch.auth_error and fake.connections == 1 and not ch.connected.is_set()
    assert ch.status().startswith("auth failed")
    await ch.stop()
    srv.close()


def test_setup_needs_credentials(monkeypatch):
    class API:
        def __init__(self):
            self.config, self.channels = {"allow_from": ["alice"], "welcome": "hi"}, {}

        def register_channel(self, name, adapter):
            self.channels[name] = adapter

    monkeypatch.delenv("WECOM_BOT_ID", raising=False)
    monkeypatch.delenv("WECOM_BOT_SECRET", raising=False)
    with pytest.raises(RuntimeError, match="WECOM_BOT_ID"):
        wecom.setup(API())
    monkeypatch.setenv("WECOM_BOT_ID", "B")
    monkeypatch.setenv("WECOM_BOT_SECRET", "S")
    api = API()
    wecom.setup(api)
    ch = api.channels["wecom"]
    assert ch.bot_id == "B" and ch.allowed == {"alice"} and ch.welcome == "hi" and ch.supports_edit


class Thinking(FakeProvider):
    """Streams reasoning, then the answer, with small gaps so the reasoning spans measurable time."""

    async def stream(self, req):
        for chunk in ["先看", "一下", "文件"]:
            yield ReasoningDelta(chunk)
            await asyncio.sleep(0.08)
        for c in "好":
            yield TextDelta(c)


async def test_wecom_streams_thinking_block_and_folds_with_duration(tmp_path):
    fake = FakeWeCom()
    srv, url = await _server(fake)
    gw = _gateway(tmp_path, Thinking())
    ch = wecom.WeComChannel("BOT", "SEC", allow_from=["alice"], url=url, edit_interval_s=0.05, thinking_tail_bytes=100)
    router = ChannelRouter(gw, {"wecom": ch}, edit_interval_s=0.02)
    await router.start()
    await asyncio.wait_for(fake.subscribed.wait(), 5)
    await fake.push(text_msg("alice", "看看"))
    await _settle(gw, "ch-wecom-alice")
    contents = [r["body"]["stream"]["content"] for r in fake.sent()]
    # while thinking: an open <think> block holding the reasoning so far (and the status line)
    final = contents[-1]
    mid = [c for c in contents[:-1] if c.startswith("<think>")]
    assert any("先看" in c and c.endswith("思考中…</think>") for c in mid)  # reasoning scrolls in, status below
    assert final.startswith("<think>先看一下文件") and "</think>" in final and final.endswith("\n\n好")
    secs = float(final.split("用时 ")[1].split(" 秒")[0])
    assert 0.15 <= secs < 2.0          # the reasoning took ~0.16 s of our 0.08 s gaps
    assert len(contents) - len(set(contents)) >= 0 and contents.count(final) == 1
    opened = {r["body"]["stream"]["id"] for r in fake.sent()}
    finished = {r["body"]["stream"]["id"] for r in fake.sent() if r["body"]["stream"]["finish"]}
    assert opened == finished  # one stream, ended exactly once
    await router.stop()
    srv.close()


def test_render_limits_thinking_tail_and_handles_no_thinking():
    ch = wecom.WeComChannel("BOT", "SEC", thinking_tail_bytes=5)
    out = ch.render("答案", "0123456789", "思考中…", 2300, True)
    assert out.startswith("<think>56789") and "0123" not in out and "用时 2.3 秒" in out and out.endswith("\n\n答案")
    out = ch.render("答案", "0123456789", "思考中…", 0, False)
    assert out == "<think>56789\n\n思考中…</think>\n\n答案"
    assert ch.render("答案", "想法", "思考中…", 100, False) == "<think>想法\n\n思考中…</think>\n\n答案"
    off = wecom.WeComChannel("BOT", "SEC", show_thinking=False)
    assert off.render("答案", "想法", "思考中…", 100, False) == "答案"
    assert off.render("", "", "思考中…", 0, False) == "思考中…"


async def test_router_keeps_only_last_round_thinking(tmp_path):
    """Reasoning of a tool round is dropped when the next round starts; the final answer folds the last one."""
    fake = FakeWeCom()
    srv, url = await _server(fake)
    gw = _gateway(tmp_path, FakeProvider([
        [ReasoningDelta("第一轮想法"), TextDelta("x"), ToolCallFinished("c1", "exec", {"command": "echo hi"})],
        [ReasoningDelta("第二轮想法"), TextDelta("最终回答")],
    ]))
    ch = wecom.WeComChannel("BOT", "SEC", allow_from=["alice"], url=url, edit_interval_s=0.05)
    router = ChannelRouter(gw, {"wecom": ch}, edit_interval_s=0.01)
    await router.start()
    await asyncio.wait_for(fake.subscribed.wait(), 5)
    await fake.push(text_msg("alice", "跑一下"))
    await _settle(gw, "ch-wecom-alice")
    final = fake.sent()[-1]["body"]["stream"]["content"]
    assert "第二轮想法" in final and "第一轮想法" not in final and final.endswith("最终回答")
    await router.stop()
    srv.close()
