package com.ejemplo.locksuite.mdm

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.UserManager
import android.net.VpnService
import android.os.Bundle
import com.ejemplo.locksuite.receiver.DeviceAdminReceiver
import com.ejemplo.locksuite.util.PrefsHelper

class PolicyManager(private val context: Context) {

    private val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val adminComponent = ComponentName(context, DeviceAdminReceiver::class.java)

    companion object {
        /** Lock compartido de ciclo de vida para serializar reapplyAllRestrictions, setLockSuiteSuspended y clearAllRestrictions. */
        private val policyLifecycleLock = Any()
        private val initialProvisionLock = Any()
        /** Un perfil por vez. Adentro no se llama a nada que tome el candado de [GracePeriodManager]. */
        private val profileLock = Any()

        /**
         * true si cualquier flujo activo (actualización por Play, ventana quirúrgica,
         * ventana temporal de instalación o modo Play Store abierto) exige mantener
         * Google Play Store visible/no suspendido.
         */
        fun mustKeepPlayStoreOpen(context: Context): Boolean = try {
            val pm = PolicyManager(context)
            com.ejemplo.locksuite.util.UpdateFlowManager.mustKeepPlayStoreOpen(context) ||
                com.ejemplo.locksuite.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context) ||
                TempInstallWindowManager.isActive(context) ||
                pm.isPlayStoreOpenNoImagesEffective()
        } catch (_: Exception) {
            false
        }

        private const val KEY_INITIAL_AUTO_PROVISION = "initial_auto_provision_v1"
        private const val KEY_VPN_TEMP_UNLOCK_UNTIL = "vpn_config_temp_unlock_until"
        private const val KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED = "vpn_config_temp_unlock_until_elapsed"
        private const val KEY_VPN_TEMP_UNLOCK_BOOT_COUNT = "vpn_config_temp_unlock_boot_count"
        private const val KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED = "vpn_config_temp_unlock_was_blocked"
        private const val KEY_ADB_TEMP_UNLOCK_UNTIL_ELAPSED = "adb_debug_temp_unlock_until_elapsed"
        private const val KEY_ADB_TEMP_UNLOCK_BOOT_COUNT = "adb_debug_temp_unlock_boot_count"
        private const val KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED = "adb_debug_temp_unlock_was_blocked"
        private const val KEY_POPULAR_NON_KOSHER_PENDING_APPLY = "popular_non_kosher_pending_apply"
        internal const val VPN_TEMP_UNLOCK_WINDOW_MS = 60_000L
        internal const val ADB_TEMP_UNLOCK_WINDOW_MS = 300_000L
        const val KEY_PROFILE_AUTO_BLOCK_WAZE_DIDI = "profile_auto_block_waze_didi"
        const val KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX = "webview_manual_unblock_"
        const val KEY_PLAY_STORE_A11Y_BLOCKED = "play_store_accessibility_blocked"
        const val KEY_PLAY_STORE_OPEN_NO_IMAGES = PlayStoreOpenModePolicy.PREF_KEY
        const val KEY_CLASSIC_STORE_ENABLED = "classic_store_enabled"
        const val KEY_MAPS_IMAGES_BLOCKED = MapsNoImagesPolicy.PREF_KEY
        @Volatile private var lastChromePolicyFingerprint: String? = null

        /**
         * Restricciones de creación de perfiles/usuarios secundarios asociadas a
         * `DISALLOW_USER_SWITCH`. Bloquean evasión vía usuario secundario, Perfil de Trabajo,
         * App Clone / Dual Messenger (API 34+) y Espacio Privado (API 35+).
         */
        val PROFILE_CREATION_RESTRICTIONS: List<String>
            get() = profileCreationRestrictions(Build.VERSION.SDK_INT)

