"""Failure vocabulary shared by every tool.

Callers should branch on ``reason`` instead of parsing prose: it answers "retry,
switch channel, or stop?".
"""

from __future__ import annotations

from enum import Enum
from typing import Any


class Reason(str, Enum):
    ADB_REQUIRED = "adb_required"
    A11Y_REQUIRED = "a11y_required"
    ADB_FORBIDDEN_BY_PROFILE = "adb_forbidden_by_profile"
    A11Y_FORBIDDEN_BY_PROFILE = "a11y_forbidden_by_profile"
    SECURE_WINDOW = "secure_window"
    STALE_DUMP = "stale_dump"
    STALE_OBSERVATION = "stale_observation"
    UNKNOWN_SCREENSHOT = "unknown_screenshot"
    PERMISSION_REQUIRED = "permission_required"
    OCR_UNAVAILABLE = "ocr_unavailable"
    TEMPLATE_NOT_FOUND = "template_not_found"
    NOT_FOUND = "not_found"
    TIMEOUT = "timeout"
    UNAUTHORIZED = "unauthorized"
    UNSUPPORTED = "unsupported"
    DEVICE_OFFLINE = "device_offline"
    LOCKED = "locked"
    AMBIGUOUS = "ambiguous"
    INTERNAL = "internal"


class McpError(Exception):
    def __init__(
        self,
        reason: Reason,
        detail: str,
        *,
        next_action: str | None = None,
        channel: str | None = None,
        data: dict[str, Any] | None = None,
    ) -> None:
        super().__init__(detail)
        self.reason = reason
        self.detail = detail
        self.next_action = next_action
        self.channel = channel
        self.data = data or {}

    def envelope(self) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "ok": False,
            "reason": self.reason.value,
            "detail": self.detail,
            "channel": self.channel,
        }
        if self.next_action:
            payload["next_action"] = self.next_action
        if self.data:
            payload["data"] = self.data
        return payload


def ok(**fields: Any) -> dict[str, Any]:
    payload: dict[str, Any] = {"ok": True}
    payload.update({k: v for k, v in fields.items()})
    return payload


def failure(
    reason: Reason,
    detail: str,
    *,
    next_action: str | None = None,
    channel: str | None = None,
    **data: Any,
) -> dict[str, Any]:
    return McpError(reason, detail, next_action=next_action, channel=channel, data=data).envelope()
