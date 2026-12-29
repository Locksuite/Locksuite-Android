package com.ejemplo.locksuite.provisioning

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import com.ejemplo.locksuite.LockSuiteApplication
import com.ejemplo.locksuite.diag.DiagLog
import com.ejemplo.locksuite.mdm.EnrollmentProfiles
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.security.PinManager
import com.ejemplo.locksuite.util.PrefsHelper
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Integración de ROM Kosher (p. ej. reproductor M36 Plus offline o teléfonos con APK en `/system/priv-app/`).
 *
 * Se activa **únicamente** cuando existen los archivos marcadores inyectados en la partición `/system`
 * (`/system/etc/locksuite/rom_autoenroll` y opcionalmente `/system/etc/locksuite/rom_pin_seed`), por lo que
 * en dispositivos instalados normalmente por ADB/QR no ejecuta ningún cambio.
 */
object RomAutoEnroll {
    const val MARKER = "/system/etc/locksuite/rom_autoenroll"
    const val PIN_SEED_FILE = "/system/etc/locksuite/rom_pin_seed"
    const val MODE_M36_OFFLINE = "m36_kosher_offline"
    private const val KEY_ROM_ENROLLED_MODE = "rom_autoenroll_applied_mode"

    /** Ventana máxima para esperar a que `dpm set-device-owner` complete después de `onEnabled`. */
    private const val DO_WAIT_MS = 30_000L
    private const val DO_POLL_MS = 250L
    private val esperando = AtomicBoolean(false)
    private val aplicando = AtomicBoolean(false)

    @Volatile
    private var cachedRomMode: String? = null

    @Volatile
    private var romModeChecked = false

    /**
     * Parsea una semilla de PIN pre-hasheada con formato `sha256:<saltB64>:<hashB64>`.
     * Ignora líneas vacías o comentarios `#`. Devuelve `Pair(saltB64, hashB64)` o `null` si es inválida.
     */
    internal fun parsePinSeed(raw: String?): Pair<String, String>? {
        if (raw.isNullOrBlank()) return null
        val line = raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return null
        val parts = line.split(":")
        if (parts.size != 3) return null
        if (!parts[0].equals("sha256", ignoreCase = true)) return null
        val saltB64 = parts[1].trim()
        val hashB64 = parts[2].trim()
        if (saltB64.isEmpty() || hashB64.isEmpty()) return null
        return saltB64 to hashB64
    }

    internal fun isOfflineModeValue(mode: String?): Boolean =
        mode?.trim().equals(MODE_M36_OFFLINE, ignoreCase = true)

    internal val OMITTED_INSTALL_RESTRICTIONS: Set<String> = setOf(
        UserManager.DISALLOW_INSTALL_APPS,
        UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
        "no_install_unknown_sources_globally"
    )

    internal val ANDROID_13_WIFI_RESTRICTIONS: List<String> = listOf(
        "no_add_wifi_config",
        "no_change_wifi_state",
        "no_wifi_direct"
    )

    /**
     * Restricciones DPM exactas que aplica el Modo ROM al provisionar:
     * las activas de los perfiles Kosher/Trabajo (`LEVEL_STRICT`/`LEVEL_WORK`)
     * omitiendo instalación de apps/APKs, y agregando bloqueo completo de Wi-Fi
     * únicamente en modo offline.
     */
    internal fun targetRomRestrictions(
        offlineMode: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): List<String> {
        val base = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_STRICT)
            ?.restrictions
            ?.filterValues { it }
            ?.keys
            ?.filterNot { it in OMITTED_INSTALL_RESTRICTIONS }
            ?: emptyList()

