"""Tests for builtin tools: files, shell, web (M0 step 5)."""

import httpx
import pytest

from coloop.tools.base import ToolContext
from coloop.tools.builtin.files import (
    EditFileArgs,
    ReadFileArgs,
    WriteFileArgs,
    edit_file,
    read_file,
    write_file,
)
from coloop.tools.builtin.shell import ExecArgs, exec_tool
from coloop.tools.builtin.web import WebFetchArgs, is_private_url, web_fetch
from coloop.tools.registry import ToolRegistry


def _ctx(ws):
    return ToolContext(run_id="r", session_id="s", agent_id="main", workspace=ws)


# ---------------------------------------------------------------- files
async def test_read_file(tmp_path):
    f = tmp_path / "a.txt"
    f.write_text("line1\nline2\nline3\n")
    out = await read_file(_ctx(tmp_path), ReadFileArgs(path="a.txt"))
    assert "line1" in out and "line3" in out


async def test_read_file_offset_limit(tmp_path):
    f = tmp_path / "a.txt"
    f.write_text("\n".join(f"l{i}" for i in range(10)))
    out = await read_file(_ctx(tmp_path), ReadFileArgs(path="a.txt", offset=2, limit=3))
    assert "l2" in out and "l4" in out and "l5" not in out


async def test_read_file_missing(tmp_path):
    out = await read_file(_ctx(tmp_path), ReadFileArgs(path="nope.txt"))
    assert "not found" in out.lower() or "error" in out.lower()


async def test_read_file_blocks_path_escape(tmp_path):
    (tmp_path / "ws").mkdir()
    out = await read_file(_ctx(tmp_path / "ws"), ReadFileArgs(path="../secret.txt"))
    assert "outside" in out.lower() or "error" in out.lower()


async def test_write_file(tmp_path):
    out = await write_file(_ctx(tmp_path), WriteFileArgs(path="sub/x.txt", content="hello"))
    assert (tmp_path / "sub" / "x.txt").read_text() == "hello"
    assert "wrote" in out.lower() or "x.txt" in out


async def test_write_file_blocks_escape(tmp_path):
    out = await write_file(_ctx(tmp_path), WriteFileArgs(path="../evil.txt", content="x"))
    assert not (tmp_path.parent / "evil.txt").exists()
    assert "outside" in out.lower() or "error" in out.lower()


async def test_edit_file(tmp_path):
    f = tmp_path / "a.txt"
    f.write_text("hello world")
    out = await edit_file(_ctx(tmp_path), EditFileArgs(path="a.txt", old="world", new="coloop"))
    assert f.read_text() == "hello coloop"
    assert "edited" in out.lower() or "a.txt" in out


async def test_edit_file_old_not_found(tmp_path):
    f = tmp_path / "a.txt"
    f.write_text("hello")
    out = await edit_file(_ctx(tmp_path), EditFileArgs(path="a.txt", old="zzz", new="y"))
    assert "not found" in out.lower()
    assert f.read_text() == "hello"


# ---------------------------------------------------------------- shell
async def test_exec_basic(tmp_path):
    out = await exec_tool(_ctx(tmp_path), ExecArgs(command="echo hi"))
    assert "hi" in out


async def test_exec_exit_code(tmp_path):
    out = await exec_tool(_ctx(tmp_path), ExecArgs(command="exit 3"))
    assert "3" in out


async def test_exec_cwd_is_workspace(tmp_path):
    out = await exec_tool(_ctx(tmp_path), ExecArgs(command="pwd"))
    assert str(tmp_path) in out


async def test_exec_timeout(tmp_path):
    out = await exec_tool(_ctx(tmp_path), ExecArgs(command="sleep 5", timeout_s=0.2))
    assert "timeout" in out.lower()


async def test_exec_output_truncated(tmp_path):
    out = await exec_tool(_ctx(tmp_path), ExecArgs(command="python3 -c \"print('x'*100000)\""))
    assert "truncated" in out.lower()
    assert len(out) < 25000


# ---------------------------------------------------------------- web
@pytest.mark.parametrize("url", [
    "http://127.0.0.1/x", "http://localhost:8080", "http://10.0.0.1/", "http://192.168.1.1/",
    "http://172.16.0.1/", "http://169.254.169.254/latest", "http://[::1]/", "http://0.0.0.0/",
])
def test_private_urls_blocked(url):
    assert is_private_url(url) is True


@pytest.mark.parametrize("url", ["https://example.com/", "http://93.184.216.34/"])
def test_public_urls_allowed(url):
    assert is_private_url(url) is False


async def test_web_fetch_blocks_private():
    out = await web_fetch(_ctx(None), WebFetchArgs(url="http://127.0.0.1:1/"))
    assert "blocked" in out.lower() or "private" in out.lower() or "not allowed" in out.lower()


async def test_web_fetch_extracts_text():
    html = "<html><head><title>T</title><style>body{}</style></head><body><h1>Hi</h1><p>Hello world</p><script>alert(1)</script></body></html>"

    def handler(request):
        return httpx.Response(200, text=html, headers={"content-type": "text/html"})

    out = await web_fetch(_ctx(None), WebFetchArgs(url="https://example.com/"),
                          transport=httpx.MockTransport(handler))
    assert "Hello world" in out
    assert "alert(1)" not in out
    assert "body{}" not in out


async def test_web_fetch_non_200():
    def handler(request):
        return httpx.Response(404, text="nope")

    out = await web_fetch(_ctx(None), WebFetchArgs(url="https://example.com/"),
                          transport=httpx.MockTransport(handler))
    assert "404" in out


# ---------------------------------------------------------------- registry wiring
def test_builtin_tools_register():
    reg = ToolRegistry()
    from coloop.tools.builtin import register_all
    register_all(reg)
    names = {s["function"]["name"] for s in reg.schemas()}
    assert {"read_file", "write_file", "edit_file", "exec", "web_fetch"} <= names
