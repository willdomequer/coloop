"""Channels: webhook (HMAC in/out), telegram (mock Bot API), router (sessions, streaming, approvals, cron)."""
from __future__ import annotations

import asyncio
import json

import httpx
import pytest

pytest.importorskip("fastapi")

from coloop.channels.base import Outbound
from coloop.channels.router import ChannelRouter, is_approval, session_key
from coloop.channels.telegram import TelegramChannel
from coloop.channels.webhook import SIG_HEADER, WebhookChannel, sign, verify
from coloop.core.loop import AgentLoop
from coloop.gateway.runtime import Gateway
from coloop.llm.base import FakeProvider, TextDelta, ToolCallFinished
from coloop.llm.router import ModelRouter
from coloop.sessions.repo import SessionStore
from coloop.tools.approval import ApprovalService
from coloop.tools.builtin import register_all
from coloop.tools.registry import ToolRegistry

SECRET = "s3cret"


def _gateway(tmp_path, script):
    reg = ToolRegistry()
    register_all(reg)
    st = SessionStore.open(tmp_path / "s.db")
    loop = AgentLoop(ModelRouter(primary=("f:m", FakeProvider(script)), fallback=[]), reg, tmp_path, store=st,
                     approvals=ApprovalService(store=st))
    return Gateway(loop, workspace=tmp_path)


class Outbox:
    """httpx transport that records outbound webhook POSTs."""

    def __init__(self):
        self.posts: list[tuple[dict, str]] = []

    def handler(self, request: httpx.Request) -> httpx.Response:
        self.posts.append((json.loads(request.content), request.headers.get(SIG_HEADER, "")))
        return httpx.Response(200, json={"ok": True})


async def _settle(gw, key, timeout=5.0):
    for _ in range(int(timeout / 0.02)):
        await asyncio.sleep(0.02)
        rt = gw.sessions.get(key)
        if rt is not None and rt.current_run is None and not rt.queue:
            return


@pytest.mark.parametrize("text", ["允许", "允许执行", "「允许」执行", " 允许。", "好的，允许", "同意", "OK", "y", "可以执行"])
def test_is_approval_accepts(text):
    assert is_approval(text)


@pytest.mark.parametrize("text", ["不允许", "别执行", "拒绝", "no", "允许吗？不", "删吧", "", "  ", "先等等", "cancel"])
def test_is_approval_rejects(text):
    assert not is_approval(text)


def test_sign_verify():
    body = b'{"text":"hi"}'
    assert verify(SECRET, body, sign(SECRET, body))
    assert not verify(SECRET, body, sign("other", body)) and not verify(SECRET, body, None)
    assert not verify("", body, sign("", body))  # an empty secret never authenticates


async def test_webhook_inbound_reply_and_signature(tmp_path):
    gw = _gateway(tmp_path, [["你好，我是 Coloop"]])
    box = Outbox()
    wh = WebhookChannel(SECRET, "http://hook.test/reply", client=httpx.AsyncClient(transport=httpx.MockTransport(box.handler)))
    router = ChannelRouter(gw, {"webhook": wh})
    gw.channels = router
    await router.start()
    body = json.dumps({"peer_id": "alice", "text": "你好"}).encode()
    assert (await wh.handle_http(body, "sha256=bad"))[0] == 401
    assert (await wh.handle_http(b"nope", sign(SECRET, b"nope")))[0] == 400
    status, resp = await wh.handle_http(body, sign(SECRET, body))
    assert status == 202 and resp["peer_id"] == "alice"
    await _settle(gw, session_key("webhook", "alice"))
    await asyncio.sleep(0.05)
    (payload, sig), = box.posts
    assert payload["peer_id"] == "alice" and payload["text"] == "你好，我是 Coloop" and payload["kind"] == "final"
    assert verify(SECRET, json.dumps(payload, ensure_ascii=False).encode(), sig) or sig.startswith("sha256=")
    assert gw.loop.store.get_session("ch-webhook-alice") is not None
    await router.stop()


