"""Shell command safety rules: shlex-based segments → hardline / danger / safe verdicts.

- hardline: refused in every permission mode (never even asked)
- danger:   needs human approval (ASK) unless the mode is full
- safe:     runs without approval in auto mode
"""
from __future__ import annotations

import re
import shlex
from dataclasses import dataclass
from pathlib import Path

SAFE = "safe"
DANGER = "danger"
HARDLINE = "hardline"
_RANK = {SAFE: 0, DANGER: 1, HARDLINE: 2}


@dataclass(frozen=True, slots=True)
class RuleMatch:
    verdict: str
    rule: str
    reason: str

    @property
    def rank(self) -> int:
        return _RANK[self.verdict]


DEFAULT_MATCH = RuleMatch(SAFE, "default", "未命中危险模式")

_ENV_ASSIGN = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*=")
_REDIRECT_RE = re.compile(r"(?:\d|&)?>>?\s*([^\s;&|]+)")
_FORK_BOMB = re.compile(r":\s*\(\s*\)\s*\{[^}]*:\s*\|\s*[^}]*&")
_SUBST = re.compile(r"\$\(([^()]*)\)|`([^`]*)`")
_DEV_TARGET = re.compile(r"^/dev/(sd|disk|rdisk|nvme|hd|mmcblk|md|mapper|ada)")

_SHELLS = {"sh", "bash", "zsh", "dash", "ksh", "fish"}
_WRAPPERS = {"sudo", "doas", "env", "command", "nohup", "nice", "time", "exec", "builtin"}
_DOWNLOADERS = {"curl", "wget", "fetch"}
_HOME_TARGETS = {"/", "/*", "~", "~/", "~/*", "$HOME", "$HOME/", "$HOME/*", "${HOME}", "${HOME}/*"}
_DELETERS = {"rm", "rmdir", "unlink", "shred", "truncate"}
_MUTATORS = {"mv", "chmod", "chown", "chgrp"}
_PROCESS_KILLERS = {"kill", "pkill", "killall"}
_PKG_MANAGERS = {"pip", "pip3", "pipx", "npm", "pnpm", "yarn", "brew", "apt", "apt-get", "gem", "cargo", "conda"}
_HARDLINE_CMDS = {"shutdown", "reboot", "halt", "poweroff"}


def split_segments(command: str) -> list[str]:
    """Split on &&, ||, ;, |, & and newlines while respecting quotes."""
    return [seg for seg, _ in split_with_separators(command)]


def split_with_separators(command: str) -> list[tuple[str, str]]:
    """``[(segment, separator_after)]``; the last separator is ``""``."""
    segs: list[tuple[str, str]] = []
    buf: list[str] = []
    quote: str | None = None
    i = 0
    n = len(command)
    while i < n:
        ch = command[i]
        if quote:
            buf.append(ch)
            if ch == "\\" and quote == '"' and i + 1 < n:
                i += 1
                buf.append(command[i])
            elif ch == quote:
                quote = None
            i += 1
            continue
        if ch in ("'", '"'):
            quote = ch
            buf.append(ch)
            i += 1
            continue
        if ch == "\\" and i + 1 < n:
            buf.append(ch)
            buf.append(command[i + 1])
            i += 2
            continue
        if command[i:i + 2] in ("&&", "||"):
            segs.append(("".join(buf), command[i:i + 2]))
            buf = []
            i += 2
            continue
        if ch in ";|&\n":
            segs.append(("".join(buf), ch))
            buf = []
            i += 1
            continue
        buf.append(ch)
        i += 1
    segs.append(("".join(buf), ""))
    return [(seg.strip(), sep) for seg, sep in segs if seg.strip()]


def tokenize(segment: str) -> list[str]:
    try:
        return shlex.split(segment, posix=True)
    except ValueError:
        return segment.split()


def _is_home_or_root(target: str) -> bool:
    t = target.strip()
    return t in _HOME_TARGETS or t.rstrip("/") in ("", "~", "$HOME")


