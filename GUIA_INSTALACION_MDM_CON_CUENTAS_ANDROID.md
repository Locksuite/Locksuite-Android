# Guía completa: Instalar un MDM (Device Owner) cuando hay cuentas en Android

> **Última actualización:** 22/12/2026 (`B.165` — instalador web `/installer/` `v=2.1.1`)  
> **Alcance:** Diferencias reales verificadas en código fuente de AOSP (`android-13.0.0_r1` → `android-16.0.0_r4`, `android-security-14.0.0_r9`, `15.0.0_r9`, `16.0.0_r9`/`r11` y `android16-qpr2-release`), auditoría de `DO Studio` e implementación exacta en **LockSuite MDM**.

---

## 1. ¿Por qué Android bloquea `Device Owner` cuando hay cuentas?

Android Enterprise impone una regla de seguridad estricta en `DevicePolicyManagerService` (`DPMS`): **no se puede asignar un `Device Owner` (modo totalmente administrado) por ADB si el equipo ya tiene cuentas de usuario o usuarios secundarios**, para evitar que un script o atacante tome control total de un celular personal ya configurado.

Cuando corrés:

```bash
adb shell dpm set-device-owner com.ejemplo.locksuite/.receiver.DeviceAdminReceiver
```

hay dos bloqueos distintos:

1. **Usuarios secundarios (`STATUS_NONSYSTEM_USER_EXISTS` / `already several users`):**
   - Aplica si existe cualquier usuario distinto del primario (`0`) que no esté marcado como `pre-created` o `FOR_TESTING`.
   - Ejemplos comunes en la práctica: **Samsung Dual Messenger** (ID `95`), **Carpeta Segura / Knox** (ID `150`), **Perfil de trabajo (Work Profile)** (típico ID `10`) y **Espacio Privado (Private Space)** de Android 15/16.
   - Ocultar cuentas **NO sirve** si hay usuarios secundarios: hay que eliminarlos primero (`pm remove-user <id>`).

2. **Cuentas activas (`STATUS_ACCOUNTS_NOT_EMPTY` / `already some accounts`):**
   - Aplica para cualquier cuenta registrada en `AccountManager` (`Google`, `Samsung`, `WhatsApp`, `Telegram`, `Outlook`, etc.).
   - Para apps de producción (**no `testOnly`**), Android exige que no haya **ninguna** cuenta detectable. *(Las apps con `android:testOnly="true"` sí admiten ciertas cuentas marcadas con `ACCOUNT_FEATURE_DEVICE_OR_PROFILE_OWNER_ALLOWED`, pero una app MDM real de producción nunca se distribuye como `testOnly`.)*

---

## 2. Diferencias técnicas exactas entre versiones de Android (AOSP 13–16)

Durante mucho tiempo circuló el mito de que *"en Android 14 Google bloqueó `pm disable-user` por ADB"*. Al revisar directamente el código fuente de AOSP, se comprobó qué cambió realmente en cada versión:

| Versión de Android | SDK | ¿Permite `pm disable-user --user 0` por ADB? | ¿`pm disable-user` borra cuentas/datos? | Cómo chequea cuentas `DPMS.setDeviceOwner()` | Parche `CVE-2025-48633` | ¿Funciona bypass sin sacar cuentas? |
| :--- | :---: | :---: | :---: | :--- | :---: | :--- |
| **Android ≤ 13** | ≤ 33 | Sí (paquetes no protegidos) | No (`FLAG_INSTALLED` se mantiene) | Llama a `AccountManager.getAccounts()` de forma **síncrona** en el momento | No aplica | **Sí — Nivel 2** (deshabilitar → `dpm set-device-owner` → rehabilitar, **sin reiniciar**) |
| **Android 14** *(hasta `security-r9`)* | 34 | Sí (paquetes no protegidos) | No | Lee caché **`mHasIncompatibleAccounts`** (actualizado solo en `ACTION_BOOT_COMPLETED` / `LOGIN_ACCOUNTS_CHANGED_ACTION`) + `am.getAccounts()` | **No** | **Sí — Nivel 3** (deshabilitar → **1 reinicio + desbloqueo** → `dpm set-device-owner` → rehabilitar) |
| **Android 15** *(hasta `security-r9`)* | 35 | Sí (paquetes no protegidos) | No | Igual que Android 14 (caché `mHasIncompatibleAccounts` + `am.getAccounts()`) | **No** *(salvo futuro backport de OEM)* | **Sí — Nivel 3** (1 reinicio + desbloqueo) |
| **Android 16 inicial** (`r1`–`r3`, `security-r1`) | 36 | Sí (paquetes no protegidos) | No | Igual que Android 14/15 | **No** | *Solo builds viejas sin actualizar* |
| **Android 16 parcheado** (`r4`+, `security-r9`+, `QPR2`+, One UI 8 actualizado) | 36+ | Sí (paquetes no protegidos) | No | `hasAccountsOnAnyUser()` llama directo a **`AccountManagerService.getAllAccountsForSystemProcess()`** | **Sí (`CVE-2025-48633`)** | **No** — hay que sacar cuentas manualmente o usar QR tras reseteo de fábrica |

