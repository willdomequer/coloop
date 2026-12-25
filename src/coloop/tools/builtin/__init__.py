"""Register all builtin tools into a registry."""
from __future__ import annotations

from coloop.tools.registry import ToolRegistry


def register_all(registry: ToolRegistry) -> None:
    from coloop.tools.builtin import files, shell, web

    registry.register(files.read_file)
    registry.register(files.write_file)
    registry.register(files.edit_file)
    registry.register(shell.exec_tool)
    registry.register(web.web_fetch)