        internal fun profileCreationRestrictions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> = buildList {
            add(UserManager.DISALLOW_ADD_USER)
            add(UserManager.DISALLOW_ADD_MANAGED_PROFILE)
            if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                add("no_add_clone_profile")
            }
            if (sdkInt >= 35) { // Build.VERSION_CODES.VANILLA_ICE_CREAM
                add("no_add_private_profile")
            }
        }

        private val ROM_EXTRA_RESTRICTIONS: List<String>
            get() = buildList {
                // Se conserva en la lista de limpieza (suspensión/purga) por equipos previos con 0.7.17.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    add(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    addAll(com.ejemplo.locksuite.provisioning.RomAutoEnroll.ANDROID_13_WIFI_RESTRICTIONS)
                }
            }

        /**
         * Comparación en tiempo constante de firmas HMAC en hex, con fallo cerrado ante cadenas
         * vacías o en blanco (evita bypass si el cálculo HMAC devolviera vacío).
         */
        internal fun signaturesMatchConstantTime(expectedHex: String, providedHex: String): Boolean {
            if (expectedHex.isBlank() || providedHex.isBlank()) return false
            val expectedBytes = expectedHex.trim().lowercase(java.util.Locale.ROOT).toByteArray(Charsets.UTF_8)
            val providedBytes = providedHex.trim().lowercase(java.util.Locale.ROOT).toByteArray(Charsets.UTF_8)
            return java.security.MessageDigest.isEqual(expectedBytes, providedBytes)
        }

        /**
         * Evalúa si la ventana temporal de configuración de VPN sigue vigente usando reloj
         * monotónico (`elapsedRealtime` + `BOOT_COUNT`), con lectura retrocompatible segura ante
         * atraso de reloj para preferencias heredadas de versiones anteriores.
         */
        internal fun isTempVpnUnlockActive(
            untilElapsed: Long,
            savedBootCount: Int,
            nowElapsed: Long,
            currentBootCount: Int,
            legacyUntilWall: Long,
            nowWall: Long,
            maxWindowMs: Long = VPN_TEMP_UNLOCK_WINDOW_MS
        ): Boolean {
            if (untilElapsed > 0L) {
                if (savedBootCount != -1 && currentBootCount != -1 && savedBootCount != currentBootCount) {
                    return false
                }
                val remaining = untilElapsed - nowElapsed
                return remaining > 0L && remaining <= maxWindowMs
            }
            if (legacyUntilWall > 0L) {
                val remainingWall = legacyUntilWall - nowWall
                return remainingWall > 0L && remainingWall <= maxWindowMs
            }
            return false
        }

        /**
         * Extrae el mapa `paquete -> modoWebView` desde un preset `dataObj`, aceptando tanto el
         * formato `JSONObject` (respaldos `.locksuite` locales) como `JSONArray` de `"pkg=mode"`
         * (presets guardados en Firebase RTDB, donde las claves no admiten puntos `.`).
         */
        internal fun parseAppWebViewModesFromPreset(dataObj: org.json.JSONObject): Map<String, String> {
            val obj = dataObj.optJSONObject("appWebViewModes")
            if (obj != null) {
                val out = LinkedHashMap<String, String>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val pkg = keys.next()
                    val mode = EmbeddedBrowserDetector.normalizeAppModeOrNull(obj.optString(pkg, "")) ?: continue
                    if (pkg.isNotBlank() && mode != EmbeddedBrowserDetector.APP_MODE_INHERIT) {
                        out[pkg] = mode
                    }
                }
                return out
            }
            val arr = dataObj.optJSONArray("appWebViewModes") ?: return emptyMap()
            val entries = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "")
                if (item.isNotBlank()) entries.add(item)
            }
            return EmbeddedBrowserDetector.parseAppWebViewModeEntries(entries)
        }

        internal val KNOWN_BROWSER_PACKAGES = listOf(
            "com.android.chrome",
            "com.chrome.beta",
            "org.mozilla.firefox",
            "org.mozilla.focus",
            "com.opera.browser",
            "com.opera.mini.native",
            "com.microsoft.emmx",              // Edge
            "com.sec.android.app.sbrowser",    // Samsung Internet
            "com.brave.browser",
            "com.duckduckgo.mobile.android",
            "com.android.browser",             // Navegador AOSP antiguo
            "com.UCMobile.intl",
            "com.kiwibrowser.browser",
            "com.google.android.googlequicksearchbox" // App de Google / Asistente / Lens (Punto 1)
        )

        /** Guarda de una vez por proceso para autoGrantDeclaredPermissions(). Ver B.55. */
        @Volatile private var permissionsAutoGranted = false

        /**
         * Cuándo se fijó por última vez el launcher kosher como pantalla de inicio con UNA
         * sola entrada persistente (27/9/2026, `System.currentTimeMillis()`). Ver
         * `reafirmarHomeSiHaceFalta()`. No es configuración del administrador: es estado
         * técnico, y se borra cada vez que LockSuite pone o saca la entrada por su cuenta
         * (encender o apagar el launcher, suspender), para que la próxima re-aplicación la
         * vuelva a consolidar.
         */
        const val KEY_HOME_PPA_TS = "kosher_home_ppa_ts_v1"

        /** Cada cuánto se re-consolida igual la entrada de inicio, aunque "Inicio" ya abra la nuestra. */
        private const val HOME_PPA_VIGENCIA_MS = 24L * 60 * 60 * 1000

        private const val GOOGLE_PLAY_SERVICES_PACKAGE = "com.google.android.gms"
        private const val FRP_CONFIG_CHANGED_ACTION = "com.google.android.gms.auth.FRP_CONFIG_CHANGED"

        private val LEGACY_FRP_ACCOUNT_KEYS = listOf(
            "factoryResetProtectionAccounts",
            "factoryResetProtectionAdmin",
            "factoryResetProtectionAdmins"
        )

        /**
         * Hosts del marketplace de Mercado Libre que cierra el switch "Bloqueo de
         * Mercado Libre en Mercado Pago".
         *
         * ⚠️ 17/9 — `mobile.mercadolibre.com*` y `www.mercadolibre.com*` SALIERON
         * de esta lista. `mobile` aloja la autenticación y `www` aloja el captcha
         * (/mla/lgz/captcha). Bloquear www en DNS rompía el captcha de inicio de sesión
         * con ERR_CONNECTION_REFUSED. Ver B.71, B.72 y `WhitelistCatalog`.
         */
        val MERCADO_LIBRE_MP_DOMAINS = listOf(
            "click1.mercadolibre.com.ar",
            "listado.mercadolibre.com.ar",
            "snoopy.mercadolibre.com.ar",
            "click1.mercadolibre.com",
            "listado.mercadolibre.com",
            "snoopy.mercadolibre.com"
        )
    }

    private fun currentBootCount(): Int = try {
        android.provider.Settings.Global.getInt(
            context.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT,
            -1
        )
    } catch (_: Exception) {
        -1
    }

    private fun applySelfUserControlProtection(enable: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            if (!dpm.isDeviceOwnerApp(context.packageName)) return
            val desired = if (enable) listOf(context.packageName) else emptyList()
            val current = try {
                dpm.getUserControlDisabledPackages(adminComponent)
            } catch (_: Exception) {
                null
            }
            if (current == null || current.toSet() != desired.toSet()) {
                dpm.setUserControlDisabledPackages(adminComponent, desired)
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "applySelfUserControlProtection($enable): ${e.message}")
        }
    }

    private fun setRestriction(restriction: String, enable: Boolean): Boolean {
        // Con LockSuite suspendido, activar una restricción guarda la INTENCIÓN
        // pero no la aplica al sistema: el equipo tiene que seguir libre hasta
        // que se reanude. reapplyAllRestrictions() la va a aplicar en ese momento
        // leyendo esta misma preferencia. Desactivar sí se aplica siempre: quitar
        // algo nunca puede romper la promesa de "sin restricciones".
        if (enable && isLockSuiteSuspended()) {
            saveState(restriction, true)
            android.util.Log.i("PolicyManager", "LockSuite suspendido: $restriction queda guardada pero sin aplicar")
            return true
        }
        if (enable &&
            (restriction == UserManager.DISALLOW_INSTALL_APPS ||
                restriction == UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    restriction == UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)) &&
            TempInstallWindowManager.isActive(context)
        ) {
            saveState(restriction, true)
            android.util.Log.i("PolicyManager", "Ventana temporal activa: $restriction queda guardada hasta su cierre")
            return true
        }
        return try {
            if (enable) {
                dpm.addUserRestriction(adminComponent, restriction)
            } else {
                dpm.clearUserRestriction(adminComponent, restriction)
            }
            saveState(restriction, enable)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    private fun saveState(restriction: String, enabled: Boolean) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        prefs.edit().putBoolean(restriction, enabled).apply()
    }

    /**
     * Igual que `setRestriction()`, pero lee primero el estado real y no escribe si ya
     * coincide (27/9/2026, batería). La preferencia se guarda siempre, como en
     * `setRestriction()`. Ante una lectura que falla, escribe igual que antes.
     */
    private fun setRestriccionSiDifiere(restriction: String, enable: Boolean): Boolean {
        val puestaPorNosotros = try {
            dpm.getUserRestrictions(adminComponent).getBoolean(restriction, false)
        } catch (e: Exception) {
            null
        }
        val hayQueEscribir = if (enable) {
            val efectiva = try {
                (context.getSystemService(Context.USER_SERVICE) as UserManager).hasUserRestriction(restriction)
            } catch (e: Exception) {
                null
            }
            PolicyReconciler.hayQueAplicar(true, puestaPorNosotros, efectiva)
        } else {
            PolicyReconciler.hayQueQuitar(puestaPorNosotros)
        }
        if (hayQueEscribir) return setRestriction(restriction, enable)
        saveState(restriction, enable)
        return true
    }

    /**
     * Lo que el sistema tiene puesto AHORA, leído una vez por re-aplicación: las
     * restricciones que puso este Device Owner y las que rigen de verdad para el usuario.
     * Cualquiera de las dos puede venir `null` si la lectura falló; en ese caso
     * `PolicyReconciler` contesta siempre "hay que aplicar".
     */
    private class RestriccionesReales(
        private val delAdmin: Bundle?,
        private val efectivas: Bundle?
    ) {
        fun puestaPorNosotros(r: String): Boolean? = delAdmin?.getBoolean(r, false)
        fun efectiva(r: String): Boolean? = efectivas?.getBoolean(r, false)
        fun yaPuesta(r: String): Boolean =
            !PolicyReconciler.hayQueAplicar(true, puestaPorNosotros(r), efectiva(r))
    }

    private fun leerRestriccionesReales(): RestriccionesReales {
        val delAdmin = try {
            dpm.getUserRestrictions(adminComponent)
        } catch (e: Exception) {
            null
        }
        val efectivas = try {
            (context.getSystemService(Context.USER_SERVICE) as UserManager).userRestrictions
        } catch (e: Exception) {
            null
        }
        return RestriccionesReales(delAdmin, efectivas)
    }

    /**
     * Con la suspensión activa, activar una política guarda la INTENCIÓN en las
     * preferencias pero no toca el sistema: el equipo tiene que seguir libre
     * hasta que se reanude, y en ese momento reapplyAllRestrictions() la aplica
     * leyendo esta misma preferencia.
     *
     * Desactivar nunca se difiere: quitar algo no puede romper la promesa de
     * "sin restricciones".
     *
     * @return true si el cambio quedó diferido (el llamador debe cortar acá).
     */
    private fun deferIfSuspended(prefKey: String, enable: Boolean): Boolean {
        if (!enable || !isLockSuiteSuspended()) return false
        PrefsHelper.getMdmPrefs(context).edit().putBoolean(prefKey, true).apply()
        android.util.Log.i("PolicyManager", "LockSuite suspendido: '$prefKey' se guarda pero no se aplica")
        return true
    }

    // ─────────────────────────────────────────────
    // POLÍTICAS DE SISTEMA
    // ─────────────────────────────────────────────

    fun setFactoryResetBlocked(block: Boolean): Boolean {
        if (deferIfSuspended(UserManager.DISALLOW_FACTORY_RESET, block)) return true
        val ok = setRestriction(UserManager.DISALLOW_FACTORY_RESET, block)
        // DISALLOW_FACTORY_RESET por si solo saca la opcion de Ajustes: no hay garantia
        // publica de que tambien bloquee el menu de recovery fuera de Samsung (ver informe
        // de investigacion "bloqueo de reset/flasheo"). En Samsung con Knox SDK integrado
        // y licenciado, KnoxHardening ademas intenta el bloqueo real de recovery; si el
        // SDK no esta integrado o el equipo no es Samsung, esta llamada no hace nada (no
        // falla ni afecta el resto de la funcion).
        KnoxHardening.setFactoryResetBlocked(context, block)
        return ok
    }

    fun setInstallAppsBlocked(block: Boolean): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val previousState = prefs.getBoolean("install_apps_blocked_admin", false)
        prefs.edit().putBoolean("install_apps_blocked_admin", block).apply()
        if (refreshInstallRestriction()) {
            return true
        }

        // No mostrar un estado que Android no aceptó. Restauramos la intención
        // anterior y procuramos reimponerla antes de informar el fallo.
        prefs.edit().putBoolean("install_apps_blocked_admin", previousState).apply()
        refreshInstallRestriction()
        return false
    }

    fun isInstallAppsBlocked(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("install_apps_blocked_admin", false)
    }

    fun refreshInstallRestriction(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (prefs.getBoolean("locksuite_suspended", false)) {
            android.util.Log.i("PolicyManager", "LockSuite suspendido: omitiendo refreshInstallRestriction")
            return true
        }
        if (prefs.getBoolean("mdm_install_in_progress", false)) {
            android.util.Log.i("PolicyManager", "Instalación MDM en progreso: omitiendo refreshInstallRestriction")
            return true
        }
        if (TempInstallWindowManager.isActive(context)) {
            android.util.Log.i("PolicyManager", "Ventana temporal de instalación activa: omitiendo refreshInstallRestriction")
            return true
        }
        if (com.ejemplo.locksuite.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)) {
            android.util.Log.i("PolicyManager", "Sesión quirúrgica de Google Play activa: omitiendo refreshInstallRestriction")
            return true
        }

        val isBlocked = prefs.getBoolean("install_apps_blocked_admin", false)
        val allowed = prefs.getStringSet("allowed_packages", null) ?: emptySet()
        val hasAllowedApps = allowed.any { it != context.packageName && it != "com.ejemplo.locksuite" }

        val openModeEffective = isPlayStoreOpenNoImagesEffective()
        val appController = AppController(context)
        // 27/9/2026 (batería): `setRestriccionSiDifiere` en vez de `setRestriction`. Esto
        // corre al final de cada re-aplicación (cada 15 min): poner o sacar de nuevo una
        // restricción que ya está como corresponde reescribía el archivo de políticas del
        // sistema igual. Ver PolicyReconciler.
        if (PlayStoreOpenModePolicy.shouldEnforceProgrammaticInstall(isBlocked, openModeEffective, hasAllowedApps)) {
            // Bloqueo programático: permite instalaciones en sistema, pero PackageReceiver filtra por código
            if (!setRestriccionSiDifiere(UserManager.DISALLOW_INSTALL_APPS, false)) return false
            prefs.edit().putBoolean("install_blocked_programmatic", true).apply()
            if (openModeEffective) {
                ensurePlayStoreVisibleForOpenMode()
            } else {
                try {
                    // Respetar preferencia explícita de Play Store (si suspend_com.android.vending es false, no suspender)
                    val isPlayStoreSuspended = prefs.getBoolean("suspend_com.android.vending", true)
                    appController.suspendApp("com.android.vending", isPlayStoreSuspended)
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "No se pudo actualizar el estado de Play Store", e)
                }
            }
        } else if (isBlocked) {
            // Bloqueo nativo estricto: bloquea a nivel de OS
            if (!setRestriccionSiDifiere(UserManager.DISALLOW_INSTALL_APPS, true)) return false
            prefs.edit().putBoolean("install_blocked_programmatic", false).apply()
            try {
                // Respetar preferencia explícita de Play Store (si suspend_com.android.vending es false, no suspender)
                val isPlayStoreSuspended = prefs.getBoolean("suspend_com.android.vending", true)
                appController.suspendApp("com.android.vending", isPlayStoreSuspended)
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "No se pudo actualizar el estado de Play Store", e)
            }
        } else {
            // Sin bloqueo
            if (!setRestriccionSiDifiere(UserManager.DISALLOW_INSTALL_APPS, false)) return false
            prefs.edit().putBoolean("install_blocked_programmatic", false).apply()
            try {
                val isPlayStoreSuspended = prefs.getBoolean("suspend_com.android.vending", false)
                appController.suspendApp("com.android.vending", isPlayStoreSuspended)
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "No se pudo actualizar el estado de Play Store", e)
            }
        }
        return true
    }

    fun isPlayStoreSuspended(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return prefs.getBoolean("suspend_com.android.vending", prefs.getBoolean("install_apps_blocked_admin", false))
    }

    /**
     * Switch 1 de "Bloqueo de Play Store": bloquea/suspende la app de Google Play
     * (`com.android.vending`), reflejándose también en la sección Aplicaciones.
     */
    fun isPlayStoreAppBlocked(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return isPlayStoreSuspended() || prefs.getBoolean("hide_${AppController.PKG_PLAY_STORE}", false)
    }

    fun setPlayStoreAppBlocked(block: Boolean): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val appController = AppController(context)
        return if (block) {
            val suspendedOk = appController.suspendApp(AppController.PKG_PLAY_STORE, true)
            if (suspendedOk) {
                true
            } else {
                prefs.edit().putBoolean("suspend_${AppController.PKG_PLAY_STORE}", true).commit()
                isPlayStoreAppBlocked()
            }
        } else {
            prefs.edit()
                .putBoolean("hide_${AppController.PKG_PLAY_STORE}", false)
                .putBoolean("suspend_${AppController.PKG_PLAY_STORE}", false)
                .commit()
            val unhid = appController.hideApp(AppController.PKG_PLAY_STORE, false)
            val unsuspended = appController.suspendApp(AppController.PKG_PLAY_STORE, false)
            unhid || unsuspended || !isPlayStoreAppBlocked()
        }
    }

    /**
     * Switch 2 de "Bloqueo de Play Store": rebote por Accesibilidad al abrir Play Store
     * (impide abrirla desde links u otras apps sin depender de `install_apps_blocked_admin`).
     */
    fun isPlayStoreAccessibilityBlocked(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (prefs.contains(KEY_PLAY_STORE_A11Y_BLOCKED)) {
            return prefs.getBoolean(KEY_PLAY_STORE_A11Y_BLOCKED, false)
        }
        return isInstallAppsBlocked() || isPlayStoreAppBlocked()
    }

    fun setPlayStoreAccessibilityBlocked(block: Boolean): Boolean {
        if (deferIfSuspended(KEY_PLAY_STORE_A11Y_BLOCKED, block)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(KEY_PLAY_STORE_A11Y_BLOCKED, block)
            .commit()
        return true
    }

    /**
     * Modo opcional «Play Store abierta sin imágenes (solo apps autorizadas)» (B.156).
     * Apagado por defecto (`false`): solo se activa cuando el administrador enciende el switch
     * explícitamente (y rige mientras la Tienda de este equipo esté abierta —`kosher`, `trabajo` o
     * `lite`— y no sea ROM offline).
     */
    fun isPlayStoreOpenNoImagesEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean(KEY_PLAY_STORE_OPEN_NO_IMAGES, false)
    }

    fun isPlayStoreOpenNoImagesEffective(): Boolean {
        return PlayStoreOpenModePolicy.isEffectivelyActive(
            switchEnabled = isPlayStoreOpenNoImagesEnabled(),
            storeMode = PlayStoreManager.mode(context),
            isRomOffline = com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
        )
    }

    /**
     * Desoculta y desuspende `com.android.vending` en el sistema cuando el modo abierto sin
     * imágenes está activo, SIN sobrescribir `hide_com.android.vending` ni
     * `suspend_com.android.vending` para restaurar la política previa si el modo se apaga.
     */
    fun ensurePlayStoreVisibleForOpenMode() {
        if (!isPlayStoreOpenNoImagesEffective() || isLockSuiteSuspended()) return
        try {
            val yaOculta = try {
                dpm.isApplicationHidden(adminComponent, AppController.PKG_PLAY_STORE)
            } catch (_: Exception) {
                false
            }
            if (yaOculta) {
                AppUnhideGuard.unhideSafely(context, dpm, adminComponent, AppController.PKG_PLAY_STORE)
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "ensurePlayStoreVisibleForOpenMode(unhide): ${e.message}")
        }
        try {
            val yaSuspendida = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    dpm.isPackageSuspended(adminComponent, AppController.PKG_PLAY_STORE)
                } catch (_: Exception) {
                    true
                }
            } else {
                true
            }
            if (yaSuspendida) {
                dpm.setPackagesSuspended(adminComponent, arrayOf(AppController.PKG_PLAY_STORE), false)
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "ensurePlayStoreVisibleForOpenMode(unsuspend): ${e.message}")
        }
    }

    fun syncPlayStoreOpenModeState() {
        if (isLockSuiteSuspended()) return
        refreshInstallRestriction()
        if (isPlayStoreOpenNoImagesEffective()) {
            ensurePlayStoreVisibleForOpenMode()
            com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
        } else if (!com.ejemplo.locksuite.util.UpdateFlowManager.mustKeepPlayStoreOpen(context) &&
            !TempInstallWindowManager.isActive(context) &&
            !com.ejemplo.locksuite.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)
        ) {
            restoreInstallRestrictions()
            com.ejemplo.locksuite.service.LockSuiteAccessibilityService.onPlayStoreOpenModeDisabled()
        }
        if (isKioskLockTaskEnabled()) {
            applyKioskLockTask(true)
        }
    }

    fun setPlayStoreOpenNoImages(enabled: Boolean): Boolean {
        if (deferIfSuspended(KEY_PLAY_STORE_OPEN_NO_IMAGES, enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(KEY_PLAY_STORE_OPEN_NO_IMAGES, enabled)
            .commit()
        syncPlayStoreOpenModeState()
        return true
    }

    fun isClassicStoreEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(KEY_CLASSIC_STORE_ENABLED, false)

    fun setClassicStoreEnabled(enabled: Boolean): Boolean {
        if (deferIfSuspended(KEY_CLASSIC_STORE_ENABLED, enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(KEY_CLASSIC_STORE_ENABLED, enabled)
            .commit()
        return true
    }

    fun restoreInstallRestrictions() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        // 28/10/2026 (B.99): con una actualización POR GOOGLE PLAY en curso, esto no puede
        // correr: apagaría la marca de instalación, volvería a bloquear la instalación de
        // apps y re-ocultaría/re-suspendería Play Store con la descarga a mitad. Quien lo
        // llama en ese momento es otra instalación (la Tienda del celular, el OTA) que
        // terminó; las restricciones las restaura el cierre del flujo, que llama acá cuando
        // el flujo ya figura cerrado.
        if (com.ejemplo.locksuite.util.UpdateFlowManager.mustKeepPlayStoreOpen(context) ||
            com.ejemplo.locksuite.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context) ||
            com.ejemplo.locksuite.util.SelfUpdater.hasActiveSystemCommit() ||
            com.ejemplo.locksuite.mdm.AndroidAutoStubInstaller.isBusy()
        ) {
            android.util.Log.i("PolicyManager", "restoreInstallRestrictions: flujo, commit OTA/AA o ventana quirúrgica en curso; la restaura su cierre")
            return
        }
        if (TempInstallWindowManager.isActive(context)) {
            prefs.edit().putBoolean("mdm_install_in_progress", false).apply()
            android.util.Log.i("PolicyManager", "restoreInstallRestrictions: ventana temporal activa; las restricciones se restauran al vencer")
            return
        }
        prefs.edit().putBoolean("mdm_install_in_progress", false).apply()
        if (prefs.getBoolean("locksuite_suspended", false)) {
            android.util.Log.i("PolicyManager", "LockSuite suspendido: no se re-imponen los bloqueos de instalación")
            return
        }
        
        // Restaurar restricción de orígenes desconocidos si estaba activada previamente
        if (isRestrictionEnabled(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)) {
            try {
                dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
                android.util.Log.i("PolicyManager", "Restaurada restricción DISALLOW_INSTALL_UNKNOWN_SOURCES")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        
        // Restaurar restricción de apps (nativa o programática)
        refreshInstallRestriction()

        // Restaurar estado de ocultamiento y suspensión de Play Store según sus preferencias
        if (isPlayStoreOpenNoImagesEffective()) {
            ensurePlayStoreVisibleForOpenMode()
        } else {
            try {
                val shouldHidePlayStore = prefs.getBoolean("hide_com.android.vending", false)
                val shouldSuspendPlayStore = prefs.getBoolean("suspend_com.android.vending", prefs.getBoolean("install_apps_blocked_admin", false))
                
                if (shouldHidePlayStore) {
                    AppUnhideGuard.clear(context, "com.android.vending")
                    dpm.setApplicationHidden(adminComponent, "com.android.vending", true)
                } else {
                    AppUnhideGuard.unhideSafely(context, dpm, adminComponent, "com.android.vending")
                }
                if (!shouldHidePlayStore) {
                    dpm.setPackagesSuspended(adminComponent, arrayOf("com.android.vending"), shouldSuspendPlayStore)
                }
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "No se pudo restaurar ocultamiento/suspension de Play Store: ${e.message}")
            }
        }
    }

    /**
     * Levanta a nivel de sistema Play Store y las restricciones de instalación sin alterar
     * las preferencias guardadas del administrador, para que al vencer la ventana vuelva todo
     * exactamente a su configuración previa.
     */
    fun applyTempInstallWindowOpen() {
        try {
            dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_APPS)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "No se pudo levantar DISALLOW_INSTALL_APPS: ${e.message}")
        }
        try {
            dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "No se pudo levantar DISALLOW_INSTALL_UNKNOWN_SOURCES: ${e.message}")
        }
        try {
            AppUnhideGuard.unhideSafely(context, dpm, adminComponent, AppController.PKG_PLAY_STORE)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "No se pudo desocultar Play Store: ${e.message}")
        }
        try {
            dpm.setPackagesSuspended(adminComponent, arrayOf(AppController.PKG_PLAY_STORE), false)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "No se pudo desuspender Play Store: ${e.message}")
        }
        if (isKioskLockTaskEnabled()) {
            applyKioskLockTask(true)
        }
    }

    fun applyTempInstallWindowClosed() {
        restoreInstallRestrictions()
        if (isKioskLockTaskEnabled()) {
            applyKioskLockTask(true)
        }
    }

    fun setHideSuspendedApps(block: Boolean) {
        if (deferIfSuspended("hide_suspended_apps", block)) return
        val prefs = PrefsHelper.getMdmPrefs(context)
        prefs.edit().putBoolean("hide_suspended_apps", block).apply()
        val appController = AppController(context)
        val installedApps = appController.getUserApps(loadIcon = false)
        for (app in installedApps) {
            if (app.isSuspended) {
                appController.hideApp(app.packageName, block)
            }
        }
    }

    fun isHideSuspendedApps(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return prefs.getBoolean("hide_suspended_apps", false)
    }

    fun setUninstallAppsBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_UNINSTALL_APPS, block)

    fun setDebuggingFeaturesBlocked(block: Boolean): Boolean {
        PrefsHelper.getMdmPrefs(context).edit()
            .remove(KEY_ADB_TEMP_UNLOCK_UNTIL_ELAPSED)
            .remove(KEY_ADB_TEMP_UNLOCK_BOOT_COUNT)
            .remove(KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED)
            .apply()
        return setRestriction(UserManager.DISALLOW_DEBUGGING_FEATURES, block)
    }

    fun isUserSwitchBlocked(): Boolean =
        isRestrictionEnabled(UserManager.DISALLOW_USER_SWITCH)

    fun setUserSwitchBlocked(block: Boolean): Boolean {
        val ok = setRestriction(UserManager.DISALLOW_USER_SWITCH, block)
        if (!(block && isLockSuiteSuspended())) {
            PROFILE_CREATION_RESTRICTIONS.forEach { restriction ->
                try {
                    if (block) {
                        dpm.addUserRestriction(adminComponent, restriction)
                    } else {
                        dpm.clearUserRestriction(adminComponent, restriction)
                    }
                } catch (_: Exception) {}
            }
        }
        return ok
    }

    fun setModifyAccountsBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_MODIFY_ACCOUNTS, block)

    fun setSafeBootBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_SAFE_BOOT, block)

    fun setUnknownSourcesBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES, block)

    fun setWifiConfigBlocked(block: Boolean): Boolean {
        val r1 = setRestriction(UserManager.DISALLOW_CONFIG_WIFI, block)
        val r2 = setRestriction(UserManager.DISALLOW_NETWORK_RESET, block)
        // Nota sobre la guarda "if (SDK >= P)" que había acá: no aportaba compatibilidad,
        // la sacaba. UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS es una constante String
        // de compilación, así que el compilador la reemplaza por su literal
        // ("no_config_mobile_networks") y el bytecode queda idéntico al de pasar el string
        // a mano — nunca hubo riesgo de que "faltara la constante" en Android 7/8. Y si el
        // sistema rechazara la clave, setRestriction ya atrapa la excepción y devuelve
        // false. Con la guarda, en Android 7/8 no se intentaba aplicar la restricción y
        // aun así se devolvía true: el panel informaba un bloqueo que no existía. Se vuelve
        // a intentar siempre y se reporta el resultado real.
        val r3 = setRestriction(UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS, block)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            for (extraWifi in com.ejemplo.locksuite.provisioning.RomAutoEnroll.ANDROID_13_WIFI_RESTRICTIONS) {
                if (!block && isRestrictionEnabled(extraWifi)) {
                    setRestriction(extraWifi, false)
                } else if (block && com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()) {
                    setRestriction(extraWifi, true)
                }
            }
        }
        return r1 && r2 && r3
    }

    // ─────────────────────────────────────────────
    // HARDWARE Y PANTALLA
    // ─────────────────────────────────────────────

    /**
     * Brillo de la pantalla, el de verdad y no el de una sola ventana (30/12/2026, B.173): la barra de
     * los Ajustes kosher solo aclaraba esa pantalla porque la app no tiene WRITE_SETTINGS, y el Device
     * Owner no lo necesita desde Android 9. Antes de eso alcanza con WRITE_SECURE_SETTINGS.
     */
    fun canChangeBrightness(): Boolean =
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && dpm.isDeviceOwnerApp(context.packageName)) ||
            android.provider.Settings.System.canWrite(context) ||
            context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    fun isAutoBrightness(): Boolean = android.provider.Settings.System.getInt(
        context.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE, 0
    ) == android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC

    fun setAutoBrightness(auto: Boolean): Boolean = putSystemSetting(
        android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
        if (auto) android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        else android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
    )

    /** Con el brillo automático prendido, Android pisa enseguida lo que se elija: por eso lo apaga. */
    fun setScreenBrightness(level: Int): Boolean {
        if (isAutoBrightness() && !setAutoBrightness(false)) return false
        return putSystemSetting(android.provider.Settings.System.SCREEN_BRIGHTNESS, level.coerceIn(1, 255))
    }

    private fun putSystemSetting(name: String, value: Int): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                dpm.setSystemSetting(adminComponent, name, value.toString())
                return true
            } catch (_: Exception) {
                // Sin Device Owner, o un fabricante que no lo permite: se prueba escribiéndolo directo.
            }
        }
        return try {
            android.provider.Settings.System.putInt(context.contentResolver, name, value)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "No se pudo cambiar $name: ${e.message}")
            false
        }
    }

    fun setCameraDisabled(disabled: Boolean): Boolean {
        if (deferIfSuspended("camera_disabled", disabled)) return true
        return try {
            dpm.setCameraDisabled(adminComponent, disabled)
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("camera_disabled", disabled).apply()
            true
        } catch (e: SecurityException) {
            e.printStackTrace()
            false
        }
    }

    fun isCameraDisabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("camera_disabled", false)
    }

    fun setScreenCaptureBlocked(block: Boolean): Boolean {
        if (deferIfSuspended("screen_capture_blocked", block)) return true
        return try {
            dpm.setScreenCaptureDisabled(adminComponent, block)
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("screen_capture_blocked", block).apply()
            true
        } catch (e: SecurityException) {
            e.printStackTrace()
            false
        }
    }

    fun isScreenCaptureBlocked(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("screen_capture_blocked", false)
    }

    fun setStatusBarDisabled(disabled: Boolean): Boolean {
        if (deferIfSuspended("statusbar_disabled", disabled)) return true
        return try {
            dpm.setStatusBarDisabled(adminComponent, disabled)
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("statusbar_disabled", disabled).apply()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isStatusBarDisabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("statusbar_disabled", false)
    }

    /**
     * Notificaciones persistentes de servicios gestionados (`WatchdogForegroundService`,
     * `KosherVpnService`, `WatermarkService`). Apagado por defecto (`false`).
     */
    fun isPersistentNotificationsEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(
            PersistentNotificationPolicy.KEY_PREF_PERSISTENT_NOTIFICATIONS,
            false
        )

    fun setPersistentNotificationsEnabled(enable: Boolean): Boolean {
        if (deferIfSuspended(PersistentNotificationPolicy.KEY_PREF_PERSISTENT_NOTIFICATIONS, enable)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(PersistentNotificationPolicy.KEY_PREF_PERSISTENT_NOTIFICATIONS, enable)
            .apply()
        com.ejemplo.locksuite.util.ManagedServiceStarter.syncRunningServices()
        return true
    }

    /**
     * @param enabled  Activa o desactiva el launcher Kosher.
     * @param openImmediately  Si true (defecto), al activar abre inmediatamente KosherLauncherActivity
     *                         y al desactivar regresa al launcher nativo. Pasar false cuando se llama
     *                         desde applyAllPolicies / Watchdog para no interrumpir al usuario.
     */
    // ─────────────────────────────────────────────
    // KIOSCO REAL DEL SISTEMA OPERATIVO  (Lock Task, 2/9/2026)
    //
    // Copiado de A Bloq (`kiosk/manager/KioskLockManager.kt`), que es donde LockSuite
    // estaba claramente más flojo.
    //
    // QUÉ PROBLEMA RESUELVE. `KosherLauncherActivity` es una Activity de Compose común,
    // registrada como launcher preferido con `addPersistentPreferredActivity()`. Eso hace
    // que sea LA pantalla de inicio, pero **no impide salir de ella**: basta con que algo
    // lance otra Activity —una notificación, un enlace profundo, un intent de otra app, el
    // botón de recientes en algunos equipos— para estar fuera del launcher kosher, con la
    // app abierta. La lista de apps permitidas del launcher es, hoy, una decisión de
    // interfaz: nadie la hace cumplir.
    //
    // Con Lock Task la hace cumplir **el sistema operativo**: solo se pueden abrir los
    // paquetes de la lista blanca, y el intento de abrir cualquier otro lo rechaza Android,
    // no LockSuite. Es la misma diferencia que hay entre el proxy "recomendado" y una ruta
    // de VPN: una es una sugerencia y la otra la aplica el kernel.
    //
    // POR QUÉ NO SE USA `LOCK_TASK_FEATURE_NONE` COMO A BLOQ. `NONE` bloquea también el
    // menú de encendido y el bloqueo de pantalla. Un equipo del que no se puede salir Y que
    // no se puede apagar Y que no tiene pantalla de bloqueo es un ladrillo cómodo de crear
    // y muy incómodo de deshacer, sobre todo probando. El conjunto elegido acá deja:
    //   • HOME — el botón de inicio vuelve al launcher kosher (que es lo que queremos);
    //   • GLOBAL_ACTIONS — se puede apagar y reiniciar el equipo;
    //   • KEYGUARD — sigue habiendo pantalla de bloqueo;
    //   • NOTIFICATIONS — se ven las notificaciones (si no, no se ve ni una llamada perdida).
    // y deja fuera OVERVIEW (recientes), que es la vía de escape que importa.
    // Si algún día se quiere el kiosco total, es cambiar esta constante por
    // `LOCK_TASK_FEATURE_NONE` — pero probalo en un equipo de descarte primero.
    //
    // ⚠️ ADVERTENCIA QUE HAY QUE LEER ANTES DE ENCENDERLO. Estando en Lock Task solo se
    // abren los paquetes de la lista. **Si el marcador telefónico no está en la lista de
    // apps permitidas del launcher, el código de emergencia `*#*#9999#*#*` no se puede
    // marcar**, y esa es la vía de recuperación del equipo. LockSuite se agrega siempre a
    // sí misma; el marcador es decisión del administrador. Por eso el interruptor viene
    // APAGADO por defecto.
    // ─────────────────────────────────────────────

    // ─────────────────────────────────────────────
    // MODO TELÉFONO DE TECLAS  (2/9/2026)
    //
    // Pantalla de inicio estilo Nokia manejada con la cruceta y los números, con íconos
    // propios por FUNCIÓN (Llamadas, Contactos, Mensajes…) en vez del ícono original de
    // cada app. Ver ui/launcher/NokiaKeypadScreen.kt y NokiaIconSet.kt.
    //
    // Son DOS interruptores separados a propósito:
    //   • `nokia_keypad_mode` cambia la pantalla del launcher. Inofensivo: se puede
    //     encender y apagar sin riesgo.
    //   • `nokia_touch_enabled` apaga el táctil DENTRO del launcher. Ese sí tiene filo:
    //     en un equipo sin teclas físicas deja la pantalla de inicio manejable solo por
    //     el panel (o con el gesto de emergencia de 3 s en la esquina superior derecha).
    //     Por eso viene ENCENDIDO por defecto: apagar el táctil es una decisión explícita.
    // ─────────────────────────────────────────────

    fun isNokiaKeypadMode(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("nokia_keypad_mode", false)

    fun setNokiaKeypadMode(enable: Boolean): Boolean {
        if (deferIfSuspended("nokia_keypad_mode", enable)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("nokia_keypad_mode", enable).apply()
        if (enable) {
            // El modo Nokia requiere que el launcher kosher esté activo
            if (!isKosherLauncherEnabled()) {
                setKosherLauncherEnabled(true, openImmediately = true)
            } else {
                try {
                    val i = Intent(context, com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra("REFRESH_NOKIA", true)
                    }
                    context.startActivity(i)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        } else {
            if (isKosherLauncherEnabled()) {
                try {
                    val i = Intent(context, com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra("REFRESH_NOKIA", true)
                    }
                    context.startActivity(i)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        try {
            com.ejemplo.locksuite.util.FirebaseDeviceSync.syncDeviceInfo(context)
        } catch (_: Exception) {}
        return true
    }

    fun isNokiaTouchEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("nokia_touch_enabled", true)

    fun setNokiaTouchEnabled(enable: Boolean): Boolean {
        if (deferIfSuspended("nokia_touch_enabled", enable)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("nokia_touch_enabled", enable).apply()
        if (isKosherLauncherEnabled()) {
            try {
                val i = Intent(context, com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("REFRESH_NOKIA", true)
                }
                context.startActivity(i)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        try {
            com.ejemplo.locksuite.util.FirebaseDeviceSync.syncDeviceInfo(context)
        } catch (_: Exception) {}
        return true
    }

    fun isKioskLockTaskEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("kiosk_lock_task_enabled", false)

    /**
     * Paquetes que pueden correr en Lock Task: los permitidos del launcher kosher, más
     * LockSuite. LockSuite va siempre y sin excepción: es la que entra a Lock Task, la que
     * lo tiene que poder soltar, y la que muestra la pantalla de recuperación.
     */
    private fun lockTaskAllowedPackages(): Array<String> {
        val allowed = PrefsHelper.getMdmPrefs(context)
            .getStringSet("allowed_packages", null) ?: emptySet()
        val dialerPkgs = try {
            val dialIntent = Intent(Intent.ACTION_DIAL)
            context.packageManager.queryIntentActivities(
                dialIntent,
                PackageManager.MATCH_SYSTEM_ONLY
            ).mapNotNull { it.activityInfo?.packageName }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
        val extraEssential = setOf(
            context.packageName,
            "com.android.dialer",
            "com.google.android.dialer",
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.android.incallui",
            "com.android.server.telecom",
            "com.android.phone"
        )
        // 28/10/2026 (B.99): mientras dura una actualización POR GOOGLE PLAY, Play Store
        // entra a la lista. Si no, con el kiosco encendido Android no la deja pasar al
        // frente y el flujo se queda reabriéndola hasta rendirse. UpdateFlowManager vuelve
        // a escribir la lista al empezar y al terminar (refreshKioskForUpdate).
        val porActualizacion = try {
            if (com.ejemplo.locksuite.util.UpdateFlowManager.mustKeepPlayStoreOpen(context) ||
                com.ejemplo.locksuite.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context) ||
                isPlayStoreOpenNoImagesEffective()
            ) setOf("com.android.vending")
            else emptySet()
        } catch (_: Exception) {
            emptySet()
        }
        // 29/10/2026 (B.101): las apps que la Tienda Play ofrece e instaló. Sin esto, con el
        // kiosco encendido, una app recién instalada desde la tienda no se podría abrir.
        val deLaTienda = try {
            PlayStoreManager.kioskPackages(context)
        } catch (_: Exception) {
            emptySet()
        }
        val porVentanaTemporal = try {
            if (TempInstallWindowManager.isActive(context)) {
                setOf(
                    "com.android.vending",
                    "com.google.android.packageinstaller",
                    "com.android.packageinstaller"
                )
            } else {
                emptySet()
            }
        } catch (_: Exception) {
            emptySet()
        }
        return (allowed + dialerPkgs + extraEssential + porActualizacion + deLaTienda + porVentanaTemporal).toTypedArray()
    }

    fun setKioskLockTaskEnabled(enable: Boolean): Boolean {
        if (deferIfSuspended("kiosk_lock_task_enabled", enable)) return true
        return try {
            PrefsHelper.getMdmPrefs(context).edit()
                .putBoolean("kiosk_lock_task_enabled", enable).apply()
            applyKioskLockTask(enable)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    /**
     * Aplica el estado de Lock Task al sistema. Se llama al encender el interruptor, al
     * reaplicar restricciones tras un reinicio, y cada vez que cambia la lista de apps
     * permitidas del launcher (si no, una app recién permitida no se podría abrir).
     */
    fun applyKioskLockTask(enable: Boolean) {
        // 27/9/2026 (batería): se lee el estado real y solo se escribe lo que difiere. Esto
        // corre en CADA re-aplicación (cada 15 min), con el kiosco encendido o apagado, y en
        // Android 13 `setLockTaskPackages` guarda `device_policies.xml` y avisa al
        // ActivityManager siempre, aunque la lista sea la misma. El orden de las dos
        // escrituras (lista primero, features después) no cambia. Ante una lectura que
        // falla, se escribe como antes.
        try {
            val paquetes = if (enable) lockTaskAllowedPackages() else arrayOf()
            // `getLockTaskPackages` es pública recién desde Android 8 (API 26). En 7.x no se
            // lee: `null` = "no se sabe" = se escribe como antes.
            val actuales = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    dpm.getLockTaskPackages(adminComponent).toList()
                } catch (e: Exception) {
                    null
                }
            } else {
                null
            }
            if (enable) {
                if (!PolicyReconciler.mismoConjunto(actuales, paquetes.toList())) {
                    dpm.setLockTaskPackages(adminComponent, paquetes)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    setLockTaskFeaturesSiDifiere(
                        DevicePolicyManager.LOCK_TASK_FEATURE_HOME or
                            DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS or
                            DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD or
                            DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS
                    )
                }
                com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity.pinIfInFront()
            } else {
                // Vaciar la lista PRIMERO: con la lista vacía, cualquier tarea que siguiera
                // anclada se suelta sola. Al revés (devolver las features y después vaciar)
                // deja una ventana en que el equipo sigue anclado sin lista.
                if (!PolicyReconciler.mismoConjunto(actuales, emptyList())) {
                    com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity.unpin()
                    dpm.setLockTaskPackages(adminComponent, paquetes)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    setLockTaskFeaturesSiDifiere(
                        DevicePolicyManager.LOCK_TASK_FEATURE_HOME or
                            DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS or
                            DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD or
                            DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS or
                            DevicePolicyManager.LOCK_TASK_FEATURE_OVERVIEW or
                            DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO
                    )
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.P)
    private fun setLockTaskFeaturesSiDifiere(deseadas: Int) {
        val actuales = try {
            dpm.getLockTaskFeatures(adminComponent)
        } catch (e: Exception) {
            null
        }
        if (actuales != deseadas) {
            dpm.setLockTaskFeatures(adminComponent, deseadas)
        }
    }

    private fun kosherLauncherComponent(): ComponentName =
        ComponentName(context, "com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity")

    internal fun setKosherLauncherComponentEnabled(enabled: Boolean): Boolean {
        return try {
            val pm = context.packageManager
            val component = kosherLauncherComponent()
            val currentState = pm.getComponentEnabledSetting(component)
            if (!PolicyReconciler.hayQueCambiarComponenteLauncher(
                    deseadoHabilitado = enabled,
                    estadoActual = currentState,
                    stateDefault = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                    stateEnabled = PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    stateDisabled = PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                )
            ) {
                return false
            }
            val targetState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PolicyReconciler.estadoParaApagarLauncher(Build.VERSION.SDK_INT)
            }
            pm.setComponentEnabledSetting(component, targetState, PackageManager.DONT_KILL_APP)
            if (!enabled) com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity.closeOpen()
            true
        } catch (e: Exception) {
            android.util.Log.w(
                "PolicyManager",
                "No se pudo cambiar estado de KosherLauncherActivity (enabled=$enabled): ${e.message}"
            )
            false
        }
    }

    fun syncKosherLauncherComponentState() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val shouldBeEnabled = !prefs.getBoolean("locksuite_purged", false) &&
            !isLockSuiteSuspended() &&
            isKosherLauncherEnabled()
        val changed = setKosherLauncherComponentEnabled(shouldBeEnabled)
        if (changed && shouldBeEnabled) {
            prefs.edit().remove(KEY_HOME_PPA_TS).apply()
        }
    }

    fun disableKosherLauncherIfInactive() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val shouldBeEnabled = !prefs.getBoolean("locksuite_purged", false) &&
            !isLockSuiteSuspended() &&
            isKosherLauncherEnabled()
        if (!shouldBeEnabled) {
            try {
                dpm.clearPackagePersistentPreferredActivities(adminComponent, context.packageName)
            } catch (_: Exception) {}
            setKosherLauncherComponentEnabled(false)
        }
    }

    fun setKosherLauncherEnabled(enabled: Boolean, openImmediately: Boolean = true): Boolean {
        if (deferIfSuspended("kosher_launcher_enabled", enabled)) return true
        val prefs = PrefsHelper.getMdmPrefs(context)
        val wasEnabled = prefs.getBoolean("kosher_launcher_enabled", false)
        return try {
            prefs.edit().putBoolean("kosher_launcher_enabled", enabled).apply()
            
            val filter = android.content.IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            val component = kosherLauncherComponent()
            
            if (enabled) {
                // Habilitar componente ANTES de fijar HOME preferido (manifest enabled="false").
                val componentJustEnabled = setKosherLauncherComponentEnabled(true)
                if (componentJustEnabled) {
                    prefs.edit().remove(KEY_HOME_PPA_TS).apply()
                }
                // Registrar launcher como preferido persistente (Device Owner)
                if (openImmediately) {
                    // Pedido explícito (panel, app, perfil): se reafirma siempre, como antes.
                    dpm.addPersistentPreferredActivity(adminComponent, filter, component)
                    // En Android ≤ 13 esto pudo sumar un duplicado: la próxima re-aplicación
                    // consolida (borra todas las propias y deja una).
                    prefs.edit().remove(KEY_HOME_PPA_TS).apply()
                } else {
                    // Re-aplicación (Watchdog de 15 min, arranque): solo si hace falta.
                    // En Android ≤ 13 cada llamada AGREGABA una entrada duplicada que el
                    // sistema no borra nunca. Ver reafirmarHomeSiHaceFalta().
                    reafirmarHomeSiHaceFalta(filter, component)
                }

                // Aplicar fondo de pantalla y pantalla de bloqueo estilo MP3 oscuro
                applyKosherMp3Wallpaper()

                // Iniciar servicio de la marca de agua
                if (android.provider.Settings.canDrawOverlays(context)) {
                    try {
                        val intent = Intent(context, com.ejemplo.locksuite.service.WatermarkService::class.java)
                        com.ejemplo.locksuite.util.ManagedServiceStarter.start(context, intent)
                    } catch (e: Exception) {
                        android.util.Log.w("PolicyManager", "No se pudo iniciar WatermarkService en segundo plano: ${e.message}")
                    }
                }

                // Solo abrir la pantalla inmediatamente cuando viene de FCM/UI, no desde el Watchdog
                if (openImmediately) {
                    val launchIntent = Intent(context, com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    }
                    context.startActivity(launchIntent)
                }
            } else {
                // Limpiar launcher preferido y deshabilitar componente
                try {
                    dpm.clearPackagePersistentPreferredActivities(adminComponent, context.packageName)
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "No se pudo limpiar preferred HOME: ${e.message}")
                }
                setKosherLauncherComponentEnabled(false)
                prefs.edit()
                    .remove("kosher_wallpaper_applied")
                    .remove(KEY_HOME_PPA_TS)
                    .putBoolean(com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity.PREF_LAUNCHER_IN_FRONT, false)
                    .apply()

                // Detener servicio de la marca de agua solo si la marca de agua configurable está apagada
                try {
                    if (WatermarkConfig.isEnabled(context)) {
                        com.ejemplo.locksuite.service.WatermarkService.refresh(context)
                    } else {
                        val intent = Intent(context, com.ejemplo.locksuite.service.WatermarkService::class.java)
                        context.stopService(intent)
                    }
                } catch (_: Exception) {}

                // Solo redirigir al launcher nativo cuando viene de FCM/UI y antes estaba activo
                if (openImmediately && wasEnabled) openFactoryHome()
            }
            true
        } catch (e: Exception) {
            if (enabled && !wasEnabled) {
                try {
                    prefs.edit().putBoolean("kosher_launcher_enabled", false).apply()
                } catch (_: Exception) {}
                setKosherLauncherComponentEnabled(false)
            }
            e.printStackTrace()
            false
        }
    }

    internal fun isLockTaskModeActive(): Boolean = try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        am != null && am.lockTaskModeState != android.app.ActivityManager.LOCK_TASK_MODE_NONE
    } catch (_: Exception) {
        false
    }

    /**
     * Tras `ACTION_MY_PACKAGE_REPLACED`, Android mata el proceso de LockSuite y destruye
     * `KosherLauncherActivity`, dejando el foco en el launcher de fábrica o vacío y (en
     * varias versiones) soltando el modo kiosco. Reafirma componente/HOME/kiosco y reabre
     * `KosherLauncherActivity` solo si estaba adelante o si el kiosco perdió el anclaje.
     */
    fun restoreKosherLauncherAfterUpdateIfNeeded() {
        try {
            val prefs = PrefsHelper.getMdmPrefs(context)
            val launcherActivo = isKosherLauncherEnabled()
            val suspendido = isLockSuiteSuspended()
            val purgado = prefs.getBoolean("locksuite_purged", false)
            if (!launcherActivo || suspendido || purgado) return

            val component = kosherLauncherComponent()
            val filter = android.content.IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            val justEnabled = setKosherLauncherComponentEnabled(true)
            if (justEnabled) {
                prefs.edit().remove(KEY_HOME_PPA_TS).apply()
            }
            reafirmarHomeSiHaceFalta(filter, component)

            val kiosco = isKioskLockTaskEnabled()
            applyKioskLockTask(kiosco)

            val ancladoAhora = isLockTaskModeActive()
            val yaEnFrente = com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity.isCurrentlyInFront()
            val estabaAdelante = prefs.getBoolean(
                com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity.PREF_LAUNCHER_IN_FRONT,
                false
            )
            if (PolicyReconciler.debeReabrirLauncherTrasActualizar(
                    launcherActivo = launcherActivo,
                    suspendido = suspendido,
                    purgado = purgado,
                    estabaAdelante = estabaAdelante,
                    kioscoActivo = kiosco,
                    ancladoAhora = ancladoAhora,
                    yaEnFrente = yaEnFrente
                )
            ) {
                // Con LockTask ya en LOCKED, usar ACTION_MAIN+CATEGORY_HOME con componente explícito
                // y NEW_TASK también trae KosherLauncherActivity arriba en Android 11+.
                val launchIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    setComponent(component)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(launchIntent)
                com.ejemplo.locksuite.diag.DiagLog.i(
                    "launcher",
                    "Launcher kosher reabierto tras actualización (estabaAdelante=$estabaAdelante, kiosco=$kiosco, anclado=$ancladoAhora)"
                )
            } else if (yaEnFrente && kiosco && !ancladoAhora) {
                com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity.pinIfInFront()
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "No se pudo restaurar el launcher kosher tras actualización: ${e.message}")
            com.ejemplo.locksuite.diag.DiagLog.w("launcher", "Error restaurando launcher tras actualización: ${e.message}")
        }
    }

    /** Abre la pantalla de inicio del celular. `false` si no se pudo o si no hay otra que la de LockSuite. */
    internal fun openFactoryHome(): Boolean {
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.resolveActivity(
                    homeIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            val targetPkg = resolved?.activityInfo?.packageName
            if (targetPkg == null || targetPkg == context.packageName) return false
            context.startActivity(homeIntent)
            true
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "No se pudo abrir la pantalla de inicio de fábrica: ${e.message}")
            false
        }
    }

    /**
     * Fija el launcher kosher como pantalla de inicio SOLO si hace falta, y sin duplicados.
     *
     * ⚠️ 27/9/2026 — EL DUPLICADO QUE SE ACUMULABA PARA SIEMPRE (Android ≤ 13).
     *
     * `reapplyAllRestrictions()` llamaba a `addPersistentPreferredActivity` en cada vuelta
     * del Watchdog (cada 15 min) y en cada arranque. En Android 13 y anteriores el sistema NO
     * deduplica esa lista: `IntentResolver.addFilter()` hace `mFilters.add(f)` sobre un
     * `ArraySet`, y ni `PersistentPreferredActivity` ni `IntentFilter` redefinen `equals`, así
     * que cada llamada suma una entrada NUEVA (verificado en el código de AOSP de Android 11
     * y 13). Se guardan en `/data/system/users/0/package-restrictions.xml` y se vuelven a
     * leer al arrancar: unas 96 por día, sin techo. Ese archivo se reescribe entero en cada
     * cambio de estado de cualquier app (suspender, ocultar, instalar), y cada vez que se
     * aprieta Inicio el sistema recorre la lista. En Android 14+ el motor de políticas ya
     * deduplica, pero igual reescribía su propio archivo en cada llamada.
     *
     * Ahora se CONSOLIDA —se borran todas las entradas propias, con lo que se van también
     * los duplicados acumulados por versiones anteriores, y se pone UNA— en estos casos:
     *  1. La primera vez con esta versión, y cada vez que LockSuite puso o sacó la entrada
     *     por su cuenta (encender o apagar el launcher, suspender).
     *  2. Si "Inicio" dejó de abrir nuestro launcher. Es la misma auto-reparación de antes,
     *     que ahora mira el resultado en vez de escribir a ciegas.
     *  3. Una vez por día igual (`HOME_PPA_VIGENCIA_MS`). No hay forma pública de leer las
     *     entradas persistentes: si una se perdiera por fuera de LockSuite pero "Inicio"
     *     siguiera abriendo el nuestro por una preferencia común del usuario, el punto 2 no
     *     lo vería. Con esto ese hueco dura como mucho un día, y en Android ≤ 13 no se
     *     acumula nada (se borra antes de poner).
     * Resultado: de ~96 escrituras por día a 2, sin duplicados.
     *
     * Es la única entrada persistente que LockSuite pone (se verificó con grep): borrar
     * "todas las propias" no toca nada más.
     */
    private fun reafirmarHomeSiHaceFalta(filter: android.content.IntentFilter, component: ComponentName) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val ahora = System.currentTimeMillis()
        val consolidada = PolicyReconciler.consolidacionVigente(
            prefs.getLong(KEY_HOME_PPA_TS, 0L), ahora, HOME_PPA_VIGENCIA_MS
        )
        if (PolicyReconciler.homeAlDia(consolidada, consolidada && homeResuelveA(component))) return
        try {
            dpm.clearPackagePersistentPreferredActivities(adminComponent, context.packageName)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        dpm.addPersistentPreferredActivity(adminComponent, filter, component)
        prefs.edit().putLong(KEY_HOME_PPA_TS, ahora).apply()
        android.util.Log.i("PolicyManager", "Launcher kosher fijado como inicio (una sola entrada).")
    }

    /** ¿"Inicio" abre hoy este componente? Ante cualquier error, `false` (o sea, se reafirma). */
    private fun homeResuelveA(component: ComponentName): Boolean = try {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.resolveActivity(
                home,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
        }
        val ai = info?.activityInfo
        ai != null && ai.packageName == component.packageName && ai.name == component.className
    } catch (e: Exception) {
        false
    }

    /**
     * Aparte del hilo que llama (30/12/2026, B.173): `setBitmap` no vuelve hasta que Android termina de poner
     * el fondo —hasta 30 segundos—, y el interruptor del panel llama desde el hilo que dibuja la pantalla.
     */
    private fun applyKosherMp3Wallpaper() {
        if (PrefsHelper.getMdmPrefs(context).getBoolean("kosher_wallpaper_applied", false)) return
        Thread({ setKosherMp3Wallpaper() }, "LockSuiteWallpaper").start()
    }

    private fun setKosherMp3Wallpaper() {
        var bitmap: android.graphics.Bitmap? = null
        try {
            val wallpaperManager = android.app.WallpaperManager.getInstance(context)
            val bmp = android.graphics.Bitmap.createBitmap(1080, 1920, android.graphics.Bitmap.Config.ARGB_8888)
            bitmap = bmp
            val canvas = android.graphics.Canvas(bmp)
            val paint = android.graphics.Paint()
            
            // Degradado elegante: Gris azulado oscuro a Negro pizarra
            val shader = android.graphics.LinearGradient(
                0f, 0f, 0f, 1920f,
                android.graphics.Color.parseColor("#151821"),
                android.graphics.Color.parseColor("#090A0F"),
                android.graphics.Shader.TileMode.CLAMP
            )
            paint.shader = shader
            canvas.drawRect(0f, 0f, 1080f, 1920f, paint)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                wallpaperManager.setBitmap(bmp, null, true, PolicyReconciler.fondosDeSuPantalla(Build.VERSION.SDK_INT))
            } else {
                wallpaperManager.setBitmap(bmp)
            }
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("kosher_wallpaper_applied", true).apply()
        } catch (e: Throwable) {   // también si no alcanza la memoria: es un adorno
            android.util.Log.w("PolicyManager", "Error aplicando fondo de pantalla MP3", e)
        } finally {
            try { bitmap?.recycle() } catch (_: Exception) {}
        }
    }


    fun isKosherLauncherEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("kosher_launcher_enabled", false)
    }


    fun setKeyguardDisabled(disabled: Boolean): Boolean {
        if (deferIfSuspended("keyguard_disabled", disabled)) return true
        return try {
            dpm.setKeyguardDisabled(adminComponent, disabled)
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("keyguard_disabled", disabled).apply()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isKeyguardDisabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("keyguard_disabled", false)
    }

    fun setAdjustVolumeBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_ADJUST_VOLUME, block)

    fun setAppsControlBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_APPS_CONTROL, block)

    // ─────────────────────────────────────────────
    // CONECTIVIDAD
    // ─────────────────────────────────────────────

    fun setBluetoothBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_BLUETOOTH, block)

    fun setBluetoothSharingBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_BLUETOOTH_SHARING, block)

    fun setExternalMediaBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA, block)

    fun setTetheringBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_CONFIG_TETHERING, block)

    /**
     * BLOQUEAR CAMBIO DE IDIOMA  (18/8/2026)
     *
     * Es la respuesta directa a un hallazgo del dueño que vale más que cualquier
     * ajuste fino del filtro visual: **"si el usuario cambia el idioma a uno raro se
     * evade todo, porque ya lee distinto la pantalla"**. Tiene razón, y aplica a TODA
     * la Capa 3 que compara texto: ofertas de Mercado Pago, pestañas de WhatsApp, el
     * menú de Accesibilidad de Ajustes, la anti-evasión de Ajustes. Cambiar el idioma
     * a uno que no está en las listas las deja mudas de golpe, sin tocar nada más.
     *
     * `DISALLOW_CONFIG_LOCALE` es una restricción real de Android (API 21+) que un
     * Device Owner puede imponer: el usuario no puede cambiar el idioma del sistema.
     * Es una línea de código y cierra la puerta de par en par, así que es de lejos la
     * defensa más barata de toda la lista.
     *
     * Dos cosas que hay que decir igual:
     *
     *  • **No cubre el idioma POR APP de Android 13+.** Desde Android 13 se puede
     *    ponerle a una sola app un idioma distinto (Ajustes → Apps → X → Idioma), y eso
     *    no pasa por `DISALLOW_CONFIG_LOCALE`. Contra eso, lo que sirve es no depender
     *    de texto: los bloqueos de Estados y Canales de WhatsApp van por nombre de
     *    ACTIVIDAD, y la detección del menú de Accesibilidad se reescribió el 18/8 para
     *    ir por componente resuelto y por título pedido a los recursos de la propia app
     *    de Ajustes. Los que siguen dependiendo de texto son Mercado Pago y la
     *    anti-evasión de Ajustes.
     *  • **Tiene un costo de usabilidad real:** si el equipo se entrega en el idioma
     *    equivocado, el usuario final ya no lo puede corregir solo. Por eso es un
     *    interruptor y no algo forzado.
     */
    fun setLocaleChangeBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_CONFIG_LOCALE, block)

    fun isLocaleChangeBlocked(): Boolean =
        isRestrictionEnabled(UserManager.DISALLOW_CONFIG_LOCALE)

    // ─────────────────────────────────────────────
    // RESTRICCIONES DEL REGISTRO DECLARATIVO  (2/9/2026)
    //
    // Ver `mdm/PolicySpec.kt` para el porqué. Estas tres funciones son TODO lo que hace
    // falta del lado de PolicyManager para cualquier restricción nueva que se agregue a
    // esa lista: no hay un setter por restricción.
    // ─────────────────────────────────────────────

    /**
     * Restricciones que LockSuite cree tener aplicadas pero que el sistema NO tiene puestas.
     *
     * ─────────────────────────────────────────────────────────────────────────────
     * POR QUÉ ESTO EXISTE (patrón copiado de A Bloq, 2/9/2026)
     * ─────────────────────────────────────────────────────────────────────────────
     *
     * `isRestrictionEnabled()` lee `SharedPreferences`: devuelve **lo que LockSuite quiso
     * aplicar**, no lo que el equipo tiene. A Bloq, en cambio, resuelve el equivalente
     * (`isPolicyActive()`) consultando `dpm.getUserRestrictions(admin)`, que es **lo que el
     * sistema tiene puesto de verdad**.
     *
     * La diferencia importa porque `addUserRestriction()` puede no surtir efecto sin fallar:
     * un fabricante que la ignora, un Binder que falló en el momento justo, una restricción
     * que esta versión de Android no conoce (las acepta y las descarta en silencio), o Knox
     * pisando la política. En todos esos casos, hasta ahora, **el panel mostraba el
     * interruptor encendido sobre un equipo desprotegido** y no había forma de enterarse.
     *
     * Es el mismo tipo de defecto que ya costó caro en este proyecto: B.15 punto 3
     * ("se recordaba 'ya lo apliqué' en una variable en memoria" — y eso era, textual, el
     * vaivén de "se suspenden y vuelven a aparecer"). La lección de aquella vez fue
     * **comparar y corregir en vez de ordenar**. Esto es lo mismo, para las restricciones
     * del DPM.
     *
     * Solo REPORTA, no corrige: corregir es trabajo de `reapplyAllRestrictions()`, que ya
     * corre al arrancar y cada 15 minutos. Lo que faltaba era **verlo**.
     */
    fun divergentRestrictions(): List<String> {
        return try {
            val reales = dpm.getUserRestrictions(adminComponent)
            val candidatas = PolicySpec.EXTRA_RESTRICTIONS
                .filter { it.supportedHere }
                .map { it.restriction } + listOf(
                UserManager.DISALLOW_FACTORY_RESET,
                UserManager.DISALLOW_INSTALL_APPS,
                UserManager.DISALLOW_UNINSTALL_APPS,
                UserManager.DISALLOW_DEBUGGING_FEATURES,
                UserManager.DISALLOW_USER_SWITCH,
                UserManager.DISALLOW_SAFE_BOOT,
                UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
                UserManager.DISALLOW_CONFIG_WIFI,
                UserManager.DISALLOW_CONFIG_VPN,
                UserManager.DISALLOW_BLUETOOTH,
                UserManager.DISALLOW_CONFIG_TETHERING,
                UserManager.DISALLOW_CONFIG_LOCALE,
                UserManager.DISALLOW_APPS_CONTROL,
                UserManager.DISALLOW_MODIFY_ACCOUNTS
            ) + PROFILE_CREATION_RESTRICTIONS
            val tempInstallActive = TempInstallWindowManager.isActive(context)
            val openModeOrProgrammatic = isPlayStoreOpenNoImagesEffective() ||
                PrefsHelper.getMdmPrefs(context).getBoolean("install_blocked_programmatic", false) ||
                com.ejemplo.locksuite.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)
            val userSwitchBlocked = isUserSwitchBlocked()
            candidatas.distinct().filter { r ->
                if (tempInstallActive &&
                    (r == UserManager.DISALLOW_INSTALL_APPS || r == UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
                ) {
                    return@filter false
                }
                if (r == UserManager.DISALLOW_INSTALL_APPS && openModeOrProgrammatic) {
                    return@filter false
                }
                if (r == UserManager.DISALLOW_DEBUGGING_FEATURES && isTemporaryDebuggingUnlockActive()) {
                    return@filter false
                }
                if (r == UserManager.DISALLOW_UNINSTALL_APPS && AppController.isUninstallInFlight(context)) {
                    return@filter false
                }
                val pedida = if (r in PROFILE_CREATION_RESTRICTIONS) userSwitchBlocked else isRestrictionEnabled(r)
                // Solo interesa el caso peligroso: la pedimos y NO está puesta.
                // Al revés (puesta sin pedirla) puede ser política de otro origen y no es
                // un agujero de seguridad.
                pedida && !reales.getBoolean(r, false)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    /** Aplica o quita una restricción del registro. Respeta la suspensión igual que el resto. */
    fun setExtraRestriction(spec: ExtraRestriction, block: Boolean): Boolean =
        setRestriction(spec.restriction, block)

    fun isExtraRestrictionEnabled(spec: ExtraRestriction): Boolean =
        isRestrictionEnabled(spec.restriction)

    /**
     * Estado de todas las restricciones del registro, listo para reportar al panel.
     *
     * Devuelve dos campos por restricción: si está pedida, y si este equipo la soporta.
     * Lo segundo importa porque Android **acepta y descarta en silencio** una restricción
     * que su versión no conoce — el mismo problema que ya estaba documentado para las
     * reglas DNS por app, donde el panel mostraba el interruptor encendido en equipos
     * donde la regla no regía. Reportarlo evita esa mentira.
     */
    fun extraRestrictionsStatus(): Map<String, Any> {
        val out = mutableMapOf<String, Any>()
        for (spec in PolicySpec.EXTRA_RESTRICTIONS) {
            out[spec.reportField] = isExtraRestrictionEnabled(spec)
            out["${spec.reportField}Supported"] = spec.supportedHere
        }
        return out
    }

    fun disablePrivateDns() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                // 27/9/2026 (batería): leer antes de escribir. El Watchdog llama a esto cada
                // 60 s mientras no esté puesta la restricción de DNS privado, y cada llamada
                // era una transacción con el DevicePolicyManager (que además registra el
                // evento en estadísticas) y otra con el proveedor de Ajustes, para escribir
                // el mismo "off" de siempre. La lectura sale de la caché local de Ajustes
                // (se invalida sola cuando el valor cambia), así que en el caso normal no
                // cuesta ninguna llamada al sistema. `private_dns_mode` es legible por apps
                // (@Readable en AOSP). Si la lectura falla, se escribe igual que antes.
                val actual = try {
                    android.provider.Settings.Global.getString(context.contentResolver, "private_dns_mode")
                } catch (e: Exception) {
                    null
                }
                if (PolicyReconciler.dnsPrivadoYaApagado(actual)) return
                try {
                    dpm.setGlobalSetting(adminComponent, "private_dns_mode", "off")
                } catch (e: SecurityException) {
                    // Android 9 no deja que el Device Owner toque este ajuste (recién lo permite Android 10):
                    // ahí se escribe directo, con el WRITE_SECURE_SETTINGS que da el instalador (B.173).
                    android.provider.Settings.Global.putString(context.contentResolver, "private_dns_mode", "off")
                }
                android.util.Log.i("PolicyManager", "DNS Privado desactivado a nivel global (PRIVATE_DNS_MODE=off)")
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "No se pudo desactivar DNS Privado: ${e.message}")
        }
    }

    fun setVpnConfigBlocked(block: Boolean): Boolean {
        if (deferIfSuspended(UserManager.DISALLOW_CONFIG_VPN, block)) return true
        return try {
            if (block) {
                // Forzar a LockSuite como la VPN permanente (Always-on), con lockdown
                // DESACTIVADO a proposito. NO cambiar esto a true sin reescribir
                // KosherVpnService primero -- ver el porque abajo.
                //
                // Historial: se probo lockdown=true el 2026-07-27 para que una caida de la
                // VPN fallara cerrado (sin internet) en vez de dejar pasar trafico sin
                // filtro. Se revirtio ESE MISMO DIA tras confirmarse en un dispositivo real
                // que rompia TODO el internet general de forma permanente -- no solo durante
                // caidas puntuales de la VPN, sino todo el tiempo mientras lockdown estuviera
                // activo, incluso con el servicio de VPN sano y funcionando.
                //
                // Motivo tecnico: KosherVpnService es un tunel dividido (split-tunnel) que
                // SOLO agrega rutas para DNS -- ver los addRoute() en
                // KosherVpnService.startVpn() (el DNS virtual 10.0.0.1/fd00::1 y un puñado
                // de resolutores publicos conocidos). Nunca agrega una ruta general
                // (0.0.0.0/0), y runFilterLoop() descarta cualquier paquete que no sea
                // UDP/puerto 53. Con lockdown=true, Android exige que TODO el trafico de las
                // apps salga por la interfaz de la VPN -- pero esta VPN no sabe que hacer con
                // trafico que no sea DNS (navegacion, WhatsApp, imagenes, etc.), asi que ese
                // trafico general queda sin destino posible y se pierde. Ya habia pasado antes
                // (ver walkthrough.md v0.4.3) y volvio a pasar igual al reintentarlo ahora.
                //
                // Para que lockdown=true sea seguro haria falta reescribir KosherVpnService
                // como un tunel completo que reenvie TODO el trafico TCP/UDP (no solo DNS) --
                // agregar solo la ruta 0.0.0.0/0 sin ese reenvio real detras vuelve a romper
                // todo. Es un cambio de arquitectura mayor, con costo real de bateria/CPU (ver
                // informe de auditoria SS3.1) -- no algo para activar sin ese trabajo hecho y
                // probado en un dispositivo real primero.
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        dpm.setAlwaysOnVpnPackage(adminComponent, context.packageName, false)
                        disablePrivateDns()
                        android.util.Log.i("PolicyManager", "Always-on VPN activa (lockdown=false) sobre ${context.packageName}")
                    }
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "No se pudo configurar Always-on VPN: ${e.message}")
                }
                PrefsHelper.getMdmPrefs(context).edit()
                    .remove(KEY_VPN_TEMP_UNLOCK_UNTIL)
                    .remove(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED)
                    .remove(KEY_VPN_TEMP_UNLOCK_BOOT_COUNT)
                    .remove(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED)
                    .apply()
                setRestriction(UserManager.DISALLOW_CONFIG_VPN, true)
                com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
            } else {
                PrefsHelper.getMdmPrefs(context).edit()
                    .remove(KEY_VPN_TEMP_UNLOCK_UNTIL)
                    .remove(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED)
                    .remove(KEY_VPN_TEMP_UNLOCK_BOOT_COUNT)
                    .remove(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED)
                    .apply()
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        dpm.setAlwaysOnVpnPackage(adminComponent, null, false)
                        android.util.Log.i("PolicyManager", "Always-on VPN desactivada.")
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                setRestriction(UserManager.DISALLOW_CONFIG_VPN, false)
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    enum class VpnConfigureOutcome {
        STARTED_DIRECTLY,
        CONSENT_LAUNCHED,
        FAILED
    }

    private fun startKosherVpnService() {
        val startIntent = Intent(context, com.ejemplo.locksuite.service.KosherVpnService::class.java)
        com.ejemplo.locksuite.util.ManagedServiceStarter.start(context, startIntent)
    }

    private fun isVpnConfigCurrentlyRestricted(): Boolean {
        if (isRestrictionEnabled(UserManager.DISALLOW_CONFIG_VPN)) return true
        val byAdmin = try {
            dpm.getUserRestrictions(adminComponent).getBoolean(UserManager.DISALLOW_CONFIG_VPN, false)
        } catch (_: Exception) {
            false
        }
        if (byAdmin) return true
        return try {
            (context.getSystemService(Context.USER_SERVICE) as UserManager)
                .hasUserRestriction(UserManager.DISALLOW_CONFIG_VPN)
        } catch (_: Exception) {
            false
        }
    }

    private fun isTemporaryVpnUnlockActive(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return isTempVpnUnlockActive(
            untilElapsed = prefs.getLong(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED, 0L),
            savedBootCount = prefs.getInt(KEY_VPN_TEMP_UNLOCK_BOOT_COUNT, -1),
            nowElapsed = android.os.SystemClock.elapsedRealtime(),
            currentBootCount = currentBootCount(),
            legacyUntilWall = prefs.getLong(KEY_VPN_TEMP_UNLOCK_UNTIL, 0L),
            nowWall = System.currentTimeMillis()
        )
    }

    /** Indica si la ventana temporal para conceder permisos vía ADB inalámbrico sigue activa. */
    fun isTemporaryDebuggingUnlockActive(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return isTempVpnUnlockActive(
            untilElapsed = prefs.getLong(KEY_ADB_TEMP_UNLOCK_UNTIL_ELAPSED, 0L),
            savedBootCount = prefs.getInt(KEY_ADB_TEMP_UNLOCK_BOOT_COUNT, -1),
            nowElapsed = android.os.SystemClock.elapsedRealtime(),
            currentBootCount = currentBootCount(),
            legacyUntilWall = 0L,
            nowWall = 0L,
            maxWindowMs = ADB_TEMP_UNLOCK_WINDOW_MS
        )
    }

    /**
     * Levanta temporalmente `DISALLOW_DEBUGGING_FEATURES` durante 5 minutos (alineado con el
     * timeout de `AdbPairingNotificationService`) para permitir que equipos enrolados por QR
     * otorguen permisos privilegiados (`WRITE_SECURE_SETTINGS`, `ACTIVATE_VPN`) por ADB
     * inalámbrico sin PC. `reapplyAllRestrictions()` restaura el bloqueo automáticamente al vencer
     * el plazo o reiniciar.
     */
    fun beginTemporaryDebuggingUnlock(): Boolean {
        if (!dpm.isDeviceOwnerApp(context.packageName)) return false
        val prefs = PrefsHelper.getMdmPrefs(context)
        val wasBlocked = prefs.getBoolean(KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED, false) ||
            isRestrictionEnabled(UserManager.DISALLOW_DEBUGGING_FEATURES) ||
            try {
                dpm.getUserRestrictions(adminComponent).getBoolean(UserManager.DISALLOW_DEBUGGING_FEATURES, false)
            } catch (_: Exception) {
                false
            }
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        prefs.edit()
            .putLong(KEY_ADB_TEMP_UNLOCK_UNTIL_ELAPSED, nowElapsed + ADB_TEMP_UNLOCK_WINDOW_MS)
            .putInt(KEY_ADB_TEMP_UNLOCK_BOOT_COUNT, currentBootCount())
            .putBoolean(KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED, wasBlocked)
            .apply()
        return try {
            dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_DEBUGGING_FEATURES)
            true
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "No se pudo abrir temporalmente DISALLOW_DEBUGGING_FEATURES: ${e.message}")
            false
        }
    }

    /** Restaura `DISALLOW_DEBUGGING_FEATURES` si estaba activo antes de la ventana ADB inalámbrica. */
    fun finishTemporaryDebuggingUnlock() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val shouldBlock = prefs.getBoolean(KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED, false) ||
            isRestrictionEnabled(UserManager.DISALLOW_DEBUGGING_FEATURES)
        prefs.edit()
            .remove(KEY_ADB_TEMP_UNLOCK_UNTIL_ELAPSED)
            .remove(KEY_ADB_TEMP_UNLOCK_BOOT_COUNT)
            .remove(KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED)
            .apply()
        if (shouldBlock && dpm.isDeviceOwnerApp(context.packageName)) {
            setRestriction(UserManager.DISALLOW_DEBUGGING_FEATURES, true)
        }
    }

    /** Reaplica el bloqueo al volver al Dashboard si quedó una ventana temporal pendiente sin servicio activo. */
    fun restoreTemporaryDebuggingUnlockIfPending() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val hasPending = prefs.contains(KEY_ADB_TEMP_UNLOCK_UNTIL_ELAPSED) ||
            prefs.getBoolean(KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED, false)
        if (hasPending) {
            finishTemporaryDebuggingUnlock()
        }
    }

    private fun tryPrepareVpnSilentlyAsDeviceOwner() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                dpm.isDeviceOwnerApp(context.packageName)
            ) {
                dpm.setAlwaysOnVpnPackage(adminComponent, context.packageName, false)
                disablePrivateDns()
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "No se pudo pre-autorizar VPN silenciosa: ${e.message}")
        }
    }

    /**
     * Configura y arranca la VPN de LockSuite desde la app aunque `DISALLOW_CONFIG_VPN` ya esté
     * activa:
     *  1. Si está bloqueada, abre temporalmente la restricción sin borrar la preferencia guardada.
     *  2. Intenta autorizar silenciosamente vía Device Owner (`setAlwaysOnVpnPackage`).
     *  3. Si el sistema aún requiere confirmación (`VpnService.prepare != null`), abre el diálogo
     *     con timeout de seguridad y restaura `DISALLOW_CONFIG_VPN` al volver (`finishTemporaryVpnUnlock`
     *     o `restoreTemporaryVpnUnlockIfPending`).
     */
    fun configureAndStartVpn(
        activity: android.app.Activity?,
        requestCode: Int,
        lockAfterOnSuccess: Boolean = false
    ): VpnConfigureOutcome {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val wasBlocked = isVpnConfigCurrentlyRestricted()
        val isDo = try { dpm.isDeviceOwnerApp(context.packageName) } catch (_: Exception) { false }
        return try {
            if (wasBlocked && isDo) {
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                prefs.edit()
                    .remove(KEY_VPN_TEMP_UNLOCK_UNTIL)
                    .putLong(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED, nowElapsed + VPN_TEMP_UNLOCK_WINDOW_MS)
                    .putInt(KEY_VPN_TEMP_UNLOCK_BOOT_COUNT, currentBootCount())
                    .putBoolean(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED, true)
                    .commit()
                try {
                    dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_CONFIG_VPN)
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "No se pudo abrir temporalmente DISALLOW_CONFIG_VPN: ${e.message}")
                }
            }

            if (isDo) {
                tryPrepareVpnSilentlyAsDeviceOwner()
            }

            val prepareIntent = VpnService.prepare(context)
            if (prepareIntent == null) {
                startKosherVpnService()
                finishTemporaryVpnUnlock(
                    granted = true,
                    lockAfterOnSuccess = wasBlocked || lockAfterOnSuccess
                )
                VpnConfigureOutcome.STARTED_DIRECTLY
            } else if (activity != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    { restoreTemporaryVpnUnlockIfPending() },
                    VPN_TEMP_UNLOCK_WINDOW_MS
                )
                com.ejemplo.locksuite.ui.dashboard.DashboardActivity.isLaunchingInternalFlow = true
                activity.startActivityForResult(prepareIntent, requestCode)
                VpnConfigureOutcome.CONSENT_LAUNCHED
            } else {
                restoreTemporaryVpnUnlockIfPending()
                VpnConfigureOutcome.FAILED
            }
        } catch (e: Exception) {
            com.ejemplo.locksuite.ui.dashboard.DashboardActivity.isLaunchingInternalFlow = false
            restoreTemporaryVpnUnlockIfPending()
            e.printStackTrace()
            VpnConfigureOutcome.FAILED
        }
    }

    fun finishTemporaryVpnUnlock(granted: Boolean, lockAfterOnSuccess: Boolean = true) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val wasBlocked = prefs.getBoolean(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED, false) ||
            isRestrictionEnabled(UserManager.DISALLOW_CONFIG_VPN)
        prefs.edit()
            .remove(KEY_VPN_TEMP_UNLOCK_UNTIL)
            .remove(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED)
            .remove(KEY_VPN_TEMP_UNLOCK_BOOT_COUNT)
            .remove(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED)
            .commit()

        if (granted) {
            try {
                startKosherVpnService()
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "Error iniciando KosherVpnService: ${e.message}")
            }
            if (wasBlocked || lockAfterOnSuccess) {
                setVpnConfigBlocked(true)
            }
        } else if (wasBlocked && !isLockSuiteSuspended()) {
            setRestriction(UserManager.DISALLOW_CONFIG_VPN, true)
            tryPrepareVpnSilentlyAsDeviceOwner()
        }
    }

    fun restoreTemporaryVpnUnlockIfPending() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val hasPending = prefs.contains(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED) ||
            prefs.contains(KEY_VPN_TEMP_UNLOCK_UNTIL) ||
            prefs.getBoolean(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED, false)
        if (!hasPending) return
        val shouldBlock = prefs.getBoolean(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED, false) ||
            isRestrictionEnabled(UserManager.DISALLOW_CONFIG_VPN)
        prefs.edit()
            .remove(KEY_VPN_TEMP_UNLOCK_UNTIL)
            .remove(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED)
            .remove(KEY_VPN_TEMP_UNLOCK_BOOT_COUNT)
            .remove(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED)
            .commit()
        if (shouldBlock && !isLockSuiteSuspended()) {
            setRestriction(UserManager.DISALLOW_CONFIG_VPN, true)
            tryPrepareVpnSilentlyAsDeviceOwner()
        }
    }

    fun setAdBlockingEnabled(enabled: Boolean): Boolean {
        return try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("global_ad_blocking", enabled).apply()
            
            if (enabled) {
                disablePrivateDns()

                // Arrancar la VPN para que filtre las consultas DNS de anuncios
                try {
                    if (VpnService.prepare(context) != null) {
                        tryPrepareVpnSilentlyAsDeviceOwner()
                    }
                    val prepareIntent = VpnService.prepare(context)
                    if (prepareIntent == null) {
                        startKosherVpnService()
                        
                        // Si "Bloquear Ajustes de VPN" ya está activo, nos aseguramos de forzar Always-On
                        if (isRestrictionEnabled(UserManager.DISALLOW_CONFIG_VPN)) {
                            setVpnConfigBlocked(true)
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                com.ejemplo.locksuite.util.AdBlocker.reloadAsync(context)
                com.ejemplo.locksuite.util.HageziUpdater.syncAsync(context)
            } else {
                com.ejemplo.locksuite.util.AdBlocker.reloadAsync(context)
                // Si ninguna política activa requiere la VPN, apagarla por completo para ahorrar batería
                if (!com.ejemplo.locksuite.receiver.BootReceiver.shouldVpnBeRunning(context)) {
                    try {
                        context.stopService(Intent(context, com.ejemplo.locksuite.service.KosherVpnService::class.java))
                    } catch (_: Exception) {}
                }
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isAdBlockingEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("global_ad_blocking", false)
    }

    fun setGifsBlocked(enabled: Boolean): Boolean {
        return try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("block_gifs", enabled).apply()
            
            if (enabled) {
                // Arrancar la VPN para filtrar Tenor/GIFs
                try {
                    if (VpnService.prepare(context) != null) {
                        tryPrepareVpnSilentlyAsDeviceOwner()
                    }
                    val prepareIntent = VpnService.prepare(context)
                    if (prepareIntent == null) {
                        startKosherVpnService()
                        
                        // Si "Bloquear Ajustes de VPN" ya está activo, nos aseguramos de forzar Always-On
                        if (isRestrictionEnabled(UserManager.DISALLOW_CONFIG_VPN)) {
                            setVpnConfigBlocked(true)
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            } else {
                // Si ninguna política activa requiere la VPN, apagarla por completo para ahorrar batería
                if (!com.ejemplo.locksuite.receiver.BootReceiver.shouldVpnBeRunning(context)) {
                    try {
                        context.stopService(Intent(context, com.ejemplo.locksuite.service.KosherVpnService::class.java))
                    } catch (_: Exception) {}
                }
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isGifsBlocked(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("block_gifs", false)
    }

    /**
     * Bloqueo DNS de imágenes, miniaturas y panorámicas de Street View en Google Maps (B.159).
     * Encendido por defecto (`true`) en `PolicyManager` y en todos los perfiles automáticos.
     */
    fun isMapsImagesBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(KEY_MAPS_IMAGES_BLOCKED, MapsNoImagesPolicy.DEFAULT_ENABLED)

    fun isMapsImagesBlockedEffective(): Boolean =
        MapsNoImagesPolicy.isEffectivelyActive(
            switchEnabled = isMapsImagesBlocked(),
            lockSuiteSuspended = isLockSuiteSuspended(),
            isRomOffline = com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
        )

    fun setMapsImagesBlocked(enabled: Boolean): Boolean {
        if (deferIfSuspended(KEY_MAPS_IMAGES_BLOCKED, enabled)) return true
        return try {
            PrefsHelper.getMdmPrefs(context).edit()
                .putBoolean(KEY_MAPS_IMAGES_BLOCKED, enabled)
                .apply()
            com.ejemplo.locksuite.service.KosherVpnService.syncHotPolicyCacheNow()
            if (enabled) {
                try {
                    com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "ensureVpnRunning (mapsImagesBlocked) falló: ${e.message}")
                }
            } else {
                if (!com.ejemplo.locksuite.receiver.BootReceiver.shouldVpnBeRunning(context)) {
                    try {
                        context.stopService(Intent(context, com.ejemplo.locksuite.service.KosherVpnService::class.java))
                    } catch (_: Exception) {}
                }
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    // ─────────────────────────────────────────────
    // POLÍTICAS DE CHROME POR DEVICE OWNER (B.161)
    // ─────────────────────────────────────────────
    fun isChromePolicyEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(ChromePolicy.PREF_ENABLED, ChromePolicy.DEFAULT_ENABLED)

    fun setChromePolicyEnabled(enabled: Boolean): Boolean {
        if (deferIfSuspended(ChromePolicy.PREF_ENABLED, enabled)) return true
        return try {
            PrefsHelper.getMdmPrefs(context).edit()
                .putBoolean(ChromePolicy.PREF_ENABLED, enabled)
                .apply()
            syncChromeManagedRestrictions(force = true)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isChromeWhitelistOnlyEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(ChromePolicy.PREF_WHITELIST_ONLY, ChromePolicy.DEFAULT_WHITELIST_ONLY)

    fun setChromeWhitelistOnlyEnabled(enabled: Boolean): Boolean {
        if (deferIfSuspended(ChromePolicy.PREF_WHITELIST_ONLY, enabled)) return true
        return try {
            PrefsHelper.getMdmPrefs(context).edit()
                .putBoolean(ChromePolicy.PREF_WHITELIST_ONLY, enabled)
                .apply()
            syncChromeManagedRestrictions(force = true)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun syncChromeManagedRestrictions(force: Boolean = false) {
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (prefs.getBoolean("locksuite_purged", false) || isLockSuiteSuspended()) {
            clearChromeManagedRestrictions()
            return
        }
        val enabled = isChromePolicyEnabled()
        val whitelistOnly = isChromeWhitelistOnlyEnabled()
        val rules = try {
            com.ejemplo.locksuite.dns.DomainRuleManager(context).getAllRules()
        } catch (_: Exception) {
            emptyMap()
        }
        val blocked = ArrayList<String>()
        val forceBlocked = ArrayList<String>()
        val allowed = ArrayList<String>()
        val forceAllowed = ArrayList<String>()
        for ((domain, type) in rules) {
            when (type) {
                com.ejemplo.locksuite.dns.RuleType.BLOCK -> blocked.add(domain)
                com.ejemplo.locksuite.dns.RuleType.FORCE_BLOCK -> forceBlocked.add(domain)
                com.ejemplo.locksuite.dns.RuleType.ALLOW -> allowed.add(domain)
                com.ejemplo.locksuite.dns.RuleType.FORCE_ALLOW -> forceAllowed.add(domain)
            }
        }
        val wlAllowed = if (whitelistOnly) {
            try {
                WhitelistManager(context).allowedDomainsForChrome()
            } catch (_: Exception) {
                emptySet()
            }
        } else {
            emptySet()
        }

        val spec = ChromePolicy.buildPolicySpec(
            enabled = enabled,
            whitelistOnly = whitelistOnly,
            blockMercadoLibreClips = isMercadoLibreClipsBlocked(),
            blockedDomains = blocked,
            forceBlockedDomains = forceBlocked,
            allowedDomains = allowed,
            forceAllowedDomains = forceAllowed,
            whitelistAllowedDomains = wlAllowed
        )
        val fp = ChromePolicy.configFingerprint(spec)
        if (force || lastChromePolicyFingerprint != fp) {
            val bundle = Bundle()
            if (spec.active) {
                bundle.putBoolean(ChromePolicy.KEY_FORCE_SAFE_SEARCH, spec.forceGoogleSafeSearch)
                bundle.putInt(ChromePolicy.KEY_FORCE_YOUTUBE_RESTRICT, spec.forceYouTubeRestrict)
                bundle.putBoolean(ChromePolicy.KEY_DISABLE_SAFE_BROWSING_PROCEED, spec.disableSafeBrowsingProceedAnyway)
                bundle.putInt(ChromePolicy.KEY_SAFE_BROWSING_LEVEL, spec.safeBrowsingProtectionLevel)
                bundle.putInt(ChromePolicy.KEY_INCOGNITO_AVAILABILITY, spec.incognitoModeAvailability)
                bundle.putString(ChromePolicy.KEY_DNS_OVER_HTTPS_MODE, spec.dnsOverHttpsMode)
                if (spec.urlBlocklist.isNotEmpty()) {
                    bundle.putString(ChromePolicy.KEY_URL_BLOCKLIST, spec.urlBlocklistJson)
                }
                if (spec.urlAllowlist.isNotEmpty()) {
                    bundle.putString(ChromePolicy.KEY_URL_ALLOWLIST, spec.urlAllowlistJson)
                }
            }
            val pm = context.packageManager
            for (pkg in ChromePolicy.CHROME_PACKAGES) {
                val installed = try {
                    pm.getPackageInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
                    true
                } catch (_: Exception) {
                    false
                }
                if (!installed) continue
                try {
                    dpm.setApplicationRestrictions(adminComponent, pkg, bundle)
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "Chrome DO restrictions falló en $pkg: ${e.message}")
                }
            }
            lastChromePolicyFingerprint = fp
        }

        // Mantener cerrado Samsung Internet (no soporta políticas gestionadas de Chrome).
        val shouldSuspendSbrowser = ChromePolicy.shouldSuspendSamsungBrowser(
            chromePolicyEnabled = enabled,
            chromeWhitelistOnly = whitelistOnly,
            lockSuiteSuspended = isLockSuiteSuspended()
        )
        val sbrowserPkg = ChromePolicy.SAMSUNG_BROWSER_PACKAGE
        val sbrowserInstalled = try {
            context.packageManager.getPackageInfo(sbrowserPkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            true
        } catch (_: Exception) {
            false
        }
        if (sbrowserInstalled) {
            if (shouldSuspendSbrowser) {
                try {
                    val already = try {
                        AppController(context).isAppSuspended(sbrowserPkg)
                    } catch (_: Exception) {
                        false
                    }
                    if (!already) {
                        dpm.setPackagesSuspended(adminComponent, arrayOf(sbrowserPkg), true)
                    }
                    prefs.edit().putBoolean(ChromePolicy.PREF_SUSPENDED_SBROWSER_BY_CHROME_POLICY, true).apply()
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "No se pudo suspender Samsung Internet: ${e.message}")
                }
            } else if (prefs.getBoolean(ChromePolicy.PREF_SUSPENDED_SBROWSER_BY_CHROME_POLICY, false)) {
                prefs.edit().remove(ChromePolicy.PREF_SUSPENDED_SBROWSER_BY_CHROME_POLICY).apply()
                val keepSuspended = areBrowsersSuspended() || prefs.getBoolean("suspend_$sbrowserPkg", false)
                if (!keepSuspended) {
                    try {
                        dpm.setPackagesSuspended(adminComponent, arrayOf(sbrowserPkg), false)
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun clearChromeManagedRestrictions() {
        val empty = Bundle()
        for (pkg in ChromePolicy.CHROME_PACKAGES) {
            try {
                dpm.setApplicationRestrictions(adminComponent, pkg, empty)
            } catch (_: Exception) {}
        }
        lastChromePolicyFingerprint = null
        try {
            PrefsHelper.getMdmPrefs(context).edit()
                .remove(ChromePolicy.PREF_SUSPENDED_SBROWSER_BY_CHROME_POLICY)
                .apply()
        } catch (_: Exception) {}
    }

    // ─────────────────────────────────────────────
    // LISTAS HAGEZI AUTOACTUALIZABLES (B.162)
    // ─────────────────────────────────────────────
    fun isHageziDohBypassBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(HageziListsPolicy.PREF_DOH_BYPASS, HageziListsPolicy.DEFAULT_DOH_BYPASS)

    fun setHageziDohBypassBlocked(enabled: Boolean): Boolean =
        setHageziListPref(HageziListsPolicy.PREF_DOH_BYPASS, enabled)

    fun isHageziNsfwBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(HageziListsPolicy.PREF_NSFW, HageziListsPolicy.DEFAULT_NSFW)

    fun setHageziNsfwBlocked(enabled: Boolean): Boolean =
        setHageziListPref(HageziListsPolicy.PREF_NSFW, enabled)

    fun isHageziGamblingFakeBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(HageziListsPolicy.PREF_GAMBLING_FAKE, HageziListsPolicy.DEFAULT_GAMBLING_FAKE)

    fun setHageziGamblingFakeBlocked(enabled: Boolean): Boolean =
        setHageziListPref(HageziListsPolicy.PREF_GAMBLING_FAKE, enabled)

    private fun setHageziListPref(prefKey: String, enabled: Boolean): Boolean {
        if (deferIfSuspended(prefKey, enabled)) return true
        return try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean(prefKey, enabled).apply()
            if (enabled) {
                try {
                    com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
                } catch (_: Exception) {}
                com.ejemplo.locksuite.util.AdBlocker.reloadAsync(context)
                com.ejemplo.locksuite.util.HageziUpdater.syncAsync(context)
            } else {
                com.ejemplo.locksuite.util.AdBlocker.reloadAsync(context)
                if (!com.ejemplo.locksuite.receiver.BootReceiver.shouldVpnBeRunning(context)) {
                    try {
                        context.stopService(Intent(context, com.ejemplo.locksuite.service.KosherVpnService::class.java))
                    } catch (_: Exception) {}
                }
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    // ─────────────────────────────────────────────
    // ASISTENTE / GEMINI / CIRCLE TO SEARCH (B.163-A)
    // ─────────────────────────────────────────────
    fun isAssistantBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(AssistantBlockPolicy.PREF_KEY, AssistantBlockPolicy.DEFAULT_ENABLED)

    fun setAssistantBlocked(enabled: Boolean): Boolean {
        if (deferIfSuspended(AssistantBlockPolicy.PREF_KEY, enabled)) return true
        return try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean(AssistantBlockPolicy.PREF_KEY, enabled).apply()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    // ─────────────────────────────────────────────
    // WHATSAPP MEDIA: 2 SWITCHES (B.163-B)
    // ─────────────────────────────────────────────
    fun isWhatsAppMediaStrictBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(WhatsAppMediaPolicy.PREF_STRICT, WhatsAppMediaPolicy.DEFAULT_STRICT)

    fun setWhatsAppMediaStrictBlocked(enabled: Boolean): Boolean =
        setDnsTogglePref(WhatsAppMediaPolicy.PREF_STRICT, enabled)

    fun isWhatsAppMediaBalancedBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(WhatsAppMediaPolicy.PREF_BALANCED, WhatsAppMediaPolicy.DEFAULT_BALANCED)

    fun setWhatsAppMediaBalancedBlocked(enabled: Boolean): Boolean {
        val ok = setDnsTogglePref(WhatsAppMediaPolicy.PREF_BALANCED, enabled)
        try {
            WhatsAppMediaCleaner.sync(context)
        } catch (_: Throwable) {}
        return ok
    }

    // ─────────────────────────────────────────────
    // WHATSAPP — ENLACES DE GRUPOS (DNS) Y BLOQUEO DE VIDEO EXTERNO (STUB)
    // ─────────────────────────────────────────────
    fun isWhatsAppGroupLinksBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(
            WhatsAppGroupLinkPolicy.PREF_KEY,
            WhatsAppGroupLinkPolicy.DEFAULT_ENABLED
        )

    fun isWhatsAppGroupLinksBlockedEffective(): Boolean =
        WhatsAppGroupLinkPolicy.isEffectivelyActive(
            switchEnabled = isWhatsAppGroupLinksBlocked(),
            lockSuiteSuspended = isLockSuiteSuspended(),
            isRomOffline = com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
        )

    fun setWhatsAppGroupLinksBlocked(enabled: Boolean): Boolean =
        setDnsTogglePref(WhatsAppGroupLinkPolicy.PREF_KEY, enabled)

    fun isWhatsAppExternalVideoBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(
            WhatsAppMediaPolicy.PREF_EXTERNAL_VIDEO,
            WhatsAppMediaPolicy.DEFAULT_EXTERNAL_VIDEO
        )

    fun setWhatsAppExternalVideoBlocked(enabled: Boolean): Boolean {
        if (deferIfSuspended(WhatsAppMediaPolicy.PREF_EXTERNAL_VIDEO, enabled)) return true
        return try {
            PrefsHelper.getMdmPrefs(context).edit()
                .putBoolean(WhatsAppMediaPolicy.PREF_EXTERNAL_VIDEO, enabled)
                .apply()
            VideoViewStubInstaller.apply(context, enabled)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    // ─────────────────────────────────────────────
    // SPOTIFY — BLOQUEO DNS DE PORTADAS, VIDEO Y CANVAS (AUDIO INTACTO)
    // ─────────────────────────────────────────────
    fun isSpotifyImagesBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(
            SpotifyMediaPolicy.PREF_KEY,
            SpotifyMediaPolicy.DEFAULT_ENABLED
        )

    fun isSpotifyImagesBlockedEffective(): Boolean =
        SpotifyMediaPolicy.isEffectivelyActive(
            switchEnabled = isSpotifyImagesBlocked(),
            lockSuiteSuspended = isLockSuiteSuspended(),
            isRomOffline = com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
        )

    fun setSpotifyImagesBlocked(enabled: Boolean): Boolean =
        setDnsTogglePref(SpotifyMediaPolicy.PREF_KEY, enabled)

    // ─────────────────────────────────────────────
    // MARCA DE AGUA CONFIGURABLE (ESTILO / ESQUINA / OPACIDAD / AVISO)
    // ─────────────────────────────────────────────
    fun isWatermarkEnabled(): Boolean = WatermarkConfig.isEnabled(context)

    fun setWatermarkEnabled(enabled: Boolean): Boolean {
        return try {
            WatermarkConfig.setEnabled(context, enabled)
            if (enabled) {
                com.ejemplo.locksuite.service.WatermarkService.refresh(context)
            } else if (isLockSuiteSuspended() || !isKosherLauncherEnabled()) {
                context.stopService(Intent(context, com.ejemplo.locksuite.service.WatermarkService::class.java))
            } else {
                com.ejemplo.locksuite.service.WatermarkService.refresh(context)
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    // ─────────────────────────────────────────────
    // MERCADO LIBRE CLIPS / MERCADO PLAY (B.163-C)
    // ─────────────────────────────────────────────
    fun isMercadoLibreClipsBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(MercadoLibreClipsPolicy.PREF_KEY, MercadoLibreClipsPolicy.DEFAULT_ENABLED)

    fun setMercadoLibreClipsBlocked(enabled: Boolean): Boolean {
        val ok = setDnsTogglePref(MercadoLibreClipsPolicy.PREF_KEY, enabled)
        if (ok) syncChromeManagedRestrictions()
        return ok
    }

    // ─────────────────────────────────────────────
    // SHEIN & ALIEXPRESS — BLOQUEO DNS DE IMÁGENES Y VIDEOS (APPS NATIVAS)
    // ─────────────────────────────────────────────
    fun isSheinImagesBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(ShopAppsNoImagesPolicy.PREF_SHEIN, ShopAppsNoImagesPolicy.DEFAULT_SHEIN)

    fun isSheinImagesBlockedEffective(): Boolean =
        ShopAppsNoImagesPolicy.isEffectivelyActive(
            switchEnabled = isSheinImagesBlocked(),
            lockSuiteSuspended = isLockSuiteSuspended(),
            isRomOffline = com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
        )

    fun setSheinImagesBlocked(enabled: Boolean): Boolean =
        setDnsTogglePref(ShopAppsNoImagesPolicy.PREF_SHEIN, enabled)

    fun isAliExpressImagesBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(ShopAppsNoImagesPolicy.PREF_ALIEXPRESS, ShopAppsNoImagesPolicy.DEFAULT_ALIEXPRESS)

    fun isAliExpressImagesBlockedEffective(): Boolean =
        ShopAppsNoImagesPolicy.isEffectivelyActive(
            switchEnabled = isAliExpressImagesBlocked(),
            lockSuiteSuspended = isLockSuiteSuspended(),
            isRomOffline = com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
        )

    fun setAliExpressImagesBlocked(enabled: Boolean): Boolean =
        setDnsTogglePref(ShopAppsNoImagesPolicy.PREF_ALIEXPRESS, enabled)

    // ─────────────────────────────────────────────
    // COOKIDOO / ZONAPROP / MYHERITAGE — BLOQUEO DNS DE IMÁGENES Y VIDEOS
    // ─────────────────────────────────────────────
    fun isCookidooImagesBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(CookidooMediaPolicy.PREF_KEY, CookidooMediaPolicy.DEFAULT_ENABLED)

    fun isCookidooImagesBlockedEffective(): Boolean =
        CookidooMediaPolicy.isEffectivelyActive(
            switchEnabled = isCookidooImagesBlocked(),
            lockSuiteSuspended = isLockSuiteSuspended(),
            isRomOffline = com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
        )

    fun setCookidooImagesBlocked(enabled: Boolean): Boolean =
        setDnsTogglePref(CookidooMediaPolicy.PREF_KEY, enabled)

    fun isZonapropImagesBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(ZonapropMediaPolicy.PREF_KEY, ZonapropMediaPolicy.DEFAULT_ENABLED)

    fun isZonapropImagesBlockedEffective(): Boolean =
        ZonapropMediaPolicy.isEffectivelyActive(
            switchEnabled = isZonapropImagesBlocked(),
            lockSuiteSuspended = isLockSuiteSuspended(),
            isRomOffline = com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
        )

    fun setZonapropImagesBlocked(enabled: Boolean): Boolean =
        setDnsTogglePref(ZonapropMediaPolicy.PREF_KEY, enabled)

    fun isMyHeritageImagesBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(MyHeritageMediaPolicy.PREF_KEY, MyHeritageMediaPolicy.DEFAULT_ENABLED)

    fun isMyHeritageImagesBlockedEffective(): Boolean =
        MyHeritageMediaPolicy.isEffectivelyActive(
            switchEnabled = isMyHeritageImagesBlocked(),
            lockSuiteSuspended = isLockSuiteSuspended(),
            isRomOffline = com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
        )

    fun setMyHeritageImagesBlocked(enabled: Boolean): Boolean =
        setDnsTogglePref(MyHeritageMediaPolicy.PREF_KEY, enabled)

    // ─────────────────────────────────────────────
    // TIENDAS Y VIAJES SEGUROS CON IA (WEBVIEW CONFINADO + TFLITE BAJO DEMANDA)
    // ─────────────────────────────────────────────
    fun isSafeShoppingEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(SafeShoppingPolicy.PREF_ENABLED, SafeShoppingPolicy.DEFAULT_ENABLED)

    fun setSafeShoppingEnabled(enabled: Boolean): Boolean =
        setSafeShoppingPref(SafeShoppingPolicy.PREF_ENABLED, enabled)

    fun isSafeShoppingMercadoLibreEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(SafeShoppingPolicy.PREF_ML, SafeShoppingPolicy.DEFAULT_ENABLED)

    fun setSafeShoppingMercadoLibreEnabled(enabled: Boolean): Boolean =
        setSafeShoppingPref(SafeShoppingPolicy.PREF_ML, enabled)

    fun isSafeShoppingSheinEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(SafeShoppingPolicy.PREF_SHEIN, SafeShoppingPolicy.DEFAULT_ENABLED)

    fun setSafeShoppingSheinEnabled(enabled: Boolean): Boolean =
        setSafeShoppingPref(SafeShoppingPolicy.PREF_SHEIN, enabled)

    fun isSafeShoppingAliExpressEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(SafeShoppingPolicy.PREF_ALIEXPRESS, SafeShoppingPolicy.DEFAULT_ENABLED)

    fun setSafeShoppingAliExpressEnabled(enabled: Boolean): Boolean =
        setSafeShoppingPref(SafeShoppingPolicy.PREF_ALIEXPRESS, enabled)

    fun isSafeShoppingAmazonEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(SafeShoppingPolicy.PREF_AMAZON, SafeShoppingPolicy.DEFAULT_ENABLED)

    fun setSafeShoppingAmazonEnabled(enabled: Boolean): Boolean =
        setSafeShoppingPref(SafeShoppingPolicy.PREF_AMAZON, enabled)

    fun isSafeShoppingAirbnbEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(SafeShoppingPolicy.PREF_AIRBNB, SafeShoppingPolicy.DEFAULT_ENABLED)

    fun setSafeShoppingAirbnbEnabled(enabled: Boolean): Boolean =
        setSafeShoppingPref(SafeShoppingPolicy.PREF_AIRBNB, enabled)

    fun isSafeShoppingBookingEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(SafeShoppingPolicy.PREF_BOOKING, SafeShoppingPolicy.DEFAULT_ENABLED)

    fun setSafeShoppingBookingEnabled(enabled: Boolean): Boolean =
        setSafeShoppingPref(SafeShoppingPolicy.PREF_BOOKING, enabled)

    private fun setSafeShoppingPref(prefKey: String, enabled: Boolean): Boolean {
        if (deferIfSuspended(prefKey, enabled)) return true
        return try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean(prefKey, enabled).apply()
            syncSafeShoppingComponents()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun syncSafeShoppingComponents() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        SafeShoppingStateStore.syncFromMainProcess(
            context = context,
            enabled = isSafeShoppingEnabled(),
            ml = isSafeShoppingMercadoLibreEnabled(),
            shein = isSafeShoppingSheinEnabled(),
            aliExpress = isSafeShoppingAliExpressEnabled(),
            amazon = isSafeShoppingAmazonEnabled(),
            airbnb = isSafeShoppingAirbnbEnabled(),
            booking = isSafeShoppingBookingEnabled(),
            purged = prefs.getBoolean("locksuite_purged", false),
            suspended = isLockSuiteSuspended()
        )
    }

    fun disableAllSafeShoppingComponentsAndPurge() {
        SafeShoppingStateStore.syncFromMainProcess(
            context = context,
            enabled = false,
            ml = false,
            shein = false,
            aliExpress = false,
            amazon = false,
            airbnb = false,
            booking = false,
            purged = true,
            suspended = true
        )
    }

    private fun setDnsTogglePref(prefKey: String, enabled: Boolean): Boolean {
        if (deferIfSuspended(prefKey, enabled)) return true
        return try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean(prefKey, enabled).apply()
            try {
                com.ejemplo.locksuite.service.KosherVpnService.syncHotPolicyCacheNow()
            } catch (_: Exception) {}
            if (enabled) {
                try {
                    com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
                } catch (_: Exception) {}
            } else if (!com.ejemplo.locksuite.receiver.BootReceiver.shouldVpnBeRunning(context)) {
                try {
                    context.stopService(Intent(context, com.ejemplo.locksuite.service.KosherVpnService::class.java))
                } catch (_: Exception) {}
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun setInternetBlocked(block: Boolean): Boolean {
        if (deferIfSuspended(InternetCutPolicy.PREF_KEY, block)) return true
        return try {
            if (block) {
                // Configura un proxy local inexistente (127.0.0.1:9999): los navegadores y casi todas las apps fallan al instante.
                val proxyInfo = android.net.ProxyInfo.buildDirectProxy("127.0.0.1", 9999)
                dpm.setRecommendedGlobalProxy(adminComponent, proxyInfo)
            } else if (!com.ejemplo.locksuite.util.BootGate.isActive(context)) {
                dpm.setRecommendedGlobalProxy(adminComponent, null)
            }
            // Las apps que no miran el proxy las corta la VPN (ver InternetCutPolicy). Los perfiles
            // traen este campo casi siempre en «no»: si ya estaba así, no hay VPN que mover.
            val ok = if (!block && !isInternetBlocked()) true else setDnsTogglePref(InternetCutPolicy.PREF_KEY, block)
            if (!block) com.ejemplo.locksuite.util.NetworkProxyGuard.reconcile(context)
            ok
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isInternetBlocked(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean(InternetCutPolicy.PREF_KEY, false)
    }

    /**
     * Igual que [setInternetBlocked] pero SIN escribir la preferencia `internet_blocked`.
     *
     * Lo usa el Arranque Protegido (`util/BootGate.kt`), que cierra la red unos segundos
     * mientras la VPN de filtrado termina de levantar. La diferencia importa: la
     * preferencia representa la INTENCIÓN del administrador ("este equipo tiene que estar
     * sin internet"), y `reapplyAllRestrictions()` la usa para reconstruir el estado. Si
     * el arranque protegido la escribiera, un equipo cuyo bloqueo preventivo no llegara a
     * limpiarse quedaría marcado como "sin internet a propósito" para siempre.
     *
     * Por el mismo motivo, BootGate no llama a esto si `isInternetBlocked()` ya es true:
     * ahí no hay nada que agregar, y al liberar no hay que tocar nada.
     */
    fun setNetworkGateBlocked(block: Boolean): Boolean {
        return try {
            if (block) {
                val proxyInfo = android.net.ProxyInfo.buildDirectProxy("127.0.0.1", 9999)
                dpm.setRecommendedGlobalProxy(adminComponent, proxyInfo)
            } else {
                dpm.setRecommendedGlobalProxy(adminComponent, null)
                com.ejemplo.locksuite.util.NetworkProxyGuard.reconcile(context)
            }
            true
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "setNetworkGateBlocked($block) falló: ${e.message}")
            false
        }
    }

    /** Pone o saca el proxy general que anula al de la red. Lo decide `util/NetworkProxyGuard.kt`. */
    internal fun setNetworkProxyNeutralized(neutralize: Boolean): Boolean {
        return try {
            dpm.setRecommendedGlobalProxy(
                adminComponent,
                if (neutralize) com.ejemplo.locksuite.util.NetworkProxyGuard.neutralProxy() else null
            )
            true
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "setNetworkProxyNeutralized($neutralize) falló: ${e.message}")
            false
        }
    }

    fun setWhatsAppBlockStatus(enabled: Boolean) {
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("whatsapp_block_status", enabled).apply()
    }

    fun isWhatsAppBlockStatusEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("whatsapp_block_status", false)
    }

    fun setWhatsAppBlockChannels(enabled: Boolean) {
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("whatsapp_block_channels", enabled).apply()
    }

    fun isWhatsAppBlockChannelsEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("whatsapp_block_channels", false)
    }

    fun setMercadoPagoBlockOffers(enabled: Boolean) {
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean("mercadopago_block_offers", enabled)
            .putBoolean("mp_offers_accessibility", enabled)
            .putBoolean("mp_offers_vpn", enabled)
            .apply()
    }

    fun isMercadoPagoBlockOffersEnabled(): Boolean {
        return isMercadoPagoBlockOffersAccessibilityEnabled() || isMercadoPagoBlockOffersVpnEnabled()
    }

    fun setMercadoPagoBlockOffersAccessibility(enabled: Boolean) {
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("mp_offers_accessibility", enabled).apply()
    }

    fun isMercadoPagoBlockOffersAccessibilityEnabled(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return prefs.getBoolean("mp_offers_accessibility", prefs.getBoolean("mercadopago_block_offers", false))
    }

    fun setMercadoPagoBlockOffersVpn(enabled: Boolean) {
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("mp_offers_vpn", enabled).apply()
        if (enabled) {
            // Asegurar que la VPN esté corriendo para filtrar peticiones DNS
            try {
                com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun isMercadoPagoBlockOffersVpnEnabled(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return prefs.getBoolean("mp_offers_vpn", prefs.getBoolean("mercadopago_block_offers", false))
    }

    fun isMercadoLibreInMpBlocked(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("block_ml_in_mp", false)
    }

    fun setMercadoLibreInMpBlocked(enabled: Boolean) {
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("block_ml_in_mp", enabled).apply()
        try {
            val ruleManager = com.ejemplo.locksuite.LockSuiteApplication.domainRuleManager
            for (domain in MERCADO_LIBRE_MP_DOMAINS) {
                if (enabled) {
                    ruleManager.setRule(domain, com.ejemplo.locksuite.dns.RuleType.BLOCK)
                } else {
                    ruleManager.clearRule(domain)
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("PolicyManager", "Error actualizando DomainRuleManager para ML en MP: ${e.message}")
        }
    }

    // ─────────────────────────────────────────────
    // AJUSTES DE LA CUENTA DE GOOGLE (historial y actividad)   [4/9/2026]
    //
    // Ver el comentario de cabecera de `mdm/GoogleAccountWebPolicy.kt`: ahí está el
    // porqué completo, el camino exacto que encontró el dueño y los límites reales.
    //
    // ENCENDIDO POR DEFECTO, y esa es una decisión, no un descuido. Los otros
    // interruptores de contenido vienen apagados porque cada uno cuesta comodidad y
    // el administrador elige cuánto pagar. Este es distinto por dos motivos:
    //
    //   1. Lo que abre no es una función del equipo que alguien pueda querer: es el
    //      historial de videos y de búsquedas del propio usuario, servido dentro de
    //      Ajustes. En un equipo kosher eso no tiene ningún uso legítimo.
    //   2. Un equipo que se actualiza y no se vuelve a configurar quedaría con el
    //      agujero abierto. Los interruptores apagados por defecto solo protegen a
    //      quien se acuerde de encenderlos.
    //
    // El costo de tenerlo encendido es bajo y acotado: el administrador pierde poder
    // abrir "Gestionar tu cuenta de Google" DESDE EL PROPIO EQUIPO. Desde una PC
    // sigue funcionando igual.
    // ─────────────────────────────────────────────

    /** Encendido por defecto. Ver el bloque de arriba para el porqué. */
    fun isGoogleAccountWebBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("block_google_account_web", true)

    fun setGoogleAccountWebBlocked(enabled: Boolean): Boolean {
        if (deferIfSuspended("block_google_account_web", enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean("block_google_account_web", enabled)
            .apply()
        if (enabled) {
            // La mitad que de verdad cierra es la de DNS, y sin túnel no hay filtro.
            // Mismo patrón que setMercadoPagoBlockOffersVpn().
            try {
                com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "ensureVpnRunning falló: ${e.message}")
            }
        }
        return true
    }

    /**
     * Bloqueo del selector de fotos e ilustraciones de contactos (Google Illustrations,
     * Google Fotos y avatares de perfil).
     * Encendido por defecto: lo que abre (catálogo abierto de ilustraciones y fotos)
     * no tiene justificación en un equipo kosher.
     */
    fun isContactPhotoPickerBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("block_contact_photo_picker", true)

    fun setContactPhotoPickerBlocked(enabled: Boolean): Boolean {
        if (deferIfSuspended("block_contact_photo_picker", enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean("block_contact_photo_picker", enabled)
            .apply()
        return true
    }

    /**
     * Bloqueo de Gemini en Google Mensajes (Capa 3).
     * Encendido por defecto siempre (5/11/2026).
     * Cierra el bot conversacional de Gemini vía RCS sin afectar los chats reales.
     */
    fun isGeminiMessagesBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("block_gemini_messages", true)

    fun setGeminiMessagesBlocked(enabled: Boolean): Boolean {
        if (deferIfSuspended("block_gemini_messages", enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean("block_gemini_messages", enabled)
            .apply()
        return true
    }

    /**
     * Bloqueo de navegación externa en Santander Argentina (Capa 3).
     * Encendido por defecto: bloquea únicamente cuando el usuario sale desde Términos y
     * Condiciones o Políticas de Privacidad hacia Google Play, App Store o santander.com.ar,
     * sin afectar la operatoria bancaria legítima.
     */
    fun isSantanderBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(SantanderBlockPolicy.KEY_ENABLED, true)

    fun setSantanderBlocked(enabled: Boolean): Boolean {
        if (deferIfSuspended(SantanderBlockPolicy.KEY_ENABLED, enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(SantanderBlockPolicy.KEY_ENABLED, enabled)
            .apply()
        return true
    }

    /**
     * Modo del bloqueo de la cuenta de Google: "normal" (por defecto) o "strict".
     *
     * ⚠️ LEER ANTES DE CAMBIAR EL VALOR POR DEFECTO. La primera versión de este
     * interruptor (4/9, mañana) rebotaba la pantalla entera de "Gestionar tu cuenta de
     * Google", y el dueño reportó horas después que **ya no podía entrar a ninguna
     * configuración de su cuenta**. El motivo está explicado en
     * `GoogleAccountWebPolicy`: el módulo de Play services es UNA sola Activity para
     * toda la cuenta, así que rebotar por clase es todo o nada.
     *
     * En "normal" el corte lo hace la Capa 2, que sí distingue: el historial viene de
     * `myactivity.google.com` y la administración de la cuenta de `myaccount.google.com`.
     * En "strict" se suma el rebote de la pantalla y el bloqueo de `myaccount`.
     *
     * **Por defecto "normal": cierra lo que se reportó y deja el equipo administrable.**
     */
    fun getGoogleAccountBlockMode(): String =
        PrefsHelper.getMdmPrefs(context).getString(
            GoogleAccountWebPolicy.KEY_MODE, GoogleAccountWebPolicy.MODE_NORMAL
        ) ?: GoogleAccountWebPolicy.MODE_NORMAL

    fun isGoogleAccountBlockStrict(): Boolean =
        GoogleAccountWebPolicy.isStrict(getGoogleAccountBlockMode())

    fun setGoogleAccountBlockStrict(strict: Boolean): Boolean {
        val mode = if (strict) GoogleAccountWebPolicy.MODE_STRICT else GoogleAccountWebPolicy.MODE_NORMAL
        if (isLockSuiteSuspended()) {
            PrefsHelper.getMdmPrefs(context).edit().putString(GoogleAccountWebPolicy.KEY_MODE, mode).apply()
            android.util.Log.i("PolicyManager", "LockSuite suspendido: modo de cuenta Google guardado sin aplicar")
            return true
        }
        PrefsHelper.getMdmPrefs(context).edit().putString(GoogleAccountWebPolicy.KEY_MODE, mode).apply()
        if (strict) {
            try {
                com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "ensureVpnRunning falló: ${e.message}")
            }
        }
        return true
    }

    // ─────────────────────────────────────────────
    // PORTAL CAUTIVO  (ver mdm/CaptivePortalPolicy.kt)              [5/9/2026]
    //
    // ⚠️ LO PRIMERO, PORQUE CAMBIA LO QUE SE PUEDE ESPERAR DE ESTO: la ventana de
    // "Iniciar sesión en la red" llama a `bindProcessToNetwork()` y esquiva la VPN
    // POR DISEÑO DE ANDROID. La Capa 2 no ve ni una consulta de esa ventana, así que
    // ninguna lista de dominios puede protegerla. Esto es Capa 3 y nada más.
    // ─────────────────────────────────────────────

    /** Encendido por defecto: no cuesta nada cuando no hay ningún portal cautivo. */
    fun isCaptivePortalGuardEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(CaptivePortalPolicy.KEY_ENABLED, true)

    fun setCaptivePortalGuard(enabled: Boolean): Boolean {
        if (deferIfSuspended(CaptivePortalPolicy.KEY_ENABLED, enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(CaptivePortalPolicy.KEY_ENABLED, enabled).apply()
        return true
    }

    // ─────────────────────────────────────────────────────────────────────────
    // MODO LISTA BLANCA (8/9/2026) — ver mdm/WhitelistManager.kt
    // ─────────────────────────────────────────────────────────────────────────
    //
    // Estos métodos son una fachada fina sobre WhitelistManager para que el resto del
    // proyecto (comandos FCM, panel, presets, pantalla del celular) siga hablando con
    // PolicyManager como con cualquier otra política, y no tenga que conocer un objeto
    // nuevo. La lógica vive en WhitelistManager; acá solo se agrega la regla de
    // suspensión, que es transversal a todas las políticas.

    fun whitelist(): WhitelistManager = WhitelistManager(context)

    fun isWhitelistModeEnabled(): Boolean = whitelist().isEnabled()

    fun isWhitelistSimulation(): Boolean = whitelist().isSimulation()

    fun isWhitelistSharedCdnAllowed(): Boolean = whitelist().isSharedCdnAllowed()

    /**
     * Encender el modo con LockSuite suspendido guarda la intención sin aplicarla,
     * igual que cualquier otra política: durante la suspensión el equipo tiene que
     * estar realmente libre. Apagarlo se aplica siempre — quitar un filtro nunca puede
     * romper la promesa de "sin restricciones".
     */
    fun setWhitelistModeEnabled(enabled: Boolean): Boolean {
        if (deferIfSuspended(WhitelistManager.KEY_ENABLED, enabled)) return true
        whitelist().setEnabled(enabled)
        if (enabled) {
            try {
                com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "ensureVpnRunning falló tras activar lista blanca: ${e.message}")
            }
        }
        return true
    }

    fun setWhitelistSimulation(simulation: Boolean): Boolean {
        whitelist().setSimulation(simulation)
        return true
    }

    fun setWhitelistSharedCdnAllowed(allowed: Boolean): Boolean {
        whitelist().setSharedCdnAllowed(allowed)
        return true
    }

    /**
     * Tapado de imágenes DENTRO de la ventana del portal. Encendido por defecto.
     *
     * Va aparte del guard a propósito (8/9/2026): el modo de falla de esta palabra
     * concreta —tapar de más— deja al usuario sin poder iniciar sesión en la red, y eso
     * le puede pasar en otro país, sin datos móviles y sin nadie al lado. Con un
     * interruptor propio el administrador la apaga sola desde el panel, en un comando,
     * y el resto del guard (cerrar al validar, tope de inactividad, contadores) sigue
     * funcionando. Apagar el guard entero era la única salida antes, y deja la ventana
     * completamente libre.
     */
    fun isCaptivePortalCoverImagesEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(CaptivePortalPolicy.KEY_COVER_IMAGES, true)

    fun setCaptivePortalCoverImages(enabled: Boolean): Boolean {
        if (deferIfSuspended(CaptivePortalPolicy.KEY_COVER_IMAGES, enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(CaptivePortalPolicy.KEY_COVER_IMAGES, enabled).apply()
        return true
    }

    // ── DETECTOR DE NAVEGADORES EMBEBIDOS (10/9/2026, B.60) ──
    //
    // Dos interruptores separados, y la separación es la protección: encender el
    // detector NO alcanza para que empiece a bloquear. Ver EmbeddedBrowserDetector.

    fun setEmbeddedBrowserFinder(enabled: Boolean): Boolean {
        if (deferIfSuspended(EmbeddedBrowserDetector.KEY_ENABLED, enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(EmbeddedBrowserDetector.KEY_ENABLED, enabled).apply()
        return true
    }

    /**
     * ⚠️ Apagar la simulación es lo que hace que el detector BLOQUEE de verdad.
     *
     * No hay que apagarla hasta haber mirado la auditoría en el panel unos días: es
     * un detector estructural sobre un universo de apps abierto, y un falso positivo
     * rompe una app sin que nadie sepa por qué (B.43, B.50, B.15).
     */
    fun setEmbeddedBrowserSimulation(enabled: Boolean): Boolean {
        if (deferIfSuspended(EmbeddedBrowserDetector.KEY_SIMULATION, enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(EmbeddedBrowserDetector.KEY_SIMULATION, enabled).apply()
        return true
    }

    fun isEmbeddedBrowserFinderEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(EmbeddedBrowserDetector.KEY_ENABLED, false)

    fun isEmbeddedBrowserSimulation(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(EmbeddedBrowserDetector.KEY_SIMULATION, true)

    fun getEmbeddedBrowserMode(): String =
        EmbeddedBrowserDetector.normalizeGlobalMode(
            PrefsHelper.getMdmPrefs(context).getString(
                EmbeddedBrowserDetector.KEY_MODE,
                EmbeddedBrowserDetector.MODE_STANDARD
            )
        )

    fun setEmbeddedBrowserMode(mode: String): Boolean {
        val normalized = EmbeddedBrowserDetector.normalizeGlobalModeOrNull(mode) ?: return false
        PrefsHelper.getMdmPrefs(context).edit()
            .putString(EmbeddedBrowserDetector.KEY_MODE, normalized).apply()
        if (isLockSuiteSuspended()) {
            android.util.Log.i("PolicyManager", "LockSuite suspendido: modo WebView/IAB guardado sin aplicar")
        }
        return true
    }

    fun getAppWebViewMode(packageName: String): String =
        WebViewBlockManager.getAppMode(context, packageName)

    fun setAppWebViewMode(packageName: String, mode: String): Boolean {
        val normalized = EmbeddedBrowserDetector.normalizeAppModeOrNull(mode) ?: return false
        val ok = WebViewBlockManager.setAppMode(context, packageName, normalized)
        if (ok && normalized == EmbeddedBrowserDetector.APP_MODE_ALLOW) {
            // Si el admin marca explícitamente "Permitir WebViews" en esta app, levantamos también
            // el bloqueo duro legacy si estuviera activo (respetando la marca manual de Waze/DiDi).
            val prefs = PrefsHelper.getMdmPrefs(context)
            if (packageName in WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES) {
                prefs.edit().putBoolean(KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX + packageName, true).apply()
            }
            if (WebViewBlockManager.isBlocked(context, packageName)) {
                WebViewBlockManager.setBlocked(context, packageName, false)
            }
            PlayStoreManager.releaseWebViewOwnership(context, setOf(packageName))
            ClassicStorePolicyManager.releaseWebViewOwnership(context, setOf(packageName))
            WhitelistManager.releaseNowebOwnership(context, setOf(packageName))
        }
        return ok
    }

    fun setSettingsEvasionEnabled(enabled: Boolean): Boolean {
        if (deferIfSuspended("settings_evasion_enabled", enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("settings_evasion_enabled", enabled).apply()
        return true
    }

    fun isSettingsEvasionEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("settings_evasion_enabled", false)
    }

    /** Cuántas veces se abrió la ventana del portal. Visibilidad, no bloqueo. */
    fun getCaptivePortalOpens(): Int =
        PrefsHelper.getMdmPrefs(context).getInt("captive_portal_opens", 0)

    /**
     * Cuántas veces el guard CERRÓ la ventana por su cuenta, y por qué la última vez.
     *
     * Es el número que hay que mirar cuando alguien reporta "el wifi se desconecta":
     * si sube, el guard está cortando logins reales. Ver B.50.
     */
    fun getCaptivePortalForcedCloses(): Int =
        PrefsHelper.getMdmPrefs(context).getInt("captive_portal_forced_closes", 0)

    fun getCaptivePortalLastCloseReason(): String =
        PrefsHelper.getMdmPrefs(context).getString("captive_portal_last_close_reason", "") ?: ""

    /** Tiempo total que estuvo abierta, en milisegundos. */
    fun getCaptivePortalTotalMs(): Long =
        PrefsHelper.getMdmPrefs(context).getLong("captive_portal_total_ms", 0L)

    fun getCaptivePortalLastOpenAt(): Long =
        PrefsHelper.getMdmPrefs(context).getLong("captive_portal_last_open_at", 0L)

    /**
     * Clases que el servicio vio en paquetes de selector de fotos y no clasificó.
     * Es el dato con el que se calibra el rebote en un equipo donde no dispare.
     */
    fun getPhotoPickerSeenClasses(): String =
        PrefsHelper.getMdmPrefs(context).getString("photo_picker_seen", "") ?: ""

    /**
     * Clases de ventana de Play services que el servicio de Accesibilidad vio y NO
     * supo clasificar. Es el dato con el que se calibra el rebote en un equipo donde
     * no dispara, en vez de adivinar (misma idea que `debugLabels` de B.41).
     */
    /**
     * El registro unificado de la Capa 3: qué cerró, cuándo y por qué (16/9/2026).
     *
     * Hasta hoy, "se me cierra esta app" no se podía contestar desde el panel: cada uno
     * de los nueve rebotes del servicio de Accesibilidad escribía en `logcat` con su
     * propio formato y algunos publicaban un diagnóstico propio, siempre acotado a su
     * función. El reporte de Tefilon del 16/9 costó una sesión entera justamente por
     * eso. Ver `mdm/Layer3Audit.kt`.
     */
    fun getLayer3Audit(): String = Layer3Audit.crudo(context)

    fun clearLayer3Audit() = Layer3Audit.limpiarTodo(context)

    fun getGoogleAccountWebSeenClasses(): String =
        PrefsHelper.getMdmPrefs(context).getString("google_account_web_seen", "") ?: ""

    // ─────────────────────────────────────────────
    // BLOQUEO DE INTERNET POR APP (SOLO PULSAR Y SUBWAY SURFERS — B.127)
    // ─────────────────────────────────────────────

    fun setPerAppInternetBlocked(packageName: String, blocked: Boolean): Boolean {
        if (blocked && !PerAppInternetBlockPolicy.isSupported(packageName)) {
            android.util.Log.w(
                "PolicyManager",
                "setPerAppInternetBlocked ignorado: paquete no soportado ($packageName)"
            )
            return false
        }
        val prefs = PrefsHelper.getMdmPrefs(context)
        val rawSet = prefs.getStringSet("per_app_internet_blocked", emptySet()) ?: emptySet()
        val currentSet = PerAppInternetBlockPolicy.filterSupported(rawSet).toMutableSet()
        if (blocked) {
            currentSet.add(packageName)
        } else {
            currentSet.remove(packageName)
        }
        prefs.edit().putStringSet("per_app_internet_blocked", currentSet).apply()

        com.ejemplo.locksuite.service.KosherVpnService.invalidatePerAppInternetCache()
        syncMeteredDataDisabledPackages()

        if (blocked) {
            try {
                com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        com.ejemplo.locksuite.util.FirebaseDeviceSync.syncDeviceInfo(context)
        return true
    }

    fun isPerAppInternetBlocked(packageName: String): Boolean {
        return PerAppInternetBlockPolicy.isSupported(packageName) &&
            getPerAppInternetBlockedPackages().contains(packageName)
    }

    fun getPerAppInternetBlockedPackages(): Set<String> {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val rawSet = prefs.getStringSet("per_app_internet_blocked", emptySet()) ?: emptySet()
        return PerAppInternetBlockPolicy.filterSupported(rawSet)
    }

    /**
     * Refuerza el bloqueo de internet por app en Android 9+ (API 28+) cortando datos móviles
     * medidos a nivel de sistema (`NetworkPolicyManager` vía DPM). Compara contra el estado real
     * antes de escribir (patrón B.89) y solo incluye paquetes soportados instalados.
     */
    fun syncMeteredDataDisabledPackages() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (isLockSuiteSuspended()) return
        try {
            val desiredInstalled = getPerAppInternetBlockedPackages().filterTo(LinkedHashSet()) { pkg ->
                try {
                    context.packageManager.getApplicationInfo(pkg, 0)
                    true
                } catch (_: Exception) {
                    false
                }
            }
            val current = try {
                dpm.getMeteredDataDisabledPackages(adminComponent).toSet()
            } catch (_: Exception) {
                null
            }
            if (current == null || current != desiredInstalled) {
                val rejected = dpm.setMeteredDataDisabledPackages(
                    adminComponent,
                    desiredInstalled.toList()
                )
                if (rejected.isNotEmpty()) {
                    android.util.Log.w(
                        "PolicyManager",
                        "setMeteredDataDisabledPackages rechazó paquetes: $rejected"
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.w(
                "PolicyManager",
                "No se pudo sincronizar datos medidos bloqueados: ${e.message}"
            )
        }
    }

    // ─────────────────────────────────────────────
    // SISTEMA DE PERFILES GUARDADOS (PRESETS) Y RESPALDOS HMAC
    // ─────────────────────────────────────────────

    /**
     * @param includeDeviceState  Si es `true`, el perfil lleva además el ESTADO del
     *   equipo: apps suspendidas, apps ocultas y reglas DNS personalizadas. Va apagado
     *   por omisión y no es timidez, es una medición:
     *
     *   El perfil completo de políticas pesa hoy **2.009 bytes**, y `sendCommandV8`
     *   rechaza con HTTP 413 cualquier `presetJson` de más de **3.000** (el `data` de un
     *   mensaje FCM tiene un tope duro de ~4 KB). Agregarle las listas de apps que B.28
     *   dejó anotadas como faltantes lo lleva a **3.580 bytes**: o sea que el perfil
     *   *completo* **no entra por FCM y nunca pudo entrar**. Por eso el estado del equipo
     *   solo se incluye en la ruta nueva —`globalSettings/profiles/<id>`, que no tiene
     *   ese tope (ver `FirebaseDeviceSync.pullAndApplyProfile`)— y el `.locksuite` de
     *   toda la vida sigue saliendo igual que antes.
     */
    fun exportPolicyPresetJson(
        presetName: String = "Perfil LockSuite",
        includeDeviceState: Boolean = false
    ): String {
        val dataObj = org.json.JSONObject()

        val restrictionsObj = org.json.JSONObject()
        val allRestrictions = listOf(
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_UNINSTALL_APPS,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_USER_SWITCH,
            UserManager.DISALLOW_MODIFY_ACCOUNTS,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserManager.DISALLOW_CONFIG_WIFI,
            UserManager.DISALLOW_NETWORK_RESET,
            UserManager.DISALLOW_CONFIG_VPN,
            UserManager.DISALLOW_ADJUST_VOLUME,
            UserManager.DISALLOW_APPS_CONTROL,
            UserManager.DISALLOW_BLUETOOTH_SHARING,
            UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA,
            UserManager.DISALLOW_CONFIG_TETHERING,
            // 2/9/2026 — faltaban en el perfil aunque la app y el panel sí las manejan.
            // Un perfil que no las incluye no las apaga NI las prende al aplicarse: el
            // equipo queda a medio configurar y parece que "el preset no anduvo".
            UserManager.DISALLOW_BLUETOOTH,
            UserManager.DISALLOW_CONFIG_LOCALE,
            UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS,
            UserManager.DISALLOW_CONFIG_DATE_TIME
        )
        for (r in allRestrictions) {
            // DISALLOW_INSTALL_APPS se exporta desde el interruptor, que es la fuente de
            // verdad (ver importPolicyPresetJson): en modo "programático" la preferencia
            // `no_install_apps` queda en false aunque la instalación esté bloqueada, y el
            // perfil exportado DESBLOQUEABA la instalación en el equipo de destino.
            restrictionsObj.put(
                r,
                if (r == UserManager.DISALLOW_INSTALL_APPS) isInstallAppsBlocked() else isRestrictionEnabled(r)
            )
        }
        // Las del registro declarativo se suman con su clave real de UserManager, igual que
        // el resto: la importación recorre las claves del objeto, así que no hace falta
        // ningún caso especial del otro lado. Ver mdm/PolicySpec.kt.
        for (spec in PolicySpec.EXTRA_RESTRICTIONS) {
            restrictionsObj.put(spec.restriction, isExtraRestrictionEnabled(spec))
        }
        dataObj.put("restrictions", restrictionsObj)
        dataObj.put("cameraDisabled", isCameraDisabled())
        dataObj.put("screenCaptureBlocked", isScreenCaptureBlocked())
        dataObj.put("statusBarDisabled", isStatusBarDisabled())
        dataObj.put("keyguardDisabled", isKeyguardDisabled())
        dataObj.put("internetBlocked", isInternetBlocked())
        dataObj.put("adBlockingEnabled", isAdBlockingEnabled())
        dataObj.put("hageziDohBypassBlocked", isHageziDohBypassBlocked())
        dataObj.put("hageziNsfwBlocked", isHageziNsfwBlocked())
        dataObj.put("hageziGamblingFakeBlocked", isHageziGamblingFakeBlocked())
        dataObj.put("chromePolicyEnabled", isChromePolicyEnabled())
        dataObj.put("chromeWhitelistOnly", isChromeWhitelistOnlyEnabled())
        dataObj.put("gifsBlocked", isGifsBlocked())
        dataObj.put("mapsImagesBlocked", isMapsImagesBlocked())
        dataObj.put("assistantBlocked", isAssistantBlocked())
        dataObj.put("whatsappMediaStrictBlocked", isWhatsAppMediaStrictBlocked())
        dataObj.put("whatsappMediaBalancedBlocked", isWhatsAppMediaBalancedBlocked())
        dataObj.put("whatsappGroupLinksBlocked", isWhatsAppGroupLinksBlocked())
        dataObj.put("whatsappExternalVideoBlocked", isWhatsAppExternalVideoBlocked())
        dataObj.put("spotifyImagesBlocked", isSpotifyImagesBlocked())
        dataObj.put("watermarkEnabled", isWatermarkEnabled())
        dataObj.put("watermarkStyle", WatermarkConfig.getStyle(context).name)
        dataObj.put("watermarkOpacity", WatermarkConfig.getOpacity(context))
        dataObj.put("watermarkPosition", WatermarkConfig.getPosition(context).name)
        dataObj.put("watermarkSize", WatermarkConfig.getSize(context).id)
        dataObj.put("mercadoLibreClipsBlocked", isMercadoLibreClipsBlocked())
        dataObj.put("sheinImagesBlocked", isSheinImagesBlocked())
        dataObj.put("aliExpressImagesBlocked", isAliExpressImagesBlocked())
        dataObj.put("cookidooImagesBlocked", isCookidooImagesBlocked())
        dataObj.put("zonapropImagesBlocked", isZonapropImagesBlocked())
        dataObj.put("myheritageImagesBlocked", isMyHeritageImagesBlocked())
        dataObj.put("safeShoppingEnabled", isSafeShoppingEnabled())
        dataObj.put("safeShoppingMercadoLibre", isSafeShoppingMercadoLibreEnabled())
        dataObj.put("safeShoppingShein", isSafeShoppingSheinEnabled())
        dataObj.put("safeShoppingAliExpress", isSafeShoppingAliExpressEnabled())
        dataObj.put("safeShoppingAmazon", isSafeShoppingAmazonEnabled())
        dataObj.put("safeShoppingAirbnb", isSafeShoppingAirbnbEnabled())
        dataObj.put("safeShoppingBooking", isSafeShoppingBookingEnabled())
        dataObj.put("whatsappBlockStatus", isWhatsAppBlockStatusEnabled())
        dataObj.put("whatsappBlockChannels", isWhatsAppBlockChannelsEnabled())
        dataObj.put("mercadoPagoBlockOffersAccessibility", isMercadoPagoBlockOffersAccessibilityEnabled())
        dataObj.put("mercadoPagoBlockOffersVpn", isMercadoPagoBlockOffersVpnEnabled())
        dataObj.put("blockMlInMp", isMercadoLibreInMpBlocked())
        // 4/9/2026 — mismo nombre de clave acá y en el importador de más abajo.
        // Ese fue el bug de `no_apps_control` (B.28): una clave que la app no
        // conoce se acepta en silencio y no hace nada.
        dataObj.put("googleAccountWebBlocked", isGoogleAccountWebBlocked())
        dataObj.put("contactPhotoPickerBlocked", isContactPhotoPickerBlocked())
        dataObj.put("geminiMessagesBlocked", isGeminiMessagesBlocked())
        dataObj.put("santanderBlocked", isSantanderBlocked())
        dataObj.put("captivePortalGuard", isCaptivePortalGuardEnabled())
        // ⚠️ 9/9/2026 — ESTA CLAVE VIAJABA DESDE EL PANEL Y NADIE LA LEÍA.
        //
        // `admin-backend/public/app.js` la incluye en el perfil desde el 8/9 y la firma,
        // pero ni este exportador la escribía ni `importPolicyPresetJson()` la leía: un
        // perfil que decía "tapar las imágenes del portal cautivo: no" se aplicaba con
        // éxito y el tapado quedaba igual. Es EXACTAMENTE la forma del bug de
        // `no_apps_control` (B.28) y de `DISALLOW_CONFIG_DATE_TIME` (B.38): una clave que
        // el otro lado no conoce se acepta en silencio y no hace nada. Para que no se
        // pueda repetir, `tools/check_profile_sync.py` compara las tres listas.
        dataObj.put("captivePortalCoverImages", isCaptivePortalCoverImagesEnabled())
        // 9/9/2026 — los tres de la lista blanca (B.53) tampoco estaban. Tercera vez que
        // el perfil se queda atrás de las protecciones nuevas (ya lo anotaron B.28 y el
        // punto 8 de B.40): el chequeo de simetría existe para que sea la última.
        dataObj.put("whitelistEnabled", isWhitelistModeEnabled())
        dataObj.put("whitelistSimulation", isWhitelistSimulation())
        dataObj.put("whitelistSharedCdn", isWhitelistSharedCdnAllowed())
        // El modo va como booleano para que el panel lo maneje como un switch más.
        dataObj.put("googleAccountBlockStrict", isGoogleAccountBlockStrict())
        dataObj.put("kosherLauncherEnabled", isKosherLauncherEnabled())
        // 2/9/2026 — interruptores que existen en la app y en el panel pero que el perfil
        // no guardaba. Sin esto, "exportar el perfil de un equipo bien configurado y
        // aplicarlo a otro" dejaba afuera justamente las protecciones más nuevas.
        dataObj.put("hideSuspendedApps", isHideSuspendedApps())
        dataObj.put("settingsEvasionEnabled", isSettingsEvasionEnabled())
        dataObj.put("browsersSuspended", areBrowsersSuspended())
        dataObj.put("systemWebViewSuspended", isSystemWebViewSuspended())
        dataObj.put("accessibilityProtection", isAccessibilityProtectionEnabled())
        dataObj.put("accBounceSettings", isAccBounceSettingsEnabled())
        dataObj.put("accNag", isAccNagEnabled())
        dataObj.put("accSuspendAll", isAccSuspendAllEnabled())
        dataObj.put("bootGateEnabled", isBootGateEnabled())
        dataObj.put("bootGateWaitAccessibility", isBootGateWaitAccessibilityEnabled())
        dataObj.put("persistentNotificationsEnabled", isPersistentNotificationsEnabled())
        dataObj.put("kioskLockTask", isKioskLockTaskEnabled())
        dataObj.put("nokiaKeypadMode", isNokiaKeypadMode())
        dataObj.put("nokiaTouchEnabled", isNokiaTouchEnabled())
        dataObj.put("playStoreAppBlocked", isPlayStoreAppBlocked())
        dataObj.put("playStoreAccessibilityBlocked", isPlayStoreAccessibilityBlocked())
        dataObj.put("playStoreOpenNoImages", isPlayStoreOpenNoImagesEnabled())
        dataObj.put("classicStoreEnabled", isClassicStoreEnabled())
        dataObj.put("blockPopularNonKosher", isBlockPopularNonKosherEnabled())
        dataObj.put("iabFinderEnabled", isEmbeddedBrowserFinderEnabled())
        dataObj.put("iabFinderSimulation", isEmbeddedBrowserSimulation())
        dataObj.put("iabFinderMode", getEmbeddedBrowserMode())
        // 29/10/2026 (B.101) — modo de la Tienda Play (cerrada/kosher/trabajo/lite). Texto,
        // no booleano: son cuatro modos. Los paquetes extra y el catálogo NO viajan en el
        // perfil (el catálogo es global y vive en Firebase; los extras son de cada equipo).
        dataObj.put("playStoreMode", PlayStoreManager.mode(context))

        val perAppNetArr = org.json.JSONArray()
        getPerAppInternetBlockedPackages().forEach { perAppNetArr.put(it) }
        dataObj.put("perAppInternetBlocked", perAppNetArr)

        if (includeDeviceState) {
            addDeviceStateToPreset(dataObj)
        }

        val rootObj = org.json.JSONObject()
        rootObj.put("presetName", presetName)
        rootObj.put("createdAt", System.currentTimeMillis())
        rootObj.put("version", 1)
        rootObj.put("data", dataObj)
        
        val dataString = canonicalizeJson(dataObj)
        val signature = computeHmacSha256(dataString)
        rootObj.put("signature", signature)

        return rootObj.toString(2)
    }

    /**
     * Agrega al perfil el ESTADO del equipo: qué apps quedaron suspendidas, cuáles
     * ocultas y qué reglas DNS puso el administrador a mano.
     *
     * B.28 dejó anotado que el perfil "NO guarda apps suspendidas/ocultas, reglas DNS,
     * bloqueos de WebView, modos de imagen por app ni la lista blanca del launcher", y
     * que eso era lo que hacía que aplicar un perfil dejara el equipo a medio configurar.
     * Acá se cierran las tres primeras, que son las que se configuran en cada alta.
     *
     * Se leen las PREFERENCIAS y no el estado real del sistema, a propósito: la
     * preferencia es la INTENCIÓN del administrador, y es lo que hay que reproducir en el
     * equipo destino. El estado real puede diferir por mil motivos que son propios de
     * ESE equipo (una app que no está instalada, un fabricante que ignoró la llamada) y
     * copiarlos sería copiar los accidentes del equipo de origen.
     */
    private fun addDeviceStateToPreset(dataObj: org.json.JSONObject) {
        try {
            val prefs = PrefsHelper.getMdmPrefs(context)
            val suspended = org.json.JSONArray()
            val hidden = org.json.JSONArray()
            for ((key, value) in prefs.all) {
                if (value !is Boolean || !value) continue
                when {
                    key.startsWith("suspend_") -> suspended.put(key.removePrefix("suspend_"))
                    key.startsWith("hide_") -> hidden.put(key.removePrefix("hide_"))
                }
            }
            dataObj.put("suspendedPackages", suspended)
            dataObj.put("hiddenPackages", hidden)

            val dnsRules = org.json.JSONObject()
            for ((domain, type) in com.ejemplo.locksuite.LockSuiteApplication.domainRuleManager.getAllRules()) {
                dnsRules.put(domain, type.name)
            }
            dataObj.put("dnsRules", dnsRules)

            val appModes = WebViewBlockManager.getAllAppModes(context)
            if (appModes.isNotEmpty()) {
                val wvModesObj = org.json.JSONObject()
                for ((pkg, mode) in appModes) {
                    wvModesObj.put(pkg, mode)
                }
                dataObj.put("appWebViewModes", wvModesObj)
            }
        } catch (e: Exception) {
            // Que falte el estado del equipo no puede invalidar el perfil de políticas:
            // es información de más, no el contenido principal.
            android.util.Log.e("PolicyManager", "No se pudo agregar el estado del equipo al perfil: ${e.message}", e)
        }
    }

    @JvmOverloads
    fun importPolicyPresetJson(
        jsonString: String,
        applyDefaultWebViewBlocks: Boolean = true,
        deferDebuggingRestriction: Boolean = false
    ): Boolean = applyNoted(
        UnfinishedProfile(json = jsonString, defaultWebViewBlocks = applyDefaultWebViewBlocks),
        deferDebuggingRestriction = deferDebuggingRestriction
    )

    /** Aplica un perfil dejándolo anotado mientras dura (ver [UnfinishedProfile]). */
    private fun applyNoted(
        job: UnfinishedProfile,
        deferDebuggingRestriction: Boolean = false
    ): Boolean = synchronized(profileLock) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        prefs.edit().putString(UnfinishedProfile.KEY, job.encode()).commit()
        try {
            if (job.masterId.isEmpty()) applyPreset(job.json, job.defaultWebViewBlocks, deferDebuggingRestriction)
            else applyMaster(job.masterId, job.withPostEnrollment)
        } finally {
            prefs.edit().remove(UnfinishedProfile.KEY).apply()
        }
    }

    /**
     * Termina el perfil que quedó por la mitad porque el proceso murió mientras lo aplicaba. Casi siempre no hay
     * ninguno y es una sola lectura. Si otro hilo está aplicando uno ahora, espera, y al volver a mirar ya no está.
     */
    fun resumeInterruptedProfile() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (!prefs.contains(UnfinishedProfile.KEY) || isLockSuiteSuspended() ||
            prefs.getBoolean("locksuite_purged", false)
        ) return
        // Una gracia que venció con el celular apagado se tiene que cerrar, no abrir.
        GracePeriodManager.checkAndHarden(context)
        synchronized(profileLock) {
            val saved = prefs.getString(UnfinishedProfile.KEY, null) ?: return
            val job = UnfinishedProfile.decode(saved)?.next()?.takeUnless {
                it.masterId == EnrollmentProfiles.LEVEL_GRACE && !GracePeriodManager.isActive(context)
            }
            if (job == null) {
                com.ejemplo.locksuite.diag.DiagLog.e(
                    "perfil", "Un perfil quedó aplicado por la mitad y no se pudo terminar: hay que aplicarlo de nuevo"
                )
                prefs.edit().remove(UnfinishedProfile.KEY).apply()
                return
            }
            val ok = try {
                applyNoted(job)
            } catch (e: Exception) {
                false
            }
            com.ejemplo.locksuite.diag.DiagLog.w(
                "perfil",
                "LockSuite se había cerrado mientras aplicaba el perfil «${job.masterId.ifEmpty { "importado" }}». " +
                    if (ok) "Ya lo terminó." else "No se pudo terminar: hay que aplicarlo de nuevo."
            )
        }
        com.ejemplo.locksuite.util.FirebaseDeviceSync.requestSync(context)
    }

    /** Verifica la firma HMAC-SHA256 de un preset `.locksuite` con los fallbacks retrocompatibles. */
    fun verifyPresetSignature(jsonString: String): Boolean {
        return try {
            val rootObj = org.json.JSONObject(jsonString)
            val dataObj = rootObj.getJSONObject("data")
            val signature = rootObj.optString("signature", "")
            verifyPresetSignatureInternal(dataObj, signature)
        } catch (_: Exception) {
            false
        }
    }

    private fun verifyPresetSignatureInternal(dataObj: org.json.JSONObject, signature: String): Boolean {
        val canonicalData = canonicalizeJson(dataObj)
        val computedSignature = computeHmacSha256(canonicalData)
        if (signaturesMatchConstantTime(computedSignature, signature)) return true
        // Fallback 1: formato heredado (toString() sin canonicalizar).
        val legacyComputed = computeHmacSha256(dataObj.toString())
        if (signaturesMatchConstantTime(legacyComputed, signature)) return true
        // Fallback 2: el array vacío que Realtime Database descarta al guardar.
        val restoredComputed = if (!dataObj.has("perAppInternetBlocked")) {
            val restored = org.json.JSONObject(dataObj.toString())
            restored.put("perAppInternetBlocked", org.json.JSONArray())
            computeHmacSha256(canonicalizeJson(restored))
        } else {
            ""
        }
        return signaturesMatchConstantTime(restoredComputed, signature)
    }

    private fun applyPreset(
        jsonString: String,
        applyDefaultWebViewBlocks: Boolean,
        deferDebuggingRestriction: Boolean = false
    ): Boolean {
        try {
            val rootObj = org.json.JSONObject(jsonString)
            val dataObj = rootObj.getJSONObject("data")
            val signature = rootObj.optString("signature", "")

            if (!verifyPresetSignatureInternal(dataObj, signature)) {
                android.util.Log.e("PolicyManager", "🚨 FIRMA HMAC INVÁLIDA: El archivo de respaldo ha sido alterado o corrupto.")
                throw SecurityException("Firma del archivo de respaldo inválida. Archivo alterado no autorizado.")
            }

            // Aplicar restricciones DPM
            val restrictionsObj = dataObj.getJSONObject("restrictions")
            val keys = restrictionsObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val enabled = restrictionsObj.getBoolean(key)
                // normalizeRestrictionKey(): el panel venía escribiendo "no_apps_control",
                // que NO es la constante de Android (es "no_control_apps"). Ese bloqueo
                // simplemente no se aplicaba nunca al importar un perfil hecho en el panel.
                val restriccion = normalizeRestrictionKey(key)
                if (deferDebuggingRestriction && restriccion == UserManager.DISALLOW_DEBUGGING_FEATURES && enabled) {
                    continue
                }
                if (restriccion == UserManager.DISALLOW_INSTALL_APPS) {
                    // ⚠️ 22/9/2026 — "bloquear instalación" tenía DOS fuentes de verdad:
                    // `install_apps_blocked_admin` (el interruptor y el comando) y la
                    // preferencia `no_install_apps` (lo que escribe setRestriction). Un
                    // perfil —Nivel 1/2, el alta por QR, un preset del panel— escribía solo
                    // la segunda, y el siguiente reapplyAllRestrictions() (≤ 15 min) pasaba
                    // por refreshInstallRestriction(), que lee solo la primera, y SACABA el
                    // bloqueo. Además el panel mostraba el interruptor apagado. Ahora el
                    // perfil entra por el mismo camino que el interruptor.
                    setInstallAppsBlocked(enabled)
                } else if (restriccion == UserManager.DISALLOW_CONFIG_VPN) {
                    // Asegura Always-On VPN + DNS Privado off ANTES de bloquear ajustes VPN.
                    setVpnConfigBlocked(enabled)
                } else if (restriccion == UserManager.DISALLOW_USER_SWITCH) {
                    setUserSwitchBlocked(enabled)
                } else {
                    setRestriction(restriccion, enabled)
                }
            }

            setCameraDisabled(dataObj.optBoolean("cameraDisabled", false))
            setScreenCaptureBlocked(dataObj.optBoolean("screenCaptureBlocked", false))
            setStatusBarDisabled(dataObj.optBoolean("statusBarDisabled", false))
            setKeyguardDisabled(dataObj.optBoolean("keyguardDisabled", false))
            setInternetBlocked(dataObj.optBoolean("internetBlocked", false))
            setAdBlockingEnabled(dataObj.optBoolean("adBlockingEnabled", false))
            setGifsBlocked(dataObj.optBoolean("gifsBlocked", false))
            setWhatsAppBlockStatus(dataObj.optBoolean("whatsappBlockStatus", false))
            setWhatsAppBlockChannels(dataObj.optBoolean("whatsappBlockChannels", false))
            setMercadoPagoBlockOffersAccessibility(dataObj.optBoolean("mercadoPagoBlockOffersAccessibility", false))
            setMercadoPagoBlockOffersVpn(dataObj.optBoolean("mercadoPagoBlockOffersVpn", false))
            setMercadoLibreInMpBlocked(dataObj.optBoolean("blockMlInMp", false))
            // Por omisión, el valor ACTUAL: viene encendido de fábrica, así que un
            // perfil guardado antes de que esta clave existiera no debe apagarlo.
            setGoogleAccountWebBlocked(
                dataObj.optBoolean("googleAccountWebBlocked", isGoogleAccountWebBlocked())
            )
            setContactPhotoPickerBlocked(
                dataObj.optBoolean("contactPhotoPickerBlocked", isContactPhotoPickerBlocked())
            )
            setGeminiMessagesBlocked(
                dataObj.optBoolean("geminiMessagesBlocked", isGeminiMessagesBlocked())
            )
            setSantanderBlocked(
                dataObj.optBoolean("santanderBlocked", isSantanderBlocked())
            )
            setCaptivePortalGuard(
                dataObj.optBoolean("captivePortalGuard", isCaptivePortalGuardEnabled())
            )
            // 9/9/2026 — faltaba, y el panel ya la mandaba firmada desde el 8/9 (ver el
            // comentario del exportador). Un perfil la traía y no hacía absolutamente nada.
            setCaptivePortalCoverImages(
                dataObj.optBoolean("captivePortalCoverImages", isCaptivePortalCoverImagesEnabled())
            )
            setGoogleAccountBlockStrict(
                dataObj.optBoolean("googleAccountBlockStrict", isGoogleAccountBlockStrict())
            )
            setKosherLauncherEnabled(dataObj.optBoolean("kosherLauncherEnabled", false))

            // 2/9/2026 — interruptores nuevos del perfil. El valor por omisión es EL ACTUAL,
            // no `false`, a propósito: un perfil viejo (guardado antes de que existieran
            // estas claves) no debe APAGAR protecciones que el equipo ya tiene puestas —
            // en particular el arranque protegido y la protección de accesibilidad, que
            // vienen encendidas por defecto. Un perfil solo cambia lo que dice.
            setHideSuspendedApps(dataObj.optBoolean("hideSuspendedApps", isHideSuspendedApps()))
            setMapsImagesBlocked(dataObj.optBoolean("mapsImagesBlocked", isMapsImagesBlocked()))
            setHageziDohBypassBlocked(dataObj.optBoolean("hageziDohBypassBlocked", isHageziDohBypassBlocked()))
            setHageziNsfwBlocked(dataObj.optBoolean("hageziNsfwBlocked", isHageziNsfwBlocked()))
            setHageziGamblingFakeBlocked(dataObj.optBoolean("hageziGamblingFakeBlocked", isHageziGamblingFakeBlocked()))
            setChromePolicyEnabled(dataObj.optBoolean("chromePolicyEnabled", isChromePolicyEnabled()))
            setChromeWhitelistOnlyEnabled(dataObj.optBoolean("chromeWhitelistOnly", isChromeWhitelistOnlyEnabled()))
            setAssistantBlocked(dataObj.optBoolean("assistantBlocked", isAssistantBlocked()))
            setWhatsAppMediaStrictBlocked(dataObj.optBoolean("whatsappMediaStrictBlocked", isWhatsAppMediaStrictBlocked()))
            setWhatsAppMediaBalancedBlocked(dataObj.optBoolean("whatsappMediaBalancedBlocked", isWhatsAppMediaBalancedBlocked()))
            setWhatsAppGroupLinksBlocked(dataObj.optBoolean("whatsappGroupLinksBlocked", isWhatsAppGroupLinksBlocked()))
            setWhatsAppExternalVideoBlocked(dataObj.optBoolean("whatsappExternalVideoBlocked", isWhatsAppExternalVideoBlocked()))
            setSpotifyImagesBlocked(dataObj.optBoolean("spotifyImagesBlocked", isSpotifyImagesBlocked()))
            if (dataObj.has("watermarkStyle")) {
                WatermarkConfig.setStyle(context, WatermarkConfig.Style.from(dataObj.optString("watermarkStyle")))
            }
            if (dataObj.has("watermarkOpacity")) {
                WatermarkConfig.setOpacity(context, dataObj.optInt("watermarkOpacity", WatermarkConfig.DEFAULT_OPACITY))
            }
            if (dataObj.has("watermarkPosition")) {
                WatermarkConfig.setPosition(context, WatermarkConfig.Position.from(dataObj.optString("watermarkPosition")))
            }
            if (dataObj.has("watermarkSize")) {
                WatermarkConfig.setSize(context, WatermarkConfig.Size.fromId(dataObj.optString("watermarkSize", "medium")))
            }
            if (dataObj.has("watermarkEnabled")) {
                setWatermarkEnabled(dataObj.optBoolean("watermarkEnabled", isWatermarkEnabled()))
            }
            setMercadoLibreClipsBlocked(dataObj.optBoolean("mercadoLibreClipsBlocked", isMercadoLibreClipsBlocked()))
            setSheinImagesBlocked(dataObj.optBoolean("sheinImagesBlocked", isSheinImagesBlocked()))
            setAliExpressImagesBlocked(dataObj.optBoolean("aliExpressImagesBlocked", isAliExpressImagesBlocked()))
            setCookidooImagesBlocked(dataObj.optBoolean("cookidooImagesBlocked", isCookidooImagesBlocked()))
            setZonapropImagesBlocked(dataObj.optBoolean("zonapropImagesBlocked", isZonapropImagesBlocked()))
            setMyHeritageImagesBlocked(dataObj.optBoolean("myheritageImagesBlocked", isMyHeritageImagesBlocked()))
            setSafeShoppingEnabled(dataObj.optBoolean("safeShoppingEnabled", isSafeShoppingEnabled()))
            setSafeShoppingMercadoLibreEnabled(dataObj.optBoolean("safeShoppingMercadoLibre", isSafeShoppingMercadoLibreEnabled()))
            setSafeShoppingSheinEnabled(dataObj.optBoolean("safeShoppingShein", isSafeShoppingSheinEnabled()))
            setSafeShoppingAliExpressEnabled(dataObj.optBoolean("safeShoppingAliExpress", isSafeShoppingAliExpressEnabled()))
            setSafeShoppingAmazonEnabled(dataObj.optBoolean("safeShoppingAmazon", isSafeShoppingAmazonEnabled()))
            setSafeShoppingAirbnbEnabled(dataObj.optBoolean("safeShoppingAirbnb", isSafeShoppingAirbnbEnabled()))
            setSafeShoppingBookingEnabled(dataObj.optBoolean("safeShoppingBooking", isSafeShoppingBookingEnabled()))
            setSettingsEvasionEnabled(dataObj.optBoolean("settingsEvasionEnabled", isSettingsEvasionEnabled()))
            if (dataObj.has("blockPopularNonKosher")) {
                val targetPopular = dataObj.optBoolean("blockPopularNonKosher", isBlockPopularNonKosherEnabled())
                if (targetPopular != isBlockPopularNonKosherEnabled()) {
                    setBlockPopularNonKosher(targetPopular)
                }
            }
            setBrowsersSuspended(dataObj.optBoolean("browsersSuspended", areBrowsersSuspended()))
            setSystemWebViewSuspended(dataObj.optBoolean("systemWebViewSuspended", isSystemWebViewSuspended()))
            setAccessibilityProtection(dataObj.optBoolean("accessibilityProtection", isAccessibilityProtectionEnabled()))
            setAccBounceSettings(dataObj.optBoolean("accBounceSettings", isAccBounceSettingsEnabled()))
            setAccNag(dataObj.optBoolean("accNag", isAccNagEnabled()))
            setAccSuspendAll(dataObj.optBoolean("accSuspendAll", isAccSuspendAllEnabled()))
            setBootGateEnabled(dataObj.optBoolean("bootGateEnabled", isBootGateEnabled()))
            setBootGateWaitAccessibility(dataObj.optBoolean("bootGateWaitAccessibility", isBootGateWaitAccessibilityEnabled()))
            setPersistentNotificationsEnabled(
                dataObj.optBoolean("persistentNotificationsEnabled", isPersistentNotificationsEnabled())
            )
            setKioskLockTaskEnabled(dataObj.optBoolean("kioskLockTask", isKioskLockTaskEnabled()))
            setNokiaKeypadMode(dataObj.optBoolean("nokiaKeypadMode", isNokiaKeypadMode()))
            setNokiaTouchEnabled(dataObj.optBoolean("nokiaTouchEnabled", isNokiaTouchEnabled()))
            val hasPlayStoreApp = dataObj.has("playStoreAppBlocked")
            val playStoreAppTarget = dataObj.optBoolean("playStoreAppBlocked", isPlayStoreAppBlocked())
            if (hasPlayStoreApp) {
                setPlayStoreAppBlocked(playStoreAppTarget)
            }
            setPlayStoreAccessibilityBlocked(
                dataObj.optBoolean("playStoreAccessibilityBlocked", isPlayStoreAccessibilityBlocked())
            )
            setEmbeddedBrowserFinder(
                dataObj.optBoolean("iabFinderEnabled", isEmbeddedBrowserFinderEnabled())
            )
            setEmbeddedBrowserSimulation(
                dataObj.optBoolean("iabFinderSimulation", isEmbeddedBrowserSimulation())
            )
            val importedIabMode = dataObj.optString("iabFinderMode", "")
            if (importedIabMode.isNotEmpty()) {
                setEmbeddedBrowserMode(importedIabMode)
            }

            // 29/10/2026 (B.101) — Tienda Play. Clave AUSENTE o con un valor que no se
            // reconoce = no se toca (un perfil guardado antes de la tienda no la abre ni la
            // cierra). Va ANTES de la lista blanca de abajo: el modo cambia lo que la tienda
            // aporta al DNS, y `setWhitelistModeEnabled` recarga el filtro con el modo nuevo
            // ya aplicado.
            PlayStoreManager.applyProfileMode(context, dataObj.optString("playStoreMode", ""))
            setPlayStoreOpenNoImages(
                dataObj.optBoolean("playStoreOpenNoImages", isPlayStoreOpenNoImagesEnabled())
            )
            setClassicStoreEnabled(
                dataObj.optBoolean("classicStoreEnabled", isClassicStoreEnabled())
            )

            // 9/9/2026 — la lista blanca (B.53). Igual que el resto: el valor por omisión
            // es el ACTUAL, así que un perfil viejo no mueve a un equipo de "simulación" a
            // "bloquear de verdad" ni al revés sin decirlo.
            setWhitelistModeEnabled(dataObj.optBoolean("whitelistEnabled", isWhitelistModeEnabled()))
            setWhitelistSimulation(dataObj.optBoolean("whitelistSimulation", isWhitelistSimulation()))
            setWhitelistSharedCdnAllowed(
                dataObj.optBoolean("whitelistSharedCdn", isWhitelistSharedCdnAllowed())
            )

            val perAppNetArr = dataObj.optJSONArray("perAppInternetBlocked")
            if (perAppNetArr != null) {
                val prefs = PrefsHelper.getMdmPrefs(context)
                val set = mutableSetOf<String>()
                for (i in 0 until perAppNetArr.length()) {
                    val pkg = perAppNetArr.optString(i, "").trim()
                    if (PerAppInternetBlockPolicy.isSupported(pkg)) {
                        set.add(pkg)
                    }
                }
                prefs.edit().putStringSet("per_app_internet_blocked", set).apply()
                com.ejemplo.locksuite.service.KosherVpnService.invalidatePerAppInternetCache()
                syncMeteredDataDisabledPackages()
            }

            // H-9 #2: aplicar primero los bloqueos por defecto de Waze/DiDi y DESPUÉS el estado
            // explícito del preset, para que `appWebViewModes` (p. ej. `com.waze=allow`) no sea pisado.
            if (applyDefaultWebViewBlocks) {
                applyDefaultProfileWebViewBlocks(clearManualUnblocks = true)
            }

            applyDeviceStateFromPreset(dataObj)

            com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
            com.ejemplo.locksuite.util.FirebaseDeviceSync.syncDeviceInfo(context)
            return true
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        }
    }

    /**
     * Traduce claves de restricción mal escritas en perfiles viejos a la constante real
     * de `UserManager`. Una clave que Android no conoce se acepta sin error y no hace
     * absolutamente nada — falla en silencio, que es lo peor posible para una restricción
     * de seguridad. Mapear en vez de ignorar deja funcionando los perfiles ya guardados.
     */
    private fun normalizeRestrictionKey(key: String): String = when (key) {
        // El panel escribía "no_apps_control"; la constante real es DISALLOW_APPS_CONTROL
        // == "no_control_apps".
        "no_apps_control" -> UserManager.DISALLOW_APPS_CONTROL
        else -> key
    }

    /**
     * Bloquea automáticamente el WebView de Waze y DiDi al activar cualquier perfil
     * (personalizado o maestro operativo). Persistido en `WebViewBlockManager` por paquete,
     * por lo que protege tanto si ya están instaladas como si se instalan más adelante.
     */
    private fun applyDefaultProfileWebViewBlocks(clearManualUnblocks: Boolean) {
        try {
            val prefs = PrefsHelper.getMdmPrefs(context)
            val edit = prefs.edit().putBoolean(KEY_PROFILE_AUTO_BLOCK_WAZE_DIDI, true)
            if (clearManualUnblocks) {
                for (pkg in WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES) {
                    edit.remove(KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX + pkg)
                    if (WebViewBlockManager.getAppMode(context, pkg) == EmbeddedBrowserDetector.APP_MODE_ALLOW) {
                        WebViewBlockManager.setAppMode(context, pkg, EmbeddedBrowserDetector.APP_MODE_INHERIT)
                    }
                }
            }
            edit.apply()

            val packagesToEnsure = if (clearManualUnblocks) {
                WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES
            } else {
                WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES.filterNot { pkg ->
                    prefs.getBoolean(KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX + pkg, false)
                }.toSet()
            }
            for (pkg in packagesToEnsure) {
                if (!WebViewBlockManager.isBlocked(context, pkg)) {
                    WebViewBlockManager.setBlocked(context, pkg, true)
                }
            }
            PlayStoreManager.releaseWebViewOwnership(context, packagesToEnsure)
            ClassicStorePolicyManager.releaseWebViewOwnership(context, packagesToEnsure)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "applyDefaultProfileWebViewBlocks: ${e.message}")
        }
    }

    /**
     * Aplica el estado del equipo que traiga el perfil: apps suspendidas, apps ocultas y
     * reglas DNS. Cada bloque se aplica **solo si la clave está presente** — una clave
     * ausente no se toca, que es la regla que ya rige para el resto del importador.
     *
     * ⚠️ **ES ADITIVO A PROPÓSITO: suspende y oculta lo que el perfil nombra, y NUNCA
     * des-suspende ni des-oculta nada.** No es una simplificación, es fallo-cerrado.
     *
     * La alternativa —"dejar el equipo exactamente igual que el de origen", o sea
     * también liberar lo que el perfil no nombra— parece más prolija y es peligrosa: un
     * perfil hecho en un equipo donde el navegador nunca se instaló no nombra al
     * navegador, y aplicarlo en otro equipo lo DESBLOQUEARÍA. Un perfil de configuración
     * puede cerrar cosas de más sin dañar a nadie; abrirlas de más deja un equipo sin
     * filtro y nadie se entera. Para liberar apps ya están la pantalla de aplicaciones y
     * el panel, donde se ve una por una lo que se está soltando.
     */
    private fun applyDeviceStateFromPreset(dataObj: org.json.JSONObject) {
        try {
            val appController = AppController(context)

            dataObj.optJSONArray("suspendedPackages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i, "")
                    if (pkg.isNotEmpty()) appController.suspendApp(pkg, true)
                }
            }
            dataObj.optJSONArray("hiddenPackages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i, "")
                    if (pkg.isNotEmpty()) appController.hideApp(pkg, true)
                }
            }
            dataObj.optJSONObject("dnsRules")?.let { rules ->
                val ruleManager = com.ejemplo.locksuite.LockSuiteApplication.domainRuleManager
                val keys = rules.keys()
                while (keys.hasNext()) {
                    val domain = keys.next()
                    // Un tipo de regla desconocido se SALTEA en vez de caer en un valor
                    // por omisión. Elegir uno sería adivinar entre "permitir" y
                    // "bloquear" — y las dos adivinanzas están mal: una abre algo que el
                    // administrador quería cerrado, la otra rompe algo que funcionaba.
                    val type = try {
                        com.ejemplo.locksuite.dns.RuleType.valueOf(rules.getString(domain))
                    } catch (e: Exception) {
                        android.util.Log.w("PolicyManager", "Regla DNS con tipo desconocido en el perfil: $domain")
                        null
                    }
                    if (type != null) {
                        val result = ruleManager.setRule(domain, type)
                        if (result is com.ejemplo.locksuite.dns.DomainRuleManager.RuleResult.Rejected) {
                            android.util.Log.w("PolicyManager", "Regla DNS del perfil salteada ($domain): ${result.reason}")
                        }
                    }
                }
            }
            for ((pkg, mode) in parseAppWebViewModesFromPreset(dataObj)) {
                setAppWebViewMode(pkg, mode)
            }
        } catch (e: Exception) {
            android.util.Log.e("PolicyManager", "No se pudo aplicar el estado del equipo del perfil: ${e.message}", e)
        }
    }

    // ─────────────────────────────────────────────
    // PERFILES MAESTROS DE ALTA (9/9/2026) — ver mdm/EnrollmentProfiles.kt
    // ─────────────────────────────────────────────

    /**
     * Aplica uno de los tres perfiles de alta que vienen dentro del APK.
     *
     * **Por qué pasa por `importPolicyPresetJson()` en vez de aplicar directo.** Aplicar
     * un perfil son ~50 llamadas con reglas propias (el valor por omisión es el actual,
     * las claves viejas se traducen, el estado del equipo es aditivo, hay que reencender
     * la VPN al final). Eso ya está escrito y probado en un solo lugar. Un segundo camino
     * "porque este perfil viene de adentro" se separaría del primero en la siguiente
     * sesión que toque uno de los dos — es el modo de falla que este proyecto ya pagó
     * cuatro veces. La firma HMAC de un perfil que nunca salió del equipo no protege de
     * nada, pero calcularla cuesta microsegundos y es el precio de tener UN camino.
     *
     * @return `false` si el id no existe o si el perfil no se pudo aplicar.
     */
    /**
     * @param graceDurationMs solo para el perfil de gracia (`LEVEL_GRACE`): cuánto dura
     *   el período antes de que el equipo se cierre solo. Se ignora en los demás.
     * @param graceTarget qué perfil se aplica cuando vence la gracia.
     */
    /**
     * @param incluirPostAlta `false` durante el aprovisionamiento por QR (B.61): omite
     *   las restricciones que impiden terminar el alta (agregar la cuenta de Google y
     *   fijar el idioma). Las aplica después `finishEnrollment()`.
     */
    @JvmOverloads
    fun applyMasterProfile(
        profileId: String?,
        graceDurationMs: Long = 0L,
        graceTarget: String = EnrollmentProfiles.LEVEL_STRICT,
        incluirPostAlta: Boolean = true
    ): Boolean {
        if (profileId == null || EnrollmentProfiles.buildData(profileId, incluirPostAlta) == null) {
            android.util.Log.w("PolicyManager", "Perfil maestro desconocido: $profileId")
            return false
        }
        // Aplicar CUALQUIER otro perfil cancela una gracia en curso, y hay que hacerlo
        // ANTES de aplicar. Si no, el equipo quedaría con las políticas del perfil nuevo y
        // un temporizador vivo del anterior, que a los dos días le aplicaría encima el
        // perfil de cierre sin que nadie lo pidiera. Es la misma clase de estado
        // fantasma que B.15 punto 3 ("se recordaba 'ya lo apliqué' en una variable") y
        // que costó el vaivén de "se suspenden y vuelven a aparecer".
        if (profileId != EnrollmentProfiles.LEVEL_GRACE &&
            GracePeriodManager.isActive(context)
        ) {
            GracePeriodManager.cancel(context, "reemplazado por el perfil '$profileId'")
        }
        // El vencimiento se anota ANTES de abrir el equipo (31/12/2026, B.173). Se hacía después, y si el
        // proceso moría en el medio —alcanzaba con apagar el celular— quedaba abierto y no se cerraba nunca.
        // Si aplicar la gracia falla, el vencimiento también queda: lo que haya llegado a abrirse se cierra.
        if (profileId == EnrollmentProfiles.LEVEL_GRACE && graceDurationMs > 0L) {
            GracePeriodManager.start(context, graceDurationMs, graceTarget)
        }
        return applyNoted(UnfinishedProfile(masterId = profileId, withPostEnrollment = incluirPostAlta))
    }

    private fun applyMaster(profileId: String, incluirPostAlta: Boolean): Boolean {
        val data = EnrollmentProfiles.buildData(profileId, incluirPostAlta) ?: return false
        return try {
            val rootObj = org.json.JSONObject()
            rootObj.put("presetName", EnrollmentProfiles.presetNameFor(profileId))
            rootObj.put("createdAt", System.currentTimeMillis())
            rootObj.put("version", 1)
            rootObj.put("data", data)
            rootObj.put("signature", computeHmacSha256(canonicalizeJson(data)))
            val applied = applyPreset(
                rootObj.toString(),
                applyDefaultWebViewBlocks = (profileId != EnrollmentProfiles.LEVEL_BASE)
            )
            if (applied) {
                // H-9 #4: Nivel 3 (base_minima) promete "sin bloqueo automático de WebView/IAB";
                // limpiar overrides restrictivos por app (`standard`/`strict`) para no dejar filtros activos.
                if (profileId == EnrollmentProfiles.LEVEL_BASE) {
                    for ((pkg, mode) in WebViewBlockManager.getAllAppModes(context)) {
                        if (mode == EmbeddedBrowserDetector.APP_MODE_STANDARD ||
                            mode == EmbeddedBrowserDetector.APP_MODE_STRICT
                        ) {
                            WebViewBlockManager.setAppMode(
                                context, pkg, EmbeddedBrowserDetector.APP_MODE_INHERIT
                            )
                        }
                    }
                }

                // Queda anotado cuál se aplicó y cuándo: el panel lo muestra, y es lo
                // primero que hay que mirar cuando un equipo "se comporta distinto a los
                // demás" sin que nadie recuerde cómo se lo dio de alta.
                PrefsHelper.getMdmPrefs(context).edit()
                    .putString("master_profile_id", profileId)
                    .putLong("master_profile_at", System.currentTimeMillis())
                    // B.61 — si el perfil se aplicó recortado por el alta, queda anotado
                    // qué falta. El panel lo lee para mostrar "Terminar alta", y el
                    // equipo lo necesita para saber qué aplicar después. Sin esta marca,
                    // un equipo dado de alta por QR se quedaría a mitad de camino para
                    // siempre y nadie lo notaría hasta que alguien agregara una cuenta.
                    .putBoolean(
                        "enrollment_pending",
                        !incluirPostAlta && EnrollmentProfiles.pendientesDeAlta(profileId).isNotEmpty()
                    )
                    .apply()
            }
            applied
        } catch (e: Exception) {
            android.util.Log.e("PolicyManager", "applyMasterProfile falló: ${e.message}", e)
            false
        }
    }

    /**
     * Aplica lo que el alta por QR dejó pendiente (B.61): las restricciones de
     * `EnrollmentProfiles.POST_ALTA` del perfil que se puso al enrolar.
     *
     * Se llama desde el panel, con el botón "Terminar alta", una vez que la cuenta de
     * Google está puesta y el idioma es el definitivo.
     *
     * @return `false` si no había nada pendiente o si no se sabe qué perfil se aplicó.
     */
    fun finishEnrollment(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (!prefs.getBoolean("enrollment_pending", false)) return false
        val profileId = getAppliedMasterProfileId()
        val pendientes = EnrollmentProfiles.pendientesDeAlta(profileId)
        if (pendientes.isEmpty()) {
            // Nada que aplicar, pero la marca estaba puesta: se limpia igual para que
            // el panel deje de ofrecer un botón que no hace nada (B.42).
            prefs.edit().putBoolean("enrollment_pending", false).apply()
            return false
        }
        var ok = true
        for (clave in pendientes) {
            try {
                // Misma ruta que usa importPolicyPresetJson: setRestriction() ya
                // guarda el estado, respeta la suspensión de LockSuite y aplica al
                // sistema. No se estrena un segundo camino para lo mismo.
                if (!setRestriction(clave, true)) ok = false
            } catch (e: Exception) {
                android.util.Log.e("PolicyManager", "finishEnrollment: falló $clave: ${e.message}", e)
                ok = false
            }
        }
        // La marca se levanta solo si TODAS se aplicaron. Si alguna falló, el botón
        // sigue estando: es preferible que el administrador lo toque dos veces a que
        // el panel diga que el alta terminó sobre un equipo que quedó a medias.
        if (ok) prefs.edit().putBoolean("enrollment_pending", false).apply()
        return ok
    }

    /** ¿El alta por QR dejó restricciones sin aplicar? Lo publica el panel. */
    fun isEnrollmentPending(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("enrollment_pending", false)

    /** Id del último perfil maestro aplicado, o cadena vacía si nunca se aplicó ninguno. */
    fun getAppliedMasterProfileId(): String =
        PrefsHelper.getMdmPrefs(context).getString("master_profile_id", "") ?: ""

    /** Cuándo se aplicó el último perfil maestro (epoch ms), o 0. */
    fun getAppliedMasterProfileAt(): Long =
        PrefsHelper.getMdmPrefs(context).getLong("master_profile_at", 0L)

    fun saveLocalPreset(presetName: String, jsonString: String) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val currentJson = prefs.getString("local_presets_map", "{}") ?: "{}"
        val obj = org.json.JSONObject(currentJson)
        obj.put(presetName, jsonString)
        prefs.edit().putString("local_presets_map", obj.toString()).apply()
    }

    fun getLocalPresets(): Map<String, String> {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val currentJson = prefs.getString("local_presets_map", "{}") ?: "{}"
        val obj = org.json.JSONObject(currentJson)
        val map = mutableMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            map[key] = obj.getString(key)
        }
        return map
    }

    fun deleteLocalPreset(presetName: String) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val currentJson = prefs.getString("local_presets_map", "{}") ?: "{}"
        val obj = org.json.JSONObject(currentJson)
        obj.remove(presetName)
        prefs.edit().putString("local_presets_map", obj.toString()).apply()
    }

    private fun canonicalizeJson(value: Any?): String {
        return when (value) {
            null, org.json.JSONObject.NULL -> "null"
            is org.json.JSONObject -> {
                val keys = mutableListOf<String>()
                val iter = value.keys()
                while (iter.hasNext()) {
                    keys.add(iter.next())
                }
                keys.sort()
                val parts = keys.map { key ->
                    val escapedKey = org.json.JSONObject.quote(key)
                    val canonicalValue = canonicalizeJson(value.get(key))
                    "$escapedKey:$canonicalValue"
                }
                "{" + parts.joinToString(",") + "}"
            }
            is org.json.JSONArray -> {
                val parts = mutableListOf<String>()
                for (i in 0 until value.length()) {
                    parts.add(canonicalizeJson(value.get(i)))
                }
                "[" + parts.joinToString(",") + "]"
            }
            is String -> org.json.JSONObject.quote(value)
            is Number, is Boolean -> value.toString()
            else -> org.json.JSONObject.quote(value.toString())
        }
    }

    private fun computeHmacSha256(data: String): String {
        return try {
            val secretKey = "LockSuiteMDM_Preset_HMAC_SecretKey_2026"
            val sha256Hmac = javax.crypto.Mac.getInstance("HmacSHA256")
            val secretKeySpec = javax.crypto.spec.SecretKeySpec(secretKey.toByteArray(Charsets.UTF_8), "HmacSHA256")
            sha256Hmac.init(secretKeySpec)
            val hash = sha256Hmac.doFinal(data.toByteArray(Charsets.UTF_8))
            hash.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            ""
        }
    }

    // ──────────────────────────────────────────────
    // PROTECCIÓN DEL SERVICIO DE ACCESIBILIDAD
    // ──────────────────────────────────────────────

    fun isAccessibilityProtectionEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("accessibility_protection_enabled", true)

    fun setAccessibilityProtection(enable: Boolean): Boolean {
        if (deferIfSuspended("accessibility_protection_enabled", enable)) return true
        val ok = applyAccessibilityProtection(enable)
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("accessibility_protection_enabled", enable).apply()
        return ok
    }

    // ──────────────────────────────────────────────
    // Sub-interruptores de "Protecciones de Accesibilidad"  (17/8/2026)
    //
    // Todos cuelgan del interruptor maestro `accessibility_protection_enabled`: si el
    // maestro está apagado, ninguno de estos hace nada. Van APAGADOS por defecto a
    // propósito — cada uno tiene un costo de comodidad para el usuario final, y quién
    // lo paga lo decide el administrador, no el código.
    //
    // Aclaración que hay que repetir cada vez que se toca esto: Android NO tiene
    // ninguna API para impedir que se desactive un servicio de accesibilidad. No existe
    // `DISALLOW_CONFIG_ACCESSIBILITY`, `setSecureSetting()` de Device Owner no acepta
    // `ENABLED_ACCESSIBILITY_SERVICES`, y volver a encenderlo por código necesita
    // `WRITE_SECURE_SETTINGS`, que un Device Owner no tiene. Es deliberado de Google:
    // si un MDM pudiera clavar un servicio de accesibilidad, cualquier spyware con
    // Device Owner también podría. Lo que sigue no cierra esa puerta — la hace lo
    // bastante molesta como para que no valga la pena cruzarla.
    // ──────────────────────────────────────────────

    /** Rebotar al usuario si entra al menú de Accesibilidad de Ajustes. */
    fun isAccBounceSettingsEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("acc_protect_bounce_settings", false)

    fun setAccBounceSettings(enable: Boolean): Boolean {
        if (deferIfSuspended("acc_protect_bounce_settings", enable)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("acc_protect_bounce_settings", enable).apply()
        return true
    }

    /**
     * Pide al Watchdog una revisión inmediata del estado de accesibilidad.
     *
     * Sin esto, los interruptores de abajo tardaban hasta 20 segundos en hacer efecto
     * (el ciclo del Watchdog). Quien los prueba toca el interruptor, mira el equipo, no
     * ve nada, y concluye que están rotos — que fue exactamente lo que pasó el 17/8.
     */
    private fun kickWatchdog() {
        try {
            com.ejemplo.locksuite.service.WatchdogForegroundService.requestImmediateCheck()
        } catch (e: Exception) {
            // El Watchdog puede no estar corriendo todavía; no es un error.
        }
    }

    /** Aviso insistente cada ~18 s mientras la accesibilidad esté apagada. */
    fun isAccNagEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("acc_protect_nag", false)

    fun setAccNag(enable: Boolean): Boolean {
        if (deferIfSuspended("acc_protect_nag", enable)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("acc_protect_nag", enable).apply()
        kickWatchdog()
        return true
    }

    /** Suspender TODAS las apps no críticas (no solo navegadores) mientras esté apagada. */
    fun isAccSuspendAllEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("acc_protect_suspend_all", false)

    fun setAccSuspendAll(enable: Boolean): Boolean {
        if (deferIfSuspended("acc_protect_suspend_all", enable)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("acc_protect_suspend_all", enable).apply()
        // El reconciliador decide y aplica: sabe combinar este interruptor con el del
        // arranque protegido y corrige contra el estado real de cada app. Acá no hay que
        // ordenar nada — ordenar por separado era justamente lo que hacía que los dos
        // mecanismos se pisaran. Ver util/AccessibilityEnforcer.kt.
        try {
            com.ejemplo.locksuite.util.AccessibilityEnforcer.reconcileNow(context)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "No se pudo reconciliar la suspensión: ${e.message}")
        }
        kickWatchdog()
        return true
    }

    // ──────────────────────────────────────────────
    // Arranque protegido  (ver util/BootGate.kt)
    // ──────────────────────────────────────────────

    /** Encendido por defecto: es el que tapa el hueco del reinicio. */
    fun isBootGateEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("boot_gate_enabled", true)

    fun setBootGateEnabled(enable: Boolean): Boolean {
        if (deferIfSuspended("boot_gate_enabled", enable)) return true
        com.ejemplo.locksuite.util.BootGate.setEnabled(context, enable)
        return true
    }

    /** Además del filtro de red, esperar a que la Accesibilidad esté activa. */
    fun isBootGateWaitAccessibilityEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("boot_gate_wait_accessibility", false)

    fun setBootGateWaitAccessibility(enable: Boolean): Boolean {
        if (deferIfSuspended("boot_gate_wait_accessibility", enable)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("boot_gate_wait_accessibility", enable).apply()
        return true
    }

    // ──────────────────────────────────────────────
    /**
     * Aplica la protección al sistema vía DevicePolicyManager.
     * Si enable=true, solo LockSuite puede tener un servicio de accesibilidad activo.
     * Si enable=false o null, cualquier servicio permitido por el usuario funciona.
     */
    fun applyAccessibilityProtection(enable: Boolean): Boolean {
        return try {
            val list = if (enable) listOf(context.packageName) else null
            dpm.setPermittedAccessibilityServices(adminComponent, list)
            android.util.Log.i("PolicyManager", "setPermittedAccessibilityServices: $list")
            true
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Error aplicando protección de accesibilidad: ${e.message}")
            false
        }
    }

    // ─────────────────────────────────────────────
    // PERSISTENCIA Y REAPLICACIÓN
    // ─────────────────────────────────────────────

    fun isRestrictionEnabled(restriction: String): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (restriction == UserManager.DISALLOW_CONFIG_PRIVATE_DNS && !prefs.contains(restriction)) {
            return true // Bloquear configuración de DNS privado por defecto para proteger el filtro
        }
        if (restriction == UserManager.DISALLOW_SET_WALLPAPER && !prefs.contains(restriction)) {
            return true // Bloquear cambio de fondo por defecto para evitar catálogo de fotos online (Punto E)
        }
        return prefs.getBoolean(restriction, false)
    }

    fun healRestrictedEssentialApps() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (prefs.getBoolean("essential_apps_healed_v2", false)) return
        val essentialApps = listOf(
            "com.sec.android.app.myfiles",
            "com.sec.android.app.voicenote",
            "com.google.android.apps.dynamite",
            "com.samsung.android.video"
        )
        for (pkg in essentialApps) {
            // Des-ocultar si quedó oculta
            try {
                if (dpm.isApplicationHidden(adminComponent, pkg)) {
                    AppUnhideGuard.unhideSafely(context, dpm, adminComponent, pkg)
                }
            } catch (e: Exception) { }
            prefs.edit().putBoolean("hide_$pkg", false).apply()

            // Des-suspender si quedó suspendida
            try {
                dpm.setPackagesSuspended(adminComponent, arrayOf(pkg), false)
            } catch (e: Exception) { }
            prefs.edit().putBoolean("suspend_$pkg", false).apply()
        }
        prefs.edit().putBoolean("essential_apps_healed_v2", true).apply()
    }

    /**
     * Auto-concede, desde el privilegio de Device Owner, los permisos PELIGROSOS que
     * la propia app declara, y los deja "administrado por tu organización" (el
     * usuario ve el switch deshabilitado en Ajustes y no los puede revocar).
     *
     * 9/9/2026 (B.55). Hoy el único permiso peligroso que LockSuite declara es
     * POST_NOTIFICATIONS (Android 13+): si el usuario lo niega, se quedan mudos el
     * aviso de accesibilidad caída (B.15) y las notificaciones del watchdog —un
     * silencio real. Auto-concederlo cierra ese hueco, y la iteración deja cubierto
     * de una vez cualquier permiso peligroso que se agregue en el futuro.
     *
     * ⚠️ setPermissionGrantState SOLO tiene efecto sobre permisos de RUNTIME
     * (peligrosos). Sobre un permiso normal o un app-op (SYSTEM_ALERT_WINDOW,
     * MANAGE_EXTERNAL_STORAGE, SCHEDULE_EXACT_ALARM, REQUEST_INSTALL_PACKAGES) es
     * un no-op: por eso el watchdog de alarma exacta (B.54) NO se arregla por acá,
     * se arregla declarando el permiso en el Manifest. Se itera y se intenta
     * conceder cada permiso declarado; los que no son de runtime se ignoran solos.
     * Idempotente y con guarda de una vez por proceso.
     */
    fun autoGrantDeclaredPermissions() {
        if (permissionsAutoGranted) return
        try {
            if (!dpm.isDeviceOwnerApp(context.packageName)) return
            val declared = try {
                context.packageManager
                    .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
                    .requestedPermissions
            } catch (e: Exception) { null } ?: return
            for (perm in declared) {
                val esPeligroso = try {
                    val info = context.packageManager.getPermissionInfo(perm, 0)
                    @Suppress("DEPRECATION")
                    val baseLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        info.protection
                    } else {
                        info.protectionLevel and android.content.pm.PermissionInfo.PROTECTION_MASK_BASE
                    }
                    baseLevel == android.content.pm.PermissionInfo.PROTECTION_DANGEROUS
                } catch (_: Exception) {
                    false
                }
                if (!esPeligroso) continue

                val estadoActual = try {
                    dpm.getPermissionGrantState(adminComponent, context.packageName, perm)
                } catch (_: Exception) {
                    null
                }
                if (!PolicyReconciler.esPermisoRuntimeAConceder(
                        esPeligroso = true,
                        grantStateActual = estadoActual,
                        estadoConcedido = DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                    )
                ) {
                    continue
                }
                try {
                    dpm.setPermissionGrantState(
                        adminComponent, context.packageName, perm,
                        DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                    )
                } catch (e: Exception) {
                    // Un permiso que no es de runtime devuelve false o tira: se ignora.
                }
            }
            permissionsAutoGranted = true
            android.util.Log.i("PolicyManager", "Permisos de runtime declarados auto-concedidos (Device Owner)")
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "autoGrantDeclaredPermissions: ${e.message}")
        }
    }

    /**
     * Auto-aprovisionamiento inicial al instalar LockSuite como Device Owner, sin requerir
     * que el administrador abra manualmente la app para activar servicios:
     *  - Concede permisos declarados y fija `PERMISSION_POLICY_AUTO_GRANT`.
     *  - Protege la Accesibilidad y la enciende en Ajustes si cuenta con `WRITE_SECURE_SETTINGS`.
     *  - Activa el filtro VPN DNS silenciosamente (`setVpnConfigBlocked(true)` + `KosherVpnService`),
     *    salvo que se indique `activateVpnBlock = false` (p. ej. alta QR con perfil específico).
     *
     * Idempotente y protegido para no pisar la configuración de equipos ya en producción que
     * actualizan a esta versión.
     */
    /**
     * Aplica en < 2 s el núcleo crítico de restricciones para builds con ROM Kosher integrada,
     * colocando `DISALLOW_FACTORY_RESET` en primer lugar para que `first_boot.sh` confirme el alta.
     */
    fun applyCriticalCoreNow(offlineMode: Boolean = false): Long {
        val t0 = android.os.SystemClock.elapsedRealtime()
        if (!dpm.isDeviceOwnerApp(context.packageName)) return 0L
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (prefs.getBoolean("locksuite_purged", false) || isLockSuiteSuspended()) return 0L

        val targetRestrictions =
            com.ejemplo.locksuite.provisioning.RomAutoEnroll.targetRomRestrictions(offlineMode = offlineMode)
        for (restriction in targetRestrictions) {
            when (restriction) {
                UserManager.DISALLOW_USER_SWITCH -> setUserSwitchBlocked(true)
                UserManager.DISALLOW_CONFIG_VPN -> {
                    if (offlineMode) {
                        setRestriction(UserManager.DISALLOW_CONFIG_VPN, true)
                    } else {
                        setVpnConfigBlocked(true)
                    }
                }
                else -> setRestriction(restriction, true)
            }
        }
        applySelfUserControlProtection(true)
        if (!offlineMode) {
            disablePrivateDns()
        }
        return android.os.SystemClock.elapsedRealtime() - t0
    }

    /**
     * Configura por defecto una ROM Kosher offline (p. ej. reproductor M36 Plus sin Wi-Fi):
     * permisos propios, protección de control del usuario y apagado de Accesibilidad agresiva,
     * BootGate, VPN y Tienda; las restricciones DPM exactas las fija [applyCriticalCoreNow]
     * (perfiles Kosher/Trabajo sin instalación de apps/APKs, más bloqueo completo de Wi-Fi).
     */
    fun applyOfflineRomDefaultsNow() {
        synchronized(initialProvisionLock) {
            try {
                if (!dpm.isDeviceOwnerApp(context.packageName)) return
                val prefs = PrefsHelper.getMdmPrefs(context)
                if (prefs.getBoolean("locksuite_purged", false) || isLockSuiteSuspended()) return

                permissionsAutoGranted = false
                autoGrantDeclaredPermissions()
                applySelfUserControlProtection(true)

                // Sin protecciones agresivas de Accesibilidad ni BootGate/VPN en modo offline
                prefs.edit()
                    .putBoolean("accessibility_protection_enabled", false)
                    .putBoolean("acc_protect_bounce_settings", false)
                    .putBoolean("acc_protect_nag", false)
                    .putBoolean("acc_protect_suspend_all", false)
                    .putBoolean("settings_evasion_enabled", false)
                    .putBoolean("boot_gate_enabled", false)
                    .putBoolean(KEY_INITIAL_AUTO_PROVISION, true)
                    .commit()
                try {
                    PlayStoreManager.setMode(context, PlayStoreCatalog.MODE_CLOSED)
                } catch (_: Exception) {}

                reapplyAllRestrictions()
                com.ejemplo.locksuite.diag.DiagLog.i(
                    "provision",
                    "Perfil inicial ROM Kosher offline aplicado (sin instalación bloqueada, con Wi-Fi bloqueado, sin VPN/BootGate/Accesibilidad agresiva)"
                )
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "applyOfflineRomDefaultsNow: ${e.message}")
            }
        }
    }

    @JvmOverloads
    fun ensureInitialAutoProvisioning(activateVpnBlock: Boolean = true) {
        val effectiveVpn = activateVpnBlock && !com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
        synchronized(initialProvisionLock) {
            try {
                if (!dpm.isDeviceOwnerApp(context.packageName)) return
                val prefs = PrefsHelper.getMdmPrefs(context)
                if (prefs.getBoolean("locksuite_purged", false) || isLockSuiteSuspended()) return
                if (prefs.getBoolean(KEY_INITIAL_AUTO_PROVISION, false)) return

                val alreadyConfigured = com.ejemplo.locksuite.security.PinManager.isPinConfigured(context) ||
                    prefs.contains(UserManager.DISALLOW_CONFIG_VPN) ||
                    prefs.contains("master_profile_id")
                if (alreadyConfigured) {
                    permissionsAutoGranted = false
                    autoGrantDeclaredPermissions()
                    applySelfUserControlProtection(true)
                    prefs.edit().putBoolean(KEY_INITIAL_AUTO_PROVISION, true).commit()
                    return
                }

                permissionsAutoGranted = false
                autoGrantDeclaredPermissions()
                applySelfUserControlProtection(true)

                if (!prefs.contains("accessibility_protection_enabled")) {
                    prefs.edit().putBoolean("accessibility_protection_enabled", true).commit()
                }
                if (isAccessibilityProtectionEnabled()) {
                    applyAccessibilityProtection(true)
                }
                com.ejemplo.locksuite.util.AccessibilityZombieHealer.reEnableIfPermitted(
                    context,
                    allowBeforePin = true
                )

                if (effectiveVpn) {
                    setVpnConfigBlocked(true)
                    com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context, force = true)
                }

                prefs.edit().putBoolean(KEY_INITIAL_AUTO_PROVISION, true).commit()
                com.ejemplo.locksuite.diag.DiagLog.i(
                    "provision",
                    "Auto-aprovisionamiento inicial completado (permisos + accesibilidad + VPN=$effectiveVpn)"
                )
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "ensureInitialAutoProvisioning: ${e.message}")
            }
        }
    }

    fun reapplyAllRestrictions() {
        synchronized(policyLifecycleLock) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (prefs.getBoolean("locksuite_purged", false)) {
            android.util.Log.i("PolicyManager", "LockSuite purgado: omitiendo reapplyAllRestrictions")
            return
        }
        // Mientras LockSuite está suspendido nadie vuelve a aplicar nada: ni el
        // arranque, ni el Watchdog de 15 min, ni un comando del panel. La única
        // forma de volver a aplicar es quitar la suspensión, que llama a esta
        // misma función después de bajar la marca.
        if (isLockSuiteSuspended()) {
            android.util.Log.i("PolicyManager", "LockSuite suspendido: omitiendo reapplyAllRestrictions")
            return
        }

        // 19/11/2026 (B.125, T2.5): cronómetro por bloques. En un equipo lento esta función
        // tarda 15–20 s por pasada y nunca se supo QUÉ bloque es el pesado. Solo se escribe en el
        // registro si la pasada pasa de 30 s; con eso la próxima optimización se hace con datos.
        val timer = com.ejemplo.locksuite.util.StepTimer { android.os.SystemClock.elapsedRealtime() }

        // 9/9/2026 (B.55) — asegurar los permisos peligrosos propios (hoy
        // POST_NOTIFICATIONS) para que el usuario no pueda dejar mudo el aviso de
        // accesibilidad caída. Guarda interna de una vez por proceso: barato.
        autoGrantDeclaredPermissions()
        ensureInitialAutoProvisioning()

        // Auto-curación de apps esenciales/libres (Archivos, Grabadora, Google Chat, Video)
        healRestrictedEssentialApps()
        syncSafeShoppingComponents()
        safely { LauncherIconsManager.syncAll(context) }
        safely { WhatsAppMediaCleaner.sync(context) }
        safely { VideoViewStubInstaller.apply(context, isWhatsAppExternalVideoBlocked()) }
        timer.mark("permisos y auto-curación")

        if (prefs.getBoolean("locksuite_purged", false) || isLockSuiteSuspended()) return

        val restrictions = listOf(
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_UNINSTALL_APPS,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_USER_SWITCH,
            UserManager.DISALLOW_MODIFY_ACCOUNTS,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserManager.DISALLOW_CONFIG_WIFI,
            UserManager.DISALLOW_NETWORK_RESET,
            "no_config_mobile_networks",
            UserManager.DISALLOW_ADJUST_VOLUME,
            UserManager.DISALLOW_APPS_CONTROL,
            UserManager.DISALLOW_BLUETOOTH,
            UserManager.DISALLOW_BLUETOOTH_SHARING,
            UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA,
            UserManager.DISALLOW_CONFIG_TETHERING,
            UserManager.DISALLOW_CONFIG_VPN,
            // 18/8/2026: sin esto, cambiar el idioma del equipo evade cualquier filtro
            // que dependa de leer texto de la pantalla. Ver setLocaleChangeBlocked().
            UserManager.DISALLOW_CONFIG_LOCALE,
            // ⚠️ BUG ENCONTRADO EL 2/9/2026 CON UN CHEQUEO AUTOMÁTICO DE SIMETRÍA.
            //
            // `DISALLOW_CONFIG_DATE_TIME` estaba en `liftAllForSuspension()` y en
            // `clearAllRestrictions()` (las dos se lo agregaron el 1/9) pero NO acá. O sea
            // que era una restricción que el proyecto sabía levantar y limpiar, pero **no
            // sabía volver a aplicar después de un reinicio**: si alguna vez quedaba
            // activada, desaparecía sola al bootear, en silencio.
            //
            // Hasta el 2/9 era inofensivo porque nada la activaba (B.10 la tiene como "no
            // implementada"). Pero al sumarla al perfil exportable pasó a ser activable, y
            // ahí la asimetría se vuelve un bug real: aplicás un perfil, el equipo bloquea
            // la fecha, reiniciás, y el bloqueo se fue sin que nada lo diga. Se completa
            // acá para que las cuatro listas —aplicar, suspender, purgar y perfil— digan lo
            // mismo. Es exactamente el mismo defecto que S-3 y P-3, encontrado esta vez
            // antes de que costara una sesión de diagnóstico.
            UserManager.DISALLOW_CONFIG_DATE_TIME
        )

        // Las del registro declarativo se suman acá, así una restricción nueva sobrevive a
        // un reinicio sin que nadie tenga que acordarse de agregarla a esta lista también.
        // Ver mdm/PolicySpec.kt.
        val todas = (restrictions + PolicySpec.EXTRA_RESTRICTIONS.map { it.restriction } + ROM_EXTRA_RESTRICTIONS).distinct()

        try {
            TempInstallWindowManager.checkAndExpire(context)
        } catch (_: Exception) {}
        val isInstallInProgress = PrefsHelper.getMdmPrefs(context).getBoolean("mdm_install_in_progress", false)
        val isTempInstallActive = TempInstallWindowManager.isActive(context)

        // 22/9/2026 — migración de la doble fuente de verdad de "bloquear instalación"
        // (ver importPolicyPresetJson): un equipo al que un perfil le dejó
        // `no_install_apps = true` sin haber tocado nunca el interruptor, adopta ese
        // bloqueo como del interruptor. Si no, refreshInstallRestriction() de abajo lo
        // sacaría, que es justo el bug.
        run {
            val p = PrefsHelper.getMdmPrefs(context)
            if (!p.contains("install_apps_blocked_admin") &&
                p.getBoolean(UserManager.DISALLOW_INSTALL_APPS, false)
            ) {
                p.edit().putBoolean("install_apps_blocked_admin", true).apply()
            }
        }

        // ── COMPARAR ANTES DE ESCRIBIR (27/9/2026, batería) ─────────────────────────────
        //
        // Hasta hoy esta función ORDENABA todo de nuevo en cada vuelta (cada 15 min, en cada
        // arranque y en cada arranque del proceso), estuviera puesto o no. Y en el sistema
        // ninguna de esas órdenes es gratis aunque no cambie nada: en Android 13 cada
        // `addUserRestriction` reescribía `device_policies.xml` con fsync y manda dos
        // broadcasts a todas las apps que escuchan cambios de políticas; en Android 14+
        // reescribe `device_policy_state.xml`. Eran 20 a 40 por vuelta. Ahora se lee UNA vez
        // lo que el sistema tiene puesto y se escribe solo lo que falta. La corrección sigue
        // siendo la misma llamada de antes, así que la auto-reparación no pierde nada — lo
        // único que cambia es que no se escribe cuando no hay nada que reparar. El detalle,
        // y por qué se piden las dos lecturas (la del admin y la efectiva), en
        // mdm/PolicyReconciler.kt.
        val reales = leerRestriccionesReales()

        if (prefs.getBoolean("locksuite_purged", false) || isLockSuiteSuspended()) return

        todas.forEach { restriction ->
            // La de instalación la decide refreshInstallRestriction() al final de esta
            // función (nativa o "programática" según haya apps permitidas). Aplicarla acá
            // también la ponía y la sacaba en la misma vuelta.
            if (restriction == UserManager.DISALLOW_INSTALL_APPS) return@forEach
            if (restriction == UserManager.DISALLOW_UNINSTALL_APPS && AppController.isUninstallInFlight(context)) {
                return@forEach
            }
            if ((isInstallInProgress || isTempInstallActive) &&
                (restriction == UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        restriction == UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY))
            ) {
                return@forEach
            }
            if (restriction == UserManager.DISALLOW_CONFIG_VPN && isTemporaryVpnUnlockActive()) {
                return@forEach
            }
            if (restriction == UserManager.DISALLOW_DEBUGGING_FEATURES && isTemporaryDebuggingUnlockActive()) {
                return@forEach
            }
            if (PolicyReconciler.hayQueAplicar(
                    isRestrictionEnabled(restriction),
                    reales.puestaPorNosotros(restriction),
                    reales.efectiva(restriction)
                )
            ) {
                try {
                    dpm.addUserRestriction(adminComponent, restriction)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        val userSwitchBlocked = isUserSwitchBlocked()
        PROFILE_CREATION_RESTRICTIONS.forEach { restriction ->
            if (PolicyReconciler.hayQueAplicar(
                    userSwitchBlocked,
                    reales.puestaPorNosotros(restriction),
                    reales.efectiva(restriction)
                )
            ) {
                try {
                    dpm.addUserRestriction(adminComponent, restriction)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        // Bloquear desinstalación de LockSuite a nivel de sistema (H6).
        // 27/9: solo si no está bloqueada ya (cada llamada reescribía package-restrictions.xml).
        run {
            val yaBloqueada = try {
                dpm.isUninstallBlocked(adminComponent, context.packageName)
            } catch (e: Exception) {
                false
            }
            if (!yaBloqueada) {
                try {
                    dpm.setUninstallBlocked(adminComponent, context.packageName, true)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        applySelfUserControlProtection(true)

        timer.mark("restricciones")

        // Hardware settings.
        // 27/9: cámara y captura de pantalla tienen lectura pública: se escriben solo si el
        // sistema no las tiene. Barra de estado y bloqueo de pantalla no tienen forma pública
        // de leerse, así que siguen como antes (y solo cuando están encendidas).
        if (isCameraDisabled()) {
            val yaDeshabilitada = try {
                dpm.getCameraDisabled(adminComponent) &&
                    // Desde Android 14 la cámara se apaga con la restricción "no_camera"
                    // (DISALLOW_CAMERA, que en el SDK es oculta: por eso el literal). Se pide
                    // además que RIJA, con el mismo criterio que las restricciones de arriba
                    // (si no rige, la llamada de siempre fuerza la re-sincronización). En
                    // algunas versiones de Android 14 el getter lee otro lugar y da siempre
                    // false: ahí se sigue escribiendo como antes.
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                        reales.efectiva("no_camera") == true)
            } catch (e: Exception) {
                false
            }
            if (!yaDeshabilitada) setCameraDisabled(true)
        }
        if (isKeyguardDisabled()) {
            setKeyguardDisabled(true)
        }
        if (isStatusBarDisabled()) {
            setStatusBarDisabled(true)
        }
        if (isScreenCaptureBlocked()) {
            val yaBloqueada = try {
                dpm.getScreenCaptureDisabled(adminComponent)
            } catch (e: Exception) {
                false
            }
            if (!yaBloqueada) setScreenCaptureBlocked(true)
        }
        if (isKosherLauncherEnabled()) {
            setKosherLauncherEnabled(true, openImmediately = false) // No interrumpir al usuario al re-aplicar políticas
        } else {
            setKosherLauncherComponentEnabled(false)
        }

        // Kiosco real del SO. Se reaplica SIEMPRE (con el valor que corresponda), no solo
        // cuando está encendido: la lista blanca de Lock Task es estado del sistema, no una
        // preferencia nuestra, y si quedó puesta con el interruptor apagado el equipo
        // seguiría anclado sin que el panel lo muestre. Ver applyKioskLockTask().
        applyKioskLockTask(isKioskLockTaskEnabled())
        com.ejemplo.locksuite.util.ManagedServiceStarter.syncRunningServices()



        timer.mark("hardware y kiosco")

        // Reforzar la designacion de Always-on VPN si la restriccion de VPN esta
        // activa. La restriccion DISALLOW_CONFIG_VPN ya se reaplica arriba en el forEach
        // generico, pero eso no reconfigura el Always-on de DevicePolicyManager en si (es
        // un ajuste de sistema aparte que Android no reasigna solo). Sin esto, si por
        // cualquier motivo el sistema perdiera esa configuracion (reset de OEM, etc.)
        // mientras la preferencia sigue guardada como activa, el dispositivo quedaria con
        // el filtro nominalmente "activo" pero sin la designacion Always-on real detras.
        // Al llamarse tambien desde WatchdogWorker cada 15 min, esto ademas propaga solo
        // un futuro cambio de este bloque a dispositivos ya aprovisionados sin necesitar
        // re-tocar el switch a mano.
        //
        // 27/9/2026: se compara antes de escribir (ver reafirmarVpnPermanente). La
        // restricción DISALLOW_CONFIG_VPN en sí ya la aseguró el bucle de arriba, que es lo
        // que antes volvía a hacer setVpnConfigBlocked(true) por segunda vez en la vuelta.
        if (isRestrictionEnabled(UserManager.DISALLOW_CONFIG_VPN) &&
            !com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
        ) {
            reafirmarVpnPermanente()
        }

        // Aplicar proxy de bloqueo de internet si está activado
        if (isInternetBlocked()) {
            if (!com.ejemplo.locksuite.util.BootGate.isGateProxyPresent(context)) {
                setInternetBlocked(true)
            }
        } else {
            com.ejemplo.locksuite.util.BootGate.healStuckProxy(context, "reapplyAllRestrictions")
        }

        timer.mark("vpn y proxy")

        if (prefs.getBoolean("locksuite_purged", false) || isLockSuiteSuspended()) return

        // Ocultar/suspender Google Play Store si corresponde y no hay actualización/ventana temporal
        val appController = AppController(context)
        val isPlayUpdateOpen = try {
            com.ejemplo.locksuite.util.UpdateFlowManager.mustKeepPlayStoreOpen(context) ||
                com.ejemplo.locksuite.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)
        } catch (_: Exception) {
            false
        }
        // BUG CORREGIDO (16/8/2026): este bloque no miraba "mdm_install_in_progress".
        // El Watchdog corre cada 15 minutos y el flujo de actualización dura hasta
        // 10, así que se pisaban: el Watchdog volvía a suspender Play Store con la
        // descarga a medias, Android mostraba "aplicación en pausa" debajo del
        // overlay negro, la automatización ya no encontraba ningún botón y la
        // pantalla quedaba trabada hasta el watchdog de 10 minutos.
        if (!isInstallInProgress && !isTempInstallActive && !isPlayUpdateOpen) {
            if (isPlayStoreOpenNoImagesEffective()) {
                ensurePlayStoreVisibleForOpenMode()
            } else {
                val shouldHidePlayStore = prefs.getBoolean("hide_com.android.vending", false)
                val playStoreHidden = if (shouldHidePlayStore) {
                    try {
                        val yaOculta = try {
                            dpm.isApplicationHidden(adminComponent, "com.android.vending")
                        } catch (_: Exception) {
                            false
                        }
                        if (!yaOculta) {
                            appController.hideApp("com.android.vending", true)
                        } else {
                            true
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                        false
                    }
                } else {
                    false
                }
                val shouldSuspendPlayStore = prefs.getBoolean("suspend_com.android.vending", prefs.getBoolean("install_apps_blocked_admin", false))
                if (!playStoreHidden || !shouldSuspendPlayStore) {
                    try {
                        val yaSuspendida = try {
                            appController.isAppSuspended("com.android.vending")
                        } catch (_: Exception) {
                            !shouldSuspendPlayStore
                        }
                        if (yaSuspendida != shouldSuspendPlayStore) {
                            appController.suspendApp("com.android.vending", shouldSuspendPlayStore)
                            android.util.Log.i("PolicyManager", "reapplyAllRestrictions: Google Play Store estado de suspensión aplicado ($shouldSuspendPlayStore)")
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
        }

        timer.mark("suspender Play Store")

        if (prefs.getBoolean("locksuite_purged", false) || isLockSuiteSuspended()) return

        // ── Lista blanca: reconciliar las apps prohibidas (8/9/2026) ──
        //
        // Va acá, dentro del re-aplicado general, por la lección de B.11 punto 2: la
        // preferencia `hide_<paquete>` NO se reconstruía en ningún lado, así que
        // cualquier cosa que des-ocultara una app la dejaba visible para siempre
        // mientras el panel seguía mostrándola como oculta. Las decisiones de la lista
        // blanca tienen exactamente ese modo de falla, y encima `reapplyAllRestrictions()`
        // corre cada 15 minutos desde el Watchdog: sin esto, una app prohibida vuelve a
        // aparecer al primer reinicio y nadie se entera.
        //
        // Reconcilia (compara y corrige solo lo que difiere) en vez de ordenar: es el
        // mismo patrón de AppController.reconcileEmergencySuspend(), y es lo que lo hace
        // barato de correr cada 15 minutos.
        try {
            val corregidas = WhitelistManager(context).reconcileApps()
            if (corregidas > 0) {
                android.util.Log.i("PolicyManager", "Lista blanca: $corregidas app(s) reconciliadas")
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        timer.mark("lista blanca")

        // ── Tienda Play (B.101): pausar lo que la tienda instaló y ya no ofrece ──
        //
        // Mismo motivo que la lista blanca de arriba: una pausa (suspensión) que algo
        // deshizo —un reinicio, una restauración, el administrador— tiene que volver sola.
        // También deja "sin web" las apps con ese acceso y rearma la lista del kiosco.
        try {
            PlayStoreManager.reconcile(context)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Tienda Play: reconcile falló: ${e.message}")
        }
        try {
            ClassicStorePolicyManager.reconcile(context)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Tienda clásica: reconcile falló: ${e.message}")
        }
        if (PrefsHelper.getMdmPrefs(context).getBoolean(KEY_PROFILE_AUTO_BLOCK_WAZE_DIDI, false)) {
            applyDefaultProfileWebViewBlocks(clearManualUnblocks = false)
        }
        try {
            syncMeteredDataDisabledPackages()
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Datos medidos bloqueados: sync falló: ${e.message}")
        }
        com.ejemplo.locksuite.service.KosherVpnService.invalidatePerAppInternetCache()

        timer.mark("tiendas")

        // Aplicar FRP si está activado.
        // 27/9/2026: solo si no está ya puesta por la misma vía. Cada llamada guardaba la
        // política Y le mandaba un broadcast a Play Services (dos en la vía vieja), cada
        // 15 minutos. Ver frpYaAplicada() y PolicyReconciler.frpAlDia().
        if (isFrpEnabled()) {
            val cuentas = frpCuentasFinales(getFrpAccounts(), useDefaultFrp(), true)
            if (!frpYaAplicada(cuentas, reales)) {
                setFrpPolicy(getFrpAccounts(), useDefaultFrp(), true)
            }
        }

        // Reforzar el endurecimiento Knox (Samsung) de reset y flasheo tras reinicio.
        // El DISALLOW_FACTORY_RESET generico ya se reaplico arriba en el forEach; esto
        // solo repite la parte especifica de Knox, que no vive en ese listOf() porque
        // no es una UserManager restriction.
        if (isRestrictionEnabled(UserManager.DISALLOW_FACTORY_RESET)) {
            KnoxHardening.setFactoryResetBlocked(context, true)
        }

        timer.mark("FRP y Knox")

        // Consumo único tras reanudar si blockPopularNonKosher se activó durante suspensión (B.48)
        if (prefs.getBoolean(KEY_POPULAR_NON_KOSHER_PENDING_APPLY, false)) {
            prefs.edit().remove(KEY_POPULAR_NON_KOSHER_PENDING_APPLY).commit()
            if (isBlockPopularNonKosherEnabled()) {
                setBlockPopularNonKosher(true)
            }
        }

        // Suspender todos los navegadores independientes instalados si la política está activa
        if (areBrowsersSuspended()) {
            setBrowsersSuspended(true, fromWatchdog = prefs.getBoolean("browsers_suspended_by_watchdog", false))
        }

        // Suspender Android System WebView si la política está activa
        if (isSystemWebViewSuspended()) {
            setSystemWebViewSuspended(true)
        }

        // Aplicar políticas gestionadas de Google Chrome por Device Owner (B.161)
        try {
            syncChromeManagedRestrictions()
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "syncChromeManagedRestrictions falló: ${e.message}")
        }

        timer.mark("navegadores y WebView")

        // Re-aplicar suspensiones individuales de aplicaciones (solo si están suspendidas explícitamente).
        // Igual que arriba: la app que se está actualizando queda exenta mientras
        // dure el flujo, o el Watchdog la suspendería en plena instalación.
        //
        // 27/9/2026 (batería): se enumeran los paquetes con UNA llamada y sin nada más.
        // Antes esto usaba `getUserApps()`, que es la lista para MOSTRAR: por cada app
        // instalada (200-400 contando las del sistema) cargaba su nombre desde sus recursos y
        // hacía 3-4 llamadas al sistema (¿tiene ícono?, ¿está oculta?, ¿está suspendida?)…
        // para después usar solo el nombre del paquete y `isCritical`. Mismas apps, mismas
        // decisiones (salvo que ahora entran también las que no se les podía leer el nombre,
        // que antes se salteaban). Y la suspensión se lee de los flags que ya vienen en la
        // enumeración: si ya está suspendida, no se vuelve a pedir.
        val updatingPkgNow = prefs.getString("updating_package", null)
        // Mismos flags que getUserApps(): con MATCH_UNINSTALLED_PACKAGES entran también las
        // apps ocultas (setApplicationHidden), que sin él no aparecen.
        val instaladas = try {
            context.packageManager.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
        for (info in instaladas) {
            val pkg = info.packageName
            if (pkg != "com.android.vending" &&
                pkg != updatingPkgNow &&
                !appController.isCritical(pkg)) {
                // ARREGLO 1/9/2026 (S-2): el ocultamiento va PRIMERO y antes faltaba
                // entero. liftAllForSuspension() des-oculta todas las apps, y al reanudar
                // nadie las volvía a ocultar: `hide_<paquete>` no se leía en ningún lado
                // salvo para Play Store. O sea que suspender y reanudar dejaba las apps
                // ocultas visibles PARA SIEMPRE, con el panel diciendo lo contrario.
                //
                // El orden importa: hideApp(pkg, true) deshabilita el paquete, y
                // suspenderlo después no aporta nada; además hideApp(pkg, false) ya
                // re-suspende solo si corresponde. Por eso: primero ocultar, y suspender
                // solo si NO quedó oculta.
                val debeOcultarse = prefs.getBoolean("hide_$pkg", false)
                if (debeOcultarse) {
                    val yaOculta = try {
                        dpm.isApplicationHidden(adminComponent, pkg)
                    } catch (_: Exception) {
                        false
                    }
                    if (!yaOculta) {
                        appController.hideApp(pkg, true)
                    }
                    continue
                }

                val defaultSuspended = AppController.DEFAULT_BLOCKED_PACKAGES.contains(pkg)
                val isIndividuallySuspended = if (!prefs.contains("suspend_$pkg") && defaultSuspended) {
                    true
                } else {
                    prefs.getBoolean("suspend_$pkg", false)
                }
                // 27/9: si los flags de la enumeración ya dicen "suspendida", no se pide de
                // nuevo: suspendApp() lo habría comprobado con otra llamada al sistema
                // (isPackageSuspended, que mira lo mismo que este flag) y no habría tocado el
                // sistema. Lo único que sí hacía en ese caso era dejar anotada la preferencia
                // `suspend_<paquete>` (importa para las de DEFAULT_BLOCKED_PACKAGES, que
                // pueden estar suspendidas sin la preferencia escrita): eso se sigue haciendo
                // acá, y solo si falta.
                if (isIndividuallySuspended) {
                    if ((info.flags and AppController.FLAG_SUSPENDED) == 0) {
                        appController.suspendApp(pkg, true)
                    } else if (!appController.isPartialBlockOnly(pkg) &&
                        !prefs.getBoolean("suspend_$pkg", false)
                    ) {
                        prefs.edit().putBoolean("suspend_$pkg", true).apply()
                    }
                }
            }
        }

        timer.mark("recorrido de apps")

        // Stubs de Android Auto (B.88). El bucle de arriba ya no los toca (cuentan como
        // críticos), pero eso solo impide ocultarlos DE ACÁ EN ADELANTE. Si uno quedó oculto
        // o suspendido de antes —por ejemplo, se instaló con una versión de LockSuite que
        // todavía no lo reconocía y PackageReceiver lo ocultó—, se deshace acá. Sin esto
        // Android Auto lo ve como "no instalada" y vuelve a pedir "Descargar".
        try {
            val corregidos = AndroidAutoStubs.asegurarVisibles(context, dpm, adminComponent)
            if (corregidos > 0) {
                android.util.Log.i("PolicyManager", "Stubs de Android Auto: $corregidos corrección(es) de visibilidad")
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Re-aplicar restricciones de instalación
        refreshInstallRestriction()

        // Re-aplicar protección del servicio de accesibilidad.
        // 27/9: solo si la lista permitida no es ya "solo LockSuite" (en Android 13 cada
        // llamada guarda device_policies.xml y avisa a todo el sistema).
        if (isAccessibilityProtectionEnabled()) {
            val permitidos = try {
                dpm.getPermittedAccessibilityServices(adminComponent)
            } catch (e: Exception) {
                null
            }
            if (!PolicyReconciler.mismoConjunto(permitidos, listOf(context.packageName))) {
                applyAccessibilityProtection(true)
            }
        }
        // Re-aplicar marca de agua configurable si está habilitada
        if (WatermarkConfig.isEnabled(context)) {
            safely { com.ejemplo.locksuite.service.WatermarkService.refresh(context) }
        }
        timer.mark("instalación y accesibilidad")
        if (timer.totalMs() > 30_000L) {
            com.ejemplo.locksuite.diag.DiagLog.w(
                "reapply",
                "reapplyAllRestrictions pasó de 30 s (${timer.totalMs() / 1000} s). Por bloque: ${timer.summary()}"
            )
        }
        }
    }

    /**
     * La VPN permanente (Always-on) tiene que ser LockSuite, sin lockdown. Se compara antes
     * de escribir (27/9/2026): en el caso normal ya lo es, y la escritura hacía pasar al
     * sistema por la configuración de la VPN, el registro y la notificación de Always-on
     * cada 15 minutos. Si el sistema la perdió (reset de fabricante, etc.) se vuelve a
     * poner exactamente como lo hacía `setVpnConfigBlocked(true)`.
     *
     * Ojo con un efecto lateral de la escritura vieja: si la VPN estaba caída, el sistema
     * además intentaba arrancarla (`startAlwaysOnVpn`). Eso no se pierde: lo cubren
     * `BootReceiver.ensureVpnRunning()`, que el WatchdogWorker llama justo después de esta
     * función, y el ciclo de 20 s de WatchdogForegroundService (con reintento forzado cada
     * 5 min y el chequeo de salud del túnel).
     */
    private fun reafirmarVpnPermanente() {
        val actual = try {
            dpm.getAlwaysOnVpnPackage(adminComponent)
        } catch (e: Exception) {
            null
        }
        val lockdown: Boolean? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                dpm.isAlwaysOnVpnLockdownEnabled(adminComponent)
            } catch (e: Exception) {
                null
            }
        } else {
            null
        }
        if (!PolicyReconciler.vpnPermanenteAlDia(actual, lockdown, context.packageName)) {
            try {
                // lockdown SIEMPRE false: ver el comentario largo de setVpnConfigBlocked y B.4.
                dpm.setAlwaysOnVpnPackage(adminComponent, context.packageName, false)
                android.util.Log.i("PolicyManager", "Always-on VPN reafirmada (lockdown=false) sobre ${context.packageName}")
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "No se pudo configurar Always-on VPN: ${e.message}")
            }
        }
        disablePrivateDns()
    }

    /**
     * ¿La política de FRP que pide LockSuite ya está puesta? (27/9/2026) Lee lo mismo que
     * escribe `setFrpPolicy()`: la API oficial (Android 11+) o, si esa no existe o la ROM no
     * la soporta, las restricciones de Play Services. La decisión vive en
     * `PolicyReconciler.frpAlDia()`, con banco de pruebas.
     */
    private fun frpYaAplicada(cuentas: List<String>, reales: RestriccionesReales): Boolean {
        return try {
            val endurecimiento = reales.yaPuesta(UserManager.DISALLOW_FACTORY_RESET) &&
                reales.yaPuesta(UserManager.DISALLOW_SAFE_BOOT)
            val oficial: PolicyReconciler.FrpOficial =
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    PolicyReconciler.FrpOficial.SinApi
                } else {
                    try {
                        val p = dpm.getFactoryResetProtectionPolicy(adminComponent)
                        if (p == null) {
                            PolicyReconciler.FrpOficial.SinPolitica
                        } else {
                            PolicyReconciler.FrpOficial.Politica(
                                p.isFactoryResetProtectionEnabled,
                                p.factoryResetProtectionAccounts.toSet()
                            )
                        }
                    } catch (e: UnsupportedOperationException) {
                        PolicyReconciler.FrpOficial.NoSoportada
                    }
                }
            val vieja = if (oficial is PolicyReconciler.FrpOficial.SinApi ||
                oficial is PolicyReconciler.FrpOficial.NoSoportada
            ) {
                val b = dpm.getApplicationRestrictions(adminComponent, GOOGLE_PLAY_SERVICES_PACKAGE)
                PolicyReconciler.FrpVieja(
                    cuentasPorClave = LEGACY_FRP_ACCOUNT_KEYS.map { k -> b.getStringArray(k)?.toSet() },
                    habilitada = b.getBoolean("factoryResetProtectionEnabled", false),
                    adminDeshabilitado = b.getBoolean("disableFactoryResetProtectionAdmin", true)
                )
            } else {
                null
            }
            PolicyReconciler.frpAlDia(cuentas.toSet(), endurecimiento, oficial, vieja)
        } catch (e: Exception) {
            // Ante la duda, se aplica: es la escritura de siempre.
            false
        }
    }

    // ─────────────────────────────────────────────
    // SUSPENSIÓN TEMPORAL DE LOCKSUITE
    //
    // "Suspender" deja el equipo exactamente como si LockSuite no estuviera
    // instalado, y al desactivarla vuelve todo a como estaba.
    //
    // La clave del diseño es que la suspensión NO borra ni cambia ninguna de las
    // preferencias que guardan la configuración deseada. Solo levanta el estado
    // real en el sistema operativo. Como reapplyAllRestrictions() reconstruye
    // todo leyendo esas mismas preferencias, quitar la suspensión es simplemente
    // volver a llamarla: no hace falta guardar ninguna copia del estado previo,
    // que es justo donde este tipo de función se suele romper (copia incompleta,
    // copia pisada por otro cambio, copia perdida al reiniciar).
    //
    // Por eso acá se llama directo a `dpm.*` en vez de a los setters de esta
    // misma clase: los setters escriben la preferencia, y eso destruiría la
    // configuración que hay que restaurar después.
    //
    // Alcance (decidido con el dueño del proyecto el 16/8/2026): se levanta
    // ABSOLUTAMENTE TODO, incluidas las protecciones anti-manipulación (bloqueo
    // de restauración de fábrica, Knox/flasheo, FRP y el bloqueo de desinstalar
    // LockSuite). Es una suspensión literal. Implica que, mientras dure, el
    // usuario puede desinstalar LockSuite o formatear el equipo y no habría
    // vuelta atrás: usarla solo con el equipo a la vista.
    // ─────────────────────────────────────────────

    fun isLockSuiteSuspended(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("locksuite_suspended", false)
    }

    fun getLockSuiteSuspendedAt(): Long {
        return PrefsHelper.getMdmPrefs(context).getLong("locksuite_suspended_at", 0L)
    }

    fun setLockSuiteSuspended(suspend: Boolean): Boolean = synchronized(policyLifecycleLock) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (isLockSuiteSuspended() == suspend) return@synchronized true

        return@synchronized try {
            if (suspend) {
                // Cortar cualquier actualización en curso ANTES de soltar las
                // políticas: si no, quedaría una pantalla negra encima de un
                // equipo que ya no tiene ninguna restricción.
                try {
                    // B.97: hasOpenFlow — también una actualización por la Tienda (que no
                    // prende la marca de instalación mientras baja).
                    if (com.ejemplo.locksuite.util.UpdateFlowManager.hasOpenFlow(context)) {
                        com.ejemplo.locksuite.util.UpdateFlowManager.forceCleanup(
                            context,
                            com.ejemplo.locksuite.util.UpdateFlowManager.RESULT_CANCELLED
                        )
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }

                try {
                    TempInstallWindowManager.clearSilent(context, "suspensión de LockSuite")
                } catch (_: Exception) {}

                // La marca va primero: los watchdogs (Foreground cada 20 s,
                // Worker cada 15 min, BootReceiver) la leen para no volver a
                // aplicar nada mientras dure la suspensión. Si se levantaran las
                // políticas antes de marcar, el watchdog podía re-imponerlas en
                // el medio y dejar el equipo a mitad de camino.
                prefs.edit()
                    .putBoolean("locksuite_suspended", true)
                    .putLong("locksuite_suspended_at", System.currentTimeMillis())
                    .putBoolean(com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity.PREF_LAUNCHER_IN_FRONT, false)
                    .apply()
                liftAllForSuspension()
            } else {
                try {
                    TempSuspendManager.clearSilent(context)
                } catch (_: Exception) {}
                prefs.edit()
                    .putBoolean("locksuite_suspended", false)
                    .remove("locksuite_suspended_at")
                    .apply()
                // reapplyAllRestrictions() reconstruye TODO desde las preferencias
                // (restricciones, hardware, launcher, VPN, FRP, Knox, suspensiones
                // individuales de apps y bloqueo de instalación).
                reapplyAllRestrictions()
                try {
                    com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                try {
                    com.ejemplo.locksuite.service.WatermarkService.refresh(context)
                } catch (_: Exception) {}
            }
            try {
                com.ejemplo.locksuite.diag.DiagLog.i(
                    "suspend",
                    if (suspend) "LockSuite suspendido" else "LockSuite reanudado"
                )
            } catch (_: Exception) { }
            try {
                com.ejemplo.locksuite.util.FirebaseDeviceSync.syncDeviceInfo(context)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    /**
     * Levanta el estado real en el sistema sin tocar ninguna preferencia.
     * Cada paso va en su propio try/catch: que un fabricante rechace una
     * llamada puntual no puede dejar el equipo a medio liberar.
     */
    private fun liftAllForSuspension() {
        val allRestrictions = (listOf(
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_UNINSTALL_APPS,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_USER_SWITCH,
            UserManager.DISALLOW_MODIFY_ACCOUNTS,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserManager.DISALLOW_CONFIG_WIFI,
            UserManager.DISALLOW_NETWORK_RESET,
            "no_config_mobile_networks",
            UserManager.DISALLOW_ADJUST_VOLUME,
            UserManager.DISALLOW_APPS_CONTROL,
            UserManager.DISALLOW_BLUETOOTH,
            UserManager.DISALLOW_BLUETOOTH_SHARING,
            UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA,
            UserManager.DISALLOW_CONFIG_TETHERING,
            UserManager.DISALLOW_CONFIG_VPN,
            UserManager.DISALLOW_CONFIG_DATE_TIME,
            // ARREGLO 1/9/2026 (S-3): faltaba. Está en reapplyAllRestrictions() desde el
            // 18/8 (B.19) pero no acá, así que un equipo "suspendido" seguía sin poder
            // cambiar de idioma — justo lo contrario de "queda como si LockSuite no
            // estuviera instalado".
            UserManager.DISALLOW_CONFIG_LOCALE
        ) + PROFILE_CREATION_RESTRICTIONS + PolicySpec.EXTRA_RESTRICTIONS.map { it.restriction } + ROM_EXTRA_RESTRICTIONS).distinct()
        // ⚠️ 2/9/2026 — Las del registro declarativo se suman acá SIEMPRE, y esto no es
        // opcional: una restricción que se aplica y no se levanta convierte la suspensión
        // en mentira. Es literalmente el defecto S-3 del 1/9 (DISALLOW_CONFIG_LOCALE
        // estaba en reapply y no acá). Sumarlas desde la misma lista que las aplica hace
        // que el bug no se pueda repetir por olvido.
        // El kiosco se suelta SIEMPRE al suspender: si no, "queda como si LockSuite no
        // estuviera instalado" sería mentira — el equipo seguiría sin poder abrir nada
        // fuera de la lista blanca. Mismo razonamiento que S-3 con el idioma.
        applyKioskLockTask(false)
        // El táctil vuelve SIEMPRE al suspender. Un equipo "sin LockSuite" que no responde
        // al dedo no es un equipo sin LockSuite. (El modo de pantalla se deja como está:
        // es solo estético y no impide usar el equipo.)
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("nokia_touch_enabled", true).apply()

        allRestrictions.forEach { restriction ->
            try {
                dpm.clearUserRestriction(adminComponent, restriction)
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "No se pudo levantar $restriction: ${e.message}")
            }
        }

        // Hardware y pantalla
        safely { dpm.setCameraDisabled(adminComponent, false) }
        safely { dpm.setScreenCaptureDisabled(adminComponent, false) }
        safely { dpm.setStatusBarDisabled(adminComponent, false) }
        safely { dpm.setKeyguardDisabled(adminComponent, false) }

        // Proxy global de "bloquear todo el internet" y BootGate
        safely { com.ejemplo.locksuite.util.BootGate.release(context, "LockSuite suspendido") }
        safely { dpm.setRecommendedGlobalProxy(adminComponent, null) }

        // Always-on VPN designada por el MDM
        safely {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                dpm.setAlwaysOnVpnPackage(adminComponent, null, false)
            }
        }

        // Launcher Kosher: devolver el launcher nativo, deshabilitar componente y parar marca de agua
        safely { dpm.clearPackagePersistentPreferredActivities(adminComponent, context.packageName) }
        safely { setKosherLauncherComponentEnabled(false) }
        // 27/9/2026: la entrada de "inicio" se acaba de sacar, así que al reanudar
        // reapplyAllRestrictions() la tiene que volver a poner sin preguntar. No es una
        // preferencia de configuración (esas no se tocan acá): es estado técnico, ver
        // reafirmarHomeSiHaceFalta().
        safely { PrefsHelper.getMdmPrefs(context).edit().remove(KEY_HOME_PPA_TS).apply() }
        safely {
            if (WatermarkConfig.isEnabled(context)) {
                com.ejemplo.locksuite.service.WatermarkService.refresh(context)
            } else {
                context.stopService(Intent(context, com.ejemplo.locksuite.service.WatermarkService::class.java))
            }
        }

        // Protecciones anti-manipulación (decisión del 16/8/2026: se levantan)
        safely { dpm.setUninstallBlocked(adminComponent, context.packageName, false) }
        applySelfUserControlProtection(false)
        safely { dpm.setPermissionPolicy(adminComponent, DevicePolicyManager.PERMISSION_POLICY_PROMPT) }
        safely { dpm.setPermittedAccessibilityServices(adminComponent, null) }
        safely { clearFrpPolicy() }
        safely { clearChromeManagedRestrictions() }
        safely { WhatsAppMediaCleaner.stop() }
        safely { VideoViewStubInstaller.apply(context, false) }
        safely { KnoxHardening.setFactoryResetBlocked(context, false) }

        // Cortar el filtro de red
        safely {
            context.stopService(Intent(context, com.ejemplo.locksuite.service.KosherVpnService::class.java))
        }
        // Datos móviles bloqueados por app (API 28+): liberar durante la suspensión (B.127)
        safely {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dpm.setMeteredDataDisabledPackages(adminComponent, emptyList())
            }
        }
        safely { com.ejemplo.locksuite.service.KosherVpnService.invalidatePerAppInternetCache() }

        // Desbloquear TODAS las apps: des-suspender en un solo llamado (mucho más
        // rápido que uno por paquete) y des-ocultar solo las que están ocultas.
        try {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                PackageManager.MATCH_UNINSTALLED_PACKAGES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_UNINSTALLED_PACKAGES
            }
            val packages = pm.getInstalledApplications(flags).map { it.packageName }

            packages.chunked(50).forEach { chunk ->
                safely { dpm.setPackagesSuspended(adminComponent, chunk.toTypedArray(), false) }
            }
            packages.forEach { pkg ->
                try {
                    if (dpm.isApplicationHidden(adminComponent, pkg)) {
                        AppUnhideGuard.unhideSafely(context, dpm, adminComponent, pkg)
                    }
                } catch (e: Exception) {
                    // Paquetes del sistema que no admiten el cambio: se ignoran.
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("PolicyManager", "Error desbloqueando apps para la suspensión", e)
        }

        android.util.Log.w("PolicyManager", "LockSuite SUSPENDIDO: todas las restricciones levantadas")
    }

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Paso de suspensión omitido: ${e.message}")
        }
    }

    fun clearAllRestrictions(markPurgedAfterClear: Boolean = false) = synchronized(policyLifecycleLock) {
        val restrictions = (listOf(
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_UNINSTALL_APPS,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_USER_SWITCH,
            UserManager.DISALLOW_MODIFY_ACCOUNTS,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserManager.DISALLOW_CONFIG_WIFI,
            UserManager.DISALLOW_NETWORK_RESET,
            "no_config_mobile_networks",
            UserManager.DISALLOW_ADJUST_VOLUME,
            UserManager.DISALLOW_APPS_CONTROL,
            UserManager.DISALLOW_BLUETOOTH,
            UserManager.DISALLOW_BLUETOOTH_SHARING,
            UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA,
            UserManager.DISALLOW_CONFIG_TETHERING,
            UserManager.DISALLOW_CONFIG_VPN,
            // ARREGLO 1/9/2026 (P-3): faltaban las dos. Sin la de idioma, un equipo al
            // que se le encendió el interruptor de B.19 queda SIN PODER CAMBIAR DE
            // IDIOMA para siempre después de la purga, y ya no hay ninguna app con
            // Device Owner que pueda deshacerlo.
            UserManager.DISALLOW_CONFIG_DATE_TIME,
            UserManager.DISALLOW_CONFIG_LOCALE
        ) + PROFILE_CREATION_RESTRICTIONS + PolicySpec.EXTRA_RESTRICTIONS.map { it.restriction } + ROM_EXTRA_RESTRICTIONS).distinct()
        // ⚠️ 2/9/2026 — Igual que en liftAllForSuspension(): las del registro se suman
        // desde la MISMA lista que las aplica. Este es el defecto P-3 del 1/9 llevado a su
        // conclusión: una restricción que la purga no limpia deja el equipo PEOR que antes
        // de instalar LockSuite, y sin ninguna app con Device Owner que pueda deshacerlo.

        try {
            TempInstallWindowManager.clearSilent(context, "purga total")
        } catch (_: Exception) {}

        // ⚠️ ANTES QUE NADA. Un equipo purgado que quede en Lock Task no puede abrir
        // ninguna app fuera de la lista, y ya NO hay ninguna app con Device Owner que pueda
        // soltarlo: quedaría inutilizable para siempre. Es el mismo error que P-3 con el
        // idioma, pero peor. Va primero por si algo falla más abajo.
        applyKioskLockTask(false)
        // Igual que arriba, y por un motivo más fuerte: después de la purga ya no queda
        // ninguna app con Device Owner que pueda devolver el táctil ni sacar el modo teclas.
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean("nokia_touch_enabled", true)
            .putBoolean("nokia_keypad_mode", false)
            .apply()

        restrictions.forEach { restriction ->
            try {
                dpm.clearUserRestriction(adminComponent, restriction)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // Permitir desinstalación, control de usuario y política de permisos tras la purga
        try {
            dpm.setUninstallBlocked(adminComponent, context.packageName, false)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        applySelfUserControlProtection(false)
        safely { dpm.setPermissionPolicy(adminComponent, DevicePolicyManager.PERMISSION_POLICY_PROMPT) }

        // Permitir otros servicios de accesibilidad tras la purga
        try {
            dpm.setPermittedAccessibilityServices(adminComponent, null)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Reset hardware
        safely { TempSuspendManager.clearSilent(context) }
        safely { android.provider.Settings.Global.putString(context.contentResolver, "private_dns_mode", "opportunistic") }
        safely { WhatsAppMediaCleaner.stop() }
        safely { VideoViewStubInstaller.apply(context, false) }
        setCameraDisabled(false)
        setKeyguardDisabled(false)
        setStatusBarDisabled(false)
        setScreenCaptureBlocked(false)
        setKosherLauncherEnabled(false, openImmediately = false)


        // Limpiar proxy global y BootGate
        try {
            com.ejemplo.locksuite.util.BootGate.cancelSafetyAlarm(context)
        } catch (e: Exception) { }
        safely { com.ejemplo.locksuite.util.BootGate.release(context, "purga total") }
        safely { dpm.setRecommendedGlobalProxy(adminComponent, null) }
        setInternetBlocked(false)

        clearFrpPolicy()
        clearChromeManagedRestrictions()

        // Limpiar endurecimiento Knox (Samsung)
        KnoxHardening.setFactoryResetBlocked(context, false)
        setSettingsEvasionEnabled(false)

        // Habilitar Google Play Store
        try {
            dpm.setPackagesSuspended(adminComponent, arrayOf("com.android.vending"), false)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Reactivar navegadores
        setBrowsersSuspended(false)

        // Reactivar Android System WebView
        setSystemWebViewSuspended(false)

        // Limpiar todas las restricciones de WebView y preferencias heredadas de bloqueo de imágenes
        WebViewBlockManager.clearAll(context)
        try {
            context.deleteSharedPreferences("image_block_prefs")
        } catch (_: Exception) {}

        // Detener servicio VPN
        try {
            val vpnIntent = Intent(context, com.ejemplo.locksuite.service.KosherVpnService::class.java)
            context.stopService(vpnIntent)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // ARREGLO 1/9/2026 (P-1 y P-4). Esto faltaba entero: la purga solo des-suspendía
        // Play Store, los navegadores y el WebView, así que toda app suspendida una por
        // una desde el panel quedaba SUSPENDIDA después de que LockSuite ya no estaba —
        // y como abajo se limpian las preferencias, se perdía hasta la lista de cuáles
        // eran. El código es el mismo que ya usa liftAllForSuspension(); la única razón
        // de que no estuviera acá es que las dos funciones se escribieron por separado.
        //
        // Va DESPUÉS de todo lo demás y ANTES de limpiar las preferencias, a propósito:
        // el paso 1 de executeFullPurge() re-suspende apps al des-ocultarlas
        // (hideApp(pkg,false) vuelve a suspender si existe suspend_<paquete>), así que
        // esto tiene que ser lo último que toque la suspensión.
        try {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                PackageManager.MATCH_UNINSTALLED_PACKAGES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_UNINSTALLED_PACKAGES
            }
            val packages = pm.getInstalledApplications(flags).map { it.packageName }
            // En tandas de 50: setPackagesSuspended con listas enormes puede fallar entera.
            packages.chunked(50).forEach { chunk ->
                try {
                    dpm.setPackagesSuspended(adminComponent, chunk.toTypedArray(), false)
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "Purga: no se pudo liberar una tanda: ${e.message}")
                }
            }
            // Y des-ocultar lo que haya quedado oculto. executeFullPurge() ya lo hace en
            // su paso 1, pero esto es la red de seguridad: si aquel paso falló para
            // alguna app, una app oculta es una app DESHABILITADA, que es lo peor que se
            // le puede dejar a un equipo del que ya no tenemos control.
            packages.forEach { pkg ->
                try {
                    if (dpm.isApplicationHidden(adminComponent, pkg)) {
                        AppUnhideGuard.unhideSafely(context, dpm, adminComponent, pkg)
                    }
                } catch (e: Exception) {
                    // Paquetes del sistema que no admiten el cambio: se ignoran.
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("PolicyManager", "Purga: error liberando apps", e)
        }

        // P-4: soltar la designación de Always-on VPN, igual que hace
        // liftAllForSuspension(). Si no, el sistema sigue teniendo a LockSuite anotada
        // como la VPN permanente de un paquete que ya no aplica ninguna política.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                dpm.setAlwaysOnVpnPackage(adminComponent, null, false)
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Purga: no se pudo limpiar Always-on VPN: ${e.message}")
        }

        // Datos móviles bloqueados por app (API 28+): liberar en purga/revocación (B.127)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dpm.setMeteredDataDisabledPackages(adminComponent, emptyList())
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Purga: no se pudieron limpiar datos medidos bloqueados: ${e.message}")
        }

        try {
            ClassicStorePolicyManager.clearAll(context)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Purga: no se pudieron limpiar políticas de tienda clásica: ${e.message}")
        }

        // Clear local preferences synchronously before resetting in-memory tries (incluida
        // la marca de suspensión: tras la purga no queda ninguna política que suspender)
        val clearedEditor = PrefsHelper.getMdmPrefs(context).edit().clear()
        if (markPurgedAfterClear) {
            clearedEditor.putBoolean("locksuite_purged", true)
        }
        clearedEditor.commit()
        // De nuevo, ahora que ya nadie puede volver a ponerlo: mientras duraba la purga, un cambio de
        // red pudo reponer el proxy de NetworkProxyGuard, y sin Device Owner no se lo saca más.
        safely { dpm.setRecommendedGlobalProxy(adminComponent, null) }
        try {
            Layer3Audit.limpiarTodo(context)
        } catch (_: Exception) { }
        try {
            com.ejemplo.locksuite.util.FirebaseDeviceSync.invalidateCommandSecretCache()
        } catch (_: Exception) { }

        try {
            com.ejemplo.locksuite.LockSuiteApplication.domainRuleManager.loadRules()
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // El Trie de la lista blanca vive en memoria estática, así que borrar las
        // preferencias no lo vacía solo. Sin esto, "revocar permisos" (que llama acá
        // sin desinstalar) dejaría el filtro estricto aplicándose sobre una
        // configuración que ya no existe en el disco.
        try {
            WhitelistManager(context).reload()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            com.ejemplo.locksuite.service.KosherVpnService.invalidatePerAppInternetCache()
        } catch (_: Exception) { }
    }

    private fun getInstalledBrowserPackages(): Set<String> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com"))
        val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }
        return list.map { it.activityInfo.packageName }
            .filterNot { it == context.packageName }
            .toSet()
    }

    fun getBrowserPackagesForReconcile(): Set<String> =
        (getInstalledBrowserPackages() + KNOWN_BROWSER_PACKAGES).toSet()

    fun suspendAllKnownBrowsers(suspend: Boolean) {
        val pm = context.packageManager
        val dynamicBrowsers = getInstalledBrowserPackages()
        // Los instalados, con sus flags: el PackageInfo ya se pedía para saber si estaban.
        val instalados = LinkedHashMap<String, Int>()
        for (pkg in (dynamicBrowsers + KNOWN_BROWSER_PACKAGES)) {
            if (pkg in instalados) continue
            try {
                instalados[pkg] = pm.getPackageInfo(pkg, 0).applicationInfo?.flags ?: 0
            } catch (e: Exception) {
                // No instalado (u oculto): no se manda, igual que antes.
            }
        }

        // 27/9/2026 (batería): al suspender, solo los que el sistema todavía no tiene
        // suspendidos. Ver PolicyReconciler.paquetesAMandar().
        val aMandar = PolicyReconciler.paquetesAMandar(instalados, suspend, AppController.FLAG_SUSPENDED)
        if (aMandar.isNotEmpty()) {
            try {
                dpm.setPackagesSuspended(adminComponent, aMandar.toTypedArray(), suspend)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    @JvmOverloads
    fun setBrowsersSuspended(suspend: Boolean, fromWatchdog: Boolean = false): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (!fromWatchdog) {
            prefs.edit().remove("browsers_suspended_by_watchdog").apply()
        }
        if (deferIfSuspended("browsers_suspended", suspend)) return true
        return try {
            suspendAllKnownBrowsers(suspend)
            prefs.edit().putBoolean("browsers_suspended", suspend).apply()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun areBrowsersSuspended(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("browsers_suspended", false)
    }

    fun setSystemWebViewSuspended(suspend: Boolean): Boolean {
        val packages = listOf("com.google.android.webview", "com.android.webview")
        val pm = context.packageManager
        val instalados = LinkedHashMap<String, Int>()
        for (pkg in packages) {
            try {
                instalados[pkg] = pm.getPackageInfo(pkg, 0).applicationInfo?.flags ?: 0
            } catch (e: Exception) {
                // No instalado.
            }
        }
        if (instalados.isEmpty()) return false
        if (deferIfSuspended("system_webview_suspended", suspend)) return true
        return try {
            // 27/9/2026 (batería): al suspender, solo lo que todavía no está suspendido.
            // Ver PolicyReconciler.paquetesAMandar().
            val aMandar = PolicyReconciler.paquetesAMandar(instalados, suspend, AppController.FLAG_SUSPENDED)
            if (aMandar.isNotEmpty()) {
                dpm.setPackagesSuspended(adminComponent, aMandar.toTypedArray(), suspend)
            }
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("system_webview_suspended", suspend).apply()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isSystemWebViewSuspended(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("system_webview_suspended", false)
    }

    fun isBlockPopularNonKosherEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("block_popular_non_kosher", false)
    }

    fun setBlockPopularNonKosher(block: Boolean): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (block && isLockSuiteSuspended()) {
            prefs.edit()
                .putBoolean("block_popular_non_kosher", true)
                .putBoolean(KEY_POPULAR_NON_KOSHER_PENDING_APPLY, true)
                .apply()
            android.util.Log.i("PolicyManager", "LockSuite suspendido: 'block_popular_non_kosher' queda pendiente para aplicar al reanudar")
            return true
        }
        if (!block) {
            prefs.edit().remove(KEY_POPULAR_NON_KOSHER_PENDING_APPLY).apply()
        }
        prefs.edit().putBoolean("block_popular_non_kosher", block).apply()
        return try {
            val appController = AppController(context)
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                PackageManager.MATCH_UNINSTALLED_PACKAGES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_UNINSTALLED_PACKAGES
            }
            val installedApps = pm.getInstalledApplications(flags)
            val nonKosherApps = installedApps.filter { app ->
                PopularNonKosherApps.isPopularNonKosher(app.packageName) &&
                !appController.isCritical(app.packageName)
            }

            if (block) {
                for (app in nonKosherApps) {
                    // Garantizar que no quede suspendida antes de intentar ocultarla
                    try {
                        dpm.setPackagesSuspended(adminComponent, arrayOf(app.packageName), false)
                    } catch (e: Exception) { }
                    prefs.edit().putBoolean("suspend_${app.packageName}", false).apply()

                    // Ocultar en el momento; si el OEM rechaza ocultar el paquete del sistema, suspenderlo
                    if (!appController.hideApp(app.packageName, true)) {
                        appController.suspendApp(app.packageName, true)
                    }
                }
            } else {
                val browsersAreSuspended = areBrowsersSuspended()
                val browserPkgs = if (browsersAreSuspended) getBrowserPackagesForReconcile() else emptySet()
                for (app in nonKosherApps) {
                    appController.hideApp(app.packageName, false)
                    if (browsersAreSuspended && app.packageName in browserPkgs) {
                        try {
                            dpm.setPackagesSuspended(adminComponent, arrayOf(app.packageName), true)
                        } catch (_: Exception) { }
                        continue
                    }
                    try {
                        dpm.setPackagesSuspended(adminComponent, arrayOf(app.packageName), false)
                    } catch (e: Exception) { }
                    prefs.edit().putBoolean("suspend_${app.packageName}", false).apply()
                }
            }
            try {
                com.ejemplo.locksuite.util.FirebaseDeviceSync.syncDeviceInfo(context)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    // ─────────────────────────────────────────────
    // FACTORY RESET PROTECTION (FRP)
    // ─────────────────────────────────────────────
    /**
     * Las cuentas que `setFrpPolicy()` va a poner. Separado el 27/9/2026 para que
     * `reapplyAllRestrictions()` compare contra EXACTAMENTE la misma lista que se escribiría.
     */
    private fun frpCuentasFinales(accountsList: List<String>, useDefault: Boolean, enabled: Boolean): List<String> =
        if (useDefault && enabled) {
            com.ejemplo.locksuite.util.Constants.getDefaultFrpAccounts()
        } else {
            accountsList.map { it.trim() }.filter { it.isNotEmpty() }
        }

    fun setFrpPolicy(accountsList: List<String>, useDefault: Boolean, enabled: Boolean): Boolean {
        return try {
            val finalAccounts = frpCuentasFinales(accountsList, useDefault, enabled)

            // Si está activado pero no usa default y la lista de cuentas está vacía, no podemos configurar
            if (enabled && !useDefault && finalAccounts.isEmpty()) {
                return false
            }

            if (enabled && isLockSuiteSuspended()) {
                PrefsHelper.getMdmPrefs(context).edit()
                    .putBoolean("frp_enabled", true)
                    .putBoolean("frp_use_default", useDefault)
                    .putStringSet("frp_accounts", accountsList.toSet())
                    .apply()
                android.util.Log.i("PolicyManager", "LockSuite suspendido: FRP queda guardado para aplicar al reanudar")
                return true
            }

            var success = false

            // 1. Intentar con la API oficial de Android 11+
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    applyOfficialFrpPolicy(finalAccounts, enabled)
                    success = true
                } catch (e: Exception) {
                    e.printStackTrace()
                    // Si falla (ej. en el Qin F21 Pro por falta del servicio en la ROM), intentamos el fallback
                }
            }

            // 2. Fallback a restricciones de GMS si falló la API oficial o si es Android < 11
            if (!success) {
                try {
                    applyLegacyFrpPolicy(finalAccounts, enabled)
                    success = true
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            if (success) {
                setLegacyFrpHardening(enabled)

                val prefs = PrefsHelper.getMdmPrefs(context)
                prefs.edit()
                    .putBoolean("frp_enabled", enabled)
                    .putBoolean("frp_use_default", useDefault)
                    .putStringSet("frp_accounts", accountsList.toSet())
                    .apply()
            }
            success
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    private fun applyOfficialFrpPolicy(accounts: List<String>, enabled: Boolean) {
        if (enabled && accounts.isNotEmpty()) {
            val policy = android.app.admin.FactoryResetProtectionPolicy.Builder()
                .setFactoryResetProtectionAccounts(accounts)
                .setFactoryResetProtectionEnabled(true)
                .build()
            dpm.setFactoryResetProtectionPolicy(adminComponent, policy)
        } else {
            dpm.setFactoryResetProtectionPolicy(adminComponent, null)
        }
    }

    private fun applyLegacyFrpPolicy(accounts: List<String>, enabled: Boolean) {
        val bundle = try {
            dpm.getApplicationRestrictions(adminComponent, GOOGLE_PLAY_SERVICES_PACKAGE)
        } catch (e: Exception) {
            Bundle()
        }

        if (enabled && accounts.isNotEmpty()) {
            val accountsArray = accounts.toTypedArray()
            LEGACY_FRP_ACCOUNT_KEYS.forEach { key ->
                bundle.putStringArray(key, accountsArray)
            }
            bundle.putBoolean("factoryResetProtectionEnabled", true)
            bundle.putBoolean("disableFactoryResetProtectionAdmin", false)
        } else {
            LEGACY_FRP_ACCOUNT_KEYS.forEach { key ->
                bundle.remove(key)
            }
            bundle.putBoolean("factoryResetProtectionEnabled", false)
            bundle.putBoolean("disableFactoryResetProtectionAdmin", true)
        }

        dpm.setApplicationRestrictions(adminComponent, GOOGLE_PLAY_SERVICES_PACKAGE, bundle)
        notifyLegacyFrpChanged()
    }

    private fun clearFrpPolicy() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                dpm.setFactoryResetProtectionPolicy(adminComponent, null)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            applyLegacyFrpPolicy(emptyList(), false)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            setLegacyFrpHardening(false)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun notifyLegacyFrpChanged() {
        val intent = Intent(FRP_CONFIG_CHANGED_ACTION).apply {
            setPackage(GOOGLE_PLAY_SERVICES_PACKAGE)
        }
        context.sendBroadcast(intent)
    }

    private fun setLegacyFrpHardening(enabled: Boolean) {
        listOf(
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_SAFE_BOOT
        ).forEach { restriction ->
            try {
                if (enabled) {
                    dpm.addUserRestriction(adminComponent, restriction)
                } else if (!isRestrictionEnabled(restriction)) {
                    dpm.clearUserRestriction(adminComponent, restriction)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun isFrpEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("frp_enabled", false)
    }

    fun useDefaultFrp(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("frp_use_default", true)
    }

    fun getFrpAccounts(): List<String> {
        val set = PrefsHelper.getMdmPrefs(context).getStringSet("frp_accounts", null)
        return if (set != null && set.isNotEmpty()) {
            set.toList()
        } else {
            emptyList()
        }
    }
}
