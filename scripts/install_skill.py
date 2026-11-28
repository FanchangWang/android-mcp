"""Copy ``skills/android-mcp`` into an agent's skill directory.

The skill is what makes another AI know how to drive this MCP server. Installing it is a file
copy — no npm, no registry::

    uv run python scripts/install_skill.py                    # default: ~/.agents/skills
    uv run python scripts/install_skill.py --target claude    # ~/.claude/skills
    uv run python scripts/install_skill.py --target project   # ./.claude/skills
    uv run python scripts/install_skill.py --dest D:/skills   # anywhere
    uv run python scripts/install_skill.py --print            # only show where it would go
"""

from __future__ import annotations

import argparse
import shutil
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "skills" / "android-mcp"

TARGETS = {
    "agents": Path.home() / ".agents" / "skills",
    "claude": Path.home() / ".claude" / "skills",
    "project": Path.cwd() / ".claude" / "skills",
}


def resolve(opts: argparse.Namespace) -> Path:
    if opts.dest:
        return Path(opts.dest).expanduser().resolve()
    return TARGETS[opts.target] / "android-mcp"


def main() -> int:
    parser = argparse.ArgumentParser(description="Install the android-mcp skill for AI agents.")
    parser.add_argument("--target", choices=sorted(TARGETS), default="agents", help="agent skill root")
    parser.add_argument("--dest", help="explicit destination directory (overrides --target)")
    parser.add_argument("--link", action="store_true", help="symlink instead of copy (dev workflow)")
    parser.add_argument("--force", action="store_true", help="overwrite an existing installation")
    parser.add_argument("--print", dest="print_only", action="store_true", help="print the path and exit")
    opts = parser.parse_args()

    if not (SOURCE / "SKILL.md").exists():
        print(f"missing {SOURCE / 'SKILL.md'} — run this from a clone of android-mcp", file=sys.stderr)
        return 1

    dest = resolve(opts)
    if opts.print_only:
        print(dest)
        return 0

    if dest.exists() or dest.is_symlink():
        if not opts.force:
            print(f"already installed: {dest}\nre-run with --force to replace", file=sys.stderr)
            return 1
        if dest.is_symlink() or dest.is_file():
            dest.unlink()
        else:
            shutil.rmtree(dest)

    dest.parent.mkdir(parents=True, exist_ok=True)
    if opts.link:
        try:
            dest.symlink_to(SOURCE, target_is_directory=True)
        except OSError as exc:
            print(f"symlink failed ({exc}); falling back to copy", file=sys.stderr)
            shutil.copytree(SOURCE, dest)
    else:
        shutil.copytree(SOURCE, dest)

    print(f"installed: {dest}")
    print("restart the agent (or reload skills) so it picks up the new skill.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
