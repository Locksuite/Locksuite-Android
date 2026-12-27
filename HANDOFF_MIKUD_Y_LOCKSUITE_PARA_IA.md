# Handoff para la próxima IA: Mikud (`org.mikud.app`) y LockSuite (`com.ejemplo.locksuite`)

Este documento resume exactamente el estado en GitHub, todas las decisiones ya confirmadas por el dueño, la auditoría completa de `Mikud`, los bugs críticos detectados y el plan exacto de trabajo para continuar sin perder contexto ni repetir preguntas.

> **REGLA CRÍTICA DE PRIVACIDAD:** Este archivo vive únicamente en `Locksuite/Locksuite-Android`. **NUNCA** copiarlo ni referenciarlo dentro de `Locksuite/Mikud`.

---

## 1. Estado actual en GitHub

Ambos repositorios están **limpios** en `main` (sin código roto ni cambios a medio hacer):

- **`Locksuite/Mikud`** (`main` @ `1d899ce`):
  - **✅ Pasos 1–4 COMPLETADOS, VERIFICADOS y PUSHEADOS en `main`** (NO rehacerlos).
  - Incluye: migración completa `org.nivut.app` → **`org.mikud.app`** (6 clases `Mikud*`, `MIKUD-SOS-v1`, `MSOS1C:`/`MSOS1R:`, `*#*#64583#*#*` / `*#*#76700#*#*`, `Mikud_Preset_Integrity_Key_2026_v1`, `versionCode = 2`, `versionName = "1.0.0"`), Perfil 3 (`internet_filtrado` / `NetworkMode.DNS_FILTER`) + fix del bypass DNS en Perfil 2 + conectividad temporal de Google Play en `PlayStoreSurgicalManager`/`UpdateFlowManager`, `BootReceiver` completo, presets `.mikud` completos, restricciones Android 14/15 (`no_assist_content`, `no_add_clone_profile`, `no_add_private_space` con gating `sdkInt`), módulos offline (`ChromePolicy` B.161, `AssistantBlockPolicy` B.163, `ShopAppsNoImagesPolicy` B.167B, `PlayStoreSurgicalPolicy` B.164 rev.3 + `PlayStoreModeGroup` offline, fixes `B.158`), 12 IDs corregidos de `IsraeliAppCatalog`, `LocaleManager` + paridad de **1.183 claves** en `values`/`values-en`/`values-iw`/`values-he`, `EmergencyActivity`, `BlockAccessibilityActivity`, `LoginActivity`, `WhatsAppMediaCleaner`, `WhitelistCatalogIo`, `appType` en inglés (`user`/`preinstalled`/`system`), y `PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM` estampado en `docs/index.html`.
  - **Verificación ejecutada sobre `1d899ce`:**
    - `rg -i "nivut|nsos1|64888|78742|locksuite|kosherlock|lockfox|chueke"` = **0 matches**.
    - `rg -i "mercadopago|mercadolibre|santander"` (excluyendo `hagezi-light.txt`) = **0 matches**.
    - `node --check docs/js/main.js docs/js/lang-early.js docs/js/qr.js` = **OK**.
    - `:app:testDebugUnitTest`: **56 suites, 599/599 tests PASS** (`failures=0, errors=0, skipped=0`).
    - `:app:assembleRelease` (R8 + `lintVitalRelease`): **BUILD SUCCESSFUL** (`app-release.apk` 5.5 MB, SHA-256 `97f71143e809d4b72298f044aebab00c87fdf0a12a213a7e4368dfa458769068`), verificado con `apksigner verify --print-certs` (`CN=Mikud, O=Mikud`, cert SHA-256 `b314586c16b56f42ff6eb529f1db99041c9f4d61d16ea3f4d627f1cb9c20e746`).
  - **Claves públicas ya estampadas (NO hay claves privadas en git):**
    - `PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM`: `sxRYbBa1b0L_brUp8duZBByfTWHRbqP01ifxy5wg50Y`
    - `SOS_RELEASE_PUBKEY` (Ed25519): `0IXFElv/X5mSRBxRhzshe1mcrS42oppQfWaI/ZtNC24=`
    - Las claves privadas viven fuera de git (en la VM original en `/home/antigravity/mikud-private-keys/`, nunca commiteadas). Si la próxima IA compila un release firmado en otra máquina sin acceso a ese keystore, deberá generar un keystore y/o par Ed25519 SOS nuevos y actualizar esos dos valores públicos.
