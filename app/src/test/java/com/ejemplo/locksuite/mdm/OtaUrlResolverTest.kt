package com.ejemplo.locksuite.mdm

import com.ejemplo.locksuite.mdm.OtaUrlResolver.ManifestCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OtaUrlResolverTest {

    @Test
    fun `pickHighestManifest elige la version mas alta aunque otro servidor responda primero con version vieja`() {
        val firebaseOld = ManifestCandidate("https://locksuite-nueva.web.app/version.json", "{\"versionCode\":173}", 173)
        val cloudflareNew = ManifestCandidate("https://ota.locksuite.download/version.json", "{\"versionCode\":174}", 174)

        val picked = OtaUrlResolver.pickHighestManifest(listOf(firebaseOld, cloudflareNew))
        assertEquals(cloudflareNew, picked)
    }

    @Test
    fun `pickHighestManifest ante empate prefiere el orden oficial de SELF_MANIFEST_URLS`() {
        val webApp = ManifestCandidate("https://locksuite-nueva.web.app/version.json", "{\"versionCode\":174}", 174)
        val ota = ManifestCandidate("https://ota.locksuite.download/version.json", "{\"versionCode\":174}", 174)

        val picked = OtaUrlResolver.pickHighestManifest(listOf(webApp, ota))
        assertEquals(ota, picked)
    }

    @Test
    fun `pickHighestManifest ignora versiones invalidas y devuelve null si no hay ninguno usable`() {
        assertNull(OtaUrlResolver.pickHighestManifest(listOf(ManifestCandidate("https://ota.locksuite.download/version.json", "{}", 0))))
    }

    @Test
    fun `expandDownloadUrls prioriza Cloudflare R2 sobre Hosting, Store GCS y GitHub clasico`() {
        val otaUrls = OtaUrlResolver.expandDownloadUrls(
            "https://locksuite-nueva.web.app/locksuite-latest.apk",
            listOf("https://ota.locksuite.download/locksuite-latest.apk")
        )
        assertEquals(
            listOf(
                "https://ota.locksuite.download/locksuite-latest.apk",
                "https://locksuite-nueva.web.app/locksuite-latest.apk",
                "https://locksuite-nueva.firebaseapp.com/locksuite-latest.apk"
            ),
            otaUrls
        )

        val storeUrls = OtaUrlResolver.expandDownloadUrls(
            "https://storage.googleapis.com/locksuite-nueva-store-apks/aurora/com_waze/100_arm64_v8a.apks"
        )
        assertEquals(
            listOf(
                "https://store.locksuite.download/aurora/com_waze/100_arm64_v8a.apks",
                "https://storage.googleapis.com/locksuite-nueva-store-apks/aurora/com_waze/100_arm64_v8a.apks"
            ),
            storeUrls
        )

        val ghUrls = OtaUrlResolver.expandDownloadUrls(
            "https://github.com/Locksuite/Locksuite-Android/releases/download/store-apks-v1/Waze_5.11.5.1.apk"
        )
        assertEquals(
            listOf(
                "https://store.locksuite.download/classic/Waze_5.11.5.1.apk",
                "https://ota.locksuite.download/classic/Waze_5.11.5.1.apk",
                "https://github.com/Locksuite/Locksuite-Android/releases/download/store-apks-v1/Waze_5.11.5.1.apk"
            ),
            ghUrls
        )
    }

    @Test
    fun `expandDownloadUrls descarta URLs inseguras con http, traversal o espacios`() {
        val urls = OtaUrlResolver.expandDownloadUrls(
            "http://ota.locksuite.download/locksuite-latest.apk",
            listOf(
                "https://ota.locksuite.download/../secret.apk",
                "https://ota.locksuite.download/con espacio.apk",
                "https://ota.locksuite.download/locksuite-latest.apk"
            )
        )
        assertTrue(urls.contains("https://ota.locksuite.download/locksuite-latest.apk"))
        assertFalse(urls.any { it.startsWith("http://") || it.contains("..") || it.contains(" ") })
    }

    @Test
    fun `shouldAppendCacheBuster preserva Range en aurora pero agrega timestamp en OTA mutable`() {
        assertFalse(OtaUrlResolver.shouldAppendCacheBuster("https://store.locksuite.download/aurora/com_waze/100.apks"))
        assertFalse(OtaUrlResolver.shouldAppendCacheBuster("https://storage.googleapis.com/locksuite-nueva-store-apks/aurora/com_waze/100.apks"))
        assertTrue(OtaUrlResolver.shouldAppendCacheBuster("https://ota.locksuite.download/locksuite-latest.apk"))
        assertTrue(OtaUrlResolver.shouldAppendCacheBuster("https://locksuite-nueva.web.app/wallpapers.apk"))
    }

    @Test
    fun `manifestUrlsForChannel devuelve URLs beta separadas de stable`() {
        val betaUrls = OtaUrlResolver.manifestUrlsForChannel(BetaUpdatePolicy.CHANNEL_BETA)
        assertEquals("https://ota.locksuite.download/version-beta.json", betaUrls.first())
        assertTrue(betaUrls.all { it.endsWith("/version-beta.json") })

        val stableUrls = OtaUrlResolver.manifestUrlsForChannel(BetaUpdatePolicy.CHANNEL_STABLE)
        assertEquals("https://ota.locksuite.download/version.json", stableUrls.first())
        assertTrue(stableUrls.all { it.endsWith("/version.json") })

        val betaApkUrls = OtaUrlResolver.expandDownloadUrls("https://ota.locksuite.download/locksuite-beta.apk")
        assertEquals(
            listOf(
                "https://ota.locksuite.download/locksuite-beta.apk",
                "https://locksuite-nueva.web.app/locksuite-beta.apk",
                "https://locksuite-nueva.firebaseapp.com/locksuite-beta.apk"
            ),
            betaApkUrls
        )
    }
}
