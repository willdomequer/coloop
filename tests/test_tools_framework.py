"""Tests for tools framework: registry, executor, approval-free M0 (M0 step 4)."""
import asyncio

import pytest
from pydantic import BaseModel

from coloop.tools.base import ToolContext, ToolResult, ToolSpec
from coloop.tools.executor import ToolExecutor
from coloop.tools.registry import ToolRegistry, tool


class EchoArgs(BaseModel):
    text: str


@tool(name="echo", description="echo text", capability="read")
async def echo(ctx: ToolContext, args: EchoArgs) -> str:
    return args.text


class SlowArgs(BaseModel):
    ms: int = 50


@tool(name="slow", description="sleep", capability="read", parallel_safe=True)
async def slow(ctx: ToolContext, args: SlowArgs) -> str:
    await asyncio.sleep(args.ms / 1000)
    return f"slept {args.ms}"


@tool(name="boom", description="always fails", capability="read")
async def boom(ctx: ToolContext, args: EchoArgs) -> str:
    raise RuntimeError("kaboom")


def _ctx():
    return ToolContext(run_id="r1", session_id="s1", agent_id="main", workspace=None)  # type: ignore[arg-type]


def test_registry_register_and_schema():
    reg = ToolRegistry()
    reg.register(echo)
    specs = reg.schemas()
    assert len(specs) == 1
    fn = specs[0]["function"]
    assert specs[0]["type"] == "function"
    assert fn["name"] == "echo"
    assert fn["description"] == "echo text"
    assert fn["parameters"]["properties"]["text"]["type"] == "string"
    assert "text" in fn["parameters"]["required"]


def test_registry_rejects_duplicate():
    reg = ToolRegistry()
    reg.register(echo)
    with pytest.raises(ValueError):
        reg.register(echo)


def test_registry_unknown_tool():
    reg = ToolRegistry()
    assert reg.get("nope") is None


def test_tool_spec_metadata():
    spec = echo.spec
    assert isinstance(spec, ToolSpec)
    assert spec.capability == "read"
    assert spec.parallel_safe is True
    assert spec.max_result_chars == 20_000


async def test_executor_single_call():
    reg = ToolRegistry()
    reg.register(echo)
    ex = ToolExecutor(reg)
    results = await ex.run_batch(
        [{"id": "c1", "name": "echo", "arguments": {"text": "hi"}}], _ctx())
    assert [(r.call_id, r.ok, r.content) for r in results] == [("c1", True, "hi")]
    assert isinstance(results[0], ToolResult)


async def test_executor_preserves_call_order_when_parallel():
    reg = ToolRegistry()
    reg.register(slow)
    ex = ToolExecutor(reg)
    calls = [
        {"id": "a", "name": "slow", "arguments": {"ms": 120}},
        {"id": "b", "name": "slow", "arguments": {"ms": 10}},
        {"id": "c", "name": "slow", "arguments": {"ms": 60}},
    ]
    results = await ex.run_batch(calls, _ctx())
    assert [r.call_id for r in results] == ["a", "b", "c"]
    assert [r.content for r in results] == ["slept 120", "slept 10", "slept 60"]


async def test_executor_error_becomes_tool_error_result():
    reg = ToolRegistry()
    reg.register(boom)
    ex = ToolExecutor(reg)
    results = await ex.run_batch([{"id": "x", "name": "boom", "arguments": {"text": "t"}}], _ctx())
    assert results[0].ok is False
    assert "kaboom" in results[0].content


async def test_executor_unknown_tool():
    reg = ToolRegistry()
    ex = ToolExecutor(reg)
    results = await ex.run_batch([{"id": "x", "name": "ghost", "arguments": {}}], _ctx())
    assert results[0].ok is False
    assert "unknown tool" in results[0].content.lower()


async def test_executor_invalid_arguments():
    reg = ToolRegistry()
    reg.register(echo)
    ex = ToolExecutor(reg)
    results = await ex.run_batch([{"id": "x", "name": "echo", "arguments": {"nope": 1}}], _ctx())
    assert results[0].ok is False
    assert "argument" in results[0].content.lower() or "validation" in results[0].content.lower()


async def test_executor_timeout():
    reg = ToolRegistry()
    reg.register(slow)
    ex = ToolExecutor(reg, default_timeout=0.05)
    results = await ex.run_batch([{"id": "x", "name": "slow", "arguments": {"ms": 300}}], _ctx())
    assert results[0].ok is False
    assert "timeout" in results[0].content.lower()


async def test_executor_truncates_result():
    class BigArgs(BaseModel):
        pass

    @tool(name="big", description="big", capability="read", max_result_chars=50)
    async def big(ctx: ToolContext, args: BigArgs) -> str:
        return "x" * 500

    reg = ToolRegistry()
    reg.register(big)
    ex = ToolExecutor(reg)
    results = await ex.run_batch([{"id": "x", "name": "big", "arguments": {}}], _ctx())
    assert results[0].ok is True
    assert len(results[0].content) < 200
    assert "truncated" in results[0].content.lower()


async def test_executor_write_tools_are_serialized():
    order = []

    class NArgs(BaseModel):
        n: int

    @tool(name="rec", description="record", capability="write", parallel_safe=True)
    async def rec(ctx: ToolContext, args: NArgs) -> str:
        order.append(args.n)
        await asyncio.sleep(0.01)
        return str(args.n)

    reg = ToolRegistry()
    reg.register(rec)
    ex = ToolExecutor(reg)
    calls = [{"id": str(i), "name": "rec", "arguments": {"n": i}} for i in range(3)]
    results = await ex.run_batch(calls, _ctx())
    assert order == [0, 1, 2]
    assert [r.content for r in results] == ["0", "1", "2"]