- **`Locksuite/Locksuite-Android`** (`main` @ previo a este doc update):
  - Versión actual: `0.7.30` (`versionCode 193`), con `B.168` (Tienda Camino A FDFE) implementado en PC pero pendiente de verificación en equipo físico.
  - Sin backports de `Mikud` todavía.

### Qué LE FALTA ejecutar a la próxima IA (NO rehacer Pasos 1–4 de `Mikud`)
1. **`Mikud` — Paso 5 únicamente:** instalador WebADB bilingüe HE/EN (`docs/installer/`), pulido final de `docs/index.html`, `support/sos-signer.html` bilingüe, `installer/Mikud-Installer.cmd`, `.github/workflows/release.yml` y `README.md` limpio.
2. **`LockSuite` — Sección 4 completa:** backport de las funciones y mejoras de seguridad de `Mikud` hacia `Locksuite/Locksuite-Android` (conservando la UI actual de LockSuite y compatibilidad `pin_security.js`/flota) + checks Python/Node + Gradle tests y Release R8 (y par Ed25519 SOS para LockSuite).
3. **Auditoría Red-Team final de ambas apps (`Mikud` y `LockSuite`):** estabilidad (0 crashes, 0 caídas DNS/VPN o internet), anti-evasión (cerrar cualquier bypass del filtro) y seguridad criptográfica/PINs/secretos (0 rastros en `Mikud`).

---

## 2. Decisiones ya confirmadas por el dueño (NO volver a preguntar)

- **A1 — Repo y paquete de `Mikud`:**
  - Trabajar y pushear en `Locksuite/Mikud` (`main`) por ahora (el dueño luego lo copiará a otra cuenta de GitHub y borrará el fork para cortar el grafo público).
  - Cambiar `namespace` y `applicationId` de `org.nivut.app` a **`org.mikud.app`** en todo el proyecto (código, Manifest, ProGuard, widgets, SOS, instaladores, QR y web).
  - **Cero rastros** en `Mikud` de: `LockSuite`, `KosherLock`, `LockFox`, `Nivut`, `Firebase`, `Mercado Pago`, `Mercado Libre`, `Santander`, Argentina, dominios propios (`locksuite.download`) ni nombres/correos del autor.
- **A2 — Mejoras 100% offline de `LockSuite` que se portan a `Mikud`:**
  1. `B.164 rev.3` Guardia segura de Google Play sin imágenes ni cortinas (`PlayStoreSurgicalPolicy.kt` + `PlayStoreSurgicalManager.kt` + `MikudAccessibilityService.kt` + `BlockOverlayManager.kt` sin cortinas `B.157`).
  2. `B.161` Políticas administradas de Google Chrome (`ChromePolicy.kt` — **sin** reglas de Mercado Libre/Argentina).
  3. `B.147–B.151` Verificación Google confinada + QR/Passkeys y `B.153` Activación Device Owner por ADB inalámbrico en Android 11+, más los fixes defensivos `B.158` (ver sección 4.8).
  4. `B.163` Bloqueo Capa 3 de Asistente/Gemini/Circle-to-Search/Lens/Bixby (`AssistantBlockPolicy.kt` + `DISALLOW_CONTENT_CAPTURE` + `no_assist_content`).
  5. `B.167 Parte B` Bloqueo DNS de imágenes/videos en apps nativas **SHEIN** y **AliExpress** (`ShopAppsNoImagesPolicy.kt`).
  6. **NO** restaurar el Launcher Kosher ni el modo teclado/MP3 en `Mikud`.
- **A3 — Backport de `Mikud` -> `LockSuite`:**
  - Portar todas las funciones nuevas, switches y mejoras de seguridad de `Mikud` hacia `LockSuite`.
  - **Mantener intacto el diseño visual (UI) actual de `LockSuite`**, su panel web Firebase, la Tienda FDFE (`B.168`), Tiendas Seguras (`B.167`), los switches de Argentina y el Launcher Kosher.
