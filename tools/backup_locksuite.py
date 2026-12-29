#!/usr/bin/env python3
"""
Respaldo profesional de LockSuite (Codigo + Firebase RTDB + Secretos cifrados AES-256-GCM + APKs pesados).
Guarda copia local en E:\\Documentos\\LockSuite_Backups_Local\\ y sube a Cloudflare R2 (bucket privado).

Uso:
  python tools/backup_locksuite.py                 # Backup completo (RTDB + codigo fuente + secretos + assets por SHA-256)
  python tools/backup_locksuite.py --full-code     # Incluye binarios pesados historicos en el ZIP de codigo
  python tools/backup_locksuite.py --local-only    # Solo local (sin subir a R2)
  python tools/backup_locksuite.py --rtdb-only     # Respaldar solo Firebase RTDB cifrada
  python tools/backup_locksuite.py --decrypt <archivo.enc> <salida>
"""

import argparse
import base64
import datetime
import gzip
import hashlib
import io
import json
import os
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path

import boto3
import requests
from boto3.s3.transfer import TransferConfig
from botocore.config import Config
from botocore.exceptions import ClientError
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.pbkdf2 import PBKDF2HMAC

ROOT_DIR = Path(__file__).resolve().parent.parent
SERVICE_ACCOUNT_PATH = ROOT_DIR / "admin-backend" / "locksuite-nueva-firebase-adminsdk-fbsvc-dac7996bff.json"
RTDB_URL = "https://locksuite-nueva-default-rtdb.firebaseio.com"
R2_CONFIG_PATH = ROOT_DIR / "admin-backend" / ".r2_backup_config.json"
_default_backup_dir = (
    Path(r"E:\Documentos\LockSuite_Backups_Local")
    if os.name == "nt"
    else Path(tempfile.gettempdir()) / "locksuite_backups"
)
LOCAL_BACKUP_DIR = Path(os.environ.get("LOCKSUITE_LOCAL_BACKUP_DIR") or _default_backup_dir)
SSH_DIR = Path.home() / ".ssh"

_keystore_path = Path(
    os.environ.get("LOCKSUITE_KEYSTORE_PATH") or r"E:\Documentos\locksuite-release-key.jks"
)

SECRETS_FILES = [
    (_keystore_path, "locksuite-release-key.jks"),
    (ROOT_DIR / "local.properties", "local.properties"),
    (ROOT_DIR / "app" / "google-services.json", "app/google-services.json"),
    (SERVICE_ACCOUNT_PATH, "admin-backend/locksuite-nueva-firebase-adminsdk-fbsvc-dac7996bff.json"),
    (R2_CONFIG_PATH, "admin-backend/.r2_backup_config.json"),
    (SSH_DIR / "id_ed25519_gitlab", "ssh/id_ed25519_gitlab"),
    (SSH_DIR / "id_ed25519_gitlab.pub", "ssh/id_ed25519_gitlab.pub"),
    (SSH_DIR / "config", "ssh/config"),
]

# Binarios grandes que no estan en Git (o estan en .gitignore) pero sirven la tienda/instalador
ASSET_FILES = [
    (ROOT_DIR / "admin-backend" / "public" / "wallpapers.apk", "assets/wallpapers.apk"),
    (ROOT_DIR / "admin-backend" / "public" / "FoxMessages.apk", "assets/FoxMessages.apk"),
    (ROOT_DIR / "admin-backend" / "public" / "FoxSearch.apk", "assets/FoxSearch.apk"),
    (ROOT_DIR / "admin-backend" / "public" / "LockSuite_Admin.apk", "assets/LockSuite_Admin.apk"),
    (ROOT_DIR / "admin-backend" / "public" / "locksuite-latest.apk", "assets/locksuite-latest.apk"),
    (ROOT_DIR / "LockSuite_Instalador_Portable.exe", "assets/LockSuite_Instalador_Portable.exe"),
]

LIGHT_CODE_EXCLUDES = [
    ":(exclude)release-apk",
    ":(exclude)extracted_apks_f21",
    ":(exclude)_to_delete",
    ":(exclude)LockSuite_Instalador_Portable.exe",
    ":(exclude)tools/locksuite-installer/dist",
]

