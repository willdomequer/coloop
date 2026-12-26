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


def _is_wide(ch: str) -> bool:
    o = ord(ch)
    return (0x2E80 <= o <= 0x9FFF) or (0xAC00 <= o <= 0xD7AF) or (0xF900 <= o <= 0xFAFF) or (0xFF00 <= o <= 0xFFEF)


def estimate_tokens(text: str) -> int:
    """Rough, slightly conservative estimate: ~1 token per CJK char, ~3.5 chars per token otherwise.

    The agent loop additionally calibrates against provider-reported usage.
    """
    if not text:
        return 0
    wide = sum(1 for ch in text if _is_wide(ch))
    return max(1, wide + (len(text) - wide + 2) * 2 // 7)


def model_window(model: str) -> int:
    name = model.lower()
    for key, win in MODEL_WINDOWS.items():
        if key in name:
            return win
    return DEFAULT_WINDOW
