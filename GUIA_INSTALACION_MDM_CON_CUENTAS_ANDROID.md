# Guía completa: Instalar un MDM (Device Owner) cuando hay cuentas en Android

> **Última actualización:** 30/12/2026 (`B.166` — instalador web `/installer/` `v=2.2.2`: Dry-Run previo, kill-switch `setup-compat.json`, fixes WebUSB y rescate de 1 clic)  
> **Alcance:** Diferencias reales verificadas en el código fuente oficial de AOSP (`android-11.0.0_r1` → `android-17.0.0_r2`, incluyendo `android-security-13.0.0_r33`, `14.0.0_r32`, `15.0.0_r20`, `16.0.0_r11` y `android16-qpr2-release`), auditoría de `DO Studio`, mecanismo **`forceUpdateUserSetupComplete(int)`** e implementación exacta en **LockSuite MDM**.

---

## 1. ¿Por qué Android bloquea `Device Owner` cuando hay cuentas?

Android Enterprise impone una regla estricta en `DevicePolicyManagerService` (`DPMS`): **no se puede asignar un `Device Owner` (modo totalmente administrado) por ADB si el equipo ya tiene cuentas de usuario o usuarios secundarios**, para evitar que un script o atacante tome control total de un celular personal ya configurado.

Cuando corrés:

```bash
adb shell dpm set-device-owner com.ejemplo.locksuite/.receiver.DeviceAdminReceiver
```

hay dos bloqueos distintos:

1. **Usuarios secundarios (`STATUS_NONSYSTEM_USER_EXISTS` / `already several users`):**
   - Aplica si existe cualquier usuario distinto del primario (`0`) que no esté marcado como `pre-created` o `FOR_TESTING`.
   - Ejemplos comunes en la práctica: **Samsung Dual Messenger** (ID `95`), **Carpeta Segura / Knox** (ID `150`), **Perfil de trabajo (Work Profile)** (típico ID `10`) y **Espacio Privado (Private Space)** de Android 15–17.
   - Ningún bypass de cuentas sirve si hay usuarios secundarios: hay que eliminarlos primero (`pm remove-user <id>`).

2. **Cuentas activas (`STATUS_ACCOUNTS_NOT_EMPTY` / `already some accounts`):**
   - Aplica para cualquier cuenta registrada en `AccountManager` (`Google`, `Samsung`, `WhatsApp`, `Telegram`, `Outlook`, etc.).
   - Para apps de producción (**no `testOnly`**), Android exige que no haya **ninguna** cuenta detectable (o que el setup inicial figure incompleto al pasar por ADB).

---

## 2. Tabla comparativa real entre versiones de Android (AOSP 11–17)

| Versión de Android | SDK | Parche `CVE-2025-48633` (`getAllAccountsForSystemProcess`) | ¿`forceUpdateUserSetupComplete` acepta `SHELL_UID` sin `ro.debuggable=1`? | ¿Funciona `pm disable-user` + reinicio? | Método principal en LockSuite (`/installer/` `v=2.2.2`) |
| :--- | :---: | :---: | :---: | :---: | :--- |
| **Android ≤ 11** | ≤ 30 | No | **No** (en API 30 exige `isBuildDebuggable()`) | Sí (sin reinicio) | **Nivel 3:** `pm disable-user --user 0` → `dpm set-device-owner` → `pm enable` |
| **Android 12–13** *(sin parche)* | 31–33 | No en AOSP (`13.0.0_r33` = `False`); **algunos OEMs backportearon `CVE-2025-48633` en Android 13** (`SDK 33 >= 2025-12-01`) | **Sí** (solo pide `MANAGE_PROFILE_AND_DEVICE_OWNERS`) | Sí (sin reinicio si no tiene parche OEM) | **Nivel 2:** Dry-Run + *Setup-State* atómico (`~1s`) → fallback Nivel 3 (si no parcheado) / auto-polling |
| **Android 14–15** *(parche < `2025-12-01`)* | 34–35 | **No** | **Sí** | Sí (con **1 reinicio + desbloqueo**) | **Nivel 2:** Dry-Run + *Setup-State* atómico → fallback Nivel 3 → **Nivel 4** (reinicio) |
| **Android 14–15** *(parche ≥ `2025-12-01`)* | 34–35 | **Sí** (`14.0.0_r32` y `15.0.0_r20` = `True`) | **Sí** | **No** (bloqueado por el backport) | **Nivel 2:** Dry-Run + *Setup-State* atómico → fallback manual con **auto-polling en vivo** / QR |
| **Android 16** *(parcheado `r4`+, `security-r9`+, `QPR2`+)* | 36 | **Sí** (`16.0.0_r11` = `True`) | **Sí** | **No** | **Nivel 2:** Dry-Run + *Setup-State* atómico → fallback manual con **auto-polling en vivo** / QR |
| **Android 17** (`android-17.0.0_r2`) | 37 | **Sí** (de base) | **Sí** (verificado en `android-17.0.0_r2`) | **No** | **Nivel 2:** Dry-Run + *Setup-State* atómico → fallback manual con **auto-polling en vivo** / QR |