RETENTION_RULES = [
    ("rtdb/", "rtdb_*.enc", 20),
    ("secrets/", "secrets_*.enc", 20),
    ("code/", "source_*.zip", 10),
    ("code/", "code_*.zip", 2),
]

MAGIC_HEADER = b"LSBK1"  # LockSuite Backup v1
PBKDF2_ITERS = 600_000


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def get_firebase_access_token(sa_path: Path) -> str:
    """Obtiene un OAuth2 access token de Google usando la Service Account sin dependencias extra."""
    sa = json.loads(sa_path.read_text(encoding="utf-8"))
    now = int(time.time())
    header = b64url(json.dumps({"alg": "RS256", "typ": "JWT"}).encode("utf-8"))
    claims = {
        "iss": sa["client_email"],
        "scope": "https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/firebase.database",
        "aud": sa["token_uri"],
        "iat": now,
        "exp": now + 3600,
    }
    payload = b64url(json.dumps(claims).encode("utf-8"))
    signing_input = f"{header}.{payload}".encode("ascii")

    private_key = serialization.load_pem_private_key(
        sa["private_key"].encode("utf-8"), password=None
    )
    signature = private_key.sign(signing_input, padding.PKCS1v15(), hashes.SHA256())
    jwt_token = f"{header}.{payload}.{b64url(signature)}"

    resp = requests.post(
        sa["token_uri"],
        data={
            "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
            "assertion": jwt_token,
        },
        timeout=30,
    )
    resp.raise_for_status()
    return resp.json()["access_token"]


def encrypt_bytes(plaintext: bytes, password: str) -> bytes:
    salt = os.urandom(16)
    nonce = os.urandom(12)
    kdf = PBKDF2HMAC(
        algorithm=hashes.SHA256(),
        length=32,
        salt=salt,
        iterations=PBKDF2_ITERS,
    )
    key = kdf.derive(password.encode("utf-8"))
    aesgcm = AESGCM(key)
    ciphertext = aesgcm.encrypt(nonce, plaintext, MAGIC_HEADER)
    return MAGIC_HEADER + salt + nonce + ciphertext


def decrypt_file(enc_path: Path, out_path: Path, password: str) -> None:
    raw = enc_path.read_bytes()
    if not raw.startswith(MAGIC_HEADER):
        raise ValueError("Formato de archivo cifrado invalido (header incorrecto).")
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
    aesgcm = AESGCM(key)
    plaintext = aesgcm.decrypt(nonce, ciphertext, MAGIC_HEADER)
    out_path.write_bytes(plaintext)
    print(f"[OK] Archivo descifrado en: {out_path}")


def backup_rtdb(out_gz: Path, password: str) -> Path:
    print("[1/4] Exportando Firebase Realtime Database...")
    token = get_firebase_access_token(SERVICE_ACCOUNT_PATH)
    url = f"{RTDB_URL}/.json?format=export"
    resp = requests.get(
        url,
        headers={"Authorization": f"Bearer {token}"},
        stream=True,
        timeout=120,
    )
    resp.raise_for_status()

    buf = io.BytesIO()
    with gzip.GzipFile(fileobj=buf, mode="wb", compresslevel=6) as gz:
        for chunk in resp.iter_content(chunk_size=1024 * 256):
            if chunk:
                gz.write(chunk)
    gz_bytes = buf.getvalue()

    enc_path = Path(str(out_gz) + ".enc")
    enc_path.write_bytes(encrypt_bytes(gz_bytes, password))
    print(f"      RTDB exportado y cifrado: {enc_path.name} ({len(gz_bytes)/1024:.1f} KB comprimido)")
    return enc_path


def get_short_head_sha() -> str:
    res = subprocess.run(
        ["git", "rev-parse", "--short", "HEAD"],
        cwd=str(ROOT_DIR),
        capture_output=True,
        text=True,
        check=True,
    )
    return res.stdout.strip()


def backup_code(out_zip: Path, full_code: bool) -> Path:
    label = "completo" if full_code else "fuente"
    print(f"[2/4] Empaquetando codigo ({label}) desde Git (HEAD)...")
    cmd = ["git", "archive", "--format=zip", "HEAD", "-o", str(out_zip)]
    if not full_code:
        cmd.extend(["--", ".", *LIGHT_CODE_EXCLUDES])
    subprocess.run(cmd, cwd=str(ROOT_DIR), check=True)
    size_mb = out_zip.stat().st_size / (1024 * 1024)
    print(f"      Codigo empaquetado: {out_zip.name} ({size_mb:.2f} MB)")
    return out_zip


