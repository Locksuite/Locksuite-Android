package com.ejemplo.locksuite.shopping

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * Descarga, verifica (tamaño exacto + SHA-256) y gestiona los 2 modelos TFLite Apache-2.0
 * bajo demanda para las Tiendas Seguras con IA:
 *
 * - `person_det_v1.tflite` (4.35 MB): Google EfficientDet-Lite0 int8 con NMS integrado.
 * - `person_seg_v1.tflite` (2.65 MB): Google DeepLabV3 (PASCAL VOC, clase 15 = person).
 *
 * NO van empaquetados en el APK (0 bytes extra en instalación normal). Se bajan únicamente
 * cuando se activa el switch maestro y se borran por completo al desactivarlo.
 */
object SafeShoppingModelManager {

    private const val TAG = "SafeShoppingModels"
    private const val MODELS_DIR_NAME = "safe_shopping_ml"
    private const val IMAGE_CACHE_DIR_NAME = "safe_shopping_img_cache"
    private const val LOCK_FILE_NAME = "download.lock"
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 30_000

    data class ModelSpec(
        val fileName: String,
        val displayLabel: String,
        val expectedBytes: Long,
        val expectedSha256: String,
        val urls: List<String>
    )

    val DETECTOR_MODEL = ModelSpec(
        fileName = "person_det_v1.tflite",
        displayLabel = "Detector de personas",
        expectedBytes = 4_563_519L,
        expectedSha256 = "2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b",
        urls = listOf(
            "https://ota.locksuite.download/ml/person_det_v1.tflite",
            "https://locksuite-nueva.web.app/ml/person_det_v1.tflite",
            "https://storage.googleapis.com/download.tensorflow.org/models/tflite/task_library/object_detection/android/lite-model_efficientdet_lite0_detection_metadata_1.tflite"
        )
    )

    val SEGMENTER_MODEL = ModelSpec(
        fileName = "person_seg_v1.tflite",
        displayLabel = "Segmentación de cuerpos parciales",
        expectedBytes = 2_780_176L,
        expectedSha256 = "ff36e24d40547fe9e645e2f4e8745d1876d6e38b332d39a82f0bf0f5d1d561b3",
        urls = listOf(
            "https://ota.locksuite.download/ml/person_seg_v1.tflite",
            "https://locksuite-nueva.web.app/ml/person_seg_v1.tflite",
            "https://storage.googleapis.com/mediapipe-models/image_segmenter/deeplab_v3/float32/1/deeplab_v3.tflite"
        )
    )

    val ALL_MODELS: List<ModelSpec> = listOf(DETECTOR_MODEL, SEGMENTER_MODEL)
    private val TOTAL_EXPECTED_BYTES: Long = ALL_MODELS.sumOf { it.expectedBytes }

    fun modelsDir(context: Context): File =
        File(context.applicationContext.filesDir, MODELS_DIR_NAME)

    fun imageCacheDir(context: Context): File =
        File(context.applicationContext.cacheDir, IMAGE_CACHE_DIR_NAME)

    fun modelFile(context: Context, spec: ModelSpec): File =
        File(modelsDir(context), spec.fileName)

    fun areModelsReady(context: Context): Boolean {
        return ALL_MODELS.all { spec ->
            val file = modelFile(context, spec)
            file.isFile && file.length() == spec.expectedBytes
        }
    }

    fun verifyModelsSha256(context: Context): Boolean {
        return ALL_MODELS.all { spec ->
            val file = modelFile(context, spec)
            file.isFile &&
                file.length() == spec.expectedBytes &&
                computeSha256(file).equals(spec.expectedSha256, ignoreCase = true)
        }
    }

