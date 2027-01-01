---
name: write-skill
description: How to create or update a Coloop skill (SKILL.md format, where to put it). Use when the user asks to turn a workflow into a reusable skill.
version: 1
---

# Writing a Coloop skill

A skill is a directory containing `SKILL.md`, optionally with `scripts/` and `references/`.

## Format

```markdown
---
name: my-skill            # lowercase letters, digits, - and _ ; must be unique
description: One line saying WHAT it does and WHEN to use it (this line is all the model sees up front).
version: 1
requires_tools: [exec]    # optional: hide the skill when these tools are unavailable
---

# Title
Step-by-step instructions, conventions, examples, commands.
Reference bundled files by relative path, e.g. `scripts/check.py`.
```

## Where to put it

| Location | Scope |
|---|---|
| `<workspace>/.coloop/skills/<name>/` or `<workspace>/skills/<name>/` | this project only (highest priority) |
| `~/.coloop-java/skills/<name>/` | all projects |
| `~/.coloop-java/skills/learned/<name>/` | written by the agent via `skill_manage` (if enabled) |

A skill with the same name in a higher-priority location shadows the others.
New skills are picked up at the start of the next session, or immediately after `/skills` in chat.

## Guidelines

- Keep the description specific: it decides whether the skill gets used.
- Write instructions as imperative steps; include exact commands and file paths.
- Put long reference material in `references/` and tell the reader when to open it
  (`skill_view(name, file="references/x.md")`).
- Never put secrets in a skill.
