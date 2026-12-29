#!/usr/bin/env python3
"""
Bootstrap y limpieza segura para CI (GitHub Actions / Linux).

Subcomandos:
  restore-secrets [--secrets-dir DIR]   Descifra LOCKSUITE_SECRETS_ENC_B64 con
                                        LOCKSUITE_BACKUP_PASSWORD en memoria y
                                        restaura los archivos necesarios.
  restore-public-assets                 Descarga desde R2 los 5 binarios pesados
                                        de admin-backend/public/ (.gitignore)
                                        para no borrarlos al desplegar Hosting o
                                        panel.locksuite.download con --prune.
  cleanup [--secrets-dir DIR]           Elimina secretos restaurados al finalizar.

SEGURIDAD: Nunca imprime valores de claves, contraseñas ni tokens.
"""
from __future__ import annotations

import argparse
import base64
import io
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

from botocore.exceptions import ClientError
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.pbkdf2 import PBKDF2HMAC

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent

if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from backup_locksuite import (  # noqa: E402
    MAGIC_HEADER,
    PBKDF2_ITERS,
    make_r2_client,
    sha256_file,
)
from sync_ota_r2 import _head_object_or_none, _lowercase_meta, load_ota_r2_config  # noqa: E402

PUBLIC_DIR = REPO_ROOT / "admin-backend" / "public"
DEFAULT_CONFIG_PATH = REPO_ROOT / "admin-backend" / ".r2_backup_config.json"
DEFAULT_SA_PATH = REPO_ROOT / "admin-backend" / "locksuite-nueva-firebase-adminsdk-fbsvc-dac7996bff.json"

# (ruta_relativa_en_public, clave_en_locksuite_ota, fallback_en_locksuite_backups)
REQUIRED_PUBLIC_ASSETS: list[tuple[str, str, str | None]] = [
    ("wallpapers.apk", "wallpapers.apk", "assets/wallpapers.apk"),
    ("FoxMessages.apk", "FoxMessages.apk", "assets/FoxMessages.apk"),
    ("FoxSearch.apk", "FoxSearch.apk", "assets/FoxSearch.apk"),
    ("ml/person_det_v1.tflite", "ml/person_det_v1.tflite", None),
    ("ml/person_seg_v1.tflite", "ml/person_seg_v1.tflite", None),
]


def default_secrets_dir() -> Path:
    runner_temp = os.environ.get("RUNNER_TEMP")
    if runner_temp:
        return Path(runner_temp) / "locksuite-secrets"
    return Path(tempfile.gettempdir()) / "locksuite-secrets"


def _chmod_safe(path: Path, mode: int) -> None:
    if os.name == "nt":
        return
    try:
        os.chmod(path, mode)
    except OSError:
        pass


def _rewrite_local_properties(raw_text: str, sdk_dir: str, keystore_path: Path) -> str:
    """Preserva comentarios y claves existentes, reescribiendo solo sdk.dir y RELEASE_STORE_FILE."""
    sdk_posix = Path(sdk_dir).as_posix() if sdk_dir else ""
    ks_posix = keystore_path.resolve().as_posix()

    out_lines: list[str] = []
    saw_sdk = False
    saw_store = False

    for line in raw_text.splitlines():
        stripped = line.lstrip()
        if stripped.startswith("sdk.dir="):
            if sdk_posix:
                out_lines.append(f"sdk.dir={sdk_posix}")
            else:
                out_lines.append(line)
            saw_sdk = True
        elif stripped.startswith("RELEASE_STORE_FILE="):
            out_lines.append(f"RELEASE_STORE_FILE={ks_posix}")
            saw_store = True
        else:
            out_lines.append(line)

    if sdk_posix and not saw_sdk:
        out_lines.append(f"sdk.dir={sdk_posix}")
    if not saw_store:
        out_lines.append(f"RELEASE_STORE_FILE={ks_posix}")

    return "\n".join(out_lines) + "\n"


