"""MCP entry point: registers every tool on top of :class:`Router`."""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

from mcp.server.mcpserver import Image, MCPServer

from .config import SETTINGS
from .errors import McpError
from .router import Router

server = MCPServer(
    "android-mcp",
    version="0.1.0",
    instructions=(
        "Control one Android device over ADB or the AndroidMcpBridge accessibility app. "
        "Always dump the UI before tapping, and pass the returned dump_id back so a stale "
        "screen is rejected instead of mis-tapped. Read the `reason` field on failures: "
        "`adb_forbidden_by_profile` / `a11y_forbidden_by_profile` mean the device state "
        "contradicts the app's profile — fix the state, do not retry blindly."
    ),
)

ROUTER = Router(SETTINGS)


def _call(method: str, **kwargs: Any) -> Any:
    try:
        return getattr(ROUTER, method)(**kwargs)
    except McpError as exc:
        return exc.envelope()


# ------------------------------------------------------------------ devices
@server.tool(description="List attached ADB devices and bridges discovered on the LAN.", structured_output=False)
def android_device_list() -> Any:
    return _call("device_list")


@server.tool(
    description="Choose the active device: an adb serial (channel='adb') or a bridge id/alias (channel='a11y').",
    structured_output=False,
)
def android_device_use(device: str | None = None, channel: str | None = None) -> Any:
    return _call("device_use", device=device, channel=channel)


@server.tool(description="Browse the LAN for bridges via mDNS, UDP beacon and adb forward.", structured_output=False)
def android_bridge_discover(timeout: float = 3.0, verify: bool = True) -> Any:
    return _call("bridge_discover", timeout=timeout, verify=verify)


@server.tool(
    description=(
        "Pair a computer with the phone. Without token the phone shows a 拒绝/同意 prompt: approve once "
        "and this machine stays paired until revoked on the phone. wait=0 returns immediately with "
        "state=pending_user; the token is saved to ~/.config/android-mcp/bridge.json on approval."
    ),
    structured_output=False,
)
def android_bridge_pair(
    host: str,
    port: int = 8765,
    token: str | None = None,
    client_id: str | None = None,
    wait: float = 20.0,
) -> Any:
    return _call("bridge_pair", host=host, port=port, token=token, client_id=client_id, wait=wait)


@server.tool(
    description=(
        "Second half of an async pairing: poll request_id from android_bridge_pair(wait=0). "
        "On approved the token is saved and the bridge becomes active."
    ),
    structured_output=False,
)
def android_bridge_pair_status(host: str, port: int, request_id: str) -> Any:
    return _call("bridge_pair_status", host=host, port=port, request_id=request_id)


@server.tool(description="List the computers paired with the phone, with the entry ids used for revocation.", structured_output=False)
def android_bridge_devices() -> Any:
    return _call("pair_devices")


@server.tool(
    description="Revoke a paired computer by entry_id, or every paired computer with all_devices=true.",
    structured_output=False,
)
def android_bridge_revoke(entry_id: str | None = None, all_devices: bool = False) -> Any:
    return _call("pair_revoke", entry_id=entry_id, all_devices=all_devices)


@server.tool(description="Report adb availability, bridge availability, adb_enabled, screen and foreground app.", structured_output=False)
def android_channel_state() -> Any:
    return _call("channel_state")


@server.tool(
    description=(
        "Toggle USB debugging. Prefers the bridge (needs WRITE_SECURE_SETTINGS); falls back to adb shell, "
        "which cannot switch itself back on afterwards."
    ),
    structured_output=False,
)
def android_set_adb_enabled(enabled: bool) -> Any:
    return _call("set_adb_enabled", enabled=enabled)


# -------------------------------------------------------------- permissions
@server.tool(
    description=(
        "Permission snapshot from the bridge APK: gate state (accessibility), required/optional/guide items "
        "with granted flags and how each one is obtained."
    ),
    structured_output=False,
)
def android_permissions() -> Any:
    return _call("permissions")