### Los 3 mecanismos internos de AOSP que explican todo

#### A. `PackageManagerService.setEnabledSettings()` (Android 13–16)
`SHELL_UID` (ADB) sigue teniendo permiso para alternar **paquetes completos** que no estén en `ProtectedPackages` entre `ENABLED` y `DISABLED_USER` (`pm disable-user --user 0 <paquete>`). No puede deshabilitar componentes sueltos (un `Service` aislado) salvo en apps `testOnly`, pero sí el paquete entero.

#### B. `AccountManagerService.validateAccountsInternal()` (Android 13–16)
¿Por qué `pm disable-user --user 0` **no borra** las cuentas ni los chats (incluido WhatsApp)?
- Cuando se deshabilita un paquete, `mAuthenticatorCache.getAllServices(userId)` deja de devolver su autenticador.
- Antes de borrar las cuentas de `accounts_de.db` / `accounts_ce.db`, AOSP llama a `getUidsOfInstalledOrUpdatedPackagesAsUser(userId)` (que usa `MATCH_UNINSTALLED_PACKAGES` y chequea `ApplicationInfo.FLAG_INSTALLED`).
- Como `pm disable-user` **mantiene `FLAG_INSTALLED`**, el UID del paquete sigue existiendo y las cuentas quedan **preservadas intactas**.
- Al volver a ejecutar `pm enable --user 0 <paquete>`, el autenticador reaparece y todas las cuentas vuelven exactamente como estaban.
- *(Nota: el parche de `CVE-2024-43086` solo agrega la condición `else if (knownUid != null && knownUid != uid)`, es decir, purga cuentas únicamente si otro paquete con distinto UID reemplaza al autenticador, no cuando se deshabilita.)*
- **En contraste, `pm uninstall --user 0` sí arriesga pérdida de estado/datos** de apps como WhatsApp y no debe usarse como bypass automático.

#### C. `DevicePolicyManagerService.setDeviceOwner()` (el cambio de Android 14 y el cierre de Android 16)
- **Android ≤ 13:** `hasIncompatibleAccountsOrNonAdbNoLock()` llama `am.getAccounts()` al instante. `am.getAccounts()` filtra por `getTypesVisibleToCaller()` → `mAuthenticatorCache.getAllServices()`. Si todos los autenticadores están deshabilitados, devuelve `[]` al momento y `dpm set-device-owner` funciona **sin reiniciar**.
- **Android 14 y 15:** `setDeviceOwner()` consulta el mapa cacheado **`mHasIncompatibleAccounts`**. Ese mapa solo se recalcula en `calculateHasIncompatibleAccounts()`, disparado únicamente por:
  - `Intent.ACTION_BOOT_COMPLETED` (que **solo se emite después de desbloquear la pantalla** tras reiniciar en equipos con cifrado basado en archivos / FBE).
  - `AccountManager.LOGIN_ACCOUNTS_CHANGED_ACTION` (que es un `<protected-broadcast>`, inaccesible desde ADB, y que `validateAccountsInternal()` **no dispara** porque `accountDeleted == false`).
  - Por eso en Android 14/15 hay que mantener los autenticadores deshabilitados, **reiniciar**, **desbloquear el teléfono** y esperar unos segundos a que termine `CalculateHasIncompatibleAccountsTask` (asíncrono) para que `mHasIncompatibleAccounts` quede en `{0: false}` y `dpm set-device-owner` responda `Success`.
- **Android 16 parcheado (`CVE-2025-48633`):** Google detectó esta lógica como escalada local de privilegios y cambió `hasAccountsOnAnyUser()` en `android-16.0.0_r4` (`android-security-16.0.0_r9`+, `android16-qpr2-release`):
  ```java
  private boolean hasAccountsOnAnyUser() {
      AccountManagerService accountManagerService = AccountManagerService.getSingleton();
      return accountManagerService.getAllAccountsForSystemProcess().length != 0;
  }
  ```
  `getAllAccountsForSystemProcess()` lee directamente la base de cuentas **ignorando todos los filtros de visibilidad y autenticadores deshabilitados**. Por más que deshabilites cada paquete y reinicies, el sistema sigue viendo las cuentas reales.

