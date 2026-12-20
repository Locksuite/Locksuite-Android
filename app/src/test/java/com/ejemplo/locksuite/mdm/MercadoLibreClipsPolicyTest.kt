package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MercadoLibreClipsPolicyTest {

    @Test
    fun `bloquea play mercadolibre sin tocar mlstatic ni login o captcha`() {
        assertTrue(MercadoLibreClipsPolicy.isBlockedPlayDomain("play.mercadolibre.com.ar"))
        assertTrue(MercadoLibreClipsPolicy.isBlockedPlayDomain("play.mercadolibre.com"))
        assertTrue(MercadoLibreClipsPolicy.isBlockedPlayDomain("sub.play.mercadolivre.com.br"))

        assertFalse(MercadoLibreClipsPolicy.isBlockedPlayDomain("http2.mlstatic.com"))
        assertFalse(MercadoLibreClipsPolicy.isBlockedPlayDomain("www.mercadolibre.com.ar"))
        assertFalse(MercadoLibreClipsPolicy.isBlockedPlayDomain("mobile.mercadolibre.com.ar"))
        assertFalse(MercadoLibreClipsPolicy.isBlockedPlayDomain("api.mercadolibre.com"))
    }

    @Test
    fun `detecta activities ids pestanas y frases de clips o mercado play`() {
        assertEquals(
            MercadoLibreClipsPolicy.Veredicto.CLIPS_O_PLAY,
            MercadoLibreClipsPolicy.evaluar(
                MercadoLibreClipsPolicy.Retrato(activityClass = "com.mercadolibre.clips.ClipsViewerActivity")
            )
        )
        assertEquals(
            MercadoLibreClipsPolicy.Veredicto.CLIPS_O_PLAY,
            MercadoLibreClipsPolicy.evaluar(
                MercadoLibreClipsPolicy.Retrato(idsDeVista = listOf("com.mercadolibre:id/mplay_player_root"))
            )
        )
        assertEquals(
            MercadoLibreClipsPolicy.Veredicto.CLIPS_O_PLAY,
            MercadoLibreClipsPolicy.evaluar(
                MercadoLibreClipsPolicy.Retrato(
                    tabs = listOf(MercadoLibreClipsPolicy.TabCandidate("Clips", isSelected = true, inNavChrome = true))
                )
            )
        )
        assertEquals(
            MercadoLibreClipsPolicy.Veredicto.CLIPS_O_PLAY,
            MercadoLibreClipsPolicy.evaluar(
                MercadoLibreClipsPolicy.Retrato(textosCortos = listOf("Mercado Play"))
            )
        )
    }

    @Test
    fun `permite ficha de producto buscador carrito y checkout`() {
        assertEquals(
            MercadoLibreClipsPolicy.Veredicto.PERMITIR,
            MercadoLibreClipsPolicy.evaluar(
                MercadoLibreClipsPolicy.Retrato(
                    activityClass = "com.mercadolibre.android.vip.VipActivity",
                    textosCortos = listOf("Notebook 16GB", "Mercado Play")
                )
            )
        )
        assertEquals(
            MercadoLibreClipsPolicy.Veredicto.PERMITIR,
            MercadoLibreClipsPolicy.evaluar(
                MercadoLibreClipsPolicy.Retrato(
                    activityClass = "com.mercadolibre.search.SearchActivity",
                    hayCampoEditable = true,
                    textosCortos = listOf("Mercado Play")
                )
            )
        )
        assertEquals(
            MercadoLibreClipsPolicy.Veredicto.PERMITIR,
            MercadoLibreClipsPolicy.evaluar(
                MercadoLibreClipsPolicy.Retrato(
                    activityClass = "com.mercadolibre.checkout.CheckoutActivity"
                )
            )
        )
    }
}