@server.tool(
    description=(
        "Ask the phone for permissions. One popup lists the whole batch, the user ticks what they allow, and the "
        "phone then walks the runtime dialogs and settings screens. Returns request_id to poll."
    ),
    structured_output=False,
)
def android_permission_request(
    permissions: list[str],
    reason: str = "",
    client_id: str | None = None,
) -> Any:
    return _call("permission_request", permissions=permissions, reason=reason, client_id=client_id)


@server.tool(
    description="Poll a permission request: state (pending_user/finished/aborted) plus per-item results and summary.",
    structured_output=False,
)
def android_permission_status(request_id: str) -> Any:
    return _call("permission_status", request_id=request_id)


@server.tool(
    description="Mute or unmute the media stream on the phone (ringtone and alarms untouched). Bridge only.",
    structured_output=False,
)
def android_audio(mute: bool = True) -> Any:
    return _call("audio", mute=mute)


@server.tool(
    description=(
        "Read the SMS inbox (read-only, never sends). Needs the bridge SMS switch on AND READ_SMS granted. "
        "Body text is returned to the caller but never written to the bridge log."
    ),
    structured_output=False,
)
def android_sms_list(
    since_id: int = 0,
    limit: int = 20,
    unread_only: bool = False,
    package: str | None = None,
) -> Any:
    return _call("sms_list", since_id=since_id, limit=limit, unread_only=unread_only, package=package)


# ------------------------------------------------------------------ vision
@server.tool(
    description="Capture a PNG. Returns the image plus an envelope with artifact path and secure/blank flag.",
    structured_output=False,
)
def android_screenshot(package: str | None = None, region: list[int] | None = None) -> Any:
    result = _call("screenshot", package=package, region=region, save=True)
    if not isinstance(result, dict) or not result.get("ok"):
        return result
    path = result.get("artifact")
    if path and Path(path).exists():
        return [Image(data=Path(path).read_bytes(), format="png"), json.dumps(result, ensure_ascii=False, indent=2)]
    return result


@server.tool(
    description="Crop a saved screenshot by [left, top, right, bottom] and return the crop artifact plus crop_id.",
    structured_output=False,
)
def android_screenshot_crop(
    screenshot_id: str,
    bbox: list[int],
    padding: int = 0,
) -> Any:
    return _call("screenshot_crop", screenshot_id=screenshot_id, bbox=bbox, padding=padding)


@server.tool(
    description=(
        "Find a template image inside a screenshot with OpenCV (multi-scale, NMS-deduped). "
        "Returns every match's bbox/center in original screenshot pixels, best first."
    ),
    structured_output=False,
)
def android_find_image(
    screenshot_id: str,
    template_path: str,
    region: list[int] | None = None,
    threshold: float = 0.85,
    scales: list[float] | None = None,
) -> Any:
    return _call(
        "find_image",
        screenshot_id=screenshot_id,
        template_path=template_path,
        region=region,
        threshold=threshold,
        scales=scales,
    )


@server.tool(
    description=(
        "OCR a screenshot (RapidOCR, bundled models) and return text lines with bbox/center/confidence. "
        "This is the fallback for WebView screens whose accessibility tree is empty."
    ),
    structured_output=False,
)
def android_ocr(
    screenshot_id: str,
    region: list[int] | None = None,
    min_confidence: float = 0.5,
) -> Any:
    return _call("ocr", screenshot_id=screenshot_id, region=region, min_confidence=min_confidence)


@server.tool(
    description="OCR a screenshot and keep only lines matching text (match_mode: contains|exact|regex).",
    structured_output=False,
)
def android_find_ocr_text(
    text: str,
    screenshot_id: str,
    match_mode: str = "contains",
    region: list[int] | None = None,
    min_confidence: float = 0.5,
) -> Any:
    return _call(
        "find_ocr_text",
        text=text,
        screenshot_id=screenshot_id,
        match_mode=match_mode,
        region=region,
        min_confidence=min_confidence,
    )


