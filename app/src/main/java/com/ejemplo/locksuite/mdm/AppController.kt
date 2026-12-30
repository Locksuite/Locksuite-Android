package com.ejemplo.locksuite.mdm

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import com.ejemplo.locksuite.receiver.DeviceAdminReceiver
import com.ejemplo.locksuite.util.PrefsHelper

class AppController(private val context: Context) {

    companion object {
        /** Google Play (Play Store). Ver hideApp/suspendApp y B.99. */
        const val PKG_PLAY_STORE = "com.android.vending"

        /**
         * Paquetes bloqueados/suspendidos por defecto en LockSuite.
         * Si el administrador no los desbloqueó explícitamente, quedan suspendidos desde el inicio.
         */
        val DEFAULT_BLOCKED_PACKAGES = setOf(
            "com.google.android.googlequicksearchbox", // App de Google / Asistente / Lens (Punto 1)
            "com.google.android.apps.wallpaper",       // Selector de fondos online de Google (Punto E)
            "com.samsung.android.themestore"           // Samsung Galaxy Themes (tienda online de fondos/temas)
        )

        /** Lado, en píxeles, de los íconos de las listas de apps: se muestran a 40 dp. */
        private const val LIST_ICON_PX = 120

        /**
         * `ApplicationInfo.FLAG_SUSPENDED`. Es API pública desde Android 7 (API 24) pero
         * la constante está marcada como oculta en algunas versiones del SDK, así que se
         * usa el valor literal. Permite saber si una app está suspendida **sin una
         * llamada extra por app**: viene en los flags que ya devuelve
         * `getInstalledApplications()`.
         */
        internal const val FLAG_SUSPENDED = 1 shl 30

        /**
         * Qué apps son candidatas a la suspensión de emergencia. Se cachea porque el
         * reconciliador corre cada 5 segundos mientras la accesibilidad está caída, y
         * calcular esto implica un `getLaunchIntentForPackage()` —una llamada al
         * sistema— **por cada app del sistema**. En un equipo con 150 apps de sistema
         * eso serían 150 llamadas cada 5 segundos: justo el tipo de gasto de batería
         * que el dueño pidió evitar. La lista solo cambia al instalar o desinstalar,
         * así que un cache con vencimiento alcanza de sobra.
         */
        @Volatile private var eligibleCache: Set<String>? = null
        @Volatile private var eligibleCacheAt = 0L
        @Volatile private var eligibleCacheSize = 0
        private const val ELIGIBLE_TTL_MS = 5 * 60 * 1000L

        /** Invalida el cache de elegibles cuando se instala, actualiza o desinstala un paquete. */
        fun invalidateEligibleCache() {
            eligibleCache = null
            eligibleCacheAt = 0L
            eligibleCacheSize = 0
        }

        internal const val EXTRA_RESTORE_UNINSTALL_RESTRICTION =
            "com.ejemplo.locksuite.extra.RESTORE_UNINSTALL_RESTRICTION"
        private const val KEY_UNINSTALL_IN_FLIGHT_UNTIL_ELAPSED = "mdm_uninstall_in_flight_until_elapsed"
        private const val UNINSTALL_WINDOW_MS = 15_000L
        private val uninstallWindowLock = Any()
        private var inFlightUninstalls = 0
        private val uninstallHandler = android.os.Handler(android.os.Looper.getMainLooper())
        private var uninstallSafetyRunnable: Runnable? = null

        fun isUninstallInFlight(context: Context): Boolean = synchronized(uninstallWindowLock) {
            if (inFlightUninstalls > 0) return true
            val untilElapsed = try {
                PrefsHelper.getMdmPrefs(context).getLong(KEY_UNINSTALL_IN_FLIGHT_UNTIL_ELAPSED, 0L)
            } catch (_: Exception) {
                0L
            }
            if (untilElapsed <= 0L) return false
            val remaining = untilElapsed - android.os.SystemClock.elapsedRealtime()
            remaining in 1L..UNINSTALL_WINDOW_MS
        }

        fun onUninstallCompleted(context: Context) {
            restoreDisallowUninstallIfNeeded(context.applicationContext, forceReset = false)
        }

        private fun restoreDisallowUninstallIfNeeded(appCtx: Context, forceReset: Boolean) {
            val shouldRestore = synchronized(uninstallWindowLock) {
                inFlightUninstalls = if (forceReset) 0 else (inFlightUninstalls - 1).coerceAtLeast(0)
                if (inFlightUninstalls > 0) {
                    false
                } else {
                    uninstallSafetyRunnable?.let { uninstallHandler.removeCallbacks(it) }
                    uninstallSafetyRunnable = null
                    try {
                        PrefsHelper.getMdmPrefs(appCtx).edit()
                            .remove(KEY_UNINSTALL_IN_FLIGHT_UNTIL_ELAPSED)
                            .commit()
                    } catch (_: Exception) {}
                    true
                }
            }
            if (!shouldRestore) return
            try {
                val prefs = PrefsHelper.getMdmPrefs(appCtx)
                if (prefs.getBoolean("locksuite_purged", false)) return
                val pmgr = PolicyManager(appCtx)
                if (pmgr.isRestrictionEnabled(android.os.UserManager.DISALLOW_UNINSTALL_APPS) &&
                    !pmgr.isLockSuiteSuspended()
                ) {
                    val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                    val admin = ComponentName(appCtx, DeviceAdminReceiver::class.java)
                    dpm.addUserRestriction(admin, android.os.UserManager.DISALLOW_UNINSTALL_APPS)
                }
            } catch (e: Exception) {
                android.util.Log.w("AppController", "No se pudo restaurar DISALLOW_UNINSTALL_APPS: ${e.message}")
            }
        }
    }