> **Advertencia sobre parches futuros:** hasta `android-security-14.0.0_r9` y `android-security-15.0.0_r9`, el parche no estaba aplicado en 14 ni en 15. Sin embargo, si Google o un fabricante hace *backport* de `CVE-2025-48633` a un parche mensual más reciente de Android 15 (o protege `com.google.android.gms` vía `ProtectedPackages`), el instalador de LockSuite lo maneja de forma segura: rehabilita todos los paquetes y pide remoción manual sin romper nada.

---

## 3. Cómo lo implementamos en LockSuite (`/installer/`)

En el instalador web (`admin-backend/public/installer/`, accesible en `panel.locksuite.download/installer/` y `locksuite-nueva.web.app/installer/`) implementamos una cascada segura de 3 niveles con tope explícito en Android 15 (`SDK <= 35`).

```mermaid
flowchart TD
    A["Conectar por WebUSB"] --> B["Detectar SDK, fabricante y snapshot previo"]
    B --> C{"Otro MDM activo?"}
    C -- "Si" --> X1["Detener: requiere reseteo de fabrica"]
    C -- "No" --> D{"Usuarios secundarios? (pm list users)"}
    D -- "Si" --> X2["Mostrar lista con boton Remover usuario"]
    D -- "No" --> E{"Hay cuentas activas?"}
    E -- "No" --> I["Instalar APK -> dpm set-device-owner"]
    E -- "Si" --> F{"SDK >= 36 (Android 16+)?"}
    F -- "Si" --> X3["Bloquear bypass (CVE-2025-48633): aviso + Ajustes de cuentas / QR"]
    F -- "No (Android <= 15)" --> G["Confirmar modal Bypass (auto-reinicio activo en 14/15)"]
    G --> H["Descargar, subir e instalar APK (cuentas intactas)"]
    H --> L1["Nivel 1: dpm set-device-owner directo"]
    L1 -- "Success" --> P["Verificar DO + permisos + append accesibilidad + lanzar app"]
    L1 -- "already some accounts" --> L2["Nivel 2: pm disable-user --user 0 en autenticadores habilitados"]
    L2 --> S["Guardar snapshot doble (localStorage + /data/local/tmp/.locksuite_authgate)"]
    S --> L2T["Reintentar dpm set-device-owner"]
    L2T -- "Success" --> R["Restaurar y verificar pm enable --user 0"]
    L2T -- "already some accounts" --> Q{"SDK 34-35 + auto-reboot + sin bloqueo OEM?"}
    Q -- "No" --> RFAIL["Restaurar todo + explicar causa exacta"]
    Q -- "Si" --> L3["Nivel 3: adb reboot + reconexion WebUSB + boot_completed + desbloqueo"]
    L3 --> W["Esperar 3.5s y reintentar dpm set-device-owner (6x cada 3s)"]
    W --> R
    R --> P
```

### Decisiones clave de diseño y seguridad

1. **Instalar primero, deshabilitar después:** el APK se descarga, transfiere e instala (`pm install -r -g`) mientras todas las cuentas y servicios del celular siguen intactos. Si falla la red o la instalación, nunca se tocó ninguna app.
2. **Descubrimiento dinámico real:** combinamos:
   - `dumpsys account` (mapeo `AuthenticatorDescription` y cuentas activas),
   - `cmd package query-services -a android.accounts.AccountAuthenticator` (detecta **cualquier** autenticador de terceros: Telegram, Signal, bancos, correo corporativo, etc.),
   - `ACCOUNT_PKG_MAP` como respaldo,
   - filtrado contra **`pm list packages --user 0 -e`** para **nunca** deshabilitar (y luego re-habilitar por error) paquetes que ya venían deshabilitados por el usuario.