- **A4 — Claves, builds y despliegue:**
  - Generar keystore propio limpio + par de claves Ed25519 SOS nuevos para `Mikud` (claves privadas **fuera** de git; solo clave pública y checksum de firma en el repo).
  - Generar también par de claves Ed25519 SOS para `LockSuite` (dejando solo la clave pública en `SOS_RELEASE_PUBKEY` y guardando la semilla privada fuera de git para que el dueño la use en `admin-backend/support/sos-signer.html`).
  - Verificar `testDebugUnitTest` y `assembleRelease` (R8) en ambos repos.
  - **Nunca** desplegar `LockSuite` a estable: dejar `main` pusheado para que el dueño ejecute `.\deploy_all.ps1` en su PC Windows con su `.jks` oficial.
- **Nota sobre bypass de cuentas en instalador (parches 2025):**
  - Los parches de Android 2025 (`CVE-2025-48633`) cerraron el exploit anterior para omitir cuentas. **No** intentar desarrollar exploits contra parches de seguridad del SO.
  - Usar flujos oficiales/documentados de Android Enterprise / ADB: QR provisioning, ADB inalámbrico Android 11+, e instalador **WebADB** pulido con detección en vivo de `dpm list-owners`, `pm list users` (secundarios/Guest/Xiaomi Dual Apps `999`/Secure Folder/Private Space), `dumpsys account`, guía OEM (Xiaomi *"USB debugging (Security settings)"*, Samsung *"Auto Blocker"*), botón 1-clic *"Abrir Ajustes de Cuentas"* (`am start -a android.settings.SYNC_SETTINGS`) y **auto-polling cada 3 segundos** para avanzar apenas el usuario quita las cuentas temporalmente.

---

## 3. Plan paso a paso para `Mikud` (`Locksuite/Mikud`)

### Paso 1 — Migración total `org.nivut.app` -> `org.mikud.app` ✅ [COMPLETADO en `main` @ `1d899ce`]
- Mover `app/src/{main,test}/java/org/nivut/app` -> `org/mikud/app`.
- Renombrar las 6 clases `Nivut*` -> `Mikud*`:
  - `NivutApplication` -> `MikudApplication`
  - `NivutAdminReceiver` -> `MikudAdminReceiver`
  - `NivutAccessibilityService` -> `MikudAccessibilityService`
  - `NivutTileService` -> `MikudTileService`
  - `NivutVpnService` -> `MikudVpnService`
  - `NivutTheme` -> `MikudTheme`
- Reemplazar referencias de identidad/protocolo:
  - Dominio SOS: `MIKUD-SOS-v1`, prefijo challenge `MSOS1C:`, prefijo response `MSOS1R:` (reemplazar `NSOS1*`).
  - Códigos de marcador (`SecretCodeReceiver` / Manifest con `android.telephony.action.SECRET_CODE`): `*#*#64583#*#*` (`MIKUD` T9 — abre `LoginActivity`) y `*#*#76700#*#*` (`SOS00` — emergencia SOS). Reemplazar `64888` y `78742`.
  - Clave HMAC de presets: `Mikud_Preset_Integrity_Key_2026_v1`.
  - `app/build.gradle.kts`: `applicationId`/`namespace` `org.mikud.app`, `versionCode = 2`, `versionName = "1.0.0"`, `buildConfigField` para `SOS_RELEASE_PUBKEY` (clave pública Ed25519 nueva) y `MIKUD_UPDATE_REPO` (default `""`).
  - `app/proguard-rules.pro`: `-renamesourcefileattribute SourceFile` y `-dontwarn com.samsung.android.knox.**`.
  - `GitHubReleaseChecker.kt`: quitar cualquier repo hardcoded de `nivut` y no abrir navegador bloqueado.
  - Verificar `rg -i "nivut|nsos1|64888|78742"` = **0 resultados**.

