#!/usr/bin/env python3
"""
Sincroniza todo `admin-backend/public/` (panel web, fichas `celular.html`, tienda,
editor de dominios, instalador abierto `/installer/`, scripts y APKs) hacia Cloudflare R2
(`locksuite-panel`, servido en https://panel.locksuite.download mediante `locksuite-panel`).

Reutiliza `upload_file_if_changed`, `load_ota_r2_config` y `make_r2_client` sin duplicar
lógica de hash ni deduplicación SHA-256.

Uso:
  python tools/sync_panel_r2.py
  python tools/sync_panel_r2.py --verify-https
  python tools/sync_panel_r2.py --prune
"""
from __future__ import annotations

import argparse
import json
import mimetypes
import sys
import urllib.error
import urllib.request
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
PUBLIC_DIR = REPO_ROOT / "admin-backend" / "public"
DEFAULT_CONFIG_PATH = REPO_ROOT / "admin-backend" / ".r2_backup_config.json"
PANEL_ORIGIN = "https://panel.locksuite.download"

if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from backup_locksuite import make_r2_client  # noqa: E402
from sync_ota_r2 import load_ota_r2_config, upload_file_if_changed  # noqa: E402

EXT_CONTENT_TYPES: dict[str, str] = {
    ".html": "text/html; charset=utf-8",
    ".js": "application/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".mp4": "video/mp4",
    ".apk": "application/vnd.android.package-archive",
    ".apks": "application/vnd.android.package-archive",
    ".bat": "application/octet-stream",
    ".txt": "text/plain; charset=utf-8",
    ".md": "text/markdown; charset=utf-8",
    ".tflite": "application/octet-stream",
}


def content_type_for(path: Path) -> str:
    ext = path.suffix.lower()
    if ext in EXT_CONTENT_TYPES:
        return EXT_CONTENT_TYPES[ext]
    guessed, _ = mimetypes.guess_type(path.name)
    return guessed or "application/octet-stream"


def cache_control_for(rel_posix: str) -> str:
    lower = rel_posix.lower()
    if lower == "version.json" or lower == "version-beta.json" or lower.endswith(".apk") or lower.endswith(".apks"):
        return "no-cache, no-store, must-revalidate"
    if (
        lower.endswith(".html")
        or lower == "firebase-config.js"
        or lower == "version.txt"
        or lower == "instalar_locksuite.bat"
        or (lower.startswith("installer/") and lower.endswith((".html", ".js", ".css", ".json")))
        or (lower.startswith("presets/") and lower.endswith((".html", ".js", ".css", ".json")))
    ):
        return "no-cache, must-revalidate"
    return "public, max-age=300"


def iter_public_files(root: Path) -> list[tuple[Path, str]]:
    out: list[tuple[Path, str]] = []
    for path in sorted(root.rglob("*")):
        if not path.is_file():
            continue
        rel = path.relative_to(root)
        # Misma regla de firebase.json (`ignore: ["firebase.json", "**/.*", "**/node_modules/**"]`)
        if any(part.startswith(".") or part == "node_modules" for part in rel.parts):
            continue
        if rel.as_posix() == "firebase.json":
            continue
        out.append((path, rel.as_posix()))
    return out


def prune_stale_objects(client, bucket: str, valid_keys: set[str], dry_run: bool = False) -> int:
    paginator = client.get_paginator("list_objects_v2")
    removed = 0
    for page in paginator.paginate(Bucket=bucket):
        for obj in page.get("Contents") or []:
            key = obj["Key"]
            if key not in valid_keys:
                tag = "DRY-RUN DELETE" if dry_run else "DELETE"
                print(f"  [{tag}] s3://{bucket}/{key}")
                if not dry_run:
                    client.delete_object(Bucket=bucket, Key=key)
                removed += 1
    return removed


def verify_panel_https(local_version_file: Path) -> None:
    expected = json.loads(local_version_file.read_text(encoding="utf-8-sig"))
    expected_code = int(expected.get("versionCode") or 0)

    checks = [
        f"{PANEL_ORIGIN}/",
        f"{PANEL_ORIGIN}/celular.html",
        f"{PANEL_ORIGIN}/tienda.html",
        f"{PANEL_ORIGIN}/dominios.html",
        f"{PANEL_ORIGIN}/installer/",
        f"{PANEL_ORIGIN}/presets/index.html",
    ]
    for url in checks:
        req = urllib.request.Request(url, headers={"User-Agent": "LockSuite-Panel-Verify/1.0"})
        with urllib.request.urlopen(req, timeout=20) as resp:
            if resp.status != 200:
                raise RuntimeError(f"GET {url} devolvió HTTP {resp.status}")

    ver_req = urllib.request.Request(
        f"{PANEL_ORIGIN}/version.json?t=verify",
        headers={"User-Agent": "LockSuite-Panel-Verify/1.0"},
    )
    with urllib.request.urlopen(ver_req, timeout=20) as resp:
        remote = json.loads(resp.read().decode("utf-8"))
    if int(remote.get("versionCode") or 0) != expected_code:
        raise RuntimeError(
            f"{PANEL_ORIGIN}/version.json desincronizado: remoto {remote.get('versionCode')} != {expected_code}"
        )
    print(f"[OK] Panel HTTPS verificado en {PANEL_ORIGIN}/ (+ celular/tienda/dominios/installer/presets, versionCode={expected_code})")


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(line_buffering=True)

    parser = argparse.ArgumentParser(description="Sincroniza admin-backend/public hacia Cloudflare R2 locksuite-panel")
    parser.add_argument("--config", type=Path, default=DEFAULT_CONFIG_PATH)
    parser.add_argument("--bucket", default="locksuite-panel")
    parser.add_argument("--prune", action="store_true", help="Elimina objetos en R2 que ya no existen localmente")
    parser.add_argument("--verify-https", action="store_true")
    parser.add_argument("--force", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    cfg = load_ota_r2_config(args.config)
    client = make_r2_client(cfg)
    files = iter_public_files(PUBLIC_DIR)

    print(f"Sincronizando panel completo ({len(files)} archivos) -> s3://{args.bucket} ({PANEL_ORIGIN})")
    uploaded = 0
    skipped = 0
    valid_keys: set[str] = set()
    for path, key in files:
        valid_keys.add(key)
        if upload_file_if_changed(
            client=client,
            bucket=args.bucket,
            key=key,
            local_path=path,
            content_type=content_type_for(path),
            cache_control=cache_control_for(key),
            force=args.force,
            dry_run=args.dry_run,
        ):
            uploaded += 1
        else:
            skipped += 1

    removed = prune_stale_objects(client, args.bucket, valid_keys, dry_run=args.dry_run) if args.prune else 0
    print(f"\n[OK] Sync Panel R2 completo: {uploaded} subido(s), {skipped} sin cambios, {removed} eliminado(s).")
    if args.verify_https and not args.dry_run:
        verify_panel_https(PUBLIC_DIR / "version.json")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
