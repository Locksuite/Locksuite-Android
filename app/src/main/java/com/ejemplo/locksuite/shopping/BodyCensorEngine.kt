package com.ejemplo.locksuite.shopping

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Motor local de censura visual (LiteRT / TFLite) ejecutado dentro del proceso `:shopping`.
 *
 * Dos pasadas complementarias para cubrir cuerpo entero Y cuerpos parciales / recortes:
 *  1) **EfficientDet-Lite0 int8 (320×320):** detecta cajas de `person` (umbral conservador 0.25).
 *     Si las cajas expandidas ya cubren >= 42 % de la foto, salta la Pasada 2 y tapa entera.
 *  2) **DeepLabV3 PASCAL VOC (257×257, clase 15 = person) + análisis de piel natural:**
 *     atrapa torsos sin cabeza, piernas, siluetas de espaldas y primeros planos recortados
 *     que un detector de cajas solo puede perder.
 *
 * Política *fail-closed*: si los modelos no están cargados o una imagen no se puede decodificar,
 * se devuelve una tarjeta neutra opaca (nunca se filtra la foto original sin revisar).
 */
object BodyCensorEngine {

    private const val TAG = "BodyCensorEngine"

    private const val DET_SIZE = 320
    private const val SEG_SIZE = 257
    private const val SEG_CLASSES = 21
    private const val SEG_PERSON_CLASS = 15
    private const val MASK_GRID = 64

    private const val DET_PERSON_CLASS = 0
    private const val DET_SCORE_THRESHOLD = 0.25f
    private const val SEG_STRONG_PROB = 0.30f
    private const val SEG_BORDERLINE_PROB = 0.14f

    private const val MAX_DECODE_DIM = 960
    private const val MAX_PLACEHOLDER_DIM = 480
    private const val TINY_UI_ICON_MAX_PX = 48

    data class FilterResult(
        val bytes: ByteArray,
        val mimeType: String,
        val wasCensored: Boolean
    )

    private val loadLock = Any()
    private val inferenceLock = Any()

    @Volatile private var loaded = false
    private var detInterpreter: Interpreter? = null
    private var segInterpreter: Interpreter? = null

    private var detMaxCount = 25
    private var detInputBuf: ByteBuffer? = null
    private var detPixels: IntArray? = null
    private var detLocationsOut: Array<Array<FloatArray>>? = null
    private var detClassesOut: Array<FloatArray>? = null
    private var detScoresOut: Array<FloatArray>? = null
    private var detCountOut: FloatArray? = null

    private var segInputBuf: ByteBuffer? = null
    private var segPixels: IntArray? = null
    private var segOutputBuf: ByteBuffer? = null
    private var segLogits: FloatArray? = null

    fun isLoaded(): Boolean = loaded

    fun ensureLoaded(context: Context): Boolean {
        if (loaded && detInterpreter != null && segInterpreter != null) return true
        synchronized(loadLock) {
            if (loaded && detInterpreter != null && segInterpreter != null) return true
            return try {
                val detFile = SafeShoppingModelManager.modelFile(context, SafeShoppingModelManager.DETECTOR_MODEL)
                val segFile = SafeShoppingModelManager.modelFile(context, SafeShoppingModelManager.SEGMENTER_MODEL)
                if (!detFile.isFile || detFile.length() != SafeShoppingModelManager.DETECTOR_MODEL.expectedBytes ||
                    !segFile.isFile || segFile.length() != SafeShoppingModelManager.SEGMENTER_MODEL.expectedBytes
                ) {
                    Log.w(TAG, "Modelos IA ausentes o incompletos; no se pueden cargar.")
                    return false
                }

                val opts = Interpreter.Options().apply {
                    setNumThreads(2)
                }

                val det = Interpreter(mapModelFile(detFile), opts)
                val seg = Interpreter(mapModelFile(segFile), opts)

                // Inspeccionar tamaño real de salida del detector (TFLite_Detection_PostProcess)
                val locShape = det.getOutputTensor(0).shape() // [1, N, 4]
                val maxDet = if (locShape.size >= 2 && locShape[1] > 0) locShape[1] else 25
                detMaxCount = maxDet

                detInputBuf = ByteBuffer.allocateDirect(DET_SIZE * DET_SIZE * 3).order(ByteOrder.nativeOrder())
                detPixels = IntArray(DET_SIZE * DET_SIZE)
                detLocationsOut = Array(1) { Array(maxDet) { FloatArray(4) } }
                detClassesOut = Array(1) { FloatArray(maxDet) }
                detScoresOut = Array(1) { FloatArray(maxDet) }
                detCountOut = FloatArray(1)

                segInputBuf = ByteBuffer.allocateDirect(SEG_SIZE * SEG_SIZE * 3 * 4).order(ByteOrder.nativeOrder())
                segPixels = IntArray(SEG_SIZE * SEG_SIZE)
                segOutputBuf = ByteBuffer.allocateDirect(SEG_SIZE * SEG_SIZE * SEG_CLASSES * 4)
                    .order(ByteOrder.nativeOrder())
                segLogits = FloatArray(SEG_SIZE * SEG_SIZE * SEG_CLASSES)

                detInterpreter = det
                segInterpreter = seg
                loaded = true
                Log.i(TAG, "Motor TFLite cargado (detMax=$maxDet).")
                true
            } catch (t: Throwable) {
                Log.e(TAG, "Error cargando modelos TFLite: ${t.message}", t)
                release()
                false
            }
        }
    }