def _outside_workspace(target: str, workspace: Path | None) -> bool:
    if not target or target.startswith(("&", "/dev/null")) or target == "-":
        return False
    if target.startswith(("~", "$HOME", "${HOME}")):
        return True
    p = Path(target)
    if not p.is_absolute():
        return False
    ws = (workspace or Path.cwd()).resolve()
    try:
        p.resolve().relative_to(ws)
        return False
    except ValueError:
        return True


def _unwrap(tokens: list[str]) -> tuple[str, list[str], bool]:
    """Return (command basename, args, used_sudo), skipping env assignments and wrappers."""
    i = 0
    used_sudo = False
    while i < len(tokens):
        t = tokens[i]
        if _ENV_ASSIGN.match(t):
            i += 1
            continue
        base = Path(t).name
        if base in _WRAPPERS:
            used_sudo = used_sudo or base in ("sudo", "doas")
            i += 1
            while i < len(tokens) and tokens[i].startswith("-"):
                i += 1
            continue
        return base, tokens[i + 1:], used_sudo
    return "", [], used_sudo


def _check_segment(seg: str, tokens: list[str], workspace: Path | None) -> RuleMatch:
    for m in _REDIRECT_RE.finditer(seg):
        target = m.group(1).strip("'\"")
        if _DEV_TARGET.match(target):
            return RuleMatch(HARDLINE, "device_write", f"写入设备文件 {target}")
        if _outside_workspace(target, workspace):
            return RuleMatch(DANGER, "write_outside", f"重定向写入工作区外：{target}")

    cmd, args, sudo = _unwrap(tokens)
    if not cmd:
        return DEFAULT_MATCH

    if cmd.startswith("mkfs"):
        return RuleMatch(HARDLINE, "mkfs", "格式化文件系统")
    if cmd in _HARDLINE_CMDS:
        return RuleMatch(HARDLINE, "system_power", f"系统电源命令：{cmd}")
    if cmd == "diskutil" and args and args[0] in ("eraseDisk", "eraseVolume", "zeroDisk", "partitionDisk"):
        return RuleMatch(HARDLINE, "diskutil", "抹除磁盘")
    if cmd == "dd" and any(a.startswith("of=/dev/") for a in args):
        return RuleMatch(HARDLINE, "dd_device", "dd 写入设备文件")
    if (
        cmd == "chmod"
        and any(a in ("-R", "--recursive") for a in args)
        and any(_is_home_or_root(a) for a in args)
        and any(a in ("777", "0777", "a+rwx") for a in args)
    ):
        return RuleMatch(HARDLINE, "chmod_root", "递归开放根目录权限")

    # nested shell: bash -c "..." / eval "..."
    if cmd in _SHELLS and "-c" in args:
        k = args.index("-c")
        if k + 1 < len(args):
            inner = analyze_command(args[k + 1], workspace)
            if inner.verdict != SAFE:
                return inner
    if cmd == "eval" and args:
        inner = analyze_command(" ".join(args), workspace)
        if inner.verdict != SAFE:
            return inner

    if cmd in _DELETERS:
        targets = [a for a in args if not a.startswith("-")]
        recursive = cmd == "rm" and any(
            a in ("-r", "-R", "--recursive") or (a.startswith("-") and not a.startswith("--") and ("r" in a or "R" in a))
            for a in args
        )
        if any(_is_home_or_root(t) for t in targets):
            return RuleMatch(HARDLINE, "rm_root", "递归删除根目录或家目录")
        if recursive and ".." in targets:
            return RuleMatch(HARDLINE, "rm_parent", "递归删除上级目录")
        if recursive and any(t in ("*", "./", ".") for t in targets):
            return RuleMatch(DANGER, "rm_wildcard", "删除整个当前目录的内容")
        if not targets:
            return RuleMatch(DANGER, "rm", f"{cmd} 未指定目标")
        return RuleMatch(DANGER, "rm", f"删除文件：{' '.join(targets[:3])}")

    if cmd == "find" and ("-delete" in args or "-exec" in args):
        return RuleMatch(DANGER, "find_delete", "find 删除文件或执行命令")
    if cmd == "xargs":
        sub = next((a for a in args if not a.startswith("-")), "")
        if sub and Path(sub).name in _DELETERS | _MUTATORS | _SHELLS:
            return RuleMatch(DANGER, "xargs", f"xargs 调用 {sub}")

    if cmd in _PKG_MANAGERS:
        first = args[0] if args else ""
        if cmd in ("pip", "pip3", "pipx") and first in ("install", "uninstall"):
            return RuleMatch(DANGER, "pip_install", f"pip {first} 修改 Python 环境")
        is_global = "-g" in args or "--global" in args or (cmd == "yarn" and "global" in args)
        installs = any(a in ("install", "i", "add", "uninstall", "remove", "rm") for a in args)
        if cmd in ("npm", "pnpm", "yarn") and is_global and (installs or cmd == "yarn"):
            return RuleMatch(DANGER, "npm_global", f"{cmd} 全局安装")
        if cmd == "brew" and first in ("install", "uninstall", "upgrade", "reinstall"):
            return RuleMatch(DANGER, "brew_install", f"brew {first} 修改系统软件")
        if cmd in ("apt", "apt-get") and first in ("install", "remove", "purge", "upgrade", "dist-upgrade", "autoremove"):
            return RuleMatch(DANGER, "apt", f"{cmd} {first} 修改系统软件")
        if cmd in ("gem", "cargo", "conda") and first in ("install", "uninstall", "remove"):
            return RuleMatch(DANGER, f"{cmd}_install", f"{cmd} {first} 安装/卸载软件包")

    if cmd == "git" and args:
        sub = next((a for a in args if not a.startswith("-")), "")
        if sub == "push" and any(
            a in ("--force", "-f", "--delete") or a.startswith("--force-with-lease") for a in args
        ):
            return RuleMatch(DANGER, "git_force_push", "git 强制推送")
        if sub == "reset" and "--hard" in args:
            return RuleMatch(DANGER, "git_reset_hard", "git reset --hard 丢弃本地改动")
        if sub == "clean":
            return RuleMatch(DANGER, "git_clean", "git clean 删除未跟踪文件")
        if sub == "branch" and "-D" in args:
            return RuleMatch(DANGER, "git_branch_delete", "git 强制删除分支")
        if sub == "checkout" and "--" in args:
            after = args[args.index("--") + 1:]
            if after and after[0] in (".", "*", ":/"):
                return RuleMatch(DANGER, "git_discard", f"git checkout -- {after[0]} 丢弃改动")

    if cmd in _MUTATORS:
        return RuleMatch(DANGER, cmd, f"修改文件/权限：{cmd}")
    if cmd in _PROCESS_KILLERS:
        return RuleMatch(DANGER, cmd, f"终止进程：{cmd}")
    if sudo:
        return RuleMatch(DANGER, "sudo", "使用 sudo 提权执行")
    return DEFAULT_MATCH