    /**
     * Además del vencimiento por tiempo, el cache se recalcula si cambió la cantidad de
     * apps instaladas: así una app recién instalada entra a la suspensión de emergencia
     * en el ciclo siguiente y no dentro de cinco minutos.
     */
    private fun eligiblePackages(installed: List<ApplicationInfo>): Set<String> {
        val now = android.os.SystemClock.elapsedRealtime()
        val cached = eligibleCache
        if (cached != null &&
            now - eligibleCacheAt < ELIGIBLE_TTL_MS &&
            eligibleCacheSize == installed.size
        ) return cached

        val fresh = HashSet<String>(installed.size)
        for (app in installed) {
            val pkg = app.packageName
            if (isCritical(pkg) || isPartialBlockOnly(pkg)) continue
            // Las apps del sistema sin lanzador no aportan nada al suspenderlas y sí
            // pueden romper cosas.
            if ((app.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                pm.getLaunchIntentForPackage(pkg) == null
            ) continue
            fresh.add(pkg)
        }
        eligibleCache = fresh
        eligibleCacheAt = now
        eligibleCacheSize = installed.size
        return fresh
    }

    private val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val pm = context.packageManager
    private val adminComponent = ComponentName(context, DeviceAdminReceiver::class.java)

    // La lista de launchers, marcadores telefónicos y teclados habilitados no cambia durante
    // la vida corta de este controlador. Resolverlas una sola vez evita consultas repetidas.
    private val launcherPackages: Set<String> by lazy { queryLauncherPackages() }
    private val dialerPackages: Set<String> by lazy { queryDialerPackages() }
    private val enabledImePackages: Set<String> by lazy { queryEnabledImePackages() }

    private val systemEssential = setOf(
        "com.android.systemui", 
        "com.android.settings",
        "com.android.phone", 
        "com.android.providers.telephony",
        "com.ejemplo.locksuite",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.sec.android.inputmethod" // Samsung Keyboard — no bloquear ocultar/suspender
    )

    // Apps que NO se pueden ocultar/suspender (rompería el sistema) pero SÍ pueden
    // tener restricciones de contenido: bloqueo de WebView y de imágenes.
    private val partialBlockOnly = setOf(
        "com.google.android.inputmethod.latin" // Gboard
    )

    fun isCritical(packageName: String): Boolean {
        return packageName in systemEssential ||
            packageName in launcherPackages ||
            packageName in dialerPackages ||
            (packageName in enabledImePackages && packageName !in partialBlockOnly) ||
            // Los stubs de Android Auto (B.88): si se ocultan, suspenden o desinstalan,
            // Android Auto vuelve a pedir "Descargar" y no deja seguir. Se reconocen por
            // la FIRMA, no por el nombre: la Maps y la App de Google reales (y cualquier
            // imitación) siguen tratándose como siempre. Ver AndroidAutoStubs.
            AndroidAutoStubs.isStub(context, packageName)
    }

    // Devuelve true si la app NO puede ocultarse ni suspenderse (pero sí puede tener
    // restricciones de contenido como WebView o imágenes).
    fun isPartialBlockOnly(packageName: String): Boolean {
        return packageName in partialBlockOnly
    }

    /**
     * Suspende (o des-suspende) DE UNA SOLA VEZ todas las apps de usuario que no sean
     * críticas para el sistema.
     *
     * Lo usa la Protección de Accesibilidad cuando detecta que el servicio quedó
     * apagado (interruptor `acc_protect_suspend_all`). Hasta ahora en ese caso solo se
     * suspendían los navegadores, así que el equipo seguía siendo usable: se podía
     * abrir WhatsApp, la galería o cualquier otra cosa con el filtro visual caído.
     *
     * Tres decisiones de implementación que importan:
     *
     *  • Una sola llamada a `setPackagesSuspended` con TODO el arreglo, en vez de una
     *    por app. Cada llamada es un IPC al sistema; en un equipo con 80 apps la
     *    diferencia es entre una llamada y ochenta.
     *  • NO escribe las preferencias `suspend_<paquete>`. Esas preferencias representan
     *    lo que el administrador decidió; esto es un estado de emergencia temporal. Si
     *    lo escribiera, al reactivar la accesibilidad las apps quedarían suspendidas
     *    "a propósito" para siempre.
     *  • Al levantar la emergencia se respeta lo que el administrador SÍ había
     *    suspendido: esas apps no se reactivan.
     */
    fun setEmergencySuspendAll(suspend: Boolean): Boolean =
        reconcileEmergencySuspend(suspend) >= 0

    /**
     * RECONCILIADOR de la suspensión de emergencia.
     *
     * ⚠️ REESCRITO EL 18/8/2026. La versión anterior ordenaba "suspendé todo" o "soltá
     * todo" de una sola vez y se olvidaba. El problema que causaba, textual del dueño:
     * *"a veces las apps se suspenden y a veces no, o se suspenden y vuelven a
     * aparecer"*. Porque hay varios mecanismos que tocan la suspensión de apps
     * —`reapplyAllRestrictions()` del Watchdog de 15 minutos, el flujo de actualización
     * de Play Store, los comandos del panel— y cualquiera de ellos podía dejar una app
     * abierta de nuevo sin que nadie se enterara.
     *
     * Ahora esto no ordena: **compara y corrige**. Para cada app calcula cuál debería
     * ser su estado y lo contrasta con el estado REAL en el sistema; solo toca las que
     * no coinciden. Consecuencias:
     *
     *  • **Se auto-repara.** No importa quién pisó qué ni cuándo: en el próximo ciclo
     *    vuelve a quedar como corresponde.
     *  • **Es idempotente.** Llamarla mil veces seguidas cuesta lo mismo que una: si no
     *    hay nada distinto, no hace ninguna llamada al DevicePolicyManager.
     *  • **Es barata.** El estado real de suspensión viene en `ApplicationInfo.flags`
     *    (`FLAG_SUSPENDED`), así que sale de la MISMA llamada que ya enumeraba las
     *    apps. No hay una consulta por app.
     *
     * @return cuántas apps hubo que cambiar (0 = todo estaba bien), o -1 si falló.
     */
    fun reconcileEmergencySuspend(emergencyActive: Boolean): Int {
        return try {
            val prefs = PrefsHelper.getMdmPrefs(context)
            // Con LockSuite suspendido (B.11) el equipo tiene que quedar como si la app
            // no estuviera instalada: acá solo se LIBERA, nunca se vuelve a suspender
            // nada, ni siquiera lo que el administrador tenía marcado. Sin esta guarda,
            // una reconciliación durante la suspensión reimponía `suspend_<paquete>` y
            // pisaba lo que acababa de hacer liftAllForSuspension().
            val locksuiteSuspendido = prefs.getBoolean("locksuite_suspended", false)
            val browsersSuspended = prefs.getBoolean("browsers_suspended", false)
            val webViewSuspended = prefs.getBoolean("system_webview_suspended", false)
            val installInProgress = prefs.getBoolean("mdm_install_in_progress", false)
            val tempInstallActive = TempInstallWindowManager.isActive(context)
            val playStoreOpenMode = try {
                PolicyManager(context).isPlayStoreOpenNoImagesEffective()
            } catch (_: Exception) {
                false
            }
            val surgicalPlayActive = try {
                com.ejemplo.locksuite.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)
            } catch (_: Exception) {
                false
            }
            val playStoreSuspended = !installInProgress && !tempInstallActive && !playStoreOpenMode && !surgicalPlayActive &&
                prefs.getBoolean("suspend_com.android.vending", prefs.getBoolean("install_apps_blocked_admin", false))
            val browserPackages = if (browsersSuspended) {
                PolicyManager(context).getBrowserPackagesForReconcile()
            } else {
                emptySet()
            }

            val installed = pm.getInstalledApplications(0)
            val elegibles = eligiblePackages(installed)
            val aSuspender = ArrayList<String>()
            val aLiberar = ArrayList<String>()

            for (app in installed) {
                val pkg = app.packageName
                if (pkg !in elegibles) continue

                // Estado que DEBERÍA tener: durante la emergencia, suspendida; fuera de
                // la emergencia, lo que el administrador haya decidido para esa app
                // (incluyendo las políticas globales de navegadores, WebView y Play Store).
                val policySuspended = (browsersSuspended && pkg in browserPackages) ||
                    (webViewSuspended && (pkg == "com.google.android.webview" || pkg == "com.android.webview")) ||
                    (pkg == "com.android.vending" && playStoreSuspended)
                val defaultSuspended = DEFAULT_BLOCKED_PACKAGES.contains(pkg)
                val prefValue = when {
                    policySuspended -> true
                    !prefs.contains("suspend_$pkg") && defaultSuspended -> true
                    else -> prefs.getBoolean("suspend_$pkg", false)
                }
                val deberia = !locksuiteSuspendido && (emergencyActive || prefValue)

                // Estado REAL, sin una llamada extra: viene en los flags.
                val esta = (app.flags and FLAG_SUSPENDED) != 0

                if (deberia && !esta) aSuspender.add(pkg)
                else if (!deberia && esta) aLiberar.add(pkg)
            }

            var cambios = 0
            // En tandas: `setPackagesSuspended` con listas enormes puede fallar entera
            // por un solo paquete problemático, y así se acota el daño.
            aSuspender.chunked(50).forEach { tanda ->
                try {
                    dpm.setPackagesSuspended(adminComponent, tanda.toTypedArray(), true)
                    cambios += tanda.size
                } catch (e: Exception) {
                    android.util.Log.w("AppController", "No se pudo suspender una tanda: ${e.message}")
                }
            }
            var anyFailed = false
            aLiberar.chunked(50).forEach { tanda ->
                try {
                    dpm.setPackagesSuspended(adminComponent, tanda.toTypedArray(), false)
                    cambios += tanda.size
                } catch (e: Exception) {
                    anyFailed = true
                    android.util.Log.w("AppController", "No se pudo liberar una tanda: ${e.message}")
                }
            }
            if (anyFailed) -1 else cambios
        } catch (e: Exception) {
            android.util.Log.e("AppController", "reconcileEmergencySuspend($emergencyActive) falló: ${e.message}")
            -1
        }
    }

