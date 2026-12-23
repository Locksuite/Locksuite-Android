#!/usr/bin/env python3
"""
Sincroniza los binarios OTA y assets públicos hacia Cloudflare R2 (`locksuite-ota`,
servido públicamente en https://ota.locksuite.download) para eliminar el punto único
de fallo en Firebase Hosting / GitHub Releases.

Reutiliza `make_r2_client` y `sha256_file` de `tools/backup_locksuite.py`.

Uso:
  python tools/sync_ota_r2.py
  python tools/sync_ota_r2.py --sync-classic-github --verify-https
  python tools/sync_ota_r2.py --force
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

from botocore.exceptions import ClientError

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
PUBLIC_DIR = REPO_ROOT / "admin-backend" / "public"
DEFAULT_CONFIG_PATH = REPO_ROOT / "admin-backend" / ".r2_backup_config.json"
GITHUB_RELEASE_API = (
    "https://api.github.com/repos/Locksuite/Locksuite-Android/releases/tags/store-apks-v1"
)
PUBLIC_OTA_ORIGIN = "https://ota.locksuite.download"

# Modelos TFLite Apache-2.0 bajo demanda para Tiendas Seguras con IA (no van en el APK)
ML_MODELS: list[tuple[str, str, int, str, str]] = [
    (
        "ml/person_det_v1.tflite",
        "ml/person_det_v1.tflite",
        4_563_519,
        "2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b",
        "https://storage.googleapis.com/download.tensorflow.org/models/tflite/task_library/object_detection/android/lite-model_efficientdet_lite0_detection_metadata_1.tflite",
    ),
    (
        "ml/person_seg_v1.tflite",
        "ml/person_seg_v1.tflite",
        2_780_176,
        "ff36e24d40547fe9e645e2f4e8745d1876d6e38b332d39a82f0bf0f5d1d561b3",
        "https://storage.googleapis.com/mediapipe-models/image_segmenter/deeplab_v3/float32/1/deeplab_v3.tflite",
    ),
]

if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from backup_locksuite import make_r2_client, sha256_file  # noqa: E402

# (ruta_relativa_local, clave_r2, content_type, cache_control)
# Nota: subimos binarios primero y version.json / version.txt al FINAL para evitar descargas 404/viejas.
PUBLIC_OTA_FILES: list[tuple[str, str, str, str]] = [
    ("instalar_locksuite.bat", "instalar_locksuite.bat", "application/octet-stream", "public, max-age=300"),
    ("locksuite-latest.apk", "locksuite-latest.apk", "application/vnd.android.package-archive", "public, max-age=300"),
    ("locksuite-beta.apk", "locksuite-beta.apk", "application/vnd.android.package-archive", "public, max-age=300"),
    ("LockSuite_MDM.apk", "LockSuite_MDM.apk", "application/vnd.android.package-archive", "public, max-age=300"),
    ("LockSuite_Admin.apk", "LockSuite_Admin.apk", "application/vnd.android.package-archive", "public, max-age=300"),
    ("installer/apk/normal.apk", "installer/apk/normal.apk", "application/vnd.android.package-archive", "public, max-age=300"),
    ("wallpapers.apk", "wallpapers.apk", "application/vnd.android.package-archive", "public, max-age=3600"),
    ("FoxMessages.apk", "FoxMessages.apk", "application/vnd.android.package-archive", "public, max-age=3600"),
    ("FoxSearch.apk", "FoxSearch.apk", "application/vnd.android.package-archive", "public, max-age=3600"),
    ("version.txt", "version.txt", "text/plain; charset=utf-8", "no-cache, max-age=30"),
    ("version-beta.json", "version-beta.json", "application/json; charset=utf-8", "no-cache, max-age=30"),
    ("version.json", "version.json", "application/json; charset=utf-8", "no-cache, max-age=30"),
]


def load_ota_r2_config(config_path: Path) -> dict[str, str]:
    raw: dict[str, Any] = {}
    if config_path.exists():
        raw = json.loads(config_path.read_text(encoding="utf-8-sig"))

    account_id = (os.environ.get("R2_ACCOUNT_ID") or raw.get("account_id") or "").strip()
    ota_bucket = (os.environ.get("R2_OTA_BUCKET") or raw.get("ota_bucket") or "locksuite-ota").strip()
    store_bucket = (os.environ.get("R2_STORE_BUCKET") or raw.get("store_bucket") or "").strip()
    access_key = (os.environ.get("R2_OTA_ACCESS_KEY_ID") or raw.get("ota_access_key_id") or "").strip()
    secret_key = (os.environ.get("R2_OTA_SECRET_ACCESS_KEY") or raw.get("ota_secret_access_key") or "").strip()

    missing = [
        name
        for name, val in [
            ("account_id", account_id),
            ("ota_access_key_id", access_key),
            ("ota_secret_access_key", secret_key),
        ]
        if not val
    ]
    if missing:
        raise RuntimeError(
            "Faltan credenciales R2 OTA (" + ", ".join(missing) + ") en "
            f"{config_path} o variables de entorno R2_OTA_*."
        )

    return {
        "account_id": account_id,
        "ota_bucket": ota_bucket,
        "store_bucket": store_bucket,
        "access_key_id": access_key,
        "secret_access_key": secret_key,
    }


def _head_object_or_none(client: Any, bucket: str, key: str) -> dict[str, Any] | None:
    try:
        return client.head_object(Bucket=bucket, Key=key)
    except ClientError as exc:
        code = str(exc.response.get("Error", {}).get("Code", ""))
        status = exc.response.get("ResponseMetadata", {}).get("HTTPStatusCode")
        if status == 404 or code in ("404", "NoSuchKey", "NotFound"):
            return None
        raise


def _lowercase_meta(head: dict[str, Any] | None) -> dict[str, str]:
    if not head:
        return {}
    # Techloq / proxies pueden capitalizar encabezados x-amz-meta-* (ej. Sha256).
    return {k.lower(): str(v) for k, v in (head.get("Metadata") or {}).items()}


def upload_file_if_changed(
    client: Any,
    bucket: str,
    key: str,
    local_path: Path,
    content_type: str,
    cache_control: str,
    force: bool = False,
    dry_run: bool = False,
) -> bool:
    if not local_path.exists():
        print(f"  [WARN] No existe archivo local: {local_path}")
        return False

    local_sha = sha256_file(local_path)
    local_size = local_path.stat().st_size
    head = None if force else _head_object_or_none(client, bucket, key)
    meta = _lowercase_meta(head)
    remote_size = head.get("ContentLength") if head else None
    remote_ct = head.get("ContentType") if head else None

    if (
        not force
        and head is not None
        and meta.get("sha256") == local_sha
        and remote_size == local_size
        and remote_ct == content_type
    ):
        print(f"  [SKIP] s3://{bucket}/{key} ({local_size:,} bytes, sha256 igual)")
        return False

    action = "DRY-RUN UPLOAD" if dry_run else "UPLOAD"
    print(f"  [{action}] {local_path.name} -> s3://{bucket}/{key} ({local_size:,} bytes)")
    if dry_run:
        return True

    client.upload_file(
        str(local_path),
        bucket,
        key,
        ExtraArgs={
            "ContentType": content_type,
            "CacheControl": cache_control,
            "Metadata": {"sha256": local_sha},
        },
    )
    return True


def _fetch_classic_github_assets() -> list[dict[str, Any]]:
    req = urllib.request.Request(
        GITHUB_RELEASE_API,
        headers={"Accept": "application/vnd.github+json", "User-Agent": "LockSuite-OTA-Sync/1.0"},
    )
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            assets = data.get("assets") or []
            return [a for a in assets if str(a.get("name", "")).lower().endswith(".apk")]
    except Exception as api_err:
        print(f"  [INFO] GitHub API directa falló ({api_err}); intentando `gh release view`...")
        out = subprocess.check_output(
            [
                "gh",
                "release",
                "view",
                "store-apks-v1",
                "-R",
                "Locksuite/Locksuite-Android",
                "--json",
                "assets",
            ],
            text=True,
        )
        data = json.loads(out)
        assets = data.get("assets") or []
        return [
            {
                "name": a["name"],
                "size": a["size"],
                "digest": a.get("digest"),
                "browser_download_url": a.get("url")
                or f"https://github.com/Locksuite/Locksuite-Android/releases/download/store-apks-v1/{a['name']}",
            }
            for a in assets
            if str(a.get("name", "")).lower().endswith(".apk")
        ]


def sync_classic_github_apks(
    client: Any,
    target_buckets: list[str],
    force: bool = False,
    dry_run: bool = False,
) -> tuple[int, int]:
    assets = _fetch_classic_github_assets()
    print(f"\nEspejando Tienda Clásica (GitHub store-apks-v1): {len(assets)} APKs encontrados")
    uploaded = 0
    skipped = 0

    with tempfile.TemporaryDirectory(prefix="locksuite_classic_") as tmpdir:
        tmp_path = Path(tmpdir)
        for asset in assets:
            name = str(asset["name"])
            expected_size = int(asset.get("size") or 0)
            digest_raw = str(asset.get("digest") or "")
            expected_sha = digest_raw.removeprefix("sha256:") if digest_raw.startswith("sha256:") else ""
            dl_url = str(asset["browser_download_url"])
            key = f"classic/{name}"

            buckets_needing: list[str] = []
            for bucket in target_buckets:
                head = None if force else _head_object_or_none(client, bucket, key)
                meta = _lowercase_meta(head)
                size_ok = head is not None and head.get("ContentLength") == expected_size
                sha_ok = bool(meta.get("sha256")) and (not expected_sha or meta.get("sha256") == expected_sha)
                if not force and size_ok and sha_ok:
                    print(f"  [SKIP] s3://{bucket}/{key} ({expected_size:,} bytes)")
                else:
                    buckets_needing.append(bucket)

            if not buckets_needing:
                skipped += 1
                continue

            if dry_run:
                for bucket in buckets_needing:
                    print(f"  [DRY-RUN UPLOAD] {name} -> s3://{bucket}/{key} ({expected_size:,} bytes)")
                uploaded += len(buckets_needing)
                continue

            local_apk = tmp_path / name
            print(f"  [GET] Descargando {name} desde GitHub release...")
            req = urllib.request.Request(dl_url, headers={"User-Agent": "LockSuite-OTA-Sync/1.0"})
            with urllib.request.urlopen(req, timeout=120) as resp, open(local_apk, "wb") as out_f:
                while True:
                    chunk = resp.read(256 * 1024)
                    if not chunk:
                        break
                    out_f.write(chunk)

            for bucket in buckets_needing:
                if upload_file_if_changed(
                    client,
                    bucket=bucket,
                    key=key,
                    local_path=local_apk,
                    content_type="application/vnd.android.package-archive",
                    cache_control="public, max-age=3600",
                    force=force,
                    dry_run=False,
                ):
                    uploaded += 1
    return uploaded, skipped


def verify_public_https(expected_version_file: Path) -> None:
    def _verify_one(local_file: Path, remote_name: str) -> None:
        if not local_file.exists():
            return
        expected = json.loads(local_file.read_text(encoding="utf-8-sig"))
        expected_code = int(expected.get("versionCode") or 0)
        expected_sha = str(expected.get("sha256") or "").lower()
        url = f"{PUBLIC_OTA_ORIGIN}/{remote_name}?t=verify"
        req = urllib.request.Request(url, headers={"User-Agent": "LockSuite-OTA-Verify/1.0"})
        with urllib.request.urlopen(req, timeout=20) as resp:
            status = getattr(resp, "status", 200)
            if status != 200:
                raise RuntimeError(f"GET {url} devolvió HTTP {status}")
            remote = json.loads(resp.read().decode("utf-8"))

        remote_code = int(remote.get("versionCode") or 0)
        remote_sha = str(remote.get("sha256") or "").lower()
        if remote_code != expected_code or (expected_sha and remote_sha != expected_sha):
            raise RuntimeError(
                f"{url} desincronizado: remoto versionCode={remote_code} sha={remote_sha[:12]} "
                f"!= local versionCode={expected_code} sha={expected_sha[:12]}"
            )
        print(f"\n[OK] HTTPS verificado: {PUBLIC_OTA_ORIGIN}/{remote_name} versionCode={remote_code} sha256={remote_sha[:12]}...")

    _verify_one(expected_version_file, "version.json")
    _verify_one(expected_version_file.parent / "version-beta.json", "version-beta.json")


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(line_buffering=True)
    parser = argparse.ArgumentParser(description="Sincroniza archivos OTA de LockSuite con Cloudflare R2")
    parser.add_argument("--config", type=Path, default=DEFAULT_CONFIG_PATH)
    parser.add_argument("--sync-classic-github", action="store_true", help="Espeja APKs de GitHub store-apks-v1 en /classic/")
    parser.add_argument("--verify-https", action="store_true", help="Verifica https://ota.locksuite.download/version.json tras subir")
    parser.add_argument("--force", action="store_true", help="Re-subir aunque sha256 y tamaño coincidan")
    parser.add_argument("--dry-run", action="store_true", help="Simula sin subir objetos")
    args = parser.parse_args()

    cfg = load_ota_r2_config(args.config)
    client = make_r2_client(cfg)
    ota_bucket = cfg["ota_bucket"]

    print(f"Sincronizando OTA público -> Cloudflare R2 bucket `{ota_bucket}` ({PUBLIC_OTA_ORIGIN})")
    uploaded = 0
    skipped = 0
    for rel_path, key, content_type, cache_control in PUBLIC_OTA_FILES:
        changed = upload_file_if_changed(
            client=client,
            bucket=ota_bucket,
            key=key,
            local_path=PUBLIC_DIR / rel_path,
            content_type=content_type,
            cache_control=cache_control,
            force=args.force,
            dry_run=args.dry_run,
        )
        if changed:
            uploaded += 1
        else:
            skipped += 1

    if args.sync_classic_github:
        target_buckets = [ota_bucket]
        if cfg["store_bucket"] and cfg["store_bucket"] != ota_bucket:
            target_buckets.append(cfg["store_bucket"])
        c_up, c_skip = sync_classic_github_apks(
            client=client,
            target_buckets=target_buckets,
            force=args.force,
            dry_run=args.dry_run,
        )
        uploaded += c_up
        skipped += c_skip

    print("\nSincronizando modelos TFLite bajo demanda (Tiendas Seguras IA):")
    for rel_path, key, expected_size, expected_sha, source_url in ML_MODELS:
        local_path = PUBLIC_DIR / rel_path
        if not local_path.is_file() or local_path.stat().st_size != expected_size or sha256_file(local_path) != expected_sha:
            if args.dry_run:
                print(f"  [DRY-RUN GET] {source_url} -> {local_path}")
                uploaded += 1
                continue
            local_path.parent.mkdir(parents=True, exist_ok=True)
            print(f"  [GET] Descargando {rel_path} desde fuente oficial Google...")
            req = urllib.request.Request(source_url, headers={"User-Agent": "LockSuite-OTA-Sync/1.0"})
            tmp_path = local_path.with_suffix(".tmp")
            with urllib.request.urlopen(req, timeout=120) as resp, open(tmp_path, "wb") as out_f:
                while True:
                    chunk = resp.read(256 * 1024)
                    if not chunk:
                        break
                    out_f.write(chunk)
            actual_size = tmp_path.stat().st_size
            actual_sha = sha256_file(tmp_path)
            if actual_size != expected_size or actual_sha != expected_sha:
                tmp_path.unlink(missing_ok=True)
                raise RuntimeError(
                    f"Verificación fallida para {rel_path}: size={actual_size}/{expected_size} sha={actual_sha}"
                )
            tmp_path.replace(local_path)
        changed = upload_file_if_changed(
            client=client,
            bucket=ota_bucket,
            key=key,
            local_path=local_path,
            content_type="application/octet-stream",
            cache_control="public, max-age=86400",
            force=args.force,
            dry_run=args.dry_run,
        )
        if changed:
            uploaded += 1
        else:
            skipped += 1

    print(f"\n[OK] Sync OTA R2 completo: {uploaded} subido(s), {skipped} sin cambios.")
    if args.verify_https and not args.dry_run:
        verify_public_https(PUBLIC_DIR / "version.json")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
