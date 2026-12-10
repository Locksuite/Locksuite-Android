#!/usr/bin/env python3
"""
Espeja en Cloudflare R2 (`locksuite-store`, servido en https://store.locksuite.download)
los artefactos activos `aurora/` de `auroraStore/packages` (y referencias opcionales en
`storeApps`) que hoy viven en GCS (`locksuite-nueva-store-apks`).

Deduplica por tamaño + SHA-256 sin re-subir objetos idénticos, y con `--prune` elimina de R2
únicamente objetos huérfanos bajo `aurora/` (sin tocar `classic/`).

Uso:
  python tools/sync_store_r2.py --dry-run
  python tools/sync_store_r2.py --prune
  python tools/sync_store_r2.py --prune --verify-https
"""
from __future__ import annotations

import argparse
import hashlib
import os
import sys
import tempfile
import time
import urllib.request
from pathlib import Path
from typing import Any

import requests

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
DEFAULT_CONFIG_PATH = REPO_ROOT / "admin-backend" / ".r2_backup_config.json"
DEFAULT_SA_PATH = REPO_ROOT / "admin-backend" / "locksuite-nueva-firebase-adminsdk-fbsvc-dac7996bff.json"
RTDB_URL = "https://locksuite-nueva-default-rtdb.firebaseio.com"
GCS_ORIGIN = "https://storage.googleapis.com/locksuite-nueva-store-apks"
STORE_PUBLIC_ORIGIN = "https://store.locksuite.download"

if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from backup_locksuite import get_firebase_access_token, make_r2_client, sha256_file  # noqa: E402
from sync_ota_r2 import (  # noqa: E402
    _head_object_or_none,
    _lowercase_meta,
    load_ota_r2_config,
)


def _extract_aurora_path(variant: dict[str, Any], pkg_key: str, var_key: str) -> str | None:
    sp = str(variant.get("storagePath") or "").strip()
    if sp.startswith("aurora/"):
        return sp
    apk_url = str(variant.get("apkUrl") or "").strip()
    idx = apk_url.find("aurora/")
    if idx >= 0:
        return apk_url[idx:].split("?", 1)[0]
    vc = variant.get("versionCode")
    if pkg_key and var_key and vc:
        ext = "apk" if variant.get("bundleFormat") == "apk" else "apks"
        return f"aurora/{pkg_key}/{vc}_{var_key}.{ext}"
    return None


def _get_token_with_retry(sa_path: Path, attempts: int = 3) -> str:
    last_err: Exception | None = None
    for idx in range(attempts):
        try:
            return get_firebase_access_token(sa_path)
        except Exception as exc:
            last_err = exc
            if idx < attempts - 1:
                time.sleep(2 * (idx + 1))
    assert last_err is not None
    raise last_err


def collect_active_aurora_objects(sa_path: Path) -> dict[str, dict[str, Any]]:
    token = _get_token_with_retry(sa_path)
    headers = {"Authorization": f"Bearer {token}"}
    pkgs_resp = requests.get(f"{RTDB_URL}/auroraStore/packages.json", headers=headers, timeout=45)
    pkgs_resp.raise_for_status()
    pkgs = pkgs_resp.json() or {}

    store_resp = requests.get(f"{RTDB_URL}/storeApps.json", headers=headers, timeout=45)
    store_resp.raise_for_status()
    store_apps = store_resp.json() or {}

    active: dict[str, dict[str, Any]] = {}
    for pkg_key, pkg_obj in pkgs.items():
        if not isinstance(pkg_obj, dict):
            continue
        variants = pkg_obj.get("variants")
        if not isinstance(variants, dict):
            continue
        for v_key, variant in variants.items():
            if not isinstance(variant, dict):
                continue
            sp = _extract_aurora_path(variant, pkg_key, v_key)
            if not sp or not sp.startswith("aurora/"):
                continue
            active[sp] = {
                "sizeBytes": int(variant.get("sizeBytes") or 0),
                "sha256": str(variant.get("sha256") or "").strip().lower(),
                "contentType": (
                    "application/vnd.android.package-archive"
                    if sp.endswith(".apk")
                    else "application/zip"
                ),
            }

    for app in store_apps.values():
        if not isinstance(app, dict):
            continue
        for field in ("storagePath", "apkUrl"):
            val = str(app.get(field) or "").strip()
            idx = val.find("aurora/")
            if idx >= 0:
                sp = val[idx:].split("?", 1)[0]
                if sp not in active:
                    active[sp] = {
                        "sizeBytes": int(app.get("sizeBytes") or 0),
                        "sha256": str(app.get("sha256") or "").strip().lower(),
                        "contentType": (
                            "application/vnd.android.package-archive"
                            if sp.endswith(".apk")
                            else "application/zip"
                        ),
                    }
    return active