### Paso 2 — Bugs críticos de red, VPN, arranque y presets en `Mikud` ✅ [COMPLETADO en `main` @ `1d899ce`]
1. **Bug grave en Perfil 2 (`ALLOWLIST`) que anulaba el 100% del filtrado DNS (`InternetAccessPolicy.kt` + `MikudVpnService.kt`):**
   - Hoy en Perfil 2 se pone `fullBlock = true` (`0.0.0.0/0` agujero negro) y cada app permitida sale con `builder.addDisallowedApplication(pkg)`, mientras `MikudVpnService.handleDnsQuery` responde bloqueado inmediatamente si `activeFullBlock == true`.
   - Resultado real: al vencer los 3 días de gracia, **ningún filtro DNS** (HaGeZi, Spotify, Maps, WhatsApp media/links/GIFs, SHEIN/AliExpress, whitelist) ve tráfico de las apps permitidas, y **Google Play (`com.android.vending`) queda sin internet** durante `PlayStoreSurgicalManager` y `UpdateFlowManager`.
   - **Solución exacta:**
     - Agregar **Perfil 3 (`PROFILE_FILTERED_DNS = "internet_filtrado"`, `NetworkMode.DNS_FILTER("dns_filtrado")`)** en `EnrollmentProfiles.kt` e `InternetAccessPolicy.kt` con `fullBlock = false`, `lockdown = false`, `allowGoogleAccount = true`, `selectable = true` y `installRestrictionsBlocked = (profile.id != PROFILE_GRACE && offlineInstallRequiresPin)`. Actualizar `EnrollmentProfilesTest.kt`, `InternetAccessPolicyTest.kt` y `GraceExpiryPolicyTest.kt`.
     - En `PolicyManager.getTunnelPlan()`: si `PlayStoreSurgicalManager.isActive(context) || UpdateFlowManager.hasLiveFlow(context)`, usar temporalmente `NetworkMode.DNS_FILTER` (`allowGoogleAccount = true`), y llamar a `syncTunnelForTemporaryPlaySession()` al iniciar y finalizar tanto `PlayStoreSurgicalManager` como `UpdateFlowManager` (reconstruyendo el túnel en Perfiles 1/2 y volviendo a bloquear al cerrar).
     - En `PolicyManager.isAlwaysOnLockdownWanted()`: devolver `Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && getTunnelPlan().lockdown`.
2. **`BootReceiver.shouldVpnBeRunning` incompleto (`BootReceiver.kt`):**
   - Incluir: `WhatsAppMediaPolicy`, `WhatsAppGroupLinkPolicy`, `WhatsAppVideoPolicy`, `SpotifyMediaPolicy`, `MapsMediaPolicy`, `ShopAppsNoImagesPolicy` (SHEIN/AliExpress) y `HageziListManager.MASTER_KEY`.
   - Llamar `BootReceiver.ensureVpnRunning(context)` cuando se encienda cualquiera de esos switches en `PolicyManager` o `HageziListManager.setMasterEnabled`.
3. **Presets `.mikud` incompletos (`PolicyManager.exportPolicyPresetJson` / `importPolicyPresetJson`):**
   - Incluir y restaurar: `whatsappBlockMedia`, `whatsappBlockGroupLinks`, `whatsappBlockVideoGif`, `whatsappBlockExternalVideoIntents`, `spotifyBlockMedia`, `mapsBlockMedia`, `sheinImagesBlocked`, `aliExpressImagesBlocked`, `chromePolicyEnabled`, `chromeWhitelistOnly`, `blockAssistant`, `hageziAutoUpdate`, `hageziCategories`, `watermarkEnabled`, `watermarkStyle`, `watermarkOpacity`, `watermarkPosition`.
4. **Restricciones oficiales Android 10–15 (`PolicySpec.kt` + `EnrollmentProfiles.kt` + `PolicyManager.kt`):**
   - Añadir a `PolicySpec.EXTRA_RESTRICTIONS`: `assistContent` (`"no_assist_content"`, `minSdk = 35`), `addCloneProfile` (`"no_add_clone_profile"`, `minSdk = 34`), `addPrivateSpace` (`"no_add_private_space"`, `minSdk = 35`).
   - Añadir `RESTRICTION_ADD_CLONE_PROFILE to true` y `RESTRICTION_ADD_PRIVATE_SPACE to true` a `ANTI_TAMPER` en `EnrollmentProfiles.kt`, y `"blockAssistant" to true` en `COMMON_SWITCHES`.
   - En `PolicyManager.applyContentProtectionPolicy(block)`: aplicar/limpiar `UserManager.DISALLOW_CONTENT_CAPTURE` (API 29+) y `PolicySpec.RESTRICTION_ASSIST_CONTENT` (API 35+) con `try/catch`, respetando si el usuario fijó las restricciones extra por separado.