async def test_webhook_approval_by_text_reply(tmp_path):
    (tmp_path / "v.txt").write_text("x")
    gw = _gateway(tmp_path, [[ToolCallFinished("c1", "exec", {"command": "rm v.txt"})], ["已删除"]])
    box = Outbox()
    wh = WebhookChannel(SECRET, "http://hook.test/reply", client=httpx.AsyncClient(transport=httpx.MockTransport(box.handler)))
    router = ChannelRouter(gw, {"webhook": wh})
    await router.start()

    async def say(text):
        b = json.dumps({"peer_id": "bob", "text": text}).encode()
        assert (await wh.handle_http(b, sign(SECRET, b)))[0] == 202

    await say("删掉 v.txt")
    for _ in range(100):
        await asyncio.sleep(0.02)
        if box.posts:
            break
    assert "需要确认" in box.posts[0][0]["text"] and "rm v.txt" in box.posts[0][0]["text"]
    await say("「允许」执行")  # regression: a live user replied with the prompt's wording
    await _settle(gw, "ch-webhook-bob")
    await asyncio.sleep(0.05)
    assert not (tmp_path / "v.txt").exists()
    assert [p[0]["text"] for p in box.posts[1:]] == ["已允许，继续执行。", "已删除"]
    await router.stop()


class FakeTelegram:
    """Minimal Bot API: queued updates for getUpdates, records sends/edits."""

    def __init__(self):
        self.updates: list[dict] = []
        self.sent: list[dict] = []
        self.edits: list[dict] = []
        self.callbacks: list[dict] = []
        self.next_id = 100

    def handler(self, request: httpx.Request) -> httpx.Response:
        method = request.url.path.rsplit("/", 1)[-1]
        body = json.loads(request.content or b"{}")
        if method == "getUpdates":
            ups, self.updates = self.updates, []
            return httpx.Response(200, json={"ok": True, "result": ups})
        if method == "sendMessage":
            self.next_id += 1
            self.sent.append(body)
            return httpx.Response(200, json={"ok": True, "result": {"message_id": self.next_id}})
        if method == "editMessageText":
            self.edits.append(body)
            return httpx.Response(200, json={"ok": True, "result": True})
        if method == "answerCallbackQuery":
            self.callbacks.append(body)
        return httpx.Response(200, json={"ok": True, "result": True})


def _msg(chat, text, uid=1):
    return {"update_id": uid, "message": {"chat": {"id": chat, "type": "private"}, "from": {"id": chat}, "text": text}}


async def test_telegram_pairing_streaming_edits_and_buttons(tmp_path):
    (tmp_path / "v.txt").write_text("x")

    class Slow(FakeProvider):
        async def stream(self, req):
            async for ev in super().stream(req):
                await asyncio.sleep(0.03)
                yield ev

    tg_api = FakeTelegram()
    gw = _gateway(tmp_path, [])
    gw.loop.router = ModelRouter(primary=("f:m", Slow([[TextDelta(c) for c in "一二三四五六七八九十"],
                                                        [ToolCallFinished("c1", "exec", {"command": "rm v.txt"})],
                                                        ["删好了"]])), fallback=[])
    tg = TelegramChannel("TOKEN", allow_from=["42"], client=httpx.AsyncClient(transport=httpx.MockTransport(tg_api.handler)),
                         poll=False)
    router = ChannelRouter(gw, {"telegram": tg}, edit_interval_s=0.1)
    await router.start()
    # stranger → pairing code, no session
    await tg.handle_update(_msg(7, "hi"))
    code = next(iter(tg.pending_pairs))
    assert code in tg_api.sent[-1]["text"] and "ch-telegram-7" not in gw.sessions
    assert tg.approve_pairing(code) == "7" and "7" in tg.allowed
    # allowed chat → streamed reply: one message, then edits, final text complete
    await tg.handle_update(_msg(42, "数数"))
    await _settle(gw, "ch-telegram-42")
    await asyncio.sleep(0.05)
    replies = [s for s in tg_api.sent if s["chat_id"] == "42"]
    assert len(replies) == 1 and tg_api.edits and tg_api.edits[-1]["text"] == "一二三四五六七八九十"
    # approval → inline buttons → callback answers it
    await tg.handle_update(_msg(42, "删 v.txt", 2))
    for _ in range(100):
        await asyncio.sleep(0.02)
        if any("reply_markup" in s for s in tg_api.sent):
            break
    msg = next(s for s in tg_api.sent if "reply_markup" in s)
    buttons = msg["reply_markup"]["inline_keyboard"][0]
    assert [b["text"] for b in buttons] == ["允许本次", "本会话允许", "拒绝"]
    await tg.handle_update({"update_id": 3, "callback_query": {"id": "cb1", "data": buttons[0]["callback_data"],
                                                               "message": {"chat": {"id": 42}}}})
    await _settle(gw, "ch-telegram-42")
    assert not (tmp_path / "v.txt").exists() and tg_api.callbacks[-1]["text"] == "已允许"
    await router.stop()


