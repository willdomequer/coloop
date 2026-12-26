"""Skills: frontmatter, source priority, availability, prompt index, skill tools."""
from __future__ import annotations

from pathlib import Path

import pytest

from coloop.core.loop import AgentLoop, RunContext
from coloop.llm.base import FakeProvider, ToolCallFinished
from coloop.llm.router import ModelRouter
from coloop.skills.loader import SkillError, SkillRegistry, parse_frontmatter
from coloop.tools.base import ToolContext
from coloop.tools.builtin import register_all
from coloop.tools.builtin import skills as sk
from coloop.tools.registry import ToolRegistry


def _skill(root: Path, name: str, desc: str = "does things", body: str = "Step 1.", extra: str = "") -> Path:
    d = root / name
    d.mkdir(parents=True, exist_ok=True)
    (d / "SKILL.md").write_text(f"---\nname: {name}\ndescription: {desc}\n{extra}---\n\n{body}\n")
    return d


def test_parse_frontmatter_forms():
    meta, body = parse_frontmatter(
        "---\nname: x\ndescription: \"quoted: yes\"\nrequires_tools: [exec, web_fetch]\n"
        "triggers:\n  - deploy\n  - 发布\nlong: >\n  folded\n  text\n---\n# Body\n")
    assert meta == {"name": "x", "description": "quoted: yes", "requires_tools": ["exec", "web_fetch"],
                    "triggers": ["deploy", "发布"], "long": "folded text"}
    assert body == "# Body"
    with pytest.raises(SkillError):
        parse_frontmatter("no frontmatter")
    with pytest.raises(SkillError):
        parse_frontmatter("---\nname: x\n")


def test_sources_priority_shadowing_and_errors(tmp_path):
    ws, home = tmp_path / "ws", tmp_path / "home"
    _skill(ws / ".coloop" / "skills", "deploy", "workspace deploy")
    _skill(home / "skills", "deploy", "personal deploy")
    _skill(home / "skills", "notes", "personal notes")
    _skill(home / "skills" / "learned", "learned-one", "learned")
    bad = home / "skills" / "broken"
    bad.mkdir(parents=True)
    (bad / "SKILL.md").write_text("---\nname: Bad Name\ndescription: x\n---\nbody")
    reg = SkillRegistry(ws, home).scan()
    assert reg.get("deploy").source == "workspace" and reg.get("deploy").description == "workspace deploy"
    assert [s.source for s in reg.shadowed] == ["personal"]
    assert reg.get("learned-one").source == "learned"
    assert reg.get("write-skill").source == "builtin"  # bundled
    assert reg.get("notes") and len(reg.errors) == 1 and "invalid skill name" in reg.errors[0]


def test_requires_tools_hides_unavailable_and_index_block(tmp_path):
    home = tmp_path / "home"
    _skill(home / "skills", "web-research", "research online", extra="requires_tools: [web_search]\n")
    _skill(home / "skills", "commit-msg", "write commit messages")
    reg = SkillRegistry(None, home).scan({"exec", "skill_view"})
    assert not reg.get("web-research").available and reg.get("web-research").missing_tools == ["web_search"]
    block = reg.index_block()
    assert "- commit-msg: write commit messages" in block and "web-research" not in block
    assert "skill_view(name) FIRST" in block


def _ctx(reg, untrusted=False):
    return ToolContext(run_id="r", session_id="s", agent_id="main", workspace=None,
                       extra={"skills": reg, "untrusted": untrusted})


async def test_skill_view_body_files_and_traversal(tmp_path):
    home = tmp_path / "home"
    d = _skill(home / "skills", "deploy", body="Run scripts/go.sh")
    (d / "scripts").mkdir()
    (d / "scripts" / "go.sh").write_text("echo deploy")
    (home / "secret.txt").write_text("nope")
    reg = SkillRegistry(None, home).scan()
    out = await sk.skill_view(_ctx(reg), sk.SkillViewArgs(name="deploy"))
    assert "Run scripts/go.sh" in out and "- scripts/go.sh" in out and str(d) in out
    assert await sk.skill_view(_ctx(reg), sk.SkillViewArgs(name="deploy", file="scripts/go.sh")) == "echo deploy"
    assert "outside" in await sk.skill_view(_ctx(reg), sk.SkillViewArgs(name="deploy", file="../../secret.txt"))
    assert "unknown skill" in await sk.skill_view(_ctx(reg), sk.SkillViewArgs(name="nope"))
    listing = await sk.skill_list(_ctx(reg), sk.SkillListArgs())
    assert "deploy [personal]" in listing and "write-skill [builtin]" in listing


