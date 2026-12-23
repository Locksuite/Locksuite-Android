package com.ejemplo.locksuite.shopping

import kotlin.math.max
import kotlin.math.min

/**
 * Geometría pura (sin dependencias de Android) para decidir qué cubrir en cada imagen:
 * - Expansión generosa de cajas detectadas para ocultar también la silueta del cuerpo
 * - Fusión de cajas cercanas/superpuestas en bloques sólidos limpios
 * - Extracción de componentes conexos desde máscaras de segmentación (cuerpos parciales / recortes)
 * - Decisión final conservadora (*fail-closed*) combinando detector + segmentación + piel natural
 */
data class NormBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val clamped: NormBox
        get() {
            val l = left.coerceIn(0f, 1f)
            val t = top.coerceIn(0f, 1f)
            val r = right.coerceIn(l, 1f)
            val b = bottom.coerceIn(t, 1f)
            return NormBox(l, t, r, b)
        }

    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val area: Float get() = width * height
}

sealed class CensorDecision {
    data object Clean : CensorDecision()
    data class CoverBoxes(val boxes: List<NormBox>) : CensorDecision()
    data class CoverFullImage(val reason: String) : CensorDecision()
}

object BodyCensorGeometry {

    const val FULL_COVER_UNION_RATIO = 0.42f
    const val FULL_COVER_BOX_WIDTH = 0.62f
    const val FULL_COVER_BOX_HEIGHT = 0.55f
    const val FULL_COVER_SEG_RATIO = 0.22f
    const val FULL_COVER_BORDERLINE_SEG_RATIO = 0.03f
    const val FULL_COVER_BORDERLINE_SKIN_RATIO = 0.08f
    const val FULL_COVER_SKIN_ONLY_RATIO = 0.26f
    const val BOX_COVER_BORDERLINE_SEG_RATIO = 0.025f

    private const val COVERAGE_GRID = 32

    fun expandBox(
        box: NormBox,
        padXFrac: Float = 0.28f,
        padYFrac: Float = 0.20f,
        minPadX: Float = 0.08f,
        minPadY: Float = 0.06f
    ): NormBox {
        val c = box.clamped
        val px = max(c.width * padXFrac, minPadX)
        val py = max(c.height * padYFrac, minPadY)
        return NormBox(
            left = (c.left - px).coerceIn(0f, 1f),
            top = (c.top - py).coerceIn(0f, 1f),
            right = (c.right + px).coerceIn(0f, 1f),
            bottom = (c.bottom + py).coerceIn(0f, 1f)
        )
    }

    fun mergeNearbyBoxes(boxes: List<NormBox>, margin: Float = 0.08f): List<NormBox> {
        if (boxes.size <= 1) return boxes.map { it.clamped }.filter { it.area > 0f }
        val pool = boxes.map { it.clamped }.filter { it.area > 0f }.toMutableList()
        var mergedAny = true
        while (mergedAny) {
            mergedAny = false
            outer@ for (i in 0 until pool.size) {
                val a = pool[i]
                for (j in i + 1 until pool.size) {
                    val b = pool[j]
                    val overlaps =
                        a.left - margin <= b.right &&
                        a.right + margin >= b.left &&
                        a.top - margin <= b.bottom &&
                        a.bottom + margin >= b.top
                    if (overlaps) {
                        pool[i] = NormBox(
                            left = min(a.left, b.left),
                            top = min(a.top, b.top),
                            right = max(a.right, b.right),
                            bottom = max(a.bottom, b.bottom)
                        )
                        pool.removeAt(j)
                        mergedAny = true
                        break@outer
                    }
                }
            }
        }
        return pool
    }