    fun release() {
        synchronized(loadLock) {
            synchronized(inferenceLock) {
                try { detInterpreter?.close() } catch (_: Throwable) {}
                try { segInterpreter?.close() } catch (_: Throwable) {}
                detInterpreter = null
                segInterpreter = null
                detInputBuf = null
                detPixels = null
                detLocationsOut = null
                detClassesOut = null
                detScoresOut = null
                detCountOut = null
                segInputBuf = null
                segPixels = null
                segOutputBuf = null
                segLogits = null
                loaded = false
            }
        }
    }

    private fun mapModelFile(file: File): MappedByteBuffer {
        FileInputStream(file).use { fis ->
            val channel = fis.channel
            return channel.map(FileChannel.MapMode.READ_ONLY, 0L, file.length())
        }
    }

    fun processImage(rawBytes: ByteArray, mimeType: String): FilterResult {
        if (!loaded || rawBytes.isEmpty()) {
            return renderPlaceholderResult(320, 320)
        }

        val animatedGif = isAnimatedGif(rawBytes)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        } catch (_: Throwable) {}

        val origW = bounds.outWidth
        val origH = bounds.outHeight

        // Íconos minúsculos de UI (ej. 16x16, 24x24, 32x32, 48x48) sin animación
        if (origW in 1..TINY_UI_ICON_MAX_PX && origH in 1..TINY_UI_ICON_MAX_PX && !animatedGif) {
            return FilterResult(rawBytes, normalizeOutputMime(mimeType), wasCensored = false)
        }

