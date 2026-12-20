#!/usr/bin/env python3
"""
Descarga las listas DNS oficiales de HaGeZi, las normaliza, comprime con gzip
y las publica en Cloudflare R2 (`locksuite-ota` -> https://ota.locksuite.download/hagezi/)
junto con `hagezi/manifest.json` para que los celulares las actualicen sin recompilar el APK.

Uso:
  python tools/sync_hagezi_r2.py --verify-https
  python tools/sync_hagezi_r2.py --if-stale-hours 24
  python tools/sync_hagezi_r2.py --dry-run
"""
from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import re
import sys
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
DEFAULT_CONFIG_PATH = REPO_ROOT / "admin-backend" / ".r2_backup_config.json"
PUBLIC_HAGEZI_ORIGIN = "https://ota.locksuite.download/hagezi"

if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from backup_locksuite import make_r2_client  # noqa: E402
from sync_ota_r2 import _head_object_or_none, _lowercase_meta, load_ota_r2_config  # noqa: E402

DOMAIN_RE = re.compile(
    r"^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+$"
)
WS_RE = re.compile(r"\s+")

# (id, archivo_upstream, min_dominios)
HAGEZI_LISTS: list[tuple[str, str, int]] = [
    ("light", "light-onlydomains.txt", 15_000),
    ("doh_bypass", "doh-vpn-proxy-bypass-onlydomains.txt", 500),
    ("nsfw", "nsfw-onlydomains.txt", 10_000),
    ("gambling", "gambling.mini-onlydomains.txt", 5_000),
    ("fake", "fake-onlydomains.txt", 1_000),
]

UPSTREAM_BASES: list[str] = [
    "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard",
    "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/wildcard",
]


def parse_host_line(raw_line: str) -> str | None:
    line = raw_line.split("#", 1)[0].strip()
    if not line or line.startswith("!"):
        return None
    parts = WS_RE.split(line)
    if not parts:
        return None
    domain = parts[-1].lower().strip()
    for prefix in ("||", "*.", "."):
        if domain.startswith(prefix):
            domain = domain[len(prefix):]
    domain = domain.split("^", 1)[0].split("/", 1)[0].rstrip(".")
    if domain in ("", "0.0.0.0", "127.0.0.1", "localhost"):
        return None
    return domain if DOMAIN_RE.match(domain) else None


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest().lower()


def fetch_upstream_text(filename: str) -> tuple[str, str]:
    last_err: Exception | None = None
    for base in UPSTREAM_BASES:
        url = f"{base}/{filename}"
        req = urllib.request.Request(url, headers={"User-Agent": "LockSuite-HaGeZi-Sync/1.0"})
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                if getattr(resp, "status", 200) != 200:
                    raise RuntimeError(f"HTTP {resp.status} desde {url}")
                raw = resp.read().decode("utf-8", errors="replace")
                return raw, url
        except Exception as exc:
            last_err = exc
            print(f"  [WARN] Falló {url}: {exc}")
    raise RuntimeError(f"No se pudo descargar {filename} desde ningún origen: {last_err}")


def normalize_domains(raw_text: str) -> tuple[bytes, int]:
    seen: set[str] = set()
    ordered: list[str] = []
    for line in raw_text.splitlines():
        d = parse_host_line(line)
        if d and d not in seen:
            seen.add(d)
            ordered.append(d)
    normalized = ("\n".join(ordered) + "\n").encode("utf-8")
    return normalized, len(ordered)


def is_remote_manifest_fresh(client: Any, bucket: str, max_age_hours: float) -> bool:
    if max_age_hours <= 0:
        return False
    try:
        resp = client.get_object(Bucket=bucket, Key="hagezi/manifest.json")
        data = json.loads(resp["Body"].read().decode("utf-8"))
        updated_str = str(data.get("updatedAt") or "")
        lists = data.get("lists") or {}
        expected_ids = {item[0] for item in HAGEZI_LISTS}
        if not expected_ids.issubset(set(lists.keys())):
            return False
        if not updated_str:
            return False
        updated_dt = datetime.fromisoformat(updated_str.replace("Z", "+00:00"))
        age_hours = (datetime.now(timezone.utc) - updated_dt).total_seconds() / 3600.0
        return 0 <= age_hours < max_age_hours
    except Exception:
        return False


def upload_bytes_if_changed(
    client: Any,
    bucket: str,
    key: str,
    payload: bytes,
    content_type: str,
    cache_control: str,
    sha_hex: str,
    force: bool,
    dry_run: bool,
) -> bool:
    head = None if force else _head_object_or_none(client, bucket, key)
    meta = _lowercase_meta(head)
    if (
        not force
        and head is not None
        and meta.get("sha256") == sha_hex
        and head.get("ContentLength") == len(payload)
        and head.get("ContentType") == content_type
    ):
        print(f"  [SKIP] s3://{bucket}/{key} ({len(payload):,} bytes, sin cambios)")
        return False

    tag = "DRY-RUN UPLOAD" if dry_run else "UPLOAD"
    print(f"  [{tag}] s3://{bucket}/{key} ({len(payload):,} bytes)")
    if dry_run:
        return True

    client.put_object(
        Bucket=bucket,
        Key=key,
        Body=payload,
        ContentType=content_type,
        CacheControl=cache_control,
        Metadata={"sha256": sha_hex},
    )
    return True