> **Corrección crítica respecto a la guía `v=2.1.1`:** `CVE-2025-48633` (boletín `2025-12-01`, incluido en el catálogo KEV de CISA) **sí fue backporteado a Android 14 y Android 15** (y algunos OEMs como Samsung también lo listaron en Android 13). Por eso el corte real del truco viejo de `pm disable-user` + reinicio no es solo `SDK >= 36`, sino también **`SDK 33–35` con `ro.build.version.security_patch >= 2025-12-01`**.

---

## 3. Los mecanismos internos verificados en AOSP

### A. Cómo funciona el método nuevo **Setup-State** (`forceUpdateUserSetupComplete`, Android 12–17)

Verificado línea por línea en `android-12.0.0_r1` hasta `android-17.0.0_r2`:

1. **`Shell` (UID 2000 / WebADB) tiene el permiso necesario:**
   En `packages/Shell/AndroidManifest.xml`, `Shell` declara:
   ```xml
   <uses-permission android:name="android.permission.MANAGE_PROFILE_AND_DEVICE_OWNERS" />
   ```
2. **`forceUpdateUserSetupComplete(int userId)` ya no exige `ro.debuggable=1` desde Android 12:**
   *(En Android 11 sí había `if (!mInjector.isBuildDebuggable()) return;`.)* Desde `android-12.0.0_r1` hasta `android-17.0.0_r2`:
   ```java
   public void forceUpdateUserSetupComplete(@UserIdInt int userId) {
       Preconditions.checkCallAuthorization(
               hasCallingOrSelfPermission(MANAGE_PROFILE_AND_DEVICE_OWNERS));
       boolean isUserCompleted = mInjector.settingsSecureGetIntForUser(
               USER_SETUP_COMPLETE, 0, userId) != 0;
       DevicePolicyData policy = mDeviceAdmins.getUserData(userId);
       policy.mUserSetupComplete = isUserCompleted;
       mStateCache.setDeviceProvisioned(isUserCompleted);
       synchronized (getLockObject()) {
           saveSettingsLocked(userId);
       }
   }
   ```
3. **Por qué saltea incluso el parche de `CVE-2025-48633` en `setDeviceOwner()`:**
   ```java
   boolean hasIncompatibleAccountsOrNonAdb =
           !isAdb(caller) || hasIncompatibleAccountsOnAnyUser();

   if (!hasIncompatibleAccountsOrNonAdb) {
       synchronized (getLockObject()) {
           if (!isAdminTestOnlyLocked(admin, userId) && hasAccountsOnAnyUser()) {
               return false; // <-- acá vive CVE-2025-48633
           }
       }
   }

   enforceCanSetDeviceOwnerLocked(caller, admin, userId, hasIncompatibleAccountsOrNonAdb);
   ```
   - Cuando el equipo tiene cuentas normales (Google, WhatsApp, Samsung, etc.) **SIN deshabilitar**, `hasIncompatibleAccountsOnAnyUser()` devuelve **`true`** → `if (!hasIncompatibleAccountsOrNonAdb)` es **`false`** → **saltea por completo `hasAccountsOnAnyUser()`**.
   - Luego, dentro de `checkDeviceOwnerProvisioningPreConditionLocked()`:
     ```java
     if (isAdb) {
         if (hasUserSetupCompleted(ensureSetUpUser)) {
             if (nonTestNonPrecreatedUsersExist()) return STATUS_NONSYSTEM_USER_EXISTS;
             ...
             if (hasIncompatibleAccountsOrNonAdb) return STATUS_ACCOUNTS_NOT_EMPTY;
         }
         return STATUS_OK;
     }
     ```
   - Como pusimos `user_setup_complete = 0` y refrescamos el caché interno de `DPMS` con `forceUpdateUserSetupComplete(0)`, `hasUserSetupCompleted(...)` devuelve **`false`** → devuelve **`STATUS_OK`** sin tocar cuentas, sin deshabilitar apps y sin reiniciar.