        var decoded: Bitmap? = null
        try {
            decoded = decodeBitmapDownscaled(rawBytes, origW, origH)
            if (decoded == null) {
                return renderPlaceholderResult(
                    origW.takeIf { it > 0 } ?: 320,
                    origH.takeIf { it > 0 } ?: 320
                )
            }

            // Re-verificar tamaño mínimo si origW/origH no se obtuvieron en bounds
            if (decoded.width in 1..TINY_UI_ICON_MAX_PX &&
                decoded.height in 1..TINY_UI_ICON_MAX_PX &&
                !animatedGif
            ) {
                return FilterResult(rawBytes, normalizeOutputMime(mimeType), wasCensored = false)
            }

            val decision = synchronized(inferenceLock) {
                if (!loaded) {
                    CensorDecision.CoverFullImage("engine_unloaded")
                } else {
                    analyzeBitmapLocked(decoded)
                }
            }

            return when (decision) {
                is CensorDecision.Clean -> {
                    if (animatedGif || isAnimatedWebP(rawBytes)) {
                        // Aplanar animaciones a un único cuadro estático
                        encodeStaticBitmap(decoded, hasAlpha = decoded.hasAlpha(), wasCensored = false)
                    } else {
                        FilterResult(rawBytes, normalizeOutputMime(mimeType), wasCensored = false)
                    }
                }
                is CensorDecision.CoverFullImage -> {
                    renderPlaceholderResult(decoded.width, decoded.height)
                }
                is CensorDecision.CoverBoxes -> {
                    val censored = drawOpaqueBoxes(decoded, decision.boxes)
                    try {
                        encodeStaticBitmap(censored, hasAlpha = decoded.hasAlpha(), wasCensored = true)
                    } finally {
                        if (censored !== decoded) censored.recycle()
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error procesando imagen (fail-closed): ${t.message}")
            return renderPlaceholderResult(
                origW.takeIf { it > 0 } ?: 320,
                origH.takeIf { it > 0 } ?: 320
            )
        } finally {
            try { decoded?.recycle() } catch (_: Throwable) {}
        }
    }

    private fun analyzeBitmapLocked(src: Bitmap): CensorDecision {
        // ── Pasada 1: Detector EfficientDet-Lite0 (320x320 UINT8) ──
        val detBoxes = runDetectorPass(src)
        if (detBoxes.isNotEmpty()) {
            val fastCheck = BodyCensorGeometry.decideCensorAction(detBoxes = detBoxes)
            if (fastCheck is CensorDecision.CoverFullImage) {
                return fastCheck
            }
        }

        // ── Pasada 2: Segmentación DeepLabV3 (257x257 FLOAT32) + piel natural ──
        val segAnalysis = runSegmenterAndSkinPass(src)
        return BodyCensorGeometry.decideCensorAction(
            detBoxes = detBoxes,
            segBoxes = segAnalysis.segBoxes,
            segPersonRatio = segAnalysis.segPersonRatio,
            borderlinePersonRatio = segAnalysis.borderlinePersonRatio,
            skinClusterRatio = segAnalysis.skinClusterRatio,
            skinBoxes = segAnalysis.skinBoxes
        )
    }

    private fun runDetectorPass(src: Bitmap): List<NormBox> {
        val det = detInterpreter ?: return emptyList()
        val inputBuf = detInputBuf ?: return emptyList()
        val pixels = detPixels ?: return emptyList()
        val locs = detLocationsOut ?: return emptyList()
        val classes = detClassesOut ?: return emptyList()
        val scores = detScoresOut ?: return emptyList()
        val counts = detCountOut ?: return emptyList()

        val scaled = if (src.width == DET_SIZE && src.height == DET_SIZE && src.config == Bitmap.Config.ARGB_8888) {
            src
        } else {
            val tmp = Bitmap.createScaledBitmap(src, DET_SIZE, DET_SIZE, true)
            if (tmp.config != Bitmap.Config.ARGB_8888) {
                val argb = tmp.copy(Bitmap.Config.ARGB_8888, false)
                tmp.recycle()
                argb
            } else {
                tmp
            }
        }

        try {
            scaled.getPixels(pixels, 0, DET_SIZE, 0, 0, DET_SIZE, DET_SIZE)
        } finally {
            if (scaled !== src) scaled.recycle()
        }

        inputBuf.rewind()
        for (i in 0 until DET_SIZE * DET_SIZE) {
            val px = pixels[i]
            inputBuf.put(((px ushr 16) and 0xFF).toByte())
            inputBuf.put(((px ushr 8) and 0xFF).toByte())
            inputBuf.put((px and 0xFF).toByte())
        }
        inputBuf.rewind()

        val outputs = HashMap<Int, Any>(4).apply {
            put(0, locs)
            put(1, classes)
            put(2, scores)
            put(3, counts)
        }
        det.runForMultipleInputsOutputs(arrayOf(inputBuf), outputs)

        val numDet = counts[0].roundToInt().coerceIn(0, detMaxCount)
        val boxes = ArrayList<NormBox>()
        for (i in 0 until numDet) {
            val clsId = classes[0][i].roundToInt()
            val score = scores[0][i]
            if (clsId == DET_PERSON_CLASS && score >= DET_SCORE_THRESHOLD) {
                val ymin = locs[0][i][0]
                val xmin = locs[0][i][1]
                val ymax = locs[0][i][2]
                val xmax = locs[0][i][3]
                val box = NormBox(xmin, ymin, xmax, ymax).clamped
                if (box.area >= 0.004f) {
                    boxes.add(box)
                }
            }
        }
        return boxes
    }

    private class SegAnalysis(
        val segBoxes: List<NormBox>,
        val segPersonRatio: Float,
        val borderlinePersonRatio: Float,
        val skinClusterRatio: Float,
        val skinBoxes: List<NormBox>
    )

    private fun runSegmenterAndSkinPass(src: Bitmap): SegAnalysis {
        val seg = segInterpreter ?: return SegAnalysis(emptyList(), 0f, 0f, 0f, emptyList())
        val inputBuf = segInputBuf ?: return SegAnalysis(emptyList(), 0f, 0f, 0f, emptyList())
        val pixels = segPixels ?: return SegAnalysis(emptyList(), 0f, 0f, 0f, emptyList())
        val outputBuf = segOutputBuf ?: return SegAnalysis(emptyList(), 0f, 0f, 0f, emptyList())
        val logits = segLogits ?: return SegAnalysis(emptyList(), 0f, 0f, 0f, emptyList())

        val scaled = if (src.width == SEG_SIZE && src.height == SEG_SIZE && src.config == Bitmap.Config.ARGB_8888) {
            src
        } else {
            val tmp = Bitmap.createScaledBitmap(src, SEG_SIZE, SEG_SIZE, true)
            if (tmp.config != Bitmap.Config.ARGB_8888) {
                val argb = tmp.copy(Bitmap.Config.ARGB_8888, false)
                tmp.recycle()
                argb
            } else {
                tmp
            }
        }

        try {
            scaled.getPixels(pixels, 0, SEG_SIZE, 0, 0, SEG_SIZE, SEG_SIZE)
        } finally {
            if (scaled !== src) scaled.recycle()
        }

        inputBuf.rewind()
        for (i in 0 until SEG_SIZE * SEG_SIZE) {
            val px = pixels[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            inputBuf.putFloat((r - 127.5f) / 127.5f)
            inputBuf.putFloat((g - 127.5f) / 127.5f)
            inputBuf.putFloat((b - 127.5f) / 127.5f)
        }
        inputBuf.rewind()
        outputBuf.rewind()

        seg.run(inputBuf, outputBuf)
        outputBuf.rewind()
        outputBuf.asFloatBuffer().get(logits)

        val totalPixels = SEG_SIZE * SEG_SIZE
        var strongCount = 0
        var borderlineCount = 0

        val strongGrid = BooleanArray(MASK_GRID * MASK_GRID)
        val skinGrid = BooleanArray(MASK_GRID * MASK_GRID)
        val skinRawCount = IntArray(MASK_GRID * MASK_GRID)
        val cellTotalCount = IntArray(MASK_GRID * MASK_GRID)

        for (y in 0 until SEG_SIZE) {
            val gy = min((y * MASK_GRID) / SEG_SIZE, MASK_GRID - 1)
            val rowOff = y * SEG_SIZE
            for (x in 0 until SEG_SIZE) {
                val gx = min((x * MASK_GRID) / SEG_SIZE, MASK_GRID - 1)
                val gIdx = gy * MASK_GRID + gx
                cellTotalCount[gIdx]++

                val pIdx = rowOff + x
                val base = pIdx * SEG_CLASSES

                var maxLogit = logits[base]
                var argMax = 0
                for (c in 1 until SEG_CLASSES) {
                    val v = logits[base + c]
                    if (v > maxLogit) {
                        maxLogit = v
                        argMax = c
                    }
                }

                // Softmax estable para clase 15 (person)
                var sumExp = 0.0
                for (c in 0 until SEG_CLASSES) {
                    sumExp += exp((logits[base + c] - maxLogit).toDouble())
                }
                val prob15 = (exp((logits[base + SEG_PERSON_CLASS] - maxLogit).toDouble()) / sumExp).toFloat()

                if (argMax == SEG_PERSON_CLASS || prob15 >= SEG_STRONG_PROB) {
                    strongCount++
                    strongGrid[gIdx] = true
                }
                if (prob15 >= SEG_BORDERLINE_PROB) {
                    borderlineCount++
                }

                // Análisis de piel natural (YCbCr + HSV + variación de luminancia vecina para ignorar fondos lisos)
                if (isNaturalSkinPixel(pixels, x, y)) {
                    skinRawCount[gIdx]++
                }
            }
        }

        var skinCells = 0
        for (i in 0 until MASK_GRID * MASK_GRID) {
            val tot = cellTotalCount[i]
            if (tot > 0 && skinRawCount[i] * 2 >= tot) {
                skinGrid[i] = true
                skinCells++
            }
        }

        val segBoxes = BodyCensorGeometry.extractMaskBoxes(strongGrid, MASK_GRID, MASK_GRID, minCells = 8)
        val skinBoxes = BodyCensorGeometry.extractMaskBoxes(skinGrid, MASK_GRID, MASK_GRID, minCells = 12)
        val segRatio = strongCount.toFloat() / totalPixels.toFloat()
        val borderlineRatio = borderlineCount.toFloat() / totalPixels.toFloat()
        val skinRatio = skinCells.toFloat() / (MASK_GRID * MASK_GRID).toFloat()

        return SegAnalysis(
            segBoxes = segBoxes,
            segPersonRatio = segRatio,
            borderlinePersonRatio = borderlineRatio,
            skinClusterRatio = skinRatio,
            skinBoxes = skinBoxes
        )
    }

    private fun isNaturalSkinPixel(pixels: IntArray, x: Int, y: Int): Boolean {
        val px = pixels[y * SEG_SIZE + x]
        val r = (px ushr 16) and 0xFF
        val g = (px ushr 8) and 0xFF
        val b = px and 0xFF

        // YCbCr
        val yVal = (0.299f * r + 0.587f * g + 0.114f * b).toInt()
        if (yVal !in 65..245) return false
        val cb = (128f - 0.168736f * r - 0.331264f * g + 0.5f * b).toInt()
        val cr = (128f + 0.5f * r - 0.418688f * g - 0.081312f * b).toInt()
        if (cb !in 77..127 || cr !in 133..173) return false

        // HSV
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC
        if (maxC == 0 || delta == 0) return false
        val v = maxC / 255f
        if (v <= 0.28f) return false
        val s = delta.toFloat() / maxC.toFloat()
        if (s < 0.15f || s > 0.68f) return false
        val h = when (maxC) {
            r -> 60f * (((g - b).toFloat() / delta) % 6f)
            g -> 60f * (((b - r).toFloat() / delta) + 2f)
            else -> 60f * (((r - g).toFloat() / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }
        if (h !in 0f..38f && h < 348f) return false

        // Ignorar botones/banners planos: exigir ligera textura local de luminancia
        val nx = if (x + 1 < SEG_SIZE) x + 1 else x - 1
        val ny = if (y + 1 < SEG_SIZE) y + 1 else y - 1
        val pxR = pixels[y * SEG_SIZE + nx]
        val pxD = pixels[ny * SEG_SIZE + x]
        val yR = (0.299f * ((pxR ushr 16) and 0xFF) + 0.587f * ((pxR ushr 8) and 0xFF) + 0.114f * (pxR and 0xFF)).toInt()
        val yD = (0.299f * ((pxD ushr 16) and 0xFF) + 0.587f * ((pxD ushr 8) and 0xFF) + 0.114f * (pxD and 0xFF)).toInt()
        val localDiff = max(abs(yVal - yR), abs(yVal - yD))
        return localDiff >= 3
    }

    private fun decodeBitmapDownscaled(rawBytes: ByteArray, origW: Int, origH: Int): Bitmap? {
        var sample = 1
        if (origW > 0 && origH > 0) {
            val maxDim = max(origW, origH)
            while (maxDim / sample > MAX_DECODE_DIM) {
                sample *= 2
            }
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = try {
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts)
        } catch (_: Throwable) {
            null
        }
        if (decoded != null) return decoded

        // Fallback API 28+ (ej. WebP extendido / HEIF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return try {
                val src = ImageDecoder.createSource(ByteBuffer.wrap(rawBytes))
                ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    val maxDim = max(w, h)
                    if (maxDim > MAX_DECODE_DIM) {
                        val scale = MAX_DECODE_DIM.toFloat() / maxDim.toFloat()
                        decoder.setTargetSize(
                            max(1, (w * scale).roundToInt()),
                            max(1, (h * scale).roundToInt())
                        )
                    }
                }
            } catch (_: Throwable) {
                null
            }
        }
        return null
    }

    private fun drawOpaqueBoxes(src: Bitmap, boxes: List<NormBox>): Bitmap {
        val mutable = if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) {
            src
        } else {
            src.copy(Bitmap.Config.ARGB_8888, true)
        }
        val canvas = Canvas(mutable)
        val w = mutable.width.toFloat()
        val h = mutable.height.toFloat()
        val radius = (min(w, h) * 0.025f).coerceIn(4f, 18f)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#E4E7EC")
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (min(w, h) * 0.004f).coerceIn(1f, 3f)
            color = Color.parseColor("#CBD1DB")
        }

        val rect = RectF()
        for (box in boxes) {
            rect.set(box.left * w, box.top * h, box.right * w, box.bottom * h)
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
            canvas.drawRoundRect(rect, radius, radius, borderPaint)
        }
        return mutable
    }

