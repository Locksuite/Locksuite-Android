#!/usr/bin/env python3
"""
Equivalente multiplataforma (Linux / macOS / Windows) de `deploy_all.ps1`.

Uso:
  python tools/deploy_all.py                                          # compila y despliega BETA
  python tools/deploy_all.py --channel beta --version-name 0.7.33
  python tools/deploy_all.py --channel beta --dry-run                 # valida + compila sin mutar nada
  python tools/deploy_all.py --promote-beta --expected-version 0.7.32 # promueve BETA -> ESTABLE
"""
from __future__ import annotations

import argparse
import contextlib
import datetime
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent

GRADLE_FILE = REPO_ROOT / "app" / "build.gradle.kts"
PUBLIC_DIR = REPO_ROOT / "admin-backend" / "public"
VERSION_JSON_FILE = PUBLIC_DIR / "version.json"
VERSION_BETA_JSON_FILE = PUBLIC_DIR / "version-beta.json"
BETA_APK_FILE = PUBLIC_DIR / "locksuite-beta.apk"
ADMIN_BACKEND_DIR = REPO_ROOT / "admin-backend"
SERVICE_ACCOUNT_KEY = ADMIN_BACKEND_DIR / "locksuite-nueva-firebase-adminsdk-fbsvc-dac7996bff.json"
GITLAB_REMOTE_URL = "git@gitlab.com:locksuite-group/Locksuite-android.git"

PY_CHECKS: list[list[str]] = [
    ["tools/check_command_sync.py"],
    ["tools/check_panel_commands.py"],
    ["tools/check_profile_sync.py"],
    ["tools/check_whitelist_sync.py"],
    ["tools/check_store_sync.py"],
    ["tools/check_diag_sync.py"],
    ["tools/gen_policies_js.py", "--check"],
    ["tools/gen_catalog_js.py", "--check"],
    ["tools/gen_default_whitelist_js.py", "--check"],
    ["tools/build_setup_helper.py", "--check"],
]

JS_CHECKS: list[str] = [
    "admin-backend/functions/index.js",
    "admin-backend/functions/usage_limits.js",
    "admin-backend/public/app.js",
    "admin-backend/public/usage_limits.js",
    "admin-backend/public/celular.js",
    "admin-backend/public/comun.js",
    "admin-backend/public/presets/js/locksuite-catalog.js",
    "admin-backend/public/presets/js/locksuite-preset-codec.js",
    "admin-backend/public/presets/js/presets-ui.js",
    "tools/cloudflare/panel_worker.js",
    "tools/cloudflare/store_proxy_worker.js",
]

REQUIRED_PUBLIC_ASSETS: list[str] = [
    "wallpapers.apk",
    "FoxMessages.apk",
    "FoxSearch.apk",
    "ml/person_det_v1.tflite",
    "ml/person_seg_v1.tflite",
]

WORKER_SOURCE_FILES = {
    "tools/cloudflare/panel_worker.js",
    "tools/cloudflare/store_proxy_worker.js",
}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def run_checked(
    desc: str,
    cmd: list[str],
    *,
    cwd: Path = REPO_ROOT,
    env: dict[str, str] | None = None,
) -> None:
    print(f">>> [{desc}] {' '.join(cmd)}")
    res = subprocess.run(cmd, cwd=str(cwd), env=env, check=False)
    if res.returncode != 0:
        raise RuntimeError(f"Falló '{desc}' (código de salida: {res.returncode}).")


def gradle_cmd(*tasks: str) -> tuple[list[str], dict[str, str]]:
    env = os.environ.copy()
    if os.name == "nt":
        return ["cmd.exe", "/c", r".\gradlew.bat", *tasks], env

    # En Linux/macOS gradle.properties fija WINDOWS-ROOT para NetFree en Windows;
    # se sobreescribe por propiedad de sistema sin modificar gradle.properties en git.
    gradle_opts = env.get("GRADLE_OPTS", "")
    cleaned_opts = re.sub(r"-Djavax\.net\.ssl\.trustStoreType=\S+", "", gradle_opts).strip()
    env["GRADLE_OPTS"] = cleaned_opts
    return ["bash", "./gradlew", "-Djavax.net.ssl.trustStoreType=jks", *tasks], env