#### Reglas críticas de implementación en LockSuite
1. **DEBE ejecutarse ANTES de deshabilitar autenticadores:** irónicamente, si primero deshabilitás apps y reiniciás, `mHasIncompatibleAccounts` pasa a `false`, entra al `if (!hasIncompatibleAccountsOrNonAdb)` y choca contra `CVE-2025-48633`.
2. **Sintaxis obligatoria de `settings` (verificada en `SettingsService.java`):** el flag `--user` **siempre va antes del verbo** (`settings --user 0 get secure user_setup_complete` y `settings --user 0 put secure user_setup_complete 0`).
3. **Transacción shell atómica con `trap '' HUP`:** en lugar de varios viajes WebUSB (que si se corta el cable dejan `user_setup_complete = 0` rompiendo botón Home, notificaciones y ajustes rápidos hasta reiniciar), LockSuite ejecuta **toda la secuencia en un solo comando shell**:
   ```sh
   trap '' HUP
   ORIG=$(settings --user 0 get secure user_setup_complete 2>/dev/null | tr -d '\r\n')
   [ "$ORIG" = "0" ] || ORIG="1"
   settings --user 0 put secure user_setup_complete 0
   CLASSPATH=/data/local/tmp/.locksuite_setup_helper.dex app_process /system/bin com.locksuite.SetupHelper 0
   dpm set-device-owner --user 0 com.ejemplo.locksuite/.receiver.DeviceAdminReceiver
   settings --user 0 put secure user_setup_complete "$ORIG"
   CLASSPATH=/data/local/tmp/.locksuite_setup_helper.dex app_process /system/bin com.locksuite.SetupHelper 0
   rm -f /data/local/tmp/.locksuite_setup_helper.dex
   ```
   Además, tiene un bloque `finally` en JavaScript que ejecuta una restauración de emergencia si el proceso fallara sin confirmar `LOCKSUITE_SETUP_OK:0`.
4. **Helper DEX embebido y solo lectura (`0o444`):** `SetupHelper.java` compila a un `.dex` de apenas **2.996 bytes** (`tools/build_setup_helper.py`), se embebe en Base64 dentro de `js/setup-helper-dex.js` (para evitar que filtros ISP/NetFree bloqueen la descarga de `.dex`) y se sube con permisos `0o444` por compatibilidad con Dynamic Code Loading en Android 14–17.
5. **No es eterno:** `forceUpdateUserSetupComplete` es una API de testing de CTS. Google podría restringirla en un boletín futuro igual que cerró `CVE-2025-48633`. Por eso LockSuite **siempre prueba primero el método y cae al fallback** (manual con auto-polling en vivo o QR) si devuelve error.

#### Casos borde y límites reales
- **Cuentas "compatibles":** si un equipo tuviera *únicamente* cuentas marcadas como `ACCOUNT_FEATURE_DEVICE_OR_PROFILE_OWNER_ALLOWED` (raro en equipos de consumo), `hasIncompatibleAccountsOnAnyUser()` devolvería `false` y sí pegaría contra `hasAccountsOnAnyUser()`.
- **Xiaomi / HyperOS:** `settings put secure` por ADB falla con `SecurityException` si el técnico no habilitó **"Depuración USB (Ajustes de seguridad)"**. LockSuite lo detecta y avisa exactamente qué toggle activar.
- **Samsung One UI 8/9 (Knox):** conviene validarlo en equipo físico por posibles chequeos extra de Knox. Dual Messenger y Carpeta Segura siguen requiriendo limpieza previa.

