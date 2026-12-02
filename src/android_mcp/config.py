"""Configuration: environment variables, optional .env file, saved pairing, sane defaults."""

from __future__ import annotations

import json
import os
import shutil
from dataclasses import dataclass
from pathlib import Path
from typing import Any


def _read_env_file(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    if not path.exists():
        return values
    try:
        text = path.read_text(encoding="utf-8", errors="ignore")
    except OSError:
        return values
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key = key.strip()
        value = value.strip().strip('"').strip("'")
        if key:
            values[key] = value
    return values


def config_dir() -> Path:
    """配对结果落在这里；MIT 意义上这是用户机器上的私有凭证目录。"""
    raw = os.environ.get("ANDROID_MCP_CONFIG_DIR")
    return Path(raw).expanduser() if raw else Path.home() / ".config" / "android-mcp"


def bridge_file() -> Path:
    return config_dir() / "bridge.json"


def read_bridge_file() -> dict[str, Any]:
    """读上次配对的结果；文件损坏或不存在都当作没配过。"""
    path = bridge_file()
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    return data if isinstance(data, dict) else {}


def save_bridge_file(**values: Any) -> Path:
    """合并写：只覆盖传入的字段，令牌进文件后设为仅本人可读。"""
    path = bridge_file()
    path.parent.mkdir(parents=True, exist_ok=True)
    current = read_bridge_file()
    current.update({key: value for key, value in values.items() if value is not None})
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(current, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temp.replace(path)
    try:
        path.chmod(0o600)
    except OSError:
        pass
    return path


def _default_adb() -> str:
    explicit = os.environ.get("ANDROID_ADB_PATH")
    if explicit and Path(explicit).exists():
        return explicit
    found = shutil.which("adb")
    if found:
        return found
    home = Path.home()
    sdk_roots = [
        os.environ.get("ANDROID_SDK_ROOT"),
        os.environ.get("ANDROID_HOME"),
        str(home / "AppData/Local/Android/Sdk"),
        str(home / "Android/Sdk"),
    ]
    names = ["adb.exe", "adb"] if os.name == "nt" else ["adb"]
    for root in sdk_roots:
        if not root:
            continue
        for name in names:
            candidate = Path(root) / "platform-tools" / name
            if candidate.exists():
                return str(candidate)
    return "adb"


def _env_bool(name: str, default: bool = False) -> bool:
    raw = os.environ.get(name)
    if raw is None:
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


@dataclass(frozen=True)
class Settings:
    adb_path: str
    serial: str | None
    artifacts_dir: Path
    bridge_host: str | None
    bridge_port: int
    bridge_token: str | None
    bridge_client_id: str
    allow_shell: bool
    auto_wake: bool
    profile_dir: Path
    request_timeout: float

    @classmethod
    def load(cls) -> "Settings":
        env_file = _read_env_file(Path.cwd() / ".env")
        for key, value in env_file.items():
            os.environ.setdefault(key, value)

        artifacts = os.environ.get("ANDROID_MCP_ARTIFACTS")
        profile_dir = os.environ.get("ANDROID_MCP_PROFILE_DIR")
        # 上次配对写进 bridge.json 的地址与令牌；环境变量始终优先。
        stored = read_bridge_file()

        return cls(
            adb_path=_default_adb(),
            serial=os.environ.get("ANDROID_SERIAL") or None,
            artifacts_dir=Path(artifacts).expanduser() if artifacts else Path.cwd() / "artifacts",
            bridge_host=os.environ.get("ANDROID_BRIDGE_HOST") or stored.get("host") or None,
            bridge_port=int(os.environ.get("ANDROID_BRIDGE_PORT") or stored.get("port") or 8765),
            bridge_token=os.environ.get("ANDROID_BRIDGE_TOKEN") or stored.get("token") or None,
            bridge_client_id=(
                os.environ.get("ANDROID_BRIDGE_CLIENT_ID") or stored.get("client_id") or "android-mcp"
            ),
            allow_shell=_env_bool("ANDROID_MCP_ALLOW_SHELL"),
            auto_wake=_env_bool("ANDROID_AUTO_WAKE", True),
            profile_dir=(
                Path(profile_dir).expanduser()
                if profile_dir
                else Path.home() / ".android-mcp" / "profiles"
            ),
            request_timeout=float(os.environ.get("ANDROID_MCP_TIMEOUT") or 30),
        )


SETTINGS = Settings.load()