def verify_public_manifest() -> None:
    url = f"{PUBLIC_HAGEZI_ORIGIN}/manifest.json?t=verify"
    req = urllib.request.Request(url, headers={"User-Agent": "LockSuite-HaGeZi-Verify/1.0"})
    with urllib.request.urlopen(req, timeout=20) as resp:
        if getattr(resp, "status", 200) != 200:
            raise RuntimeError(f"GET {url} devolvió HTTP {resp.status}")
        manifest = json.loads(resp.read().decode("utf-8"))
    lists = manifest.get("lists") or {}
    expected_ids = [item[0] for item in HAGEZI_LISTS]
    missing = [lid for lid in expected_ids if lid not in lists]
    if missing:
        raise RuntimeError(f"{url} incompleto; faltan listas: {missing}")
    summary = ", ".join(f"{lid}={lists[lid]['domains']}" for lid in expected_ids)
    print(f"\n[OK] HaGeZi HTTPS verificado ({url}): {summary}")


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(line_buffering=True)
    parser = argparse.ArgumentParser(description="Sincroniza listas HaGeZi con Cloudflare R2")
    parser.add_argument("--config", type=Path, default=DEFAULT_CONFIG_PATH)
    parser.add_argument("--if-stale-hours", type=float, default=0.0, help="Saltea si el manifest remoto es más nuevo que N horas")
    parser.add_argument("--force", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--verify-https", action="store_true")
    args = parser.parse_args()

    cfg = load_ota_r2_config(args.config)
    client = make_r2_client(cfg)
    bucket = cfg["ota_bucket"]

    if args.if_stale_hours > 0 and not args.force and is_remote_manifest_fresh(client, bucket, args.if_stale_hours):
        print(f"[SKIP] HaGeZi R2 manifest tiene menos de {args.if_stale_hours:.0f} h; no hace falta resincronizar.")
        if args.verify_https and not args.dry_run:
            verify_public_manifest()
        return 0

    print(f"Sincronizando listas HaGeZi -> s3://{bucket}/hagezi/ ({PUBLIC_HAGEZI_ORIGIN})")
    manifest_lists: dict[str, dict[str, Any]] = {}
    uploaded = 0

    for list_id, upstream_file, min_domains in HAGEZI_LISTS:
        print(f"  [GET] {list_id} ({upstream_file})...")
        raw_text, source_url = fetch_upstream_text(upstream_file)
        txt_bytes, count = normalize_domains(raw_text)
        if count < min_domains:
            raise RuntimeError(
                f"Lista {list_id} desde {source_url} tiene muy pocos dominios ({count} < {min_domains}). Abortando."
            )
        txt_sha = sha256_bytes(txt_bytes)
        gz_bytes = gzip.compress(txt_bytes, compresslevel=9, mtime=0)
        gz_sha = sha256_bytes(gz_bytes)
        key = f"hagezi/{list_id}.txt.gz"
        if upload_bytes_if_changed(
            client=client,
            bucket=bucket,
            key=key,
            payload=gz_bytes,
            content_type="application/gzip",
            cache_control="public, max-age=3600",
            sha_hex=gz_sha,
            force=args.force,
            dry_run=args.dry_run,
        ):
            uploaded += 1

        manifest_lists[list_id] = {
            "url": f"{PUBLIC_HAGEZI_ORIGIN}/{list_id}.txt.gz",
            "sha256": txt_sha,
            "gzSha256": gz_sha,
            "domains": count,
            "bytes": len(txt_bytes),
            "gzBytes": len(gz_bytes),
        }

    manifest_obj = {
        "version": 1,
        "updatedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "lists": manifest_lists,
    }
    manifest_bytes = (json.dumps(manifest_obj, indent=2) + "\n").encode("utf-8")
    manifest_sha = sha256_bytes(manifest_bytes)
    if upload_bytes_if_changed(
        client=client,
        bucket=bucket,
        key="hagezi/manifest.json",
        payload=manifest_bytes,
        content_type="application/json; charset=utf-8",
        cache_control="no-cache, max-age=300",
        sha_hex=manifest_sha,
        force=args.force,
        dry_run=args.dry_run,
    ):
        uploaded += 1

    print(f"\n[OK] Sync HaGeZi completo ({len(manifest_lists)} listas, {uploaded} objeto(s) subido(s)).")
    if args.verify_https and not args.dry_run:
        verify_public_manifest()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
