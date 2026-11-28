"""End-to-end smoke test for the MCP server and both channels.

    uv run python scripts/smoke_test.py
    uv run python scripts/smoke_test.py --serial emulator-5554 --tap-text "Settings"
    ANDROID_BRIDGE_HOST=192.168.1.20 ANDROID_BRIDGE_TOKEN=... uv run python scripts/smoke_test.py

It prints the state of both channels, dumps the current screen, optionally taps a node,
and saves a screenshot. Exit code 1 means at least one step failed.
"""

from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "src"))

from android_mcp.config import SETTINGS  # noqa: E402
from android_mcp.errors import McpError  # noqa: E402
from android_mcp.router import Router  # noqa: E402


def run(args: argparse.Namespace) -> int:
    settings = SETTINGS
    if args.serial and settings.serial != args.serial:
        from dataclasses import replace

        settings = replace(settings, serial=args.serial)
    router = Router(settings)
    failures = 0

    state = router.state(refresh=True)
    adb = state.get("adb") or {}
    a11y = state.get("a11y") or {}
    print(f"adb : available={adb.get('available')} {adb.get('model') or adb.get('detail') or ''}")
    print(f"a11y: available={a11y.get('available')} {a11y.get('alias') or a11y.get('detail') or ''}")
    if not adb.get("available") and not a11y.get("available"):
        print("FAIL: neither channel is usable")
        return 1

    try:
        dump = router.ui_dump()
    except McpError as exc:
        print("FAIL: ui_dump ->", json.dumps(exc.envelope(), ensure_ascii=False))
        return 1
    print(f"dump : channel={dump['channel']} package={dump['package']} nodes={dump['node_count']} dump_id={dump['dump_id']}")
    print(f"text : {dump['text_hint'][:200]}")

    if args.tap_text:
        try:
            tapped = router.tap(text=args.tap_text, dump_id=dump["dump_id"], exact=False)
            print(f"tap  : ok at {tapped['tapped']['x']},{tapped['tapped']['y']} ({tapped['channel']})")
            time.sleep(args.settle)
        except McpError as exc:
            failures += 1
            print("FAIL: tap ->", json.dumps(exc.envelope(), ensure_ascii=False))

    try:
        shot = router.screenshot()
        size = shot.get("size") or {}
        print(f"shot : {shot['artifact']} ({size.get('width')}x{size.get('height')}) secure={shot.get('secure')}")
        if shot.get("secure"):
            print("note : secure window, pixels are not readable")
    except McpError as exc:
        failures += 1
        print("FAIL: screenshot ->", json.dumps(exc.envelope(), ensure_ascii=False))

    return 1 if failures else 0


def main() -> None:
    parser = argparse.ArgumentParser(description="Smoke test the android-mcp server")
    parser.add_argument("--serial", help="device serial (otherwise ANDROID_SERIAL / single device)")
    parser.add_argument("--tap-text", help="tap the first node whose text contains this value")
    parser.add_argument("--settle", type=float, default=1.5, help="seconds to wait after the tap")
    raise SystemExit(run(parser.parse_args()))


if __name__ == "__main__":
    main()
