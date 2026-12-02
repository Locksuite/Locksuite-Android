# Plan Maestro de Confiabilidad, Seguridad y Estándares Empresariales — LockSuite

> Documento vivo de seguimiento. A medida que completamos cada punto, se marca `[x]` con la fecha y el detalle de lo realizado.

---

## 1. Activos Críticos e Inmunidad ante Bloqueos (Prioridad Máxima)

### 1.1 Resguardo de la Llave de Firma del APK (Regla 3-2-1)
- [x] **Ubicar y respaldar el keystore de producción** (`E:\Documentos\locksuite-release-key.jks`, alias `locksuite-alias`, credenciales en [local.properties](file:///e:/Documentos/Lock%20Suite%20segunda%20version/local.properties)) — *Ubicado el 2/12/2026; pendiente que el usuario guarde las copias externas 3-2-1.*
- [ ] Guardar copia + contraseñas en un gestor de contraseñas empresarial (ej. Bitwarden / 1Password) con acceso de emergencia.
- [ ] Guardar 2 copias físicas cifradas (pendrives cifrados con VeraCrypt o 7-Zip AES-256 en dos ubicaciones distintas).
- [x] Guardar 1 copia cifrada en nube independiente de Google (Cloudflare R2 privado `locksuite-backups`) — *Subido `secrets_2026-12-02_14-15-26.zip.enc` el 2/12/2026.*
- [ ] *(Recomendado a futuro)* Separar una llave de firma distinta para apps secundarias (ej. `com.lockfox.messagespro`) para no exponer la llave maestra del MDM.

### 1.2 Inmunidad ante Bloqueo de Cuenta Google / Firebase (`locksuite-nueva`)
- [x] **Agregar Owners de respaldo en Google Cloud IAM / Firebase (`locksuite-nueva`):** — *Completado el 2/12/2026 desde `imc112818@gmail.com` (aceptar el correo de invitación si Google lo pide):*
  - [x] `xscel00@gmail.com` como Propietario (Owner).
  - [x] `xscel05@gmail.com` como Propietario (Owner).
  - [x] `Israel.chueke@gmail.com` como Propietario (Owner).
- [ ] Configurar **2FA con app autenticadora / llave física** en todas las cuentas Owner.
- [ ] Agregar **tarjeta de crédito secundaria** en Google Cloud Billing y activar alertas de presupuesto.
- [x] **Copia de seguridad externa en Google Drive alternativo (`isrameir@agudatdodim.org`):** — *Subido por el usuario el 2/12/2026 en `Mi unidad > Locksuite backup copia de seguridad ...` (`LockSuite_Backups_Local`).*
  - [x] Respaldo del código fuente completo, configuración de Firebase, reglas, funciones y documentación (con secretos/firmas cifrados con AES-256-GCM en `secrets_*.zip.enc` y `rtdb_*.json.gz.enc`).
- [ ] **Backup automático diario de Firebase Realtime Database fuera de Google:**
  - [ ] Activar Automated Backups diarios en Firebase Console (Plan Blaze).
- [x] Implementar script automático de backup (`tools/backup_locksuite.py`) que exporta Firebase RTDB (`rtdb_*.json.gz.enc`), empaqueta el código fuente (`source_*.zip`, ~17 MB), cifra con AES-256-GCM los 8 archivos de llaves/credenciales/SSH (`secrets_*.zip.enc`) y respalda los APKs pesados (`wallpapers.apk`, `FoxMessages.apk`, `FoxSearch.apk`, etc.) deduplicados por SHA-256 en `assets/`, con copia local en `E:\Documentos\LockSuite_Backups_Local\` y subida a Cloudflare R2 con retención automática — *Auditado y verificado de punta a punta el 2/12/2026 (descarga y descifrado real desde R2 verificando SHA-256 byte por byte).*
- [ ] **Aislamiento de cuentas:** confirmar que la cuenta secundaria de Aurora (`xscel00@gmail.com` o la que corresponda) no comparta teléfono/correo de recuperación ni tarjeta con la cuenta principal de facturación.

### 1.3 Inmunidad ante Bloqueo de GitHub (`Locksuite/Locksuite-Android`)
- [x] **Configurar Mirror privado en GitLab** (repositorio privado espejo con todo el historial de commits y tags) — *Completado el 2/12/2026: repositorio privado `git@gitlab.com:locksuite-group/Locksuite-android.git` configurado con clave SSH `~/.ssh/id_ed25519_gitlab`; los 285 commits de `main` y todos los tags sincronizados.*
- [x] Automatizar el `git push` doble (GitHub + GitLab) y el respaldo automático desde [deploy_all.ps1](file:///e:/Documentos/Lock%20Suite%20segunda%20version/deploy_all.ps1) — *Implementado y auditado el 2/12/2026: chequeos `check_*.py`, `gen_*_js.py --check`, `node --check` y `:app:testDebugUnitTest` corren ANTES de subir `versionCode`, manejo seguro de stderr en PowerShell 5.1, tags `vX.Y.Z`, push a `origin` y `gitlab`, y ejecución de `tools/backup_locksuite.py` hacia R2.*
- [ ] **Pasar el repositorio de GitHub a PRIVADO** (`B.2`) para dejar de exponer el código fuente, reglas de Firebase, clave HMAC de presets (`B.5`) y mapa de evasión.
- [x] Verificar/reforzar `.gitignore` (`scratch/`, `*.jks`, `*.enc`, `.r2_backup_config.json`, `*firebase-adminsdk*.json`) (`B.32`) — *Verificado el 2/12/2026 en [.gitignore](file:///e:/Documentos/Lock%20Suite%20segunda%20version/.gitignore).* *(Limpieza histórica de commits antiguos de `scratch/` en Git queda pendiente si se requiere).*
- [ ] Agregar una segunda cuenta como `Owner` en la organización `Locksuite` en GitHub con 2FA.

### 1.4 Dominio Propio como Puente de Rescate (Anti-Lock-in y Anti-Techloq)
- [x] Investigar y elegir registrador confiable y económico (Cloudflare / Porkbun / Spaceship — ver análisis) — *Investigado el 2/12/2026: Cloudflare Registrar.*
- [x] Registrar dominio propio y delegar DNS en Cloudflare — *Completado el 2/12/2026: **`locksuite.download`** activo en Cloudflare (`Israel.chueke@gmail.com`).*
- [x] Configurar `ota.locksuite.download` (R2 público `locksuite-ota` con `version.json`, APKs OTA y `/classic/` de Tienda Clásica) y `store.locksuite.download` (Cloudflare Worker `locksuite-store-proxy` + R2 `locksuite-store` con fallback streaming hacia GCS y `ota.locksuite.download`) — *Completado y verificado en vivo por HTTPS (`200`/`206` Range) el 2/12/2026.* *(Pendiente: conectar `panel.locksuite.download` en Hosting/Pages si se requiere panel web fuera de `web.app`; ya quedó permitido en `admin-app` y backend).*
- [x] Actualizar la app Android (`OtaUrlResolver.kt`, `SelfUpdater.kt`, `AuroraStoreCatalog.kt`, `RemoteInstallPolicy.kt`, `StoreInstallManager.kt`, `WhitelistCatalog.kt`), backend/panel, `version.json` y `deploy_all.ps1` para consultar múltiples servidores (`ota.locksuite.download` / `store.locksuite.download` + Google/GitHub) con conmutación automática ante fallos — *Implementado y verificado en PC el 2/12/2026 (`B.145`), incluido desde `0.7.11` (`174`); pendiente confirmación final en equipo físico.*

---

## 2. Estabilidad Operativa y Despliegues Profesionales

- [ ] **Canales de actualización (`canary` / `stable`) en `version.json` (`B.85.6`):** probar cada versión 24–72 h en 3–5 equipos piloto antes de liberar a toda la flota.
- [ ] **Entorno de Staging separado (`locksuite-staging`):** proyecto Firebase aparte para probar panel, Cloud Functions y `database.rules.json` antes de producción.
- [ ] **Endurecer `deploy_all.ps1`:**
  - [ ] Quitar `git add .` automático (evitar subir archivos sueltos o sobrescribir producción por accidente).
  - [ ] Exigir que pasen `:app:testDebugUnitTest`, `tools/check_*.py`, tests Node y `tools/rules_tests` antes de desplegar.
- [ ] **CI/CD automático (GitHub Actions / GitLab CI) (`B.85.5`):** correr pruebas unitarias, chequeos de sincronía y emulador de reglas en cada push.
- [ ] **Plan de Rollback documentado:** tags en Git por cada release + archivo de los últimos 5 APKs compilados.
- [ ] **Monitoreo externo de Uptime + Alertas:** UptimeRobot / Better Stack vigilando panel, `/api/sendCommand` y `version.json` cada 5 min + Crashlytics (`B.85.4`) o alertas automáticas desde `deviceDiag`.

---

## 3. Seguridad de Nivel Empresarial (Deuda Técnica Crítica)

- [ ] **Firma asimétrica ECDSA P-256 para presets (`B.5`):** reemplazar la clave HMAC compartida (`LockSuiteMDM_Preset_HMAC_SecretKey_2026`) por clave privada en Cloud Functions + Secret Manager y clave pública en la app.
- [ ] **Aislamiento multi-administrador / Multi-tenant (`B.85.1`):** asignar dueño/organización por dispositivo en reglas y Cloud Functions antes de sumar operadores o clientes al panel.
- [ ] **Identidad criptográfica fuerte por dispositivo (`B.3`):** migrar de Auth anónima a Custom Tokens emitidos por Cloud Function en el alta (o Firebase App Check) para eliminar el rodeo de re-vinculación (`B.113`).
- [ ] **Escala de base de datos (`B.85.3`):** separar nodos pesados (`apps`, auditorías) a `deviceDetails/<id>` para no descargar toda la flota al abrir el panel cuando supere ~100–200 equipos.