def _configure_gitlab_ssh(ssh_dir: Path) -> None:
    priv = ssh_dir / "id_ed25519_gitlab"
    cfg_path = ssh_dir / "config"
    config_text = (
        "Host gitlab.com\n"
        "  HostName gitlab.com\n"
        "  User git\n"
        f"  IdentityFile {priv.as_posix()}\n"
        "  IdentitiesOnly yes\n"
        "  StrictHostKeyChecking accept-new\n"
    )
    cfg_path.write_text(config_text, encoding="utf-8")
    _chmod_safe(cfg_path, stat.S_IRUSR | stat.S_IWUSR)

    if shutil.which("ssh-keyscan"):
        known_hosts = ssh_dir / "known_hosts"
        try:
            res = subprocess.run(
                ["ssh-keyscan", "-t", "ed25519,rsa", "gitlab.com"],
                capture_output=True,
                text=True,
                timeout=20,
                check=False,
            )
            if res.returncode == 0 and res.stdout.strip():
                existing = known_hosts.read_text(encoding="utf-8", errors="ignore") if known_hosts.exists() else ""
                to_append = [ln for ln in res.stdout.splitlines() if ln.strip() and ln.strip() not in existing]
                if to_append:
                    with known_hosts.open("a", encoding="utf-8") as kh:
                        kh.write("\n".join(to_append) + "\n")
                _chmod_safe(known_hosts, 0o644)
                print("  [OK] known_hosts actualizado para gitlab.com")
        except Exception as exc:
            print(f"  [AVISO] No se pudo ejecutar ssh-keyscan para gitlab.com: {exc}")