@server.tool(
    description="Dump the UI tree (one normalised model for both channels) with refs, bounds and visible text.",
    structured_output=False,
)
def android_ui_dump(package: str | None = None, save: bool = False) -> Any:
    return _call("ui_dump", package=package, save=save)


@server.tool(description="Find nodes by text/desc/id/class, optionally regex and clickable-only.", structured_output=False)
def android_find_nodes(
    text: str | None = None,
    desc: str | None = None,
    id: str | None = None,
    cls: str | None = None,
    regex: bool = False,
    exact: bool = False,
    clickable_only: bool = False,
    limit: int = 20,
    package: str | None = None,
) -> Any:
    return _call(
        "find_nodes",
        text=text,
        desc=desc,
        id=id,
        cls=cls,
        regex=regex,
        exact=exact,
        clickable_only=clickable_only,
        limit=limit,
        package=package,
    )


@server.tool(
    description="Poll until text appears (or disappears), a package changes, or the timeout expires.",
    structured_output=False,
)
def android_wait_for(
    text: str | None = None,
    any_text: list[str] | None = None,
    desc: str | None = None,
    id: str | None = None,
    disappear: bool = False,
    timeout: float = 10.0,
    interval: float = 0.5,
    exact: bool = False,
    package: str | None = None,
) -> Any:
    return _call(
        "wait_for",
        text=text,
        any_text=any_text,
        desc=desc,
        id=id,
        disappear=disappear,
        timeout=timeout,
        interval=interval,
        exact=exact,
        package=package,
    )


@server.tool(
    description=(
        "Wait until the screen stops changing: (package, node_count, visible text) unchanged for quiet_ms. "
        "Use this instead of a fixed sleep after a tap, launch or transition."
    ),
    structured_output=False,
)
def android_wait_stable(
    package: str | None = None,
    quiet_ms: int = 800,
    timeout_ms: int = 10000,
    interval_ms: int = 200,
) -> Any:
    return _call(
        "wait_stable",
        package=package,
        quiet_ms=quiet_ms,
        timeout_ms=timeout_ms,
        interval_ms=interval_ms,
    )


@server.tool(description="Screen size, density, rotation, foreground package and channel availability.", structured_output=False)
def android_screen_info() -> Any:
    return _call("screen_info")


# ------------------------------------------------------------------ input
@server.tool(
    description=(
        "Tap by coordinates or by node selector (ref/text/desc/id). Node taps re-dump first and reject a stale dump_id."
    ),
    structured_output=False,
)
def android_tap(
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
) -> Any:
    return _call(
        "tap",
        x=x,
        y=y,
        ref=ref,
        text=text,
        desc=desc,
        node_id=node_id,
        dump_id=dump_id,
        index=index,
        exact=exact,
        package=package,
        duration_ms=duration_ms,
    )


@server.tool(
    description=(
        "Perform a native accessibility action on a node (click/long_click/focus/set_text/scroll_*). "
        "No gesture injection, so it works where tap coordinates fail. Pass the dump_id and ref from ui_dump. "
        "For click/long_click the bridge walks up to the nearest clickable ancestor (Compose exposes "
        "labels as separate non-clickable nodes) and reports the hit node as used_ref with hop count in hops. "
        "A node without any clickable ancestor fails with node_not_actionable; use tap coordinates instead. "
        "Already-selected navigation items also fail this way — that is expected, not an error in the caller."
    ),
    structured_output=False,
)
def android_node_action(
    ref: str,
    action: str,
    dump_id: str = "",
    text: str | None = None,
    package: str | None = None,
) -> Any:
    return _call("node_action", ref=ref, action=action, dump_id=dump_id, text=text, package=package)