@contextlib.contextmanager
def linux_gradle_properties_guard():
    """Comenta temporalmente trustStoreType=WINDOWS-ROOT en Linux/macOS y restaura los bytes exactos."""
    gp = REPO_ROOT / "gradle.properties"
    if os.name == "nt" or not gp.is_file():
        yield
        return

    original = gp.read_bytes()
    text = original.decode("utf-8", errors="surrogateescape")
    patched, count = re.subn(
        r"(?m)^(\s*systemProp\.javax\.net\.ssl\.trustStoreType\s*=\s*WINDOWS-ROOT\b.*)$",
        r"# [CI-Linux-temp] \1",
        text,
    )
    if count == 0:
        yield
        return

    gp.write_bytes(patched.encode("utf-8", errors="surrogateescape"))
    try:
        yield
    finally:
        gp.write_bytes(original)


def firebase_bin() -> str:
    found = shutil.which("firebase")
    if found:
        return found
    return "firebase.cmd" if os.name == "nt" else "firebase"


def firebase_env() -> dict[str, str]:
    if not SERVICE_ACCOUNT_KEY.is_file():
        raise RuntimeError(f"No se encontró la credencial de Firebase en {SERVICE_ACCOUNT_KEY}")
    env = os.environ.copy()
    env["GOOGLE_APPLICATION_CREDENTIALS"] = str(SERVICE_ACCOUNT_KEY)
    env["FUNCTIONS_DISCOVERY_TIMEOUT"] = "120"
    return env


def ensure_public_assets_present() -> None:
    missing = [rel for rel in REQUIRED_PUBLIC_ASSETS if not (PUBLIC_DIR / rel).is_file() or (PUBLIC_DIR / rel).stat().st_size <= 0]
    if missing:
        raise RuntimeError(
            "Faltan binarios públicos obligatorios en admin-backend/public/ "
            f"({', '.join(missing)}). Abortando para evitar borrarlos de Firebase Hosting / Panel R2."
        )
    print("[OK] Verificados los 5 binarios públicos obligatorios en admin-backend/public/.")


def utc_now_iso() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def write_json(path: Path, data: dict) -> None:
    path.write_text(json.dumps(data, indent=4, ensure_ascii=False) + "\n", encoding="utf-8")


def write_stable_version_json(code: int, name: str, sha256_hex: str) -> None:
    props = {
        "versionCode": code,
        "versionName": name,
        "url": "https://ota.locksuite.download/locksuite-latest.apk",
        "fallbackUrls": [
            "https://locksuite-nueva.web.app/locksuite-latest.apk",
            "https://locksuite-nueva.firebaseapp.com/locksuite-latest.apk",
        ],
        "updatedAt": utc_now_iso(),
        "installerBat": "https://ota.locksuite.download/instalar_locksuite.bat",
        "sha256": sha256_hex,
    }
    write_json(VERSION_JSON_FILE, props)


def write_beta_version_json(code: int, name: str, sha256_hex: str) -> None:
    props = {
        "versionCode": code,
        "versionName": name,
        "channel": "beta",
        "url": "https://ota.locksuite.download/locksuite-beta.apk",
        "fallbackUrls": [
            "https://locksuite-nueva.web.app/locksuite-beta.apk",
            "https://locksuite-nueva.firebaseapp.com/locksuite-beta.apk",
        ],
        "updatedAt": utc_now_iso(),
        "sha256": sha256_hex,
    }
    write_json(VERSION_BETA_JSON_FILE, props)


def read_version_code_from_json(path: Path) -> int:
    if not path.is_file():
        return 0
    return int(json.loads(path.read_text(encoding="utf-8-sig")).get("versionCode") or 0)


def is_ci() -> bool:
    val = os.environ.get("CI", "").strip().lower()
    return val in ("1", "true", "yes")


