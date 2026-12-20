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
import zipfile
from pathlib import Path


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
    print(f"[1/4] игра скопирована: {src} -> {dst} ({dst.stat().st_size} bytes)")
    return dst


def package_app(desktop: Path, build_dir: Path) -> Path:
    env = dict(os.environ)
    # Рантайм для Windows скачает сам packager; локальный бинарь Electron не нужен
    env["ELECTRON_SKIP_BINARY_DOWNLOAD"] = "1"

    bins = desktop / "node_modules" / ".bin"
    if not any(bins.glob("electron-packager*")):
        print("[2/4] npm install ...")
        subprocess.run(
            [_which("npm", "npm.cmd"), "install", "--no-audit", "--no-fund"],
            cwd=desktop, env=env, check=True,
        )
    else:
        print("[2/4] node_modules уже установлены")

    if build_dir.exists():
        shutil.rmtree(build_dir)
    print(f"[3/4] electron-packager -> {build_dir}")
    subprocess.run(
        [
            _which("npx", "npx.cmd"), "--no-install", "electron-packager",
            ".", "SpiderSwing",
            "--platform=win32", "--arch=x64",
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
    if exe.read_bytes()[:2] != b"MZ":
        raise SystemExit("SpiderSwing.exe не является PE-файлом (нет MZ)")
    packed_game = app / "resources" / "app" / "index.html"
    if game.read_bytes() != packed_game.read_bytes():
        raise SystemExit("index.html внутри приложения отличается от корневого")
    print(f"[4/4] проверки OK: {exe} (MZ), игра байт-в-байт совпадает")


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
    print(f"OK: {zip_out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