### Paso 3 — Portar módulos offline desde `LockSuite` a `Mikud` ✅ [COMPLETADO en `main` @ `1d899ce`]
1. `ChromePolicy.kt` + `ChromePolicyTest.kt` (sin reglas de Mercado Libre/Argentina), `WhitelistManager.allowedDomainsForChrome()`, `PolicyManager.syncChromeManagedRestrictions()` / `clearChromeManagedRestrictions()` (invocados en `reapplyAllRestrictions` y `liftAllForSuspension`) y switches en `DashboardActivity`.
2. `AssistantBlockPolicy.kt` + `AssistantBlockPolicyTest.kt`, conectado a `MikudAccessibilityService` (`Flags.assistantBlocked`, `triggerAssistantBounce`).
3. `ShopAppsNoImagesPolicy.kt` + `ShopAppsNoImagesPolicyTest.kt` (SHEIN + AliExpress DNS), `MikudVpnService.syncHotPolicyCacheNow()` + `liveInstance` + caché `cachedSheinImagesBlocked` / `cachedAliExpressImagesBlocked` + switches en `DashboardActivity`.
4. `PlayStoreSurgicalPolicy.kt` (`B.164 rev.3`) + `PlayStoreSurgicalPolicyTest.kt`:
   - Actualizar `PlayUpdateSessionWatcher.kt` para aceptar `owner: String? = null` en `start`/`stop`.
   - Quitar cortinas `B.157` de `BlockOverlayManager.kt`.
   - Actualizar `PlayStoreSurgicalManager.kt` y `MikudAccessibilityService.kt` al evaluador sin overlays `evaluateSurgicalPlayStoreScreen(fromTicker, fromScroll)`, `TYPE_VIEW_CLICKED`/`TYPE_VIEW_SCROLLED` dinámicos, `RECEIVER_NOT_EXPORTED` en `keyguardReceiver`, y cierre fail-closed al reconectar Accesibilidad.
   - En `MikudVpnService.handleDnsQuery`, añadir `PlayStoreSurgicalPolicy.isExtraSessionMediaDomain(queriedDomain)` cuando `cachedSurgicalPlayActive`.
5. **Fixes defensivos `B.158`:**
   - `IpPacketParser.kt` + `IpPacketParserTest.kt`: máscara `0x3FFF` (rechazar `MF=1`) y rechazar `ipHeaderLength + udpLength > safeLen`.
   - `GoogleVerificationPolicy.kt` + `GoogleVerificationPolicyTest.kt`: textos en inglés (`(empty)`, `(invalid)`, `(redacted)`).
   - `GoogleVerificationActivity.kt`: `shouldInterceptRequest` fail-closed (`?: return forbidden()`) y `attachBaseContext(LocaleManager.wrap(newBase))`.
   - `GoogleQrScanner.kt`: bandera `disposed` en `QrFrameAnalyzer` y callbacks, `analysisExecutor.shutdownNow()`.
   - `EmbeddedBrowserDetector.kt`: quitar exclusión `browseractivity` y agregar `isBlockedGoogleAccountsPath`.

### Paso 4 — Correcciones de catálogo, idiomas (HE/EN) y UI/UX en `Mikud` ✅ [COMPLETADO en `main` @ `1d899ce`]
1. **12 package IDs incorrectos en `IsraeliAppCatalog.kt`** (corregir a los verificados en Google Play):
   - `clalit.android`, `org.meuhedet.android`, `leumit.mobile`, `com.ideomobile.leumicard`, `com.isracard.hatavot`, `com.ideomobile.mercantile`, `il.co.yahav.mobbanking`, `com.pcentra.ravkavonlinemobile`, `air.com.cellogroup.Cellopark`, `com.moblin.israeltrain`, `com.israelpost.israelpost`, `com.govil.mygov`.
