"""配对流程：PC 发起、手机确认、令牌落盘、撤销后 401。

用本地 http.server 模拟 APK，不碰真机；断言的是状态机与落盘行为。
"""

from __future__ import annotations

import json
import os
import shutil
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

from android_mcp.channels.a11y import BridgeChannel
from android_mcp.config import SETTINGS, read_bridge_file, save_bridge_file
from android_mcp.errors import McpError, Reason
from android_mcp.router import Router


class FakeBridgeHandler(BaseHTTPRequestHandler):
    state: dict[str, Any] = {}

    def log_message(self, *_args: Any) -> None:  # noqa: D401 - 静默测试日志
        return

    def _send(self, payload: dict[str, Any], status: int = 200) -> None:
        data = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _authorised(self) -> bool:
        return self.headers.get("Authorization") == f"Bearer {self.state.get('token', '')}"

    def do_GET(self) -> None:  # noqa: N802
        path = self.path.split("?", 1)[0]
        if path == "/v1/hello":
            self._send({"ok": True, "id": "mcp-test", "alias": "phone", "pairing": True})
            return
        if path == "/v1/pair/status":
            decision = self.state.get("decision", "approve")
            if decision == "deny":
                self._send({"ok": True, "state": "denied"})
                return
            if self.state.get("token_sent"):
                # 令牌只发一次：第二次查询只报状态。
                self._send({"ok": True, "state": "approved"})
                return
            self.state["token_sent"] = True
            self._send({"ok": True, "state": "approved", "token": self.state["token"]})
            return
        if path == "/v1/health":
            if not self._authorised():
                code = "paired_revoked" if self.state.get("revoked") else "unauthorised"
                self._send({"ok": False, "code": code, "error": "token"}, status=401)
                return
            self._send({"ok": True, "id": "mcp-test", "alias": "phone"})
            return
        self._send({"ok": False, "error": "not found"}, status=404)

    def do_POST(self) -> None:  # noqa: N802
        if self.path == "/v1/pair/request":
            length = int(self.headers.get("Content-Length") or 0)
            body = json.loads(self.rfile.read(length) or b"{}")
            self.state["client_id"] = body.get("client_id")
            self._send({"ok": True, "request_id": "pq-1", "state": "pending_user"})
            return
        self._send({"ok": False, "error": "not found"}, status=404)


class PairingTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), FakeBridgeHandler)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.port = cls.server.server_address[1]

    @classmethod
    def tearDownClass(cls) -> None:
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self) -> None:
        FakeBridgeHandler.state.clear()
        FakeBridgeHandler.state.update({"token": "paired-token-0123456789abcd", "polls": 0})
        self.config_dir = tempfile.mkdtemp(prefix="android-mcp-test-")
        os.environ["ANDROID_MCP_CONFIG_DIR"] = self.config_dir
        self.router = Router(SETTINGS)

    def tearDown(self) -> None:
        os.environ.pop("ANDROID_MCP_CONFIG_DIR", None)
        shutil.rmtree(self.config_dir, ignore_errors=True)

    def test_pair_request_without_token_is_public(self) -> None:
        channel = BridgeChannel("127.0.0.1", self.port, None, 3)
        try:
            first = channel.pair_request("android-mcp", "workstation")
            self.assertEqual("pending_user", first["state"])
            self.assertEqual("pq-1", first["request_id"])
            self.assertEqual("android-mcp", FakeBridgeHandler.state["client_id"])
        finally:
            channel.close()

    def test_pair_status_returns_token_once(self) -> None:
        channel = BridgeChannel("127.0.0.1", self.port, None, 3)
        try:
            approved = channel.pair_status("pq-1")
            self.assertEqual("approved", approved["state"])
            self.assertEqual(FakeBridgeHandler.state["token"], approved["token"])
            again = channel.pair_status("pq-1")
            self.assertEqual("approved", again["state"])
            self.assertNotIn("token", again)
        finally:
            channel.close()

    def test_router_pair_by_request_saves_token(self) -> None:
        result = self.router.bridge_pair("127.0.0.1", self.port, wait=5)
        self.assertTrue(result["ok"])
        self.assertTrue(result["paired"])
        self.assertEqual("pair", result["source"])
        stored = read_bridge_file()
        self.assertEqual(FakeBridgeHandler.state["token"], stored["token"])
        self.assertEqual(self.port, stored["port"])
        # 配对后走白名单令牌访问健康检查
        self.assertTrue(self.router.bridge_channel() is not None)

    def test_denied_is_a_state_not_an_error(self) -> None:
        FakeBridgeHandler.state["decision"] = "deny"
        result = self.router.bridge_pair("127.0.0.1", self.port, wait=3)
        self.assertTrue(result["ok"])
        self.assertFalse(result["paired"])
        self.assertEqual("denied", result["state"])
        self.assertFalse(read_bridge_file())

    def test_pending_then_status_completes_pairing(self) -> None:
        first = self.router.bridge_pair("127.0.0.1", self.port, wait=0)
        self.assertEqual("pending_user", first["state"])
        self.assertEqual("pq-1", first["request_id"])
        second = self.router.bridge_pair_status("127.0.0.1", self.port, "pq-1")
        self.assertTrue(second["paired"])
        self.assertEqual(FakeBridgeHandler.state["token"], read_bridge_file()["token"])

    def test_revoked_token_reports_paired_revoked(self) -> None:
        FakeBridgeHandler.state["revoked"] = True
        channel = BridgeChannel("127.0.0.1", self.port, "stale-token-0123456789abcd", 3)
        try:
            with self.assertRaises(McpError) as caught:
                channel.health()
            self.assertEqual(Reason.UNAUTHORIZED, caught.exception.reason)
            self.assertIn("revoked", caught.exception.detail)
        finally:
            channel.close()

    def test_bridge_file_roundtrip(self) -> None:
        path = save_bridge_file(host="192.168.1.20", port=8765, token="abc", client_id="desk")
        self.assertTrue(path.exists())
        stored = read_bridge_file()
        self.assertEqual("192.168.1.20", stored["host"])
        self.assertEqual("abc", stored["token"])


if __name__ == "__main__":
    unittest.main()
