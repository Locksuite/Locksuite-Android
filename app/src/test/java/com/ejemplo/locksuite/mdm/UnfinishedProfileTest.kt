package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnfinishedProfileTest {

    @Test
    fun `lo anotado se recupera igual`() {
        val master = UnfinishedProfile(masterId = EnrollmentProfiles.LEVEL_GRACE, withPostEnrollment = false)
        assertEquals(master, UnfinishedProfile.decode(master.encode()))
        // Un perfil importado puede traer renglones adentro.
        val imported = UnfinishedProfile(json = "{\n  \"data\": {}\n}", defaultWebViewBlocks = false, resumed = 1)
        assertEquals(imported, UnfinishedProfile.decode(imported.encode()))
    }

    @Test
    fun `no se retoma para siempre`() {
        var job: UnfinishedProfile? = UnfinishedProfile(masterId = EnrollmentProfiles.LEVEL_STRICT)
        var times = 0
        while (true) {
            job = job?.next() ?: break
            times++
        }
        assertEquals(UnfinishedProfile.MAX_RESUMES, times)
    }

    @Test
    fun `una nota rota o vacía no es un perfil`() {
        assertNull(UnfinishedProfile.decode(""))
        assertNull(UnfinishedProfile.decode("0\n\ntrue\ntrue\n"))
        assertNull(UnfinishedProfile.decode("x\nestricto\ntrue\ntrue\n"))
    }
}