2. **Idioma Hebreo/Inglés:**
   - Crear `util/LocaleManager.kt` (`auto`/`he`/`en` en device-protected storage; hebreo RTL por defecto salvo sistema en inglés) y envolver `attachBaseContext(LocaleManager.wrap(newBase))` en `LoginActivity`, `SetupPinActivity`, `DashboardActivity`, `EmergencyActivity`, `BlockAccessibilityActivity` y `GoogleVerificationActivity`.
   - Agregar toggle `עברית / English` en `LoginActivity`, `SetupPinActivity` y `DashboardActivity`.
   - Eliminar `knox_license_key` huérfano en `res/values/strings*.xml`.
   - Agregar todas las claves nuevas usadas en UI/perfiles/restricciones/SOS tanto en `res/values/` (hebreo) como en `res/values-en/` (inglés).
   - **CRÍTICO:** Espejar `res/values/strings*.xml` (hebreo) hacia `res/values-iw/` y `res/values-he/`. Sin esas carpetas, Android con `[Hebreo, Inglés]` elige `values-en` y muestra la app en inglés.
3. **UI/UX y otros bugs detectados:**
   - `PlayStoreModeGroup.kt`: reemplazar los 4 radios muertos por la tarjeta funcional **Guardia Segura de Google Play** (botón para abrir apps aprobadas / catálogo israelí / instaladas + campo de package name manual + estado de sesión activa con Cancelar).
   - `EmergencyActivity.kt`: el botón Regenerate debe llamar `SosRelease.regenerate(context)`; añadir **Copiar challenge** y diálogo manual **Pegar `MSOS1R:`**; resetear `purging = false` si `!released`.
   - `BlockAccessibilityActivity.kt`: no desactivar `browsers_suspended=true` si ya estaba encendido; pausa de 120 s para llamadas de emergencia.
   - `LoginActivity.kt`: no atrapar botón Atrás en pantalla inicial; mostrar estado real (Device Owner / Pausado / Activo); enlace directo a SOS desde pantalla de PIN.
   - `WhatsAppMediaCleaner.kt` + `AndroidManifest.xml`: añadir `READ/WRITE_EXTERNAL_STORAGE` con `maxSdkVersion="29"`, vigilar subcarpetas `Sent` y `Private`, usar mapa `observersByPath`.
   - `WhitelistCatalogIo.kt`: exportar encabezados en inglés (`Label:`, `Status:`, `Access:`, `Allowed:`, `Blocked:`, `[GLOBAL: ALLOWED]`, `[GLOBAL: BLOCKED]`) manteniendo compatibilidad con alias EN/ES al importar.
   - `AppController.kt` + `LoginActivity.kt` + `DashboardActivity.kt`: usar identificadores internos `user` / `preinstalled` / `system` en `appType` en lugar de `Usuario` / `Preinstalada` / `Sistema`.

### Paso 5 — Web de instalación, WebADB, SOS signer y release workflow de `Mikud`
- `docs/installer/` (bilingüe HE RTL / EN LTR, 100% sin Firebase/LockSuite/telemetría):
  - Guía por OEM (Xiaomi HyperOS/MIUI *"USB debugging (Security settings)"*, Samsung *"Auto Blocker"*, Pixel/Motorola/OnePlus).
  - Pre-flight en vivo: `dpm list-owners`, `pm list users` (secundarios/Guest/Xiaomi `999`/Secure Folder/Private Space), `dumpsys account`, botón 1-clic `am start -a android.settings.SYNC_SETTINGS`, **auto-polling cada 3 s**.
  - Instalación de APK desde `./downloads/mikud.apk` **o** selector local / drag-and-drop (100% offline).
  - Ejecuta `dpm set-device-owner org.mikud.app/.receiver.MikudAdminReceiver`, `appops set org.mikud.app SYSTEM_ALERT_WINDOW allow`, `pm grant org.mikud.app android.permission.WRITE_SECURE_SETTINGS`, `appops set org.mikud.app MANAGE_EXTERNAL_STORAGE allow` (best-effort), agrega `org.mikud.app/org.mikud.app.service.MikudAccessibilityService` sin pisar otros servicios en `enabled_accessibility_services`, pone `accessibility_enabled 1` y lanza `LoginActivity`.
  - **Importante:** No copiar ningún `.dex` de `LockSuite` que contenga `com.ejemplo.locksuite` o `nivut`.
