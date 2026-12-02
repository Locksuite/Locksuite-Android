#!/usr/bin/env python3
"""
Despliega el Worker `locksuite-store-proxy` en Cloudflare usando la API REST v4
(preservando el binding `STORE_BUCKET -> locksuite-store` y el dominio custom
`store.locksuite.download`).

Uso:
  python tools/cloudflare/deploy_worker.py
"""
from __future__ import annotations

import json
import os
import uuid
import urllib.error
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parent.parent
CONFIG_PATH = REPO_ROOT / "admin-backend" / ".r2_backup_config.json"
WORKER_PATH = HERE / "store_proxy_worker.js"
WORKER_NAME = "locksuite-store-proxy"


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


def deploy() -> None:
    account_id, token = load_creds()
    worker_js = WORKER_PATH.read_text(encoding="utf-8")
    metadata = {
        "main_module": "store_proxy_worker.js",
        "compatibility_date": "2025-11-01",
        "bindings": [
            {"type": "r2_bucket", "name": "STORE_BUCKET", "bucket_name": "locksuite-store"}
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
            'Content-Disposition: form-data; name="store_proxy_worker.js"; filename="store_proxy_worker.js"\r\n'
            "Content-Type: application/javascript+module\r\n\r\n"
            + worker_js
            + "\r\n"
        ).encode("utf-8"),
        f"--{boundary}--\r\n".encode("utf-8"),
    ]
    body = b"".join(parts)

    url = f"https://api.cloudflare.com/client/v4/accounts/{account_id}/workers/scripts/{WORKER_NAME}"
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
        raise RuntimeError(f"Cloudflare API rechazó el deploy: {result}")
    print(f"[OK] Worker `{WORKER_NAME}` desplegado con binding STORE_BUCKET -> locksuite-store.")

    health_req = urllib.request.Request(
        "https://store.locksuite.download/health",
        headers={"User-Agent": "LockSuite-Worker-Verify/1.0"},
    )
    with urllib.request.urlopen(health_req, timeout=20) as hresp:
        health = json.loads(hresp.read().decode("utf-8"))
    print(f"[OK] https://store.locksuite.download/health -> {health}")


if __name__ == "__main__":
    deploy()
