"""ADB channel: works on any device with debugging enabled, no APK required."""

from __future__ import annotations

import os
import re
import shlex
import subprocess
from pathlib import Path
from typing import Any, Sequence

from ..errors import McpError, Reason
from ..models import Bounds, ScreenInfo, UiNode
from ..uimodel import parse_uiautomator_xml

_KEY_NAMES = {
    "back": "KEYCODE_BACK",
    "home": "KEYCODE_HOME",
    "recents": "KEYCODE_APP_SWITCH",
    "enter": "KEYCODE_ENTER",
    "delete": "KEYCODE_DEL",
    "tab": "KEYCODE_TAB",
    "escape": "KEYCODE_ESCAPE",
    "space": "KEYCODE_SPACE",
    "power": "KEYCODE_POWER",
    "wakeup": "KEYCODE_WAKEUP",
    "sleep": "KEYCODE_SLEEP",
    "volume_up": "KEYCODE_VOLUME_UP",
    "volume_down": "KEYCODE_VOLUME_DOWN",
    "menu": "KEYCODE_MENU",
    "search": "KEYCODE_SEARCH",
    "dpad_up": "KEYCODE_DPAD_UP",
    "dpad_down": "KEYCODE_DPAD_DOWN",
    "dpad_left": "KEYCODE_DPAD_LEFT",
    "dpad_right": "KEYCODE_DPAD_RIGHT",
}


def _no_window() -> int:
    if os.name != "nt":
        return 0
    return getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)


