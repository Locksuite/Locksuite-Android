package com.ejemplo.locksuite.util

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import android.widget.Toast
import com.ejemplo.locksuite.mdm.AuroraStoreCatalog
import com.ejemplo.locksuite.mdm.DownloadResumePolicy
import com.ejemplo.locksuite.mdm.OtaUrlResolver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

object SelfUpdater {
    private const val MAX_APK_DOWNLOAD_BYTES = 460L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES = 1024 * 1024
    private val SAFE_PACKAGE_REGEX = Regex("^[a-zA-Z0-9_.]+$")

    data class InstallOutcome(val status: Int, val message: String?)

    private val activeConnections = ConcurrentHashMap<String, HttpURLConnection>()
    private val activeCancelled = ConcurrentHashMap.newKeySet<String>()
    private val pendingInstallAwaiters = ConcurrentHashMap<String, CompletableDeferred<InstallOutcome>>()
    private val activeSystemCommits = java.util.concurrent.atomic.AtomicInteger(0)

    internal fun hasActiveSystemCommit(): Boolean = activeSystemCommits.get() > 0

    internal fun markSystemInstallCommitStarted() {
        activeSystemCommits.incrementAndGet()
    }

    internal fun onSystemInstallCommitFinished() {
        activeSystemCommits.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    internal fun resetActiveSystemCommits() {
        activeSystemCommits.set(0)
    }

    private fun installedVersionCodeOf(context: Context, packageName: String): Long = try {
        val info = context.packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (_: Exception) {
        -1L
    }

    /**
     * Marca una descarga activa como cancelada y desconecta su socket en un hilo de fondo
     * para abortar lecturas bloqueadas en <200 ms sin disparar `NetworkOnMainThreadException`.
     */
    fun abortActiveDownload(packageName: String) {
        if (packageName.isBlank()) return
        activeCancelled.add(packageName)
        val conn = activeConnections.remove(packageName) ?: return
        val t = Thread({
            try {
                conn.disconnect()
            } catch (_: Throwable) {
            }
        }, "LockSuite-AbortDl")
        t.isDaemon = true
        t.start()
    }

    /** Llamado desde `PackageInstallStatusReceiver` cuando Android termina o rechaza la sesión. */
    fun onPackageInstallStatus(packageName: String?, status: Int, message: String?) {
        if (packageName.isNullOrBlank()) return
        pendingInstallAwaiters.remove(packageName)?.complete(InstallOutcome(status, message))
    }

    suspend fun checkAndPerformUpdate(
        context: Context,
        showToasts: Boolean = false,
        channel: String = com.ejemplo.locksuite.mdm.BetaUpdatePolicy.CHANNEL_STABLE,
        onProgress: ((Int) -> Unit)? = null
    ): String? {
        val normalizedChannel = com.ejemplo.locksuite.mdm.BetaUpdatePolicy.normalizeChannel(channel)
        val isBeta = com.ejemplo.locksuite.mdm.BetaUpdatePolicy.isBetaChannel(normalizedChannel)
        return withContext(Dispatchers.IO) {
            var temporaryInstallAccessPrepared = false
            var installCommitSubmitted = false
            var tempFile: File? = null
            try {
                if (showToasts) {
                    val searchMsg = if (isBeta) "Buscando actualización Beta de LockSuite..." else "Buscando actualizaciones de LockSuite..."
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, searchMsg, Toast.LENGTH_SHORT).show()
                    }
                }

                val responseText = fetchVersionManifest(normalizedChannel)
                val json = JSONObject(responseText)
                val serverVersionCode = json.optInt("versionCode", 0)
                val apkUrl = json.optString("url", "")
                val manifestFallbacks = mutableListOf<String>()
                val fbArr = json.optJSONArray("fallbackUrls")
                if (fbArr != null) {
                    for (i in 0 until fbArr.length()) {
                        fbArr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { manifestFallbacks.add(it) }
                    }
                }
                // 10/9/2026 — la mitad de B.6 que corresponde al OTA. Opcional a propósito:
                // acá Android ya exige la misma firma para reemplazar el paquete, y el OTA
                // es la vía de rescate de un equipo — un `version.json` viejo sin hash que
                // impidiera actualizar dejaría equipos sin poder recibir el arreglo de lo
                // que sea que esté roto. Mismo criterio que el techo de 120 s del arranque
                // protegido en B.16: "es preferible unos minutos sin filtrar a un ladrillo".
                // En la Tienda, en cambio, es OBLIGATORIO. Ver util/ApkChecksum.kt.
                val expectedSha256 = json.optString("sha256", "")

                val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
                val currentVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pInfo.longVersionCode.toInt()
                } else {
                    @Suppress("DEPRECATION")
                    pInfo.versionCode
                }

                if (serverVersionCode <= currentVersionCode) {
                    if (showToasts) {
                        val upToDateMsg = if (isBeta) {
                            "LockSuite ya está en la última Beta (v${pInfo.versionName})"
                        } else {
                            "LockSuite ya está actualizado (v${pInfo.versionName})"
                        }
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, upToDateMsg, Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@withContext null
                }

                if (showToasts) {
                    val dlMsg = if (isBeta) "Descargando actualización Beta de LockSuite..." else "Descargando actualización de LockSuite..."
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, dlMsg, Toast.LENGTH_SHORT).show()
                    }
                }

                tempFile = File.createTempFile("locksuite_update_", ".apk", context.cacheDir)
                val targetFile = tempFile
                val downloadErr = downloadApkWithResume(
                    context = context,
                    apkUrl = apkUrl,
                    packageName = context.packageName,
                    destFile = targetFile,
                    appendCacheBuster = true,
                    fallbackUrls = manifestFallbacks,
                    expectedSha256 = expectedSha256,
                    isCancelled = null,
                    onProgress = onProgress
                )
                if (downloadErr != null) {
                    return@withContext downloadErr
                }

                // Igual que en la Tienda: contra el archivo ya en disco y ANTES de levantar
                // las restricciones de instalación. Acá la ausencia de hash NO bloquea
                // (ver arriba); lo que bloquea es un hash publicado que no coincide, que
                // es la única señal inequívoca de que el archivo no es el que se subió.
                com.ejemplo.locksuite.util.ApkChecksum.blockSelfUpdate(targetFile, expectedSha256)?.let { error ->
                    targetFile.delete()
                    if (showToasts) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                        }
                    }
                    return@withContext error
                }

                if (showToasts) {
                    val instMsg = if (isBeta) "Instalando actualización Beta de LockSuite..." else "Instalando actualización de LockSuite..."
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, instMsg, Toast.LENGTH_SHORT).show()
                    }
                }

                // Levantar restricciones ANTES de crear la sesión (Android valida al crear, no al commit)
                if (!prepareTemporaryInstallAccess(context)) {
                    targetFile.delete()
                    return@withContext "No se pudieron preparar los permisos temporales de instalación."
                }
                temporaryInstallAccessPrepared = true

                val pm = context.packageManager
                val packageInstaller = pm.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(context.packageName)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }

                val sessionId = packageInstaller.createSession(params)
                val session = packageInstaller.openSession(sessionId)
                // session.close() en finally: antes, si la copia fallaba a mitad de
                // camino, "fis"/"out"/la sesión de PackageInstaller quedaban sin
                // cerrar (saltaba directo al catch de abajo), acumulando sesiones
                // colgadas ante fallos repetidos de auto-actualización.
                try {
                    val fileSize = targetFile.length().takeIf { it > 0L } ?: -1L
                    session.openWrite("COSU", 0, fileSize).use { out ->
                        FileInputStream(targetFile).use { fis ->
                            val buffer = ByteArray(65536)
                            var bytesRead: Int
                            while (fis.read(buffer).also { bytesRead = it } != -1) {
                                out.write(buffer, 0, bytesRead)
                            }
                            session.fsync(out)
                        }
                    }

                    val intent = Intent(context, com.ejemplo.locksuite.receiver.PackageInstallStatusReceiver::class.java)
                    val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    } else {
                        PendingIntent.FLAG_UPDATE_CURRENT
                    }
                    val pendingIntent = PendingIntent.getBroadcast(
                        context,
                        sessionId,
                        intent,
                        flags
                    )

                    markSystemInstallCommitStarted()
                    try {
                        session.commit(pendingIntent.intentSender)
                        installCommitSubmitted = true
                    } catch (e: Throwable) {
                        onSystemInstallCommitFinished()
                        throw e
                    }
                } finally {
                    if (!installCommitSubmitted) {
                        try { session.abandon() } catch (_: Exception) {}
                    }
                    try { session.close() } catch (_: Exception) {}
                }

                return@withContext null
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 19/11/2026 (B.125, T4): una CANCELACIÓN no es un error de instalación. Antes
                // la tragaba el `catch (e: Exception)` de abajo y se mostraba como «Error de
                // actualización: rememberCoroutineScope left the composition» (así se perdió la
                // instalación de «Fondos» el 16/11). Se hace la misma limpieza y se vuelve a lanzar.
                if (temporaryInstallAccessPrepared && !installCommitSubmitted) {
                    com.ejemplo.locksuite.mdm.PolicyManager(context).restoreInstallRestrictions()
                }
                throw e
            } catch (e: Exception) {
                if (temporaryInstallAccessPrepared && !installCommitSubmitted) {
                    com.ejemplo.locksuite.mdm.PolicyManager(context).restoreInstallRestrictions()
                }
                Log.e("SelfUpdater", "Error de actualización", e)
                return@withContext "Error de actualización: ${e.message}"
            } finally {
                tempFile?.let {
                    try {
                        if (it.exists()) it.delete()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    /**
     * Descarga e instala un APK de la **Tienda administrada**, en silencio, como Device Owner.
     *
     * @param sha256 huella publicada en la entrada de `storeApps`. **Obligatoria**: sin
     *   ella no se instala. Ver `util/ApkChecksum.kt` para el porqué completo — en dos
     *   líneas: esta ruta instala paquetes que NO están instalados, así que
     *   `ApkSignatureVerifier` (B.37) no tiene contra qué comparar, y sin el hash
     *   cualquiera que pueda cambiar el contenido servido en `apkUrl` consigue ejecución
     *   silenciosa con privilegios en toda la flota.
     *
     * Parámetros agregados el 26/10/2026 (B.97) para la actualización silenciosa de apps
     * desde la Tienda (`HostedAppUpdater`). Los tres tienen valores por omisión que dejan
     * la Tienda del celular EXACTAMENTE como estaba:
     *
     * @param quiet sin los Toast de "Iniciando descarga…" / "Instalando…": la
     *   actualización tiene su propia notificación y su registro paso a paso.
     * @param isCancelled se consulta entre bloques de la descarga; si devuelve true se
     *   corta, se borra el archivo y no se levanta ninguna restricción.
     * @param preInstallCheck se llama con el APK YA BAJADO y con su sha256 YA VERIFICADO,
     *   y ANTES de levantar las restricciones de instalación y de abrir la sesión de
     *   PackageInstaller. Si devuelve un texto, no se instala y ese texto es el error. Es
     *   donde la actualización mira que la copia sea más nueva, de la misma firma y de una
     *   arquitectura que corra en el equipo — preguntas que la Tienda (primera
     *   instalación) no necesita hacerse.
     *
     * ⚠️ `onProgress` tiene que seguir siendo el ÚLTIMO parámetro: la Tienda del celular
     * (LoginActivity) lo pasa como lambda final, `downloadAndInstallApk(...) { progress -> }`,
     * y Kotlin le da la lambda final al último parámetro. Con otro parámetro de tipo
     * función al final, esa llamada deja de compilar (y el chequeo de tipos sin Compose no
     * lo ve, porque LoginActivity queda afuera).
     */
    suspend fun downloadAndInstallApk(
        context: Context,
        apkUrl: String,
        packageName: String,
        label: String,
        sha256: String? = null,
        quiet: Boolean = false,
        isCancelled: (() -> Boolean)? = null,
        preInstallCheck: ((File) -> String?)? = null,
        awaitSystemInstall: Boolean = false,
        onPhaseChange: ((String) -> Unit)? = null,
        fallbackUrls: List<String> = emptyList(),
        onProgress: ((Int) -> Unit)? = null
    ): String? {
        return withContext(Dispatchers.IO) {
            if (!SAFE_PACKAGE_REGEX.matches(packageName)) {
                return@withContext "Nombre de paquete inválido para descarga."
            }
            activeCancelled.remove(packageName)
            var temporaryInstallAccessPrepared = false
            var installCommitSubmitted = false
            var finalError: String? = null
            var wasCancelled = false
            val partName = DownloadResumePolicy.partialCacheFileName(sha256)
            val usingPersistentPart = partName != null
            val tempFile = if (partName != null) {
                File(context.cacheDir, partName)
            } else {
                File.createTempFile("store_${packageName.replace('.', '_')}_", ".apk", context.cacheDir)
            }
            val isCancelledCheck: () -> Boolean = {
                (isCancelled?.invoke() == true) ||
                    (packageName in activeCancelled) ||
                    Thread.currentThread().isInterrupted
            }
            try {
                cleanupStaleStoreCacheFiles(context.cacheDir, keepFileName = tempFile.name)
                if (!quiet) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, "Iniciando descarga de $label...", Toast.LENGTH_SHORT).show()
                    }
                }

                // Reutilizar archivo completo ya en caché si supera el SHA-256 sin tocar red.
                val alreadyCompleteOnDisk = usingPersistentPart &&
                    tempFile.exists() &&
                    tempFile.length() > 0L &&
                    com.ejemplo.locksuite.util.ApkChecksum.blockStoreInstall(tempFile, sha256, label) == null

                if (alreadyCompleteOnDisk) {
                    onProgress?.invoke(100)
                } else {
                    var preFreeMb = UpdateFlowManager.freeSpaceMb(context)
                    if (preFreeMb in 0L until 200L) {
                        evictOtherPartialFiles(context.cacheDir, keepFileName = tempFile.name)
                        preFreeMb = UpdateFlowManager.freeSpaceMb(context)
                    }
                    if (preFreeMb in 0L until 200L) {
                        finalError = "Espacio insuficiente: quedan $preFreeMb MB libres en el equipo."
                        return@withContext finalError
                    }

                    val appendCacheBuster = OtaUrlResolver.shouldAppendCacheBuster(apkUrl)
                    val downloadErr = downloadApkWithResume(
                        context = context,
                        apkUrl = apkUrl,
                        packageName = packageName,
                        destFile = tempFile,
                        appendCacheBuster = appendCacheBuster,
                        fallbackUrls = fallbackUrls,
                        expectedSha256 = sha256,
                        isCancelled = isCancelledCheck,
                        onProgress = onProgress
                    )
                    if (downloadErr != null) {
                        wasCancelled = isCancelledCheck() || downloadErr.contains("cancelad", ignoreCase = true)
                        finalError = downloadErr
                        return@withContext downloadErr
                    }
                }

                // ── B.6, POR FIN CERRADO PARA LA TIENDA (10/9/2026) ──
                //
                // Va ACÁ y no más abajo, y el orden importa: se verifica contra el archivo
                // YA EN DISCO y ANTES de levantar las restricciones de instalación y de
                // abrir la sesión de PackageInstaller. Si se verificara después, un APK que
                // no es el publicado habría llegado igual a tener el equipo con
                // DISALLOW_INSTALL_APPS levantado durante la comprobación.
                //
                // Falla CERRADO: sin sha256 publicado, no se instala. No hay interruptor
                // para saltearlo, a propósito — ver el comentario de ApkChecksum y B.31
                // (A Bloq tiene este mismo código con un `return true // TEMPORARILY
                // BYPASS` adentro: una verificación que parece existir y no existe).
                com.ejemplo.locksuite.util.ApkChecksum.blockStoreInstall(tempFile, sha256, label)?.let { error ->
                    tempFile.delete()
                    finalError = error
                    if (!quiet) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                        }
                    }
                    return@withContext error
                }

                // B.97: el juicio de quien llama, con el archivo ya verificado y TODAVÍA
                // sin haber tocado ninguna restricción. Ver el KDoc.
                if (preInstallCheck != null) {
                    val rechazo = preInstallCheck(tempFile)
                    if (rechazo != null) {
                        tempFile.delete()
                        finalError = rechazo
                        return@withContext rechazo
                    }
                }
                if (isCancelledCheck()) {
                    wasCancelled = true
                    tempFile.delete()
                    finalError = "Actualización cancelada"
                    return@withContext finalError
                }

                val prepared = SplitApkInstaller.prepareForInstall(context, tempFile, packageName)
                if (prepared is SplitApkInstaller.PrepareResult.Error) {
                    tempFile.delete()
                    finalError = prepared.message
                    if (!quiet) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, prepared.message, Toast.LENGTH_LONG).show()
                        }
                    }
                    return@withContext prepared.message
                }
                if (prepared is SplitApkInstaller.PrepareResult.ReadySplits && prepared.hasObb) {
                    Log.w("SelfUpdater", "El paquete $label contiene archivos OBB adicionales que no se instalan por PackageInstaller")
                }
                if (isCancelledCheck()) {
                    wasCancelled = true
                    tempFile.delete()
                    finalError = "Actualización cancelada"
                    return@withContext finalError
                }

                onPhaseChange?.invoke("installing")
                if (!quiet) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, "Instalando $label en segundo plano...", Toast.LENGTH_SHORT).show()
                    }
                }

                // 22/9/2026 — anotar QUÉ paquete está instalando la Tienda, antes del
                // commit. Con la instalación bloqueada, `PackageReceiver` desinstala todo
                // paquete nuevo que no esté en la lista local `allowed_packages`, y la
                // Tienda instala lo permitido en `globalSettings/allowedPackages`: sin esta
                // marca, la app recién bajada se desinstalaba sola. Ver PackageReceiver.
                com.ejemplo.locksuite.receiver.PackageReceiver.markStoreInstall(context, packageName)

                // Levantar restricciones ANTES de crear la sesión (Android valida al crear, no al commit)
                if (!prepareTemporaryInstallAccess(context)) {
                    finalError = "No se pudieron preparar los permisos temporales de instalación."
                    return@withContext finalError
                }
                temporaryInstallAccessPrepared = true

                val versionBefore = installedVersionCodeOf(context, packageName)
                val awaiter = if (awaitSystemInstall) {
                    CompletableDeferred<InstallOutcome>().also { pendingInstallAwaiters[packageName] = it }
                } else {
                    null
                }
                try {
                    val suppressReceiverToast = quiet || awaitSystemInstall
                    if (prepared is SplitApkInstaller.PrepareResult.ReadySplits) {
                        markSystemInstallCommitStarted()
                        try {
                            SplitApkInstaller.commitSplitSession(
                                context = context,
                                bundleFile = tempFile,
                                packageName = packageName,
                                splits = prepared.splits,
                                totalBytes = prepared.totalBytes,
                                isCancelled = isCancelledCheck,
                                silent = suppressReceiverToast
                            )
                            installCommitSubmitted = true
                        } catch (e: Throwable) {
                            onSystemInstallCommitFinished()
                            throw e
                        }
                    } else {
                        val pm = context.packageManager
                        val packageInstaller = pm.packageInstaller
                        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                        params.setAppPackageName(packageName)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                        }

                        val sessionId = packageInstaller.createSession(params)
                        val session = packageInstaller.openSession(sessionId)
                        // Mismo problema que en checkAndPerformUpdate: session.close() se
                        // mueve a un finally para que "fis"/"out"/la sesión siempre se
                        // cierren, incluso si la copia falla a mitad de camino.
                        try {
                            val fileSize = tempFile.length().takeIf { it > 0L } ?: -1L
                            session.openWrite("COSU", 0, fileSize).use { out ->
                                FileInputStream(tempFile).use { fis ->
                                    val buffer = ByteArray(65536)
                                    var bytesRead: Int
                                    while (fis.read(buffer).also { bytesRead = it } != -1) {
                                        if (isCancelledCheck()) {
                                            throw IOException("Actualización cancelada")
                                        }
                                        out.write(buffer, 0, bytesRead)
                                    }
                                    session.fsync(out)
                                }
                            }

                            // B.97: el paquete va también en un extra propio. EXTRA_PACKAGE_NAME no lo
                            // ponen todos los Android en las fallas, y sin él PackageInstallStatusReceiver
                            // no sabría a qué actualización corresponde el resultado.
                            val intent = Intent(context, com.ejemplo.locksuite.receiver.PackageInstallStatusReceiver::class.java)
                                .putExtra(com.ejemplo.locksuite.receiver.PackageInstallStatusReceiver.EXTRA_LS_PACKAGE, packageName)
                                .putExtra(com.ejemplo.locksuite.receiver.PackageInstallStatusReceiver.EXTRA_SILENT, suppressReceiverToast)
                            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                            } else {
                                PendingIntent.FLAG_UPDATE_CURRENT
                            }
                            val pendingIntent = PendingIntent.getBroadcast(
                                context,
                                sessionId,
                                intent,
                                flags
                            )

                            markSystemInstallCommitStarted()
                            try {
                                session.commit(pendingIntent.intentSender)
                                installCommitSubmitted = true
                            } catch (e: Throwable) {
                                onSystemInstallCommitFinished()
                                throw e
                            }
                        } finally {
                            if (!installCommitSubmitted) {
                                try { session.abandon() } catch (_: Exception) {}
                            }
                            try { session.close() } catch (_: Exception) {}
                        }
                    }

                    if (awaiter != null && installCommitSubmitted) {
                        val outcome = withTimeoutOrNull(180_000L) { awaiter.await() }
                        if (outcome == null) {
                            val versionAfter = installedVersionCodeOf(context, packageName)
                            if (versionAfter <= versionBefore || versionAfter < 0L) {
                                finalError = "Tiempo de espera agotado al instalar $label"
                                return@withContext finalError
                            }
                        } else if (outcome.status != PackageInstaller.STATUS_SUCCESS) {
                            val detail = outcome.message?.takeIf { it.isNotBlank() } ?: "código ${outcome.status}"
                            finalError = "Error al instalar $label: $detail"
                            return@withContext finalError
                        }
                    }
                } finally {
                    if (awaiter != null) {
                        pendingInstallAwaiters.remove(packageName, awaiter)
                    }
                }

                return@withContext null
            } catch (e: kotlinx.coroutines.CancellationException) {
                wasCancelled = true
                finalError = "Actualización cancelada"
                // 19/11/2026 (B.125, T4): una CANCELACIÓN no es un «Error al instalar». Antes
                // este mismo `catch (e: Exception)` se la tragaba y la informaba como error
                // (`rememberCoroutineScope left the composition`, «Fondos», 16/11). Misma limpieza
                // y se vuelve a lanzar; el `finally` de abajo borra el temporal.
                if (temporaryInstallAccessPrepared && !installCommitSubmitted) {
                    com.ejemplo.locksuite.mdm.PolicyManager(context).restoreInstallRestrictions()
                }
                throw e
            } catch (e: Exception) {
                if (isCancelledCheck()) {
                    wasCancelled = true
                    finalError = "Actualización cancelada"
                } else {
                    finalError = "Error al instalar $label: ${e.message}"
                }
                if (temporaryInstallAccessPrepared && !installCommitSubmitted) {
                    com.ejemplo.locksuite.mdm.PolicyManager(context).restoreInstallRestrictions()
                }
                Log.e("SelfUpdater", "Error al instalar $label", e)
                return@withContext finalError
            } finally {
                activeCancelled.remove(packageName)
                val shouldDelete = installCommitSubmitted ||
                    !usingPersistentPart ||
                    !DownloadResumePolicy.shouldKeepPartialOnFailure(finalError, wasCancelled)
                if (shouldDelete) {
                    if (tempFile.exists()) {
                        try { tempFile.delete() } catch (_: Exception) {}
                    }
                } else if (tempFile.exists()) {
                    try { tempFile.setLastModified(System.currentTimeMillis()) } catch (_: Exception) {}
                }
            }
        }
    }

    /**
     * Instala directamente una lista de archivos `.apk` (base + splits ya descargados y verificados
     * por Camino A FDFE) sin contenedor ZIP intermedio, reutilizando los guards Device Owner,
     * `activeSystemCommits` y `pendingInstallAwaiters` de [SelfUpdater].
     */
    suspend fun commitLocalApkFiles(
        context: Context,
        packageName: String,
        label: String,
        apkFiles: List<Pair<String, File>>,
        quiet: Boolean = true,
        isCancelled: (() -> Boolean)? = null,
        onPhaseChange: ((String) -> Unit)? = null,
        awaitSystemInstall: Boolean = true
    ): String? {
        return withContext(Dispatchers.IO) {
            val isCancelledCheck = {
                isCancelled?.invoke() == true || activeCancelled.contains(packageName)
            }
            if (isCancelledCheck()) {
                activeCancelled.remove(packageName)
                return@withContext "Actualización cancelada"
            }
            var temporaryInstallAccessPrepared = false
            var installCommitSubmitted = false
            try {
                onPhaseChange?.invoke("installing")
                com.ejemplo.locksuite.receiver.PackageReceiver.markStoreInstall(context, packageName)

                if (!prepareTemporaryInstallAccess(context)) {
                    return@withContext "No se pudieron preparar los permisos temporales de instalación."
                }
                temporaryInstallAccessPrepared = true

                val versionBefore = installedVersionCodeOf(context, packageName)
                val awaiter = if (awaitSystemInstall) {
                    CompletableDeferred<InstallOutcome>().also { pendingInstallAwaiters[packageName] = it }
                } else {
                    null
                }
                try {
                    val suppressReceiverToast = quiet || awaitSystemInstall
                    markSystemInstallCommitStarted()
                    try {
                        SplitApkInstaller.commitApkFiles(
                            context = context,
                            packageName = packageName,
                            apkFiles = apkFiles,
                            isCancelled = isCancelledCheck,
                            silent = suppressReceiverToast
                        )
                        installCommitSubmitted = true
                    } catch (e: Throwable) {
                        onSystemInstallCommitFinished()
                        throw e
                    }

                    if (awaiter != null && installCommitSubmitted) {
                        val outcome = withTimeoutOrNull(180_000L) { awaiter.await() }
                        if (outcome == null) {
                            val versionAfter = installedVersionCodeOf(context, packageName)
                            if (versionAfter <= versionBefore || versionAfter < 0L) {
                                return@withContext "Tiempo de espera agotado al instalar $label"
                            }
                        } else if (outcome.status != PackageInstaller.STATUS_SUCCESS) {
                            val detail = outcome.message?.takeIf { it.isNotBlank() } ?: "código ${outcome.status}"
                            return@withContext "Error al instalar $label: $detail"
                        }
                    }
                } finally {
                    if (awaiter != null) {
                        pendingInstallAwaiters.remove(packageName, awaiter)
                    }
                }
                null
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (temporaryInstallAccessPrepared && !installCommitSubmitted) {
                    com.ejemplo.locksuite.mdm.PolicyManager(context).restoreInstallRestrictions()
                }
                throw e
            } catch (e: Exception) {
                if (temporaryInstallAccessPrepared && !installCommitSubmitted) {
                    com.ejemplo.locksuite.mdm.PolicyManager(context).restoreInstallRestrictions()
                }
                if (isCancelledCheck()) "Actualización cancelada"
                else "Error al instalar $label: ${e.message}"
            } finally {
                activeCancelled.remove(packageName)
            }
        }
    }

    internal fun prepareTemporaryInstallAccess(context: Context): Boolean {
        try {
            PrefsHelper.getMdmPrefs(context)
                .edit()
                .putBoolean("mdm_install_in_progress", true)
                // Identidad de ESTA ventana de instalación para la red de seguridad de
                // UpdateFlowManager.healStaleInstall() (la alarma de 2 min no sobrevive
                // a un reinicio; sin esto la instalación quedaba abierta para siempre).
                .putLong(UpdateFlowManager.KEY_INSTALL_STARTED_AT, System.currentTimeMillis())
                .apply()

            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                ?: throw IllegalStateException("DevicePolicyManager no disponible")
            val adminComponent = android.content.ComponentName(context, com.ejemplo.locksuite.receiver.DeviceAdminReceiver::class.java)
            if (!dpm.isDeviceOwnerApp(context.packageName)) {
                throw IllegalStateException("LockSuite no es el propietario del dispositivo")
            }

            // Programar el cierre de seguridad antes de abrir la ventana de
            // instalación. Si no puede programarse, las políticas no se relajan.
            if (!scheduleInstallSafetyTimeout(context)) {
                throw IllegalStateException("No se pudo programar el cierre de seguridad de instalación")
            }

            dpm.clearUserRestriction(adminComponent, android.os.UserManager.DISALLOW_INSTALL_APPS)
            dpm.clearUserRestriction(adminComponent, android.os.UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)

            // Esperar a que Android propague el cambio de política antes de createSession()
            Thread.sleep(500)
            return true
        } catch (e: Exception) {
            Log.w("SelfUpdater", "Error al preparar permisos temporales de instalación: ${e.message}")
            com.ejemplo.locksuite.mdm.PolicyManager(context).restoreInstallRestrictions()
            return false
        }
    }

    private fun scheduleInstallSafetyTimeout(context: Context): Boolean {
        try {
            val intent = Intent(context, com.ejemplo.locksuite.receiver.PackageReceiver::class.java).apply {
                action = "INSTALL_SAFETY_TIMEOUT"
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(context, 9922, intent, flags)
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            val triggerAtMs = android.os.SystemClock.elapsedRealtime() + 120_000

            // ⚠️ 10/9/2026 — ES EL MISMO BUG QUE B.54 ARREGLÓ EN `UpdateFlowManager`, Y
            // ESTA COPIA HABÍA QUEDADO AFUERA.
            //
            // Desde Android 12 (API 31), `setExactAndAllowWhileIdle` exige permiso de
            // alarma exacta. Sin él lanza `SecurityException`, esta función devolvía
            // `false`, `prepareTemporaryInstallAccess()` tiraba `IllegalStateException`…
            // y entonces **la Tienda no instalaba absolutamente nada y la
            // autoactualización tampoco**, con el mensaje "No se pudieron preparar los
            // permisos temporales de instalación", que no dice ni de lejos que el
            // problema es un permiso de alarmas. El Manifest declara `SCHEDULE_EXACT_ALARM`
            // y `USE_EXACT_ALARM` desde B.54, así que en el caso normal hay permiso — pero
            // en Android 12 el usuario lo puede revocar desde Ajustes → Alarmas y
            // recordatorios, y ahí se caía la Tienda entera sin ninguna pista.
            //
            // Igual que en B.54: se verifica en caliente y se cae a `setAndAllowWhileIdle`,
            // que NO necesita permiso y dispara igual en Doze. **La red de seguridad
            // inexacta es infinitamente mejor que no abrir la ventana de instalación**:
            // acá el cierre de seguridad puede llegar unos minutos tarde, contra la
            // alternativa de que la Tienda no funcione nunca.
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                alarmManager.set(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pendingIntent)
            } else if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pendingIntent)
            } else {
                alarmManager.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pendingIntent)
                Log.w("SelfUpdater", "Sin permiso de alarma exacta: cierre de instalacion programado inexacto")
            }
            return true
        } catch (e: Exception) {
            Log.w("SelfUpdater", "Error al programar timeout de instalación: ${e.message}")
            return false
        }
    }

    private fun requireHttpsDownloadUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val parsed = try {
            java.net.URI(trimmed)
        } catch (e: Exception) {
            throw IOException("URL de descarga inválida", e)
        }
        val scheme = parsed.scheme
        val host = parsed.host
        if (scheme == null || !scheme.equals("https", ignoreCase = true) || host.isNullOrBlank()) {
            throw IOException("Solo se permiten descargas HTTPS válidas")
        }
        return trimmed
    }

    private const val STALE_CACHE_MAX_AGE_MS = 2L * 60L * 60L * 1000L

    fun isHttpNotFoundMessage(error: String?): Boolean =
        error != null && (error.contains("HTTP 404") || error.contains("HTTP 410"))

    fun isChecksumFailureMessage(error: String?): Boolean =
        error != null && (error.contains("huella", ignoreCase = true) || error.contains("sha-256", ignoreCase = true))

    private fun cleanupStaleStoreCacheFiles(cacheDir: File?, keepFileName: String? = null) {
        if (cacheDir == null || !cacheDir.isDirectory) return
        val cutoff = System.currentTimeMillis() - STALE_CACHE_MAX_AGE_MS
        try {
            cacheDir.listFiles()?.forEach { f ->
                val n = f.name
                if (keepFileName != null && n == keepFileName) return@forEach
                val isStoreTemp = (n.startsWith("store_") || n.startsWith("split_")) &&
                    (n.endsWith(".apk") || n.endsWith(".apks") || n.endsWith(".part"))
                if (isStoreTemp && f.lastModified() in 1L until cutoff) {
                    f.delete()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun evictOtherPartialFiles(cacheDir: File?, keepFileName: String? = null) {
        if (cacheDir == null || !cacheDir.isDirectory) return
        try {
            cacheDir.listFiles()?.forEach { f ->
                val n = f.name
                if (keepFileName != null && n == keepFileName) return@forEach
                if (n.startsWith(DownloadResumePolicy.PARTIAL_CACHE_PREFIX) &&
                    n.endsWith(DownloadResumePolicy.PARTIAL_CACHE_SUFFIX)
                ) {
                    f.delete()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun hasActiveInternetNetwork(context: Context): Boolean {
        return try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val net = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(net) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } else {
                @Suppress("DEPRECATION")
                val info = cm.activeNetworkInfo
                @Suppress("DEPRECATION")
                info != null && info.isConnected
            }
        } catch (_: Throwable) {
            true
        }
    }

    private fun sleepCancellable(ms: Long, isCancelled: (() -> Boolean)?): Boolean {
        var remaining = ms
        while (remaining > 0L) {
            if (isCancelled?.invoke() == true) return false
            val slice = minOf(remaining, 250L)
            try {
                Thread.sleep(slice)
            } catch (_: InterruptedException) {
                return false
            }
            remaining -= slice
        }
        return isCancelled?.invoke() != true
    }

    private fun waitForNetworkIfOffline(context: Context, isCancelled: (() -> Boolean)?): Boolean {
        if (hasActiveInternetNetwork(context)) return true
        var waited = 0L
        while (waited < DownloadResumePolicy.NETWORK_HANDOFF_WAIT_MAX_MS) {
            if (!sleepCancellable(500L, isCancelled)) return false
            if (hasActiveInternetNetwork(context)) return true
            waited += 500L
        }
        return isCancelled?.invoke() != true
    }

    private fun downloadApkWithResume(
        context: Context,
        apkUrl: String,
        packageName: String,
        destFile: File,
        appendCacheBuster: Boolean,
        fallbackUrls: List<String> = emptyList(),
        expectedSha256: String? = null,
        isCancelled: (() -> Boolean)?,
        onProgress: ((Int) -> Unit)?
    ): String? {
        val candidateUrls = OtaUrlResolver.expandDownloadUrls(apkUrl, fallbackUrls)
            .ifEmpty { listOf(apkUrl) }
        val isShaKeyedPart = destFile.name.startsWith(DownloadResumePolicy.PARTIAL_CACHE_PREFIX)
        val appCtx = context.applicationContext
        val pm = try {
            appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        } catch (_: Exception) {
            null
        }
        val wakeLock = try {
            pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "LockSuite:StoreDownload")
        } catch (_: Exception) {
            null
        }
        val wm = try {
            appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        } catch (_: Throwable) {
            null
        }
        val wifiLock = try {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wm?.createWifiLock(mode, "LockSuite:StoreDownloadWifi")
        } catch (_: Throwable) {
            null
        }
        try {
            wakeLock?.acquire(15L * 60L * 1000L)
        } catch (_: Throwable) {
        }
        try {
            wifiLock?.acquire()
        } catch (_: Throwable) {
        }

        try {
            var lastError: String? = null
            for ((idx, baseUrl) in candidateUrls.withIndex()) {
                if (isCancelled?.invoke() == true) {
                    return "Actualización cancelada"
                }
                if (idx > 0 && !isShaKeyedPart && destFile.exists()) {
                    try { FileOutputStream(destFile, false).close() } catch (_: Exception) {}
                }
                val useBuster = appendCacheBuster && OtaUrlResolver.shouldAppendCacheBuster(baseUrl)
                val targetUrl = if (!useBuster) {
                    baseUrl
                } else if (baseUrl.contains("?")) {
                    "$baseUrl&t=${System.currentTimeMillis()}"
                } else {
                    "$baseUrl?t=${System.currentTimeMillis()}"
                }
                val err = downloadFromSingleUrl(
                    appCtx = appCtx,
                    targetUrl = targetUrl,
                    packageName = packageName,
                    destFile = destFile,
                    expectedSha256 = expectedSha256,
                    isCancelled = isCancelled,
                    onProgress = onProgress
                )
                if (err == null) return null
                lastError = err
                if (isCancelled?.invoke() == true ||
                    err == "Actualización cancelada" ||
                    err.startsWith("Espacio insuficiente") ||
                    err.contains("tamaño máximo permitido")
                ) {
                    return err
                }
                if (idx + 1 < candidateUrls.size) {
                    Log.w("SelfUpdater", "Mirror $baseUrl falló para $packageName ($err); probando servidor de respaldo...")
                }
            }
            return lastError ?: "Error al descargar APK"
        } finally {
            try {
                if (wakeLock?.isHeld == true) wakeLock.release()
            } catch (_: Throwable) {
            }
            try {
                if (wifiLock?.isHeld == true) wifiLock.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun downloadFromSingleUrl(
        appCtx: Context,
        targetUrl: String,
        packageName: String,
        destFile: File,
        expectedSha256: String? = null,
        isCancelled: (() -> Boolean)?,
        onProgress: ((Int) -> Unit)?
    ): String? {
        var bytesDownloaded = if (destFile.exists()) destFile.length().coerceAtLeast(0L) else 0L
        var knownTotalBytes = -1L
        var trackedEtag: String? = null
        var lastReportedProgress = -1
        var lastNetworkError: String? = null
        var totalAttempts = 0
        var consecutiveNoProgress = 0

        while (DownloadResumePolicy.canContinueRetrying(totalAttempts, consecutiveNoProgress)) {
            totalAttempts++
            if (isCancelled?.invoke() == true) {
                return "Actualización cancelada"
            }
            if (totalAttempts > 1) {
                val delayMs = DownloadResumePolicy.nextRetryDelayMs(consecutiveNoProgress.coerceAtLeast(1))
                if (!sleepCancellable(delayMs, isCancelled)) {
                    return "Actualización cancelada"
                }
                if (!waitForNetworkIfOffline(appCtx, isCancelled)) {
                    return "Actualización cancelada"
                }
            }

            bytesDownloaded = if (destFile.exists()) destFile.length().coerceAtLeast(0L) else 0L
            var bytesAtStart = bytesDownloaded
            val extraHeaders = if (bytesDownloaded > 0L) {
                val map = LinkedHashMap<String, String>(2)
                map["Range"] = "bytes=$bytesDownloaded-"
                if (!trackedEtag.isNullOrBlank()) {
                    map["If-Range"] = trackedEtag
                }
                map
            } else {
                emptyMap()
            }

            try {
                val conn = openDownloadConnection(targetUrl, extraHeaders, packageName, isCancelled)
                try {
                    val code = conn.responseCode
                    if (code == 416) {
                        val expectedTotal = DownloadResumePolicy.parseContentRange416Total(conn.getHeaderField("Content-Range"))
                        val fileLen = if (destFile.exists()) destFile.length() else 0L
                        val shaNorm = expectedSha256?.trim().orEmpty()
                        if (expectedTotal > 0L && fileLen == expectedTotal && shaNorm.isNotEmpty()) {
                            val actualSha = com.ejemplo.locksuite.util.ApkChecksum.sha256Of(destFile)
                            if (actualSha != null && actualSha.equals(shaNorm, ignoreCase = true)) {
                                onProgress?.invoke(100)
                                return null
                            }
                        }
                        // El rango pedido ya excede o cambió en origen: reiniciar limpio
                        bytesDownloaded = 0L
                        bytesAtStart = 0L
                        knownTotalBytes = -1L
                        trackedEtag = null
                        try { FileOutputStream(destFile, false).close() } catch (_: Exception) {}
                        lastNetworkError = "HTTP 416"
                        consecutiveNoProgress++
                        continue
                    }
                    if (code == HttpURLConnection.HTTP_NOT_FOUND ||
                        code == HttpURLConnection.HTTP_GONE ||
                        code == HttpURLConnection.HTTP_FORBIDDEN ||
                        code == HttpURLConnection.HTTP_UNAUTHORIZED ||
                        code == HttpURLConnection.HTTP_BAD_REQUEST
                    ) {
                        return "Error al descargar APK: HTTP $code"
                    }
                    if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                        lastNetworkError = "HTTP $code"
                        consecutiveNoProgress++
                        continue
                    }

                    val respEtag = conn.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() }
                    val appendMode: Boolean
                    var rangeTotal = -1L

                    if (code == HttpURLConnection.HTTP_PARTIAL && bytesDownloaded > 0L) {
                        val parsedRange = DownloadResumePolicy.parseContentRange(conn.getHeaderField("Content-Range"))
                        val etagOk = DownloadResumePolicy.isEtagCompatible(trackedEtag, respEtag)
                        if (parsedRange == null || parsedRange.start != bytesDownloaded || !etagOk) {
                            Log.w(
                                "SelfUpdater",
                                "206 incompatible para $packageName (esperado=$bytesDownloaded, rango=${parsedRange?.start}, etagOk=$etagOk); reiniciando limpio"
                            )
                            bytesDownloaded = 0L
                            knownTotalBytes = -1L
                            trackedEtag = null
                            try { FileOutputStream(destFile, false).close() } catch (_: Exception) {}
                            lastNetworkError = "Respuesta parcial inconsistente"
                            consecutiveNoProgress++
                            continue
                        }
                        appendMode = true
                        rangeTotal = parsedRange.total
                        if (trackedEtag == null && respEtag != null) trackedEtag = respEtag
                    } else {
                        appendMode = false
                        bytesDownloaded = 0L
                        bytesAtStart = 0L
                        trackedEtag = respEtag
                    }

                    val respContentLen = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        conn.contentLengthLong
                    } else {
                        conn.contentLength.toLong()
                    }
                    val totalBytes = when {
                        rangeTotal > 0L -> rangeTotal
                        respContentLen > 0L && appendMode -> bytesDownloaded + respContentLen
                        respContentLen > 0L -> respContentLen
                        knownTotalBytes > 0L -> knownTotalBytes
                        else -> -1L
                    }
                    if (totalBytes > 0L) knownTotalBytes = totalBytes

                    if (totalBytes > MAX_APK_DOWNLOAD_BYTES) {
                        return "El paquete excede el tamaño máximo permitido (460 MB)."
                    }
                    if (totalBytes > 0L) {
                        val neededBytes = DownloadResumePolicy.remainingBytesNeeded(totalBytes, bytesDownloaded)
                        var freeMb = UpdateFlowManager.freeSpaceMb(appCtx)
                        val neededMb = com.ejemplo.locksuite.mdm.RemoteInstallPolicy.minRequiredFreeMb(neededBytes)
                        if (freeMb in 0L until neededMb) {
                            evictOtherPartialFiles(destFile.parentFile, keepFileName = destFile.name)
                            freeMb = UpdateFlowManager.freeSpaceMb(appCtx)
                        }
                        if (freeMb in 0L until neededMb) {
                            return "Espacio insuficiente en almacenamiento interno: quedan $freeMb MB libres y hacen falta ~$neededMb MB."
                        }
                        val resumePct = ((bytesDownloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        if (bytesDownloaded > 0L && resumePct != lastReportedProgress) {
                            lastReportedProgress = resumePct
                            onProgress?.invoke(resumePct)
                        }
                    }

                    conn.inputStream.use { input ->
                        FileOutputStream(destFile, appendMode).use { output ->
                            try {
                                val buffer = ByteArray(65536)
                                var bytesRead: Int
                                while (input.read(buffer).also { bytesRead = it } != -1) {
                                    if (isCancelled?.invoke() == true) {
                                        return "Actualización cancelada"
                                    }
                                    if (bytesDownloaded + bytesRead > MAX_APK_DOWNLOAD_BYTES) {
                                        return "El paquete excede el tamaño máximo permitido (460 MB)."
                                    }
                                    // Escribir primero al disco antes de avanzar el offset en memoria.
                                    output.write(buffer, 0, bytesRead)
                                    bytesDownloaded += bytesRead
                                    if (totalBytes > 0L) {
                                        val progress = ((bytesDownloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                        if (progress != lastReportedProgress) {
                                            lastReportedProgress = progress
                                            onProgress?.invoke(progress)
                                        }
                                    }
                                }
                            } finally {
                                try { output.flush() } catch (_: Throwable) {}
                            }
                        }
                    }

                    bytesDownloaded = if (destFile.exists()) destFile.length().coerceAtLeast(bytesDownloaded) else bytesDownloaded
                    if (knownTotalBytes > 0L && bytesDownloaded < knownTotalBytes) {
                        val delta = bytesDownloaded - bytesAtStart
                        if (delta >= DownloadResumePolicy.MIN_PROGRESS_FOR_RETRY_RESET_BYTES) {
                            consecutiveNoProgress = 0
                        } else {
                            consecutiveNoProgress++
                        }
                        lastNetworkError = "Descarga incompleta ($bytesDownloaded/$knownTotalBytes)"
                        continue
                    }
                    return null
                } finally {
                    activeConnections.remove(packageName, conn)
                    conn.disconnect()
                }
            } catch (e: IOException) {
                if (isCancelled?.invoke() == true) {
                    return "Actualización cancelada"
                }
                val msg = e.message ?: e.javaClass.simpleName
                if (msg.contains("URL de descarga inválida") || msg.contains("Solo se permiten descargas HTTPS")) {
                    return "Error al descargar APK: $msg"
                }
                bytesDownloaded = if (destFile.exists()) destFile.length().coerceAtLeast(0L) else 0L
                val delta = bytesDownloaded - bytesAtStart
                if (delta >= DownloadResumePolicy.MIN_PROGRESS_FOR_RETRY_RESET_BYTES) {
                    consecutiveNoProgress = 0
                } else {
                    consecutiveNoProgress++
                }
                Log.w("SelfUpdater", "Reintento $totalAttempts/${DownloadResumePolicy.MAX_TOTAL_ATTEMPTS} ($packageName, $bytesDownloaded bytes): $msg")
                lastNetworkError = msg
            }
        }
        return "Error al descargar APK tras $totalAttempts intentos: ${lastNetworkError ?: "conexión interrumpida"}"
    }

    /**
     * Abre una conexión HTTPS para descarga siguiendo redirecciones cross-domain (301, 302, 307, 308)
     * manualmente, exigiendo HTTPS estricto (sin distinguir mayúsculas/minúsculas) en la URL inicial
     * y en cada salto Location.
     */
    private fun openDownloadConnection(
        initialUrl: String,
        extraHeaders: Map<String, String> = emptyMap(),
        trackingKey: String? = null,
        isCancelled: (() -> Boolean)? = null,
        connectTimeoutMs: Int = 25_000,
        readTimeoutMs: Int = 60_000
    ): HttpURLConnection {
        var currentUrl = requireHttpsDownloadUrl(initialUrl)
        var redirects = 0
        while (redirects < 7) {
            if (isCancelled?.invoke() == true) {
                throw IOException("Actualización cancelada")
            }
            val conn = URL(currentUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "LockSuite-Updater/1.0")
            conn.setRequestProperty("Accept-Encoding", "identity")
            extraHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (!trackingKey.isNullOrBlank()) {
                activeConnections[trackingKey] = conn
                if (isCancelled?.invoke() == true) {
                    activeConnections.remove(trackingKey, conn)
                    conn.disconnect()
                    throw IOException("Actualización cancelada")
                }
            }
            try {
                conn.connect()
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                    code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == HttpURLConnection.HTTP_SEE_OTHER ||
                    code == 307 || code == 308
                ) {
                    val newLocation = conn.getHeaderField("Location")
                    if (!trackingKey.isNullOrBlank()) {
                        activeConnections.remove(trackingKey, conn)
                    }
                    conn.disconnect()
                    if (newLocation.isNullOrBlank()) {
                        throw IOException("Redirección HTTP $code sin cabecera Location")
                    }
                    val resolvedUrl = URL(URL(currentUrl), newLocation).toString()
                    currentUrl = requireHttpsDownloadUrl(resolvedUrl)
                    redirects++
                    continue
                }
                return conn
            } catch (e: Exception) {
                if (!trackingKey.isNullOrBlank()) {
                    activeConnections.remove(trackingKey, conn)
                }
                conn.disconnect()
                throw e
            }
        }
        throw IOException("Demasiadas redirecciones (7) al descargar el APK")
    }

    private fun fetchVersionManifest(
        channel: String = com.ejemplo.locksuite.mdm.BetaUpdatePolicy.CHANNEL_STABLE
    ): String {
        val isBeta = com.ejemplo.locksuite.mdm.BetaUpdatePolicy.isBetaChannel(channel)
        val manifestUrls = OtaUrlResolver.manifestUrlsForChannel(channel)
        var lastFailure: Exception? = null
        val candidates = mutableListOf<OtaUrlResolver.ManifestCandidate>()
        var webAppSucceeded = false
        for (manifestUrl in manifestUrls) {
            // firebaseapp.com es espejo del mismo Firebase Hosting que web.app; solo hace falta si web.app falló.
            if (manifestUrl.contains("firebaseapp.com") && webAppSucceeded) continue
            try {
                val urlWithCacheBuster = "$manifestUrl?t=${System.currentTimeMillis()}"
                val connection = openDownloadConnection(
                    initialUrl = urlWithCacheBuster,
                    connectTimeoutMs = 10_000,
                    readTimeoutMs = 10_000
                )
                try {
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                        throw IOException("HTTP ${connection.responseCode} al consultar $manifestUrl")
                    }
                    val raw = connection.inputStream.use { input ->
                        val baos = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        var total = 0
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > MAX_MANIFEST_BYTES) {
                                throw IOException("Manifiesto OTA excede límite de tamaño")
                            }
                            baos.write(buf, 0, read)
                        }
                        baos.toString(Charsets.UTF_8.name())
                    }
                    val parsed = JSONObject(raw)
                    val vc = parsed.optInt("versionCode", 0)
                    val apkUrl = parsed.optString("url", "")
                    if (vc > 0 && apkUrl.isNotBlank()) {
                        candidates.add(OtaUrlResolver.ManifestCandidate(manifestUrl, raw, vc))
                        if (manifestUrl.contains("locksuite-nueva.web.app")) {
                            webAppSucceeded = true
                        }
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                lastFailure = e
                Log.w("SelfUpdater", "No se pudo consultar manifiesto OTA ($channel): $manifestUrl", e)
            }
        }
        val best = OtaUrlResolver.pickHighestManifest(candidates, manifestUrls)
        if (best != null) {
            return best.rawJson
        }
        if (isBeta) {
            throw IOException("No hay ninguna actualización Beta publicada en este momento.", lastFailure)
        }
        throw IOException("No se pudo consultar ningún manifiesto OTA", lastFailure)
    }
}