def workers_changed_in_head() -> bool:
    res = subprocess.run(
        ["git", "diff-tree", "-m", "--first-parent", "--no-commit-id", "--name-only", "-r", "HEAD"],
        cwd=str(REPO_ROOT),
        capture_output=True,
        text=True,
        check=False,
    )
    if res.returncode != 0:
        return False
    changed = {ln.strip() for ln in res.stdout.splitlines() if ln.strip()}
    return bool(changed & WORKER_SOURCE_FILES)


def ensure_gitlab_remote() -> bool:
    res = subprocess.run(
        ["git", "remote"],
        cwd=str(REPO_ROOT),
        capture_output=True,
        text=True,
        check=False,
    )
    remotes = {ln.strip() for ln in res.stdout.splitlines() if ln.strip()}
    if "gitlab" in remotes:
        return True
    key_path = Path.home() / ".ssh" / "id_ed25519_gitlab"
    if key_path.is_file():
        run_checked("git remote add gitlab", ["git", "remote", "add", "gitlab", GITLAB_REMOTE_URL])
        return True
    return False


def git_commit_tag_push(files_to_stage: list[str], commit_msg: str, release_tag: str) -> tuple[bool, bool]:
    existing_files = [f for f in files_to_stage if (REPO_ROOT / f).exists()]
    run_checked("git add (release artifacts)", ["git", "add", "--", *existing_files])

    diff_res = subprocess.run(["git", "diff", "--cached", "--quiet"], cwd=str(REPO_ROOT), check=False)
    if diff_res.returncode != 0:
        full_msg = f"{commit_msg} [skip ci]" if is_ci() and "[skip ci]" not in commit_msg else commit_msg
        run_checked("git commit", ["git", "commit", "-m", full_msg])

    run_checked("git tag", ["git", "tag", "-f", release_tag])
    run_checked("git push origin main", ["git", "push", "-u", "origin", "main"])
    run_checked(f"git push origin tag {release_tag}", ["git", "push", "-f", "origin", release_tag])
    github_ok = True

    gitlab_ok = False
    if ensure_gitlab_remote():
        try:
            run_checked("git push gitlab main", ["git", "push", "-u", "gitlab", "main"])
            run_checked(f"git push gitlab tag {release_tag}", ["git", "push", "-f", "gitlab", release_tag])
            gitlab_ok = True
        except Exception as exc:
            print(f"[ADVERTENCIA] No se pudo subir a GitLab: {exc}. GitHub y Firebase sí quedaron actualizados.")
    return github_ok, gitlab_ok


def check_gitlab_ssh_dry_run() -> bool:
    key_path = Path.home() / ".ssh" / "id_ed25519_gitlab"
    if not key_path.is_file():
        print("[ADVERTENCIA] No existe ~/.ssh/id_ed25519_gitlab para verificar SSH a GitLab.")
        return False
    res = subprocess.run(
        ["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=15", "-T", "git@gitlab.com"],
        capture_output=True,
        text=True,
        check=False,
    )
    combined = (res.stdout or "") + "\n" + (res.stderr or "")
    if "Welcome to GitLab" in combined:
        print("[OK] Handshake SSH con GitLab verificado.")
        return True
    print(f"[ADVERTENCIA] SSH GitLab devolvió código {res.returncode}: {combined.strip()[:200]}")
    return False


def run_prechecks() -> None:
    # El «control remoto» de la prueba en emulador (tools/emulador) nunca puede ir en la app publicada.
    if any((REPO_ROOT / "app" / "src").rglob("EmuDriver.kt")):
        raise RuntimeError("Hay un EmuDriver.kt en app/src: es de la prueba en emulador. Borrá app/src/release y volvé a intentar.")
    print("Ejecutando chequeos de sincronía, JS y pruebas unitarias...")
    for args_list in PY_CHECKS:
        if (REPO_ROOT / args_list[0]).is_file():
            run_checked(f"Python check {' '.join(args_list)}", [sys.executable, *args_list])

    for js_file in JS_CHECKS:
        if (REPO_ROOT / js_file).is_file():
            run_checked(f"node --check {js_file}", ["node", "--check", js_file])

    cmd, env = gradle_cmd(":app:testDebugUnitTest", "--no-daemon")
    with linux_gradle_properties_guard():
        run_checked("Gradle :app:testDebugUnitTest", cmd, env=env)
    print("[OK] Pruebas unitarias y chequeos de sincronía OK.")