3. **WhatsApp incluido de forma segura:** a diferencia de `DO Studio`, **no** protegemos `com.whatsapp` ni `com.whatsapp.w4b` contra `pm disable-user --user 0`, porque nunca usamos `pm uninstall`. Los chats y datos quedan 100% intactos.
4. **Lista estricta de paquetes protegidos (`config.js` + `bypass-logic.js`):** nunca se deshabilitan sistema (`android`, `settings`, `systemui`, `phone`, `shell`, `providers.*`, `webview`), teclados (`gboard`, `honeyboard`, `swiftkey`, `*inputmethod*`, `*ime*`), Knox/KG (`kgclient`, `knox.cloudmdm.smdms`), `com.ejemplo.locksuite` ni **`com.xiaomi.account` / `com.xiaomi.finddevice` / `com.miui.securitycenter`** (para evitar bloqueos de Find Device).
5. **Freno anti-reinicio inútil:** si el OEM responde `SecurityException` al deshabilitar un paquete que respalda una **cuenta activa**, LockSuite lo detecta en Nivel 2, **no reinicia en vano**, rehabilita todo e informa exactamente qué paquete fue bloqueado.
6. **Manejo de carrera post-desbloqueo:** tras detectar `sys.boot_completed == 1` y que la pantalla está desbloqueada (`dumpsys window` + `dumpsys user` sin `RUNNING_LOCKED`), espera `3.5s` y reintenta `dpm set-device-owner` hasta `6` veces cada `3s` ante `accounts_present`.
7. **Continuidad WebUSB tras el reinicio:**
   - `webadb.js` agrega `Adb.openExisting()` / `Transport.openDevice()` para reabrir el dispositivo ya autorizado usando `navigator.usb.getDevices()` + evento `connect` (sin requerir un nuevo selector del navegador si el usuario tildó *"Permitir siempre desde esta computadora"*).
   - Si Windows/Chrome no lo re-enlaza solo o el usuario recargó la pestaña, existen el botón **חבר מחדש לאחר אתחול** y el banner superior con **המשך לאחר אתחול** (`mdm_post_reboot_state` con TTL de 30 min).
8. **Doble snapshot y restauración verificada:** cada paquete deshabilitado se guarda en `localStorage` (`mdm_disabled_packages`) **y** en `/data/local/tmp/.locksuite_authgate` dentro del celular. `restoreAccounts()` ejecuta `pm enable --user 0 <pkg>`, verifica con `pm list packages --user 0 -d`, reintenta sin `--user 0` si hiciera falta, y solo borra el snapshot cuando **todos** los paquetes están verificados como habilitados.
9. **Accesibilidad sin pisar servicios previos:** `grantAllAppPermissions()` lee `settings get secure enabled_accessibility_services` y usa `mergeAccessibilityServices()` para agregar LockSuite sin borrar otros servicios activos.
10. **Tope explícito en Android 16+ (`SDK >= 36`):** oculta la opción de bypass automático, muestra aviso claro sobre `CVE-2025-48633`, abre el modal informativo con botón directo para abrir Ajustes de cuentas en el teléfono y corta `shouldAttemptLevel3Reboot()` antes de reiniciar.
11. **Seguridad XSS e inyección ADB:** validación estricta de nombres de paquete con `VALID_PKG_RE`, escape HTML (`escapeHtml`) en todos los datos dinámicos (nombres de cuenta, errores, MDM activo, usuarios secundarios) y nunca se usa `localStorage.clear()`.

### Mapa de archivos en LockSuite

