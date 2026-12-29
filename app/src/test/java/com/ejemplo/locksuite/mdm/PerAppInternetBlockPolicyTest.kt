package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerAppInternetBlockPolicyTest {

    @Test
    fun soloPulsarSubwaySurfersEInShotEstanSoportados() {
        assertTrue(PerAppInternetBlockPolicy.isSupported("com.rhmsoft.pulsar"))
        assertTrue(PerAppInternetBlockPolicy.isSupported("com.rhmsoft.pulsar.pro"))
        assertTrue(PerAppInternetBlockPolicy.isSupported("com.kiloo.subwaysurf"))
        assertTrue(PerAppInternetBlockPolicy.isSupported("com.camerasideas.instashot"))

        assertFalse(PerAppInternetBlockPolicy.isSupported("com.whatsapp"))
        assertFalse(PerAppInternetBlockPolicy.isSupported("com.waze"))
        assertFalse(PerAppInternetBlockPolicy.isSupported("com.android.chrome"))
        assertFalse(PerAppInternetBlockPolicy.isSupported(""))

        assertEquals(
            setOf("com.rhmsoft.pulsar", "com.kiloo.subwaysurf", "com.camerasideas.instashot"),
            PerAppInternetBlockPolicy.filterSupported(
                listOf(
                    "com.whatsapp",
                    "com.rhmsoft.pulsar",
                    "com.waze",
                    "com.kiloo.subwaysurf",
                    "com.camerasideas.instashot"
                )
            )
        )
    }

    @Test
    fun matcheaDominiosExactosSubdominiosMayusculasYPuntoFinal() {
        val blocked = setOf("com.rhmsoft.pulsar", "com.kiloo.subwaysurf", "com.camerasideas.instashot")

        // Pulsar
        assertEquals(
            "com.rhmsoft.pulsar",
            PerAppInternetBlockPolicy.matchedPackageForDomain("rhmsoft.com", blocked)
        )
        assertEquals(
            "com.rhmsoft.pulsar",
            PerAppInternetBlockPolicy.matchedPackageForDomain("API.Spotify.COM.", blocked)
        )
        assertEquals(
            "com.rhmsoft.pulsar",
            PerAppInternetBlockPolicy.matchedPackageForDomain("i.scdn.co", blocked)
        )
        assertEquals(
            "com.rhmsoft.pulsar",
            PerAppInternetBlockPolicy.matchedPackageForDomain("ws.audioscrobbler.com", blocked)
        )
        assertEquals(
            "com.rhmsoft.pulsar",
            PerAppInternetBlockPolicy.matchedPackageForDomain("is1-ssl.mzstatic.com", blocked)
        )

        // Subway Surfers (backend SYBO/Kiloo + SDKs de anuncios/telemetría)
        assertEquals(
            "com.kiloo.subwaysurf",
            PerAppInternetBlockPolicy.matchedPackageForDomain("subway.prod.sybo.net", blocked)
        )
        assertEquals(
            "com.kiloo.subwaysurf",
            PerAppInternetBlockPolicy.matchedPackageForDomain("network-check.sybo.net", blocked)
        )
        assertEquals(
            "com.kiloo.subwaysurf",
            PerAppInternetBlockPolicy.matchedPackageForDomain("manifest.tower.sybo.net", blocked)
        )
        assertEquals(
            "com.kiloo.subwaysurf",
            PerAppInternetBlockPolicy.matchedPackageForDomain("sybo.helpshift.com", blocked)
        )
        assertEquals(
            "com.kiloo.subwaysurf",
            PerAppInternetBlockPolicy.matchedPackageForDomain("adserver.unityads.unity3d.com", blocked)
        )
        assertEquals(
            "com.kiloo.subwaysurf",
            PerAppInternetBlockPolicy.matchedPackageForDomain("cdn-adn.rayjump.com", blocked)
        )
        assertEquals(
            "com.kiloo.subwaysurf",
            PerAppInternetBlockPolicy.matchedPackageForDomain("googleads.g.doubleclick.net", blocked)
        )
        assertEquals(
            "com.kiloo.subwaysurf",
            PerAppInternetBlockPolicy.matchedPackageForDomain("graph.facebook.com", blocked)
        )
        assertEquals(
            "com.kiloo.subwaysurf",
            PerAppInternetBlockPolicy.matchedPackageForDomain("init.supersonicads.com", blocked)
        )
        assertEquals(
            "com.kiloo.subwaysurf",
            PerAppInternetBlockPolicy.matchedPackageForDomain("d.applovin.com", blocked)
        )
        assertEquals(
            "com.kiloo.subwaysurf",
            PerAppInternetBlockPolicy.matchedPackageForDomain("api.vungle.com", blocked)
        )
        assertEquals(
            "com.kiloo.subwaysurf",
            PerAppInternetBlockPolicy.matchedPackageForDomain("sdk.singular.net", blocked)
        )

        // InShot (tienda/stickers/IA/VIP + GIFs + anuncios Exodus #804634)
        val soloInShot = setOf("com.camerasideas.instashot")
        assertEquals(
            "com.camerasideas.instashot",
            PerAppInternetBlockPolicy.matchedPackageForDomain("ai.inshot.cc", soloInShot)
        )
        assertEquals(
            "com.camerasideas.instashot",
            PerAppInternetBlockPolicy.matchedPackageForDomain("v.inshot.com", soloInShot)
        )
        assertEquals(
            "com.camerasideas.instashot",
            PerAppInternetBlockPolicy.matchedPackageForDomain("vip.inshotapp.com", soloInShot)
        )
        assertEquals(
            "com.camerasideas.instashot",
            PerAppInternetBlockPolicy.matchedPackageForDomain("d.applovin.com", soloInShot)
        )
        assertEquals(
            "com.camerasideas.instashot",
            PerAppInternetBlockPolicy.matchedPackageForDomain("api.giphy.com", soloInShot)
        )
        assertEquals(
            "com.camerasideas.instashot",
            PerAppInternetBlockPolicy.matchedPackageForDomain("tenor.googleapis.com", soloInShot)
        )
    }

    @Test
    fun aislamientoEntreAppsYDesactivadoNoBloqueaNada() {
        // Solo Pulsar bloqueado -> dominios exclusivos de Subway Surfers e InShot pasan
        val soloPulsar = setOf("com.rhmsoft.pulsar")
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("subway.prod.sybo.net", soloPulsar))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("adserver.unityads.unity3d.com", soloPulsar))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("inshot.cc", soloPulsar))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("api.giphy.com", soloPulsar))
        assertEquals("com.rhmsoft.pulsar", PerAppInternetBlockPolicy.matchedPackageForDomain("api.spotify.com", soloPulsar))

        // Solo Subway Surfers bloqueado -> dominios exclusivos de Pulsar e InShot pasan
        val soloSubway = setOf("com.kiloo.subwaysurf")
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("rhmsoft.com", soloSubway))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("api.spotify.com", soloSubway))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("ws.audioscrobbler.com", soloSubway))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("inshot.cc", soloSubway))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("vip.inshotapp.com", soloSubway))
        assertEquals("com.kiloo.subwaysurf", PerAppInternetBlockPolicy.matchedPackageForDomain("subway.prod.sybo.net", soloSubway))

        // Solo InShot bloqueado -> dominios exclusivos de Pulsar y Subway pasan
        val soloInShot = setOf("com.camerasideas.instashot")
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("rhmsoft.com", soloInShot))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("subway.prod.sybo.net", soloInShot))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("api.spotify.com", soloInShot))
        assertEquals("com.camerasideas.instashot", PerAppInternetBlockPolicy.matchedPackageForDomain("ai.inshot.cc", soloInShot))

        // Ninguna activa o solo paquetes no soportados -> todo pasa
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("subway.prod.sybo.net", emptySet()))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("inshot.cc", emptySet()))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("api.spotify.com", setOf("com.whatsapp")))

        // No debe haber falsos positivos por sufijo parcial (e.g. "mysybo.net" != "sybo.net")
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("mysybo.net", soloSubway))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("notspotify.com", soloPulsar))
        assertNull(PerAppInternetBlockPolicy.matchedPackageForDomain("myinshot.cc", soloInShot))
    }

    @Test
    fun nuncaBloqueaInfraestructuraNiDominiosDeAppsKosher() {
        val allSupported = PerAppInternetBlockPolicy.SUPPORTED_PACKAGES
        val allDomains = PerAppInternetBlockPolicy.domainsForPackages(allSupported)

        // Ningún dominio de infraestructura de LockSuite/Google/FCM/Play puede quedar bloqueado
        for (infra in WhitelistCatalog.INFRASTRUCTURE) {
            assertNull(
                "El dominio de infraestructura $infra no puede quedar bloqueado",
                PerAppInternetBlockPolicy.matchedPackageForDomain(infra, allSupported)
            )
            val normInfra = PerAppInternetBlockPolicy.normalizeDomain(infra)
            for (blocked in allDomains) {
                assertFalse(
                    "El bloqueo '$blocked' no puede cubrir ni igualar al dominio de infraestructura '$normInfra'",
                    normInfra == blocked || normInfra.endsWith(".$blocked")
                )
            }
        }

        // fbcdn.net lo usa WhatsApp en WhitelistCatalog; no se puede bloquear nunca
        val mustNeverBlock = listOf(
            "fbcdn.net",
            "scontent.xx.fbcdn.net",
            "whatsapp.com",
            "whatsapp.net",
            "mercadopago.com",
            "mercadolibre.com.ar",
            "waze.com",
            "googleapis.com",
            "gstatic.com",
            "firebaseio.com",
            "mtalk.google.com",
            "play.google.com",
            "locksuite-nueva.firebaseapp.com"
        )
        for (safeDomain in mustNeverBlock) {
            assertNull(
                "Dominio esencial/kosher bloqueado por error: $safeDomain",
                PerAppInternetBlockPolicy.matchedPackageForDomain(safeDomain, allSupported)
            )
        }
    }
}
