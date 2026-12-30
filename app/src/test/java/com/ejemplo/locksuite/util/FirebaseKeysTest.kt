package com.ejemplo.locksuite.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 30/12/2026 (B.173): una sola clave inválida hace que la base rechace la escritura entera. */
class FirebaseKeysTest {

    private val prohibido = Regex("[\\[\\].#$/\\u0000-\\u001F\\u007F]")

    @Test
    fun losNombresNormalesQuedanIgualQueAntes() {
        for (n in listOf("com.whatsapp", "play-lh.googleusercontent.com", "_dmarc.ejemplo.com", "xn--espaa-rta.com")) {
            assertEquals(n.replace(".", "_"), firebaseKey(n))
        }
    }

    @Test
    fun ningunNombreProduceUnaClaveInvalida() {
        for (raro in listOf("", ".", "a/b.com", "a#b\$c[d]e", "a\u0000b\u001f\u007fc.com", "/", "...")) {
            val clave = firebaseKey(raro)
            assertTrue("«$raro» dio una clave vacía", clave.isNotEmpty())
            assertFalse("«$raro» → «$clave»", prohibido.containsMatchIn(clave))
        }
    }
}