@server.tool(
    description=(
        "Click at screenshot pixel coordinates, guarded by the screenshot_id that produced them. "
        "Rejects expired, cropped, size-changed or wrong-package screenshots instead of tapping blind."
    ),
    structured_output=False,
)
def android_click_at(
    x: int,
    y: int,
    screenshot_id: str,
    package: str | None = None,
    max_age_s: float = 30.0,
    duration_ms: int = 100,
) -> Any:
    return _call(
        "click_at",
        x=x,
        y=y,
        screenshot_id=screenshot_id,
        package=package,
        max_age_s=max_age_s,
        duration_ms=duration_ms,
    )


@server.tool(description="Long-press by coordinates or node selector.", structured_output=False)
def android_long_press(
    x: int | None = None,
    y: int | None = None,
    ref: str | None = None,
    text: str | None = None,
    duration_ms: int = 600,
    dump_id: str | None = None,
    exact: bool = False,
    package: str | None = None,
) -> Any:
    return _call(
        "long_press",
        x=x,
        y=y,
        ref=ref,
        text=text,
        duration_ms=duration_ms,
        dump_id=dump_id,
        exact=exact,
        package=package,
    )


@server.tool(description="Swipe between two points.", structured_output=False)
def android_swipe(x1: int, y1: int, x2: int, y2: int, duration_ms: int = 300, package: str | None = None) -> Any:
    return _call("swipe", x1=x1, y1=y1, x2=x2, y2=y2, duration_ms=duration_ms, package=package)


@server.tool(
    description=(
        "Multi-stroke gesture: [{points: [[x,y],...], duration: ms}]. The accessibility channel dispatches it as "
        "written; the adb channel downgrades to linear swipes and says so."
    ),
    structured_output=False,
)
def android_gesture(strokes: list[dict[str, Any]], package: str | None = None) -> Any:
    return _call("gesture", strokes=strokes, package=package)


@server.tool(
    description="Type text into the focused field. Non-ASCII text is routed to the accessibility channel.",
    structured_output=False,
)
def android_input_text(text: str, clear: bool = False, package: str | None = None) -> Any:
    return _call("input_text", text=text, clear=clear, package=package)


@server.tool(description="Send a key: back/home/recents/enter/delete/tab/power/wakeup or a raw keycode.", structured_output=False)
def android_key(key: str, package: str | None = None) -> Any:
    return _call("key", key=key, package=package)


@server.tool(description="Scroll the current screen up (content forward) or down.", structured_output=False)
def android_scroll(direction: str = "up", fraction: float = 0.6, package: str | None = None) -> Any:
    return _call("scroll", direction=direction, fraction=fraction, package=package)


# ------------------------------------------------------------------ apps
@server.tool(
    description="List apps. ADB returns package names; the accessibility bridge returns labels plus launchable components (desktop apps by default, query filters by label/package).",
    structured_output=False,
)
def android_app_list(include_system: bool = False, query: str | None = None) -> Any:
    return _call("app_list", include_system=include_system, query=query)


@server.tool(description="Version, target SDK, installer, code path and granted permissions of a package.", structured_output=False)
def android_app_info(package: str) -> Any:
    return _call("app_info", package=package)


@server.tool(
    description="Bring an app to the foreground through the selected channel. A bare package resolves launcher activities itself (shortcut-only apps included); action/data deliver a deep link (e.g. android.intent.action.VIEW + dragon8662shortcut://...); component is <pkg>/<activity>. clear_top=True starts the target activity with FLAG_ACTIVITY_CLEAR_TOP, so pages stacked above it in the task are popped: use it when a relaunch must land on the entry screen instead of resuming an inner page.",
    structured_output=False,
)
def android_app_launch(
    package: str,
    activity: str | None = None,
    action: str | None = None,
    data: str | None = None,
    component: str | None = None,
    clear_top: bool = False,
) -> Any:
    return _call(
        "app_launch",
        package=package,
        activity=component or activity,
        action=action,
        data=data,
        clear_top=clear_top,
    )


