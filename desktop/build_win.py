#!/usr/bin/env python3
"""Сборка десктопной (Windows x64) сборки игры — Electron.

Тот же index.html из корня репозитория (байт-в-байт, как в Android-сборке).
Работает локально (нужен доступ к registry.npmjs.org и github.com) и в
GitHub Actions (windows-latest). Результат: dist-desktop/SpiderSwing-win-x64.zip
"""
import os
import shutil
import subprocess
import sys
import tempfile
import traceback
import zipfile
from pathlib import Path

# Windows-консоль CI (cp1252) не понимает кириллицу — принудительно utf-8,
# иначе print() падает с UnicodeEncodeError до начала сборки.
for _stream in (sys.stdout, sys.stderr):
    try:
        _stream.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass


def _notice(msg: str) -> None:
    # Аннотация попадает в API запуска (см. gh api .../annotations) —
    # логи шагов недоступны из песочницы.
    print(f"::notice::{msg}")


def _which(*names):
    for n in names:
        p = shutil.which(n)
        if p:
            return p
    raise SystemExit(f"не найден ни один из командных файлов: {', '.join(names)}")


def copy_game(desktop: Path, repo: Path) -> Path:
    src = repo / "index.html"
    dst = desktop / "index.html"
    shutil.copyfile(src, dst)
    _notice(f"[1/4] game copied: {dst.stat().st_size} bytes")
    return dst


def package_app(desktop: Path, build_dir: Path) -> Path:
    env = dict(os.environ)
    # Рантайм для Windows скачает сам packager; локальный бинарь Electron не нужен
    env["ELECTRON_SKIP_BINARY_DOWNLOAD"] = "1"

    bins = desktop / "node_modules" / ".bin"
    if not any(bins.glob("electron-packager*")):
        _notice("[2/4] npm install ...")
        subprocess.run(
            [_which("npm", "npm.cmd"), "install", "--no-audit", "--no-fund"],
            cwd=desktop, env=env, check=True,
        )
    else:
        _notice("[2/4] node_modules present")

    if build_dir.exists():
        shutil.rmtree(build_dir)
    _notice(f"[3/4] electron-packager --no-asar -> {build_dir}")
    subprocess.run(
        [
            _which("npx", "npx.cmd"), "--no-install", "electron-packager",
            ".", "SpiderSwing",
            "--platform=win32", "--arch=x64",
            "--no-asar",
            "--out", str(build_dir), "--overwrite",
        ],
        cwd=desktop, env=env, check=True,
    )
    app = build_dir / "SpiderSwing-win32-x64"
    if not app.is_dir():
        raise SystemExit(f"не найдена папка приложения: {app}")
    return app


def verify(app: Path, game: Path) -> None:
    exe = app / "SpiderSwing.exe"
    if not exe.is_file():
        raise SystemExit(f"нет exe: {exe}")
    with open(exe, "rb") as f:
        if f.read(2) != b"MZ":
            raise SystemExit("SpiderSwing.exe не является PE-файлом (нет MZ)")
    packed_game = app / "resources" / "app" / "index.html"
    if not packed_game.is_file():
        res = app / "resources"
        listing = ", ".join(sorted(p.name for p in res.iterdir())) if res.is_dir() else "no resources dir"
        raise SystemExit(f"нет resources/app/index.html; resources: {listing}")
    if game.read_bytes() != packed_game.read_bytes():
        raise SystemExit("index.html внутри приложения отличается от корневого")
    _notice(f"[4/4] verify OK: MZ + game bytes identical ({exe.name})")


def make_zip(app: Path, build_dir: Path, zip_out: Path) -> None:
    zip_out.parent.mkdir(parents=True, exist_ok=True)
    if zip_out.exists():
        zip_out.unlink()
    with zipfile.ZipFile(zip_out, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        for p in sorted(app.rglob("*")):
            if p.is_file():
                z.write(p, p.relative_to(build_dir))
    with zipfile.ZipFile(zip_out) as z:
        names = z.namelist()
    if "SpiderSwing-win32-x64/SpiderSwing.exe" not in names:
        raise SystemExit("в архиве нет SpiderSwing-win32-x64/SpiderSwing.exe")
    print(f"архив: {zip_out} ({zip_out.stat().st_size} bytes, {len(names)} файлов)")


def main() -> int:
    desktop = Path(__file__).resolve().parent
    repo = desktop.parent
    game = copy_game(desktop, repo)
    build_dir = Path(tempfile.gettempdir()) / "spider-win-build"
    app = package_app(desktop, build_dir)
    verify(app, game)
    zip_out = Path(
        os.environ.get("ZIP_OUT")
        or (repo / "dist-desktop" / "SpiderSwing-win-x64.zip")
    )
    make_zip(app, build_dir, zip_out)
    _notice(f"OK: {zip_out.name} ({zip_out.stat().st_size} bytes)")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except SystemExit as exc:
        if exc.code not in (0, None):
            print(f"::error::build_win.py: {exc}", file=sys.stderr)
        raise
    except Exception as exc:
        # Попадает в аннотации запуска — логи шагов из песочницы не читаются.
        traceback.print_exc()
        print(f"::error::build_win.py failed: {type(exc).__name__}: {exc}",
              file=sys.stderr)
        sys.exit(1)