def analyze_command(command: str, workspace: Path | None = None) -> RuleMatch:
    """Highest-severity rule match across all segments of a shell command."""
    if not command.strip():
        return DEFAULT_MATCH
    if _FORK_BOMB.search(command):
        return RuleMatch(HARDLINE, "fork_bomb", "fork 炸弹")
    best = DEFAULT_MATCH
    for m in _SUBST.finditer(command):  # $(...) and `...` run too
        inner = analyze_command(m.group(1) or m.group(2) or "", workspace)
        if inner.rank > best.rank:
            best = inner
        if best.verdict == HARDLINE:
            return best
    parts = split_with_separators(command)
    segments = [seg for seg, _ in parts]
    tokens = [tokenize(s) for s in segments]
    for i, (seg, tk) in enumerate(zip(segments, tokens)):
        if not tk:
            continue
        match = _check_segment(seg, tk, workspace)
        if match.rank > best.rank:
            best = match
        if best.verdict == HARDLINE:
            return best
        if parts[i][1] == "|" and i + 1 < len(tokens) and tokens[i + 1]:
            cmd, _, _ = _unwrap(tk)
            nxt, _, _ = _unwrap(tokens[i + 1])
            if cmd in _DOWNLOADERS and (nxt in _SHELLS or nxt in ("python", "python3", "perl", "ruby", "node")):
                return RuleMatch(HARDLINE, "pipe_to_shell", "下载内容直接交给解释器执行")
    return best