- `docs/index.html`, `docs/css/style.css`, `docs/js/main.js`, `docs/assets/provisioning-qr.svg`:
  - Explicación clara bilingüe HE/EN de privacidad offline, período de gracia de 3 días, los 3 perfiles, Guardia Segura de Google Play, Chrome administrado, WhatsApp/Spotify/Maps/SHEIN/AliExpress, HaGeZi, marca de agua y SOS.
  - Generador QR offline con `org.mikud.app/.receiver.MikudAdminReceiver`, `PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM` real del keystore nuevo, y `PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM` real del `mikud.apk` firmado (permitiendo cambiar URL de descarga en 1 clic).
- `support/sos-signer.html`: bilingüe HE/EN para `MIKUD-SOS-v1` (`MSOS1C:` -> `MSOS1R:` + QR y texto copiable).
- `installer/Mikud-Installer.cmd`, `.github/workflows/release.yml` (JDK 17, firma con GitHub Secrets), y `README.md` limpio.

---

## 4. Plan de backport `Mikud` -> `LockSuite` (`Locksuite/Locksuite-Android`)

**Regla:** Conservar la UI actual de `LockSuite`, Tienda FDFE (`B.168`), Tiendas Seguras (`B.167`), switches de Argentina y Launcher Kosher. Todo switch remoto nuevo debe quedar sincronizado en: `PolicyManager.kt` (+ presets), `EnrollmentProfiles.kt` (default `false` para switches opcionales nuevos), `CommandProcessor.kt`, `FirebaseDeviceSync.kt`, `BootReceiver.shouldVpnBeRunning()`, `KosherVpnService.kt`/`WhitelistManager.kt`, `DashboardActivity.kt` (UI actual en español), `admin-backend/functions/index.js` (`ALLOWED_COMMANDS`) y `admin-backend/public/{index.html,app.js,celular.html,celular.js}` (+ `policies.js`).

1. **`SpotifyMediaPolicy.kt` + test:** `BLOCK_SPOTIFY_IMAGES` / `UNBLOCK_SPOTIFY_IMAGES`, campo `spotifyImagesBlocked`, pref `spotify_block_media` (default `false`). Chequear en `KosherVpnService` antes del `ALLOW` de whitelist (como `ShopAppsNoImagesPolicy`).
2. **`WhatsAppGroupLinkPolicy.kt` + test:** `BLOCK_WHATSAPP_GROUP_LINKS` / `UNBLOCK_WHATSAPP_GROUP_LINKS`, campo `whatsappGroupLinksBlocked`, pref `whatsapp_block_group_links` (default `false`). Bloquea `chat.whatsapp.com` vía DNS.
3. **`WhatsAppMediaCleaner.kt` + `VideoViewStubInstaller.kt` + `VideoViewStubActivity.kt` + test:**
   - Acoplar `WhatsAppMediaCleaner` (borrado automático en carpetas Video/Animated Gifs cuando haya permiso de archivos, enganchado en `WatchdogForegroundService`) al switch existente `whatsappMediaBalancedBlocked` (`B.163-B`), agregando botón en `DashboardActivity` para conceder `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` en Android 11+.
   - Registrar `VideoViewStubActivity` (`android:enabled="false"`, `ACTION_VIEW` `video/*`) y añadir switch opcional `whatsappExternalVideoBlocked` (`BLOCK_WHATSAPP_EXTERNAL_VIDEO` / `UNBLOCK_WHATSAPP_EXTERNAL_VIDEO`, pref `whatsapp_block_video_intents`, default `false`).
4. **Restricciones oficiales (`PolicySpec.kt`):**
   - Revisar si `DISALLOW_CONFIG_DATE_TIME` ya está en `PolicyManager.exportPolicyPresetJson` (`allRestrictions`) para **no** duplicarlo en `PolicySpec`; exponer el control de UI/comandos si falta.
   - Agregar `addCloneProfile` (`"no_add_clone_profile"`, `minSdk = 34`, `BLOCK_ADD_CLONE_PROFILE`/`UNBLOCK_ADD_CLONE_PROFILE`, `addCloneProfileBlocked`) y `addPrivateSpace` (`"no_add_private_space"`, `minSdk = 35`, `BLOCK_ADD_PRIVATE_SPACE`/`UNBLOCK_ADD_PRIVATE_SPACE`, `addPrivateSpaceBlocked`).
   - Regenerar `admin-backend/public/policies.js` con `python3 tools/gen_policies_js.py` y agregar comandos a `ALLOWED_COMMANDS`.
