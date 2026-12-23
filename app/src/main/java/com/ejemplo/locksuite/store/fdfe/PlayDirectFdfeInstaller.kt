package com.ejemplo.locksuite.store.fdfe

import android.content.Context
import android.os.Build
import android.util.Log
import com.ejemplo.locksuite.mdm.BinaryManifestParser
import com.ejemplo.locksuite.util.ApkSignatureVerifier
import com.ejemplo.locksuite.util.SelfUpdater
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipFile

/**
 * Orquestador completo de **Camino A**:
 *   1. `FdfeClient.getDetails` -> verifica app gratuita (`offerType`, `micros`).
 *   2. `FdfeClient.getDelivery` (`purchase` -> `delivery` con `dtok`).
 *   3. `PlayDirectDownloader.downloadParts` (streaming, `downloadAuthCookie`, SHA-256/SHA-1).
 *   4. Validaciones locales fail-closed ANTES de levantar restricciones Device Owner:
 *      - `AndroidManifest.xml` de `base.apk`: `packageName` y `minSdkVersion`.
 *      - Detección de PairIP (`com.pairip.licensecheck`) cuando `checkPairIp = true`.
 *      - `AndroidManifest.xml` de cada split: mismo `packageName`.
 *      - `ApkSignatureVerifier.verify` contra app instalada.
 *   5. `SelfUpdater.commitLocalApkFiles` (streaming directo zero-ZIP a `PackageInstaller.Session`).
 *   6. Limpieza garantizada de la carpeta temporal en `finally`.
 */
object PlayDirectFdfeInstaller {

    private const val TAG = "PlayDirectFdfe"
    private const val PAIRIP_NEEDLE = "com.pairip.licensecheck"
    private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024

    sealed class Result {
        data class Success(val versionCode: Long, val versionName: String) : Result()
        object Cancelled : Result()
        data class RequiresPlayLicense(val reason: String) : Result()
        data class NoSpace(val reason: String) : Result()
        data class SignatureMismatch(val reason: String) : Result()
        data class PaidApp(val reason: String) : Result()
        data class FallbackRecommended(val reason: String) : Result()
    }

