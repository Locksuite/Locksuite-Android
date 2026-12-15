package com.ejemplo.locksuite.mdm

import com.ejemplo.locksuite.mdm.PlayStoreDownloadSourcePolicy.AppSourceOverride
import com.ejemplo.locksuite.mdm.PlayStoreDownloadSourcePolicy.EffectiveSource
import com.ejemplo.locksuite.mdm.PlayStoreDownloadSourcePolicy.GlobalSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayStoreDownloadSourcePolicyTest {

    @Test
    fun defaultsAndKeyParsing() {
        assertEquals(GlobalSource.SERVERS_FIRST, GlobalSource.fromKey(null))
        assertEquals(GlobalSource.SERVERS_FIRST, GlobalSource.fromKey("unknown"))
        assertEquals(GlobalSource.PLAY_SURGICAL, GlobalSource.fromKey("play_surgical"))

        assertEquals(AppSourceOverride.INHERIT, AppSourceOverride.fromKey(null))
        assertEquals(AppSourceOverride.INHERIT, AppSourceOverride.fromKey("bogus"))
        assertEquals(AppSourceOverride.SERVERS_FIRST, AppSourceOverride.fromKey("servers_first"))
        assertEquals(AppSourceOverride.PLAY_SURGICAL, AppSourceOverride.fromKey("play_surgical"))
    }

    @Test
    fun inheritanceAndPerAppOverridesWork() {
        assertEquals(
            EffectiveSource.SERVERS_FIRST,
            PlayStoreDownloadSourcePolicy.resolveEffectiveSource(GlobalSource.SERVERS_FIRST, AppSourceOverride.INHERIT)
        )
        assertEquals(
            EffectiveSource.PLAY_SURGICAL,
            PlayStoreDownloadSourcePolicy.resolveEffectiveSource(GlobalSource.PLAY_SURGICAL, AppSourceOverride.INHERIT)
        )
        assertEquals(
            EffectiveSource.PLAY_SURGICAL,
            PlayStoreDownloadSourcePolicy.resolveEffectiveSource(GlobalSource.SERVERS_FIRST, AppSourceOverride.PLAY_SURGICAL)
        )
        assertEquals(
            EffectiveSource.SERVERS_FIRST,
            PlayStoreDownloadSourcePolicy.resolveEffectiveSource(GlobalSource.PLAY_SURGICAL, AppSourceOverride.SERVERS_FIRST)
        )
    }

    @Test
    fun encodeAndDecodeRoundTripAndInheritRemoval() {
        val initial = mapOf(
            "com.whatsapp" to AppSourceOverride.PLAY_SURGICAL,
            "org.telegram.messenger" to AppSourceOverride.SERVERS_FIRST,
            "com.ignored" to AppSourceOverride.INHERIT
        )
        val encoded = PlayStoreDownloadSourcePolicy.encodeOverrides(initial)
        val decoded = PlayStoreDownloadSourcePolicy.decodeOverrides(encoded)
        assertEquals(2, decoded.size)
        assertEquals(AppSourceOverride.PLAY_SURGICAL, decoded["com.whatsapp"])
        assertEquals(AppSourceOverride.SERVERS_FIRST, decoded["org.telegram.messenger"])

        val updated = PlayStoreDownloadSourcePolicy.withAppOverride(
            decoded, "com.whatsapp", AppSourceOverride.INHERIT
        )
        assertTrue("com.whatsapp" !in updated)
        assertEquals(AppSourceOverride.SERVERS_FIRST, updated["org.telegram.messenger"])

        // Tolerates malformed lines and semicolon separators
        val messy = PlayStoreDownloadSourcePolicy.decodeOverrides(";=bad\ncom.a=play_surgical;com.b=invalid\n")
        assertEquals(mapOf("com.a" to AppSourceOverride.PLAY_SURGICAL), messy)
    }

    @Test
    fun partitionsForcedPackagesCorrectly() {
        val pkgs = listOf("com.a", "com.b", "com.c")
        val overrides = mapOf(
            "com.b" to AppSourceOverride.PLAY_SURGICAL,
            "com.c" to AppSourceOverride.SERVERS_FIRST
        )

        val playGlobalServers = PlayStoreDownloadSourcePolicy.resolvePlayForcedPackages(
            pkgs, GlobalSource.SERVERS_FIRST, overrides
        )
        val srvGlobalServers = PlayStoreDownloadSourcePolicy.resolveServersForcedPackages(
            pkgs, GlobalSource.SERVERS_FIRST, overrides
        )
        assertEquals(setOf("com.b"), playGlobalServers)
        assertEquals(setOf("com.a", "com.c"), srvGlobalServers)

        val playGlobalPlay = PlayStoreDownloadSourcePolicy.resolvePlayForcedPackages(
            pkgs, GlobalSource.PLAY_SURGICAL, overrides
        )
        val srvGlobalPlay = PlayStoreDownloadSourcePolicy.resolveServersForcedPackages(
            pkgs, GlobalSource.PLAY_SURGICAL, overrides
        )
        assertEquals(setOf("com.a", "com.b"), playGlobalPlay)
        assertEquals(setOf("com.c"), srvGlobalPlay)
    }
}