class AdbChannel:
    name = "adb"

    def __init__(self, adb_path: str, serial: str | None = None, timeout: float = 30) -> None:
        self.adb = adb_path
        self._serial = serial
        self.timeout = timeout
        self._frozen_serial = bool(serial)

    # ---------------------------------------------------------------- plumbing
    def _base(self, argv: Sequence[str], timeout: float | None = None) -> subprocess.CompletedProcess:
        cmd = [self.adb, *argv]
        try:
            return subprocess.run(
                cmd,
                capture_output=True,
                timeout=timeout or self.timeout,
                creationflags=_no_window(),
            )
        except FileNotFoundError:
            raise McpError(
                Reason.INTERNAL,
                f"adb not found at {self.adb}",
                next_action="set ANDROID_ADB_PATH or install platform-tools",
            )
        except subprocess.TimeoutExpired:
            raise McpError(Reason.TIMEOUT, f"adb command timed out: {' '.join(argv[:3])}")

    def _run(self, argv: Sequence[str], timeout: float | None = None) -> subprocess.CompletedProcess:
        self._ensure_serial()
        cmd = ["-s", self._serial or "", *argv] if self._serial else list(argv)
        proc = self._base(cmd, timeout)
        if proc.returncode != 0:
            self._raise_remote(proc)
        return proc

    def _raise_remote(self, proc: subprocess.CompletedProcess) -> None:
        stderr = (proc.stderr or b"").decode("utf-8", "ignore").strip()
        if "unauthorized" in stderr.lower():
            raise McpError(
                Reason.UNAUTHORIZED,
                "device is unauthorized",
                next_action="accept the USB debugging prompt on the phone",
                channel="adb",
            )
        if "offline" in stderr.lower() or "no devices" in stderr.lower():
            raise McpError(
                Reason.DEVICE_OFFLINE,
                stderr or "no adb device",
                next_action="reconnect the cable or pair wireless debugging",
                channel="adb",
            )
        raise McpError(Reason.INTERNAL, stderr or f"adb exited {proc.returncode}", channel="adb")

    def _ensure_serial(self) -> None:
        if self._serial:
            return
        devices = self.list_devices()
        ready = [entry for entry in devices if entry["state"] == "device"]
        if not ready:
            unauthorised = [entry for entry in devices if entry["state"] == "unauthorized"]
            if unauthorised:
                raise McpError(
                    Reason.UNAUTHORIZED,
                    "device is unauthorized",
                    next_action="accept the USB debugging prompt on the phone",
                    channel="adb",
                )
            raise McpError(
                Reason.DEVICE_OFFLINE,
                "no adb device attached",
                next_action="connect with USB or enable wireless debugging",
                channel="adb",
            )
        if len(ready) > 1:
            raise McpError(
                Reason.AMBIGUOUS,
                "several devices attached: " + ", ".join(entry["serial"] for entry in ready),
                next_action="pass device=<serial> or set ANDROID_SERIAL",
                channel="adb",
            )
        self._serial = ready[0]["serial"]

    def list_devices(self) -> list[dict[str, str]]:
        proc = self._base(["devices"])
        devices = []
        for line in proc.stdout.decode("utf-8", "ignore").splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 2:
                devices.append({"serial": parts[0], "state": parts[1]})
        return devices

    def shell_line(self, command: str, timeout: float | None = None) -> str:
        proc = self._run(["shell", command], timeout)
        return proc.stdout.decode("utf-8", "ignore")

    def shell(self, *args: str, timeout: float | None = None) -> str:
        return self.shell_line(" ".join(shlex.quote(arg) for arg in args), timeout)

    def exec_out(self, *args: str, timeout: float | None = None) -> bytes:
        return self._run(["exec-out", *args], timeout).stdout

    # ---------------------------------------------------------------- device
    @property
    def serial(self) -> str | None:
        self._ensure_serial()
        return self._serial

    def state(self) -> dict[str, Any]:
        # 每条命令都打上自己的前缀：settings get 在部分 ROM 上返回 "null"，
        # 原来靠「第几个 0/1」判断会把 development_settings_enabled 当成 adb_enabled。
        raw = self.shell_line(
            'echo "ADB=$(settings get global adb_enabled)"; '
            'echo "DEV=$(settings get global development_settings_enabled)"; '
            'echo "WAKE=$(dumpsys power | grep -m1 mWakefulness=)"; '
            'echo "LOCK=$(dumpsys window | grep -m1 -E "mDreamingLockscreen|mKeyguardShowing|mShowingLockscreen")"; '
            "true"
        )
        adb_enabled = None
        dev_options = None
        screen_on = None
        locked = None
        for line in raw.splitlines():
            line = line.strip()
            if line.startswith("ADB="):
                value = line[len("ADB=") :].strip()
                adb_enabled = value == "1" if value in {"0", "1"} else None
            elif line.startswith("DEV="):
                value = line[len("DEV=") :].strip()
                dev_options = value == "1" if value in {"0", "1"} else None
            elif line.startswith("WAKE="):
                value = line[len("WAKE=") :].strip()
                if "mWakefulness=" in value:
                    screen_on = not value.endswith("Asleep")
            elif line.startswith("LOCK="):
                value = line[len("LOCK=") :].strip()
                if any(marker in value for marker in ("mDreamingLockscreen=", "mKeyguardShowing=", "mShowingLockscreen=")):
                    locked = value.endswith("true")
        package, activity = self.foreground()
        return {
            "serial": self.serial,
            "adb_enabled": adb_enabled,
            "development_settings_enabled": dev_options,
            "screen_on": screen_on,
            "locked": locked,
            "package": package,
            "activity": activity,
            "version": self.getprop("ro.build.version.release"),
            "sdk": self.getprop("ro.build.version.sdk"),
            "manufacturer": self.getprop("ro.product.manufacturer"),
            "model": self.getprop("ro.product.model"),
            "resolution": self.screen_info().model_dump(),
        }

    def getprop(self, name: str) -> str:
        try:
            return self.shell("getprop", name).strip()
        except McpError:
            return ""

    def foreground(self) -> tuple[str, str]:
        try:
            raw = self.shell_line(
                "dumpsys activity activities | grep -m2 -E 'mResumedActivity|topResumedActivity'; true"
            )
        except McpError:
            raw = ""
        match = re.search(r"(?:mResumedActivity|topResumedActivity)[^\n]*?u0 ([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)", raw)
        if not match:
            try:
                raw_window = self.shell_line("dumpsys window | grep -m1 -E 'mCurrentFocus|mFocusedApp'; true")
            except McpError:
                raw_window = ""
            match = re.search(r"u0 ([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)", raw_window)
        if not match:
            return "", ""
        return match.group(1), match.group(2)

    def screen_info(self) -> ScreenInfo:
        raw = self.shell_line("wm size; wm density; dumpsys input | grep -m1 SurfaceOrientation; true")
        width = height = density = 0
        rotation = 0
        for line in raw.splitlines():
            line = line.strip()
            size = re.search(r"(\d+)x(\d+)", line)
            if size and "Override" in line:
                width, height = int(size[1]), int(size[2])
            elif size and width == 0:
                width, height = int(size[1]), int(size[2])
            density_match = re.search(r"(\d+)", line) if "density" in line.lower() else None
            if density_match:
                density = int(density_match[1])
            rotation_match = re.search(r"SurfaceOrientation:\s*(\d+)", line)
            if rotation_match:
                rotation = int(rotation_match[1])
        package, activity = self.foreground()
        return ScreenInfo(
            width=width, height=height, density=density, rotation=rotation, package=package, activity=activity
        )

    # ---------------------------------------------------------------- vision
    def ui_dump(self) -> UiNode:
        text = ""
        dump_path = "/sdcard/window_dump.xml"
        try:
            self.shell_line(f"uiautomator dump {dump_path}")
            text = self.exec_out("cat", dump_path).decode("utf-8", "ignore")
        except McpError:
            text = ""
        finally:
            try:
                self.shell_line(f"rm -f {dump_path}")
            except McpError:
                pass
        if "<hierarchy" not in text:
            try:
                text = self.exec_out("uiautomator", "dump", "/dev/tty").decode("utf-8", "ignore")
            except McpError:
                text = ""
        if "<hierarchy" not in text:
            raise McpError(
                Reason.UNSUPPORTED,
                "uiautomator produced no hierarchy (secure window or automation blocked)",
                next_action="retry with the accessibility bridge",
                channel="adb",
            )
        try:
            return parse_uiautomator_xml(text)
        except Exception as exc:
            raise McpError(Reason.INTERNAL, f"cannot parse uiautomator xml: {exc}", channel="adb")

    def screenshot(self) -> bytes:
        try:
            data = self.exec_out("screencap", "-p", timeout=max(self.timeout, 20))
        except McpError:
            self.shell_line("screencap -p /sdcard/screen.png")
            data = self.exec_out("cat", "/sdcard/screen.png")
            try:
                self.shell_line("rm -f /sdcard/screen.png")
            except McpError:
                pass
        if not data.startswith(b"\x89PNG"):
            raise McpError(Reason.INTERNAL, "screencap returned non-PNG data", channel="adb")
        return data

    # ---------------------------------------------------------------- input
    def tap(self, x: int, y: int) -> None:
        self.shell("input", "tap", str(int(x)), str(int(y)))

    def long_press(self, x: int, y: int, duration_ms: int = 600) -> None:
        self.shell("input", "swipe", str(int(x)), str(int(y)), str(int(x)), str(int(y)), str(int(duration_ms)))

    def swipe(self, x1: int, y1: int, x2: int, y2: int, duration_ms: int = 300) -> None:
        self.shell(
            "input", "swipe", str(int(x1)), str(int(y1)), str(int(x2)), str(int(y2)), str(int(duration_ms))
        )

    def gesture(self, strokes: Sequence[dict[str, Any]]) -> dict[str, Any]:
        for stroke in strokes:
            points = stroke.get("points") or []
            if len(points) < 2:
                continue
            start, end = points[0], points[-1]
            self.swipe(
                start[0], start[1], end[0], end[1], int(stroke.get("duration") or 300)
            )
        return {"downgraded": True, "detail": "adbd cannot dispatch multi-stroke gestures; sent linear swipes"}

    def text(self, value: str) -> None:
        if not value.isascii():
            raise McpError(
                Reason.UNSUPPORTED,
                "adb shell input text supports ASCII only",
                next_action="use the accessibility bridge, or install an ASCII-capable IME",
                channel="adb",
            )
        escaped = value.replace(" ", "%s").replace("(", "\\(").replace(")", "\\)").replace("&", "\\&")
        self.shell_line(f"input text {shlex.quote(escaped)}")

    def key(self, name_or_code: str) -> None:
        token = _KEY_NAMES.get(name_or_code.lower(), name_or_code)
        self.shell("input", "keyevent", token)

    def scroll(self, direction: str, fraction: float = 0.6) -> None:
        info = self.screen_info()
        width, height = info.width or 1080, info.height or 2400
        x = width // 2
        span = int(height * fraction)
        if direction == "down":  # content moves down => finger moves down
            self.swipe(x, height // 2 - span // 2, x, height // 2 + span // 2, 300)
        elif direction == "up":
            self.swipe(x, height // 2 + span // 2, x, height // 2 - span // 2, 300)
        else:
            raise McpError(Reason.UNSUPPORTED, "direction must be up or down", channel="adb")

    # ---------------------------------------------------------------- apps
    def app_list(self, include_system: bool = False) -> list[str]:
        flag = "" if include_system else "-3"
        raw = self.shell("pm", "list", "packages", *([flag] if flag else []))
        return [line.split(":", 1)[1].strip() for line in raw.splitlines() if line.startswith("package:")]

    def app_info(self, package: str) -> dict[str, Any]:
        raw = self.shell_line(f"dumpsys package {shlex.quote(package)}")
        info: dict[str, Any] = {"package": package}
        for key, pattern in {
            "versionName": r"versionName=([^\s]+)",
            "versionCode": r"versionCode=(\d+)",
            "targetSdk": r"targetSdk=(\d+)",
            "minSdk": r"minSdk=(\d+)",
            "installer": r"installerPackageName=([^\s]+)",
            "firstInstallTime": r"firstInstallTime=(.+)",
            "lastUpdateTime": r"lastUpdateTime=(.+)",
        }.items():
            match = re.search(pattern, raw)
            if match:
                info[key] = match[1].strip()
        info["debuggable"] = "DEBUGGABLE" in raw
        paths = self.shell("pm", "path", package).strip()
        info["code_path"] = paths.replace("package:", "").strip() if paths else ""
        granted = re.findall(r"android\.permission\.[A-Z_]+: granted=true", raw)
        info["granted_permissions"] = sorted({entry.split(":")[0].split(".")[-1] for entry in granted})
        return info

    def launch(
        self,
        package: str,
        activity: str | None = None,
        action: str | None = None,
        data: str | None = None,
        clear_top: bool = False,
    ) -> dict[str, Any]:
        component = ""
        if activity:
            component = activity if "/" in activity else f"{package}/{activity}"
        else:
            try:
                resolved = self.shell_line(f"cmd package resolve-activity --brief {shlex.quote(package)}")
                for line in reversed(resolved.splitlines()):
                    if "/" in line and package in line:
                        component = line.strip()
                        break
            except McpError:
                component = ""
        # `am start` 的 --activity-clear-top 只加 flag 不换启动模式，
        # 目标 Activity 在栈里时把它之上的页面弹掉，栈里没有则等同普通启动。
        flags = ["--activity-clear-top"] if clear_top else []
        if action or data:
            if not component:
                # `am start -a X <package>` 会把包名当 Intent URI，几乎必然报错或
                # 起错应用；没有显式组件时只能由调用方补 activity。
                raise McpError(
                    Reason.NOT_FOUND,
                    "am start needs an explicit component when action/data are set",
                    next_action="pass activity=<Activity>, or drop action/data and launch by package",
                    channel="adb",
                )
            parts = ["am", "start", "-W", *flags]
            if action:
                parts += ["-a", shlex.quote(action)]
            if data:
                parts += ["-d", shlex.quote(data)]
            parts += ["-n", shlex.quote(component)]
            output = self.shell_line(" ".join(parts))
        elif component:
            output = self.shell_line(" ".join(["am", "start", "-W", *flags, "-n", shlex.quote(component)]))
        else:
            # monkey 起应用时给不了 Intent flag，clear_top 只能作废并显式说明。
            output = self.shell("monkey", "-p", package, "-c", "android.intent.category.LAUNCHER", "1")
        if "Error" in output and "Warning" not in output:
            raise McpError(Reason.NOT_FOUND, output.strip(), channel="adb")
        package_now, _ = self.foreground()
        applied = bool(clear_top and component)
        detail: dict[str, Any] = {
            "component": component,
            "package": package_now,
            "output": output.strip(),
            "clear_top": applied,
        }
        if clear_top and not applied:
            detail["note"] = "no component resolved, monkey launch cannot set FLAG_ACTIVITY_CLEAR_TOP"
        return detail

    def stop(self, package: str) -> str:
        return self.shell("am", "force-stop", package).strip()

    def install(self, apk_path: str) -> dict[str, Any]:
        path = Path(apk_path)
        if not path.exists():
            raise McpError(Reason.NOT_FOUND, f"apk not found: {apk_path}", channel="adb")
        self._ensure_serial()
        proc = self._base(["-s", self._serial or "", "install", "-r", "-d", str(path.resolve())], timeout=180)
        output = (proc.stdout + proc.stderr).decode("utf-8", "ignore").strip()
        if proc.returncode != 0 or "Success" not in output:
            raise McpError(Reason.INTERNAL, output, channel="adb")
        return {"output": output}

    def uninstall(self, package: str) -> dict[str, Any]:
        output = self.shell("pm", "uninstall", package).strip()
        if "Success" not in output:
            raise McpError(Reason.INTERNAL, output, channel="adb")
        return {"output": output}

    def grant(self, package: str, permission: str) -> str:
        return self.shell("pm", "grant", package, permission).strip()

    def current_focus_bounds(self) -> Bounds | None:
        return None

    # ---------------------------------------------------------------- system
    def wake(self) -> None:
        self.shell("input", "keyevent", "KEYCODE_WAKEUP")

    def unlock(self) -> str:
        return self.shell("wm", "dismiss-keyguard").strip()

    def keep_awake(self, enabled: bool = True) -> str:
        """已停用：`svc power stayon` 会改系统「充电时不锁屏」，不属于 MCP 该动的设置。

        常亮改由无障碍悬浮窗负责，见 channels/a11y.py 的 keep_awake。
        """
        raise NotImplementedError("keep-awake over adb was removed; use the accessibility channel")

    def notifications(self, limit: int = 20) -> list[dict[str, str]]:
        raw = self.shell_line("dumpsys notification --noredact")
        items: list[dict[str, str]] = []
        for block in raw.split("NotificationRecord("):
            package = re.search(r"pkg=([A-Za-z0-9_.]+)", block)
            if not package:
                continue
            title = re.search(r"android\.title=(\S+)", block)
            text = re.search(r"android\.text=(\S+)", block)
            items.append(
                {
                    "package": package[1],
                    "title": (title[1] if title else "").strip('"'),
                    "text": (text[1] if text else "").strip('"'),
                }
            )
            if len(items) >= limit:
                break
        return items

    def logcat(self, lines: int = 200, contains: str | None = None) -> str:
        raw = self._run(["logcat", "-d", "-t", str(max(1, lines))], timeout=max(self.timeout, 20)).stdout
        text = raw.decode("utf-8", "ignore")
        if contains:
            text = "\n".join(line for line in text.splitlines() if contains in line)
        return text

    def set_adb_enabled(self, enabled: bool) -> dict[str, Any]:
        value = "1" if enabled else "0"
        try:
            self.shell("settings", "put", "global", "adb_enabled", value)
        except McpError as exc:
            return {"applied": False, "detail": exc.detail, "requested": enabled}
        try:
            current = self.shell("settings", "get", "global", "adb_enabled").strip()
        except McpError:
            current = "unknown (adbd stopped)"
        return {"applied": current == value, "value": current, "requested": enabled}