def cmd_restore_secrets(secrets_dir: Path) -> int:
    enc_b64 = os.environ.get("LOCKSUITE_SECRETS_ENC_B64", "").strip()
    password = os.environ.get("LOCKSUITE_BACKUP_PASSWORD", "")

    if not enc_b64:
        raise RuntimeError("Falta variable de entorno LOCKSUITE_SECRETS_ENC_B64.")
    if not password:
        raise RuntimeError("Falta variable de entorno LOCKSUITE_BACKUP_PASSWORD.")

    raw = base64.b64decode(enc_b64.encode("ascii"))
    if not raw.startswith(MAGIC_HEADER) or len(raw) < 34:
        raise ValueError("Formato de LOCKSUITE_SECRETS_ENC_B64 inválido (header incorrecto).")

    salt = raw[5:21]
    nonce = raw[21:33]
    ciphertext = raw[33:]
    kdf = PBKDF2HMAC(
        algorithm=hashes.SHA256(),
        length=32,
        salt=salt,
        iterations=PBKDF2_ITERS,
    )
    key = kdf.derive(password.encode("utf-8"))
    plaintext = AESGCM(key).decrypt(nonce, ciphertext, MAGIC_HEADER)

    secrets_dir.mkdir(parents=True, exist_ok=True)
    _chmod_safe(secrets_dir, 0o700)

    ssh_dir = Path.home() / ".ssh"
    ssh_dir.mkdir(parents=True, exist_ok=True)
    _chmod_safe(ssh_dir, 0o700)

    sdk_dir = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    keystore_dest = secrets_dir / "locksuite-release-key.jks"
    restored: list[str] = []
    saw_gitlab_key = False

    with zipfile.ZipFile(io.BytesIO(plaintext), "r") as zf:
        entries = set(zf.namelist())

        if "locksuite-release-key.jks" not in entries:
            raise RuntimeError("El paquete de secretos no contiene locksuite-release-key.jks.")
        keystore_dest.write_bytes(zf.read("locksuite-release-key.jks"))
        _chmod_safe(keystore_dest, 0o600)
        restored.append(str(keystore_dest))

        if "app/google-services.json" in entries:
            gs_dest = REPO_ROOT / "app" / "google-services.json"
            gs_dest.parent.mkdir(parents=True, exist_ok=True)
            gs_dest.write_bytes(zf.read("app/google-services.json"))
            restored.append("app/google-services.json")

        sa_entry = "admin-backend/locksuite-nueva-firebase-adminsdk-fbsvc-dac7996bff.json"
        if sa_entry in entries:
            DEFAULT_SA_PATH.parent.mkdir(parents=True, exist_ok=True)
            DEFAULT_SA_PATH.write_bytes(zf.read(sa_entry))
            _chmod_safe(DEFAULT_SA_PATH, 0o600)
            restored.append(sa_entry)

        r2_entry = "admin-backend/.r2_backup_config.json"
        if r2_entry in entries:
            DEFAULT_CONFIG_PATH.parent.mkdir(parents=True, exist_ok=True)
            DEFAULT_CONFIG_PATH.write_bytes(zf.read(r2_entry))
            _chmod_safe(DEFAULT_CONFIG_PATH, 0o600)
            restored.append(r2_entry)

        if "local.properties" in entries:
            lp_raw = zf.read("local.properties").decode("utf-8-sig", errors="replace")
            lp_new = _rewrite_local_properties(lp_raw, sdk_dir, keystore_dest)
            lp_dest = REPO_ROOT / "local.properties"
            lp_dest.write_text(lp_new, encoding="utf-8")
            _chmod_safe(lp_dest, 0o600)
            restored.append("local.properties (rutas adaptadas a Linux/CI)")

        if "ssh/id_ed25519_gitlab" in entries:
            priv_dest = ssh_dir / "id_ed25519_gitlab"
            priv_bytes = zf.read("ssh/id_ed25519_gitlab")
            priv_dest.write_bytes(priv_bytes)
            _chmod_safe(priv_dest, 0o600)
            restored.append("~/.ssh/id_ed25519_gitlab")
            saw_gitlab_key = True

        if "ssh/id_ed25519_gitlab.pub" in entries:
            pub_dest = ssh_dir / "id_ed25519_gitlab.pub"
            pub_dest.write_bytes(zf.read("ssh/id_ed25519_gitlab.pub"))
            _chmod_safe(pub_dest, 0o644)
            restored.append("~/.ssh/id_ed25519_gitlab.pub")

    if saw_gitlab_key:
        _configure_gitlab_ssh(ssh_dir)
        restored.append("~/.ssh/config (gitlab.com)")

    print(f"[OK] Secretos restaurados ({len(restored)} elementos):")
    for item in restored:
        print(f"  - {item}")
    return 0


def _download_from_r2(client, bucket: str, key: str, dest: Path) -> bool:
    head = _head_object_or_none(client, bucket, key)
    if head is None:
        return False

    meta = _lowercase_meta(head)
    remote_sha = (meta.get("sha256") or "").strip().lower()
    remote_size = int(head.get("ContentLength") or 0)

    if dest.is_file() and dest.stat().st_size > 0:
        if remote_sha and dest.stat().st_size == remote_size and sha256_file(dest) == remote_sha:
            print(f"  [SKIP] {dest.relative_to(REPO_ROOT).as_posix()} ({remote_size:,} bytes, sha256 igual)")
            return True
        if not remote_sha and dest.stat().st_size == remote_size:
            print(f"  [SKIP] {dest.relative_to(REPO_ROOT).as_posix()} ({remote_size:,} bytes)")
            return True

    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = dest.with_suffix(dest.suffix + ".tmp")
    print(f"  [GET] s3://{bucket}/{key} ({remote_size:,} bytes) -> {dest.relative_to(REPO_ROOT).as_posix()}")
    client.download_file(bucket, key, str(tmp_path))

    actual_size = tmp_path.stat().st_size
    if actual_size <= 0 or (remote_size > 0 and actual_size != remote_size):
        tmp_path.unlink(missing_ok=True)
        raise RuntimeError(f"Tamaño inválido al descargar s3://{bucket}/{key}: {actual_size} != {remote_size}")
    if remote_sha:
        actual_sha = sha256_file(tmp_path)
        if actual_sha != remote_sha:
            tmp_path.unlink(missing_ok=True)
            raise RuntimeError(f"SHA-256 inválido al descargar s3://{bucket}/{key}: {actual_sha} != {remote_sha}")

    tmp_path.replace(dest)
    return True


