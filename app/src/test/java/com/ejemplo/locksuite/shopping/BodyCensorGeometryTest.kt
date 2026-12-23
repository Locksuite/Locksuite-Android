package com.ejemplo.locksuite.shopping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BodyCensorGeometryTest {

    @Test
    fun `clean product with no signals passes through untouched`() {
        val decision = BodyCensorGeometry.decideCensorAction(
            detBoxes = emptyList(),
            segBoxes = emptyList(),
            segPersonRatio = 0f,
            borderlinePersonRatio = 0f,
            skinClusterRatio = 0f
        )
        assertTrue(decision is CensorDecision.Clean)
    }

    @Test
    fun `expandBox pads generously and clamps inside unit square`() {
        val expanded = BodyCensorGeometry.expandBox(NormBox(0.02f, 0.2f, 0.22f, 0.5f))
        assertEquals(0f, expanded.left, 1e-4f)
        assertTrue(expanded.right > 0.28f)
        assertTrue(expanded.top < 0.141f)
        assertTrue(expanded.bottom > 0.559f)
    }

    @Test
    fun `mergeNearbyBoxes combines overlapping and adjacent regions`() {
        val merged = BodyCensorGeometry.mergeNearbyBoxes(
            listOf(
                NormBox(0.1f, 0.1f, 0.3f, 0.4f),
                NormBox(0.32f, 0.2f, 0.5f, 0.5f),
                NormBox(0.8f, 0.8f, 0.95f, 0.95f)
            ),
            margin = 0.05f
        )
        assertEquals(2, merged.size)
    }

    @Test
    fun `small detected person returns expanded cover boxes`() {
        val decision = BodyCensorGeometry.decideCensorAction(
            detBoxes = listOf(NormBox(0.1f, 0.15f, 0.25f, 0.45f)),
            segPersonRatio = 0.04f
        )
        assertTrue(decision is CensorDecision.CoverBoxes)
        val boxes = (decision as CensorDecision.CoverBoxes).boxes
        assertEquals(1, boxes.size)
        assertTrue(boxes[0].width > 0.25f)
        assertTrue(boxes[0].height > 0.35f)
    }

    @Test
    fun `large person box triggers full image cover`() {
        val decision = BodyCensorGeometry.decideCensorAction(
            detBoxes = listOf(NormBox(0.2f, 0.1f, 0.8f, 0.9f))
        )
        assertTrue(decision is CensorDecision.CoverFullImage)
    }

    @Test
    fun `partial body segmentation alone triggers cover even without detector box`() {
        val mask = BooleanArray(16 * 16)
        for (y in 4 until 8) {
            for (x in 5 until 9) {
                mask[y * 16 + x] = true
            }
        }
        val segBoxes = BodyCensorGeometry.extractMaskBoxes(mask, 16, 16, minCells = 8)
        assertEquals(1, segBoxes.size)

        val decision = BodyCensorGeometry.decideCensorAction(
            detBoxes = emptyList(),
            segBoxes = segBoxes,
            segPersonRatio = 0.06f
        )
        assertTrue(decision is CensorDecision.CoverBoxes)
    }

    @Test
    fun `closeup borderline person plus skin triggers full cover`() {
        val decision = BodyCensorGeometry.decideCensorAction(
            detBoxes = emptyList(),
            segBoxes = emptyList(),
            segPersonRatio = 0.01f,
            borderlinePersonRatio = 0.05f,
            skinClusterRatio = 0.12f
        )
        assertTrue(decision is CensorDecision.CoverFullImage)
    }

    @Test
    fun `high natural skin alone triggers full cover`() {
        val decision = BodyCensorGeometry.decideCensorAction(
            detBoxes = emptyList(),
            segBoxes = emptyList(),
            skinClusterRatio = 0.30f
        )
        assertTrue(decision is CensorDecision.CoverFullImage)
    }
}
