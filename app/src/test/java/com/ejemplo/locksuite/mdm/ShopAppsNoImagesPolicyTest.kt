package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShopAppsNoImagesPolicyTest {

    @Test
    fun `shein blocks only verified media subdomains`() {
        // Bloqueados
        assertTrue(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("img.ltwebstatic.com"))
        assertTrue(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("video.ltwebstatic.com"))
        assertTrue(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("imgholder.ltwebstatic.com"))
        assertTrue(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("img.shein.com"))
        assertTrue(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("video.shein.com"))
        assertTrue(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("IMG.LTWEBSTATIC.COM."))
        assertTrue(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("sub.img.ltwebstatic.com"))
        assertTrue(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("video2.ltwebstatic.com"))

        // Permitidos (código, API, navegación)
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("m.shein.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("ar.shein.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("us.shein.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("www.shein.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("api-service.shein.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("common.ltwebstatic.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("cjs.ltwebstatic.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("sheinm.ltwebstatic.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("sheinh5.ltwebstatic.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("shein.ltwebstatic.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("sheinsz.ltwebstatic.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("sc.ltwebstatic.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("armor.ltwebstatic.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("ltwebstatic.com"))
        assertFalse(ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain("shein.com"))
    }

    @Test
    fun `aliexpress blocks only verified media subdomains`() {
        // Bloqueados
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("ae-pic-a1.aliexpress-media.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("ae-pic-a2.aliexpress-media.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("ae-pic-a3.aliexpress-media.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("ae-pic-a4.aliexpress-media.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("ae-pic-a9.aliexpress-media.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("video.aliexpress-media.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("ae01.alicdn.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("ae05.alicdn.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("img.alicdn.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("gw.alicdn.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("sc01.alicdn.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("cbu01.alicdn.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("cloud.video.taobao.com"))
        assertTrue(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("video.alibaba.com"))

        // Permitidos (código, API, fuentes, dominios raíz)
        assertFalse(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("assets.aliexpress-media.com"))
        assertFalse(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("pdp.aliexpress-media.com"))
        assertFalse(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("aliexpress-media.com"))
        assertFalse(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("assets.alicdn.com"))
        assertFalse(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("g.alicdn.com"))
        assertFalse(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("at.alicdn.com"))
        assertFalse(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("alicdn.com"))
        assertFalse(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("acs.aliexpress.com"))
        assertFalse(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("api.aliexpress.com"))
        assertFalse(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("mtop.aliexpress.com"))
        assertFalse(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("es.aliexpress.com"))
        assertFalse(ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain("checkout.aliexpress.com"))
    }

    @Test
    fun `zero collateral impact on unrelated apps and services`() {
        val unrelated = listOf(
            "http2.mlstatic.com",
            "api.mercadopago.com",
            "www.google.com",
            "lh3.googleusercontent.com",
            "mmg.whatsapp.net",
            "fonts.googleapis.com"
        )
        for (d in unrelated) {
            assertFalse("shein shouldn't block $d", ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain(d))
            assertFalse("aliexpress shouldn't block $d", ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain(d))
        }
    }

    @Test
    fun `isEffectivelyActive respects switch, suspension and offline ROM`() {
        assertTrue(ShopAppsNoImagesPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = false, isRomOffline = false))
        assertFalse(ShopAppsNoImagesPolicy.isEffectivelyActive(switchEnabled = false, lockSuiteSuspended = false, isRomOffline = false))
        assertFalse(ShopAppsNoImagesPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = true, isRomOffline = false))
        assertFalse(ShopAppsNoImagesPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = false, isRomOffline = true))
    }
}
