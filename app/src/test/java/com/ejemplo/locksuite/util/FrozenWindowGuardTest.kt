package com.ejemplo.locksuite.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FrozenWindowGuardTest {

    private val guard = FrozenWindowGuard()

    /** Una pregunta sin respuesta: 5 s de espera. Devuelve la hora en que terminó. */
    private fun miss(window: Int, askedAt: Long): Long {
        assertTrue(guard.mayAsk(window, askedAt))
        assertTrue(guard.onAnswer(window, askedAt, askedAt + 5_000L, answered = false))
        return askedAt + 5_000L
    }

    @Test
    fun `una app que contesta, aunque sea lento, no descansa nunca`() {
        for (took in longArrayOf(0L, 300L, 2_000L, 4_900L)) {
            assertFalse(guard.onAnswer(1, 1_000L, 1_000L + took, answered = true))
            assertTrue(guard.mayAsk(1, 1_000L + took))
        }
        assertNull(guard.nextLookAt())
        assertEquals(0L, guard.unanswered)
    }

    @Test
    fun `que no haya hijo no es una app colgada`() {
        assertFalse(guard.onAnswer(1, 1_000L, 1_002L, answered = false))
        assertTrue(guard.mayAsk(1, 1_003L))
        assertNull(guard.nextLookAt())
        assertEquals("la lectura está completa", 0L, guard.unanswered)
    }

    @Test
    fun `un recorrido con la app colgada cuesta una sola espera`() {
        var clock = 1_000L
        var waited = 0L
        repeat(40) {
            if (guard.mayAsk(7, clock)) {
                clock += 5_000L
                waited += 5_000L
                guard.onAnswer(7, clock - 5_000L, clock, answered = false)
            }
        }
        assertEquals(5_000L, waited)
        assertNotEquals("y se sabe que quedó incompleto", 0L, guard.unanswered)
    }

    @Test
    fun `la ventana y el plan B tampoco se encadenan`() {
        val end = miss(7, 1_000L)
        assertFalse(guard.mayAsk(8, end))
        assertFalse(guard.mayAsk(8, end + 200L))
        assertTrue("a las demás se les pregunta enseguida", guard.mayAsk(8, end + 250L))
        assertFalse(guard.mayAsk(7, end + 250L))
    }

    @Test
    fun `lo que se salteo por el respiro se mira apenas termina`() {
        val end = miss(7, 1_000L)
        assertEquals(end + 3_000L, guard.nextLookAt())
        guard.mayAsk(8, end + 10L)
        assertEquals(end + 250L, guard.nextLookAt())
    }

    @Test
    fun `mientras sigue colgada se le pregunta cada vez menos`() {
        var at = 1_000L
        val rests = ArrayList<Long>()
        repeat(6) {
            val end = miss(7, at)
            var next = end
            while (!guard.mayAsk(7, next)) next += 250L
            rests.add(next - end)
            at = next
        }
        assertEquals(listOf(3_000L, 6_000L, 12_000L, 24_000L, 24_000L, 24_000L), rests)
    }

    @Test
    fun `si avisa algo despues de la espera, revivio`() {
        val end = miss(7, 1_000L)
        guard.onEvent(7, end - 1L)
        assertFalse("ese aviso es de antes de colgarse", guard.mayAsk(7, end + 300L))
        guard.onEvent(8, end + 310L)
        assertFalse("ese aviso es de otra", guard.mayAsk(7, end + 320L))
        guard.onEvent(7, end + 330L)
        assertTrue(guard.mayAsk(7, end + 330L))
        assertFalse(guard.anyResting())
    }

    @Test
    fun `si contesta se olvida todo y la proxima vez empieza de nuevo`() {
        val end = miss(7, 1_000L)
        assertTrue(guard.mayAsk(7, end + 3_000L))
        assertFalse(guard.onAnswer(7, end + 3_000L, end + 3_010L, answered = true))
        assertFalse(guard.anyResting())
        val again = miss(7, end + 20_000L)
        assertFalse(guard.mayAsk(7, again + 2_999L))
        assertTrue(guard.mayAsk(7, again + 3_000L))
    }

    @Test
    fun `una ventana que se cerro no queda anotada para siempre`() {
        val end = miss(7, 1_000L)
        guard.onAnswer(9, end + 30_000L, end + 30_001L, answered = true)
        assertTrue(guard.anyResting())
        guard.onAnswer(9, end + 70_000L, end + 70_001L, answered = true)
        assertFalse(guard.anyResting())
    }

    @Test
    fun `con una app muerta para siempre no se insiste sin fin`() {
        var at = 1_000L
        var looks = 0
        miss(7, at)
        while (true) {
            at = guard.nextLookAt() ?: break
            looks++
            guard.startLook()
            miss(7, at)
        }
        assertEquals(4, looks)
        assertFalse("ni por insistencia de otra app", guard.mayAsk(7, at + 5_001L))
        assertNull(guard.nextLookAt())
    }

    /** Una pregunta hecha por afuera se salta el freno: vuelve a colgar a LockSuite con la app. */
    @Test
    fun `el servicio no le pregunta a nadie sin pasar por el freno`() {
        val main = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val direct = Regex("""\.(getChild|performAction|refresh|findAccessibilityNodeInfosBy\w+)\(|\b(node|current|n)\.parent\b|\b(window|w)\.root\b|= rootInActiveWindow""")
        val found = File(main, "com/ejemplo/locksuite/service/LockSuiteAccessibilityService.kt").readLines()
            .map { it.trim() }
            .filterNot { it.startsWith("*") || it.startsWith("//") }
            .filter { direct.containsMatchIn(it) }
        assertEquals(
            listOf(
                "ask(node.windowId, null) { node.getChild(i) }",
                "ask(node.windowId, null) { node.parent }",
                "ask(window.id, null) { window.root }",
                "val root = rootInActiveWindow",
                "ask(node.windowId, false) { node.performAction(action) }",
                "root.findAccessibilityNodeInfosByViewId(\"\$pkg:id/\${com.ejemplo.locksuite.mdm.WhatsAppPolicy.ID_TAB_CHATS_RAW}\")",
                "try { ask(node.windowId, false) { node.refresh() } } catch (_: Exception) {}"
            ),
            found
        )
        assertFalse(File(main, "com/ejemplo/locksuite/util/PlayButtonFinder.kt").readText().contains(".getChild("))
    }
}
