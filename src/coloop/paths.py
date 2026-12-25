"""Path resolution for Coloop state directory."""
from __future__ import annotations

import os
from pathlib import Path


def coloop_home() -> Path:
    """Return the Coloop state directory (``$COLOOP_HOME`` or ``~/.coloop``)."""
    override = os.environ.get("COLOOP_HOME")
    if override:
        return Path(override).expanduser()
    return Path.home() / ".coloop"


def ensure_home() -> Path:
    home = coloop_home()
    home.mkdir(parents=True, exist_ok=True)
    return home
