#!/usr/bin/env python3
"""
Script de limpieza y migración única hacia cuota gratuita ($0/mes):
  1. Migra `devices/<id>/{apps,info/apps}` -> `deviceApps/<id>` en RTDB y elimina
     ambas copias duplicadas dentro de `devices/` (~5.18 MB -> ~0.36 MB).
  2. Purga paquetes extra no-catálogo de `auroraStore/packages` (salvo catálogo global,
     playStoreExtras, storeApps, Android Auto, custom y activos con demandSyncedAt < 48h)
     y borra artefactos `aurora/` no referenciados en GCS (`locksuite-nueva-store-apks`).

Uso:
  python tools/migrate_free_tier_cleanup.py              # solo simulación (dry-run)
  python tools/migrate_free_tier_cleanup.py --store-only # simula solo limpieza GCS/auroraStore
  python tools/migrate_free_tier_cleanup.py --apply      # ejecuta cambios reales
"""
from __future__ import annotations

import argparse
import base64
import json
import sys
import time
import urllib.parse
from pathlib import Path
from typing import Any

import requests
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding
from cryptography.hazmat.primitives.serialization import load_pem_private_key

REPO_ROOT = Path(__file__).resolve().parent.parent
SA_PATH = REPO_ROOT / "admin-backend" / "locksuite-nueva-firebase-adminsdk-fbsvc-dac7996bff.json"
RTDB_URL = "https://locksuite-nueva-default-rtdb.firebaseio.com"
GCS_BUCKET = "locksuite-nueva-store-apks"
DEMAND_TTL_MS = 48 * 3600 * 1000
ANDROID_AUTO_KEY = "com_google_android_projection_gearhead"


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def get_google_token(sa_path: Path, attempts: int = 3) -> str:
    sa = json.loads(sa_path.read_text(encoding="utf-8"))
    pk = load_pem_private_key(sa["private_key"].encode("utf-8"), password=None)
    last_err: Exception | None = None
    for idx in range(attempts):
        try:
            now = int(time.time())
            hdr = b64url(json.dumps({"alg": "RS256", "typ": "JWT"}).encode("utf-8"))
            claims = {
                "iss": sa["client_email"],
                "scope": (
                    "https://www.googleapis.com/auth/userinfo.email "
                    "https://www.googleapis.com/auth/firebase.database "
                    "https://www.googleapis.com/auth/devstorage.full_control"
                ),
                "aud": sa["token_uri"],
                "iat": now,
                "exp": now + 3600,
            }
            payload = b64url(json.dumps(claims).encode("utf-8"))
            sig_input = f"{hdr}.{payload}".encode("ascii")
            sig = pk.sign(sig_input, padding.PKCS1v15(), hashes.SHA256())
            jwt_tok = f"{hdr}.{payload}.{b64url(sig)}"
            r = requests.post(
                sa["token_uri"],
                data={"grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer", "assertion": jwt_tok},
                timeout=30,
            )
            r.raise_for_status()
            return r.json()["access_token"]
        except Exception as exc:
            last_err = exc
            if idx < attempts - 1:
                time.sleep(2 * (idx + 1))
    assert last_err is not None
    raise last_err


def list_gcs_aurora_objects(headers: dict[str, str]) -> list[dict[str, Any]]:
    items: list[dict[str, Any]] = []
    page_token: str | None = None
    while True:
        params: dict[str, str] = {"prefix": "aurora/", "maxResults": "1000"}
        if page_token:
            params["pageToken"] = page_token
        url = f"https://storage.googleapis.com/storage/v1/b/{GCS_BUCKET}/o"
        resp = requests.get(url, headers=headers, params=params, timeout=45)
        resp.raise_for_status()
        data = resp.json()
        items.extend(data.get("items") or [])
        page_token = data.get("nextPageToken")
        if not page_token:
            break
    return items


def pkg_key(pkg: str) -> str:
    return pkg.strip().replace(".", "_")


def collect_keep_keys(rtdb_root: dict[str, Any], now_ms: int) -> set[str]:
    keep: set[str] = set()
    blocked: set[str] = set()

    gs = (rtdb_root.get("globalSettings") or {})
    play_apps = ((gs.get("playStore") or {}).get("apps") or {})
    for k, entry in play_apps.items():
        if not isinstance(entry, dict):
            continue
        pk = pkg_key(entry.get("packageName") or k)
        if str(entry.get("status") or "enabled").strip().lower() == "blocked":
            blocked.add(pk)
        else:
            keep.add(pk)

    wl_custom = ((gs.get("whitelist") or {}).get("customApps") or {})
    for k, entry in wl_custom.items():
        if isinstance(entry, dict) and entry.get("state") == "block":
            blocked.add(pkg_key(entry.get("packageName") or k))

    for dev in (rtdb_root.get("devices") or {}).values():
        if not isinstance(dev, dict):
            continue
        for k, entry in (dev.get("playStoreExtras") or {}).items():
            if not isinstance(entry, dict):
                continue
            if str(entry.get("status") or "enabled").strip().lower() != "blocked":
                keep.add(pkg_key(entry.get("packageName") or k))

    if ANDROID_AUTO_KEY not in blocked:
        keep.add(ANDROID_AUTO_KEY)

    aurora_pkgs = ((rtdb_root.get("auroraStore") or {}).get("packages") or {})
    for k, entry in aurora_pkgs.items():
        if not isinstance(entry, dict):
            continue
        if entry.get("primarySource") == "custom":
            keep.add(k)
        ts = int(entry.get("demandSyncedAt") or 0)
        if ts > 0 and now_ms - ts < DEMAND_TTL_MS:
            keep.add(k)

    return keep


