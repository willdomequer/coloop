"""Run the gateway with uvicorn: token setup, bind safety, pid file, graceful shutdown."""
from __future__ import annotations

import contextlib
import ipaddress
import json
import os
import signal
from dataclasses import dataclass
from pathlib import Path

import uvicorn

from coloop.config import ColoopConfig, load_config, save_config
from coloop.gateway.app import create_app, new_token
from coloop.gateway.runtime import Gateway
from coloop.paths import coloop_home


def is_loopback(host: str) -> bool:
    if host == "localhost":
        return True
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def ensure_token(cfg: ColoopConfig, persist: bool = True) -> str:
    """Generate a gateway token once and store it in coloop.toml (file mode 0600)."""
    if not cfg.gateway.token:
        cfg.gateway.token = new_token()
        if persist:
            disk = load_config()
            disk.gateway.token = cfg.gateway.token
            path = save_config(disk)
            with contextlib.suppress(OSError):
                os.chmod(path, 0o600)
    return cfg.gateway.token


def pid_path() -> Path:
    return coloop_home() / "gateway.json"


@dataclass
class RunningInfo:
    pid: int
    host: str
    port: int


def read_running() -> RunningInfo | None:
    p = pid_path()
    try:
        d = json.loads(p.read_text())
        os.kill(int(d["pid"]), 0)  # still alive?
        return RunningInfo(int(d["pid"]), d["host"], int(d["port"]))
    except (OSError, ValueError, KeyError):
        return None


def serve(gw: Gateway, host: str, port: int, token: str, log_level: str = "warning") -> None:
    app = create_app(gw, token)
    config = uvicorn.Config(app, host=host, port=port, log_level=log_level, ws_ping_interval=20,
                            timeout_graceful_shutdown=15, lifespan="on")
    server = uvicorn.Server(config)
    pid_path().parent.mkdir(parents=True, exist_ok=True)
    pid_path().write_text(json.dumps({"pid": os.getpid(), "host": host, "port": port}))
    try:
        server.run()
    finally:
        with contextlib.suppress(OSError):
            if json.loads(pid_path().read_text()).get("pid") == os.getpid():
                pid_path().unlink()


def stop_running(timeout: float = 20.0) -> bool:
    import time

    info = read_running()
    if info is None:
        return False
    os.kill(info.pid, signal.SIGTERM)
    end = time.time() + timeout
    while time.time() < end:
        try:
            os.kill(info.pid, 0)
        except OSError:
            return True
        time.sleep(0.2)
    return False