@server.tool(
    description="Stop an app. ADB force-stops the package; the accessibility bridge only kills background processes, so send key=home first.",
    structured_output=False,
)
def android_app_stop(package: str) -> Any:
    return _call("app_stop", package=package)


@server.tool(description="Install an APK from the host (ADB only).", structured_output=False)
def android_app_install(apk_path: str) -> Any:
    return _call("app_install", apk_path=apk_path)


@server.tool(description="Uninstall a package (ADB only).", structured_output=False)
def android_app_uninstall(package: str) -> Any:
    return _call("app_uninstall", package=package)


@server.tool(description="Grant a runtime permission such as android.permission.WRITE_SECURE_SETTINGS (ADB only).", structured_output=False)
def android_permission_grant(package: str, permission: str) -> Any:
    return _call("permission_grant", package=package, permission=permission)


# ------------------------------------------------------------------ system
@server.tool(description="Wake the screen.", structured_output=False)
def android_wake() -> Any:
    return _call("wake")


@server.tool(description="Keep the screen on via the bridge's accessibility overlay (accessibility channel only; ends when the bridge process ends).", structured_output=False)
def android_keep_awake(enabled: bool = True) -> Any:
    return _call("keep_awake", enabled=enabled)


@server.tool(description="Dismiss the keyguard (ADB only; a PIN still needs a human).", structured_output=False)
def android_unlock() -> Any:
    return _call("unlock")


@server.tool(description="Recent notifications, structured on the accessibility channel, text on adb.", structured_output=False)
def android_notifications(limit: int = 20) -> Any:
    return _call("notifications", limit=limit)


@server.tool(description="Fetch recent logcat lines, optionally filtered by substring (ADB only).", structured_output=False)
def android_logcat(lines: int = 200, contains: str | None = None) -> Any:
    return _call("logcat", lines=lines, contains=contains)


@server.tool(
    description="Run a shell command from the allow-list. Disabled unless ANDROID_MCP_ALLOW_SHELL=1.",
    structured_output=False,
)
def android_shell(command: str) -> Any:
    return _call("shell", command=command)


@server.tool(description="Run several router steps in one call; stops on the first failure by default.", structured_output=False)
def android_batch(steps: list[dict[str, Any]], stop_on_error: bool = True) -> Any:
    return _call("batch", steps=steps, stop_on_error=stop_on_error)


# ------------------------------------------------------------------ policy
@server.tool(description="Read the capability profile of a package (channel, policies, secure_window, probe).", structured_output=False)
def android_profile_get(package: str) -> Any:
    return _call("profile_get", package=package)


@server.tool(description="Upsert a package profile. channel: auto|adb|a11y|hybrid|manual; policies: allowed|forbidden|unknown.", structured_output=False)
def android_profile_set(
    package: str,
    title: str | None = None,
    channel: str | None = None,
    adb_policy: str | None = None,
    a11y_policy: str | None = None,
    secure_window: bool | None = None,
    input: str | None = None,
    notes: str | None = None,
) -> Any:
    return _call(
        "profile_set",
        package=package,
        title=title,
        channel=channel,
        adb_policy=adb_policy,
        a11y_policy=a11y_policy,
        secure_window=secure_window,
        input=input,
        notes=notes,
    )


@server.tool(
    description=(
        "Probe both channels against a package: UI readable? screenshot usable? Then store a suggested profile. "
        "Refusal policies cannot be inferred automatically — verify them by hand once."
    ),
    structured_output=False,
)
def android_profile_probe(package: str, save: bool = True) -> Any:
    return _call("probe", package=package, save=save)


@server.tool(description="Check the prerequisites implied by a package profile before running a task.", structured_output=False)
def android_preflight(package: str) -> Any:
    return _call("preflight", package=package)


@server.resource("android://devices", description="Attached ADB devices and discovered bridges", mime_type="application/json")
def devices_resource() -> str:
    return json.dumps(ROUTER.device_list(), ensure_ascii=False, indent=2)


def main() -> None:
    server.run()


if __name__ == "__main__":
    main()
