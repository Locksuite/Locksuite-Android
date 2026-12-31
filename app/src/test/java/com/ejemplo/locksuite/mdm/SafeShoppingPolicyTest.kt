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
            assertEquals("cookidooImagesBlocked in ${profile.id}", false, profile.switches["cookidooImagesBlocked"])
            assertEquals("zonapropImagesBlocked in ${profile.id}", false, profile.switches["zonapropImagesBlocked"])
            assertEquals("myheritageImagesBlocked in ${profile.id}", false, profile.switches["myheritageImagesBlocked"])
            assertEquals("safeShoppingAmazon in ${profile.id}", false, profile.switches["safeShoppingAmazon"])
            assertEquals("safeShoppingAirbnb in ${profile.id}", false, profile.switches["safeShoppingAirbnb"])
            assertEquals("safeShoppingBooking in ${profile.id}", false, profile.switches["safeShoppingBooking"])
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
        assertEquals(
            "https://www.amazon.com/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.AMAZON, "AR")
        )
        assertEquals(
            "https://www.amazon.com.mx/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.AMAZON, "MX")
        )
        assertEquals(
            "https://www.amazon.es/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.AMAZON, "ES")
        )
        assertEquals(
            "https://www.airbnb.com.ar/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.AIRBNB, "AR")
        )
        assertEquals(
            "https://he.airbnb.com/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.AIRBNB, "IL")
        )
        assertEquals(
            "https://www.airbnb.com/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.AIRBNB, "US")
        )
        assertEquals(
            "https://www.booking.com/",
            SafeShoppingPolicy.homeUrlForCountry(SafeShoppingStore.BOOKING, "AR")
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

        // Amazon
        assertTrue(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AMAZON, "https://www.amazon.com/dp/B08N5WRWNW"))
        assertTrue(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AMAZON, "https://www.amazon.es/gp/cart/view.html"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AMAZON, "http://www.amazon.com/"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AMAZON, "https://www.amazon.com/gp/video/storefront"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AMAZON, "https://www.amazon.com/inspire"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AMAZON, "https://www.amazon.com/live"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AMAZON, "https://www.primevideo.com/"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AMAZON, "https://www.youtube.com/watch?v=123"))

        // Airbnb
        assertTrue(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AIRBNB, "https://www.airbnb.com.ar/rooms/12345"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AIRBNB, "http://www.airbnb.com.ar/"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AIRBNB, "https://www.airbnb.com/live"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AIRBNB, "https://www.airbnb.com/reels/123"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.AIRBNB, "https://www.booking.com/"))

        // Booking
        assertTrue(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.BOOKING, "https://www.booking.com/hotel/ar/example.html"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.BOOKING, "http://www.booking.com/"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.BOOKING, "https://www.booking.com/video/123"))
        assertFalse(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.BOOKING, "https://www.airbnb.com/"))
    }

    @Test
    fun `video hosts, extensions and mime types are hard blocked`() {
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://video-static-clips.mms.mlstatic.com/foo.mp4"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://clips.mlstatic.com/bar"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://video.ltwebstatic.com/abc.m3u8"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://video.aliexpress-media.com/v/123"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://cloud.video.taobao.com/play/u/1.mp4"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://http2.mlstatic.com/demo.webm"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://m.media-amazon.com/images/S/x/foo.mp4/productVideoOptimized"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://stream.media.muscache.com/abc/playlist"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://video.bstatic.com/clip.mp4"))
        assertTrue(SafeShoppingPolicy.isVideoUrl("https://atv-ps.amazon.com/cdp/catalog"))
        assertFalse(SafeShoppingPolicy.isVideoUrl("https://http2.mlstatic.com/D_NQ_NP_12345-MLA.webp"))

        assertFalse(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.MERCADO_LIBRE, "https://video-static-clips.mms.mlstatic.com/foo.mp4"))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.MERCADO_LIBRE, "https://http2.mlstatic.com/frontend-assets/app.js"))
        assertFalse(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.SHEIN, "https://video.ltwebstatic.com/v.mp4"))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.SHEIN, "https://common.ltwebstatic.com/bundle.js"))
        assertFalse(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.ALIEXPRESS, "https://cloud.video.taobao.com/1.mp4"))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.ALIEXPRESS, "https://assets.aliexpress-media.com/g/app.js"))

        // Amazon / Airbnb / Booking resources (WAF, maps, blocked video/external images)
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.AMAZON, "https://m.media-amazon.com/images/I/app.js"))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.AMAZON, "https://edge.awswaf.com/challenge.js"))
        assertFalse(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.AMAZON, "https://m.media-amazon.com/images/S/x/foo.mp4/productVideoOptimized"))
        assertFalse(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.AMAZON, "https://www.primevideo.com/api"))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.AIRBNB, "https://a0.muscache.com/airbnb/static/app.js"))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.AIRBNB, "https://maps.googleapis.com/maps/api/js"))
        assertFalse(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.AIRBNB, "https://stream.media.muscache.com/v.m3u8"))
        assertFalse(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.AIRBNB, "https://lh3.googleusercontent.com/photo.jpg"))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.BOOKING, "https://cf.bstatic.com/static/js/main.js"))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.BOOKING, "https://maps.googleapis.com/maps/api/js"))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.BOOKING, "https://token.awswaf.com/check"))
        assertFalse(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.BOOKING, "https://lh3.googleusercontent.com/hotel.jpg"))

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

        assertTrue(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.AMAZON, "https://m.media-amazon.com/images/I/71abc"))
        assertFalse(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.AMAZON, "https://m.media-amazon.com/images/I/vendor.js"))
        assertFalse(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.AMAZON, "https://m.media-amazon.com/images/I/style.css"))

        assertTrue(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.AIRBNB, "https://a0.muscache.com/im/pictures/12345"))
        assertTrue(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.AIRBNB, "https://a0.muscache.com/pictures/abc"))
        assertFalse(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.AIRBNB, "https://a0.muscache.com/im/font.woff2"))
        assertFalse(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.AIRBNB, "https://a0.muscache.com/airbnb/api/v3.json"))

        assertTrue(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.BOOKING, "https://cf.bstatic.com/xdata/images/hotel/max1024x768/123"))
        assertFalse(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.BOOKING, "https://cf.bstatic.com/xdata/images/data.json"))
        assertFalse(SafeShoppingPolicy.isLikelyImageRequest(SafeShoppingStore.BOOKING, "https://cf.bstatic.com/static/js/app.js"))
    }

    @Test
    fun `svg suspicion guard flags embedded raster images and oversized svgs`() {
        assertFalse(SafeShoppingPolicy.isSvgSuspicious("<svg><path d='M0 0h10v10H0z'/></svg>", 40))
        assertTrue(SafeShoppingPolicy.isSvgSuspicious("<svg><image href='https://x/a.jpg'/></svg>", 42))
        assertTrue(SafeShoppingPolicy.isSvgSuspicious("<svg>data:image/png;base64,AAA</svg>", 40))
        assertTrue(SafeShoppingPolicy.isSvgSuspicious("<svg></svg>", SafeShoppingPolicy.MAX_SVG_BYTES + 1))
    }

    /** 30/12/2026 (B.173): el navegador no codifica estos caracteres y el enlace propio se rechazaba. */
    @Test
    fun `store links with characters browsers leave unencoded are still recognized`() {
        val shein = "https://m.shein.com/ar/Women-c-1.html?src_identifier=fc=Women`sc={x}|y^z[1]&d=100%"
        assertTrue(SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.SHEIN, shein))
        assertTrue(SafeShoppingPolicy.isResourceAllowed(SafeShoppingStore.MERCADO_LIBRE, "https://http2.mlstatic.com/a|b.webp#x#y"))
        // Lo que se decide por dominio o por ruta sigue igual de estricto.
        for (malo in listOf(
            "https://evil.com/?u=`https://m.shein.com/|",
            "https://evil.com\\.shein.com/",
            "https://m.shein.com|.evil.com/",
            "https://m.shein.com@evil.com/`",
            "https://m.shein.com/%6Cive/abc|",
            "https://m.shein.com/video/`"
        )) {
            assertFalse(malo, SafeShoppingPolicy.isNavigationAllowed(SafeShoppingStore.SHEIN, malo))
        }
    }

    @Test
    fun `store reopens itself at most twice in a short time`() {
        val now = 10_000_000L
        assertTrue(SafeShoppingPolicy.shouldReopenAfterCrash(emptyList(), now))
        assertTrue(SafeShoppingPolicy.shouldReopenAfterCrash(listOf(now - 5_000), now))
        assertFalse(SafeShoppingPolicy.shouldReopenAfterCrash(listOf(now - 9_000, now - 5_000), now))
        assertTrue(SafeShoppingPolicy.shouldReopenAfterCrash(listOf(now - 900_000, now - 800_000), now))
    }
}
