package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HageziListsPolicyTest {

    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)

    @Test
    fun `activeListIds mapea los 4 interruptores correctamente`() {
        assertEquals(emptySet<String>(), HageziListsPolicy.activeListIds(false, false, false, false))
        assertEquals(setOf("light"), HageziListsPolicy.activeListIds(true, false, false, false))
        assertEquals(
            setOf("light", "doh_bypass", "nsfw", "gambling", "fake"),
            HageziListsPolicy.activeListIds(true, true, true, true)
        )
    }

    @Test
    fun `parseManifest acepta entradas validas y rechaza inseguras`() {
        val json = """
        {
          "version": 1,
          "updatedAt": "2026-12-20T20:00:00Z",
          "lists": {
            "light": {
              "url": "https://ota.locksuite.download/hagezi/light.txt.gz",
              "sha256": "$shaA",
              "gzSha256": "$shaB",
              "domains": 90000,
              "bytes": 1900000,
              "gzBytes": 450000
            },
            "nsfw": {
              "url": "http://evil.example/nsfw.txt.gz",
              "sha256": "$shaA",
              "gzSha256": "$shaB",
              "domains": 50000,
              "bytes": 1000000,
              "gzBytes": 300000
            },
            "fake": {
              "url": "https://ota.locksuite.download/hagezi/fake.txt.gz",
              "sha256": "mal-sha",
              "gzSha256": "$shaB",
              "domains": 5000,
              "bytes": 100000,
              "gzBytes": 30000
            }
          }
        }
        """.trimIndent()
        val parsed = HageziListsPolicy.parseManifest(json)
        assertNotNull(parsed)
        assertEquals(setOf("light"), parsed!!.lists.keys)
        assertEquals(90000, parsed.lists["light"]!!.domains)
    }

    @Test
    fun `parseManifest devuelve null si no hay entradas validas`() {
        assertNull(HageziListsPolicy.parseManifest("{}"))
        assertNull(HageziListsPolicy.parseManifest("not json"))
    }

    @Test
    fun `isSyncDue e isInErrorCooldown respetan ventanas`() {
        val now = 10_000_000_000L
        assertTrue(HageziListsPolicy.isSyncDue(0L, now))
        assertFalse(HageziListsPolicy.isSyncDue(now - 60_000L, now))
        assertTrue(HageziListsPolicy.isSyncDue(now - HageziListsPolicy.SYNC_INTERVAL_MS - 1L, now))
        assertTrue(HageziListsPolicy.isInErrorCooldown(now - 60_000L, now))
        assertFalse(HageziListsPolicy.isInErrorCooldown(now - HageziListsPolicy.ERROR_COOLDOWN_MS - 1L, now))
    }
}
