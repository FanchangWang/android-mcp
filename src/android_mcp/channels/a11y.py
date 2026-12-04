"""Accessibility bridge channel: HTTP client for the AndroidMcpBridge APK.

The APK must be reachable on the LAN and paired with a token shown on its
screen. This channel needs no ADB, which is the whole point: it keeps working
after USB debugging is switched off for apps that refuse to run with it on.
"""

from __future__ import annotations

from typing import Any
from urllib.parse import urlencode

import httpx

from ..errors import McpError, Reason


class BridgeChannel:
    name = "a11y"

    def __init__(self, host: str, port: int, token: str | None, timeout: float = 20) -> None:
        self.host = host
        self.port = port
        self.token = token or ""
        self.base_url = f"http://{host}:{port}"
        self.timeout = timeout
        headers = {"Accept": "application/json"}
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        self._client = httpx.Client(base_url=self.base_url, headers=headers, timeout=timeout)

    def close(self) -> None:
        self._client.close()

    # ---------------------------------------------------------------- plumbing
    def _request(self, method: str, path: str, **kwargs: Any) -> httpx.Response:
        try:
            response = self._client.request(method, path, **kwargs)
        except httpx.TimeoutException:
            raise McpError(
                Reason.TIMEOUT,
                f"bridge did not answer within {self.timeout}s",
                next_action="check the phone is awake and the bridge service is running",
                channel="a11y",
            )
        except httpx.HTTPError as exc:
            raise McpError(
                Reason.DEVICE_OFFLINE,
                f"cannot reach bridge at {self.base_url}: {exc}",
                next_action="run android_bridge_discover, or set ANDROID_BRIDGE_HOST/PORT",
                channel="a11y",
            )
        if response.status_code == 401:
            code = ""
            try:
                payload = response.json()
                if isinstance(payload, dict):
                    code = str(payload.get("code") or "")
            except Exception:
                code = ""
            if code == "paired_revoked":
                raise McpError(
                    Reason.UNAUTHORIZED,
                    "this computer was revoked on the phone",
                    next_action="run android_bridge_pair again; the phone will ask for confirmation",
                    channel="a11y",
                )
            raise McpError(
                Reason.UNAUTHORIZED,
                "bridge rejected the token",
                next_action="pair the phone (android_bridge_pair), or read the token on its bridge screen",
                channel="a11y",
            )
        if response.status_code >= 400:
            detail = response.text[:400]
            raise McpError(Reason.INTERNAL, f"bridge HTTP {response.status_code}: {detail}", channel="a11y")
        return response

    def _json(self, method: str, path: str, payload: dict[str, Any] | None = None) -> dict[str, Any]:
        response = self._request(method, path, json=payload)
        try:
            data = response.json()
        except Exception:
            raise McpError(Reason.INTERNAL, "bridge returned non-JSON", channel="a11y")
        if isinstance(data, dict) and data.get("error"):
            raise McpError(Reason.UNSUPPORTED, str(data["error"]), channel="a11y")
        return data

    def _post(self, path: str, payload: dict[str, Any] | None = None) -> dict[str, Any]:
        return self._json("POST", path, payload or {})

    # ---------------------------------------------------------------- endpoints
    def health(self) -> dict[str, Any]:
        return self._json("GET", "/v1/health")

    def ui(self) -> dict[str, Any]:
        return self._json("GET", "/v1/ui")

    def screenshot(self) -> tuple[bytes, dict[str, Any]]:
        response = self._request("GET", "/v1/screenshot.png")
        data = response.content
        if not data.startswith(b"\x89PNG"):
            raise McpError(Reason.INTERNAL, "bridge returned non-PNG data", channel="a11y")
        meta = {
            "secure": response.headers.get("X-Secure", "").lower() == "true",
            "width": int(response.headers.get("X-Width", 0) or 0),
            "height": int(response.headers.get("X-Height", 0) or 0),
        }
        return data, meta

    def gesture(self, strokes: list[dict[str, Any]]) -> dict[str, Any]:
        return self._post("/v1/gesture", {"strokes": strokes})

    def tap(self, x: int, y: int, duration_ms: int = 100) -> dict[str, Any]:
        return self._post("/v1/tap", {"x": int(x), "y": int(y), "duration": int(duration_ms)})

    def node_action(
        self,
        dump_id: str,
        ref: str,
        action: str,
        text: str | None = None,
    ) -> dict[str, Any]:
        payload: dict[str, Any] = {"dumpId": dump_id, "ref": ref, "action": action}
        if text is not None:
            payload["text"] = text
        response = self._request("POST", "/v1/node/action", json=payload)
        try:
            data = response.json()
        except Exception:
            raise McpError(Reason.INTERNAL, "bridge returned non-JSON", channel="a11y")
        if not isinstance(data, dict):
            raise McpError(Reason.INTERNAL, "bridge returned unexpected payload", channel="a11y")
        return data

    def sms(
        self,
        since_id: int = 0,
        limit: int = 20,
        unread_only: bool = False,
    ) -> dict[str, Any]:
        params = {"limit": str(int(limit))}
        if since_id:
            params["since_id"] = str(int(since_id))
        if unread_only:
            params["unread_only"] = "1"
        # 不走 _json：sms_disabled / permission_required 是能力状态，不是传输错误，
        # 交给上层映射成可判断的 reason。
        response = self._request("GET", f"/v1/sms?{urlencode(params)}")
        try:
            data = response.json()
        except Exception:
            raise McpError(Reason.INTERNAL, "bridge returned non-JSON for /v1/sms", channel="a11y")
        if not isinstance(data, dict):
            raise McpError(Reason.INTERNAL, "bridge returned non-JSON", channel="a11y")
        return data

    def long_press(self, x: int, y: int, duration_ms: int = 600) -> dict[str, Any]:
        return self._post("/v1/longpress", {"x": int(x), "y": int(y), "duration": int(duration_ms)})

    def swipe(self, x1: int, y1: int, x2: int, y2: int, duration_ms: int = 300) -> dict[str, Any]:
        return self._post(
            "/v1/swipe",
            {"x1": int(x1), "y1": int(y1), "x2": int(x2), "y2": int(y2), "duration": int(duration_ms)},
        )

    def text(self, value: str) -> dict[str, Any]:
        return self._post("/v1/text", {"text": value})

    def key(self, key: str) -> dict[str, Any]:
        return self._post("/v1/key", {"key": key})

    def wake(self) -> dict[str, Any]:
        return self._post("/v1/wake")

    def keep_awake(self, enabled: bool = True) -> dict[str, Any]:
        return self._post("/v1/keepawake", {"enabled": bool(enabled)})

    def launch(
        self,
        package: str,
        activity: str | None = None,
        action: str | None = None,
        data: str | None = None,
        clear_top: bool = False,
    ) -> dict[str, Any]:
        payload: dict[str, Any] = {"package": package}
        if activity:
            payload["component"] = activity
        if action:
            payload["action"] = action
        if data:
            payload["data"] = data
        if clear_top:
            # 老版本桥不认识这个字段，会当没传（静默退化成普通启动），
            # 所以调用方仍要自己校验落地页面。
            payload["clear_top"] = True
        return self._post("/v1/launch", payload)

    def notifications(self, limit: int = 20) -> dict[str, Any]:
        return self._json("GET", f"/v1/notifications?limit={int(limit)}")

    def apps(
        self,
        include_system: bool = False,
        query: str | None = None,
        all_apps: bool = False,
        limit: int = 0,
    ) -> dict[str, Any]:
        """应用清单：默认只列桌面能看到的 App（带 label 与启动组件）。"""
        params: dict[str, str] = {}
        if include_system:
            params["include_system"] = "1"
        if query:
            params["q"] = query
        if all_apps:
            params["all"] = "1"
        if limit:
            params["limit"] = str(int(limit))
        suffix = f"?{urlencode(params)}" if params else ""
        return self._json("GET", f"/v1/apps{suffix}")

    def app_stop(self, package: str) -> dict[str, Any]:
        """只杀后台进程；前台进程普通应用无权结束，要先回桌面。"""
        return self._post("/v1/appstop", {"package": package})

    def set_adb_enabled(self, enabled: bool) -> dict[str, Any]:
        return self._post("/v1/settings/adb", {"enabled": bool(enabled)})

    def permissions(self) -> dict[str, Any]:
        """Full permission snapshot; never raises for a missing permission."""
        return self._json("GET", "/v1/permissions")

    def request_permission(
        self,
        items: list[dict[str, str]],
        client_id: str | None = None,
    ) -> dict[str, Any]:
        payload: dict[str, Any] = {"items": items}
        if client_id:
            payload["client_id"] = client_id
        # The phone may sit on the approval screen, so the HTTP call itself is
        # short: it only hands the batch over.
        return self._post("/v1/permission/request", payload)

    def permission_status(self, request_id: str) -> dict[str, Any]:
        response = self._request("POST", "/v1/permission/status", json={"request_id": request_id})
        try:
            data = response.json()
        except Exception:
            raise McpError(Reason.INTERNAL, "bridge returned non-JSON for /v1/permission/status", channel="a11y")
        if not isinstance(data, dict):
            raise McpError(Reason.INTERNAL, "bridge returned non-JSON", channel="a11y")
        # A pending or rejected request reports ok=false with a code; that is an
        # answer, not an error, so it is returned instead of raised.
        return data

    def audio(self, mute: bool = True) -> dict[str, Any]:
        return self._post("/v1/audio", {"mute": bool(mute)})

    # ---------------------------------------------------------------- pairing
    def hello(self) -> dict[str, Any]:
        """免令牌身份查询：只回答 id、别名、版本与是否支持配对。"""
        return self._json("GET", "/v1/hello")

    def pair_request(self, client_id: str, client_name: str) -> dict[str, Any]:
        """Ask the phone to show the pairing prompt; the answer may be pending."""
        response = self._request(
            "POST",
            "/v1/pair/request",
            json={"client_id": client_id, "client_name": client_name},
        )
        return self._pair_payload(response, "/v1/pair/request")

    def pair_status(self, request_id: str) -> dict[str, Any]:
        response = self._request("GET", f"/v1/pair/status?{urlencode({'request_id': request_id})}")
        return self._pair_payload(response, "/v1/pair/status")

    def paired_devices(self) -> dict[str, Any]:
        return self._json("GET", "/v1/pair/devices")

    def revoke_paired(self, entry_id: str | None = None, all_devices: bool = False) -> dict[str, Any]:
        payload: dict[str, Any] = {"all": True} if all_devices else {"entry_id": entry_id or ""}
        return self._post("/v1/pair/revoke", payload)

    @staticmethod
    def _pair_payload(response: httpx.Response, path: str) -> dict[str, Any]:
        """pending / denied 是配对状态而不是传输错误，原样返回给上层判断。"""
        try:
            data = response.json()
        except Exception:
            raise McpError(Reason.INTERNAL, f"bridge returned non-JSON for {path}", channel="a11y")
        if not isinstance(data, dict):
            raise McpError(Reason.INTERNAL, f"bridge returned unexpected payload for {path}", channel="a11y")
        return data

    def state(self) -> dict[str, Any]:
        return self.health()
