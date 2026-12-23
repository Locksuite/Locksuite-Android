#!/usr/bin/env python3
"""
Herramienta de liberación y limpieza de servidores LockSuite hacia cuota gratuita ($0/mes).

Modos:
  --dry-run                (default) Simula y muestra cuánto espacio/egress se libera.
  --apply-safe             Etapa 1 (SEGURA HOY sin romper los 40 equipos en <= 0.7.29):
                             1. Activa auroraStore/meta/disableLegacyDeviceSync = true (corta ~10.8 GB/mes egress).
                             2. Limpia copias residuales devices/<id>/apps y info/apps en equipos que ya tienen deviceApps/<id>.
                             3. Purga paquetes extra no-catálogo de auroraStore/packages y sus archivos aurora/ en GCS
                                (preserva globalSettings/playStore/apps, playStoreExtras, storeApps, Android Auto y custom).
                             4. Borra versiones viejas no activas de Firebase Hosting (conserva las últimas 5).
  --purge-all-non-custom   Etapa 2 (SOLO DESPUÉS de promover 0.7.30+ a estable y actualizar la flota):
                             Borra todos los binarios aurora/ en GCS y auroraStore/packages salvo primarySource == "custom".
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
HOSTING_SITE = "locksuite-nueva"
ANDROID_AUTO_KEY = "com_google_android_projection_gearhead"
KEEP_HOSTING_VERSIONS = 5


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def get_google_token() -> str:
    sa = json.loads(SA_PATH.read_text(encoding="utf-8"))
    pk = load_pem_private_key(sa["private_key"].encode("utf-8"), password=None)
    now = int(time.time())
    hdr = b64url(json.dumps({"alg": "RS256", "typ": "JWT"}).encode("utf-8"))
    claims = {
        "iss": sa["client_email"],
        "scope": "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/firebase.database",
        "aud": sa["token_uri"],
        "iat": now,
        "exp": now + 3600,
    }
    sig_input = f"{hdr}.{b64url(json.dumps(claims).encode('utf-8'))}".encode("ascii")
    sig = pk.sign(sig_input, padding.PKCS1v15(), hashes.SHA256())
    jwt_tok = f"{sig_input.decode('ascii')}.{b64url(sig)}"
    r = requests.post(
        sa["token_uri"],
        data={"grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer", "assertion": jwt_tok},
        timeout=30,
    )
    r.raise_for_status()
    return r.json()["access_token"]


def pkg_key(raw: str) -> str:
    return raw.strip().replace(".", "_")


def list_gcs_aurora(hdr: dict[str, str]) -> list[dict[str, Any]]:
    items: list[dict[str, Any]] = []
    page_token: str | None = None
    while True:
        params: dict[str, str] = {"prefix": "aurora/", "maxResults": "1000"}
        if page_token:
            params["pageToken"] = page_token
        r = requests.get(f"https://storage.googleapis.com/storage/v1/b/{GCS_BUCKET}/o", headers=hdr, params=params, timeout=30)
        r.raise_for_status()
        data = r.json()
        items.extend(data.get("items") or [])
        page_token = data.get("nextPageToken")
        if not page_token:
            break
    return items


def collect_keep_keys_stage1(play_apps: dict[str, Any], devices: dict[str, Any], store_apps: dict[str, Any], aurora_pkgs: dict[str, Any]) -> set[str]:
    keep: set[str] = {ANDROID_AUTO_KEY}
    for k, v in (play_apps or {}).items():
        if isinstance(v, dict) and str(v.get("status") or "enabled").lower() != "blocked":
            keep.add(pkg_key(v.get("packageName") or k))
    for k, v in (store_apps or {}).items():
        if isinstance(v, dict):
            keep.add(pkg_key(v.get("packageName") or k))
    for dev in (devices or {}).values():
        if not isinstance(dev, dict):
            continue
        for ek, ev in (dev.get("playStoreExtras") or {}).items():
            if isinstance(ev, dict) and str(ev.get("status") or "enabled").lower() != "blocked":
                keep.add(pkg_key(ev.get("packageName") or ek))
    for k, v in (aurora_pkgs or {}).items():
        if isinstance(v, dict) and v.get("primarySource") == "custom":
            keep.add(k)
    return keep


def collect_keep_paths(aurora_pkgs: dict[str, Any], keep_keys: set[str], store_apps: dict[str, Any]) -> set[str]:
    keep_paths: set[str] = set()
    for k in keep_keys:
        entry = aurora_pkgs.get(k)
        if not isinstance(entry, dict):
            continue
        for v in (entry.get("variants") or {}).values():
            if not isinstance(v, dict):
                continue
            sp = v.get("storagePath")
            if isinstance(sp, str) and sp.startswith("aurora/"):
                keep_paths.add(sp)
            u = v.get("apkUrl")
            if isinstance(u, str) and "aurora/" in u:
                keep_paths.add(u[u.index("aurora/"):])
    for s in (store_apps or {}).values():
        if not isinstance(s, dict):
            continue
        u = s.get("apkUrl")
        if isinstance(u, str) and "aurora/" in u:
            keep_paths.add(u[u.index("aurora/"):])
    return keep_paths


def main() -> int:
    parser = argparse.ArgumentParser(description="Limpieza de servidores LockSuite post-Camino A")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--dry-run", action="store_true", help="Solo simular (default)")
    group.add_argument("--apply-safe", action="store_true", help="Etapa 1 segura (preserva catálogo global para <= 0.7.29)")
    group.add_argument("--purge-all-non-custom", action="store_true", help="Etapa 2 total (SOLO tras actualizar flota a 0.7.30+)")
    args = parser.parse_args()

    mode = "stage2" if args.purge_all_non_custom else ("stage1" if args.apply_safe else "dry")
    apply = mode in ("stage1", "stage2")

    tok = get_google_token()
    hdr = {"Authorization": f"Bearer {tok}"}

    play_apps = requests.get(f"{RTDB_URL}/globalSettings/playStore/apps.json", headers=hdr, timeout=20).json() or {}
    devices = requests.get(f"{RTDB_URL}/devices.json", headers=hdr, timeout=30).json() or {}
    dev_apps_keys = set((requests.get(f"{RTDB_URL}/deviceApps.json?shallow=true", headers=hdr, timeout=20).json() or {}).keys())
    store_apps = requests.get(f"{RTDB_URL}/storeApps.json", headers=hdr, timeout=20).json() or {}
    aurora_pkgs = requests.get(f"{RTDB_URL}/auroraStore/packages.json", headers=hdr, timeout=20).json() or {}
    gcs_items = list_gcs_aurora(hdr)

    # 1. Nested devices/<id>/apps cleanup (only if deviceApps/<id> already exists)
    nested_apps_devs = [
        did for did, d in devices.items()
        if isinstance(d, dict) and did in dev_apps_keys and (d.get("apps") or ((d.get("info") or {}).get("apps")))
    ]

    # 2. GCS & auroraStore/packages cleanup
    if mode == "stage2":
        keep_keys = {k for k, v in aurora_pkgs.items() if isinstance(v, dict) and v.get("primarySource") == "custom"}
    else:
        keep_keys = collect_keep_keys_stage1(play_apps, devices, store_apps, aurora_pkgs)

    del_pkg_keys = sorted([k for k in aurora_pkgs.keys() if k not in keep_keys])
    keep_paths = collect_keep_paths(aurora_pkgs, keep_keys, store_apps)
    del_gcs = [it for it in gcs_items if it["name"] not in keep_paths]
    del_gcs_bytes = sum(int(it.get("size", 0)) for it in del_gcs)
    keep_gcs_bytes = sum(int(it.get("size", 0)) for it in gcs_items if it["name"] in keep_paths)

    # 3. Firebase Hosting old versions (keep latest KEEP_HOSTING_VERSIONS + active release)
    rel_resp = requests.get(f"https://firebasehosting.googleapis.com/v1beta1/sites/{HOSTING_SITE}/releases?pageSize=10", headers=hdr, timeout=20).json()
    active_names = {r["version"]["name"] for r in rel_resp.get("releases", []) if isinstance(r.get("version"), dict) and r["version"].get("name")}
    hv_resp = requests.get(f"https://firebasehosting.googleapis.com/v1beta1/sites/{HOSTING_SITE}/versions?pageSize=100", headers=hdr, timeout=20).json()
    live_versions = [v for v in hv_resp.get("versions", []) if v.get("status") != "DELETED"]
    live_versions.sort(key=lambda v: v.get("finalizeTime") or v.get("createTime") or "", reverse=True)
    keep_hosting = set(active_names)
    for v in live_versions[:KEEP_HOSTING_VERSIONS]:
        keep_hosting.add(v["name"])
    del_hosting = [v for v in live_versions if v["name"] not in keep_hosting]
    del_hosting_bytes = sum(int(v.get("versionBytes", 0)) for v in del_hosting)
    keep_hosting_bytes = sum(int(v.get("versionBytes", 0)) for v in live_versions if v["name"] in keep_hosting)

    print(f"=== PLAN DE LIMPIEZA ({mode.upper()}) ===")
    print(f"  disableLegacyDeviceSync -> true (corta ~10.8 GB/mes egress)")
    print(f"  RTDB devices/<id>/apps residuales (con deviceApps ya migrado): {len(nested_apps_devs)} equipos")
    print(f"  auroraStore/packages: conservar {len(keep_keys)}, eliminar {len(del_pkg_keys)} -> {del_pkg_keys}")
    print(f"  GCS aurora/: eliminar {len(del_gcs)} objs ({del_gcs_bytes/1e9:.3f} GB), conservar {keep_gcs_bytes/1e9:.3f} GB")
    print(f"  Hosting versions: eliminar {len(del_hosting)} ({del_hosting_bytes/(1024**2):.1f} MiB), conservar {len(keep_hosting)} ({keep_hosting_bytes/(1024**2):.1f} MiB)")

    if not apply:
        print("\n[DRY-RUN] No se modificó nada. Usá --apply-safe (Etapa 1) o --purge-all-non-custom (Etapa 2).")
        return 0

    # Apply 1: disableLegacyDeviceSync
    r = requests.patch(f"{RTDB_URL}/auroraStore/meta.json", headers=hdr, json={"disableLegacyDeviceSync": True}, timeout=20)
    r.raise_for_status()
    print("[OK] auroraStore/meta/disableLegacyDeviceSync = true")

    # Apply 2: clean residual nested /apps in devices/
    if nested_apps_devs:
        patch_devs: dict[str, Any] = {}
        for did in nested_apps_devs:
            patch_devs[f"{did}/apps"] = None
            patch_devs[f"{did}/info/apps"] = None
        r = requests.patch(f"{RTDB_URL}/devices.json", headers=hdr, json=patch_devs, timeout=30)
        r.raise_for_status()
        print(f"[OK] Limpiados nodos /apps duplicados en {len(nested_apps_devs)} equipos.")

    # Apply 3: delete obsolete GCS objects & RTDB auroraStore/packages entries
    for it in del_gcs:
        enc = urllib.parse.quote(it["name"], safe="")
        dr = requests.delete(f"https://storage.googleapis.com/storage/v1/b/{GCS_BUCKET}/o/{enc}", headers=hdr, timeout=30)
        if dr.status_code not in (200, 204, 404):
            print(f"[WARN] No se pudo borrar {it['name']}: HTTP {dr.status_code}")
    if del_pkg_keys:
        patch_pkgs = {k: None for k in del_pkg_keys}
        r = requests.patch(f"{RTDB_URL}/auroraStore/packages.json", headers=hdr, json=patch_pkgs, timeout=20)
        r.raise_for_status()
    print(f"[OK] GCS limpiado ({len(del_gcs)} objetos, {del_gcs_bytes/1e9:.3f} GB liberados) y {len(del_pkg_keys)} entradas RTDB eliminadas.")

    # Apply 4: delete old Hosting versions
    deleted_hv = 0
    for v in del_hosting:
        dr = requests.delete(f"https://firebasehosting.googleapis.com/v1beta1/{v['name']}", headers=hdr, timeout=20)
        if dr.status_code in (200, 204):
            deleted_hv += 1
        else:
            print(f"[WARN] Hosting {v['name']} -> HTTP {dr.status_code}")
    print(f"[OK] Hosting limpiado: {deleted_hv}/{len(del_hosting)} versiones antiguas eliminadas ({del_hosting_bytes/(1024**2):.1f} MiB).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
