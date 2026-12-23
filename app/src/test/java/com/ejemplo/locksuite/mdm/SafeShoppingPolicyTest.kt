package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeShoppingPolicyTest {

    @Test
    fun `effective store allow requires master, store, not purged and not suspended`() {
        assertTrue(SafeShoppingPolicy.isStoreEffectivelyAllowed(true, true, false, false))
        assertFalse(SafeShoppingPolicy.isStoreEffectivelyAllowed(false, true, false, false))
        assertFalse(SafeShoppingPolicy.isStoreEffectivelyAllowed(true, false, false, false))
        assertFalse(SafeShoppingPolicy.isStoreEffectivelyAllowed(true, true, true, false))
        assertFalse(SafeShoppingPolicy.isStoreEffectivelyAllowed(true, true, false, true))
    }

    @Test
    fun `all enrollment profiles keep Safe Shopping and DNS image switches disabled by default`() {
        for (profile in EnrollmentProfiles.ALL) {
            assertEquals("safeShoppingEnabled in ${profile.id}", false, profile.switches["safeShoppingEnabled"])
            assertEquals("safeShoppingMercadoLibre in ${profile.id}", false, profile.switches["safeShoppingMercadoLibre"])
            assertEquals("safeShoppingShein in ${profile.id}", false, profile.switches["safeShoppingShein"])
            assertEquals("safeShoppingAliExpress in ${profile.id}", false, profile.switches["safeShoppingAliExpress"])
            assertEquals("sheinImagesBlocked in ${profile.id}", false, profile.switches["sheinImagesBlocked"])
            assertEquals("aliExpressImagesBlocked in ${profile.id}", false, profile.switches["aliExpressImagesBlocked"])
        }
    }

    @Test
    fun `home urls map regions properly`() {
        assertEquals(
            "https://www.mercadolibre.com.ar/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.MERCADO_LIBRE, "AR")
        )
        assertEquals(
            "https://www.mercadolibre.com.mx/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.MERCADO_LIBRE, "mx")
        )
        assertEquals(
            "https://www.mercadolivre.com.br/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.MERCADO_LIBRE, "BR")
        )
        assertEquals(
            "https://m.shein.com/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.SHEIN, "AR")
        )
        assertEquals(
            "https://es.aliexpress.com/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.ALIEXPRESS, "AR")
        )
        assertEquals(
            "https://pt.aliexpress.com/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.ALIEXPRESS, "BR")
        )
        assertEquals(
            "https://m.aliexpress.com/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.ALIEXPRESS, "US")
        )
    }

    @Test
    fun `navigation enforces strict HTTPS and store allowlists`() {
        // Mercado Libre
        assertTrue(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.MERCADO_LIBRE, "https://www.mercadolibre.com.ar/celulares"))
        assertTrue(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.MERCADO_LIBRE, "https://www.mercadopago.com.ar/checkout"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.MERCADO_LIBRE, "http://www.mercadolibre.com.ar/"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.MERCADO_LIBRE, "https://play.mercadolibre.com.ar/"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.MERCADO_LIBRE, "https://www.mercadolibre.com.ar/clips/123"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.MERCADO_LIBRE, "https://www.mercadolibre.com.ar/mercado-play/movie"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.MERCADO_LIBRE, "https://www.youtube.com/watch?v=123"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.MERCADO_LIBRE, "https://m.shein.com/"))

        // SHEIN
        assertTrue(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.SHEIN, "https://m.shein.com/ar/product-p-123.html"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.SHEIN, "https://live.shein.com/"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.SHEIN, "https://m.shein.com/live/123"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.SHEIN, "https://m.shein.com/videos/abc"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.SHEIN, "javascript:alert(1)"))

        // AliExpress
        assertTrue(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.ALIEXPRESS, "https://es.aliexpress.com/item/12345.html"))
        assertTrue(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.ALIEXPRESS, "https://login.alibaba.com/"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.ALIEXPRESS, "https://live.aliexpress.com/"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.ALIEXPRESS, "https://es.aliexpress.com/feed/post"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.ALIEXPRESS, "https://www.google.com/search?q=test"))
    }

    @Test
    fun `video hosts, extensions and mime types are hard blocked`() {
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://video-static-clips.mms.mlstatic.com/foo.mp4"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://clips.mlstatic.com/bar"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://video.ltwebstatic.com/abc.m3u8"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://video.aliexpress-media.com/v/123"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://cloud.video.taobao.com/play/u/1.mp4"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://http2.mlstatic.com/demo.webm"))
        assertFalse(SafeShoppingPolicy.isVideoUrl("https://http2.mlstatic.com/D_NQ_NP_12345-MLA.webp"))

        assertFalse(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.MERCADO_LIBRE, "https://video-static-clips.mms.mlstatic.com/foo.mp4"))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.MERCADO_LIBRE, "https://http2.mlstatic.com/frontend-assets/app.js"))
        assertFalse(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.SHEIN, "https://video.ltwebstatic.com/v.mp4"))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.SHEIN, "https://common.ltwebstatic.com/bundle.js"))
        assertFalse(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.ALIEXPRESS, "https://cloud.video.taobao.com/1.mp4"))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.ALIEXPRESS, "https://assets.aliexpress-media.com/g/app.js"))

        assertTrue(SafeShoppingPolicy.isVideoContentType("video/mp4"))
        assertTrue(SafeShoppingPolicy.isVideoContentType("application/vnd.apple.mpegurl"))
        assertFalse(SafeShoppingPolicy.isVideoContentType("image/webp"))
    }

    @Test
    fun `image request classifier catches images without hijacking js css fonts`() {
        assertTrue(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.MERCADO_LIBRE, "https://http2.mlstatic.com/D_NQ_NP_123-MLA.webp"))
        assertTrue(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.MERCADO_LIBRE, "https://http2.mlstatic.com/D_12345"))
        assertFalse(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.MERCADO_LIBRE, "https://http2.mlstatic.com/frontend-assets/vendor.js"))
        assertFalse(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.MERCADO_LIBRE, "https://http2.mlstatic.com/frontend-assets/font.woff2"))

        assertTrue(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.SHEIN, "https://img.ltwebstatic.com/images3_pi/2025/a"))
        assertFalse(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.SHEIN, "https://common.ltwebstatic.com/style.css"))

        assertTrue(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.ALIEXPRESS, "https://ae-pic-a1.aliexpress-media.com/kf/S123"))
        assertTrue(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.ALIEXPRESS, "https://ae01.alicdn.com/kf/H123"))
        assertFalse(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.ALIEXPRESS, "https://assets.aliexpress-media.com/app.js"))
        assertFalse(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.ALIEXPRESS, "https://pdp.aliexpress-media.com/api/item"))
    }

    @Test
    fun `svg suspicion guard flags embedded raster images and oversized svgs`() {
        assertFalse(SafeShoppingPolicy.isSvgSuspicious("<svg><path d='M0 0h10v10H0z'/></svg>", 40))
        assertTrue(SafeShoppingPolicy.isSvgSuspicious("<svg><image href='https://x/a.jpg'/></svg>", 42))
        assertTrue(SafeShoppingPolicy.isSvgSuspicious("<svg>data:image/png;base64,AAA</svg>", 40))
        assertTrue(SafeShoppingPolicy.isSvgSuspicious("<svg></svg>", SafeShoppingPolicy.MAX_SVG_BYTES + 1))
    }
}
