package com.ejemplo.locksuite.mdm

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.ejemplo.locksuite.receiver.PackageReceiver
import com.ejemplo.locksuite.util.PlayStoreSurgicalManager
import com.ejemplo.locksuite.util.PrefsHelper
import com.ejemplo.locksuite.util.UpdateFlowManager

/**
 * Apps que se instalaron mientras LockSuite no estaba corriendo.
 *
 * 30/12/2026 (B.173): cuando la instalación está abierta en el sistema y la filtra `PackageReceiver`
 * (Google Play sin imágenes, lista de apps permitidas), ese aviso existe solo mientras el proceso
 * está vivo. Una app instalada en el rato en que Android lo había cerrado —por ejemplo, mandada
 * desde la web de Google Play— se quedaba para siempre: nadie volvía a mirar.
 *
 * Se guarda la lista de apps conocidas y, al arrancar, lo que apareció en el medio se atiende como
 * si el aviso llegara recién ahora, con las mismas reglas de `PackageReceiver`.
 *
 * Ante la duda NO se toca nada: sin una lista anterior, si la instalación estaba permitida cuando el
 * proceso murió (ventana temporal, período de gracia, LockSuite suspendido), si la app es del
 * sistema, si la estaba instalando la Tienda o si su fecha es anterior a la última lista.
 */
object MissedInstallSweep {

    private const val TAG = "MissedInstallSweep"
    private const val PREFS = "package_watch"
    private const val KEY_KNOWN = "known"
    private const val KEY_SAVED_AT = "saved_at"

    /** Margen para una corrección de hora automática entre la última lista y la instalación. */
    private const val CLOCK_MARGIN_MS = 10 * 60_000L

    private val lock = Any()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Cómo dejó las cosas el proceso anterior. */
    class Before internal constructor(
        /** ¿Se estaban filtrando las instalaciones? */
        internal val enforcing: Boolean,
        /** Lo que LockSuite mismo estaba instalando: aparece como nuevo, pero lo pidió él. */
        internal val expected: Set<String>
    )

    /**
     * Se mira ANTES de que el arranque cierre las instalaciones a medias y las ventanas vencidas:
     * mientras el proceso no estaba, nadie tocó estas marcas.
     */
    fun stateBefore(context: Context): Before = try {
        val p = PrefsHelper.getMdmPrefs(context)
        val policy = PolicyManager(context)
        val enforcing = !p.getBoolean("locksuite_purged", false) &&
            !policy.isLockSuiteSuspended() &&
            !GracePeriodManager.isActive(context) &&
            PlayStoreOpenModePolicy.shouldEnforcePackageAllowlist(
                installAppsBlockedAdmin = p.getBoolean("install_apps_blocked_admin", false),
                installBlockedProgrammatic = p.getBoolean("install_blocked_programmatic", false),
                openModeEffective = policy.isPlayStoreOpenNoImagesEffective(),
                tempInstallActive = p.getBoolean(TempInstallWindowManager.KEY_ACTIVE, false),
                surgicalActive = PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)
            )
        Before(
            enforcing = enforcing,
            expected = setOfNotNull(
                p.getString(UpdateFlowManager.KEY_PKG, null),
                PlayStoreSurgicalManager.currentPackage(context)
            )
        )
    } catch (e: Exception) {
        Log.w(TAG, "No se pudo leer el estado anterior: ${e.message}")
        Before(enforcing = false, expected = emptySet())
    }

    /** Se llama una vez por arranque, con el receptor de instalaciones ya registrado. */
    fun onProcessStart(context: Context, before: Before) {
        val app = context.applicationContext
        Thread({
            try {
                sweep(app, before)
            } catch (t: Throwable) {
                Log.w(TAG, "No se pudo revisar lo instalado sin el proceso: ${t.message}")
            }
        }, "LockSuitePkgSweep").start()
    }

    private fun sweep(app: Context, before: Before) {
        val pm = app.packageManager
        val userApps = pm.getInstalledPackages(PackageManager.MATCH_UNINSTALLED_PACKAGES).filter { info ->
            val flags = info.applicationInfo?.flags ?: ApplicationInfo.FLAG_SYSTEM
            flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
        }
        val missed = synchronized(lock) {
            val p = prefs(app)
            val previous = p.getStringSet(KEY_KNOWN, null)?.toSet()
            val installedAt = userApps.associate { it.packageName to it.firstInstallTime }
            val candidates = if (!before.enforcing) emptyList() else {
                missed(previous, p.getLong(KEY_SAVED_AT, 0L), installedAt - before.expected)
                    // Las ocultas figuran en la lista pero no están "instaladas" para el usuario.
                    .filter { pkg -> isInstalledNow(pm, pkg) }
                    .filterNot { pkg -> PackageReceiver.isStoreInstalling(app, pkg, installedAt.getValue(pkg)) }
            }
            // Las pendientes no se anotan todavía: si el proceso muere antes de atenderlas, se
            // vuelven a encontrar en el arranque siguiente.
            save(app, installedAt.keys - candidates.toSet())
            candidates
        }
        if (missed.isEmpty()) return
        Log.w(TAG, "Instaladas mientras LockSuite no corría: $missed")
        val main = Handler(Looper.getMainLooper())
        for (pkg in missed) {
            main.post {
                PackageReceiver().onReceive(app, Intent(Intent.ACTION_PACKAGE_ADDED, Uri.fromParts("package", pkg, null)))
            }
        }
    }

    /** Lo que apareció desde la última lista, sin contar lo que ya existía antes de guardarla. */
    internal fun missed(previous: Set<String>?, savedAt: Long, installedAt: Map<String, Long>): List<String> {
        if (previous == null || savedAt <= 0L) return emptyList()
        return installedAt
            .filter { (pkg, at) -> pkg !in previous && at >= savedAt - CLOCK_MARGIN_MS }
            .keys
            .sorted()
    }

    /** `PackageReceiver` avisa acá después de atender cada evento. */
    fun note(context: Context, intent: Intent) {
        try {
            val added = when (intent.action) {
                Intent.ACTION_PACKAGE_ADDED -> true
                Intent.ACTION_PACKAGE_REMOVED -> false
                else -> return
            }
            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            val pkg = intent.data?.schemeSpecificPart ?: return
            if (!com.ejemplo.locksuite.LockSuiteApplication.isStorageUnlocked(context)) return
            // Ocultar una app también se avisa como "eliminada", pero sigue estando.
            if (!added && isKnownToSystem(context.packageManager, pkg)) return
            synchronized(lock) {
                val known = prefs(context).getStringSet(KEY_KNOWN, null) ?: return
                if (added == (pkg in known)) return
                save(context, if (added) known + pkg else known - pkg)
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo anotar el cambio de paquetes: ${e.message}")
        }
    }

    private fun save(context: Context, known: Set<String>) {
        prefs(context).edit()
            .putStringSet(KEY_KNOWN, known)
            .putLong(KEY_SAVED_AT, System.currentTimeMillis())
            .apply()
    }

    private fun isInstalledNow(pm: PackageManager, pkg: String): Boolean = try {
        pm.getApplicationInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun isKnownToSystem(pm: PackageManager, pkg: String): Boolean = try {
        pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}
