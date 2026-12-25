"""Iteration budget for agent loops."""
from __future__ import annotations


class IterationBudget:
    """Caps the number of model turns in a run. ``None`` means unlimited."""

    def __init__(self, max_turns: int | None = None):
        if max_turns is not None and max_turns <= 0:
            raise ValueError("max_turns must be a positive integer or None")
        self.max_turns = max_turns
        self.used = 0

    def consume(self) -> None:
        self.used += 1

    @property
    def remaining(self) -> int | None:
        if self.max_turns is None:
            return None
        return max(0, self.max_turns - self.used)

    @property
    def exhausted(self) -> bool:
        if self.max_turns is None:
            return False
        return self.used >= self.max_turns
