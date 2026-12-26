"""Watch the terminal for a bare Esc key while the agent is running (CodeBuddy-style interrupt).

While active, stdin is put into cbreak mode without echo so single key presses arrive
immediately and stray typing does not garble the streamed output. Arrow/function keys
(``ESC [ …`` / ``ESC O …``) are not treated as Esc. Ctrl+C keeps working (ISIG stays on).
"""
from __future__ import annotations

import asyncio
import contextlib
import os
import sys
import termios
import tty
from collections.abc import Callable, Iterator
from typing import Self

ESC = 0x1B


def has_bare_escape(data: bytes) -> bool:
    """True if ``data`` contains an Esc that is not the start of an escape sequence."""
    for i, b in enumerate(data):
        if b == ESC and (i + 1 == len(data) or data[i + 1] not in b"[O"):
            return True
    return False


def _stdin_fd() -> int:
    """stdin's descriptor, or -1 when stdin is not a real file (pipes in tests, embedded use)."""
    try:
        return sys.stdin.fileno()
    except (AttributeError, ValueError, OSError):
        return -1


class EscWatcher:
    def __init__(self, on_escape: Callable[[], None], fd: int | None = None):
        self.on_escape = on_escape
        self.fd = _stdin_fd() if fd is None else fd
        self._saved: list | None = None
        self._loop: asyncio.AbstractEventLoop | None = None

    @property
    def active(self) -> bool:
        return self._loop is not None

    def start(self) -> bool:
        """Begin watching; returns False (and does nothing) when stdin is not a terminal."""
        if self.active or self.fd < 0 or not os.isatty(self.fd):
            return self.active
        try:
            self._saved = termios.tcgetattr(self.fd)
            tty.setcbreak(self.fd, termios.TCSANOW)
            attrs = termios.tcgetattr(self.fd)
            attrs[3] &= ~termios.ECHO  # lflag: don't echo keys over the streamed reply
            termios.tcsetattr(self.fd, termios.TCSANOW, attrs)
            self._loop = asyncio.get_running_loop()
            self._loop.add_reader(self.fd, self._on_readable)
        except (termios.error, OSError, NotImplementedError, RuntimeError):
            self.stop()
            return False
        return True

    def stop(self) -> None:
        if self._loop is not None:
            with contextlib.suppress(Exception):
                self._loop.remove_reader(self.fd)
            self._loop = None
        if self._saved is not None:
            with contextlib.suppress(termios.error, OSError):
                termios.tcsetattr(self.fd, termios.TCSANOW, self._saved)
            self._saved = None

    @contextlib.contextmanager
    def paused(self) -> Iterator[None]:
        """Hand the terminal to another prompt (e.g. the approval picker) temporarily."""
        was_active = self.active
        self.stop()
        try:
            yield
        finally:
            if was_active:
                self.start()

    def _on_readable(self) -> None:
        try:
            data = os.read(self.fd, 1024)
        except OSError:
            return
        if has_bare_escape(data):
            self.on_escape()

    def __enter__(self) -> Self:
        self.start()
        return self

    def __exit__(self, *exc: object) -> None:
        self.stop()