    private fun renderPlaceholderResult(srcW: Int, srcH: Int): FilterResult {
        val safeW = srcW.coerceAtLeast(1)
        val safeH = srcH.coerceAtLeast(1)
        val maxDim = max(safeW, safeH)
        val scale = if (maxDim > MAX_PLACEHOLDER_DIM) MAX_PLACEHOLDER_DIM.toFloat() / maxDim else 1f
        val outW = max(24, (safeW * scale).roundToInt())
        val outH = max(24, (safeH * scale).roundToInt())

        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.parseColor("#ECEEF2"))

            // Borde sutil
            val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
                color = Color.parseColor("#D5DBE3")
            }
            canvas.drawRect(1f, 1f, outW - 1f, outH - 1f, border)

            // Escudo minimalista centrado
            val cx = outW * 0.5f
            val showLabel = outW >= 180 && outH >= 120
            val iconSize = (min(outW, outH) * if (showLabel) 0.24f else 0.38f).coerceIn(10f, 52f)
            val cy = if (showLabel) outH * 0.44f else outH * 0.5f

            val shieldPath = Path().apply {
                moveTo(cx, cy - iconSize * 0.6f)
                lineTo(cx + iconSize * 0.5f, cy - iconSize * 0.35f)
                lineTo(cx + iconSize * 0.5f, cy + iconSize * 0.05f)
                quadTo(cx + iconSize * 0.45f, cy + iconSize * 0.42f, cx, cy + iconSize * 0.62f)
                quadTo(cx - iconSize * 0.45f, cy + iconSize * 0.42f, cx - iconSize * 0.5f, cy + iconSize * 0.05f)
                lineTo(cx - iconSize * 0.5f, cy - iconSize * 0.35f)
                close()
            }
            val shieldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor("#9AA5B4")
            }
            canvas.drawPath(shieldPath, shieldPaint)

            if (showLabel) {
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#6B7685")
                    textAlign = Paint.Align.CENTER
                    textSize = (min(outW, outH) * 0.068f).coerceIn(11f, 16f)
                    isFakeBoldText = true
                }
                canvas.drawText("Imagen protegida", cx, cy + iconSize * 0.98f, textPaint)
            }

            return encodeStaticBitmap(bmp, hasAlpha = false, wasCensored = true)
        } finally {
            bmp.recycle()
        }
    }

    private fun encodeStaticBitmap(bmp: Bitmap, hasAlpha: Boolean, wasCensored: Boolean): FilterResult {
        val baos = ByteArrayOutputStream()
        return if (hasAlpha) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
            FilterResult(baos.toByteArray(), "image/png", wasCensored)
        } else {
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, baos)
            FilterResult(baos.toByteArray(), "image/jpeg", wasCensored)
        }
    }

    private fun normalizeOutputMime(mimeType: String): String {
        val lower = mimeType.substringBefore(';').trim().lowercase()
        return when {
            lower == "image/jpeg" || lower == "image/jpg" -> "image/jpeg"
            lower == "image/png" -> "image/png"
            lower == "image/webp" -> "image/webp"
            lower == "image/gif" -> "image/gif"
            else -> "image/jpeg"
        }
    }

    private fun isAnimatedGif(bytes: ByteArray): Boolean {
        if (bytes.size < 16) return false
        if (bytes[0] != 'G'.code.toByte() || bytes[1] != 'I'.code.toByte() || bytes[2] != 'F'.code.toByte()) {
            return false
        }
        // Contar marcadores Graphic Control Extension (0x21 0xF9 0x04)
        var frames = 0
        val limit = min(bytes.size - 3, 256 * 1024)
        var i = 6
        while (i < limit) {
            if (bytes[i] == 0x21.toByte() &&
                bytes[i + 1] == 0xF9.toByte() &&
                bytes[i + 2] == 0x04.toByte()
            ) {
                frames++
                if (frames > 1) return true
                i += 7
                continue
            }
            i++
        }
        return false
    }

    private fun isAnimatedWebP(bytes: ByteArray): Boolean {
        if (bytes.size < 21) return false
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte() ||
            bytes[8] != 'W'.code.toByte() || bytes[9] != 'E'.code.toByte() ||
            bytes[10] != 'B'.code.toByte() || bytes[11] != 'P'.code.toByte()
        ) {
            return false
        }
        // Chunk VP8X con flag de animación (bit 1 en byte 20)
        return bytes[12] == 'V'.code.toByte() && bytes[13] == 'P'.code.toByte() &&
            bytes[14] == '8'.code.toByte() && bytes[15] == 'X'.code.toByte() &&
            ((bytes[20].toInt() and 0x02) != 0)
    }
}