    private fun isInstalledAndVisible(packageName: String): Boolean = try {
        pm.getApplicationInfo(packageName, 0)
        !dpm.isApplicationHidden(adminComponent, packageName)
    } catch (_: Exception) {
        false
    }

    fun hideApp(packageName: String, hide: Boolean): Boolean {
        // Ver la nota de PolicyManager.setRestriction: mientras LockSuite está
        // suspendido se registra la intención sin tocar el sistema.
        if (hide && PrefsHelper.getMdmPrefs(context).getBoolean("locksuite_suspended", false)) {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("hide_$packageName", true).apply()
            return true
        }
        // 28/10/2026 (B.99): Google Play no se oculta con una actualización POR GOOGLE PLAY en
        // curso — ocultarla la cierra en el acto y el flujo queda reabriéndola sin fin. Se
        // anota la intención y la aplica el cierre del flujo (restoreInstallRestrictions).
        if (hide && packageName == PKG_PLAY_STORE && PolicyManager.mustKeepPlayStoreOpen(context)) {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("hide_$packageName", true).apply()
            android.util.Log.i("AppController", "Ocultar Google Play: diferido hasta que termine la actualización o ventana temporal")
            return true
        }
        if (isCritical(packageName) || isPartialBlockOnly(packageName)) {
            // Si la app es crítica o especial y se solicita des-ocultarla (hide = false), el estado deseado
            // ya se cumple (no está oculta por protección del sistema) -> retornar true (éxito).
            // Si se solicita ocultarla (hide = true), se rechaza por seguridad del SO -> retornar false.
            return !hide
        }
        val prefs = PrefsHelper.getMdmPrefs(context)
        val prevHidePref = prefs.getBoolean("hide_$packageName", false)
        return try {
            if (hide) {
                AppUnhideGuard.clear(context, packageName)
                val alreadyHidden = try {
                    dpm.isApplicationHidden(adminComponent, packageName)
                } catch (_: Exception) {
                    false
                }
                if (alreadyHidden) {
                    prefs.edit().putBoolean("hide_$packageName", true).commit()
                    return true
                }
                val applied = dpm.setApplicationHidden(adminComponent, packageName, true)
                if (!applied) {
                    val hiddenNow = try {
                        dpm.isApplicationHidden(adminComponent, packageName)
                    } catch (_: Exception) {
                        false
                    }
                    if (!hiddenNow) {
                        android.util.Log.w("AppController", "Android no aplico ocultamiento para $packageName")
                        return false
                    }
                }
                prefs.edit().putBoolean("hide_$packageName", true).commit()
                true
            } else {
                // Marcar ANTES de llamar a DPM: Android dispara ACTION_PACKAGE_ADDED de forma
                // inmediata al des-ocultar y PackageReceiver no debe desinstalar ni re-ocultar.
                AppUnhideGuard.markUnhiding(context, packageName)
                prefs.edit().putBoolean("hide_$packageName", false).commit()

                val applied = dpm.setApplicationHidden(adminComponent, packageName, false)
                if (!applied && !isInstalledAndVisible(packageName)) {
                    prefs.edit().putBoolean("hide_$packageName", prevHidePref).commit()
                    AppUnhideGuard.clear(context, packageName)
                    android.util.Log.w("AppController", "Android no aplico des-ocultamiento para $packageName")
                    return false
                }

                // Si des-ocultamos la app y estaba marcada como suspendida, aplicamos la suspensión física en este momento
                val shouldSuspend = prefs.getBoolean("suspend_$packageName", false)
                if (shouldSuspend) {
                    try {
                        dpm.setPackagesSuspended(adminComponent, arrayOf(packageName), true)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }

                // Al volver a ser visible, actualizar caché VPN y datos medidos si tenía bloqueo de internet
                try {
                    com.ejemplo.locksuite.service.KosherVpnService.invalidateInstalledAppsCache()
                    val pmgr = PolicyManager(context)
                    if (pmgr.isPerAppInternetBlocked(packageName)) {
                        pmgr.syncMeteredDataDisabledPackages()
                    }
                } catch (_: Exception) {
                }
                true
            }
        } catch (e: Exception) {
            if (!hide) {
                prefs.edit().putBoolean("hide_$packageName", prevHidePref).commit()
                AppUnhideGuard.clear(context, packageName)
            }
            android.util.Log.e("AppController", "No se pudo cambiar ocultamiento de $packageName", e)
            false
        }
    }

    fun isAppHidden(packageName: String): Boolean {
        val osHidden = try {
            dpm.isApplicationHidden(adminComponent, packageName)
        } catch (e: Exception) {
            false
        }
        if (osHidden) return true
        // Un stub de Android Auto hereda la marca `hide_` de la app real que reemplaza,
        // pero nunca se oculta (B.88): informar la marca haría que el panel diga "oculta"
        // sobre algo visible. Para los stubs vale solo el estado real del sistema.
        if (AndroidAutoStubs.isStub(context, packageName)) return false
        val prefs = PrefsHelper.getMdmPrefs(context)
        return prefs.getBoolean("hide_$packageName", false)
    }

    fun suspendApp(packageName: String, suspend: Boolean): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (suspend && prefs.getBoolean("locksuite_suspended", false)) {
            prefs.edit().putBoolean("suspend_$packageName", true).apply()
            return true
        }
        // 28/10/2026 (B.99): ídem hideApp — Google Play no se suspende en medio de una
        // actualización por Google Play ("app en pausa" en vez de la ficha). Queda la
        // intención; la aplica el cierre del flujo.
        if (suspend && packageName == PKG_PLAY_STORE && PolicyManager.mustKeepPlayStoreOpen(context)) {
            prefs.edit().putBoolean("suspend_$packageName", true).apply()
            android.util.Log.i("AppController", "Suspender Google Play: diferido hasta que termine la actualización o ventana temporal")
            return true
        }
        if (isCritical(packageName) || isPartialBlockOnly(packageName)) {
            // Si la app es crítica y se solicita des-suspenderla (suspend = false),
            // limpiar cualquier preferencia residual y asegurar en el SO
            if (!suspend) {
                prefs.edit().putBoolean("suspend_$packageName", false).apply()
                try {
                    dpm.setPackagesSuspended(adminComponent, arrayOf(packageName), false)
                } catch (e: Exception) { }
            }
            return !suspend
        }
        
        android.util.Log.i("AppController", "suspendApp: $packageName -> suspend=$suspend")

        return try {
            if (suspend) {
                val isCurrentlyOsSuspended = try {
                    dpm.isPackageSuspended(adminComponent, packageName)
                } catch (e: Exception) {
                    false
                }
                val unapplied = if (isCurrentlyOsSuspended) {
                    emptyArray()
                } else {
                    dpm.setPackagesSuspended(adminComponent, arrayOf(packageName), true)
                }
                if (unapplied.contains(packageName)) {
                    android.util.Log.w("AppController", "Android no aplico suspension para $packageName")
                    false
                } else {
                    // Solo reflejar como aplicada una politica que el SO confirmo.
                    prefs.edit().putBoolean("suspend_$packageName", true).apply()
                    if (prefs.getBoolean("hide_suspended_apps", false)) {
                        hideApp(packageName, true)
                    }
                    true
                }
            } else {
                // Des-suspender:
                // 1. Siempre persistir false en SharedPreferences para que ningún reconciliador vuelva a suspenderla
                prefs.edit().putBoolean("suspend_$packageName", false).apply()

                // 2. Intentar des-suspender en el SO
                try {
                    dpm.setPackagesSuspended(adminComponent, arrayOf(packageName), false)
                } catch (e: Exception) {
                    android.util.Log.w("AppController", "dpm.setPackagesSuspended(false) para $packageName: ${e.message}")
                }

                // 3. Si en el SO ya no está suspendida o si está oculta (en donde DPM no permite cambiar suspensión),
                // la operación es exitosa para que la UI actualice el switch inmediatamente.
                val stillOsSuspended = try {
                    dpm.isPackageSuspended(adminComponent, packageName)
                } catch (e: Exception) {
                    false
                }
                !stillOsSuspended || isAppHidden(packageName)
            }
        } catch (e: Exception) {
            android.util.Log.e("AppController", "No se pudo cambiar suspension de $packageName", e)
            if (!suspend) {
                prefs.edit().putBoolean("suspend_$packageName", false).apply()
            }
            false
        }
    }

