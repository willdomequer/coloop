"""Error taxonomy for the agent loop and providers."""
from __future__ import annotations


class ColoopError(Exception):
    """Base error."""


class RetryableError(ColoopError):
    """Transient failure (rate limit, 5xx, network). Safe to retry / fall back."""

    def __init__(self, message: str = "", status_code: int | None = None):
        super().__init__(message)
        self.status_code = status_code


class AuthError(ColoopError):
    """Authentication / authorization failure. Do not retry."""


class ContextOverflowError(ColoopError):
    """Request exceeds the model context window."""


class ToolError(ColoopError):
    """A tool failed in a controlled way."""


class ToolTimeout(ColoopError):
    """A tool exceeded its time budget."""


class AbortedError(ColoopError):
    """The run was cancelled by the user or the system."""


def classify_error(exc: BaseException) -> BaseException:
    """Normalize arbitrary exceptions into the Coloop taxonomy."""
    if isinstance(exc, (RetryableError, AuthError, ContextOverflowError, ToolError, ToolTimeout, AbortedError)):
        return exc
    if isinstance(exc, (TimeoutError, ConnectionError, OSError)):
        return RetryableError(str(exc))
    return exc
