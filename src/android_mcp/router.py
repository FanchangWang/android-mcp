"""Channel router: profile policy first, channel selection second, fallback last.

Reads fall back to the other channel when a profile allows it. Writes do not
retry automatically — a duplicated tap is worse than a failed one.
"""

from __future__ import annotations

import hashlib
import socket
import time
from dataclasses import replace
from io import BytesIO
from pathlib import Path
from typing import Any, Callable

from PIL import Image

from .artifacts import ArtifactStore, describe_png
from .channels.a11y import BridgeChannel
from .channels.adb import AdbChannel
from .config import Settings, save_bridge_file
from .discovery import discover
from .errors import McpError, Reason, ok
from .models import BridgeCandidate, Dump, ScreenInfo, UiNode
from .profiles import Profile, ProfileStore
from .uimodel import (
    compute_dump_id,
    find_clickable_container,
    find_nodes,
    iter_nodes,
    parse_bridge_json,
    visible_text,
)
from .vision import match_template


# android_batch 只允许串这些经过设计的方法：私有辅助方法、状态自省与 batch 自身
# 一律不在白名单里，避免一次调用把内部实现或无限递归暴露成工具。
BATCH_TOOLS = {
    "ui_dump", "screenshot", "find_nodes", "wait_for", "wait_stable", "screenshot_crop",
    "find_image", "ocr", "find_ocr_text", "sms_list", "screen_info", "channel_state",
    "tap", "node_action", "click_at", "long_press", "swipe", "gesture",
    "input_text", "key", "scroll",
    "app_list", "app_info", "app_launch", "app_stop", "app_install", "app_uninstall",
    "permission_grant", "wake", "keep_awake", "unlock", "notifications", "logcat", "shell",
    "set_adb_enabled", "permissions", "permission_request", "permission_status", "audio",
    "profile_get", "profile_set", "preflight", "probe", "device_list", "bridge_discover",
}


def _pair_note(state: str) -> str:
    return {
        "pending_user": "手机上还没点「同意」；让 App 在前台或从通知打开，再重试 android_bridge_pair",
        "denied": "手机上点了「拒绝」，或 30 秒倒计时结束自动拒绝；60 秒后可再发起",
        "expired": "30 秒内没确认，请求已作废；重新发起一次配对",
        "failed_launch": "审批页没弹出；请在手机上打开 App，或授予通知权限后重试",
    }.get(state, "配对没有完成")