---

### B. El método clásico (`pm disable-user --user 0` + caché de Android 14/15)
- `PackageManagerService.setEnabledSettings()` permite a `SHELL_UID` alternar paquetes no protegidos entre `ENABLED` y `DISABLED_USER`.
- `AccountManagerService.validateAccountsInternal()` **preserva las cuentas y datos** (incluido WhatsApp) porque `FLAG_INSTALLED` sigue activo.
- En Android ≤ 13 funciona al instante sin reiniciar.
- En Android 14 y 15 **sin parche `2025-12-01`**, `DPMS` lee el mapa cacheado `mHasIncompatibleAccounts` (actualizado solo en `ACTION_BOOT_COMPLETED` tras desbloquear la pantalla o `<protected-broadcast>` `LOGIN_ACCOUNTS_CHANGED_ACTION`), por lo que requiere 1 reinicio + desbloqueo.
- En builds con **`CVE-2025-48633`** (`SDK >= 36`, o `SDK 33–35` con `security_patch >= 2025-12-01`), `hasAccountsOnAnyUser()` llama a `getAllAccountsForSystemProcess()` e ignora paquetes deshabilitados → LockSuite **no** pierde tiempo reiniciando.

---

## 4. Arquitectura implementada en LockSuite (`/installer/` `v=2.2.2`)

- **Pre-chequeo *Dry-Run* antes de tocar `0`:** dentro de la misma transacción shell atómica, antes de escribir `user_setup_complete = 0`, el instalador prueba `settings --user 0 put secure user_setup_complete "$ORIG"` (sin mutar estado) y `SetupHelper 0` mientras el equipo sigue en `1`. Si Xiaomi, Knox o un parche futuro bloquean cualquiera de los dos, aborta en `DRY_PUT_FAIL` / `DRY_HELPER_FAIL` sin haber puesto jamás el equipo en `0`.
- **Kill-switch liviano (`setup-compat.json`):** permite apagar Nivel 2 globalmente o por fabricante/SDK/parche sin redeployar JS (con fallback local offline si no responde en `2,5 s`).
- **Fixes WebUSB (`webadb.js`):** cola `_sendQueue`, `return this.device.close()`, slice seguro de `ArrayBufferView` y `seq = seq.then(...)` para evitar errores `transferOut` bajo ráfagas de comandos.
- **Rescate de 1 clic persistido:** `mdm_setup_state_touched` en `localStorage` + detección automática de `user_setup_complete = 0` al conectar + botón «תיקון חירום» en la consola que repone `user_setup_complete = 1` y re-empuja `SetupHelper` si falta.

```mermaid
flowchart TD
    A["Conectar por WebUSB"] --> B["Leer SDK, release, fabricante, security_patch, setup-compat.json y snapshot"]
    B --> C{"Otro MDM activo?"}
    C -- "Si" --> X1["Detener: requiere reseteo de fabrica"]
    C -- "No" --> D{"Usuarios secundarios? (pm list users)"}
    D -- "Si" --> X2["Mostrar lista con boton Remover usuario"]
    D -- "No" --> E{"Hay cuentas activas?"}
    E -- "No" --> I["Instalar APK -> dpm set-device-owner"]
    E -- "Si" --> F["Confirmar modal Bypass (aviso AAPM en Android 16/17)"]
    F --> H["Descargar, subir e instalar APK (cuentas intactas)"]
    H --> L1["Nivel 1: dpm set-device-owner directo"]
    L1 -- "Success" --> P["Verificar DO + permisos (incl. MANAGE_EXTERNAL_STORAGE) + append accesibilidad + lanzar app"]
    L1 -- "accounts_present" --> Q2{"SDK >= 31 y permitido por setup-compat.json?"}
    Q2 -- "Si" --> L2["Nivel 2: Subir setup-helper.dex (0444) -> Dry-Run (put ORIG + Helper) -> transaccion atomica Setup-State"]
    L2 -- "Success" --> P
    L2 -- "Falla" --> Q3{"CVE-2025-48633 parcheado? (SDK >= 36 o SDK 33-35 >= 2025-12-01)"}
    Q2 -- "No" --> L3["Nivel 3: pm disable-user --user 0 + snapshot doble"]
    Q3 -- "Si" --> X3["NO deshabilitar ni reiniciar: aviso exacto + Abrir Ajustes con auto-polling en vivo / QR"]
    Q3 -- "No" --> L3
    L3 --> L3T["Reintentar dpm set-device-owner"]
    L3T -- "Success" --> R["Restaurar y verificar pm enable --user 0"]
    L3T -- "accounts_present" --> Q4{"SDK 34-35 sin parche + auto-reboot + sin bloqueo OEM?"}
    Q4 -- "No" --> RFAIL["Restaurar todo + explicar causa exacta"]
    Q4 -- "Si" --> L4["Nivel 4: adb reboot + reconexion WebUSB + boot + desbloqueo + 6x3s"]
    L4 --> R
    R --> P
```