    fun extractMaskBoxes(
        mask: BooleanArray,
        gridW: Int,
        gridH: Int,
        minCells: Int = 8
    ): List<NormBox> {
        if (gridW <= 0 || gridH <= 0 || mask.size < gridW * gridH) return emptyList()
        val visited = BooleanArray(gridW * gridH)
        val queue = IntArray(gridW * gridH)
        val boxes = ArrayList<NormBox>()

        for (startY in 0 until gridH) {
            for (startX in 0 until gridW) {
                val startIdx = startY * gridW + startX
                if (!mask[startIdx] || visited[startIdx]) continue

                var head = 0
                var tail = 0
                queue[tail++] = startIdx
                visited[startIdx] = true

                var minX = startX
                var maxX = startX
                var minY = startY
                var maxY = startY
                var count = 0

                while (head < tail) {
                    val idx = queue[head++]
                    val x = idx % gridW
                    val y = idx / gridW
                    count++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y

                    if (x > 0) {
                        val n = idx - 1
                        if (mask[n] && !visited[n]) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (x + 1 < gridW) {
                        val n = idx + 1
                        if (mask[n] && !visited[n]) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (y > 0) {
                        val n = idx - gridW
                        if (mask[n] && !visited[n]) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (y + 1 < gridH) {
                        val n = idx + gridW
                        if (mask[n] && !visited[n]) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                }

                if (count >= minCells) {
                    boxes.add(
                        NormBox(
                            left = minX.toFloat() / gridW.toFloat(),
                            top = minY.toFloat() / gridH.toFloat(),
                            right = (maxX + 1).toFloat() / gridW.toFloat(),
                            bottom = (maxY + 1).toFloat() / gridH.toFloat()
                        )
                    )
                }
            }
        }
        return boxes
    }

    fun unionCoverageRatio(boxes: List<NormBox>): Float {
        if (boxes.isEmpty()) return 0f
        var covered = 0
        val total = COVERAGE_GRID * COVERAGE_GRID
        for (gy in 0 until COVERAGE_GRID) {
            val cy = (gy + 0.5f) / COVERAGE_GRID
            for (gx in 0 until COVERAGE_GRID) {
                val cx = (gx + 0.5f) / COVERAGE_GRID
                for (i in boxes.indices) {
                    val b = boxes[i]
                    if (cx >= b.left && cx <= b.right && cy >= b.top && cy <= b.bottom) {
                        covered++
                        break
                    }
                }
            }
        }
        return covered.toFloat() / total.toFloat()
    }

    fun decideCensorAction(
        detBoxes: List<NormBox>,
        segBoxes: List<NormBox> = emptyList(),
        segPersonRatio: Float = 0f,
        borderlinePersonRatio: Float = 0f,
        skinClusterRatio: Float = 0f,
        skinBoxes: List<NormBox> = emptyList()
    ): CensorDecision {
        val raw = ArrayList<NormBox>(detBoxes.size + segBoxes.size)
        raw.addAll(detBoxes)
        raw.addAll(segBoxes)

        val expanded = raw.map { expandBox(it) }
        val merged = mergeNearbyBoxes(expanded)

        if (merged.isNotEmpty()) {
            val coverage = unionCoverageRatio(merged)
            if (coverage >= FULL_COVER_UNION_RATIO) {
                return CensorDecision.CoverFullImage("union_coverage")
            }
            if (merged.any { it.width >= FULL_COVER_BOX_WIDTH && it.height >= FULL_COVER_BOX_HEIGHT }) {
                return CensorDecision.CoverFullImage("large_box")
            }
        }

        if (segPersonRatio >= FULL_COVER_SEG_RATIO) {
            return CensorDecision.CoverFullImage("seg_person_ratio")
        }

        if (borderlinePersonRatio >= FULL_COVER_BORDERLINE_SEG_RATIO &&
            skinClusterRatio >= FULL_COVER_BORDERLINE_SKIN_RATIO
        ) {
            return CensorDecision.CoverFullImage("borderline_plus_skin")
        }

        if (skinClusterRatio >= FULL_COVER_SKIN_ONLY_RATIO) {
            return CensorDecision.CoverFullImage("high_skin_area")
        }

        if (merged.isNotEmpty()) {
            return CensorDecision.CoverBoxes(merged)
        }

        if (borderlinePersonRatio >= BOX_COVER_BORDERLINE_SEG_RATIO && skinBoxes.isNotEmpty()) {
            val skinExpanded = skinBoxes.map { expandBox(it, padXFrac = 0.32f, padYFrac = 0.25f) }
            val skinMerged = mergeNearbyBoxes(skinExpanded)
            if (skinMerged.isNotEmpty()) {
                return if (unionCoverageRatio(skinMerged) >= FULL_COVER_UNION_RATIO) {
                    CensorDecision.CoverFullImage("skin_union_coverage")
                } else {
                    CensorDecision.CoverBoxes(skinMerged)
                }
            }
        }

        return CensorDecision.Clean
    }
}