def run_promote_beta(args: argparse.Namespace) -> int:
    print("=== Promoviendo LockSuite BETA -> ESTABLE ===")
    if not VERSION_BETA_JSON_FILE.is_file():
        raise RuntimeError(f"No existe {VERSION_BETA_JSON_FILE}. Publica primero una Beta.")
    if not BETA_APK_FILE.is_file():
        raise RuntimeError(f"No existe {BETA_APK_FILE}. Publica primero una Beta.")

    beta_json = json.loads(VERSION_BETA_JSON_FILE.read_text(encoding="utf-8-sig"))
    beta_code = int(beta_json["versionCode"])
    beta_name = str(beta_json["versionName"])
    expected_sha = str(beta_json.get("sha256") or "").lower()

    if args.expected_version and beta_name != args.expected_version:
        raise RuntimeError(f"La Beta actual es '{beta_name}', no coincide con --expected-version '{args.expected_version}'.")

    actual_sha = sha256_file(BETA_APK_FILE).lower()
    if expected_sha and actual_sha != expected_sha:
        raise RuntimeError(f"SHA-256 de locksuite-beta.apk ({actual_sha}) no coincide con version-beta.json ({expected_sha}).")

    ensure_public_assets_present()

    apk_dest_latest = PUBLIC_DIR / "locksuite-latest.apk"
    apk_dest_mdm = PUBLIC_DIR / "LockSuite_MDM.apk"
    apk_dest_installer = PUBLIC_DIR / "installer" / "apk" / "normal.apk"

    if args.dry_run:
        print(f"[DRY-RUN] Validación de promoción OK: {beta_name} (Código {beta_code}) SHA-256: {actual_sha}")
        run_checked("firebase auth check", [firebase_bin(), "projects:list", "--non-interactive"], cwd=ADMIN_BACKEND_DIR, env=firebase_env())
        run_checked("sync_ota_r2.py --dry-run", [sys.executable, "tools/sync_ota_r2.py", "--dry-run"])
        run_checked("sync_panel_r2.py --dry-run", [sys.executable, "tools/sync_panel_r2.py", "--dry-run"])
        check_gitlab_ssh_dry_run()
        return 0

    shutil.copy2(BETA_APK_FILE, apk_dest_latest)
    shutil.copy2(BETA_APK_FILE, apk_dest_mdm)
    if apk_dest_installer.parent.is_dir():
        shutil.copy2(BETA_APK_FILE, apk_dest_installer)
    write_stable_version_json(beta_code, beta_name, actual_sha)
    print(f"[OK] Promovido localmente: {beta_name} (Código {beta_code}) SHA-256: {actual_sha}")

    ota_r2_ok = False
    if (REPO_ROOT / "tools/sync_ota_r2.py").is_file():
        try:
            run_checked("sync_ota_r2.py", [sys.executable, "tools/sync_ota_r2.py", "--verify-https"])
            ota_r2_ok = True
        except Exception as exc:
            print(f"[ADVERTENCIA] Falló sync_ota_r2.py: {exc}")

    run_checked(
        "firebase deploy --only hosting",
        [firebase_bin(), "deploy", "--only", "hosting", "--project", "locksuite-nueva", "--non-interactive"],
        cwd=ADMIN_BACKEND_DIR,
        env=firebase_env(),
    )

    panel_r2_ok = False
    if (REPO_ROOT / "tools/sync_panel_r2.py").is_file():
        try:
            run_checked("sync_panel_r2.py", [sys.executable, "tools/sync_panel_r2.py", "--prune", "--verify-https"])
            panel_r2_ok = True
        except Exception as exc:
            print(f"[ADVERTENCIA] Falló sync_panel_r2.py: {exc}")

    github_ok = False
    gitlab_ok = False
    release_tag = f"v{beta_name}"
    if not args.skip_git_push:
        stage_files = [
            "admin-backend/public/version.json",
            "admin-backend/public/locksuite-latest.apk",
            "admin-backend/public/LockSuite_MDM.apk",
            "admin-backend/public/installer/apk/normal.apk",
        ]
        github_ok, gitlab_ok = git_commit_tag_push(
            stage_files,
            f"Promocion a estable: version {beta_name} (Codigo {beta_code})",
            release_tag,
        )

    backup_ok = False
    if not args.skip_backup and (REPO_ROOT / "tools/backup_locksuite.py").is_file():
        try:
            bk_cmd = [sys.executable, "tools/backup_locksuite.py"]
            if is_ci():
                bk_cmd.append("--skip-secrets")
            run_checked("backup_locksuite.py", bk_cmd)
            backup_ok = True
        except Exception as exc:
            print(f"[ADVERTENCIA] Falló el respaldo automático: {exc}")

    print()
    print(f"================ PROMOCION A ESTABLE ({beta_name} / {beta_code}) ================")
    print(f"  Firebase Hosting    : OK (version.json = {beta_name} / {beta_code})")
    print(f"  Cloudflare OTA R2   : {'OK (ota.locksuite.download)' if ota_r2_ok else 'ADVERTENCIA'}")
    print(f"  Cloudflare Panel R2 : {'OK (panel.locksuite.download)' if panel_r2_ok else 'ADVERTENCIA'}")
    print(f"  GitHub (origin)     : {'OK (' + release_tag + ')' if github_ok else 'OMITIDO'}")
    print(f"  GitLab (gitlab)     : {'OK (' + release_tag + ')' if gitlab_ok else 'ADVERTENCIA / OMITIDO'}")
    print(f"  Respaldo R2 + Local : {'OK' if backup_ok else 'ADVERTENCIA / OMITIDO'}")
    print("============================================================================")
    return 0