### Live Auto-Polling en remoción manual
Cuando el técnico toca **פתח הגדרות חשבונות במכשיר** (o cuando quedan cuentas visibles en `#page-accounts`):
- LockSuite abre `android.settings.SYNC_SETTINGS` en el celular.
- Activa un **polling vivo cada 3 segundos** sobre `dumpsys account` y `pm list users` (sin pisar comandos en curso ni mostrar parpadeos).
- Muestra en pantalla un indicador verde con cuántas cuentas/usuarios faltan sacar y botón para pausar/reanudar.
- Apenas detecta **`0` cuentas y `0` usuarios secundarios**, actualiza el estado a verde y (si se abrió desde el botón de Ajustes) **continúa automáticamente a la instalación** tras `1.2s`.

### Mapa de archivos en LockSuite
| Archivo | Responsabilidad |
| :--- | :--- |
| `tools/setup-helper/src/com/locksuite/SetupHelper.java` | Helper Java mínimo que invoca `IDevicePolicyManager.forceUpdateUserSetupComplete(int)` vía Binder/reflexión. |
| `tools/build_setup_helper.py` | Compila el `.dex` (`javac --release 8` + `d8 --min-api 24`), valida header/tamaño/SHA-256 y genera el módulo JS embebido (`--check`). |
| `admin-backend/public/installer/assets/setup-helper.dex` | Binario compilado (**2.996 bytes**). |
| `admin-backend/public/installer/setup-compat.json` | Configuración liviana de compatibilidad / kill-switch (`setupStateEnabled`, `minSdk`, `blockedRules`) servida con `no-cache`. |
| `admin-backend/public/installer/js/setup-helper-dex.js` | Módulo ES con el DEX en Base64 (evita bloqueos de ISP/NetFree sobre archivos `.dex`). |
| `admin-backend/public/installer/js/bypass-logic.js` | Lógica pura: `evaluateSetupStateCompatibility`, `isCve202548633Patched`, `canUseSetupStateBypass`, `shouldAttemptLevel3Reboot`, `buildAtomicSetupBypassCommand` (con Dry-Run), `parseAtomicSetupBypassOutput`, usuarios secundarios, `query-services`, plan de bypass, merge de accesibilidad y `escapeHtml`. |
| `admin-backend/public/installer/js/config.js` | `SETUP_HELPER_DEVICE_PATH`, `SETUP_COMPAT_URL`, `loadSetupCompatConfig()`, `ACCOUNT_POLL_INTERVAL_MS`, `ON_DEVICE_SNAPSHOT_PATH`, timeouts y `PROTECTED_PACKAGES`. |
| `admin-backend/public/installer/js/state.js` | `securityPatch`, `setupStateTouched` persistido (`markSetupStateTouched`), `setupCompatConfig`, estado de bypass/reinicio y persistencia post-reinicio (TTL 30 min). |
| `admin-backend/public/installer/js/adb-client.js` | Lectura de `ro.build.version.security_patch`, carga de `setup-compat.json`, chequeo de `user_setup_complete=0` al conectar, logs diferenciados Android 12–17 + AAPM, detención limpia de polling al desconectar y reconexión WebUSB. |
| `admin-backend/public/installer/js/accounts.js` | UI unificada Android 12–17, `evaluateSetupStateCompatibility`, `startAccountPolling`/`stopAccountPolling`/`toggleAccountPolling`, `openDeviceAccountSettings` con auto-continuación, advertencia explícita de usuarios secundarios y `restoreAccounts` verificado. |
| `admin-backend/public/installer/js/installer.js` | `runSetupStateBypass` (permisos `0o444` + Dry-Run + `finally` de emergencia), **cascada de 4 niveles**, `MANAGE_EXTERNAL_STORAGE`, aviso AAPM en accesibilidad y manejo de error Xiaomi *"Ajustes de seguridad"*. |
| `admin-backend/public/installer/js/main.js` | Handlers de polling, modal unificado Android 12–17 (`#bypass-setup-state-notice` + aviso Xiaomi + fallback reinicio solo 14/15 sin parche) y rescate de emergencia que re-empuja `SetupHelper` si falta. |
| `admin-backend/public/installer/js/ui.js` | Detiene polling al salir de `#page-accounts` o reiniciar flujo. |
| `admin-backend/public/installer/index.html` & `css/styles.css` | Versión `v=2.2.2`, avisos AAPM, aclaración de datos en remoción manual, botón «תיקון חירום» en consola, barra de auto-polling en vivo y caja Setup-State (tema oscuro y claro M3). |
| `tools/test_installer_bypass.js` | Suite unitaria Node (incluye Dry-Run en POSIX `sh`, kill-switch, `setup-compat.json`, `webadb.js`, `security_patch`, comando atómico, parser, Xiaomi block e integridad SHA-256 del `.dex`). |

