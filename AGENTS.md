# Instrucciones para agentes de IA — LockSuite

Antes de editar código, leé [LOCKSUITE_CONTEXTO_PARA_IA.md](LOCKSUITE_CONTEXTO_PARA_IA.md).

## Cómo desplegar desde Antigravity Web (Remote Agents)

El despliegue completo en la nube corre en **GitHub Actions** (`Locksuite/Locksuite-Android`), usando los secretos cifrados ya cargados en GitHub (`LOCKSUITE_SECRETS_ENC_B64` y `LOCKSUITE_BACKUP_PASSWORD`):

1. Hacé tus cambios y ejecutá las verificaciones que tengas disponibles:
   - `python3 tools/check_command_sync.py` (y el resto de `tools/check_*.py`)
   - `node --check` sobre los JS tocados
   - Si tenés Android SDK/Gradle en Linux, pasá `-Djavax.net.ssl.trustStoreType=jks` para evitar el `WINDOWS-ROOT` de `gradle.properties`.
2. Hacé commit **solo** de los archivos que modificaste (evitá `git add .` a ciegas) y `git push origin main`.
3. El push a `main` dispara automáticamente `.github/workflows/deploy-beta.yml`, que ejecuta `tools/deploy_all.py --channel beta`:
   - Restaura secretos y los 5 binarios públicos `.gitignore` desde R2 (`tools/ci_bootstrap.py`).
   - Corre chequeos Python, `node --check` y `:app:testDebugUnitTest`.
   - Sube `versionCode`/`versionName`, compila `:app` y `:admin-app` release firmados y publica **solo BETA** (`locksuite-beta.apk` y `version-beta.json`).
   - Sincroniza HaGeZi, OTA R2, Firebase Hosting/DB/Functions, Panel R2 y Store R2 (y Cloudflare Workers si cambiaron en `HEAD`).
   - Commitea/taggea (`[skip ci]`), pushea a GitHub (`origin`) y GitLab (`gitlab`), y corre `tools/backup_locksuite.py --skip-secrets`.
4. Si el cambio es **puramente documental** y no debe disparar build/deploy, agregá `[skip ci]` al mensaje del commit.

## Reglas de seguridad y canales

- **NUNCA** dispares `.github/workflows/promote-stable.yml` ni ejecutes `--promote-beta` sin orden explícita del dueño indicando la versión exacta (ej. *"la 0.7.32 a estable"*).
- **NUNCA** commitees secretos, `.jks`, `local.properties`, `google-services.json`, Service Account JSON, `.r2_backup_config.json` ni llaves SSH/SOS.
- Desde la PC Windows local sigue vigente `.\deploy_all.ps1`. Sus commits (`Actualizacion automatica ...` / `Promocion a estable:`) son ignorados por GitHub Actions para no duplicar despliegues.