def _download_from_gcs(object_path: str, dest_path: Path, expected_sha: str) -> tuple[int, str]:
    url = f"{GCS_ORIGIN}/{object_path}"
    h = hashlib.sha256()
    total = 0
    with requests.get(url, stream=True, timeout=(20, 180)) as resp:
        resp.raise_for_status()
        with dest_path.open("wb") as out_f:
            for chunk in resp.iter_content(chunk_size=1024 * 256):
                if chunk:
                    out_f.write(chunk)
                    h.update(chunk)
                    total += len(chunk)
    actual_sha = h.hexdigest()
    if expected_sha and actual_sha != expected_sha:
        raise RuntimeError(f"SHA-256 no coincide para {object_path}: {actual_sha} != {expected_sha}")
    return total, actual_sha


def _prune_aurora_prefix(client: Any, bucket: str, keep_keys: set[str], dry_run: bool = False) -> int:
    paginator = client.get_paginator("list_objects_v2")
    removed = 0
    for page in paginator.paginate(Bucket=bucket, Prefix="aurora/"):
        for obj in page.get("Contents") or []:
            key = obj["Key"]
            if key not in keep_keys:
                if dry_run:
                    print(f"  [DRY-RUN PRUNE] s3://{bucket}/{key}")
                else:
                    print(f"  [PRUNE] s3://{bucket}/{key}")
                    client.delete_object(Bucket=bucket, Key=key)
                removed += 1
    return removed


def _verify_sample_https(keys: list[str]) -> None:
    sample = keys[:3]
    for k in sample:
        url = f"{STORE_PUBLIC_ORIGIN}/{k}"
        req = urllib.request.Request(url, method="HEAD", headers={"User-Agent": "LockSuite-Store-Sync/1.0"})
        with urllib.request.urlopen(req, timeout=20) as resp:
            if resp.status not in (200, 206):
                raise RuntimeError(f"Verificación HTTPS falló en {url}: HTTP {resp.status}")
            print(f"  [HTTPS OK] {url} -> HTTP {resp.status}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Espeja binarios activos aurora/ desde GCS hacia R2 locksuite-store.")
    parser.add_argument("--config", type=Path, default=DEFAULT_CONFIG_PATH)
    parser.add_argument("--sa", type=Path, default=DEFAULT_SA_PATH)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--prune", action="store_true")
    parser.add_argument("--force", action="store_true")
    parser.add_argument("--verify-https", action="store_true")
    args = parser.parse_args()

    cfg = load_ota_r2_config(args.config)
    store_bucket = (os.environ.get("R2_STORE_BUCKET") or cfg.get("store_bucket") or "locksuite-store").strip()
    if not store_bucket:
        raise RuntimeError("No hay store_bucket configurado para R2.")

    active = collect_active_aurora_objects(args.sa)
    print(f"Artefactos activos aurora/ en RTDB: {len(active)}")

    client = make_r2_client(cfg)
    uploaded = 0
    skipped = 0
    bytes_transferred = 0

    with tempfile.TemporaryDirectory(prefix="locksuite_store_r2_") as tmpdir:
        tmp_root = Path(tmpdir)
        for idx, (object_path, info) in enumerate(sorted(active.items()), 1):
            head = None if args.force else _head_object_or_none(client, store_bucket, object_path)
            meta = _lowercase_meta(head)
            remote_size = head.get("ContentLength") if head else None
            expected_size = info["sizeBytes"]
            expected_sha = info["sha256"]

            size_ok = head is not None and (expected_size <= 0 or remote_size == expected_size)
            sha_ok = bool(meta.get("sha256")) and (not expected_sha or meta.get("sha256") == expected_sha)
            if not args.force and size_ok and sha_ok:
                skipped += 1
                continue

            if args.dry_run:
                print(f"  [DRY-RUN COPY {idx}/{len(active)}] {object_path} ({expected_size:,} bytes)")
                uploaded += 1
                continue

            local_file = tmp_root / Path(object_path).name
            print(f"  [COPY {idx}/{len(active)}] {object_path}...")
            dl_size, dl_sha = _download_from_gcs(object_path, local_file, expected_sha)
            client.upload_file(
                str(local_file),
                store_bucket,
                object_path,
                ExtraArgs={
                    "ContentType": info["contentType"],
                    "CacheControl": "public, max-age=31536000, immutable",
                    "Metadata": {"sha256": dl_sha or sha256_file(local_file)},
                },
            )
            local_file.unlink(missing_ok=True)
            uploaded += 1
            bytes_transferred += dl_size

    pruned = _prune_aurora_prefix(client, store_bucket, set(active.keys()), dry_run=args.dry_run) if args.prune else 0
    if args.verify_https and not args.dry_run and active:
        _verify_sample_https(sorted(active.keys()))

    mb = bytes_transferred / (1024 * 1024)
    print(f"Listo store R2 ({store_bucket}): {uploaded} subidos ({mb:.1f} MB), {skipped} sin cambios, {pruned} podados.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