| Archivo | Responsabilidad |
| :--- | :--- |
| `admin-backend/public/installer/js/bypass-logic.js` | Módulo puro (sin DOM/WebUSB): usuarios secundarios, `query-services`, plan de bypass, clasificación DPM, detección de desbloqueo, regla de Nivel 3 (`SDK 34–35`), merge de accesibilidad y `escapeHtml`. |
| `admin-backend/public/installer/js/webadb.js` | Agrega `Adb.openExisting(device)` para reconexión WebUSB automática tras reinicio. |
| `admin-backend/public/installer/js/config.js` | `ON_DEVICE_SNAPSHOT_PATH`, timeouts de reinicio/arranque/desbloqueo, `PROTECTED_PACKAGES` ampliados y mensajes de error ADB. |
| `admin-backend/public/installer/js/state.js` | Estado de bypass/reinicio + `savePostRebootState` / `loadPostRebootState` (TTL 30 min) / `clearPostRebootState`. |
| `admin-backend/public/installer/js/adb-client.js` | `executeAdbShellRaw`, `rebootDevice`, `waitForUsbReconnectAndConnect`, `waitForBootCompleted`, `waitForScreenUnlock`, lectura de `ro.build.version.release`/`manufacturer` y detección de snapshot al conectar. |
| `admin-backend/public/installer/js/accounts.js` | Usuarios secundarios (`pm list users`/`pm remove-user`), `query-services`, snapshot en equipo, UI diferenciada Android ≤ 13 / 14–15 / 16+, `disableAuthenticatorsForInstall` y `restoreAccounts` verificado. |
| `admin-backend/public/installer/js/installer.js` | Cascada Nivel 1 → 2 → 3, ruta `resumeAfterReboot`, `setDeviceOwnerWithRetry`, `mergeAccessibilityServices`, `cancelRebootFlow` y mensajes de error guiados. |
| `admin-backend/public/installer/js/ui.js` | Soporte `skipAutoRun` en `navigateTo` para evitar doble ejecución al reanudar post-reinicio. |
| `admin-backend/public/installer/js/main.js` | Enlace de handlers globales, modal Android 16+ vs bypass ≤ 15, banner de rescate/reanudación y confirmación de remoción de usuarios secundarios. |
| `admin-backend/public/installer/index.html` | UI en hebreo (RTL), tarjeta `#reboot-wait-card`, `#secondary-users-box`, aviso Android 14/15 en modal de bypass y modal informativo Android 16+ (`?v=2.1.1`). |
| `admin-backend/public/installer/css/styles.css` | Estilos Material 3 (oscuro y claro) para la tarjeta post-reinicio, usuarios secundarios y avisos. |
| `tools/test_installer_bypass.js` | Batería de pruebas unitarias Node sobre `bypass-logic.js`. |

---

## 4. Comparativa con `DO Studio`

Al auditar `DO Studio` (`do-studio-sidecar.exe`) comprobamos que su idea central de Nivel 3 (deshabilitar + reiniciar + `dpm set-device-owner` + rehabilitar) sí tenía base real en AOSP 14 y 15, pero tenía **5 fallos o limitaciones** que corregimos en LockSuite:

| Aspecto | `DO Studio` | LockSuite (`/installer/`) |
| :--- | :--- | :--- |
| **WhatsApp (`com.whatsapp` / `.w4b`)** | Bloqueado en `BASE_PROTECTED_PACKAGES` → **falla si hay WhatsApp logueado** | Incluido vía `pm disable-user --user 0` (conserva datos y chats) |
| **Descubrimiento de autenticadores** | Lista estática chica (6 `KNOWN_AUTH_PACKAGES` + 11 tipos) | Dinámico: `dumpsys account` + `cmd package query-services` + `ACCOUNT_PKG_MAP` |
| **Apps ya deshabilitadas** | No filtra por habilitadas (`-e`) → riesgo de rehabilitar apps que el usuario desactivó | Filtra contra `pm list packages --user 0 -e` |
| **Reintento post-desbloqueo** | Un solo intento inmediato (carrera con `CalculateHasIncompatibleAccountsTask`) | Espera `3.5s` + hasta `6` reintentos cada `3s` ante `accounts_present` |
| **Bloqueo OEM (`SecurityException`)** | No frena antes de reiniciar | Detecta rechazo en cuenta activa y aborta **antes** del reinicio |
| **Android 16 (`CVE-2025-48633`)** | Intenta reiniciar igual y falla | Detecta `SDK >= 36` y guía directo a remoción manual o QR |
| **Reconexión / recuperación** | Script de escritorio con archivo JSON local | WebUSB auto-reconexión + botón manual + banner post-reinicio + doble snapshot (`localStorage` + equipo) |

---

## 5. Guía práctica para técnicos según versión de Android

### Antes de empezar (todas las versiones)
- Activar **Opciones de desarrollador** y **Depuración USB**.
- Al conectar, **tildar "Permitir siempre desde esta computadora"** y aceptar.
- Mantener la pantalla desbloqueada y el cable USB bien firme.
- Si aparecen **usuarios secundarios** (Dual Messenger, Carpeta Segura, Perfil de trabajo, Espacio Privado), eliminarlos primero desde el paso de cuentas (o manualmente en Ajustes del teléfono).

### En Android 13 o anterior (sin reiniciar)
1. En el paso de cuentas, elegir **התקנה מהירה ללא הסרת חשבונות**.
2. Confirmar el modal y dejar correr la instalación.
3. El instalador instala el APK, deshabilita temporalmente autenticadores, activa `Device Owner` en Nivel 2, rehabilita todo y lanza LockSuite. **No reinicia.**

