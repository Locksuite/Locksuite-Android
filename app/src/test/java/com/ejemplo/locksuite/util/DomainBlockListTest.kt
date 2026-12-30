package com.ejemplo.locksuite.util

import java.io.File
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainBlockListTest {

    private fun listOf(text: String, limit: Int = 1_000) =
        DomainBlockList.Builder(limit).apply { readFrom(text.byteInputStream()) }.build()

    @Test
    fun coincideElDominioYSusSubdominiosPeroNoLosParecidos() {
        val list = listOf("ads.com\n*.tracker.co.uk\r\n0.0.0.0 One.Example.org # nota\n||dos.net^")
        assertEquals(4, list.size)
        for (d in listOf("ads.com", "x.ads.com", "a.b.ads.com", "ADS.com.", "tracker.co.uk", "z.tracker.co.uk", "one.example.org", "dos.net")) {
            assertTrue(d, list.matches(d))
        }
        for (d in listOf("com", "misads.com", "ads.com.ar", "co.uk", "example.org", "two.example.org", "", ".", "ads")) {
            assertFalse(d, list.matches(d))
        }
    }

    @Test
    fun entiendeCadaLineaIgualQueLaReferencia() {
        val alphabet = "ab-.*|^/# 0Z\t!_ñ"
        val random = Random(5)
        val lines = buildList {
            add("0.0.0.0 localhost"); add("127.0.0.1 127.0.0.1"); add("0.0.0.0"); add("||*.example.com^\$third-party")
            add("*.0.0-02.net"); add("sub.xn--p1ai"); add("-a.com"); add("a-.com"); add("a..com"); add(".a.com"); add("a.com/ruta")
            repeat(60_000) { add(String(CharArray(1 + random.nextInt(12)) { alphabet[random.nextInt(alphabet.length)] })) }
        }
        for (line in lines) {
            val expected = AdBlocker.parseHostLine(line)
            val list = listOf(line)
            assertEquals("«$line» → $expected", if (expected == null) 0 else 1, list.size)
            if (expected != null) assertTrue("«$line» → $expected", list.matches(expected))
        }
    }

    @Test
    fun laListaDelApkCargaEnteraYEnPocaMemoria() {
        val file = File("src/main/assets/hagezi-light.txt").takeIf { it.exists() } ?: File("app/src/main/assets/hagezi-light.txt")
        val expected = file.readLines().mapNotNull(AdBlocker::parseHostLine).toSet()
        val list = file.inputStream().use { input -> DomainBlockList.Builder(320_000).apply { readFrom(input) }.build() }
        assertTrue(expected.size > 40_000)
        assertEquals(expected.size, list.size)
        assertTrue(expected.all(list::matches))
        for (d in listOf("whatsapp.net", "google.com", "bancogalicia.com.ar", "mercadopago.com", "locksuite.download")) {
            assertFalse(d, list.matches(d))
        }
    }

    @Test
    fun losRepetidosNoOcupanLugarYElTopeSeRespeta() {
        val repeated = buildString { repeat(50) { append("uno.com\ndos.com\n") } }
        assertEquals(2, listOf(repeated, limit = 10).size)
        assertEquals(10, listOf((1..100).joinToString("\n") { "d$it.com" }, limit = 10).size)
    }

    @Test
    fun unaLineaEnormeSeDescartaSinRomperLasDemas() {
        val list = listOf("uno.com\n" + "a".repeat(100_000) + ".com\ndos.com")
        assertEquals(2, list.size)
        assertTrue(list.matches("dos.com"))
    }
}