class Router:
    def __init__(self, settings: Settings) -> None:
        self.settings = settings
        self.profiles = ProfileStore(settings.profile_dir)
        self.artifacts = ArtifactStore(settings.artifacts_dir)
        self.adb: AdbChannel | None = None
        self.bridge: BridgeChannel | None = None
        self.bridge_info: dict[str, Any] = {}
        self._bridge_retry_at = 0.0
        self._state: dict[str, Any] = {}
        self._state_at = 0.0
        self._last_error: McpError | None = None
        # screenshot_id → 这张图的事实（sha、尺寸、包名、采集时间、路径）。
        # 只存在进程内；重启后旧 id 一律 unknown_screenshot，要求重新截图。
        self._shots: dict[str, dict[str, Any]] = {}

    # ================================================================ devices
    def adb_channel(self) -> AdbChannel:
        if self.adb is None:
            self.adb = AdbChannel(self.settings.adb_path, self.settings.serial, self.settings.request_timeout)
        return self.adb

    def bridge_channel(self) -> BridgeChannel | None:
        if self.bridge is not None:
            return self.bridge
        if not self.settings.bridge_token:
            return None
        if time.time() < self._bridge_retry_at:
            return None
        token = self.settings.bridge_token
        host = self.settings.bridge_host
        candidates: list[BridgeCandidate] = []
        if host:
            candidates = [BridgeCandidate(host=host, port=self.settings.bridge_port, source="manual")]
        else:
            try:
                candidates = discover(
                    adb_path=self.settings.adb_path,
                    serial=self.settings.serial,
                    timeout=2.0,
                    include_adb_forward=True,
                )
            except Exception:
                candidates = []
        for candidate in candidates:
            channel = BridgeChannel(candidate.host, candidate.port, token, self.settings.request_timeout)
            try:
                info = channel.health()
            except McpError as exc:
                self._last_error = exc
                channel.close()
                continue
            self.bridge = channel
            self.bridge_info = info
            return channel
        self._bridge_retry_at = time.time() + 20
        return None

    def _screen_for(self, channel: str) -> dict[str, Any]:
        """按通道取屏幕事实。

        `state()["screen"]` 是「adb 优先」的混合视图，多设备时会把另一台机器的
        分辨率当成这台机器的；截图与点击校验必须用截图所在通道自己的数据。
        """
        state = self.state()
        part = state.get(channel) or {}
        if channel == "adb":
            resolution = part.get("resolution") or {}
            return {
                "width": int(resolution.get("width") or 0),
                "height": int(resolution.get("height") or 0),
                "rotation": int(resolution.get("rotation") or 0),
                "package": str(part.get("package") or ""),
                "activity": str(part.get("activity") or ""),
            }
        payload = part.get("screen") or {}
        return {
            "width": int(payload.get("width") or 0),
            "height": int(payload.get("height") or 0),
            "rotation": int(payload.get("rotation") or 0),
            "package": str(part.get("package") or ""),
            "activity": str(part.get("activity") or ""),
        }

    def device_list(self) -> dict[str, Any]:
        adb_devices: list[dict[str, str]] = []
        adb_error = ""
        try:
            adb_devices = AdbChannel(self.settings.adb_path).list_devices()
        except McpError as exc:
            adb_error = exc.detail
        bridges = discover(
            adb_path=self.settings.adb_path,
            serial=self.settings.serial,
            timeout=2.0,
            include_adb_forward=False,
        )
        verified = []
        token = self.settings.bridge_token
        for candidate in bridges:
            entry = candidate.model_dump()
            if token:
                try:
                    info = BridgeChannel(candidate.host, candidate.port, token, 3).health()
                    entry["verified"] = True
                    entry["alias"] = info.get("alias") or entry.get("alias")
                    entry["a11y"] = bool(info.get("a11y"))
                except McpError as exc:
                    entry["verified"] = False
                    entry["error"] = exc.detail
            verified.append(entry)
        return ok(adb=(adb_devices or []), adb_error=adb_error or None, bridges=verified,
                  serial=self.settings.serial)

    def device_use(self, device: str | None = None, channel: str | None = None) -> dict[str, Any]:
        if channel in (None, "auto") and not device:
            return ok(detail="no change", channel=None)
        if channel == "a11y" or (channel is None and device and any(sep in (device or "") for sep in ("_", "bridge"))):
            token = self.settings.bridge_token
            if not token:
                raise McpError(
                    Reason.UNAUTHORIZED,
                    "no bridge token configured",
                    next_action="read the token on the phone and set ANDROID_BRIDGE_TOKEN",
                )
            candidates = discover(adb_path=self.settings.adb_path, serial=None, timeout=2.5, include_adb_forward=True)
            if device:
                matches = [
                    candidate
                    for candidate in candidates
                    if device in {candidate.id, candidate.alias, candidate.host, f"{candidate.host}:{candidate.port}"}
                ]
                candidates = matches or [BridgeCandidate(host=device.split(":")[0], port=int(device.split(":")[-1]) if ":" in device else 8765)]
            if not candidates:
                raise McpError(Reason.DEVICE_OFFLINE, "no bridge discovered", next_action="run android_bridge_discover")
            last: McpError | None = None
            for candidate in candidates:
                probe = BridgeChannel(candidate.host, candidate.port, token, 5)
                try:
                    info = probe.health()
                except McpError as exc:
                    last = exc
                    probe.close()
                    continue
                if self.bridge:
                    self.bridge.close()
                self.bridge = probe
                self.bridge_info = info
                return ok(device=candidate.model_dump(), health=info, channel="a11y")
            raise last or McpError(Reason.DEVICE_OFFLINE, "bridge candidates did not answer")
        serial = device or self.settings.serial
        self.adb = AdbChannel(self.settings.adb_path, serial, self.settings.request_timeout)
        try:
            self.adb.list_devices()
        except McpError as exc:
            raise exc
        return ok(serial=self.adb.serial, channel="adb")

    @staticmethod
    def _probe_hello(host: str, port: int) -> dict[str, Any]:
        channel = BridgeChannel(host, port, None, 3)
        try:
            return channel.hello()
        finally:
            channel.close()

    @staticmethod
    def _probe_health(host: str, port: int, token: str, timeout: float = 4) -> dict[str, Any]:
        channel = BridgeChannel(host, port, token, timeout)
        try:
            return channel.health()
        finally:
            channel.close()

    def bridge_discover(self, timeout: float = 3.0, verify: bool = True) -> dict[str, Any]:
        candidates = discover(
            adb_path=self.settings.adb_path, serial=self.settings.serial, timeout=timeout, include_adb_forward=True
        )
        entries: list[dict[str, Any]] = []
        for candidate in candidates:
            entry = candidate.model_dump()
            # 免令牌的身份查询：能不能配对、是不是同一台，发现阶段就能看出来。
            try:
                entry["hello"] = self._probe_hello(candidate.host, candidate.port)
            except McpError as exc:
                entry["hello_error"] = exc.detail
            entry["paired"] = bool(
                self.settings.bridge_token
                and self.settings.bridge_host == candidate.host
                and self.settings.bridge_port == candidate.port
            )
            if verify and self.settings.bridge_token:
                try:
                    entry["health"] = self._probe_health(
                        candidate.host, candidate.port, self.settings.bridge_token
                    )
                    entry["verified"] = True
                except McpError as exc:
                    entry["verified"] = False
                    entry["error"] = exc.detail
            entries.append(entry)
        return ok(count=len(entries), candidates=entries)

    def bridge_pair(
        self,
        host: str,
        port: int = 8765,
        token: str | None = None,
        client_id: str | None = None,
        wait: float = 20.0,
    ) -> dict[str, Any]:
        """配对一台电脑：带 token 走手工方式，不带则让手机弹一次确认。

        手机端点「同意」后发下的令牌只在本机保存一次；同意即长期有效，
        撤销在手机首页的「已配对的电脑」里做。
        """
        if token:
            return self._pair_with_token(host, port, token)
        return self._pair_by_request(host, port, client_id, wait)

    def _pair_with_token(self, host: str, port: int, token: str) -> dict[str, Any]:
        channel = BridgeChannel(host, port, token, 6)
        try:
            info = channel.health()
        except McpError:
            channel.close()
            raise
        return self._adopt(host, port, token, info, source="token")

    def _adopt(
        self,
        host: str,
        port: int,
        token: str,
        info: dict[str, Any],
        source: str,
    ) -> dict[str, Any]:
        """落盘并切到这台桥；下次启动不用再配对。"""
        save_bridge_file(
            host=host,
            port=port,
            token=token,
            client_id=self.settings.bridge_client_id,
        )
        if self.bridge:
            self.bridge.close()
        self.settings = replace(
            self.settings,
            bridge_host=host,
            bridge_port=port,
            bridge_token=token,
        )
        self._bridge_retry_at = 0
        self.bridge = BridgeChannel(host, port, token, self.settings.request_timeout)
        self.bridge_info = info
        return ok(host=host, port=port, health=info, channel="a11y", paired=True, source=source)

    def _pair_by_request(
        self,
        host: str,
        port: int,
        client_id: str | None,
        wait: float,
    ) -> dict[str, Any]:
        client_id = client_id or self.settings.bridge_client_id
        client_name = socket.gethostname() or client_id
        anonymous = BridgeChannel(host, port, None, 8)
        try:
            try:
                hello = anonymous.hello()
            except McpError as exc:
                if "404" in exc.detail:
                    raise McpError(
                        Reason.UNSUPPORTED,
                        "this bridge build has no pairing endpoint",
                        next_action="upgrade AndroidMcpBridge, or pass token= from the phone screen",
                    )
                hello = {}
            if hello and not hello.get("pairing", False):
                raise McpError(
                    Reason.UNSUPPORTED,
                    "this bridge build does not support pairing; read the token on the phone instead",
                    next_action="upgrade AndroidMcpBridge, or pass token= to android_bridge_pair",
                )
            request = anonymous.pair_request(client_id, client_name)
            if not request.get("ok"):
                return ok(
                    host=host,
                    port=port,
                    paired=False,
                    state="rejected",
                    code=request.get("code"),
                    error=request.get("error"),
                )
            state = str(request.get("state") or "pending_user")
            request_id = str(request.get("request_id") or "")
            if state == "approved":
                # 已配对但令牌不重发：本机有旧令牌就直接用，没有就让用户在手机上撤销后重配。
                token = str(request.get("token") or "")
                if token:
                    return self._attach_paired(host, port, token)
                if self.settings.bridge_token and self.settings.bridge_host == host:
                    return self._pair_with_token(host, port, self.settings.bridge_token)
                return ok(
                    host=host,
                    port=port,
                    paired=True,
                    state="approved",
                    already_paired=True,
                    note=(
                        "this client_id is already paired but the token is not on this machine; "
                        "revoke it on the phone and pair again"
                    ),
                )

            status = request
            deadline = time.time() + max(0.0, float(wait))
            while state == "pending_user" and time.time() < deadline:
                time.sleep(2.0)
                status = anonymous.pair_status(request_id)
                state = str(status.get("state") or state)
            token = str(status.get("token") or "")
            if state == "approved" and token:
                return self._attach_paired(host, port, token)
            return ok(
                host=host,
                port=port,
                paired=False,
                state=state,
                request_id=request_id,
                note=_pair_note(state),
            )
        finally:
            anonymous.close()

    def _attach_paired(
        self,
        host: str,
        port: int,
        token: str,
    ) -> dict[str, Any]:
        channel = BridgeChannel(host, port, token, 6)
        try:
            info = channel.health()
        except McpError:
            channel.close()
            raise
        return self._adopt(host, port, token, info, source="pair")

    def bridge_pair_status(self, host: str, port: int, request_id: str) -> dict[str, Any]:
        """异步配对的第二轮查询：手机已同意时顺手把令牌落盘。"""
        channel = BridgeChannel(host, port, None, 5)
        try:
            status = channel.pair_status(str(request_id))
        finally:
            channel.close()
        state = str(status.get("state") or "")
        token = str(status.get("token") or "")
        if state == "approved" and token:
            return self._attach_paired(host, port, token)
        return ok(
            host=host,
            port=port,
            paired=False,
            state=state,
            request_id=request_id,
            note=_pair_note(state),
        )

    def pair_devices(self) -> dict[str, Any]:
        bridge = self.bridge_channel()
        if bridge is None:
            raise McpError(Reason.DEVICE_OFFLINE, "no bridge to list paired computers")
        result = bridge.paired_devices()
        return ok(channel="a11y", count=result.get("count", 0), devices=result.get("devices", []))

    def pair_revoke(self, entry_id: str | None = None, all_devices: bool = False) -> dict[str, Any]:
        bridge = self.bridge_channel()
        if bridge is None:
            raise McpError(Reason.DEVICE_OFFLINE, "no bridge to revoke paired computers")
        result = bridge.revoke_paired(entry_id, all_devices)
        return ok(channel="a11y", removed=result.get("removed", 0), all=all_devices, entry_id=entry_id)

    # ================================================================ state
    def state(self, refresh: bool = False) -> dict[str, Any]:
        if not refresh and self._state and time.time() - self._state_at < 3:
            return self._state

        adb_part: dict[str, Any] = {"available": False}
        try:
            channel = self.adb_channel()
            channel.list_devices()
            details = channel.state()
            adb_part = {"available": True, **details}
        except McpError as exc:
            adb_part = {"available": False, "reason": exc.reason.value, "detail": exc.detail}

        bridge_part: dict[str, Any] = {"available": False}
        channel = self.bridge_channel()
        if channel is None:
            bridge_part = {
                "available": False,
                "reason": (self._last_error.reason.value if self._last_error else Reason.A11Y_REQUIRED.value),
                "detail": (self._last_error.detail if self._last_error else "bridge not configured or not discovered"),
            }
        else:
            try:
                info = channel.health()
                bridge_part = {"available": True, **info}
            except McpError as exc:
                bridge_part = {"available": False, "reason": exc.reason.value, "detail": exc.detail}

        screen = ScreenInfo()
        if adb_part.get("available"):
            screen = ScreenInfo(
                width=int(adb_part.get("resolution", {}).get("width") or 0),
                height=int(adb_part.get("resolution", {}).get("height") or 0),
                rotation=int(adb_part.get("resolution", {}).get("rotation") or 0),
                density=int(adb_part.get("resolution", {}).get("density") or 0),
                package=adb_part.get("package") or "",
                activity=adb_part.get("activity") or "",
                screen_on=adb_part.get("screen_on"),
                locked=adb_part.get("locked"),
            )
        elif bridge_part.get("available"):
            payload_screen = bridge_part.get("screen") or {}
            screen = ScreenInfo(
                width=int(payload_screen.get("width") or 0),
                height=int(payload_screen.get("height") or 0),
                rotation=int(payload_screen.get("rotation") or 0),
                package=bridge_part.get("package") or "",
                activity=bridge_part.get("activity") or "",
                screen_on=payload_screen.get("on"),
                locked=payload_screen.get("locked"),
            )

        self._state = {
            "ok": True,
            "adb": adb_part,
            "a11y": bridge_part,
            "screen": screen.model_dump(),
            "sdk": bridge_part.get("sdk") or adb_part.get("sdk") or "",
            "version": adb_part.get("version") or bridge_part.get("android") or "",
            "model": adb_part.get("model") or bridge_part.get("model") or "",
        }
        self._state_at = time.time()
        return self._state

    def channel_state(self) -> dict[str, Any]:
        return self.state(refresh=True)

    def current_package(self) -> str:
        try:
            return (self.state().get("screen") or {}).get("package") or ""
        except Exception:
            return ""

    # ================================================================ policy
    def _guard(self, package: str | None) -> Profile:
        package = package or self.current_package()
        profile = self.profiles.get(package) if package else Profile(package="")
        if not package:
            return profile
        device = self.state()
        if profile.adb_policy == "forbidden":
            adb_part = device.get("adb") or {}
            if adb_part.get("available") and adb_part.get("adb_enabled"):
                raise McpError(
                    Reason.ADB_FORBIDDEN_BY_PROFILE,
                    f"profile for {package} forbids ADB, but adb_enabled=1",
                    next_action="android_set_adb_enabled(false) (needs the bridge with WRITE_SECURE_SETTINGS) or "
                    "switch USB debugging off manually",
                    channel="adb",
                    data={"profile": profile.as_dict()},
                )
        if profile.a11y_policy == "forbidden":
            if (device.get("a11y") or {}).get("available"):
                raise McpError(
                    Reason.A11Y_FORBIDDEN_BY_PROFILE,
                    f"profile for {package} forbids accessibility, but the bridge is online",
                    next_action="disable the accessibility service for AndroidMcpBridge in system settings, then use the ADB channel",
                    channel="a11y",
                    data={"profile": profile.as_dict()},
                )
        return profile

    def _select(self, package: str | None) -> tuple[str, Profile]:
        profile = self._guard(package)
        device = self.state()
        adb_ok = bool((device.get("adb") or {}).get("available"))
        a11y_ok = bool((device.get("a11y") or {}).get("available"))
        if profile.channel == "manual":
            raise McpError(
                Reason.UNSUPPORTED,
                f"{profile.package or 'this app'} is marked manual and must not be automated",
                next_action="run it by hand, or change the profile if the mark is stale",
            )
        if profile.channel == "adb":
            if not adb_ok:
                raise McpError(Reason.ADB_REQUIRED, "adb channel unavailable", next_action="connect USB / enable wireless debugging")
            return "adb", profile
        if profile.channel in {"a11y", "hybrid"}:
            if not a11y_ok:
                raise McpError(
                    Reason.A11Y_REQUIRED,
                    "accessibility bridge unavailable",
                    next_action="start AndroidMcpBridge, enable its service, and set ANDROID_BRIDGE_TOKEN",
                )
            return "a11y", profile
        if a11y_ok and self.bridge is not None:
            return "a11y", profile
        if adb_ok:
            return "adb", profile
        raise McpError(
            Reason.DEVICE_OFFLINE,
            "neither channel is available",
            next_action="check USB debugging or start the bridge",
        )

    def _other_read_channel(self, profile: Profile, used: str) -> str | None:
        device = self.state()
        adb_ok = bool((device.get("adb") or {}).get("available"))
        a11y_ok = bool((device.get("a11y") or {}).get("available"))
        if used == "a11y" and adb_ok and profile.adb_policy != "forbidden":
            return "adb"
        if used == "adb" and a11y_ok and profile.a11y_policy != "forbidden":
            return "a11y"
        return None

    def _ensure_awake(self) -> None:
        """Wake and dismiss a non-secure keyguard before touching the screen.

        A sleeping device silently swallows taps and returns stale windows, and on
        some ROMs (HyperOS) wireless adb even drops while asleep. Set
        ANDROID_AUTO_WAKE=0 to opt out.
        """
        if not self.settings.auto_wake:
            return
        device = self.state()
        screen = device.get("screen") or {}
        if screen.get("screen_on") is not False and screen.get("locked") is not True:
            return
        adb = device.get("adb") or {}
        a11y = device.get("a11y") or {}
        if screen.get("screen_on") is False:
            if adb.get("available"):
                self.adb_channel().wake()
            elif a11y.get("available") and self.bridge is not None:
                self.bridge.wake()
            time.sleep(0.6)
            device = self.state(refresh=True)
            screen = device.get("screen") or {}
        if screen.get("locked") is True:
            if adb.get("available"):
                self.adb_channel().unlock()
                time.sleep(0.5)
                device = self.state(refresh=True)
                screen = device.get("screen") or {}
            if screen.get("locked") is True:
                raise McpError(
                    Reason.LOCKED,
                    "device is locked; automation cannot get past a secure keyguard",
                    next_action="unlock the phone once, or disable the PIN for unattended runs",
                    data={"screen": screen},
                )

    # ================================================================ vision
    def _dump_via(self, channel: str) -> Dump:
        if channel == "a11y":
            assert self.bridge is not None
            payload = self.bridge.ui()
            root = parse_bridge_json(payload)
            node_count = int(payload.get("nodeCount") or sum(1 for _ in iter_nodes(root)))
            box = root.bounds
            empty = bool(payload.get("emptyTree")) or node_count <= 1 or box.width * box.height == 0
            dump = Dump(
                dump_id=str(payload.get("dumpId") or compute_dump_id(root)),
                source="a11y",
                nodes=[root],
                flat_text=visible_text(root),
                package=str(payload.get("package") or ""),
                activity=str(payload.get("activity") or ""),
                width=int(payload.get("width") or 0),
                height=int(payload.get("height") or 0),
                node_count=node_count,
                truncated=bool(payload.get("truncated")),
                truncation_reason=str(payload.get("truncationReason") or ""),
                empty_tree=empty,
                hint=str(payload.get("hint") or ""),
            )
            return dump
        channel_obj = self.adb_channel()
        root = channel_obj.ui_dump()
        info = channel_obj.screen_info()
        node_count = sum(1 for _ in iter_nodes(root))
        return Dump(
            dump_id=compute_dump_id(root),
            source="adb",
            nodes=[root],
            flat_text=visible_text(root),
            package=info.package,
            activity=info.activity,
            width=info.width,
            height=info.height,
            node_count=node_count,
            empty_tree=node_count <= 1,
        )

    def ui_dump(self, package: str | None = None, save: bool = False) -> dict[str, Any]:
        self._ensure_awake()
        chosen, profile = self._select(package)
        warnings: list[str] = []
        try:
            dump = self._dump_via(chosen)
        except McpError as exc:
            other = self._other_read_channel(profile, chosen)
            if not other:
                raise
            chosen = other
            warnings.append(f"fallback from {exc.channel or 'a11y'} to {other}: {exc.detail}")
            dump = self._dump_via(other)
        artifact = None
        if save:
            artifact = str(self.artifacts.save_json(dump.model_dump(), "ui-dump"))
        return ok(
            channel=chosen,
            dump_id=dump.dump_id,
            package=dump.package,
            activity=dump.activity,
            size={"width": dump.width, "height": dump.height},
            node_count=dump.node_count,
            tree_ok=not dump.empty_tree,
            empty_tree=dump.empty_tree,
            truncated=dump.truncated,
            truncation_reason=dump.truncation_reason,
            hint=dump.hint,
            text_hint=dump.text_hint(),
            flat_text=dump.flat_text,
            nodes=[node.model_dump() for node in dump.nodes],
            artifact=artifact,
            warnings=warnings,
        )

    def screenshot(
        self,
        package: str | None = None,
        region: list[int] | None = None,
        save: bool = True,
    ) -> dict[str, Any]:
        self._ensure_awake()
        chosen, profile = self._select(package)
        warnings: list[str] = []
        meta: dict[str, Any] = {}
        try:
            if chosen == "a11y":
                assert self.bridge is not None
                data, meta = self.bridge.screenshot()
            else:
                data = self.adb_channel().screenshot()
        except McpError as exc:
            other = self._other_read_channel(profile, chosen)
            if not other:
                raise
            warnings.append(f"fallback from {exc.channel or chosen} to {other}: {exc.detail}")
            chosen = other
            if other == "a11y":
                assert self.bridge is not None
                data, meta = self.bridge.screenshot()
            else:
                data = self.adb_channel().screenshot()

        if region and len(region) == 4:
            try:
                from PIL import Image

                with Image.open(BytesIO(data)) as image:
                    image.crop(tuple(region)).save(buffer := BytesIO(), format="PNG")
                data = buffer.getvalue()
                meta["region"] = region
            except Exception as exc:
                warnings.append(f"region crop failed: {exc}")

        description = describe_png(data)
        # 桥给的 X-Width/X-Height 可能是 0（老版本或异常响应），PNG 自己解析出来的
        # 尺寸更可信：只在已有值缺失时才让描述覆盖，反过来会留下 0 宽 0 高的快照。
        for key, value in description.items():
            if key == "secure":
                meta[key] = bool(meta.get(key)) or bool(value)
            elif meta.get(key) in (None, ""):
                meta[key] = value
            elif key in {"width", "height", "bytes"} and int(meta.get(key) or 0) <= 0:
                meta[key] = value
        blank = bool(description.get("blank"))
        secure = bool(meta.get("secure")) or blank
        if profile.secure_window or secure:
            warnings.append(
                "secure_window: screenshot is blank or flagged secure; judge state from android_ui_dump instead"
            )
        path = self.artifacts.save_bytes(data, "shot") if save else None

        screen = self._screen_for(chosen)
        width = int(description.get("width") or 0)
        height = int(description.get("height") or 0)
        sha = hashlib.sha256(data).hexdigest()
        screenshot_id = "s_" + sha[:10]
        captured = time.time()
        self._shots[screenshot_id] = {
            "sha": sha,
            "width": width,
            "height": height,
            "channel": chosen,
            "package": str(screen.get("package") or ""),
            "rotation": int(screen.get("rotation") or 0),
            "at": captured,
            "path": str(path) if path else None,
            "region": list(region) if region else None,
        }
        return ok(
            channel=chosen,
            secure=secure,
            screenshot_id=screenshot_id,
            sha256=sha,
            artifact=str(path) if path else None,
            size={"width": width, "height": height},
            rotation=int(screen.get("rotation") or 0),
            package=str(screen.get("package") or ""),
            captured_at=int(captured),
            screen={"package": screen.get("package"), "activity": screen.get("activity")},
            warnings=warnings,
        )

    def find_nodes(
        self,
        text: str | None = None,
        desc: str | None = None,
        id: str | None = None,
        cls: str | None = None,
        regex: bool = False,
        exact: bool = False,
        clickable_only: bool = False,
        limit: int = 20,
        package: str | None = None,
    ) -> dict[str, Any]:
        chosen, _profile = self._select(package)
        dump = self._dump_via(chosen)
        matches = find_nodes(
            dump.nodes[0],
            text=text,
            desc=desc,
            id=id,
            cls=cls,
            regex=regex,
            exact=exact,
            clickable_only=clickable_only,
            limit=limit,
        )
        return ok(
            channel=chosen,
            dump_id=dump.dump_id,
            count=len(matches),
            nodes=[node.compact() for node in matches],
            text_hint=dump.text_hint(),
        )

    def wait_for(
        self,
        text: str | None = None,
        any_text: list[str] | None = None,
        desc: str | None = None,
        id: str | None = None,
        disappear: bool = False,
        timeout: float = 10.0,
        interval: float = 0.5,
        exact: bool = False,
        package: str | None = None,
    ) -> dict[str, Any]:
        deadline = time.time() + max(0.5, timeout)
        last_error: McpError | None = None
        last_dump: Dump | None = None
        matched: list[UiNode] = []
        while time.time() < deadline:
            try:
                chosen, _profile = self._select(package)
                last_dump = self._dump_via(chosen)
                if any_text:
                    found = []
                    for needle in any_text:
                        found.extend(find_nodes(last_dump.nodes[0], text=needle, regex=False, exact=exact, limit=8))
                    matched = found
                else:
                    matched = find_nodes(last_dump.nodes[0], text=text, desc=desc, id=id, exact=exact, limit=8)
            except McpError as exc:
                last_error = exc
                time.sleep(interval)
                continue
            if disappear and not matched:
                return ok(channel=chosen, dump_id=last_dump.dump_id, appeared=False, waited=True)
            if not disappear and matched:
                return ok(
                    channel=chosen,
                    dump_id=last_dump.dump_id,
                    appeared=True,
                    nodes=[node.compact() for node in matched[:8]],
                    text_hint=last_dump.text_hint(),
                )
            time.sleep(interval)
        if last_error and not last_dump:
            raise last_error
        raise McpError(
            Reason.TIMEOUT,
            f"condition not met within {timeout}s",
            data={
                "dump_id": last_dump.dump_id if last_dump else None,
                "text_hint": last_dump.text_hint() if last_dump else "",
            },
        )

    def wait_stable(
        self,
        package: str | None = None,
        quiet_ms: int = 800,
        timeout_ms: int = 10000,
        interval_ms: int = 200,
    ) -> dict[str, Any]:
        """等页面稳定：连续 quiet_ms 内 (包名, 节点数, 可见文本) 不变。

        不用 sleep 猜页面：开屏动画、转场、弹窗都表现为指纹在变；空树永远不算稳定。
        """
        chosen, _profile = self._select(package)
        started = time.time()
        deadline = started + max(0.5, timeout_ms / 1000)
        interval = max(0.1, interval_ms / 1000)
        previous: tuple[Any, ...] | None = None
        stable_since = started
        changes = 0
        errors = 0
        last_error = ""
        last_dump: Dump | None = None
        while time.time() < deadline:
            probe_started = time.time()
            try:
                last_dump = self._dump_via(chosen)
                errors = 0
            except McpError as exc:
                # 一次 dump 可能本身就要十几秒（uiautomator 在视频/安全窗口上会卡），
                # 所以失败不能当瞬时抖动无限重试：两次仍失败就明确报出来。
                errors += 1
                last_error = f"{exc.reason.value}: {exc.detail}"
                if errors >= 2 or time.time() >= deadline:
                    return ok(
                        channel=chosen,
                        stable=False,
                        reason="dump_failed",
                        error=last_error,
                        tree_ok=False,
                        changed_times=changes,
                        probe_ms=int((time.time() - probe_started) * 1000),
                        waited_ms=int((time.time() - started) * 1000),
                    )
                time.sleep(interval)
                continue
            if last_dump.empty_tree:
                return ok(
                    channel=chosen,
                    stable=False,
                    reason="empty_tree",
                    dump_id=last_dump.dump_id,
                    tree_ok=False,
                    changed_times=changes,
                    waited_ms=int((time.time() - started) * 1000),
                )
            fingerprint = (
                last_dump.package,
                last_dump.activity,
                last_dump.node_count,
                tuple(last_dump.flat_text[:200]),
            )
            now = time.time()
            if fingerprint != previous:
                previous = fingerprint
                stable_since = now
                changes += 1
            if now - stable_since >= quiet_ms / 1000:
                return ok(
                    channel=chosen,
                    stable=True,
                    dump_id=last_dump.dump_id,
                    tree_ok=True,
                    changed_times=changes,
                    waited_ms=int((now - started) * 1000),
                    text_hint=last_dump.text_hint(),
                )
            time.sleep(interval)
        return ok(
            channel=chosen,
            stable=False,
            reason="timeout",
            dump_id=last_dump.dump_id if last_dump else None,
            tree_ok=bool(last_dump and not last_dump.empty_tree),
            changed_times=changes,
            waited_ms=int((time.time() - started) * 1000),
            text_hint=last_dump.text_hint() if last_dump else "",
        )

    def screenshot_crop(
        self,
        screenshot_id: str,
        bbox: list[int],
        padding: int = 0,
    ) -> dict[str, Any]:
        shot = self._shots.get(screenshot_id)
        if not shot:
            raise McpError(Reason.UNKNOWN_SCREENSHOT, f"unknown screenshot_id {screenshot_id}")
        path = shot.get("path")
        if not path or not Path(path).exists():
            raise McpError(Reason.UNKNOWN_SCREENSHOT, "screenshot artifact is missing")
        if len(bbox) != 4:
            raise McpError(Reason.INTERNAL, "bbox must be [left, top, right, bottom]")
        with Image.open(path) as image:
            width, height = image.size
            left = max(0, int(bbox[0]) - padding)
            top = max(0, int(bbox[1]) - padding)
            right = min(width, int(bbox[2]) + padding)
            bottom = min(height, int(bbox[3]) + padding)
            if right <= left or bottom <= top:
                raise McpError(Reason.INTERNAL, f"bbox {bbox} is empty after clamping")
            crop = image.crop((left, top, right, bottom))
            buffer = BytesIO()
            crop.save(buffer, format="PNG")
        data = buffer.getvalue()
        sha = hashlib.sha256(data).hexdigest()
        crop_id = "c_" + sha[:10]
        saved = self.artifacts.save_bytes(data, "crop")
        return ok(
            crop_id=crop_id,
            screenshot_id=screenshot_id,
            bbox=[left, top, right, bottom],
            source_bbox=[int(v) for v in bbox],
            size={"width": right - left, "height": bottom - top},
            artifact=str(saved),
            sha256=sha,
        )

    def find_image(
        self,
        screenshot_id: str,
        template_path: str,
        region: list[int] | None = None,
        threshold: float = 0.85,
        scales: list[float] | None = None,
    ) -> dict[str, Any]:
        shot = self._shots.get(screenshot_id)
        if not shot:
            raise McpError(Reason.UNKNOWN_SCREENSHOT, f"unknown screenshot_id {screenshot_id}")
        path = shot.get("path")
        if not path or not Path(path).exists():
            raise McpError(Reason.UNKNOWN_SCREENSHOT, "screenshot artifact is missing")
        template = Path(template_path).expanduser()
        if not template.is_file():
            raise McpError(Reason.TEMPLATE_NOT_FOUND, f"template not found: {template_path}")
        if template.suffix.lower() not in {".png", ".jpg", ".jpeg", ".webp"}:
            raise McpError(Reason.UNSUPPORTED, "template must be png/jpg/webp")
        matches = match_template(path, str(template), region, threshold, scales or [1.0])
        return ok(
            screenshot_id=screenshot_id,
            template=str(template),
            template_sha=hashlib.sha256(template.read_bytes()).hexdigest()[:16],
            region=list(region) if region else None,
            count=len(matches),
            found=bool(matches),
            matches=matches,
            note="coordinates are original screenshot pixels; click them through android_click_at",
        )

    def ocr(
        self,
        screenshot_id: str,
        region: list[int] | None = None,
        min_confidence: float = 0.5,
    ) -> dict[str, Any]:
        shot = self._shots.get(screenshot_id)
        if not shot:
            raise McpError(Reason.UNKNOWN_SCREENSHOT, f"unknown screenshot_id {screenshot_id}")
        path = shot.get("path")
        if not path or not Path(path).exists():
            raise McpError(Reason.UNKNOWN_SCREENSHOT, "screenshot artifact is missing")
        from .ocr import recognise

        try:
            items = recognise(path, region=region, min_confidence=min_confidence)
        except Exception as exc:
            raise McpError(
                Reason.OCR_UNAVAILABLE,
                str(exc),
                next_action="install OCR extras (`uv sync`) or fall back to ui_dump",
            ) from exc
        return ok(
            screenshot_id=screenshot_id,
            image_size={"width": shot["width"], "height": shot["height"]},
            region=list(region) if region else None,
            count=len(items),
            items=items,
        )

    def find_ocr_text(
        self,
        text: str,
        screenshot_id: str,
        match_mode: str = "contains",
        region: list[int] | None = None,
        min_confidence: float = 0.5,
    ) -> dict[str, Any]:
        result = self.ocr(screenshot_id, region=region, min_confidence=min_confidence)
        needle = text.strip()
        items = []
        for item in result["items"]:
            value = str(item.get("text") or "")
            if match_mode == "exact":
                matched = value.strip() == needle
            elif match_mode == "regex":
                import re

                matched = bool(re.search(needle, value))
            else:
                matched = needle.lower() in value.lower()
            if matched:
                items.append(item)
        result["query"] = text
        result["match_mode"] = match_mode
        result["items"] = items
        result["count"] = len(items)
        result["found"] = bool(items)
        return result

    def sms_list(
        self,
        since_id: int = 0,
        limit: int = 20,
        unread_only: bool = False,
        package: str | None = None,
    ) -> dict[str, Any]:
        chosen, _profile = self._select(package)
        if chosen != "a11y":
            raise McpError(Reason.A11Y_REQUIRED, "sms_list needs the accessibility bridge")
        assert self.bridge is not None
        payload = self.bridge.sms(since_id=since_id, limit=limit, unread_only=unread_only)
        if not payload.get("ok"):
            code = str(payload.get("code") or "")
            if code == "sms_disabled":
                raise McpError(
                    Reason.PERMISSION_REQUIRED,
                    "SMS reading is switched off on the phone",
                    next_action="enable the SMS switch in the bridge app settings",
                    channel="a11y",
                )
            if code == "permission_required":
                raise McpError(
                    Reason.PERMISSION_REQUIRED,
                    "READ_SMS is not granted",
                    next_action="grant READ_SMS through android_permission_request",
                    channel="a11y",
                )
            raise McpError(Reason.INTERNAL, str(payload.get("error") or "sms query failed"), channel="a11y")
        return ok(
            channel="a11y",
            count=int(payload.get("count") or 0),
            items=payload.get("items") or [],
            note=payload.get("note"),
        )

    def screen_info(self) -> dict[str, Any]:
        state = self.state(refresh=True)
        return ok(
            screen=state.get("screen"),
            adb=state.get("adb"),
            a11y=state.get("a11y"),
            version=state.get("version"),
            sdk=state.get("sdk"),
            model=state.get("model"),
        )

    # ================================================================ input
    def _resolve_target(
        self,
        package: str | None,
        ref: str | None,
        text: str | None,
        desc: str | None,
        node_id: str | None,
        dump_id: str | None,
        index: int = 0,
        exact: bool = False,
    ) -> tuple[str, Dump, UiNode, "Any"]:
        chosen, _profile = self._select(package)
        dump = self._dump_via(chosen)
        if dump_id and dump.dump_id != dump_id:
            raise McpError(
                Reason.STALE_DUMP,
                f"screen changed (dump {dump_id} -> {dump.dump_id})",
                next_action="re-run android_ui_dump and use the new refs",
                channel=chosen,
                data={"dump_id": dump.dump_id, "text_hint": dump.text_hint()},
            )
        if ref:
            target = next((node for node in iter_nodes(dump.nodes[0]) if node.ref == ref), None)
            if target is None:
                raise McpError(Reason.NOT_FOUND, f"no node with ref {ref} in dump {dump.dump_id}", channel=chosen)
        else:
            matches = find_nodes(dump.nodes[0], text=text, desc=desc, id=node_id, exact=exact, limit=50)
            clickable = [node for node in matches if node.clickable]
            matches = clickable or matches
            if not matches:
                raise McpError(
                    Reason.NOT_FOUND,
                    "no node matched",
                    channel=chosen,
                    data={"text_hint": dump.text_hint(), "dump_id": dump.dump_id},
                )
            if len(matches) > 1 and index == 0:
                raise McpError(
                    Reason.AMBIGUOUS,
                    f"{len(matches)} nodes matched; pass ref or index",
                    channel=chosen,
                    data={"candidates": [node.compact() for node in matches[:10]], "dump_id": dump.dump_id},
                )
            if index < 0 or index >= len(matches):
                raise McpError(
                    Reason.NOT_FOUND,
                    f"index {index} is out of range ({len(matches)} matches)",
                    next_action="re-run android_ui_dump and pass an index below the candidate count",
                    channel=chosen,
                    data={"candidates": [node.compact() for node in matches[:10]], "dump_id": dump.dump_id},
                )
            target = matches[index]

        bounds = find_clickable_container(dump.nodes[0], target)
        if bounds is None:
            bounds = target.bounds
        if bounds.width <= 2 or bounds.height <= 2:
            raise McpError(
                Reason.NOT_FOUND,
                "target has no tappable bounds",
                channel=chosen,
                data={"node": target.compact(), "dump_id": dump.dump_id},
            )
        return chosen, dump, target, bounds

    def tap(
        self,
        x: int | None = None,
        y: int | None = None,
        ref: str | None = None,
        text: str | None = None,
        desc: str | None = None,
        node_id: str | None = None,
        dump_id: str | None = None,
        index: int = 0,
        exact: bool = False,
        package: str | None = None,
        duration_ms: int = 100,
    ) -> dict[str, Any]:
        self._ensure_awake()
        container = None
        if ref or text or desc or node_id:
            chosen, dump, node, bounds = self._resolve_target(
                package, ref, text, desc, node_id, dump_id, index, exact
            )
            x, y = bounds.center
            info = node.compact()
            container = bounds.as_list()
        else:
            if x is None or y is None:
                raise McpError(Reason.INTERNAL, "tap needs x/y or a node selector")
            chosen, _profile = self._select(package)
            dump = None
            info = None
            if dump_id:
                dump = self._dump_via(chosen)
                if dump.dump_id != dump_id:
                    raise McpError(
                        Reason.STALE_DUMP,
                        f"screen changed (dump {dump_id} -> {dump.dump_id})",
                        next_action="re-run android_ui_dump",
                        channel=chosen,
                        data={"dump_id": dump.dump_id},
                    )
        applied: dict[str, Any] = {}
        if chosen == "a11y":
            assert self.bridge is not None
            applied = self.bridge.tap(int(x), int(y), duration_ms) or {}
        else:
            self.adb_channel().tap(int(x), int(y))
        real_duration = int(applied.get("duration") or duration_ms)
        return ok(
            channel=chosen,
            dump_id=dump.dump_id if dump else None,
            tapped={
                "x": int(x),
                "y": int(y),
                "node": info,
                "bounds": container,
                "duration_ms": real_duration,
            },
            screen={"text_hint": dump.text_hint()} if dump else None,
        )

    def node_action(
        self,
        ref: str,
        action: str,
        dump_id: str = "",
        text: str | None = None,
        package: str | None = None,
    ) -> dict[str, Any]:
        """原生 Accessibility Action：不注入手势，因此不受底部手势区/长按判定影响。"""
        chosen, profile = self._select(package)
        if chosen != "a11y":
            raise McpError(
                Reason.A11Y_REQUIRED,
                "node_action needs the accessibility bridge",
                next_action="start the accessibility service, or use android_tap for a coordinate click",
                channel=chosen,
            )
        if profile.a11y_policy == "forbidden":
            raise McpError(Reason.A11Y_FORBIDDEN_BY_PROFILE, "node_action is disabled by the package profile")
        assert self.bridge is not None
        result = self.bridge.node_action(dump_id, ref, action, text)
        if not result.get("ok"):
            code = str(result.get("code") or "internal")
            reason = {
                "stale_dump": Reason.STALE_DUMP,
                "not_found": Reason.NOT_FOUND,
                "node_not_actionable": Reason.UNSUPPORTED,
                "node_disabled": Reason.UNSUPPORTED,
                "unsupported": Reason.UNSUPPORTED,
            }.get(code, Reason.INTERNAL)
            raise McpError(
                reason,
                str(result.get("error") or code),
                channel="a11y",
                next_action="re-run android_ui_dump and resolve the target again" if code == "stale_dump" else None,
                data={"code": code, "dump_id": result.get("dumpId")},
            )
        return ok(
            channel="a11y",
            dump_id=result.get("dumpId"),
            ref=ref,
            used_ref=result.get("usedRef") or ref,
            hops=int(result.get("hops") or 0),
            action=action,
            node={"ref": ref, "text": text or ""} if text else {"ref": ref},
        )

    def click_at(
        self,
        x: int,
        y: int,
        screenshot_id: str,
        package: str | None = None,
        max_age_s: float = 30.0,
        duration_ms: int = 100,
    ) -> dict[str, Any]:
        """有快照保护的坐标点击：旧图、换包、换尺寸、越界一律拒绝。"""
        shot = self._shots.get(screenshot_id)
        if not shot:
            raise McpError(
                Reason.UNKNOWN_SCREENSHOT,
                f"unknown or expired screenshot_id {screenshot_id}",
                next_action="take a fresh screenshot and pass its screenshot_id",
            )
        age = time.time() - float(shot["at"])
        if max_age_s and age > max_age_s:
            raise McpError(
                Reason.STALE_OBSERVATION,
                f"screenshot is {age:.1f}s old (limit {max_age_s:.0f}s)",
                next_action="take a fresh screenshot before clicking",
                data={"screenshot_id": screenshot_id, "age_s": round(age, 1)},
            )
        if shot.get("region"):
            raise McpError(Reason.STALE_OBSERVATION, "cropped screenshots cannot be used for clicks")
        screen = self._screen_for(str(shot.get("channel") or "a11y"))
        width = int(shot["width"] or 0)
        height = int(shot["height"] or 0)
        if width <= 0 or height <= 0:
            raise McpError(Reason.STALE_OBSERVATION, "screenshot has no usable size")
        if not (0 <= x < width and 0 <= y < height):
            raise McpError(
                Reason.STALE_OBSERVATION,
                f"({x},{y}) is outside the screenshot {width}x{height}",
            )
        current_w = int(screen.get("width") or 0)
        current_h = int(screen.get("height") or 0)
        tap_x, tap_y = int(x), int(y)
        mapped: dict[str, Any] | None = None
        if current_w and current_h:
            # 方向翻转意味着旋转了：图片坐标已经不属于当前屏幕。
            if (current_w > current_h) != (width > height):
                raise McpError(
                    Reason.STALE_OBSERVATION,
                    f"screen rotated: screenshot {width}x{height}, screen {current_w}x{current_h}",
                )
            if current_w != width or current_h != height:
                # 桥截图常是物理分辨率，input 走兼容分辨率；按比例换算是正确的，
                # 直接拒绝会让 click_at 在 compat 缩放的设备上永远不可用。
                tap_x = round(x * current_w / width)
                tap_y = round(y * current_h / height)
                mapped = {"from": [x, y], "to": [tap_x, tap_y], "screen": [current_w, current_h]}
        current_pkg = str(screen.get("package") or "")
        if package and current_pkg and current_pkg != package:
            raise McpError(
                Reason.STALE_OBSERVATION,
                f"foreground package is {current_pkg}, expected {package}",
            )
        result = self.tap(x=tap_x, y=tap_y, package=package, duration_ms=duration_ms)
        result["screenshot_id"] = screenshot_id
        result["age_s"] = round(age, 1)
        if mapped:
            result["tapped"] = {**result.get("tapped", {}), "mapped": mapped}
        return result

    def long_press(
        self,
        x: int | None = None,
        y: int | None = None,
        ref: str | None = None,
        text: str | None = None,
        duration_ms: int = 600,
        dump_id: str | None = None,
        exact: bool = False,
        package: str | None = None,
    ) -> dict[str, Any]:
        self._ensure_awake()
        container = None
        if ref or text:
            chosen, dump, node, bounds = self._resolve_target(
                package, ref, text, None, None, dump_id, 0, exact
            )
            x, y = bounds.center
            info = node.compact()
            container = bounds.as_list()
        else:
            if x is None or y is None:
                raise McpError(Reason.INTERNAL, "long_press needs x/y or a node selector")
            chosen, _profile = self._select(package)
            dump = None
            info = None
        if chosen == "a11y":
            assert self.bridge is not None
            self.bridge.long_press(int(x), int(y), duration_ms)
        else:
            self.adb_channel().long_press(int(x), int(y), duration_ms)
        return ok(
            channel=chosen,
            dump_id=dump.dump_id if dump else None,
            pressed={"x": int(x), "y": int(y), "node": info, "bounds": container},
        )

    def swipe(
        self,
        x1: int,
        y1: int,
        x2: int,
        y2: int,
        duration_ms: int = 300,
        package: str | None = None,
    ) -> dict[str, Any]:
        self._ensure_awake()
        chosen, _profile = self._select(package)
        if chosen == "a11y":
            assert self.bridge is not None
            self.bridge.swipe(x1, y1, x2, y2, duration_ms)
        else:
            self.adb_channel().swipe(x1, y1, x2, y2, duration_ms)
        return ok(channel=chosen, swipe={"from": [x1, y1], "to": [x2, y2], "duration": duration_ms})

    def gesture(
        self,
        strokes: list[dict[str, Any]],
        package: str | None = None,
    ) -> dict[str, Any]:
        self._ensure_awake()
        chosen, _profile = self._select(package)
        normalized: list[dict[str, Any]] = []
        for stroke in strokes:
            if isinstance(stroke, dict):
                points = [[int(point[0]), int(point[1])] for point in stroke.get("points") or []]
                duration = int(stroke.get("duration") or 300)
            else:
                points = [[int(point[0]), int(point[1])] for point in stroke]
                duration = 300
            if len(points) >= 2:
                normalized.append({"points": points, "duration": duration})
        if not normalized:
            raise McpError(Reason.INTERNAL, "gesture needs at least one stroke with two points")
        warnings: list[str] = []
        if chosen == "a11y":
            assert self.bridge is not None
            result = self.bridge.gesture(normalized)
        else:
            result = self.adb_channel().gesture(normalized)
            warnings.append("adb channel downgraded the gesture to linear swipes")
        return ok(channel=chosen, strokes=len(normalized), detail=result, warnings=warnings)

    def input_text(
        self,
        text: str,
        clear: bool = False,
        package: str | None = None,
    ) -> dict[str, Any]:
        self._ensure_awake()
        chosen, profile = self._select(package)
        wants_a11y = (not text.isascii()) or profile.input == "a11y_settext"
        if wants_a11y and chosen != "a11y":
            a11y_ok = bool((self.state().get("a11y") or {}).get("available"))
            if a11y_ok and profile.a11y_policy != "forbidden":
                chosen = "a11y"
                warnings = ["switched to accessibility for non-ASCII text"]
            else:
                raise McpError(
                    Reason.UNSUPPORTED,
                    "the adb channel can only type ASCII",
                    next_action="start the accessibility bridge to type this text",
                    channel=chosen,
                )
        else:
            warnings = []
        if chosen == "a11y":
            assert self.bridge is not None
            # ACTION_SET_TEXT 整体替换字段，所以 a11y 通道天然满足 clear。
            self.bridge.text(text)
        else:
            if clear:
                warnings.extend(self._clear_adb_field(chosen))
            self.adb_channel().text(text)
        return ok(channel=chosen, length=len(text), clear=clear, warnings=warnings)

    def _clear_adb_field(self, chosen: str) -> list[str]:
        """adb 的 input text 是追加，clear 必须先退格删掉已有内容。

        长度从当前焦点输入框读；读不到就用固定上限并在 warnings 里说清楚，
        避免「调用方以为清空了、实际只删了一半」。
        """
        length = 0
        try:
            dump = self._dump_via(chosen)
            for node in iter_nodes(dump.nodes[0]):
                if node.editable and node.text:
                    length = max(length, len(node.text))
        except McpError:
            length = 0
        steps = min(max(length, 32), 128)
        script = "input keyevent 123 " + " ".join(["67"] * steps)
        self.adb_channel().shell_line(script)
        if length == 0:
            return [f"adb clear could not read the field length; sent {steps} backspaces"]
        if length > 128:
            return [f"adb clear only removed 128 of {length} characters; use the bridge for long fields"]
        return []

    def key(self, key: str, package: str | None = None) -> dict[str, Any]:
        self._ensure_awake()
        chosen, _profile = self._select(package)
        if chosen == "a11y":
            assert self.bridge is not None
            self.bridge.key(key)
        else:
            self.adb_channel().key(key)
        return ok(channel=chosen, key=key)

    def scroll(self, direction: str = "up", fraction: float = 0.6, package: str | None = None) -> dict[str, Any]:
        screen = self.state().get("screen") or {}
        width = int(screen.get("width") or 1080)
        height = int(screen.get("height") or 2400)
        x = width // 2
        span = int(height * fraction)
        if direction == "up":
            return self.swipe(x, height // 2 + span // 2, x, height // 2 - span // 2, 350, package)
        if direction == "down":
            return self.swipe(x, height // 2 - span // 2, x, height // 2 + span // 2, 350, package)
        raise McpError(Reason.UNSUPPORTED, "direction must be up or down")

    # ================================================================ apps
    def app_list(self, include_system: bool = False, query: str | None = None) -> dict[str, Any]:
        """ADB 给包名列表；无障碍通道给 label + 启动组件（可只查桌面应用）。

        `query` 按名字找应用时优先走桥：adb 的 `pm list packages` 只有包名，
        拿「抖音」这样的中文名去匹配包名永远是 0 条。
        """
        state = self.state()
        bridge_ready = (state.get("a11y") or {}).get("available") and self.bridge is not None
        if query and bridge_ready:
            result = self.bridge.apps(include_system=True, query=query)
            return ok(
                channel="a11y",
                mode=result.get("mode"),
                count=int(result.get("count") or 0),
                apps=result.get("items") or [],
            )
        if (state.get("adb") or {}).get("available"):
            packages = self.adb_channel().app_list(include_system)
            if query:
                needle = query.lower()
                packages = [item for item in packages if needle in item.lower()]
                return ok(
                    channel="adb",
                    count=len(packages),
                    packages=packages,
                    note="adb 只能按包名过滤；要按应用名查请走无障碍通道",
                )
            return ok(channel="adb", count=len(packages), packages=packages)
        if bridge_ready:
            result = self.bridge.apps(include_system=include_system, query=query)
            return ok(
                channel="a11y",
                mode=result.get("mode"),
                count=int(result.get("count") or 0),
                apps=result.get("items") or [],
            )
        raise McpError(
            Reason.DEVICE_OFFLINE,
            "no channel to list apps",
            next_action="enable adb, or start the accessibility bridge on the phone",
        )

    def app_info(self, package: str) -> dict[str, Any]:
        return ok(channel="adb", info=self.adb_channel().app_info(package))

    def app_launch(
        self,
        package: str,
        activity: str | None = None,
        action: str | None = None,
        data: str | None = None,
        clear_top: bool = False,
    ) -> dict[str, Any]:
        """把应用带到前台。clear_top=True 时清掉任务栈里压在目标 Activity 之上的页面。

        App 停在 H5/详情页时，普通启动只会把任务提到前台，画面还是原来那页；
        需要"从头开始"的任务用 clear_top，才拿得到确定性的首页。
        """
        chosen, _profile = self._select(package)
        if chosen == "a11y":
            assert self.bridge is not None
            result = self.bridge.launch(
                package, activity=activity, action=action, data=data, clear_top=clear_top
            )
            return ok(channel="a11y", package=package, clear_top=clear_top, detail=result)
        if not (self.state().get("adb") or {}).get("available"):
            raise McpError(Reason.ADB_REQUIRED, "launch needs adb or the bridge")
        result = self.adb_channel().launch(package, activity, action=action, data=data, clear_top=clear_top)
        return ok(channel="adb", package=package, clear_top=clear_top, detail=result)

    def app_stop(self, package: str) -> dict[str, Any]:
        self._guard(package)
        state = self.state()
        if (state.get("adb") or {}).get("available"):
            output = self.adb_channel().stop(package)
            return ok(channel="adb", package=package, detail=output)
        # 无障碍通道只能杀后台进程：调用方先 key=home 回桌面，再发 stop。
        if (state.get("a11y") or {}).get("available") and self.bridge is not None:
            detail = self.bridge.app_stop(package)
            return ok(channel="a11y", package=package, detail=detail)
        raise McpError(
            Reason.DEVICE_OFFLINE,
            "no channel to force-stop an app",
            next_action="enable adb for a real force-stop, or use the bridge for background cleanup",
        )

    def app_install(self, apk_path: str) -> dict[str, Any]:
        return ok(channel="adb", detail=self.adb_channel().install(apk_path))

    def app_uninstall(self, package: str) -> dict[str, Any]:
        return ok(channel="adb", detail=self.adb_channel().uninstall(package))

    def permission_grant(self, package: str, permission: str) -> dict[str, Any]:
        output = self.adb_channel().grant(package, permission)
        return ok(channel="adb", package=package, permission=permission, detail=output)

    # ================================================================ system
    def wake(self) -> dict[str, Any]:
        device = self.state()
        if (device.get("adb") or {}).get("available"):
            self.adb_channel().wake()
            return ok(channel="adb", woke=True)
        if (device.get("a11y") or {}).get("available"):
            assert self.bridge is not None
            self.bridge.wake()
            return ok(channel="a11y", woke=True)
        # 无障碍断开时桥仍然可用：APK 用短时唤醒锁点亮屏幕，不需要无障碍。
        if self.bridge is not None:
            try:
                detail = self.bridge.wake()
            except McpError:
                detail = None
            if detail is not None:
                return ok(channel="a11y", woke=True, detail=detail)
        raise McpError(Reason.DEVICE_OFFLINE, "no channel to wake the device")

    def keep_awake(self, enabled: bool = True) -> dict[str, Any]:
        device = self.state()
        if (device.get("a11y") or {}).get("available") and self.bridge is not None:
            # 只开关无障碍悬浮窗与短唤醒锁，不写系统设置；进程结束即恢复自动锁屏。
            detail = self.bridge.keep_awake(enabled)
            return ok(channel="a11y", keep_awake=enabled, detail=detail)
        if not (device.get("adb") or {}).get("available"):
            raise McpError(Reason.DEVICE_OFFLINE, "no channel to set keep-awake")
        # ADB 下唯一的手段是 `svc power stayon`，它会改系统的「充电时不锁屏」，
        # 属于不该替用户做的改动，所以这里直接拒绝。
        raise McpError(
            Reason.UNSUPPORTED,
            "keep-awake needs the accessibility channel; the adb path would rewrite "
            "stay_on_while_plugged_in (charging keep-screen-on)",
            next_action="enable AndroidMcpBridge accessibility, or keep the screen on by hand",
        )

    def unlock(self) -> dict[str, Any]:
        if not (self.state().get("adb") or {}).get("available"):
            raise McpError(
                Reason.ADB_REQUIRED,
                "dismiss-keyguard is ADB-only; a PIN still needs a human",
                next_action="enable adb temporarily or unlock the phone by hand",
            )
        return ok(channel="adb", detail=self.adb_channel().unlock())

    def notifications(self, limit: int = 20) -> dict[str, Any]:
        device = self.state()
        if (device.get("a11y") or {}).get("available"):
            assert self.bridge is not None
            payload = self.bridge.notifications(limit)
            return ok(channel="a11y", items=payload.get("items") or [])
        if (device.get("adb") or {}).get("available"):
            return ok(channel="adb", items=self.adb_channel().notifications(limit))
        raise McpError(Reason.DEVICE_OFFLINE, "no channel available")

    def logcat(self, lines: int = 200, contains: str | None = None) -> dict[str, Any]:
        if not (self.state().get("adb") or {}).get("available"):
            raise McpError(Reason.ADB_REQUIRED, "logcat is ADB-only")
        text = self.adb_channel().logcat(lines, contains)
        path = str(self.artifacts.save_text(text, "logcat", ".log"))
        return ok(channel="adb", artifact=path, lines=len(text.splitlines()))

    def shell(self, command: str) -> dict[str, Any]:
        if not self.settings.allow_shell:
            raise McpError(
                Reason.UNSUPPORTED,
                "android_shell is disabled",
                next_action="set ANDROID_MCP_ALLOW_SHELL=1 to enable the allow-listed subset",
            )
        allowed = ("dumpsys", "pm", "am", "settings get", "wm", "svc", "getprop", "input keyevent")
        if not command.strip().startswith(allowed):
            raise McpError(Reason.UNSUPPORTED, "command is outside the allow-list")
        output = self.adb_channel().shell_line(command)
        return ok(channel="adb", output=output[:4000])

    def set_adb_enabled(self, enabled: bool) -> dict[str, Any]:
        warnings: list[str] = []
        bridge = self.bridge_channel()
        if bridge is not None:
            try:
                result = bridge.set_adb_enabled(enabled)
                if result.get("ok") or result.get("applied"):
                    return ok(channel="a11y", applied=True, detail=result)
                warnings.append(f"bridge could not toggle adb: {result}")
            except McpError as exc:
                warnings.append(f"bridge toggle failed: {exc.detail}")
        if not (self.state().get("adb") or {}).get("available"):
            raise McpError(
                Reason.ADB_REQUIRED,
                "no channel could toggle adb_enabled",
                next_action="grant WRITE_SECURE_SETTINGS to the bridge: adb shell pm grant com.androidmcp.bridge "
                "android.permission.WRITE_SECURE_SETTINGS",
                data={"warnings": warnings},
            )
        result = self.adb_channel().set_adb_enabled(enabled)
        if not enabled:
            warnings.append("adbd stops listening as soon as adb_enabled=0; re-enabling needs the bridge or a human")
        return ok(channel="adb", applied=bool(result.get("applied")), detail=result, warnings=warnings)

    def permissions(self) -> dict[str, Any]:
        bridge = self.bridge_channel()
        if bridge is None:
            raise McpError(
                Reason.DEVICE_OFFLINE,
                "no bridge to ask about permissions",
                next_action="run android_bridge_discover and pair the phone",
            )
        snapshot = bridge.permissions()
        gate = snapshot.get("gate", "locked")
        missing = [
            item.get("permission")
            for item in snapshot.get("items", [])
            if item.get("category") == "required" and not item.get("granted")
        ]
        return ok(
            channel="a11y",
            gate=gate,
            missing_required=missing,
            items=snapshot.get("items", []),
        )

    def permission_request(
        self,
        permissions: list[str],
        reason: str = "",
        client_id: str | None = None,
    ) -> dict[str, Any]:
        """One popup on the phone for the whole batch; returns the request id."""
        bridge = self.bridge_channel()
        if bridge is None:
            raise McpError(Reason.DEVICE_OFFLINE, "no bridge to send a permission request to")
        names = [str(name).strip() for name in permissions if str(name).strip()]
        if not names:
            raise McpError(Reason.UNSUPPORTED, "permissions must not be empty")
        items = [{"permission": name, "reason": reason} for name in names]
        result = bridge.request_permission(
            items,
            client_id=client_id or self.settings.bridge_client_id,
        )
        if not result.get("ok"):
            return ok(
                channel="a11y",
                accepted=False,
                code=result.get("code"),
                error=result.get("error"),
                request_id=result.get("request_id"),
            )
        gate = result.get("gate", "locked")
        return ok(
            channel="a11y",
            accepted=True,
            request_id=result.get("request_id"),
            state=result.get("state"),
            items=result.get("items", []),
            gate=gate,
            hint=result.get("hint"),
        )

    def permission_status(self, request_id: str) -> dict[str, Any]:
        bridge = self.bridge_channel()
        if bridge is None:
            raise McpError(Reason.DEVICE_OFFLINE, "no bridge to poll")
        result = bridge.permission_status(str(request_id))
        return ok(
            channel="a11y",
            known=bool(result.get("ok")),
            request_id=request_id,
            state=result.get("state"),
            summary=result.get("summary"),
            results=result.get("results"),
            error=result.get("error"),
        )

    def audio(self, mute: bool = True) -> dict[str, Any]:
        bridge = self.bridge_channel()
        if bridge is None:
            raise McpError(
                Reason.DEVICE_OFFLINE,
                "no bridge to mute audio with",
                next_action="the bridge is the only channel that can touch media volume without ADB",
            )
        result = bridge.audio(mute)
        return ok(channel="a11y", muted=bool(result.get("muted")), detail=result)

    # ================================================================ profiles
    def profile_get(self, package: str) -> dict[str, Any]:
        return ok(profile=self.profiles.get(package).as_dict())

    def profile_set(
        self,
        package: str,
        title: str | None = None,
        channel: str | None = None,
        adb_policy: str | None = None,
        a11y_policy: str | None = None,
        secure_window: bool | None = None,
        input: str | None = None,
        notes: str | None = None,
    ) -> dict[str, Any]:
        profile = self.profiles.update(
            package,
            title=title,
            channel=channel,
            adb_policy=adb_policy,
            a11y_policy=a11y_policy,
            secure_window=secure_window,
            input=input,
            notes=notes,
        )
        return ok(profile=profile.as_dict())

    def preflight(self, package: str) -> dict[str, Any]:
        profile = self.profiles.get(package)
        device = self.state(refresh=True)
        adb_part = device.get("adb") or {}
        a11y_part = device.get("a11y") or {}
        screen = device.get("screen") or {}
        checks: list[dict[str, Any]] = []

        def add(check_id: str, satisfied: bool | None, required: bool, detail: str, next_action: str | None = None) -> None:
            checks.append(
                {
                    "id": check_id,
                    "satisfied": satisfied,
                    "required": required,
                    "detail": detail,
                    "next_action": next_action,
                }
            )

        channel = profile.channel
        add("profile", True, False, f"channel={channel} adb_policy={profile.adb_policy} a11y_policy={profile.a11y_policy}")
        if channel in {"a11y", "hybrid"}:
            add("a11y_online", bool(a11y_part.get("available")), True,
                "bridge reachable" if a11y_part.get("available") else (a11y_part.get("detail") or "bridge offline"),
                None if a11y_part.get("available") else "start AndroidMcpBridge and set ANDROID_BRIDGE_TOKEN")
        if channel in {"adb"}:
            add("adb_online", bool(adb_part.get("available")), True,
                "adb device attached" if adb_part.get("available") else (adb_part.get("detail") or "adb offline"),
                None if adb_part.get("available") else "connect USB or enable wireless debugging")
        if profile.adb_policy == "forbidden":
            enabled = adb_part.get("adb_enabled")
            add("adb_off", enabled is False, True,
                "USB debugging is off" if enabled is False else f"adb_enabled={enabled}",
                None if enabled is False else "android_set_adb_enabled(false) via the bridge, or switch it off by hand")
        if profile.a11y_policy == "forbidden":
            add("a11y_off", not bool(a11y_part.get("available")), True,
                "bridge offline (service disabled)" if not a11y_part.get("available") else "bridge still online",
                None if not a11y_part.get("available") else "disable AndroidMcpBridge in Settings > Accessibility")
        if screen.get("screen_on") is False:
            add("screen_on", False, True, "screen is off", "android_wake")
        if screen.get("locked") is True:
            add("unlocked", False, True, "keyguard is showing", "android_unlock (a PIN still needs a human)")
        if profile.secure_window:
            add("secure_window", None, False, "known unable to screenshot; verify by node text only")
        ready = all(check["satisfied"] is not False for check in checks if check["required"])
        return ok(package=package, ready=ready, profile=profile.as_dict(), checks=checks, channel=channel)

    def probe(self, package: str, save: bool = True) -> dict[str, Any]:
        device = self.state(refresh=True)
        result: dict[str, Any] = {"package": package, "channels": {}, "screenshot": {}, "adb_enabled": (device.get("adb") or {}).get("adb_enabled")}
        for name, available in (("a11y", bool((device.get("a11y") or {}).get("available"))), ("adb", bool((device.get("adb") or {}).get("available")))):
            entry: dict[str, Any] = {"available": available}
            if available:
                try:
                    dump = self._dump_via(name)
                    entry["ui"] = True
                    entry["node_count"] = sum(1 for _ in iter_nodes(dump.nodes[0]))
                    entry["text_hint"] = dump.text_hint()
                    entry["dump_id"] = dump.dump_id
                except McpError as exc:
                    entry["ui"] = False
                    entry["ui_error"] = exc.detail
                try:
                    if name == "a11y":
                        assert self.bridge is not None
                        data, meta = self.bridge.screenshot()
                        blank = bool(meta.get("secure")) or bool(describe_png(data).get("blank"))
                    else:
                        data = self.adb_channel().screenshot()
                        blank = bool(describe_png(data).get("blank"))
                    entry["screenshot"] = not blank
                    result["screenshot"][name] = "blank" if blank else "ok"
                except McpError as exc:
                    entry["screenshot"] = False
                    entry["screenshot_error"] = exc.detail
            result["channels"][name] = entry

        a11y_ui = bool(result["channels"].get("a11y", {}).get("ui"))
        adb_ui = bool(result["channels"].get("adb", {}).get("ui"))
        if a11y_ui:
            suggested_channel = "a11y"
        elif adb_ui:
            suggested_channel = "adb"
        else:
            suggested_channel = "unknown"
        secure = (result["screenshot"].get("a11y") == "blank" and result["screenshot"].get("adb") == "blank")
        existing = self.profiles.get(package)
        note = existing.notes
        if existing.channel == "auto" and suggested_channel != "unknown":
            note = (note + " | " if note else "") + f"probe {time.strftime('%Y-%m-%d')}: {suggested_channel} works"
        profile = self.profiles.update(
            package,
            channel=existing.channel if existing.channel != "auto" else suggested_channel,
            secure_window=secure,
            probe={
                "verified_at": time.strftime("%Y-%m-%d"),
                "verified_by": "agent",
                "channels": result["channels"],
                "screenshot": result["screenshot"],
                "suggested_channel": suggested_channel,
            },
            notes=note if save else None,
        ) if save else existing
        warnings = []
        if suggested_channel == "unknown":
            warnings.append("neither channel could read the screen; app may be blocking both")
            warnings.append("adb_policy/a11y_policy stay unknown until observed by hand")
        result.update({"suggested": profile.as_dict() if save else {"channel": suggested_channel, "secure_window": secure}, "warnings": warnings})
        return ok(**result)

    # ================================================================ batch
    def batch(self, steps: list[dict[str, Any]], stop_on_error: bool = True) -> dict[str, Any]:
        results: list[dict[str, Any]] = []
        for index, step in enumerate(steps):
            raw_name = str(step.get("tool") or step.get("do") or "").strip()
            # 配方里习惯写工具名（android_tap），路由层方法名不含前缀：两种都收。
            name = raw_name[len("android_") :] if raw_name.startswith("android_") else raw_name
            args = step.get("args") or {k: v for k, v in step.items() if k not in {"tool", "do"}}
            if name not in BATCH_TOOLS:
                results.append(
                    {
                        "index": index,
                        "tool": raw_name,
                        "ok": False,
                        "reason": "unsupported",
                        "detail": "not a chainable tool",
                    }
                )
                if stop_on_error:
                    break
                continue
            method = getattr(self, name)
            try:
                outcome = method(**args)
                results.append({"index": index, "tool": raw_name, "result": outcome})
            except McpError as exc:
                results.append({"index": index, "tool": raw_name, "result": exc.envelope()})
                if stop_on_error:
                    break
        failed = any(not entry.get("result", {}).get("ok") for entry in results)
        return ok(steps=results, failed=failed)
