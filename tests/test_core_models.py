"""Tests for events, errors and iteration budget (M0 step 2)."""
import pytest

from coloop.core.budget import IterationBudget
from coloop.core.errors import (
    AbortedError,
    AuthError,
    ContextOverflowError,
    RetryableError,
    ToolError,
    ToolTimeout,
    classify_error,
)
from coloop.core.events import (
    ApprovalRequested,
    ContextCompacted,
    MessageDelta,
    ReasoningDelta,
    RunAborted,
    RunEvent,
    RunFailed,
    RunFinished,
    RunStarted,
    ToolFinished,
    ToolStarted,
)


def test_budget_default_unlimited():
    b = IterationBudget()
    for _ in range(1000):
        assert not b.exhausted
        b.consume()
    assert not b.exhausted


def test_budget_limit():
    b = IterationBudget(max_turns=2)
    assert not b.exhausted
    b.consume()
    assert not b.exhausted
    b.consume()
    assert b.exhausted
    assert b.remaining == 0


def test_budget_rejects_non_positive():
    with pytest.raises(ValueError):
        IterationBudget(max_turns=0)


def test_event_union_constructors():
    ev = RunStarted(run_id="r1", session_id="s1")
    assert ev.kind == "run_started"
    assert MessageDelta(run_id="r1", text="hi").kind == "message_delta"
    assert ReasoningDelta(run_id="r1", text="t").kind == "reasoning_delta"
    assert ToolStarted(run_id="r1", call_id="c1", name="exec", args_summary="ls").kind == "tool_started"
    tf = ToolFinished(run_id="r1", call_id="c1", ok=True, result_preview="out", duration_ms=12)
    assert tf.kind == "tool_finished"
    assert ApprovalRequested(run_id="r1", call_id="c1", summary="rm -rf x", options=("allow_once", "deny")).kind == "approval_requested"
    assert ContextCompacted(run_id="r1", before_tokens=100, after_tokens=10).kind == "context_compacted"
    assert RunFinished(run_id="r1", text="done", usage={"input_tokens": 1, "output_tokens": 2}).kind == "run_finished"
    assert RunFailed(run_id="r1", error="boom", retryable=True).kind == "run_failed"
    assert RunAborted(run_id="r1", reason="user").kind == "run_aborted"
    assert isinstance(ev, RunEvent)


def test_error_classification():
    assert isinstance(classify_error(RetryableError("429")), RetryableError)
    assert classify_error(AuthError("bad key")) is not None
    assert isinstance(classify_error(TimeoutError("t")), RetryableError)
    assert isinstance(classify_error(ConnectionError("c")), RetryableError)
    assert isinstance(classify_error(ValueError("v")), Exception)
    assert classify_error(ContextOverflowError("too long")).__class__ is ContextOverflowError
    assert classify_error(ToolTimeout("t")).__class__ is ToolTimeout
    assert classify_error(ToolError("x")).__class__ is ToolError
    assert classify_error(AbortedError("a")).__class__ is AbortedError
