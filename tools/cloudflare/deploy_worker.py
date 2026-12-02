#!/usr/bin/env python3
"""
Despliega los Workers de Cloudflare (`locksuite-store-proxy` y/o `locksuite-panel`)
usando la API REST v4, preservando bindings R2 y verificando dominios custom / salud HTTPS.

Uso:
  python tools/cloudflare/deploy_worker.py              # despliega store y panel
  python tools/cloudflare/deploy_worker.py --target store
  python tools/cloudflare/deploy_worker.py --target panel
"""
from __future__ import annotations

import argparse
import json
import os
import urllib.error
import urllib.request
import uuid
from dataclasses import dataclass
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parent.parent
CONFIG_PATH = REPO_ROOT / "admin-backend" / ".r2_backup_config.json"
DEFAULT_ZONE_NAME = "locksuite.download"


@dataclass(frozen=True)
class WorkerSpec:
    target_key: str
    worker_name: str
    script_path: Path
    r2_binding: str
    r2_bucket: str
    hostname: str
    health_path: str


WORKERS: dict[str, WorkerSpec] = {
    "store": WorkerSpec(
        target_key="store",
        worker_name="locksuite-store-proxy",
        script_path=HERE / "store_proxy_worker.js",
        r2_binding="STORE_BUCKET",
        r2_bucket="locksuite-store",
        hostname="store.locksuite.download",
        health_path="/health",
    ),
    "panel": WorkerSpec(
        target_key="panel",
        worker_name="locksuite-panel",
        script_path=HERE / "panel_worker.js",
        r2_binding="PANEL_BUCKET",
        r2_bucket="locksuite-panel",
        hostname="panel.locksuite.download",
        health_path="/version.json",
    ),
}


def load_creds() -> tuple[str, str]:
    raw = {}
    if CONFIG_PATH.exists():
        raw = json.loads(CONFIG_PATH.read_text(encoding="utf-8-sig"))
    account_id = (os.environ.get("CF_ACCOUNT_ID") or raw.get("account_id") or "").strip()
    token = (os.environ.get("CF_API_TOKEN") or raw.get("workers_api_token") or "").strip()
    if not account_id or not token:
        raise RuntimeError(
            "Falta `workers_api_token` en admin-backend/.r2_backup_config.json o CF_API_TOKEN."
        )
    return account_id, token


def cf_json_request(url: str, token: str, method: str = "GET", payload: dict | None = None) -> dict:
    data = None if payload is None else json.dumps(payload).encode("utf-8")
    headers = {"Authorization": f"Bearer {token}", "User-Agent": "LockSuite-CF-Deploy/1.0"}
    if data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        err_body = exc.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"Cloudflare API HTTP {exc.code} ({method} {url}): {err_body}") from exc


def ensure_custom_domain(account_id: str, token: str, spec: WorkerSpec) -> None:
    records_url = f"https://api.cloudflare.com/client/v4/accounts/{account_id}/workers/domains/records"
    existing = cf_json_request(records_url, token).get("result") or []
    zone_id = next((r.get("zone_id") for r in existing if r.get("zone_name") == DEFAULT_ZONE_NAME), None)

    for rec in existing:
        if rec.get("hostname") == spec.hostname:
            if rec.get("service") == spec.worker_name:
                print(f"[OK] Custom domain `{spec.hostname}` ya conectado a `{spec.worker_name}`.")
                return
            raise RuntimeError(
                f"Hostname `{spec.hostname}` apunta a otro servicio: {rec.get('service')}"
            )

    if not zone_id:
        zones = cf_json_request(
            f"https://api.cloudflare.com/client/v4/zones?name={DEFAULT_ZONE_NAME}",
            token,
        ).get("result") or []
        zone_id = zones[0]["id"] if zones else None

    payload = {
        "hostname": spec.hostname,
        "service": spec.worker_name,
        "environment": "production",
    }
    if zone_id:
        payload["zone_id"] = zone_id

    res = cf_json_request(records_url, token, method="PUT", payload=payload)
    if not res.get("success"):
        raise RuntimeError(f"No se pudo asociar `{spec.hostname}`: {res}")
    print(f"[OK] Custom domain `{spec.hostname}` conectado a `{spec.worker_name}`.")


def deploy_one(account_id: str, token: str, spec: WorkerSpec, skip_verify: bool = False) -> None:
    worker_js = spec.script_path.read_text(encoding="utf-8")
    main_name = spec.script_path.name
    metadata = {
        "main_module": main_name,
        "compatibility_date": "2025-11-01",
        "bindings": [
            {"type": "r2_bucket", "name": spec.r2_binding, "bucket_name": spec.r2_bucket}
        ],
    }

    boundary = "----LockSuiteBoundary" + uuid.uuid4().hex
    parts = [
        (
            f"--{boundary}\r\n"
            'Content-Disposition: form-data; name="metadata"\r\n'
            "Content-Type: application/json\r\n\r\n"
            + json.dumps(metadata)
            + "\r\n"
        ).encode("utf-8"),
        (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="{main_name}"; filename="{main_name}"\r\n'
            "Content-Type: application/javascript+module\r\n\r\n"
            + worker_js
            + "\r\n"
        ).encode("utf-8"),
        f"--{boundary}--\r\n".encode("utf-8"),
    ]
    body = b"".join(parts)

    url = f"https://api.cloudflare.com/client/v4/accounts/{account_id}/workers/scripts/{spec.worker_name}"
    req = urllib.request.Request(
        url,
        data=body,
        method="PUT",
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": f"multipart/form-data; boundary={boundary}",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            result = json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        err_body = exc.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"Cloudflare API HTTP {exc.code}: {err_body}") from exc

    if not result.get("success"):
        raise RuntimeError(f"Cloudflare API rechazó el deploy de {spec.worker_name}: {result}")
    print(f"[OK] Worker `{spec.worker_name}` desplegado ({spec.r2_binding} -> {spec.r2_bucket}).")

    ensure_custom_domain(account_id, token, spec)

    if not skip_verify:
        health_url = f"https://{spec.hostname}{spec.health_path}"
        req_h = urllib.request.Request(
            health_url,
            headers={"User-Agent": "LockSuite-Worker-Verify/1.0"},
        )
        with urllib.request.urlopen(req_h, timeout=20) as hresp:
            print(f"[OK] {health_url} -> HTTP {hresp.status}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Despliega Workers de LockSuite en Cloudflare")
    parser.add_argument("--target", choices=["store", "panel", "all"], default="all")
    parser.add_argument("--skip-verify", action="store_true")
    args = parser.parse_args()

    account_id, token = load_creds()
    targets = list(WORKERS.values()) if args.target == "all" else [WORKERS[args.target]]
    for spec in targets:
        deploy_one(account_id, token, spec, skip_verify=args.skip_verify)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
