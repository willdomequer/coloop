"""Register builtin tools into a registry."""
from __future__ import annotations

from coloop.tools.registry import ToolRegistry


def register_all(
    registry: ToolRegistry,
    *,
    memory: bool = False,
    skills: bool = False,
    workshop: bool = False,
    sessions: bool = False,
    cron: bool = False,
    delegate: bool = False,
) -> None:
    """Core tools always; memory / skills / session_search only when their backing service exists."""
    from coloop.tools.builtin import agent, files, shell, web

    for t in (files.read_file, files.write_file, files.edit_file, shell.exec_tool, web.web_fetch,
              agent.todo, agent.clarify):
        registry.register(t)
    if memory:
        from coloop.tools.builtin import memory as mem

        for t in (mem.memory_read, mem.memory_write, mem.memory_search):
            registry.register(t)
    if skills:
        from coloop.tools.builtin import skills as sk

        registry.register(sk.skill_list)
        registry.register(sk.skill_view)
        if workshop:
            registry.register(sk.skill_manage)
    if sessions:
        registry.register(agent.session_search)
    if cron:
        from coloop.tools.builtin import cron_tool

        for t in (cron_tool.cron_add, cron_tool.cron_list, cron_tool.cron_remove):
            registry.register(t)
    if delegate:
        from coloop.subagents.spawn import delegate_task

        registry.register(delegate_task)
