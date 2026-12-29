"""Webhook channel: inbound ``POST /api/channels/webhook`` (HMAC-signed), outbound POST to a URL.

Signature header ``X-Coloop-Signature: sha256=<hex>`` = HMAC-SHA256(secret, raw body). Inbound body:
``{"peer_id": "...", "sender_id": "...", "text": "..."}``. Outbound body:
``{"peer_id", "text", "kind", "ts"}`` signed the same way. Replies are sent once, when the run ends.
"""
from __future__ import annotations

import hashlib
import hmac
import json
import time
from typing import Any

import httpx

from coloop.channels.base import ChannelAdapter, Inbound, InboundFn, Outbound

SIG_HEADER = "X-Coloop-Signature"


def sign(secret: str, body: bytes) -> str:
    return "sha256=" + hmac.new(secret.encode(), body, hashlib.sha256).hexdigest()


def verify(secret: str, body: bytes, header: str | None) -> bool:
    return bool(secret) and bool(header) and hmac.compare_digest(sign(secret, body), header or "")


class WebhookChannel(ChannelAdapter):
    name = "webhook"

    def __init__(self, secret: str, outbound_url: str = "", targets: dict[str, str] | None = None,
                 client: httpx.AsyncClient | None = None):
        self.secret = secret
        self.outbound_url = outbound_url
        self.targets = dict(targets or {})
        self._client = client
        self._inbound: InboundFn | None = None

    async def start(self, inbound: InboundFn) -> None:
        self._inbound = inbound
        if self._client is None:
            self._client = httpx.AsyncClient(timeout=15)

    async def stop(self) -> None:
        if self._client is not None:
            await self._client.aclose()

    async def handle_http(self, body: bytes, signature: str | None) -> tuple[int, dict[str, Any]]:
        """Called by the gateway's HTTP route. Returns (status, json)."""
        if not verify(self.secret, body, signature):
            return 401, {"error": "bad signature"}
        try:
            data = json.loads(body)
            text = str(data["text"]).strip()
        except (ValueError, KeyError, TypeError):
            return 400, {"error": "body must be JSON with peer_id, text"}
        if not text:
            return 400, {"error": "empty text"}
        peer = str(data.get("peer_id") or "default")
        msg = Inbound("webhook", peer, str(data.get("sender_id") or peer), text, raw=data)
        if self._inbound is None:
            return 503, {"error": "channel not started"}
        await self._inbound(msg)
        return 202, {"accepted": True, "peer_id": peer}

    async def send(self, peer_id: str, msg: Outbound) -> str | None:
        if msg.kind in ("typing", "edit"):
            return None  # webhook replies only once
        url = self.targets.get(peer_id) or self.outbound_url
        if not url:
            raise RuntimeError(f"no outbound URL for webhook peer {peer_id!r}")
        body = json.dumps({"peer_id": peer_id, "text": msg.text, "kind": msg.kind, "ts": int(time.time())},
                          ensure_ascii=False).encode()
        assert self._client is not None
        r = await self._client.post(url, content=body, headers={"Content-Type": "application/json",
                                                                SIG_HEADER: sign(self.secret, body)})
        r.raise_for_status()
        return None
