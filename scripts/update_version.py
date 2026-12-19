#!/usr/bin/env python3
"""Recomputes SHA-256 hashes of the game files and updates version.json.

Game files are: index.html and everything under assets/ (if present).
If the set of files or their hashes changed compared to version.json,
the patch version is bumped and version.json is rewritten.
If nothing changed, version.json is left untouched (manual edits are preserved).

The version badge(s) inside index.html (class="game-version") are kept in
sync with the final version: they are rewritten before the hashes are
computed, so version.json always matches the real file contents.

Run from the repository root:  python3 scripts/update_version.py
"""
import hashlib
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
VERSION_FILE = ROOT / "version.json"
BADGE_RE = re.compile(r'(class="game-version">)v\d+(?:\.\d+)*<')


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(8192), b""):
            h.update(chunk)
    return h.hexdigest()


def collect_game_files() -> list[Path]:
    files: list[Path] = []
    index = ROOT / "index.html"
    if index.is_file():
        files.append(index)
    assets = ROOT / "assets"
    if assets.is_dir():
        files.extend(p for p in assets.rglob("*") if p.is_file())
    return sorted(files)


def hash_game_files() -> list[dict]:
    return [
        {
            "path": str(p.relative_to(ROOT)).replace("\\", "/"),
            "sha256": sha256(p),
        }
        for p in collect_game_files()
    ]


def bump_patch(version: str) -> str:
    parts = version.strip().split(".")
    nums = []
    for p in parts:
        try:
            nums.append(int(p))
        except ValueError:
            nums.append(0)
    while len(nums) < 3:
        nums.append(0)
    nums[2] += 1
    return ".".join(str(n) for n in nums)


def sync_badges(version: str) -> bool:
    """Rewrites every class="game-version" badge in index.html to vX.

    Returns True when the file was modified.
    """
    index = ROOT / "index.html"
    if not index.is_file():
        return False
    text = index.read_text(encoding="utf-8")
    new_text, n = BADGE_RE.subn(rf"\g<1>v{version}<", text)
    if new_text != text:
        index.write_text(new_text, encoding="utf-8")
        print(f"index.html: version badge synced to v{version} ({n} place(s))")
        return True
    return False


def main() -> int:
    game_files = collect_game_files()
    if not game_files:
        print("No game files found (index.html / assets/)", file=sys.stderr)
        return 1

    new_files = hash_game_files()

    old_version = "1.0.0"
    old_min_app = 1
    old_files: list = []
    if VERSION_FILE.is_file():
        try:
            old = json.loads(VERSION_FILE.read_text(encoding="utf-8"))
            old_version = str(old.get("version", old_version))
            old_min_app = int(old.get("minAppVersion", old_min_app))
            old_files = old.get("files", []) or []
        except Exception as e:
            print(f"Warning: could not parse existing version.json: {e}", file=sys.stderr)

    old_map = {f.get("path"): f.get("sha256") for f in old_files if isinstance(f, dict)}
    new_map = {f["path"]: f["sha256"] for f in new_files}

    if old_map == new_map and old_files:
        if not sync_badges(old_version):
            print(f"Game files unchanged, keeping version {old_version}")
            return 0
        # A stale badge was corrected; treat it as a content change and fall
        # through — hashes are recomputed after the final badge write below.

    new_version = bump_patch(old_version) if old_files else old_version
    sync_badges(new_version)
    # Hashes are (re)computed after the badge write so they always match disk.
    new_files = hash_game_files()

    data = {"version": new_version, "minAppVersion": old_min_app, "files": new_files}
    VERSION_FILE.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"version.json updated: {old_version} -> {new_version} ({len(new_files)} files)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