    fun isAppSuspended(packageName: String): Boolean {
        val osSuspended = try {
            dpm.isPackageSuspended(adminComponent, packageName)
        } catch (e: Exception) {
            false
        }
        return isAppSuspendedWithOsFlag(packageName, osSuspended)
    }

    private fun isAppSuspendedWithOsFlag(packageName: String, osSuspended: Boolean): Boolean {
        // Stub de Android Auto (B.88): el de Google se llama como una app de
        // DEFAULT_BLOCKED_PACKAGES, así que por las preferencias figuraría "suspendida"
        // sin estarlo. Para los stubs vale solo el estado real del sistema.
        if (AndroidAutoStubs.isStub(context, packageName)) {
            return osSuspended
        }
        val prefs = PrefsHelper.getMdmPrefs(context)
        val defaultSuspended = DEFAULT_BLOCKED_PACKAGES.contains(packageName)
        val hasExplicitPref = prefs.contains("suspend_$packageName")
        val prefsSuspended = if (!hasExplicitPref && defaultSuspended) {
            true
        } else {
            prefs.getBoolean("suspend_$packageName", false)
        }

        // Si el usuario des-suspendió explícitamente esta app, jamás debe figurar suspendida
        if (hasExplicitPref && !prefsSuspended) {
            return false
        }

        return prefsSuspended || osSuspended
    }