SKILL_TEXT = "---\nname: weekly-report\ndescription: write the weekly report\n---\n\n1. Collect done items.\n"


async def test_skill_manage_create_patch_delete_with_history(tmp_path):
    reg = SkillRegistry(None, tmp_path / "home").scan()
    M = sk.SkillManageArgs
    out = await sk.skill_manage(_ctx(reg), M(action="create", name="weekly-report", content=SKILL_TEXT))
    assert out.startswith("created") and reg.get("weekly-report").source == "learned"
    assert "exists" in await sk.skill_manage(_ctx(reg), M(action="create", name="weekly-report", content=SKILL_TEXT))
    out = await sk.skill_manage(_ctx(reg), M(action="patch", name="weekly-report", old="Collect", new="Gather"))
    assert out.startswith("patched") and "Gather done items" in reg.get("weekly-report").body()
    hist = reg.learned_dir / ".history" / "weekly-report"
    assert len(list(hist.glob("*.md"))) == 1
    assert (await sk.skill_manage(_ctx(reg), M(action="delete", name="weekly-report"))).startswith("deleted")
    assert reg.get("weekly-report") is None and len(list(hist.glob("*.md"))) == 2


async def test_skill_manage_validation_and_untrusted_refusal(tmp_path):
    reg = SkillRegistry(None, tmp_path / "home").scan()
    M = sk.SkillManageArgs
    assert "invalid skill name" in await sk.skill_manage(_ctx(reg), M(action="create", name="Bad!", content=SKILL_TEXT))
    assert "must equal" in await sk.skill_manage(_ctx(reg), M(action="create", name="other", content=SKILL_TEXT))
    assert "frontmatter" in await sk.skill_manage(_ctx(reg), M(action="create", name="x", content="just text"))
    assert "refused" in await sk.skill_manage(_ctx(reg, untrusted=True),
                                              M(action="create", name="weekly-report", content=SKILL_TEXT))
    assert "only learned skills" in await sk.skill_manage(_ctx(reg), M(action="patch", name="write-skill",
                                                                       old="a", new="b"))


def test_workshop_flag_controls_skill_manage():
    reg = ToolRegistry()
    register_all(reg, skills=True)
    assert {"skill_list", "skill_view"} <= set(reg.names()) and "skill_manage" not in reg.names()
    reg2 = ToolRegistry()
    register_all(reg2, skills=True, workshop=True)
    assert "skill_manage" in reg2.names()


async def test_new_skill_visible_in_next_session_and_viewable(tmp_path):
    home = tmp_path / "home"
    skills = SkillRegistry(tmp_path, home)
    reg = ToolRegistry()
    register_all(reg, skills=True)
    p = FakeProvider([["hi"], [ToolCallFinished("c1", "skill_view", {"name": "commit-msg"})], ["done"]])
    loop = AgentLoop(ModelRouter(primary=("f:m", p), fallback=[]), reg, tmp_path, skills=skills)
    _ = [e async for e in loop.run(RunContext(run_id="", session_id="s1", workspace=tmp_path), "hi")]
    assert "commit-msg" not in p.calls[0].messages[0]["content"]
    _skill(home / "skills", "commit-msg", "write commit messages in team format", body="Prefix with [coloop].")
    events = [e async for e in loop.run(RunContext(run_id="", session_id="s2", workspace=tmp_path), "写提交信息")]
    assert "- commit-msg: write commit messages in team format" in p.calls[1].messages[0]["content"]
    viewed = next(e for e in events if e.kind == "tool_finished")
    assert viewed.ok and "Prefix with [coloop]." in viewed.result_preview
