package com.ejemplo.locksuite.util

import com.ejemplo.locksuite.util.PlayButtonFinder.AutoStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayButtonFinderTest {

    private fun decide(
        hasDefiniteAction: Boolean = false,
        hasPositionalAction: Boolean = false,
        hasDialog: Boolean = false,
        hasDismissal: Boolean = false,
        hasOpen: Boolean = false,
        rendered: Boolean = true,
        hasScrollable: Boolean = true,
        sawProgress: Boolean = false,
        cooledDown: Boolean = true,
        candidatesTried: Int = 0,
        maxCandidates: Int = 6,
        dismissalsCount: Int = 0,
        maxDismissals: Int = 3,
        scrolls: Int = 0,
        maxScrolls: Int = 3,
        relaunches: Int = 0,
        maxRelaunches: Int = 3,
        waitedForCardMs: Long = 5_000L,
        renderedForMs: Long = 3_000L,
        sinceLastClickMs: Long = 3_000L,
        elapsedMs: Long = 10_000L,
        cardGiveupMs: Long = 30_000L,
        cardRenderMs: Long = 10_000L,
        upToDateGraceMs: Long = 4_000L,
        stallMs: Long = 240_000L
    ): AutoStep = PlayButtonFinder.decideNextStep(
        hasDefiniteAction = hasDefiniteAction,
        hasPositionalAction = hasPositionalAction,
        hasDialog = hasDialog,
        hasDismissal = hasDismissal,
        hasOpen = hasOpen,
        rendered = rendered,
        hasScrollable = hasScrollable,
        sawProgress = sawProgress,
        cooledDown = cooledDown,
        candidatesTried = candidatesTried,
        maxCandidates = maxCandidates,
        dismissalsCount = dismissalsCount,
        maxDismissals = maxDismissals,
        scrolls = scrolls,
        maxScrolls = maxScrolls,
        relaunches = relaunches,
        maxRelaunches = maxRelaunches,
        waitedForCardMs = waitedForCardMs,
        renderedForMs = renderedForMs,
        sinceLastClickMs = sinceLastClickMs,
        elapsedMs = elapsedMs,
        cardGiveupMs = cardGiveupMs,
        cardRenderMs = cardRenderMs,
        upToDateGraceMs = upToDateGraceMs,
        stallMs = stallMs
    )

    @Test
    fun decideNextStep_prioritizesDefiniteActionAndDismissesBottomSheetEvenWithPositionalCandidates() {
        // B.139: aunque existan contenedores posicionales sin texto, primero se descarta la hoja emergente.
        assertEquals(
            AutoStep.DISMISS_OVERLAY,
            decide(hasDefiniteAction = false, hasPositionalAction = true, hasDismissal = true)
        )

        // Si ya apareció un botón explícito ("Actualizar" / "Instalar"), se aprieta directo.
        assertEquals(
            AutoStep.CLICK_DEFINITE_ACTION,
            decide(hasDefiniteAction = true, hasDismissal = true, hasPositionalAction = true)
        )

        // Tras apretar y aparecer un diálogo ("Descargar con datos móviles"), se confirma.
        assertEquals(
            AutoStep.CLICK_DIALOG,
            decide(candidatesTried = 1, hasDialog = true)
        )
    }

    @Test
    fun decideNextStep_scrollsBeforeBlindPositionalClickOnSmallScreens() {
        // Sin botón explícito y con scroll disponible, primero baja la ficha (no quema intentos posicionales).
        assertEquals(
            AutoStep.SCROLL,
            decide(hasPositionalAction = true, hasScrollable = true, scrolls = 0)
        )

        // Una vez agotados los scrolls y sin "Abrir", permite candidato posicional como último recurso.
        assertEquals(
            AutoStep.CLICK_POSITIONAL,
            decide(hasPositionalAction = true, hasScrollable = true, scrolls = 3, renderedForMs = 3_000L)
        )

        // Si hay "Abrir" sin "Actualizar" y pasó la gracia, cierra como al día (nunca posicional).
        assertEquals(
            AutoStep.UP_TO_DATE,
            decide(hasPositionalAction = true, hasOpen = true, scrolls = 3, renderedForMs = 5_000L)
        )
    }

    @Test
    fun decideNextStep_relaunchesIfWrongScreenAfterFailedClicks() {
        assertEquals(
            AutoStep.RELAUNCH_WRONG_SCREEN,
            decide(candidatesTried = 2, hasOpen = false, sawProgress = false, sinceLastClickMs = 7_000L, relaunches = 0)
        )
    }

    @Test
    fun foldAndWordsAndSignerCompatibility_behaveAsExpected() {
        assertTrue(PlayButtonFinder.isActionText(PlayButtonFinder.fold("Actualización")))
        assertTrue(PlayButtonFinder.isActionText(PlayButtonFinder.fold("Actualizar WhatsApp")))
        assertFalse(PlayButtonFinder.isActionText(PlayButtonFinder.fold("Desinstalar")))
        assertFalse(PlayButtonFinder.isActionText(PlayButtonFinder.fold("Installing...")))
        assertFalse(PlayButtonFinder.isActionText(PlayButtonFinder.fold("Última actualización: 1 dic 2026")))

        val keyA = "f".repeat(64)
        val keyB = "7".repeat(64)
        val keyC = "9".repeat(64)
        assertTrue(ApkSignatureVerifier.signersCompatible(setOf(keyB, keyA), setOf(keyA)))
        assertFalse(ApkSignatureVerifier.signersCompatible(setOf(keyB, keyA), setOf(keyC)))
        assertFalse(ApkSignatureVerifier.signersCompatible(emptySet(), setOf(keyA)))
    }

    @Test
    fun candidateComparator_prefersRightInLtrAndLeftInRtl() {
        // LTR: right button (left=240) sorts BEFORE left button (left=20)
        assertTrue(PlayButtonFinder.compareCandidateFields(80, 300, 240, 80, 300, 20, isRtl = false) < 0)
        assertTrue(PlayButtonFinder.compareCandidateFields(80, 300, 20, 80, 300, 240, isRtl = false) > 0)
        // RTL: left button (left=20) sorts BEFORE right button (left=240)
        assertTrue(PlayButtonFinder.compareCandidateFields(80, 300, 20, 80, 300, 240, isRtl = true) < 0)
        assertTrue(PlayButtonFinder.compareCandidateFields(80, 300, 240, 80, 300, 20, isRtl = true) > 0)
        // Score and top still take priority
        assertTrue(PlayButtonFinder.compareCandidateFields(100, 400, 20, 80, 300, 240, isRtl = false) < 0)
        assertTrue(PlayButtonFinder.compareCandidateFields(80, 250, 20, 80, 300, 240, isRtl = false) < 0)
        assertTrue(PlayButtonFinder.isLocaleRtl(java.util.Locale("he")))
        assertTrue(PlayButtonFinder.isLocaleRtl(java.util.Locale("iw")))
        assertFalse(PlayButtonFinder.isLocaleRtl(java.util.Locale("es")))
    }
}
