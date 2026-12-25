"""Web fetch tool with SSRF guard and naive HTML-to-text extraction."""
from __future__ import annotations

import ipaddress
import re
import socket
from html.parser import HTMLParser
from urllib.parse import urljoin, urlparse

import httpx
from pydantic import BaseModel

from coloop.tools.base import ToolContext, tool

_MAX_BYTES = 2_000_000
_MAX_TEXT = 12_000


class WebFetchArgs(BaseModel):
    url: str
    max_chars: int = _MAX_TEXT


def is_private_url(url: str) -> bool:
    """True if URL targets localhost / private / link-local networks or non-http schemes."""
    try:
        parsed = urlparse(url)
    except ValueError:
        return True
    if parsed.scheme not in ("http", "https"):
        return True
    host = parsed.hostname
    if not host:
        return True
    if host.lower() in ("localhost", "localhost.localdomain"):
        return True
    try:
        infos = socket.getaddrinfo(host, None)
    except socket.gaierror:
        return False  # unresolvable: let the request fail normally
    for info in infos:
        addr = info[4][0]
        try:
            ip = ipaddress.ip_address(addr)
        except ValueError:
            continue
        if (
            ip.is_private
            or ip.is_loopback
            or ip.is_link_local
            or ip.is_multicast
            or ip.is_reserved
            or ip.is_unspecified
        ):
            return True
    return False


class _TextExtractor(HTMLParser):
    def __init__(self) -> None:
        super().__init__()
        self.parts: list[str] = []
        self._skip = 0

    def handle_starttag(self, tag, attrs):
        if tag in ("script", "style", "noscript", "svg"):
            self._skip += 1
        elif tag in ("p", "br", "div", "li", "h1", "h2", "h3", "h4", "tr", "section", "article"):
            self.parts.append("\n")

    def handle_endtag(self, tag):
        if tag in ("script", "style", "noscript", "svg") and self._skip:
            self._skip -= 1
        elif tag in ("p", "div", "li", "h1", "h2", "h3", "h4", "tr", "section", "article"):
            self.parts.append("\n")

    def handle_data(self, data):
        if not self._skip:
            self.parts.append(data)

    def text(self) -> str:
        raw = "".join(self.parts)
        lines = [re.sub(r"[ \t\r\f\v]+", " ", ln).strip() for ln in raw.splitlines()]
        return "\n".join(ln for ln in lines if ln)


def _extract(html: str) -> str:
    p = _TextExtractor()
    p.feed(html)
    return p.text()


@tool(name="web_fetch", description="Fetch a public URL and return its text content (HTML is stripped).", capability="network")
async def web_fetch(ctx: ToolContext, args: WebFetchArgs, transport: httpx.AsyncBaseTransport | None = None) -> str:
    if is_private_url(args.url):
        return f"error: blocked: private or local address not allowed: {args.url}"
    headers = {"user-agent": "coloop/0.1 (+https://coloop.local)", "accept": "text/html,text/plain,*/*"}
    try:
        async with httpx.AsyncClient(
            transport=transport, follow_redirects=False, timeout=httpx.Timeout(20.0, connect=10.0)
        ) as client:
            resp = await _get(client, args.url, headers)
    except httpx.TimeoutException:
        return f"error: timeout fetching {args.url}"
    except httpx.HTTPError as exc:
        return f"error: fetch failed: {exc}"

    if resp.status_code >= 400:
        return f"error: HTTP {resp.status_code} for {args.url}"

    ctype = resp.headers.get("content-type", "")
    body = resp.text
    if "html" in ctype or body.lstrip().lower().startswith("<!doctype html"):
        text = _extract(body)
    else:
        text = body.strip()
    if len(text) > args.max_chars:
        text = text[: args.max_chars] + "\n… [truncated]"
    return text


async def _get(client: httpx.AsyncClient, url: str, headers: dict[str, str], hops: int = 0) -> httpx.Response:
    resp = await client.get(url, headers=headers)
    if resp.is_redirect and hops < 3:
        target = urljoin(url, resp.headers.get("location", ""))
        if is_private_url(target):
            raise httpx.HTTPError(f"redirect to private address blocked: {target}")
        return await _get(client, target, headers, hops + 1)
    return resp
