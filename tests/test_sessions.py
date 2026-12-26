"""SQLite persistence: migrations, transcripts, FTS, runs, compactions, audit, loop integration."""
from __future__ import annotations

import pytest

from coloop.core.loop import AgentLoop, RunContext
from coloop.llm.base import FakeProvider, ToolCallFinished
from coloop.llm.router import ModelRouter
from coloop.sessions.db import MIGRATIONS, connect
from coloop.sessions.repo import SessionStore, message_text
from coloop.tools.builtin import register_all
from coloop.tools.registry import ToolRegistry


@pytest.fixture
def store(tmp_path):
    s = SessionStore.open(tmp_path / "state.db")
    yield s
    s.close()


def test_migrations_idempotent_and_wal(tmp_path):
    p = tmp_path / "s.db"
    c1 = connect(p)
    assert c1.execute("PRAGMA journal_mode").fetchone()[0] == "wal"
    c1.close()
    c2 = connect(p)  # re-open: no re-apply
    versions = [r[0] for r in c2.execute("SELECT version FROM schema_migrations")]
    assert versions == list(range(1, len(MIGRATIONS) + 1))
    tables = {r[0] for r in c2.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    assert {"sessions", "messages", "messages_fts", "runs", "compactions", "runs_audit"} <= tables


def test_append_and_load_preserves_order_and_tool_calls(store):
    store.ensure_session("s1", workspace="/w", title="hello")
    msgs = [
        {"role": "user", "content": "hi"},
        {"role": "assistant", "content": None, "tool_calls": [
            {"id": "c1", "type": "function", "function": {"name": "exec", "arguments": '{"command": "ls"}'}}]},
        {"role": "tool", "tool_call_id": "c1", "content": "a.txt"},
        {"role": "assistant", "content": "done"},
    ]
    seqs = [store.append("s1", m, run_id="r1") for m in msgs]
    assert seqs == [1, 2, 3, 4]
    assert store.load_messages("s1") == msgs
    info = store.get_session("s1")
    assert info.title == "hello" and info.message_count == 4 and info.workspace == "/w"


def test_title_set_once(store):
    store.ensure_session("s1", title="first")
    store.ensure_session("s1", title="second")
    assert store.get_session("s1").title == "first"


def test_list_sessions_skips_empty_and_filters_workspace(store):
    store.ensure_session("a", workspace="/w1")
    store.ensure_session("b", workspace="/w2")
    store.ensure_session("empty", workspace="/w1")
    store.append("a", {"role": "user", "content": "x"})
    store.append("b", {"role": "user", "content": "y"})
    assert {s.id for s in store.list_sessions()} == {"a", "b"}
    assert [s.id for s in store.list_sessions(workspace="/w1")] == ["a"]
    assert store.latest_session("/w2").id == "b"
    assert store.latest_session("/nope") is None


def test_find_session_by_prefix(store):
    store.ensure_session("abc123")
    store.ensure_session("abd456")
    assert store.find_session("abc").id == "abc123"
    assert store.find_session("ab") is None  # ambiguous
    assert store.find_session("abd456").id == "abd456"


def test_fts_search_chinese_and_english(store):
    store.ensure_session("s1")
    store.append("s1", {"role": "user", "content": "我的项目代号是蓝鲸计划"})
    store.append("s1", {"role": "assistant", "content": "Noted the codename"})
    hits = store.search_messages("蓝鲸计划")
    assert len(hits) == 1 and hits[0].seq == 1 and "蓝鲸" in hits[0].snippet
    assert store.search_messages("codename")[0].role == "assistant"
    assert store.search_messages("不存在的词") == []


def test_message_text_includes_tool_calls():
    m = {"role": "assistant", "content": "x", "tool_calls": [{"function": {"name": "exec", "arguments": "ls -la"}}]}
    assert "exec ls -la" in message_text(m)


def test_delete_session_cascades(store):
    store.ensure_session("s1")
    store.append("s1", {"role": "user", "content": "蓝鲸"})
    store.start_run("r1", "s1", "m")
    store.add_compaction("s1", 1, "sum", 10, 5)
    store.delete_session("s1")
    for t in ("messages", "runs", "compactions"):
        assert store.conn.execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0] == 0
    assert store.search_messages("蓝鲸") == []


def test_runs_usage_and_compactions(store):
    store.ensure_session("s1")
    store.start_run("r1", "s1", "hunyuan:hy4", "h")
    store.finish_run("r1", "ok", 100, 20, 2)
    store.start_run("r2", "s1", "hunyuan:hy4")
    store.finish_run("r2", "error", 5, 0, 1, "boom")
    assert store.session_usage("s1") == {"runs": 2, "input_tokens": 105, "output_tokens": 20, "turns": 3}
    store.add_compaction("s1", 4, "first", 100, 30)
    store.add_compaction("s1", 8, "second", 120, 40)
    cp = store.latest_compaction("s1")
    assert cp.coverage_to_seq == 8 and cp.summary == "second"
    assert store.compaction_count("s1") == 2


def test_audit_ledger_truncates_detail(store):
    store.audit("policy_deny", session_id="s", tool="exec", verdict="deny", rule="rm_root", detail="x" * 500)
    row = store.list_audit()[0]
    assert row["kind"] == "policy_deny" and row["rule"] == "rm_root" and len(row["detail"]) == 200


# ---------------------------------------------------------------- loop integration
def _loop(store, script, tmp_path):
    reg = ToolRegistry()
    register_all(reg)
    return AgentLoop(ModelRouter(primary=("fake:m", FakeProvider(script)), fallback=[], backoff_base=0), reg,
                     tmp_path, store=store)


async def test_loop_persists_transcript_runs_and_tool_audit(store, tmp_path):
    (tmp_path / "a.txt").write_text("hello")
    loop = _loop(store, [[ToolCallFinished("c1", "read_file", {"path": "a.txt"})], ["it says hello"]], tmp_path)
    rc = RunContext(run_id="", session_id="s1", workspace=tmp_path)
    events = [e async for e in loop.run(rc, "读一下 a.txt")]
    assert events[-1].kind == "run_finished"
    msgs = store.load_messages("s1")
    assert [m["role"] for m in msgs] == ["user", "assistant", "tool", "assistant"]
    assert msgs == rc.history
    run = store.conn.execute("SELECT status, turns FROM runs").fetchone()
    assert tuple(run) == ("ok", 2)
    assert store.get_session("s1").title == "读一下 a.txt"
    assert store.list_audit()[0]["tool"] == "read_file"
    assert rc.run_id == "" and rc.totals["runs"] == 1


async def test_second_run_gets_new_run_id(store, tmp_path):
    loop = _loop(store, [["one"], ["two"]], tmp_path)
    rc = RunContext(run_id="", session_id="s1", workspace=tmp_path)
    ids = []
    for text in ("a", "b"):
        ids += [e.run_id async for e in loop.run(rc, text) if e.kind == "run_started"]
    assert len(set(ids)) == 2
    assert store.conn.execute("SELECT COUNT(*) FROM runs").fetchone()[0] == 2


async def test_failed_run_recorded_as_error(store, tmp_path):
    loop = _loop(store, [], tmp_path)  # script exhausted → provider error
    rc = RunContext(run_id="", session_id="s1", workspace=tmp_path)
    events = [e async for e in loop.run(rc, "x")]
    assert events[-1].kind == "run_failed"
    status, error = store.conn.execute("SELECT status, error FROM runs").fetchone()
    assert status == "error" and error
