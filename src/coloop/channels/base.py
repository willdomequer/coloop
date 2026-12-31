"""Channel adapters bridge external chat systems to the gateway.

An adapter turns platform messages into ``Inbound`` and calls ``inbound(msg)``; replies come back through
``send(peer_id, Outbound)``. Streaming is optional: adapters that can edit a message in place receive
``Outbound(kind="edit")`` updates (throttled by the router), others only get the final text.
"""
from __future__ import annotations

from abc import ABC, abstractmethod
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from typing import Any, Literal


@dataclass
class Inbound:
    channel: str
    peer_id: str  # conversation id (chat id, webhook peer)
    sender_id: str
    text: str
    peer_type: Literal["dm", "group", "channel", "local"] = "dm"
    reply_to: str | None = None
    raw: dict[str, Any] = field(default_factory=dict)


@dataclass
class Outbound:
    text: str
    kind: Literal["text", "edit", "typing", "final"] = "text"
    message_id: str | None = None  # for edits
    buttons: list[tuple[str, str]] = field(default_factory=list)  # (label, callback data)
    done: bool = False  # last update of this message: no further edits will follow
    reasoning: str = ""  # the model's thinking for this reply (adapters with supports_reasoning show it)
    reasoning_ms: int = 0  # how long that thinking took


InboundFn = Callable[[Inbound], Awaitable[None]]


class ChannelAdapter(ABC):
    name: str = "channel"
    supports_edit: bool = False
    supports_reasoning: bool = False  # shows Outbound.reasoning while streaming, folded with the elapsed time when done

    @abstractmethod
    async def start(self, inbound: InboundFn) -> None: ...

    @abstractmethod
    async def stop(self) -> None: ...

    @abstractmethod
    async def send(self, peer_id: str, msg: Outbound) -> str | None:
        """Deliver a message; returns the platform message id when available."""