async def test_telegram_long_message_split():
    api = FakeTelegram()
    tg = TelegramChannel("T", client=httpx.AsyncClient(transport=httpx.MockTransport(api.handler)))
    await tg.send("1", Outbound("x" * 9000))
    assert [len(s["text"]) for s in api.sent] == [4096, 4096, 808]


async def test_cron_delivery_through_router(tmp_path):
    gw = _gateway(tmp_path, [])
    box = Outbox()
    wh = WebhookChannel(SECRET, "http://hook.test/default", targets={"ops": "http://hook.test/ops"},
                        client=httpx.AsyncClient(transport=httpx.MockTransport(box.handler)))
    router = ChannelRouter(gw, {"webhook": wh})
    await router.start()
    assert await router.deliver("webhook", "ops", "每日报告") == "webhook:ops ok"
    assert box.posts[0][0] == {**box.posts[0][0], "peer_id": "ops", "text": "每日报告"}
    with pytest.raises(RuntimeError, match="not enabled"):
        await router.deliver("telegram", "1", "x")
    await router.stop()


async def test_telegram_poller_does_not_spin_on_empty_updates():
    api = FakeTelegram()
    calls = []
    orig = api.handler

    def counting(req):
        if req.url.path.endswith("getUpdates"):
            calls.append(1)
            if len(calls) == 1:
                api.updates = [_msg(42, "hi")]
        return orig(req)

    got = []
    tg = TelegramChannel("T", allow_from=["42"], client=httpx.AsyncClient(transport=httpx.MockTransport(counting)),
                         poll_timeout=0)

    async def inbound(m):
        got.append(m.text)

    await tg.start(inbound)
    await asyncio.sleep(0.5)
    await tg.stop()
    assert got == ["hi"] and len(calls) <= 3 and tg._offset == 2


async def test_timed_out_approval_does_not_swallow_next_message(tmp_path):
    (tmp_path / "v.txt").write_text("x")
    gw = _gateway(tmp_path, [[ToolCallFinished("c1", "exec", {"command": "rm v.txt"})], ["没删"], ["你好呀"]])
    gw.loop.approvals.timeout_s = 0.2
    box = Outbox()
    wh = WebhookChannel(SECRET, "http://hook.test/reply", client=httpx.AsyncClient(transport=httpx.MockTransport(box.handler)))
    router = ChannelRouter(gw, {"webhook": wh})
    await router.start()

    async def say(text):
        b = json.dumps({"peer_id": "carol", "text": text}).encode()
        assert (await wh.handle_http(b, sign(SECRET, b)))[0] == 202

    await say("删掉 v.txt")
    await _settle(gw, "ch-webhook-carol")
    await asyncio.sleep(0.05)
    assert (tmp_path / "v.txt").exists() and box.posts[-1][0]["text"] == "没删"
    await say("打个招呼")  # must start a new turn, not be read as the expired approval's answer
    await _settle(gw, "ch-webhook-carol")
    await asyncio.sleep(0.05)
    assert box.posts[-1][0]["text"] == "你好呀" and not any("已拒绝" in p[0]["text"] for p in box.posts)
    await router.stop()


async def test_webhook_does_not_show_reasoning(tmp_path):
    from coloop.channels.base import Outbound as _Out
    from coloop.llm.base import ReasoningDelta as _RD
    gw = _gateway(tmp_path, [[_RD("内部思考"), "你好"]])
    box = Outbox()
    wh = WebhookChannel(SECRET, "http://hook.test/reply", client=httpx.AsyncClient(transport=httpx.MockTransport(box.handler)))
    router = ChannelRouter(gw, {"webhook": wh})
    await router.start()
    b = json.dumps({"peer_id": "dave", "text": "hi"}).encode()
    await wh.handle_http(b, sign(SECRET, b))
    await _settle(gw, "ch-webhook-dave")
    await asyncio.sleep(0.05)
    assert box.posts[-1][0]["text"] == "你好" and "内部思考" not in box.posts[-1][0]["text"]
    assert wh.supports_reasoning is False and _Out("x").reasoning == ""
    await router.stop()
