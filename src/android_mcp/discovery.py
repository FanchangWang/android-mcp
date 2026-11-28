"""Find bridges on the LAN: mDNS first, then UDP beacon, then adb forward."""

from __future__ import annotations

import json
import socket
import subprocess
import time
from typing import Any

from .models import BridgeCandidate

SERVICE_TYPE = "_android-mcp._tcp.local."
UDP_PORT = 45678


def _from_mdns(timeout: float) -> list[BridgeCandidate]:
    try:
        from zeroconf import ServiceBrowser, ServiceInfo, Zeroconf
    except Exception:
        return []

    found: list[BridgeCandidate] = []
    zc = Zeroconf()

    class Collector:
        def add_service(self, _zc: Zeroconf, service_type: str, name: str) -> None:  # noqa: N802
            info: ServiceInfo | None = _zc.get_service_info(service_type, name, timeout=1000)
            if not info:
                return
            addresses = info.parsed_addresses() if hasattr(info, "parsed_addresses") else []
            if not addresses:
                return
            txt: dict[str, str] = {}
            for key, value in (info.properties or {}).items():
                try:
                    txt[key.decode() if isinstance(key, bytes) else str(key)] = (
                        value.decode() if isinstance(value, bytes) else str(value)
                    )
                except Exception:
                    continue
            found.append(
                BridgeCandidate(
                    id=txt.get("id", ""),
                    host=addresses[0],
                    port=int(info.port or 8765),
                    alias=txt.get("alias", name),
                    source="mdns",
                    a11y=txt.get("a11y", "1") == "1",
                    screenshot=txt.get("take_ss", "1") == "1",
                )
            )

        def remove_service(self, *_args: Any) -> None:
            return None

        def update_service(self, *_args: Any) -> None:
            return None

    try:
        ServiceBrowser(zc, SERVICE_TYPE, Collector())
        time.sleep(timeout)
    except Exception:
        return found
    finally:
        try:
            zc.close()
        except Exception:
            pass
    return found


def _from_udp(timeout: float) -> list[BridgeCandidate]:
    found: list[BridgeCandidate] = []
    deadline = time.time() + timeout
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind(("", UDP_PORT))
        sock.settimeout(0.4)
    except OSError:
        sock.close()
        return found
    try:
        while time.time() < deadline:
            try:
                payload, address = sock.recvfrom(4096)
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                data = json.loads(payload.decode("utf-8", "ignore"))
            except Exception:
                continue
            if data.get("svc") != "android-mcp":
                continue
            found.append(
                BridgeCandidate(
                    id=str(data.get("id", "")),
                    host=str(data.get("host") or address[0]),
                    port=int(data.get("port") or 8765),
                    alias=str(data.get("alias", "")),
                    source="udp",
                )
            )
    finally:
        sock.close()
    return found


def _port_open(host: str, port: int, timeout: float = 0.6) -> bool:
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def _from_adb(adb_path: str, serial: str | None, port: int = 8765) -> list[BridgeCandidate]:
    candidates: list[BridgeCandidate] = []
    command = [adb_path]
    if serial:
        command += ["-s", serial]
    try:
        proc = subprocess.run(
            [*command, "forward", f"tcp:{port}", f"tcp:{port}"],
            capture_output=True,
            timeout=10,
        )
    except (OSError, subprocess.TimeoutExpired):
        return candidates
    output = (proc.stdout + proc.stderr).decode("utf-8", "ignore")
    if proc.returncode != 0 and "already" not in output:
        return candidates
    if _port_open("127.0.0.1", port):
        candidates.append(
            BridgeCandidate(id="adb-forward", host="127.0.0.1", port=port, alias="adb forward", source="adb-forward")
        )
    return candidates


def discover(
    *,
    adb_path: str | None = None,
    serial: str | None = None,
    timeout: float = 3.0,
    include_adb_forward: bool = True,
) -> list[BridgeCandidate]:
    candidates: list[BridgeCandidate] = []
    candidates.extend(_from_mdns(max(1.0, timeout)))
    candidates.extend(_from_udp(max(1.0, min(timeout, 3.0))))
    if include_adb_forward and adb_path:
        candidates.extend(_from_adb(adb_path, serial))

    merged: dict[tuple[str, int], BridgeCandidate] = {}
    for candidate in candidates:
        key = (candidate.host, candidate.port)
        if key not in merged or merged[key].source != "mdns":
            merged[key] = candidate
    return list(merged.values())