    fun ensureModelsDownloaded(
        context: Context,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): Result<Unit> {
        val dir = modelsDir(context)
        if (!dir.exists() && !dir.mkdirs()) {
            return Result.failure(IllegalStateException("No se pudo crear el directorio de modelos IA."))
        }

        val lockFile = File(dir, LOCK_FILE_NAME)
        return try {
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    if (areModelsReady(context) && verifyModelsSha256(context)) {
                        onProgress(1f, "Filtro IA listo")
                        return Result.success(Unit)
                    }

                    var completedBytes = 0L
                    for (spec in ALL_MODELS) {
                        val dest = modelFile(context, spec)
                        if (dest.isFile &&
                            dest.length() == spec.expectedBytes &&
                            computeSha256(dest).equals(spec.expectedSha256, ignoreCase = true)
                        ) {
                            completedBytes += spec.expectedBytes
                            val pct = (completedBytes.toFloat() / TOTAL_EXPECTED_BYTES.toFloat()).coerceIn(0f, 1f)
                            onProgress(pct, "${spec.displayLabel} listo")
                            continue
                        }

                        var lastError: Throwable? = null
                        var downloaded = false
                        for (url in spec.urls) {
                            try {
                                onProgress(
                                    (completedBytes.toFloat() / TOTAL_EXPECTED_BYTES.toFloat()).coerceIn(0f, 1f),
                                    "Descargando ${spec.displayLabel.lowercase(Locale.ROOT)}..."
                                )
                                downloadSingleModel(dir, dest, spec, url) { fileBytes ->
                                    val totalPct = ((completedBytes + fileBytes).toFloat() /
                                        TOTAL_EXPECTED_BYTES.toFloat()).coerceIn(0f, 0.99f)
                                    onProgress(totalPct, "Descargando ${spec.displayLabel.lowercase(Locale.ROOT)}...")
                                }
                                downloaded = true
                                completedBytes += spec.expectedBytes
                                Log.i(TAG, "Modelo verificado: ${spec.fileName} desde $url")
                                break
                            } catch (t: Throwable) {
                                lastError = t
                                Log.w(TAG, "Falló descarga de ${spec.fileName} desde $url: ${t.message}")
                            }
                        }

                        if (!downloaded) {
                            return Result.failure(
                                lastError ?: IllegalStateException("No se pudo descargar ${spec.fileName}.")
                            )
                        }
                    }

                    onProgress(1f, "Filtro IA listo")
                    Result.success(Unit)
                }
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun downloadSingleModel(
        dir: File,
        dest: File,
        spec: ModelSpec,
        rawUrl: String,
        onBytes: (Long) -> Unit
    ) {
        val tmp = File(dir, "${spec.fileName}.tmp")
        if (tmp.exists()) tmp.delete()

        var conn: HttpURLConnection? = null
        try {
            var currentUrl = rawUrl
            var redirects = 0
            while (true) {
                conn?.disconnect()
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "LockSuite-SafeShop-ML/1.0")
                }
                val code = conn.responseCode
                if (code in 301..308 && redirects < 4) {
                    val loc = conn.getHeaderField("Location")
                        ?: throw IllegalStateException("Redirección sin Location (HTTP $code)")
                    if (!loc.startsWith("https://", ignoreCase = true)) {
                        throw IllegalStateException("Redirección no HTTPS rechazada")
                    }
                    currentUrl = loc
                    redirects++
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException("HTTP $code al descargar ${spec.fileName}")
                }
                break
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            val buf = ByteArray(16 * 1024)

            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > spec.expectedBytes + 1024L) {
                            throw IllegalStateException("Archivo excede el tamaño esperado para ${spec.fileName}")
                        }
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        onBytes(total)
                    }
                }
            }

            if (total != spec.expectedBytes) {
                throw IllegalStateException(
                    "Tamaño inesperado para ${spec.fileName}: $total != ${spec.expectedBytes}"
                )
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(spec.expectedSha256, ignoreCase = true)) {
                throw IllegalStateException(
                    "SHA-256 inválido para ${spec.fileName}: ${actualSha.take(12)} != ${spec.expectedSha256.take(12)}"
                )
            }

            if (dest.exists() && !dest.delete()) {
                Log.w(TAG, "No se pudo borrar versión previa de ${spec.fileName}")
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            if (tmp.exists()) tmp.delete()
            throw t
        } finally {
            conn?.disconnect()
        }
    }

    fun purgeAllLocalData(context: Context) {
        try {
            val mDir = modelsDir(context)
            if (mDir.exists()) mDir.deleteRecursively()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo purgar directorio de modelos IA: ${e.message}")
        }
        try {
            val cDir = imageCacheDir(context)
            if (cDir.exists()) cDir.deleteRecursively()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo purgar caché de imágenes seguras: ${e.message}")
        }
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