def run_build_and_deploy(args: argparse.Namespace) -> int:
    is_beta = args.channel == "beta"
    print(f"=== Iniciando automatización de despliegue para Lock Suite [CANAL: {args.channel.upper()}] ===")

    if not GRADLE_FILE.is_file():
        raise RuntimeError("No se encontró app/build.gradle.kts.")

    gradle_content = GRADLE_FILE.read_text(encoding="utf-8")
    code_match = re.search(r"versionCode\s*=\s*(\d+)", gradle_content)
    name_match = re.search(r'versionName\s*=\s*"([^"]+)"', gradle_content)
    if not code_match or not name_match:
        raise RuntimeError("No se pudo extraer versionCode/versionName de app/build.gradle.kts.")

    current_code = int(code_match.group(1))
    current_name = name_match.group(1)
    stable_code = read_version_code_from_json(VERSION_JSON_FILE)
    beta_code_existing = read_version_code_from_json(VERSION_BETA_JSON_FILE)
    new_code = max(current_code, stable_code, beta_code_existing) + 1

    version_name = args.version_name.strip() if args.version_name else ""
    if not version_name:
        parts = current_name.split(".")
        if len(parts) == 3 and parts[2].isdigit():
            version_name = f"{parts[0]}.{parts[1]}.{int(parts[2]) + 1}"
        else:
            version_name = f"{current_name}.1"

    print(f"Versión actual: {current_name} (gradle={current_code}, estable={stable_code}, beta={beta_code_existing})")
    print(f"Nueva versión [{args.channel.upper()}]: {version_name} (Código: {new_code})")

    if not args.skip_tests:
        run_prechecks()

    if args.dry_run:
        print("=== Modo --dry-run: compilando firmado y verificando integraciones sin mutar producción ===")
        ensure_public_assets_present()
        cmd, env = gradle_cmd("clean", "assembleRelease", "--no-daemon")
        with linux_gradle_properties_guard():
            run_checked("Gradle clean assembleRelease (dry-run)", cmd, env=env)
        apk_source = REPO_ROOT / "app/build/outputs/apk/release/app-release.apk"
        admin_apk_source = REPO_ROOT / "admin-app/build/outputs/apk/release/admin-app-release.apk"
        if not apk_source.is_file():
            raise RuntimeError(f"No se encontró el APK compilado en {apk_source}")
        print(f"[OK] app-release.apk firmado generado ({apk_source.stat().st_size:,} bytes).")
        if admin_apk_source.is_file():
            print(f"[OK] admin-app-release.apk firmado generado ({admin_apk_source.stat().st_size:,} bytes).")

        run_checked(
            "firebase auth check",
            [firebase_bin(), "projects:list", "--non-interactive"],
            cwd=ADMIN_BACKEND_DIR,
            env=firebase_env(),
        )
        ota_ok = False
        panel_ok = False
        store_ok = False
        if (REPO_ROOT / "tools/sync_ota_r2.py").is_file():
            run_checked("sync_ota_r2.py --dry-run", [sys.executable, "tools/sync_ota_r2.py", "--dry-run"])
            ota_ok = True
        if (REPO_ROOT / "tools/sync_panel_r2.py").is_file():
            run_checked("sync_panel_r2.py --dry-run", [sys.executable, "tools/sync_panel_r2.py", "--dry-run"])
            panel_ok = True
        if (REPO_ROOT / "tools/sync_store_r2.py").is_file():
            run_checked("sync_store_r2.py --dry-run", [sys.executable, "tools/sync_store_r2.py", "--dry-run"])
            store_ok = True
        gitlab_ssh_ok = check_gitlab_ssh_dry_run()

        print()
        print(f"================ RESUMEN DRY-RUN [{args.channel.upper()}] ================")
        print("  Checks + Tests      : OK" if not args.skip_tests else "  Checks + Tests      : OMITIDOS")
        print("  Build Release Firm. : OK (app + admin-app)")
        print("  Assets Públicos R2  : OK (5/5 presentes)")
        print("  Firebase Auth       : OK")
        print(f"  Cloudflare OTA R2   : {'OK (dry-run)' if ota_ok else 'OMITIDO'}")
        print(f"  Cloudflare Panel R2 : {'OK (dry-run)' if panel_ok else 'OMITIDO'}")
        print(f"  Cloudflare Store R2 : {'OK (dry-run)' if store_ok else 'OMITIDO'}")
        print(f"  GitLab SSH          : {'OK' if gitlab_ssh_ok else 'ADVERTENCIA'}")
        print("==========================================================")
        return 0

    ensure_public_assets_present()

    # Actualizar build.gradle.kts recién después de pasar verificaciones
    new_gradle = re.sub(r"versionCode\s*=\s*\d+", f"versionCode = {new_code}", gradle_content, count=1)
    new_gradle = re.sub(r'versionName\s*=\s*"[^"]+"', f'versionName = "{version_name}"', new_gradle, count=1)
    GRADLE_FILE.write_text(new_gradle, encoding="utf-8")

    # Compilar APK release limpiando caché previamente
    cmd, env = gradle_cmd("clean", "assembleRelease", "--no-daemon")
    with linux_gradle_properties_guard():
        run_checked("Gradle clean assembleRelease", cmd, env=env)

    apk_source = REPO_ROOT / "app/build/outputs/apk/release/app-release.apk"
    admin_apk_source = REPO_ROOT / "admin-app/build/outputs/apk/release/admin-app-release.apk"
    admin_apk_dest = PUBLIC_DIR / "LockSuite_Admin.apk"

    if not apk_source.is_file():
        raise RuntimeError(f"No se encontró el APK compilado en {apk_source}")
    if admin_apk_source.is_file():
        shutil.copy2(admin_apk_source, admin_apk_dest)

    stage_files = ["app/build.gradle.kts", "admin-backend/public/LockSuite_Admin.apk"]
    if is_beta:
        shutil.copy2(apk_source, BETA_APK_FILE)
        apk_sha256 = sha256_file(BETA_APK_FILE).lower()
        write_beta_version_json(new_code, version_name, apk_sha256)
        stage_files.extend(["admin-backend/public/locksuite-beta.apk", "admin-backend/public/version-beta.json"])
        print(f"[OK] BETA publicada localmente: locksuite-beta.apk + version-beta.json (estable NO tocado). SHA-256: {apk_sha256}")
    else:
        apk_dest_latest = PUBLIC_DIR / "locksuite-latest.apk"
        apk_dest_mdm = PUBLIC_DIR / "LockSuite_MDM.apk"
        apk_dest_installer = PUBLIC_DIR / "installer" / "apk" / "normal.apk"
        shutil.copy2(apk_source, apk_dest_latest)
        shutil.copy2(apk_source, apk_dest_mdm)
        if apk_dest_installer.parent.is_dir():
            shutil.copy2(apk_source, apk_dest_installer)
        apk_sha256 = sha256_file(apk_dest_latest).lower()
        write_stable_version_json(new_code, version_name, apk_sha256)
        stage_files.extend([
            "admin-backend/public/locksuite-latest.apk",
            "admin-backend/public/LockSuite_MDM.apk",
            "admin-backend/public/installer/apk/normal.apk",
            "admin-backend/public/version.json",
        ])
        print(f"[OK] ESTABLE publicada localmente: locksuite-latest.apk + version.json. SHA-256: {apk_sha256}")

    # HaGeZi R2 (best-effort)
    hagezi_r2_ok = False
    if (REPO_ROOT / "tools/sync_hagezi_r2.py").is_file():
        try:
            run_checked("sync_hagezi_r2.py", [sys.executable, "tools/sync_hagezi_r2.py", "--if-stale-hours", "24"])
            hagezi_r2_ok = True
        except Exception as exc:
            print(f"[ADVERTENCIA] Falló la sincronización de HaGeZi R2: {exc}")

    # OTA R2 público ANTES de Hosting
    ota_r2_ok = False
    if (REPO_ROOT / "tools/sync_ota_r2.py").is_file():
        try:
            run_checked("sync_ota_r2.py", [sys.executable, "tools/sync_ota_r2.py", "--verify-https"])
            ota_r2_ok = True
        except Exception as exc:
            print(f"[ADVERTENCIA] Falló sync_ota_r2.py: {exc}. El fallback en Firebase seguirá operando.")

    # Firebase Hosting/DB primero y Functions en try/except separado
    fb_env = firebase_env()
    run_checked(
        "firebase deploy --only hosting,database",
        [firebase_bin(), "deploy", "--only", "hosting,database", "--project", "locksuite-nueva", "--non-interactive"],
        cwd=ADMIN_BACKEND_DIR,
        env=fb_env,
    )
    functions_ok = False
    try:
        run_checked(
            "firebase deploy --only functions",
            [firebase_bin(), "deploy", "--only", "functions", "--project", "locksuite-nueva", "--non-interactive"],
            cwd=ADMIN_BACKEND_DIR,
            env=fb_env,
        )
        functions_ok = True
    except Exception as exc:
        print(f"[ADVERTENCIA] Falló el despliegue de Cloud Functions: {exc}. Hosting y Database ya están live.")

    # Panel R2
    panel_r2_ok = False
    if (REPO_ROOT / "tools/sync_panel_r2.py").is_file():
        try:
            run_checked("sync_panel_r2.py", [sys.executable, "tools/sync_panel_r2.py", "--prune", "--verify-https"])
            panel_r2_ok = True
        except Exception as exc:
            print(f"[ADVERTENCIA] Falló sync_panel_r2.py: {exc}. Firebase sigue publicado.")

    # Store R2
    store_r2_ok = False
    if (REPO_ROOT / "tools/sync_store_r2.py").is_file():
        try:
            run_checked("sync_store_r2.py", [sys.executable, "tools/sync_store_r2.py", "--prune"])
            store_r2_ok = True
        except Exception as exc:
            print(f"[ADVERTENCIA] Falló sync_store_r2.py: {exc}. GCS seguirá operando.")

    # Cloudflare Workers (si se pidió o cambiaron en HEAD)
    workers_ok: bool | None = None
    if (args.deploy_workers or workers_changed_in_head()) and (REPO_ROOT / "tools/cloudflare/deploy_worker.py").is_file():
        try:
            run_checked("deploy_worker.py", [sys.executable, "tools/cloudflare/deploy_worker.py"])
            workers_ok = True
        except Exception as exc:
            print(f"[ADVERTENCIA] Falló deploy_worker.py: {exc}")
            workers_ok = False

    # Git commit, tag y push doble
    release_tag = f"v{version_name}-beta" if is_beta else f"v{version_name}"
    commit_msg = (
        f"Actualizacion automatica BETA a version {version_name} (Codigo {new_code})"
        if is_beta
        else f"Actualizacion automatica a version {version_name} (Codigo {new_code})"
    )
    github_ok = False
    gitlab_ok = False
    if not args.skip_git_push:
        github_ok, gitlab_ok = git_commit_tag_push(stage_files, commit_msg, release_tag)

    # Respaldo automático
    backup_ok = False
    if not args.skip_backup and (REPO_ROOT / "tools/backup_locksuite.py").is_file():
        try:
            bk_cmd = [sys.executable, "tools/backup_locksuite.py"]
            if is_ci():
                bk_cmd.append("--skip-secrets")
            run_checked("backup_locksuite.py", bk_cmd)
            backup_ok = True
        except Exception as exc:
            print(f"[ADVERTENCIA] Falló el respaldo automático: {exc}")

    print()
    print(f"================ RESUMEN DEL DESPLIEGUE [{args.channel.upper()}] ({version_name} / {new_code}) ================")
    print(f"  Canal publicado     : {args.channel.upper()}" + (f" (estable intacto en {stable_code})" if is_beta else ""))
    print("  Firebase Hosting/DB : OK")
    print(f"  Firebase Functions  : {'OK' if functions_ok else 'CON ADVERTENCIA (ver arriba)'}")
    print(f"  Cloudflare HaGeZi   : {'OK (ota.locksuite.download/hagezi)' if hagezi_r2_ok else 'ADVERTENCIA - revisar'}")
    print(f"  Cloudflare OTA R2   : {'OK (ota.locksuite.download)' if ota_r2_ok else 'ADVERTENCIA - revisar'}")
    print(f"  Cloudflare Panel R2 : {'OK (panel.locksuite.download)' if panel_r2_ok else 'ADVERTENCIA - revisar'}")
    print(f"  Cloudflare Store R2 : {'OK (store.locksuite.download)' if store_r2_ok else 'ADVERTENCIA - revisar'}")
    if workers_ok is not None:
        print(f"  Cloudflare Workers  : {'OK' if workers_ok else 'ADVERTENCIA - revisar'}")
    print(f"  GitHub (origin)     : {'OK (main + ' + release_tag + ')' if github_ok else 'OMITIDO'}")
    print(f"  GitLab (gitlab)     : {'OK (main + ' + release_tag + ')' if gitlab_ok else 'ADVERTENCIA / OMITIDO'}")
    print(f"  Respaldo R2 + Local : {'OK' if backup_ok else 'ADVERTENCIA / OMITIDO'}")
    if is_beta:
        print(f'  Para pasar a estable: python tools/deploy_all.py --promote-beta --expected-version "{version_name}"')
    print("==================================================================================")
    return 0


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(line_buffering=True)

    parser = argparse.ArgumentParser(description="Despliegue automático multiplataforma de LockSuite")
    parser.add_argument("--channel", choices=["beta", "stable"], default="beta")
    parser.add_argument("--version-name", default="")
    parser.add_argument("--promote-beta", action="store_true")
    parser.add_argument("--expected-version", default="")
    parser.add_argument("--skip-tests", action="store_true")
    parser.add_argument("--skip-backup", action="store_true")
    parser.add_argument("--skip-git-push", action="store_true")
    parser.add_argument("--deploy-workers", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    if args.promote_beta:
        return run_promote_beta(args)
    return run_build_and_deploy(args)


if __name__ == "__main__":
    raise SystemExit(main())
