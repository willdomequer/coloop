"""FastAPI app: ``/ws`` (protocol v1), ``/api/health``, and the built Vue console at ``/``."""
from __future__ import annotations

import asyncio
import contextlib
import hmac
import json
import logging
import secrets
import uuid
from pathlib import Path
from typing import Any

from fastapi import FastAPI, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import HTMLResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
from pydantic import ValidationError

from coloop.gateway.protocol import PROTOCOL_VERSION, ProtocolError, ReqFrame, res_err, res_ok
from coloop.gateway.runtime import Gateway, dispatch

log = logging.getLogger("coloop.gateway")

WEB_DIST = Path(__file__).resolve().parent.parent / "web" / "dist"
CONNECT_TIMEOUT_S = 10.0
CLOSE_AUTH = 4401  # app-level close codes (4000–4999)
CLOSE_PROTOCOL = 4400

_NO_DIST_PAGE = """<!doctype html><meta charset="utf-8"><title>Coloop Gateway</title>
<body style="font-family:system-ui;background:#0f1419;color:#d7dde4;padding:40px">
<h2>Coloop Gateway is running</h2>
<p>The web console has not been built yet. Run:</p>
<pre style="background:#1a2129;padding:12px;border-radius:6px">cd frontend &amp;&amp; npm install &amp;&amp; npm run build</pre>
<p>WebSocket endpoint: <code>/ws</code></p></body>"""


def new_token() -> str:
    return secrets.token_urlsafe(24)


def token_ok(expected: str, given: Any) -> bool:
    return bool(expected) and isinstance(given, str) and hmac.compare_digest(expected.encode(), given.encode())


class _WsConn:
    def __init__(self, ws: WebSocket):
        self.ws = ws
        self.id = uuid.uuid4().hex[:10]
        self._lock = asyncio.Lock()

    async def send(self, frame: dict[str, Any]) -> None:
        async with self._lock:  # frames from concurrent runs never interleave
            await self.ws.send_text(json.dumps(frame, ensure_ascii=False, default=str))


def create_app(gw: Gateway, token: str, dist: Path | None = None) -> FastAPI:
    @contextlib.asynccontextmanager
    async def lifespan(_app: FastAPI):
        cfg = gw.loop.config
        await gw.start_services(tick_s=cfg.cron.tick_s, run_timeout_s=cfg.cron.run_timeout_s)
        yield
        await gw.shutdown(grace_s=10.0)  # drain on SIGTERM / Ctrl+C

    app = FastAPI(title="Coloop Gateway", docs_url=None, redoc_url=None, openapi_url=None, lifespan=lifespan)
    app.state.gateway = gw
    dist = dist or WEB_DIST

    @app.get("/api/health")
    async def health() -> JSONResponse:
        return JSONResponse({"ok": True, "protocol": PROTOCOL_VERSION, "draining": gw.draining})

    @app.post("/api/channels/webhook")
    async def webhook_in(request: Request) -> JSONResponse:
        ch = gw.channels.adapters.get("webhook") if gw.channels else None
        if ch is None:
            return JSONResponse({"error": "webhook channel disabled"}, status_code=404)
        status, body = await ch.handle_http(await request.body(), request.headers.get("X-Coloop-Signature"))
        return JSONResponse(body, status_code=status)

    @app.websocket("/ws")
    async def ws_endpoint(ws: WebSocket) -> None:
        await ws.accept()
        conn = _WsConn(ws)
        client = None
        try:
            first = await asyncio.wait_for(ws.receive_text(), CONNECT_TIMEOUT_S)
            try:
                req = ReqFrame.model_validate_json(first)
            except ValidationError:
                await conn.send(res_err("?", "bad_frame", "first frame must be a connect request"))
                await ws.close(CLOSE_PROTOCOL)
                return
            params = req.params
            if req.method != "connect":
                await conn.send(res_err(req.id, "bad_frame", "first frame must be method=connect"))
                await ws.close(CLOSE_PROTOCOL)
                return
            if not token_ok(token, params.get("token")):
                log.warning("rejected connection: bad token")
                await conn.send(res_err(req.id, "unauthorized", "invalid gateway token"))
                await ws.close(CLOSE_AUTH)
                return
            if int(params.get("protocol") or PROTOCOL_VERSION) != PROTOCOL_VERSION:
                await conn.send(res_err(req.id, "protocol_mismatch", f"server speaks protocol {PROTOCOL_VERSION}"))
                await ws.close(CLOSE_PROTOCOL)
                return
            info = params.get("client") or {}
            client = gw.attach(conn, str(info.get("name") or "client"), str(info.get("version") or ""))
            await conn.send(res_ok(req.id, {**gw.hello(), "clientId": conn.id}))
            await gw.announce()

            while True:
                raw = await ws.receive_text()
                try:
                    req = ReqFrame.model_validate_json(raw)
                except ValidationError:
                    await conn.send(res_err("?", "bad_frame", "expected {type:'req', id, method, params}"))
                    continue
                # each request runs on its own task so a slow one (agent.wait) never blocks the socket
                asyncio.create_task(_handle(gw, client, conn, req))
        except (WebSocketDisconnect, TimeoutError):
            pass
        except RuntimeError:  # socket closed under us
            pass
        finally:
            if client is not None:
                await gw.detach(conn)

    if (dist / "index.html").is_file():
        assets = dist / "assets"
        if assets.is_dir():
            app.mount("/assets", StaticFiles(directory=assets), name="assets")

        @app.get("/{path:path}", response_class=HTMLResponse)
        async def spa(path: str) -> HTMLResponse:  # history-mode routes all serve index.html
            f = (dist / path).resolve()
            if path and f.is_file() and dist.resolve() in f.parents:
                from fastapi.responses import FileResponse

                return FileResponse(f)  # type: ignore[return-value]
            # read per request: a rebuilt console (new asset hashes) is picked up without a restart
            return HTMLResponse((dist / "index.html").read_text(encoding="utf-8"),
                                headers={"Cache-Control": "no-cache"})
    else:

        @app.get("/", response_class=HTMLResponse)
        async def placeholder() -> HTMLResponse:
            return HTMLResponse(_NO_DIST_PAGE)

    return app


async def _handle(gw: Gateway, client: Any, conn: _WsConn, req: ReqFrame) -> None:
    try:
        payload = await dispatch(gw, client, req.method, req.params)
        await conn.send(res_ok(req.id, payload))
    except ProtocolError as exc:
        await conn.send(res_err(req.id, exc.code, exc.message))
    except Exception as exc:
        log.exception("request %s failed", req.method)
        try:
            await conn.send(res_err(req.id, "internal", f"{type(exc).__name__}: {exc}"))
        except Exception:  # noqa: BLE001, S110
            pass