    /**
     * Bloquea en el sistema y desinstala de inmediato un paquete recién instalado que no está
     * autorizado (B.156). No escribe `hide_` ni `suspend_` en preferencias para que no quede
     * marcado como bloqueado si el administrador lo aprueba después.
     */
    fun lockAndUninstallUnauthorized(packageName: String): Boolean {
        if (isCritical(packageName) || isPartialBlockOnly(packageName)) {
            android.util.Log.w("AppController", "Se rechazó desinstalar app crítica/protegida: $packageName")
            return false
        }
        try {
            dpm.setPackagesSuspended(adminComponent, arrayOf(packageName), true)
        } catch (_: Exception) { }
        try {
            AppUnhideGuard.clear(context, packageName)
            dpm.setApplicationHidden(adminComponent, packageName, true)
        } catch (_: Exception) { }
        return uninstallApp(packageName)
    }

    fun uninstallApp(packageName: String): Boolean {
        if (isCritical(packageName) || isPartialBlockOnly(packageName)) {
            // A diferencia de hideApp/suspendApp, esta función no tenía este resguardo:
            // cualquier llamador (código futuro, o el auto-desinstalador de
            // PackageReceiver) podía pedir desinstalar com.android.systemui,
            // com.android.phone, el teclado, o incluso LockSuite mismo. Device Owner
            // suele bloquear la auto-desinstalación, pero no hay protección
            // equivalente de la plataforma para el resto de systemEssential/Gboard.
            android.util.Log.w("AppController", "Se rechazó desinstalar app crítica/protegida: $packageName")
            return false
        }
        val appCtx = context.applicationContext
        val policyManager = PolicyManager(context)
        val shouldRestore = try {
            policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_UNINSTALL_APPS) &&
                !policyManager.isLockSuiteSuspended()
        } catch (_: Exception) {
            false
        }
        val hadDisallowUninstall = try {
            dpm.getUserRestrictions(adminComponent)
                .getBoolean(android.os.UserManager.DISALLOW_UNINSTALL_APPS, false)
        } catch (_: Exception) {
            false
        }
        val restoreAfterAsync = hadDisallowUninstall || (shouldRestore && isUninstallInFlight(context))
        if (restoreAfterAsync) {
            synchronized(uninstallWindowLock) {
                inFlightUninstalls++
                try {
                    PrefsHelper.getMdmPrefs(appCtx).edit()
                        .putLong(
                            KEY_UNINSTALL_IN_FLIGHT_UNTIL_ELAPSED,
                            android.os.SystemClock.elapsedRealtime() + UNINSTALL_WINDOW_MS
                        )
                        .commit()
                } catch (_: Exception) {}
                uninstallSafetyRunnable?.let { uninstallHandler.removeCallbacks(it) }
                val safety = Runnable { restoreDisallowUninstallIfNeeded(appCtx, forceReset = true) }
                uninstallSafetyRunnable = safety
                uninstallHandler.postDelayed(safety, UNINSTALL_WINDOW_MS)
            }
            if (hadDisallowUninstall) {
                try {
                    dpm.clearUserRestriction(adminComponent, android.os.UserManager.DISALLOW_UNINSTALL_APPS)
                } catch (e: Exception) {
                    android.util.Log.w("AppController", "No se pudo levantar temporalmente DISALLOW_UNINSTALL_APPS: ${e.message}")
                }
            }
        }
        return try {
            val packageInstaller = pm.packageInstaller
            val intent = Intent(context, com.ejemplo.locksuite.receiver.UninstallReceiver::class.java).apply {
                putExtra(EXTRA_RESTORE_UNINSTALL_RESTRICTION, restoreAfterAsync)
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                packageName.hashCode(),
                intent,
                piFlags
            )
            packageInstaller.uninstall(packageName, pendingIntent.intentSender)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            if (restoreAfterAsync) {
                onUninstallCompleted(appCtx)
            }
            false
        }
    }

    fun getUserApps(loadIcon: Boolean = true): List<AppInfoData> {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            PackageManager.MATCH_UNINSTALLED_PACKAGES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_UNINSTALLED_PACKAGES
        }
        val installedApps = pm.getInstalledApplications(flags)
        val policyManager = PolicyManager(context)
        val launcherPkgs = try {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(launcherIntent, 0).mapNotNull { it.activityInfo?.packageName }.toSet()
        } catch (e: Exception) {
            emptySet()
        }

        return installedApps
            .mapNotNull { app ->
                try {
                    val label = pm.getApplicationLabel(app).toString()
                    val bitmap = if (loadIcon) {
                        // Tamaño fijo y chico (30/12/2026, B.173). A tamaño original, 300 apps son
                        // unos 60 MB de íconos solo para esta lista: en un equipo de 2 GB alcanza
                        // para que Android cierre LockSuite. Y hay apps con un ícono gigante que
                        // agotan la memoria ellas solas: eso es un `Error`, no una `Exception`.
                        try {
                            pm.getApplicationIcon(app).toBitmap(LIST_ICON_PX, LIST_ICON_PX)
                        } catch (_: Throwable) {
                            null
                        }
                    } else {
                        null
                    }

                    val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    val isUpdatedSystem = (app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                    val hasLauncher = app.packageName in launcherPkgs
                    val isHiddenNow = isAppHidden(app.packageName)
                    val osSuspended = (app.flags and FLAG_SUSPENDED) != 0

                    // Clasificación de la aplicación.
                    // "isHiddenNow" se agrega como tercer criterio para "Preinstalada":
                    // dpm.setApplicationHidden(true) deshabilita el paquete, y con el
                    // paquete deshabilitado pm.getLaunchIntentForPackage(...) devuelve
                    // null aunque la app normalmente tenga ícono. Sin este criterio, una
                    // app preinstalada con ícono (p.ej. Cámara) que el admin oculta
                    // cambiaba de categoría a "Sistema" en la grilla mientras estuviera
                    // oculta, y volvía a "Preinstalada" sola al des-ocultarla.
                    val appType = when {
                        !isSystem -> "Usuario"
                        isUpdatedSystem -> "Preinstalada"
                        hasLauncher -> "Preinstalada"
                        isHiddenNow -> "Preinstalada"
                        else -> "Sistema"
                    }

                    AppInfoData(
                        packageName = app.packageName,
                        label = label,
                        icon = bitmap,
                        isHidden = isHiddenNow,
                        isSuspended = isAppSuspendedWithOsFlag(app.packageName, osSuspended),
                        appType = appType,
                        isWebViewBlocked = WebViewBlockManager.isBlocked(context, app.packageName),
                        webViewMode = WebViewBlockManager.getAppMode(context, app.packageName),
                        isInternetBlocked = policyManager.isPerAppInternetBlocked(app.packageName),
                        isCritical = isCritical(app.packageName)
                    )
                } catch (e: Exception) {
                    null
                }
            }
            .sortedBy { it.label }
    }

    private fun queryLauncherPackages(): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val list = pm.queryIntentActivities(
            intent,
            PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY
        )
        return list.mapNotNull { it.activityInfo?.packageName }
            .filterNot { PopularNonKosherApps.isPopularNonKosher(it) }
            .toSet()
    }

    private fun queryDialerPackages(): Set<String> {
        val out = LinkedHashSet<String>()
        try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? android.telecom.TelecomManager
            telecom?.defaultDialerPackage?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        } catch (_: Exception) { }
        try {
            val dialIntent = Intent(Intent.ACTION_DIAL)
            val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    dialIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(dialIntent, PackageManager.MATCH_SYSTEM_ONLY)
            }
            for (ri in list) {
                val pkg = ri.activityInfo?.packageName
                if (!pkg.isNullOrBlank() && !PopularNonKosherApps.isPopularNonKosher(pkg)) {
                    out.add(pkg)
                }
            }
        } catch (_: Exception) { }
        return out
    }

    private fun queryEnabledImePackages(): Set<String> {
        return try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager
                ?: return emptySet()
            imm.enabledInputMethodList.mapNotNull { it.packageName }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }
}

data class AppInfoData(
    val packageName: String,
    val label: String,
    val icon: Bitmap?,
    var isHidden: Boolean,
    var isSuspended: Boolean,
    val appType: String,
    var isWebViewBlocked: Boolean = false,
    var isInternetBlocked: Boolean = false,
    val isCritical: Boolean = false,
    var webViewMode: String = EmbeddedBrowserDetector.APP_MODE_INHERIT
)