def main() -> int:
    parser = argparse.ArgumentParser(description="Limpia caché no-catálogo de GCS y migra apps a deviceApps/<id>.")
    parser.add_argument("--apply", action="store_true", help="Aplica los borrados y escrituras reales (si se omite, solo dry-run).")
    parser.add_argument("--store-only", action="store_true", help="Solo purga auroraStore/packages + GCS (omite migrar deviceApps).")
    args = parser.parse_args()

    token = get_google_token(SA_PATH)
    headers = {"Authorization": f"Bearer {token}"}

    print("1. Leyendo RTDB (devices, deviceApps, globalSettings, auroraStore, storeApps)...")
    def get_node(node: str) -> Any:
        r = requests.get(f"{RTDB_URL}/{node}.json", headers=headers, timeout=60)
        r.raise_for_status()
        return r.json()

    devices = get_node("devices") or {}
    device_apps = {} if args.store_only else (get_node("deviceApps") or {})
    global_settings = get_node("globalSettings") or {}
    aurora_pkgs = get_node("auroraStore/packages") or {}
    store_apps = get_node("storeApps") or {}

    # ── Parte A: Migrar devices/*/apps & info/apps -> deviceApps/* ──────────────
    migrated = 0
    cleaned_legacy = 0
    if not args.store_only:
        for dev_id, dev in devices.items():
            if not isinstance(dev, dict):
                continue
            apps = dev.get("apps")
            info_apps = (dev.get("info") or {}).get("apps") if isinstance(dev.get("info"), dict) else None
            payload = apps if isinstance(apps, dict) and apps else (info_apps if isinstance(info_apps, dict) and info_apps else None)
            if payload and not (isinstance(device_apps.get(dev_id), dict) and device_apps.get(dev_id)):
                print(f"  [MIGRATE] deviceApps/{dev_id} ({len(payload)} apps)")
                migrated += 1
                if args.apply:
                    r = requests.put(f"{RTDB_URL}/deviceApps/{dev_id}.json", headers=headers, json=payload, timeout=30)
                    r.raise_for_status()
            has_legacy = (apps is not None) or (info_apps is not None)
            if has_legacy:
                cleaned_legacy += 1
                print(f"  [CLEAN] devices/{dev_id}/apps & info/apps")
                if args.apply:
                    r1 = requests.delete(f"{RTDB_URL}/devices/{dev_id}/apps.json", headers=headers, timeout=30)
                    r1.raise_for_status()
                    r2 = requests.delete(f"{RTDB_URL}/devices/{dev_id}/info/apps.json", headers=headers, timeout=30)
                    r2.raise_for_status()
        print(f"Resumen RTDB: {migrated} copiados a deviceApps/, {cleaned_legacy} nodos legacy limpiados.")

    # ── Parte B: Podar paquetes no-catálogo en auroraStore/packages + GCS ──────
    now_ms = int(time.time() * 1000)
    keep_keys = collect_keep_keys(
        {"globalSettings": global_settings, "devices": devices, "auroraStore": {"packages": aurora_pkgs}},
        now_ms,
    )
    keep_paths: set[str] = set()
    prune_pkg_keys: list[str] = []

    for k, entry in aurora_pkgs.items():
        if not isinstance(entry, dict):
            continue
        if k not in keep_keys:
            prune_pkg_keys.append(k)
            continue
        for v_key, v in (entry.get("variants") or {}).items():
            if not isinstance(v, dict):
                continue
            sp = str(v.get("storagePath") or "").strip()
            if not sp and isinstance(v.get("apkUrl"), str) and f"aurora/{k}/" in v["apkUrl"]:
                sp = v["apkUrl"][v["apkUrl"].index(f"aurora/{k}/"):].split("?", 1)[0]
            if sp:
                keep_paths.add(sp)

    for app in store_apps.values():
        if not isinstance(app, dict):
            continue
        for f in ("storagePath", "apkUrl"):
            val = str(app.get(f) or "")
            if "aurora/" in val:
                keep_paths.add(val[val.index("aurora/"):].split("?", 1)[0])

    print(f"auroraStore/packages activos mantenidos: {len(keep_keys)} | a purgar: {len(prune_pkg_keys)}")
    for k in sorted(prune_pkg_keys):
        if args.apply:
            r = requests.delete(f"{RTDB_URL}/auroraStore/packages/{k}.json", headers=headers, timeout=30)
            r.raise_for_status()

    gcs_objs = list_gcs_aurora_objects(headers)
    total_gcs_bytes = sum(int(o.get("size") or 0) for o in gcs_objs)
    to_delete_objs = [o for o in gcs_objs if o.get("name") not in keep_paths]
    freed_bytes = sum(int(o.get("size") or 0) for o in to_delete_objs)
    remaining_bytes = total_gcs_bytes - freed_bytes

    print(
        f"GCS aurora/: {len(gcs_objs)} objetos ({total_gcs_bytes / (1024**3):.2f} GB) -> "
        f"borrar {len(to_delete_objs)} ({freed_bytes / (1024**3):.2f} GB), "
        f"quedan {len(gcs_objs) - len(to_delete_objs)} ({remaining_bytes / (1024**3):.2f} GB)."
    )
    if args.apply:
        for idx, o in enumerate(to_delete_objs, 1):
            name = o["name"]
            enc = urllib.parse.quote(name, safe="")
            r = requests.delete(f"https://storage.googleapis.com/storage/v1/b/{GCS_BUCKET}/o/{enc}", headers=headers, timeout=30)
            if r.status_code not in (200, 204, 404):
                r.raise_for_status()
            if idx % 25 == 0 or idx == len(to_delete_objs):
                print(f"  [GCS DEL {idx}/{len(to_delete_objs)}] {name}")

    mode = "APLICADO" if args.apply else "DRY-RUN (usar --apply para ejecutar)"
    print(f"Listo ({mode}).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