5. **`WatermarkConfig.kt` + `WatermarkService.kt`:**
   - Mantener intactos `isWatermarkEnabled` / `setWatermarkEnabled` / `ENABLE_WATERMARK` / `DISABLE_WATERMARK`.
   - Agregar estilo (`CIRCLE`/`LABEL`/`LOGO`), posición (4 esquinas), opacidad (`15..100%`), aviso visual si `LockSuite` está suspendido, controles en `DashboardActivity` y campos en preset export/import.
6. **`AdminWidgetProvider.kt`:** portar widget de pantalla de inicio en español (`res/layout/widget_admin_panel.xml`, `res/xml/admin_widget_info.xml`, receiver en Manifest).
7. **`SosRelease.kt` + `EmergencyActivity.kt` + `admin-backend/support/sos-signer.html`:**
   - Dominio `LOCKSUITE-SOS-v1`, `LSOS1C:` / `LSOS1R:`, clave pública nueva en `BuildConfig.SOS_RELEASE_PUBKEY`.
   - **Mantener intacta** la contraseña/código de emergencia actual de `LockSuite` y sumar la sección SOS firmada sin conexión como alternativa adicional (QR + copiar + pegar `LSOS1R:` + regenerar).
8. **`PinManager.kt` con PBKDF2-HMAC-SHA256 (120k iteraciones) compatible con la flota:**
   - Verificación y almacenamiento local con PBKDF2-HMAC-SHA256 (120.000 iteraciones, comparación en tiempo constante) y migración transparente del hash SHA-256 local previo en `verifyPin`.
   - **PRESERVAR** un par paralelo `(syncHash, syncSalt)` SHA-256 en `EncryptedSharedPreferences` para que `credentialsForSync(context)` siga devolviendo SHA-256 64-hex compatible con `admin-backend/functions/pin_security.js` y `applyRemotePinHash` siga funcionando con los ~40 equipos reales (limpiando el PBKDF2 local hasta el próximo `verifyPin` local). Agregar tests unitarios del round-trip.

---

## 5. Comandos de verificación obligatoria antes de cerrar

### En `Locksuite/Mikud`
```bash
# Cero rastros de origen/privacidad/Argentina
rg -i "locksuite|kosherlock|lockfox|nivut|nsos1|64888|78742|mercadopago|mercadolibre|santander|firebase|chueke" .

# JS syntax (web, instalador, SOS)
node --check docs/js/main.js
# + node --check en cada .js de docs/installer/

# Build y tests (configurar mirror Maven Central en ~/.gradle/init.d/ si hay HTTP 429)
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleRelease
apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
```
*(No commitear nunca `local.properties` ni ningún `.jks` o semilla privada).*

### En `Locksuite/Locksuite-Android`
```bash
python3 tools/gen_policies_js.py --check
python3 tools/gen_catalog_js.py --check
python3 tools/check_command_sync.py
python3 tools/check_panel_commands_sync.py
python3 tools/check_profile_sync.py
python3 tools/check_whitelist_sync.py
python3 tools/check_store_sync.py
python3 tools/check_diag_sync.py
node --check admin-backend/functions/index.js
node --check admin-backend/public/app.js
node --check admin-backend/public/celular.js
node --check admin-backend/public/policies.js
node tools/test_functions_index.js
node tools/test_pin_security.js
node tools/test_installer_bypass.js

# Compilación en copia limpia (si se usa contenedor con mirror en tools/ia_contenedor/)
python3 tools/ia_contenedor/sync_build_copy.py /home/antigravity/build_check/ls
# dentro de /home/antigravity/build_check/ls:
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleRelease :admin-app:assembleRelease
```

Al terminar, actualizar `LOCKSUITE_CONTEXTO_PARA_IA.md` (Secciones B y C), commitear con mensajes descriptivos y pushear ambos repos a `main`.
