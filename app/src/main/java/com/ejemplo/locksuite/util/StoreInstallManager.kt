package com.ejemplo.locksuite.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.ejemplo.locksuite.diag.DiagLog
import com.google.firebase.database.FirebaseDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * 19/11/2026 (B.125, T4) — INSTALACIONES DE LA TIENDA Y AUTOACTUALIZACIÓN DESDE EL CELULAR,
 * EN UN SCOPE DE PROCESO.
 *
 * Antes la descarga corría en el `rememberCoroutineScope()` de la pantalla y se cancelaba al
 * salir de ella (así se perdió «Fondos» el 16/11). Ahora la pantalla solo MIRA [state] y pide;
 * la instalación es del proceso y sigue aunque el usuario salga o cambie de pantalla. La lógica
 * de «una a la vez» está en [StoreInstallCore] (con prueba).
 *
 * El aviso final (toast) se muestra con el contexto de aplicación, en el hilo principal.
 */
object StoreInstallManager {

    /** Clave de la autoactualización de LockSuite dentro de [state]. */
    const val SELF_KEY = "__locksuite_self_update__"

    data class InstallFailure(
        val id: Long,
        val packageName: String,
        val label: String,
        val isUpdate: Boolean,
        val error: String,
        val allowPlayFallback: Boolean,
        val isPairIp: Boolean = false
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val core = StoreInstallCore(scope)
    private val failureSeq = AtomicLong(0L)
    private val _lastFailure = MutableStateFlow<InstallFailure?>(null)

    /** `key == null`: nada en curso. `key == SELF_KEY`: autoactualización. Otro: ese paquete. */
    val state: StateFlow<StoreInstallCore.State> get() = core.state

    /** Último fallo de descarga/instalación silenciosa para ofrecer respaldo vía Google Play. */
    val lastFailure: StateFlow<InstallFailure?> get() = _lastFailure

    fun isBusy(): Boolean = core.isBusy()

    fun cancelPackage(packageName: String): Boolean {
        if (packageName == SELF_KEY || packageName.isBlank()) return false
        val st = core.state.value
        if (st.key == packageName && st.phase == StoreInstallCore.Phase.INSTALLING) {
            return false
        }
        return core.cancel(packageName)
    }

    fun cancelCurrent(): Boolean {
        val st = core.state.value
        if (st.key == SELF_KEY || st.phase == StoreInstallCore.Phase.INSTALLING) return false
        return core.cancelCurrent()
    }

    fun cancelAll(): Int {
        val st = core.state.value
        if (st.key == SELF_KEY || st.phase == StoreInstallCore.Phase.INSTALLING) {
            var count = 0
            for (k in st.queuedKeys) {
                if (core.cancel(k)) count++
            }
            return count
        }
        return core.cancelAll()
    }

    fun clearFailure(id: Long) {
        if (_lastFailure.value?.id == id) {
            _lastFailure.value = null
        }
    }

    private fun toast(app: Context, text: String) {
        Handler(Looper.getMainLooper()).post {
            try {
                Toast.makeText(app, text, Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
            }
        }
    }

    private fun reportProgress(app: Context, progress: Int) {
        try {
            val id = FirebaseDeviceSync.deviceId(app)
            FirebaseDatabase.getInstance().getReference("devices/$id/updateProgress").setValue(progress)
        } catch (_: Throwable) {
        }
    }

    private fun clearProgress(app: Context) {
        try {
            val id = FirebaseDeviceSync.deviceId(app)
            FirebaseDatabase.getInstance().getReference("devices/$id/updateProgress").removeValue()
        } catch (_: Throwable) {
        }
    }

    private fun logStoreResult(kind: String, packageName: String, err: String?) {
        if (err != null) {
            DiagLog.w("store", "Fallo $kind ($packageName): $err")
        } else {
            DiagLog.i("store", "Sesión $kind enviada al sistema ($packageName)")
        }
    }

    private suspend fun downloadClassicWithFallback(
        app: Context,
        apkUrl: String,
        packageName: String,
        label: String,
        sha256: String?,
        isCancelled: () -> Boolean,
        onPhase: (StoreInstallCore.Phase) -> Unit,
        report: (Int) -> Unit
    ): String? {
        val err1 = SelfUpdater.downloadAndInstallApk(
            context = app,
            apkUrl = apkUrl,
            packageName = packageName,
            label = label,
            sha256 = sha256,
            isCancelled = isCancelled,
            awaitSystemInstall = true,
            onPhaseChange = { phase ->
                if (phase == "installing") onPhase(StoreInstallCore.Phase.INSTALLING)
            }
        ) { progress ->
            report(progress)
            reportProgress(app, progress)
        }
        if (err1 == null || isCancelled() || !SelfUpdater.isHttpNotFoundMessage(err1)) {
            return err1
        }
        DiagLog.i("store", "Tienda clásica HTTP 404 para $packageName; intentando respaldo verificado Aurora")
        val ensured = com.ejemplo.locksuite.mdm.AuroraStoreManager.ensureCompatibleVariantFromServer(app, packageName, apkUrl)
        if (isCancelled()) return "Actualización cancelada"
        if (ensured is com.ejemplo.locksuite.mdm.AuroraStoreManager.EnsureVariantResult.Ready) {
            val v = ensured.variant
            if (com.ejemplo.locksuite.mdm.AuroraStoreCatalog.isAllowedApkUrl(v.apkUrl) &&
                v.sha256.length == 64 &&
                v.apkUrl != apkUrl
            ) {
                report(0)
                return SelfUpdater.downloadAndInstallApk(
                    context = app,
                    apkUrl = v.apkUrl,
                    packageName = packageName,
                    label = label,
                    sha256 = v.sha256,
                    isCancelled = isCancelled,
                    awaitSystemInstall = true,
                    onPhaseChange = { phase ->
                        if (phase == "installing") onPhase(StoreInstallCore.Phase.INSTALLING)
                    },
                    fallbackUrls = v.fallbackUrls
                ) { progress ->
                    report(progress)
                    reportProgress(app, progress)
                }
            }
        }
        return err1
    }

    /** Instala o encola una app de la tienda clásica. false si se rechazó o duplicó. */
    fun installStoreApp(
        context: Context,
        apkUrl: String,
        packageName: String,
        label: String,
        sha256: String?,
        blockWebView: Boolean,
        blockInternet: Boolean
    ): Boolean {
        val app = context.applicationContext ?: context
        DiagLog.i("store", "Solicitando descarga clásica ($packageName)")
        val res = core.enqueue(
            key = packageName,
            work = { report, reportPhase, isCancelled ->
                downloadClassicWithFallback(app, apkUrl, packageName, label, sha256, isCancelled, reportPhase, report)
            },
            onCancel = { SelfUpdater.abortActiveDownload(packageName) },
            onFinished = { err, cancelled ->
                clearProgress(app)
                if (cancelled) {
                    DiagLog.i("store", "Descarga clásica cancelada ($packageName)")
                    toast(app, "Descarga cancelada")
                } else {
                    logStoreResult("clásica", packageName, err)
                    if (err != null) {
                        toast(app, err)
                    } else {
                        try {
                            com.ejemplo.locksuite.mdm.ClassicStorePolicyManager.applyOnInstall(
                                app, packageName, blockWebView, blockInternet
                            )
                        } catch (t: Throwable) {
                            Safe.report("StoreInstallManager.applyOnInstall", t)
                        }
                        toast(app, "$label instalada con éxito")
                    }
                }
            }
        )
        return res == StoreInstallCore.EnqueueResult.STARTED || res == StoreInstallCore.EnqueueResult.QUEUED
    }

    data class AuroraBatchItem(
        val apkUrl: String,
        val packageName: String,
        val label: String,
        val sha256: String,
        val isUpdate: Boolean,
        val fallbackUrls: List<String> = emptyList()
    )

    private fun verifyAuroraUpdateSignature(app: Context, file: File, packageName: String): String? {
        return try {
            if (SplitApkInstaller.isSplitBundle(file)) {
                val insp = SplitApkInstaller.inspectForHostedJudge(app, file, packageName)
                if (insp.error != null) return insp.error
                if (insp.firma == com.ejemplo.locksuite.mdm.UpdateRoutePlanner.Firma.DISTINTA) {
                    return "La app instalada tiene otra firma digital; desinstalala primero o actualizala desde la misma fuente."
                }
            } else {
                val sig = ApkSignatureVerifier.verify(app, file.path, packageName)
                if (sig is ApkSignatureVerifier.Result.Mismatch) {
                    return "La app instalada tiene otra firma digital; desinstalala primero o actualizala desde la misma fuente."
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun isApiRequirementError(error: String?): Boolean =
        error != null && (error.contains("requiere Android con API", ignoreCase = true) ||
            error.contains("OLDER_SDK", ignoreCase = true))

    private fun isRecoverableServerVariantError(error: String?): Boolean =
        error != null && (SelfUpdater.isHttpNotFoundMessage(error) ||
            SelfUpdater.isChecksumFailureMessage(error) ||
            isApiRequirementError(error) ||
            error.contains("NO_MATCHING_ABIS", ignoreCase = true) ||
            error.contains("sin splits de arquitectura", ignoreCase = true) ||
            error.contains("incompatible con la arquitectura", ignoreCase = true))

    private suspend fun downloadAuroraWithSelfHeal(
        app: Context,
        initialUrl: String,
        packageName: String,
        label: String,
        initialSha256: String,
        isUpdate: Boolean,
        quiet: Boolean = false,
        fallbackUrls: List<String> = emptyList(),
        isCancelled: () -> Boolean,
        onPhase: (StoreInstallCore.Phase) -> Unit,
        report: (Int) -> Unit
    ): String? {
        val err1 = SelfUpdater.downloadAndInstallApk(
            context = app,
            apkUrl = initialUrl,
            packageName = packageName,
            label = label,
            sha256 = initialSha256,
            quiet = quiet,
            isCancelled = isCancelled,
            preInstallCheck = { file ->
                if (isUpdate) verifyAuroraUpdateSignature(app, file, packageName) else null
            },
            awaitSystemInstall = true,
            onPhaseChange = { phase ->
                if (phase == "installing") onPhase(StoreInstallCore.Phase.INSTALLING)
            },
            fallbackUrls = fallbackUrls
        ) { progress ->
            report(progress)
            reportProgress(app, progress)
        }
        if (err1 == null || isCancelled()) return err1
        if (!isRecoverableServerVariantError(err1)) {
            return err1
        }

        DiagLog.i("store", "Autorreparando URL de $packageName tras fallo: $err1")
        // La huella solo se manda si lo que falló fue la huella: con un 404 la dirección está muerta y no
        // sirve aunque el catálogo ya tenga otra huella para ella.
        val failedSha = initialSha256.takeIf { SelfUpdater.isChecksumFailureMessage(err1) }
        return when (val ensured = com.ejemplo.locksuite.mdm.AuroraStoreManager.ensureCompatibleVariantFromServer(app, packageName, initialUrl, failedSha)) {
            is com.ejemplo.locksuite.mdm.AuroraStoreManager.EnsureVariantResult.Ready -> {
                if (isCancelled()) return "Actualización cancelada"
                val fresh = ensured.variant
                if (fresh.apkUrl == initialUrl && fresh.sha256.equals(initialSha256, ignoreCase = true)) {
                    err1
                } else {
                    report(0)
                    SelfUpdater.downloadAndInstallApk(
                        context = app,
                        apkUrl = fresh.apkUrl,
                        packageName = packageName,
                        label = label,
                        sha256 = fresh.sha256,
                        quiet = quiet,
                        isCancelled = isCancelled,
                        preInstallCheck = { file ->
                            if (isUpdate) verifyAuroraUpdateSignature(app, file, packageName) else null
                        },
                        awaitSystemInstall = true,
                        onPhaseChange = { phase ->
                            if (phase == "installing") onPhase(StoreInstallCore.Phase.INSTALLING)
                        },
                        fallbackUrls = fresh.fallbackUrls
                    ) { progress ->
                        report(progress)
                        reportProgress(app, progress)
                    }
                }
            }
            is com.ejemplo.locksuite.mdm.AuroraStoreManager.EnsureVariantResult.IncompatibleSdk -> {
                "$label: la aplicación requiere Android con API ${ensured.requiredMinSdk} y este equipo tiene API ${android.os.Build.VERSION.SDK_INT}."
            }
            is com.ejemplo.locksuite.mdm.AuroraStoreManager.EnsureVariantResult.Unavailable -> err1
        }
    }

    /**
     * Encola o inicia la descarga directa desde Google Play (Camino A FDFE), con fallback
     * automático al espejo cacheado R2/GCS si el dispenser/CDN falla y no es PairIP.
     */
    fun enqueuePlayDirectOrFallback(
        context: Context,
        packageName: String,
        label: String,
        isUpdate: Boolean,
        fallbackVariant: com.ejemplo.locksuite.mdm.AuroraStoreCatalog.AuroraVariant? = null,
        checkPairIp: Boolean = true
    ): StoreInstallCore.EnqueueResult {
        val app = context.applicationContext ?: context
        DiagLog.i("store", "Encolando ${if (isUpdate) "actualización" else "instalación"} Play directo ($packageName)")
        if (!isUpdate && com.ejemplo.locksuite.mdm.PlayStoreManager.isOffered(app, packageName)) {
            com.ejemplo.locksuite.mdm.AuroraStoreManager.markPendingClaim(app, packageName)
        }
        var lastIsPairIp = false
        return core.enqueue(
            key = packageName,
            work = { report, reportPhase, isCancelled ->
                val direct = com.ejemplo.locksuite.store.fdfe.PlayDirectFdfeInstaller.installPackage(
                    context = app,
                    packageName = packageName,
                    label = label,
                    checkPairIp = checkPairIp,
                    isCancelled = isCancelled,
                    onProgress = { pct ->
                        report(pct)
                        reportProgress(app, pct)
                    },
                    onPhaseInstalling = { reportPhase(StoreInstallCore.Phase.INSTALLING) }
                )
                when (direct) {
                    is com.ejemplo.locksuite.store.fdfe.PlayDirectFdfeInstaller.Result.Success -> null
                    com.ejemplo.locksuite.store.fdfe.PlayDirectFdfeInstaller.Result.Cancelled -> "Actualización cancelada"
                    is com.ejemplo.locksuite.store.fdfe.PlayDirectFdfeInstaller.Result.RequiresPlayLicense -> {
                        lastIsPairIp = true
                        direct.reason
                    }
                    is com.ejemplo.locksuite.store.fdfe.PlayDirectFdfeInstaller.Result.NoSpace -> direct.reason
                    is com.ejemplo.locksuite.store.fdfe.PlayDirectFdfeInstaller.Result.SignatureMismatch -> direct.reason
                    is com.ejemplo.locksuite.store.fdfe.PlayDirectFdfeInstaller.Result.PaidApp,
                    is com.ejemplo.locksuite.store.fdfe.PlayDirectFdfeInstaller.Result.FallbackRecommended -> {
                        val reason = when (direct) {
                            is com.ejemplo.locksuite.store.fdfe.PlayDirectFdfeInstaller.Result.PaidApp -> direct.reason
                            is com.ejemplo.locksuite.store.fdfe.PlayDirectFdfeInstaller.Result.FallbackRecommended -> direct.reason
                        }
                        if (fallbackVariant != null && !isCancelled() &&
                            direct is com.ejemplo.locksuite.store.fdfe.PlayDirectFdfeInstaller.Result.FallbackRecommended
                        ) {
                            DiagLog.w("store", "Play directo falló para $packageName ($reason); probando caché de respaldo")
                            report(0)
                            downloadAuroraWithSelfHeal(
                                app = app,
                                initialUrl = fallbackVariant.apkUrl,
                                packageName = packageName,
                                label = label,
                                initialSha256 = fallbackVariant.sha256,
                                isUpdate = isUpdate,
                                quiet = false,
                                fallbackUrls = fallbackVariant.fallbackUrls,
                                isCancelled = isCancelled,
                                onPhase = reportPhase,
                                report = report
                            )
                        } else {
                            reason
                        }
                    }
                }
            },
            onCancel = {
                com.ejemplo.locksuite.store.fdfe.PlayDirectDownloader.abortActiveDownload(packageName)
                SelfUpdater.abortActiveDownload(packageName)
            },
            onFinished = { err, cancelled ->
                clearProgress(app)
                if (cancelled) {
                    com.ejemplo.locksuite.mdm.AuroraStoreManager.clearPendingClaim(app, packageName)
                    DiagLog.i("store", "Cancelada ($packageName)")
                    toast(app, "Descarga cancelada")
                } else {
                    logStoreResult("play_direct", packageName, err)
                    if (err != null) {
                        com.ejemplo.locksuite.mdm.AuroraStoreManager.clearPendingClaim(app, packageName)
                        _lastFailure.value = InstallFailure(
                            id = failureSeq.incrementAndGet(),
                            packageName = packageName,
                            label = label,
                            isUpdate = isUpdate,
                            error = err,
                            allowPlayFallback = lastIsPairIp || (
                                !com.ejemplo.locksuite.mdm.UpdateRoutePlanner.isNoSpaceMessage(err) &&
                                    !isApiRequirementError(err)
                                ),
                            isPairIp = lastIsPairIp
                        )
                        if (!lastIsPairIp) toast(app, err)
                    } else {
                        if (!isUpdate && com.ejemplo.locksuite.mdm.PlayStoreManager.isOffered(app, packageName)) {
                            try {
                                com.ejemplo.locksuite.mdm.PlayStoreManager.claimInstalledByStore(app, packageName)
                            } catch (_: Throwable) {
                            }
                        }
                        val msg = if (isUpdate) "$label actualizada con éxito" else "$label instalada con éxito"
                        toast(app, msg)
                    }
                }
            }
        )
    }

    /**
     * Encola o inicia la instalación/actualización silenciosa de una app (con SHA-256 obligatorio).
     */
    fun enqueueAuroraApp(
        context: Context,
        apkUrl: String,
        packageName: String,
        label: String,
        sha256: String,
        isUpdate: Boolean,
        fallbackUrls: List<String> = emptyList()
    ): StoreInstallCore.EnqueueResult {
        val app = context.applicationContext ?: context
        val modeLabel = if (isUpdate) "actualización" else "instalación"
        DiagLog.i("store", "Encolando $modeLabel silenciosa ($packageName)")
        return core.enqueue(
            key = packageName,
            work = { report, reportPhase, isCancelled ->
                downloadAuroraWithSelfHeal(
                    app = app,
                    initialUrl = apkUrl,
                    packageName = packageName,
                    label = label,
                    initialSha256 = sha256,
                    isUpdate = isUpdate,
                    quiet = false,
                    fallbackUrls = fallbackUrls,
                    isCancelled = isCancelled,
                    onPhase = reportPhase,
                    report = report
                )
            },
            onCancel = { SelfUpdater.abortActiveDownload(packageName) },
            onFinished = { err, cancelled ->
                clearProgress(app)
                if (cancelled) {
                    com.ejemplo.locksuite.mdm.AuroraStoreManager.clearPendingClaim(app, packageName)
                    DiagLog.i("store", "Cancelada ($packageName)")
                    toast(app, "Descarga cancelada")
                } else {
                    logStoreResult("silenciosa", packageName, err)
                    if (err != null) {
                        com.ejemplo.locksuite.mdm.AuroraStoreManager.clearPendingClaim(app, packageName)
                        _lastFailure.value = InstallFailure(
                            id = failureSeq.incrementAndGet(),
                            packageName = packageName,
                            label = label,
                            isUpdate = isUpdate,
                            error = err,
                            allowPlayFallback = !com.ejemplo.locksuite.mdm.UpdateRoutePlanner.isNoSpaceMessage(err) &&
                                !isApiRequirementError(err)
                        )
                        toast(app, err)
                    } else {
                        val msg = if (isUpdate) "$label actualizada con éxito" else "$label instalada con éxito"
                        toast(app, msg)
                    }
                }
            }
        )
    }

    /**
     * Instala o actualiza en silencio una app de Tienda Aurora (con SHA-256 obligatorio).
     * @return true si arrancó o quedó en cola; false si ya estaba en cola o la cola está llena.
     */
    fun installAuroraApp(
        context: Context,
        apkUrl: String,
        packageName: String,
        label: String,
        sha256: String,
        isUpdate: Boolean
    ): Boolean {
        val res = enqueueAuroraApp(context, apkUrl, packageName, label, sha256, isUpdate)
        return res == StoreInstallCore.EnqueueResult.STARTED || res == StoreInstallCore.EnqueueResult.QUEUED
    }

    /**
     * Encola actualizaciones secuenciales de Tienda Aurora en la cola FIFO del proceso.
     */
    fun installAuroraBatch(context: Context, items: List<AuroraBatchItem>): Boolean {
        if (items.isEmpty()) return false
        val app = context.applicationContext ?: context
        var enqueued = 0
        for (item in items) {
            val res = enqueueAuroraApp(
                context = app,
                apkUrl = item.apkUrl,
                packageName = item.packageName,
                label = item.label,
                sha256 = item.sha256,
                isUpdate = item.isUpdate,
                fallbackUrls = item.fallbackUrls
            )
            if (res == StoreInstallCore.EnqueueResult.STARTED || res == StoreInstallCore.EnqueueResult.QUEUED) {
                enqueued++
            } else if (res == StoreInstallCore.EnqueueResult.REJECTED) {
                break
            }
        }
        return enqueued > 0
    }

    /**
     * Instala o actualiza silenciosamente una app ordenada por el administrador (`INSTALL_APP`),
     * verificando SHA-256 (y firma digital si ya está instalada) y limpiando `hide_`/`suspend_`
     * residuales justo antes del commit para que `PackageReceiver` no la re-bloquee.
     *
     * No muestra Toasts ni la reclama en `PlayStoreManager`.
     */
    fun installRemoteAdminApp(
        context: Context,
        packageName: String,
        label: String,
        apkUrl: String,
        sha256: String,
        isUpdate: Boolean,
        fallbackUrls: List<String> = emptyList(),
        onProgress: (Int) -> Unit,
        onFinished: (String?) -> Unit
    ): Boolean {
        val app = context.applicationContext ?: context
        return core.start(
            key = packageName,
            work = { report ->
                SelfUpdater.downloadAndInstallApk(
                    context = app,
                    apkUrl = apkUrl,
                    packageName = packageName,
                    label = label,
                    sha256 = sha256,
                    quiet = true,
                    awaitSystemInstall = true,
                    preInstallCheck = { file ->
                        if (isUpdate) {
                            verifyAuroraUpdateSignature(app, file, packageName)?.let { return@downloadAndInstallApk it }
                        }
                        try {
                            PrefsHelper.getMdmPrefs(app).edit()
                                .putBoolean("hide_$packageName", false)
                                .putBoolean("suspend_$packageName", false)
                                .commit()
                            com.ejemplo.locksuite.mdm.AppUnhideGuard.clear(app, packageName)
                        } catch (_: Exception) {
                        }
                        null
                    },
                    fallbackUrls = fallbackUrls
                ) { progress ->
                    report(progress)
                    reportProgress(app, progress)
                    onProgress(progress)
                }
            },
            onFinished = { err ->
                clearProgress(app)
                onFinished(err)
            }
        )
    }

    /** Busca e instala la versión nueva de LockSuite. false si ya hay una instalación en curso. */
    @JvmOverloads
    fun selfUpdate(
        context: Context,
        showToasts: Boolean = true,
        channel: String = com.ejemplo.locksuite.mdm.BetaUpdatePolicy.CHANNEL_STABLE
    ): Boolean {
        val app = context.applicationContext ?: context
        return core.start(
            key = SELF_KEY,
            work = { report ->
                SelfUpdater.checkAndPerformUpdate(app, showToasts, channel) { progress ->
                    report(progress)
                    reportProgress(app, progress)
                }
            },
            onFinished = { err ->
                clearProgress(app)
                if (err != null) toast(app, err)
            }
        )
    }

    /** Busca e instala la última versión del canal Beta de LockSuite. */
    fun selfUpdateBeta(context: Context, showToasts: Boolean = true): Boolean =
        selfUpdate(context, showToasts, com.ejemplo.locksuite.mdm.BetaUpdatePolicy.CHANNEL_BETA)
}
