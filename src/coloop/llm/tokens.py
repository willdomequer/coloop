"""Rough token estimation and a small model context-window table."""
from __future__ import annotations

# Conservative default windows (tokens). Unknown models use DEFAULT_WINDOW.
MODEL_WINDOWS: dict[str, int] = {
    "hy4": 1_048_576,  # covers hy4 and hy4-flash
    "gpt-4o": 128_000,
    "gpt-4o-mini": 128_000,
    "gpt-4.1": 1_000_000,
    "gpt-4.1-mini": 1_000_000,
    "o3": 200_000,
    "o4-mini": 200_000,
    "claude-sonnet": 200_000,
    "claude-opus": 200_000,
    "claude-haiku": 200_000,
    "deepseek-chat": 64_000,
    "deepseek-reasoner": 64_000,
    "qwen": 32_000,
    "llama": 8_000,
    "mistral": 32_000,
}
DEFAULT_WINDOW = 32_000


def estimate_tokens(text: str) -> int:
    """Very rough estimate: ~3 chars per token for mixed text."""
    if not text:
        return 0
    return max(1, (len(text) + 2) // 3)


def model_window(model: str) -> int:
    name = model.lower()
    for key, win in MODEL_WINDOWS.items():
        if key in name:
            return win
    return DEFAULT_WINDOW