def backup_secrets(out_enc: Path, password: str) -> Path:
    print("[3/4] Empaquetando y cifrando llaves y credenciales (AES-256-GCM)...")
    mem_zip = io.BytesIO()
    included = 0
    with zipfile.ZipFile(mem_zip, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for src, arcname in SECRETS_FILES:
            if src.exists():
                zf.write(src, arcname=arcname)
                included += 1
            else:
                print(f"      [Aviso] No encontrado (se omite): {src}")
    if included == 0:
        raise RuntimeError("No se encontro ningun archivo de secretos para respaldar.")
    enc_bytes = encrypt_bytes(mem_zip.getvalue(), password)
    out_enc.write_bytes(enc_bytes)
    print(f"      Secretos cifrados ({included} archivos): {out_enc.name} ({len(enc_bytes)/1024:.1f} KB)")
    return out_enc


def make_r2_client(r2_cfg: dict):
    s3 = boto3.client(
        "s3",
        endpoint_url=f"https://{r2_cfg['account_id']}.r2.cloudflarestorage.com",
        aws_access_key_id=r2_cfg["access_key_id"],
        aws_secret_access_key=r2_cfg["secret_access_key"],
        region_name="auto",
        config=Config(
            signature_version="s3v4",
            s3={"addressing_style": "path"},
            connect_timeout=30,
            read_timeout=300,
            retries={"max_attempts": 5, "mode": "standard"},
        ),
    )

    # Evitar Expect: 100-continue que suele colgarse en proxies/filtros locales
    def _strip_expect(request, **kwargs):
        request.headers.pop("Expect", None)

    s3.meta.events.register("before-send.s3.*", _strip_expect)
    return s3


def upload_to_r2(
    files: list[tuple[Path, str]],
    r2_cfg: dict,
    sync_assets: bool = True,
) -> None:
    print("[R2] Subiendo respaldos a Cloudflare R2...")
    s3 = make_r2_client(r2_cfg)
    transfer_cfg = TransferConfig(
        multipart_threshold=16 * 1024 * 1024,
        multipart_chunksize=16 * 1024 * 1024,
        max_concurrency=2,
    )
    bucket = r2_cfg.get("bucket", "locksuite-backups")

    for local_path, remote_key in files:
        s3.upload_file(str(local_path), bucket, remote_key, Config=transfer_cfg)
        print(f"      Subido: s3://{bucket}/{remote_key}")

    if sync_assets:
        print("[4/4] Verificando binarios pesados en R2 (deduplicados por SHA-256)...")
        for local_path, remote_key in ASSET_FILES:
            if not local_path.exists():
                continue
            digest = sha256_file(local_path)
            remote_sha = None
            try:
                head = s3.head_object(Bucket=bucket, Key=remote_key)
                meta_lower = {k.lower(): v for k, v in (head.get("Metadata") or {}).items()}
                remote_sha = meta_lower.get("sha256")
            except ClientError as exc:
                code = exc.response.get("Error", {}).get("Code", "")
                if code not in ("404", "NoSuchKey", "NotFound"):
                    raise
            if remote_sha == digest:
                print(f"      Sin cambios (omitido): {remote_key}")
            else:
                size_mb = local_path.stat().st_size / (1024 * 1024)
                print(f"      Subiendo asset ({size_mb:.2f} MB): {remote_key}...")
                s3.upload_file(
                    str(local_path),
                    bucket,
                    remote_key,
                    ExtraArgs={"Metadata": {"sha256": digest}},
                    Config=transfer_cfg,
                )
                print(f"      Subido: s3://{bucket}/{remote_key}")

    prune_r2_retention(s3, bucket)


def prune_local_retention() -> None:
    for _, glob_pat, keep in RETENTION_RULES:
        matches = sorted(
            LOCAL_BACKUP_DIR.glob(glob_pat),
            key=lambda p: p.stat().st_mtime,
            reverse=True,
        )
        for old in matches[keep:]:
            old.unlink(missing_ok=True)
            print(f"      [Retencion local] Eliminado antiguo: {old.name}")


def prune_r2_retention(s3, bucket: str) -> None:
    import fnmatch

    resp = s3.list_objects_v2(Bucket=bucket)
    contents = resp.get("Contents", [])
    for prefix, pat, keep in RETENTION_RULES:
        matched = [
            o for o in contents
            if o["Key"].startswith(prefix) and fnmatch.fnmatch(o["Key"].split("/", 1)[-1], pat)
        ]
        matched.sort(key=lambda o: o["LastModified"], reverse=True)
        for old in matched[keep:]:
            s3.delete_object(Bucket=bucket, Key=old["Key"])
            print(f"      [Retencion R2] Eliminado antiguo: {old['Key']}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Backup integral de LockSuite")
    parser.add_argument("--local-only", action="store_true", help="No subir a Cloudflare R2")
    parser.add_argument("--rtdb-only", action="store_true", help="Respaldar solo Firebase RTDB")
    parser.add_argument("--full-code", action="store_true", help="Incluir binarios pesados en code_*.zip")
    parser.add_argument("--skip-assets", action="store_true", help="No verificar/subir assets APKs a R2")
    parser.add_argument("--skip-secrets", action="store_true", help="Omitir empaquetado/subida de secrets_*.zip.enc (usar en CI)")
    parser.add_argument("--decrypt", nargs=2, metavar=("ENC_FILE", "OUT_FILE"), help="Descifrar un archivo .enc")
    args = parser.parse_args()

    r2_cfg = {}
    if R2_CONFIG_PATH.exists():
        r2_cfg = json.loads(R2_CONFIG_PATH.read_text(encoding="utf-8-sig"))

    password = os.environ.get("LOCKSUITE_BACKUP_PASSWORD") or r2_cfg.get("encryption_password")

    if args.decrypt:
        if not password:
            import getpass
            password = getpass.getpass("Contrasena de cifrado del respaldo: ")
        decrypt_file(Path(args.decrypt[0]), Path(args.decrypt[1]), password)
        return 0

    if not password:
        print(
            "[ERROR] Falta contraseña de cifrado (LOCKSUITE_BACKUP_PASSWORD o encryption_password en .r2_backup_config.json).",
            file=sys.stderr,
        )
        return 1

    ts = datetime.datetime.now().strftime("%Y-%m-%d_%H-%M-%S")
    LOCAL_BACKUP_DIR.mkdir(parents=True, exist_ok=True)

    uploads: list[tuple[Path, str]] = []

    if SERVICE_ACCOUNT_PATH.exists():
        rtdb_file = backup_rtdb(LOCAL_BACKUP_DIR / f"rtdb_{ts}.json.gz", password)
        uploads.append((rtdb_file, f"rtdb/{rtdb_file.name}"))
    else:
        print(f"[Aviso] No se encontro Service Account en {SERVICE_ACCOUNT_PATH}; se omite RTDB.")

    if not args.rtdb_only:
        short_sha = get_short_head_sha()
        prefix = "code" if args.full_code else "source"
        code_zip = backup_code(LOCAL_BACKUP_DIR / f"{prefix}_{ts}_{short_sha}.zip", args.full_code)
        uploads.append((code_zip, f"code/{code_zip.name}"))

        if not args.skip_secrets:
            secrets_enc = backup_secrets(LOCAL_BACKUP_DIR / f"secrets_{ts}.zip.enc", password)
            uploads.append((secrets_enc, f"secrets/{secrets_enc.name}"))
        else:
            print("[3/4] Secretos omitidos (--skip-secrets).")

    if not args.local_only:
        if not r2_cfg.get("account_id") or not r2_cfg.get("access_key_id") or not r2_cfg.get("secret_access_key"):
            print("[Aviso] R2 no configurado aun en admin-backend/.r2_backup_config.json. Respaldo guardado solo localmente.")
        else:
            upload_to_r2(uploads, r2_cfg, sync_assets=(not args.skip_assets and not args.rtdb_only))

    prune_local_retention()
    print(f"\n[LISTO] Respaldo completado en {LOCAL_BACKUP_DIR}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