---

## 5. Android 17 (API 37) y cambios clave del ecosistema 2026–2027

Además del bloqueo `CVE-2025-48633` (ya incluido de base en `android-17.0.0_r2`) y del soporte verificado de `forceUpdateUserSetupComplete(int)` en `android-17.0.0_r2`, hay cambios importantes que impactan directamente a LockSuite:

1. **Aprovisionamiento centralizado y endurecimiento ADB:**
   - `ProvisioningPreconditionChecker` centraliza las precondiciones de aprovisionamiento (cuentas incompatibles, headless system user mode, admin permanente y management role holders).
   - El flag **`secureAdbRoleBypassing`** restringe atajos de bypass de rol vía ADB en QPR2+.
2. **Advanced Protection Mode (AAPM) — impacto crítico en `AccessibilityService`:**
   - En Android 17, si el usuario activa **Advanced Protection**, el sistema **bloquea `AccessibilityService`** para todas las apps que no sean herramientas de accesibilidad verificadas (`isAccessibilityTool="true"`).
   - También suma **USB Protection** (corta datos USB no autorizados o con pantalla bloqueada).
   - **En LockSuite:** el instalador web ya muestra advertencias visibles antes de conectar WebUSB y en la pantalla de cuentas (`SDK >= 36`), y avisa en el log si la escritura de `enabled_accessibility_services` falla.
3. **Android Developer Verification (arrancó `30/09/2026` en 4 países; global en `2027`):**
   - La instalación por **ADB / WebUSB** (`adb install` / `/installer/`) **NO cambia**.
   - El enrolamiento por **QR (APK propio fuera de Play Store)** y las **auto-actualizaciones (`PackageInstaller`)** conviene respaldarlas registrando el `packageName` y la firma de LockSuite en **Android Developer Console** (o Play Console) para evitar fricción extra o el flujo avanzado en 2027.
4. **Cambios a revisar cuando LockSuite suba `targetSdk` a 37:**
   - **Certificate Transparency (CT)** obligatorio por defecto (declarar CAs/proxies internos en `network_security_config.xml`).
   - **Encrypted Client Hello (ECH):** cifra oportunistamente el SNI en TLS (puede esquivar filtros basados solo en SNI).
   - **Automatización con Agentes IA / App Functions:** en equipos *Fully Managed* (DO) viene habilitada por defecto; para blindar modo kiosco, deshabilitar con `setAppFunctionsPolicy(APP_FUNCTIONS_DISABLED)` / `setNearbyAppStreamingPolicy()`.
   - **Loopback `127.0.0.1` entre perfiles bloqueado** (todas las apps, sin opt-out).
   - **`ACCESS_LOCAL_NETWORK`:** obligatorio al apuntar a API 37 para acceso a red local (pre-otorgable como DO con `setPermissionGrantState()`).
   - **Theft Protection activo por defecto** (`Theft Detection Lock` y `Remote Lock`) y **demora de 3 h en lectura programática de SMS OTP** (salvo SMS Retriever API).

