"""Schedule expressions: 5-field cron, ``every 30m``, ``@once <ISO time>``, plus @hourly/@daily/@weekly.

Times are evaluated in the job's IANA timezone (zoneinfo); results are timezone-aware datetimes.
"""
from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

MIN_INTERVAL = timedelta(minutes=1)
_ALIASES = {"@hourly": "0 * * * *", "@daily": "0 0 * * *", "@midnight": "0 0 * * *",
            "@weekly": "0 0 * * 0", "@monthly": "0 0 1 * *", "@yearly": "0 0 1 1 *", "@annually": "0 0 1 1 *"}
_EVERY = re.compile(r"^every\s+(\d+)\s*(s|sec|m|min|h|hr|hour|d|day)s?$", re.IGNORECASE)
_UNITS = {"s": 1, "sec": 1, "m": 60, "min": 60, "h": 3600, "hr": 3600, "hour": 3600, "d": 86400, "day": 86400}
_FIELDS = (("minute", 0, 59), ("hour", 0, 23), ("day", 1, 31), ("month", 1, 12), ("weekday", 0, 7))
_NAMES = {"jan": 1, "feb": 2, "mar": 3, "apr": 4, "may": 5, "jun": 6, "jul": 7, "aug": 8, "sep": 9, "oct": 10,
          "nov": 11, "dec": 12, "sun": 0, "mon": 1, "tue": 2, "wed": 3, "thu": 4, "fri": 5, "sat": 6}


class ScheduleError(ValueError):
    pass


def zone(tz: str | None) -> ZoneInfo | None:
    if not tz:
        return None
    try:
        return ZoneInfo(tz)
    except (ZoneInfoNotFoundError, ValueError) as exc:
        raise ScheduleError(f"unknown timezone {tz!r}") from exc


def _parse_field(text: str, lo: int, hi: int) -> set[int]:
    out: set[int] = set()
    for part in text.lower().split(","):
        step = 1
        if "/" in part:
            part, s = part.split("/", 1)
            if not s.isdigit() or int(s) == 0:
                raise ScheduleError(f"bad step {s!r}")
            step = int(s)
        if part in ("*", ""):
            a, b = lo, hi
        elif "-" in part:
            x, y = part.split("-", 1)
            a, b = _num(x), _num(y)
        else:
            a = _num(part)
            b = hi if step > 1 else a
        if not (lo <= a <= hi and lo <= b <= hi and a <= b):
            raise ScheduleError(f"value out of range in {text!r} ({lo}-{hi})")
        out.update(range(a, b + 1, step))
    return out


def _num(s: str) -> int:
    if s in _NAMES:
        return _NAMES[s]
    if not s.isdigit():
        raise ScheduleError(f"bad cron value {s!r}")
    return int(s)


@dataclass(frozen=True)
class Schedule:
    kind: str  # cron | every | once
    expr: str
    fields: tuple[frozenset[int], ...] = ()
    dom_star: bool = True
    dow_star: bool = True
    interval: timedelta | None = None
    at: datetime | None = None

    def next_after(self, after: datetime, tz: str | None = None) -> datetime | None:
        """First fire time strictly after ``after`` (aware). None when a one-shot is in the past."""
        z = zone(tz) or after.tzinfo
        if self.kind == "once":
            assert self.at is not None
            at = self.at if self.at.tzinfo else self.at.replace(tzinfo=z)
            return at if at > after else None
        if self.kind == "every":
            assert self.interval is not None
            return after + self.interval
        local = after.astimezone(z).replace(second=0, microsecond=0) + timedelta(minutes=1)
        minute, hour, dom, month, dow = self.fields
        for _ in range(366 * 24 * 60):  # bounded scan, at most a year of minutes (jumps make it fast)
            if local.month not in month:
                local = (local.replace(day=1, hour=0, minute=0) + timedelta(days=32)).replace(day=1)
                continue
            dom_ok = local.day in dom
            dow_ok = (local.isoweekday() % 7) in dow
            day_ok = (dom_ok and dow_ok) if (self.dom_star or self.dow_star) else (dom_ok or dow_ok)
            if not day_ok:
                local = local.replace(hour=0, minute=0) + timedelta(days=1)
                continue
            if local.hour not in hour:
                local = local.replace(minute=0) + timedelta(hours=1)
                continue
            if local.minute not in minute:
                local += timedelta(minutes=1)
                continue
            return local
        return None

    def describe(self) -> str:
        if self.kind == "every":
            assert self.interval is not None
            return f"每 {_human(self.interval)}"
        if self.kind == "once":
            return f"一次性 {self.at.isoformat() if self.at else ''}"
        return f"cron {self.expr}"


def _human(d: timedelta) -> str:
    s = int(d.total_seconds())
    for unit, n in (("天", 86400), ("小时", 3600), ("分钟", 60)):
        if s % n == 0 and s >= n:
            return f"{s // n} {unit}"
    return f"{s} 秒"


def parse(expr: str, min_interval: timedelta = MIN_INTERVAL) -> Schedule:
    text = " ".join(expr.strip().split())
    if not text:
        raise ScheduleError("empty schedule")
    if m := _EVERY.match(text):
        delta = timedelta(seconds=int(m.group(1)) * _UNITS[m.group(2).lower()])
        if delta < min_interval:
            raise ScheduleError(f"interval must be at least {_human(min_interval)}")
        return Schedule("every", text, interval=delta)
    if text.lower().startswith("@once"):
        raw = text[5:].strip()
        try:
            return Schedule("once", text, at=datetime.fromisoformat(raw))
        except ValueError as exc:
            raise ScheduleError("@once needs an ISO time, e.g. @once 2026-12-31T09:00") from exc
    text = _ALIASES.get(text.lower(), text)
    parts = text.split(" ")
    if len(parts) != 5:
        raise ScheduleError("cron needs 5 fields: minute hour day month weekday (or 'every 30m' / '@once …')")
    fields = []
    for part, (_, lo, hi) in zip(parts, _FIELDS, strict=True):
        values = _parse_field(part, lo, hi)
        if hi == 7 and 7 in values:  # 7 == Sunday
            values = (values - {7}) | {0}
        fields.append(frozenset(values))
    return Schedule("cron", text, tuple(fields), dom_star=parts[2] == "*", dow_star=parts[4] == "*")