### En Android 14 y Android 15 (1 reinicio automático corto)
1. En el paso de cuentas, elegir **התקנה מהירה ללא הסרת חשבונות** (etiqueta `Android 14/15 (Beta)`).
2. Dejar marcado **אפשר אתחול קצר אוטומטי של המכשיר (שלב 3)**.
3. Esperar a que instale el APK, deshabilite autenticadores y reinicie el celular.
4. **No desconectar el cable.** Cuando el teléfono termine de prender, **desbloquear la pantalla** (PIN/patrón/huella) apenas lo pida la página: ese paso es indispensable para que Android dispare `ACTION_BOOT_COMPLETED` y recalcule las cuentas en 0.
5. Si el navegador no reconecta solo al volver, tocar **חבר מחדש לאחר אתחול**.
6. Al finalizar, el instalador vuelve a activar **todas** las apps/cuentas automáticamente, verifica que no quede ninguna deshabilitada, otorga permisos/accesibilidad y abre LockSuite.

### En Android 16 o superior (`CVE-2025-48633`)
El bypass automático **no funciona** en builds con el parche `CVE-2025-48633`. Dos opciones:
- **Opción A (sin formatear):** tocar **פתח הגדרות חשבונות במכשיר** en la página, eliminar manualmente todas las cuentas en *Ajustes → Cuentas*, volver y tocar **בדוק שוב**, instalar LockSuite y luego volver a iniciar sesión en las cuentas.
- **Opción B (más rápida y oficial):** reseteo de fábrica y enrolamiento por **código QR** desde el asistente inicial (ver también `instalar-sin-pc.html` / panel admin).

### Si se corta el USB o se recarga la pestaña durante el reinicio
1. Volver a conectar el celular y abrir `/installer/`.
2. En el banner superior aparecen:
   - **המשך לאחר אתחול**: retoma la activación desde el Paso 5 sin reinstalar el APK.
   - **שחזר רכיבים כעת**: rehabilita de inmediato cualquier paquete deshabilitado usando `localStorage` + `/data/local/tmp/.locksuite_authgate`.

---

## 6. Casos especiales por fabricante

- **Samsung (One UI):**
  - **Dual Messenger** (ID `95`) y **Carpeta Segura** (ID `150`) bloquean `Device Owner` aunque no haya cuentas en el usuario `0`.
  - Si **Auto Blocker** (Bloqueador automático) está activo, puede bloquear la instalación vía ADB o la reconexión USB tras reiniciar: conviene desactivarlo temporalmente durante el alta.
  - En One UI 7/8, al enchufar tras reiniciar el USB puede volver a *"Solo carga"*; si la reconexión automática no arranca, cambiar el modo USB o tocar **חבר מחדש לאחר אתחול**.
- **Xiaomi / Redmi / POCO (MIUI / HyperOS):**
  - Activar **"Instalar vía USB"** y **"Depuración USB (Ajustes de seguridad)"** en Opciones de desarrollador.
  - **Cuenta Mi (`com.xiaomi.account`):** está protegida intencionalmente en LockSuite para no disparar bloqueos de *Find Device*. Si hay sesión iniciada, cerrarla manualmente desde Ajustes antes de instalar.
- **Google Pixel / Android 15–16:**
  - **Espacio Privado (Private Space)** crea un usuario secundario; debe eliminarse antes de asignar `Device Owner`.
  - **Advanced Protection Mode (Android 16):** restringe datos por USB mientras la pantalla está bloqueada; mantener el equipo desbloqueado durante todo el proceso.

---

## 7. Anexo: Comandos ADB de diagnóstico y rescate manual

```bash
# Ver versión Android y SDK
adb shell getprop ro.build.version.release
adb shell getprop ro.build.version.sdk
adb shell getprop ro.product.manufacturer

# Ver Device Owner actual y usuarios secundarios
adb shell dpm list-owners
adb shell pm list users

# Ver cuentas y paquetes que registran autenticadores
adb shell dumpsys account
adb shell cmd package query-services -a android.accounts.AccountAuthenticator

# Ver paquetes deshabilitados actualmente en usuario 0
adb shell pm list packages --user 0 -d

# Ver snapshot de rescate guardado por LockSuite en el teléfono
adb shell cat /data/local/tmp/.locksuite_authgate

# Rehabilitar manualmente un paquete puntual (ej. Google Play Services)
adb shell pm enable --user 0 com.google.android.gms

# Abrir pantalla de cuentas en el teléfono
adb shell am start -a android.settings.SYNC_SETTINGS

# Verificar si el equipo ya tiene LockSuite como Device Owner
adb shell dumpsys device_policy | grep -i "locksuite"
```