def cmd_restore_public_assets() -> int:
    cfg = load_ota_r2_config(DEFAULT_CONFIG_PATH)
    ota_bucket = cfg["ota_bucket"]

    import json

    raw_cfg = json.loads(DEFAULT_CONFIG_PATH.read_text(encoding="utf-8-sig")) if DEFAULT_CONFIG_PATH.exists() else {}
    backup_bucket = (os.environ.get("R2_BACKUP_BUCKET") or raw_cfg.get("bucket") or "locksuite-backups").strip()

    ota_client = make_r2_client(cfg)
    backup_client = None
    if raw_cfg.get("access_key_id") and raw_cfg.get("secret_access_key"):
        backup_client = make_r2_client(raw_cfg)

    print(f"Restaurando binarios públicos (.gitignore) desde R2 -> {PUBLIC_DIR.relative_to(REPO_ROOT).as_posix()}/")
    for rel_path, ota_key, backup_key in REQUIRED_PUBLIC_ASSETS:
        dest = PUBLIC_DIR / rel_path
        ok = False
        try:
            ok = _download_from_r2(ota_client, ota_bucket, ota_key, dest)
        except ClientError as exc:
            print(f"  [AVISO] Error consultando s3://{ota_bucket}/{ota_key}: {exc}")
        if not ok and backup_key and backup_client is not None:
            print(f"  [FALLBACK] Buscando en s3://{backup_bucket}/{backup_key}...")
            ok = _download_from_r2(backup_client, backup_bucket, backup_key, dest)
        if not ok or not dest.is_file() or dest.stat().st_size <= 0:
            raise RuntimeError(
                f"No se pudo restaurar el asset público obligatorio: {rel_path}. "
                "Abortando para evitar borrarlo de Firebase Hosting / R2."
            )

    print("[OK] Los 5 binarios públicos obligatorios están listos y verificados.")
    return 0


def cmd_cleanup(secrets_dir: Path) -> int:
    targets = [
        REPO_ROOT / "local.properties",
        REPO_ROOT / "app" / "google-services.json",
        DEFAULT_SA_PATH,
        DEFAULT_CONFIG_PATH,
        Path.home() / ".ssh" / "id_ed25519_gitlab",
        Path.home() / ".ssh" / "id_ed25519_gitlab.pub",
    ]
    removed = 0
    for path in targets:
        if path.is_file() or path.is_symlink():
            try:
                path.unlink()
                removed += 1
            except OSError:
                pass
    if secrets_dir.exists():
        shutil.rmtree(secrets_dir, ignore_errors=True)
        removed += 1
    print(f"[OK] Limpieza de secretos completada ({removed} elementos eliminados).")
    return 0


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(line_buffering=True)

    parser = argparse.ArgumentParser(description="Bootstrap y limpieza de secretos/assets para LockSuite CI")
    sub = parser.add_subparsers(dest="command", required=True)

    p_restore = sub.add_parser("restore-secrets", help="Descifra y restaura secretos desde env vars")
    p_restore.add_argument("--secrets-dir", type=Path, default=default_secrets_dir())

    sub.add_parser("restore-public-assets", help="Descarga APKs/.tflite gitignoreados desde R2")

    p_cleanup = sub.add_parser("cleanup", help="Elimina secretos restaurados")
    p_cleanup.add_argument("--secrets-dir", type=Path, default=default_secrets_dir())

    args = parser.parse_args()
    if args.command == "restore-secrets":
        return cmd_restore_secrets(args.secrets_dir)
    if args.command == "restore-public-assets":
        return cmd_restore_public_assets()
    if args.command == "cleanup":
        return cmd_cleanup(args.secrets_dir)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