        return buildList {
            if (UserManager.DISALLOW_FACTORY_RESET in base) {
                add(UserManager.DISALLOW_FACTORY_RESET)
            }
            base.forEach { r ->
                if (r != UserManager.DISALLOW_FACTORY_RESET) add(r)
            }
            if (offlineMode) {
                add(UserManager.DISALLOW_CONFIG_WIFI)
                if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                    addAll(ANDROID_13_WIFI_RESTRICTIONS)
                }
            }
        }.distinct()
    }

    fun readRomMode(): String? {
        if (romModeChecked) return cachedRomMode
        return try {
            val f = File(MARKER)
            val mode = if (f.isFile) f.readText().trim().ifEmpty { null } else null
            cachedRomMode = mode
            romModeChecked = true
            mode
        } catch (_: Throwable) {
            null
        }
    }

    fun isRomBuild(): Boolean = readRomMode() != null

    fun isOfflineRomMode(): Boolean = isOfflineModeValue(readRomMode())

    /**
     * Si la ROM incluye `/system/etc/locksuite/rom_pin_seed` y todavía no hay PIN guardado en `/data`,
     * pre-siembra el hash+sal para que el PIN administrativo inicial funcione sin asistente de creación
     * y vuelva automáticamente al mismo PIN tras un Factory Reset.
     */
    fun seedPinIfNeeded(context: Context): Boolean {
        return try {
            val appCtx = context.applicationContext
            if (!LockSuiteApplication.isStorageUnlocked(appCtx)) return false
            val f = File(PIN_SEED_FILE)
            if (!f.isFile) return false
            val (saltB64, hashB64) = parsePinSeed(f.readText()) ?: return false
            PinManager.seedPrehashedAdminPinIfAbsent(appCtx, hashB64 = hashB64, saltB64 = saltB64)
        } catch (t: Throwable) {
            android.util.Log.w("RomAutoEnroll", "seedPinIfNeeded falló: ${t.message}")
            false
        }
    }

    fun applyIfNeeded(context: Context, origen: String) {
        try {
            val appCtx = context.applicationContext
            seedPinIfNeeded(appCtx)
            if (!isRomBuild()) return
            if (!LockSuiteApplication.isStorageUnlocked(appCtx)) return
            if (PrefsHelper.getMdmPrefs(appCtx).getBoolean("locksuite_purged", false)) return

            val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (!dpm.isDeviceOwnerApp(appCtx.packageName)) {
                esperarDeviceOwner(appCtx, origen)
                return
            }
            Thread({
                aplicar(appCtx, origen)
            }, "locksuite-rom-apply").apply { isDaemon = false }.start()
        } catch (t: Throwable) {
            android.util.Log.e("RomAutoEnroll", "[$origen] falló: ${t.message}", t)
        }
    }

    private fun esperarDeviceOwner(appCtx: Context, origen: String) {
        if (!esperando.compareAndSet(false, true)) return
        Thread({
            try {
                val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                val limite = SystemClock.elapsedRealtime() + DO_WAIT_MS
                var esDeviceOwner = false
                while (!esDeviceOwner && SystemClock.elapsedRealtime() < limite) {
                    esDeviceOwner = try {
                        dpm.isDeviceOwnerApp(appCtx.packageName)
                    } catch (_: Throwable) {
                        false
                    }
                    if (!esDeviceOwner) Thread.sleep(DO_POLL_MS)
                }
                if (esDeviceOwner) {
                    aplicar(appCtx, "$origen, tras esperar DO")
                }
            } catch (t: Throwable) {
                android.util.Log.e("RomAutoEnroll", "[$origen] espera DO falló: ${t.message}", t)
            } finally {
                esperando.set(false)
            }
        }, "locksuite-rom-espera-do").apply { isDaemon = false }.start()
    }

    private fun aplicar(appCtx: Context, origen: String) {
        if (!aplicando.compareAndSet(false, true)) return
        try {
            seedPinIfNeeded(appCtx)
            val mode = readRomMode() ?: return
            val offline = isOfflineModeValue(mode)
            val pm = PolicyManager(appCtx)
            val prefs = PrefsHelper.getMdmPrefs(appCtx)

            val yaEnrolado = prefs.getString(KEY_ROM_ENROLLED_MODE, null)
            if (yaEnrolado.isNullOrEmpty()) {
                val nucleoMs = pm.applyCriticalCoreNow(offlineMode = offline)
                try {
                    DiagLog.i("rom", "núcleo crítico ROM aplicado en $nucleoMs ms [$origen]")
                } catch (_: Throwable) {}

                if (offline) {
                    pm.applyOfflineRomDefaultsNow()
                } else {
                    pm.ensureInitialAutoProvisioning(activateVpnBlock = true)
                    pm.reapplyAllRestrictions()
                }
                prefs.edit().putString(KEY_ROM_ENROLLED_MODE, mode).commit()
                android.util.Log.i("RomAutoEnroll", "[$origen] Blindaje ROM inicial aplicado (modo=$mode)")
            } else {
                pm.autoGrantDeclaredPermissions()
                if (!offline) {
                    pm.ensureInitialAutoProvisioning(activateVpnBlock = true)
                }
                pm.reapplyAllRestrictions()
            }
            try {
                com.ejemplo.locksuite.mdm.LauncherIconsManager.syncAll(appCtx)
            } catch (_: Throwable) {}
        } catch (t: Throwable) {
            android.util.Log.e("RomAutoEnroll", "[$origen] aplicar falló: ${t.message}", t)
        } finally {
            aplicando.set(false)
        }
    }
}