---

## 6. Guía práctica para técnicos según versión de Android

### Antes de empezar (todas las versiones)
- Activar **Opciones de desarrollador** y **Depuración USB**.
- Al conectar, **tildar "Permitir siempre desde esta computadora"** y aceptar.
- En **Android 16/17:** verificar que **Advanced Protection Mode** esté desactivado y mantener la pantalla desbloqueada.
- En **Xiaomi / HyperOS:** activar también **"Instalar vía USB"** y **"Depuración USB (Ajustes de seguridad)"**.
- Si aparecen **usuarios secundarios** (Dual Messenger, Carpeta Segura, Work Profile, Private Space), eliminarlos primero.

### En Android 12, 13, 14, 15, 16 y 17 (rápido, sin deshabilitar apps ni reiniciar)
1. En el paso de cuentas, elegir **התקנה מהירה ללא הסרת חשבונות** (etiqueta `Android X — מהיר ללא אתחול`).
2. Confirmar el modal y dejar correr la instalación.
3. LockSuite instala el APK, ejecuta el bypass atómico *Setup-State* en ~1 segundo, activa `Device Owner`, restaura `user_setup_complete` en la misma transacción, otorga permisos/accesibilidad y abre la app. **No deshabilita apps ni reinicia.**

### Fallback automático en Android 14/15 sin parche `2025-12-01`
Si en algún equipo Nivel 2 fallara y no tiene el parche `2025-12-01`:
- LockSuite pasa automáticamente a Nivel 3 (`pm disable-user --user 0`) y, si hace falta, a Nivel 4 (**1 reinicio corto automático** + reconexión WebUSB + desbloqueo de pantalla + `6×3s` reintentos + `pm enable --user 0` verificado).

### Fallback manual con auto-polling en vivo (si algún OEM o parche futuro bloquea Nivel 2)
1. Tocar **פתח הגדרות חשבונות במכשיר** (abre Ajustes de cuentas en el teléfono y activa seguimiento vivo cada 3s).
2. Eliminar las cuentas manualmente en el celular mientras la página actualiza el contador en tiempo real.
3. Apenas llega a `0`, el instalador continúa **automáticamente** sin tocar nada más.
4. Alternativa oficial para equipos nuevos o reseteables: **reseteo de fábrica + enrolamiento por código QR**.

---

## 7. Anexo: Comandos ADB de diagnóstico y rescate manual

```bash
# Ver versión Android, SDK, fabricante y nivel de parche de seguridad
adb shell getprop ro.build.version.release
adb shell getprop ro.build.version.sdk
adb shell getprop ro.product.manufacturer
adb shell getprop ro.build.version.security_patch

# Ver Device Owner actual y usuarios secundarios
adb shell dpm list-owners
adb shell pm list users

# Ver cuentas y paquetes que registran autenticadores
adb shell dumpsys account
adb shell cmd package query-services -a android.accounts.AccountAuthenticator

# Verificar estado de user_setup_complete (SIEMPRE debe ser 1 al terminar!)
adb shell settings --user 0 get secure user_setup_complete

# Rescate manual si alguna vez se interrumpió user_setup_complete en 0
adb shell settings --user 0 put secure user_setup_complete 1
adb shell CLASSPATH=/data/local/tmp/.locksuite_setup_helper.dex app_process /system/bin com.locksuite.SetupHelper 0
adb shell rm -f /data/local/tmp/.locksuite_setup_helper.dex

# Ver paquetes deshabilitados actualmente en usuario 0 y snapshot de rescate
adb shell pm list packages --user 0 -d
adb shell cat /data/local/tmp/.locksuite_authgate

# Rehabilitar manualmente un paquete puntual (ej. Google Play Services)
adb shell pm enable --user 0 com.google.android.gms

# Abrir pantalla de cuentas en el teléfono
adb shell am start -a android.settings.SYNC_SETTINGS

# Verificar si LockSuite quedó como Device Owner
adb shell dumpsys device_policy | grep -i "locksuite"
```