    suspend fun installPackage(
        context: Context,
        packageName: String,
        label: String,
        checkPairIp: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onProgress: (Int) -> Unit = {},
        onPhaseInstalling: () -> Unit = {}
    ): Result {
        if (isCancelled()) return Result.Cancelled

        val detailsOut = FdfeClient.getDetails(context, packageName)
        val details = when (detailsOut) {
            is FdfeClient.Outcome.Err -> {
                return if (detailsOut.error is FdfeError.PaidApp) {
                    Result.PaidApp(detailsOut.error.message)
                } else {
                    Result.FallbackRecommended(detailsOut.error.message)
                }
            }
            is FdfeClient.Outcome.Ok -> detailsOut.value
        }
        if (!details.isFree) {
            return Result.PaidApp("La app $label es paga en Google Play.")
        }
        if (isCancelled()) return Result.Cancelled

        val deliveryOut = FdfeClient.getDelivery(
            context = context,
            packageName = packageName,
            versionCode = details.versionCode,
            offerType = details.offerType
        )
        val (delivery, session) = when (deliveryOut) {
            is FdfeClient.Outcome.Err -> return Result.FallbackRecommended(deliveryOut.error.message)
            is FdfeClient.Outcome.Ok -> deliveryOut.value to deliveryOut.session
        }
        if (isCancelled()) return Result.Cancelled

        val dlRes = PlayDirectDownloader.downloadParts(
            context = context,
            packageName = packageName,
            delivery = delivery,
            userAgent = session.userAgent,
            isCancelled = isCancelled,
            onProgress = onProgress
        )
        val okDl = when (dlRes) {
            PlayDirectDownloader.DownloadResult.Cancelled -> return Result.Cancelled
            is PlayDirectDownloader.DownloadResult.NoSpace -> return Result.NoSpace(dlRes.reason)
            is PlayDirectDownloader.DownloadResult.Failed -> return Result.FallbackRecommended(dlRes.reason)
            is PlayDirectDownloader.DownloadResult.Ok -> dlRes
        }

        val workDir = okDl.workDir
        try {
            if (isCancelled()) return Result.Cancelled
            val baseFile = okDl.files.firstOrNull()?.second
                ?: return Result.FallbackRecommended("No se encontró base.apk tras la descarga.")

            val baseManifestBytes = readManifestBytes(baseFile)
                ?: return Result.FallbackRecommended("No se pudo leer AndroidManifest.xml de base.apk.")
            val baseInfo = BinaryManifestParser.parse(baseManifestBytes)
                ?: return Result.FallbackRecommended("AndroidManifest.xml inválido en base.apk.")

            if (baseInfo.packageName != packageName) {
                return Result.FallbackRecommended(
                    "Paquete descargado (${baseInfo.packageName}) no coincide con $packageName."
                )
            }
            if (baseInfo.minSdkVersion > Build.VERSION.SDK_INT) {
                return Result.FallbackRecommended(
                    "$label requiere Android API ${baseInfo.minSdkVersion} (este equipo tiene API ${Build.VERSION.SDK_INT})."
                )
            }
            if (checkPairIp && BinaryManifestParser.containsString(baseManifestBytes, PAIRIP_NEEDLE)) {
                Log.i(TAG, "PairIP detectado en $packageName; derivando a Google Play seguro (B.164).")
                return Result.RequiresPlayLicense(
                    "$label requiere verificación oficial de licencia de Google Play."
                )
            }

            // Validar packageName en cada split APK
            for ((name, file) in okDl.files.drop(1)) {
                val sBytes = readManifestBytes(file)
                    ?: return Result.FallbackRecommended("No se pudo leer AndroidManifest.xml de $name.")
                val sInfo = BinaryManifestParser.parse(sBytes)
                    ?: return Result.FallbackRecommended("AndroidManifest.xml inválido en $name.")
                if (sInfo.packageName != packageName) {
                    return Result.FallbackRecommended("El split $name pertenece a ${sInfo.packageName} en vez de $packageName.")
                }
            }

            // Verificar firma contra app instalada antes de tocar restricciones Device Owner
            when (val sig = ApkSignatureVerifier.verify(context, baseFile.path, packageName)) {
                is ApkSignatureVerifier.Result.Mismatch -> {
                    return Result.SignatureMismatch(
                        "La firma de Google Play no coincide con la versión instalada de $label."
                    )
                }
                else -> {
                    // Match / NotInstalled / Unknown (Android verifica igual en commit)
                }
            }

            if (isCancelled()) return Result.Cancelled
            val commitErr = SelfUpdater.commitLocalApkFiles(
                context = context,
                packageName = packageName,
                label = label,
                apkFiles = okDl.files,
                quiet = true,
                isCancelled = isCancelled,
                onPhaseChange = { phase ->
                    if (phase == "installing") onPhaseInstalling()
                },
                awaitSystemInstall = true
            )
            return when {
                commitErr == null -> Result.Success(
                    versionCode = if (baseInfo.versionCode > 0L) baseInfo.versionCode else details.versionCode,
                    versionName = baseInfo.versionName ?: details.versionName
                )
                commitErr.contains("cancelad", ignoreCase = true) -> Result.Cancelled
                commitErr.contains("Espacio insuficiente", ignoreCase = true) -> Result.NoSpace(commitErr)
                commitErr.contains("SIGNATURE", ignoreCase = true) ||
                    commitErr.contains("INCOMPATIBLE", ignoreCase = true) -> Result.SignatureMismatch(commitErr)
                else -> Result.FallbackRecommended(commitErr)
            }
        } finally {
            try {
                workDir.deleteRecursively()
            } catch (_: Exception) {
            }
        }
    }

    private fun readManifestBytes(apkFile: File): ByteArray? = try {
        ZipFile(apkFile).use { zip ->
            val entry = zip.getEntry("AndroidManifest.xml") ?: return null
            zip.getInputStream(entry).use { input ->
                val baos = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_MANIFEST_BYTES) return null
                    baos.write(buf, 0, n)
                }
                baos.toByteArray()
            }
        }
    } catch (_: Exception) {
        null
    }
}
