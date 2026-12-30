package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 30/12/2026 (B.173): «Bloquear Todo el Internet» tiene que cortar todo... menos la orden de devolverlo. */
class InternetCutPolicyTest {

    @Test
    fun elCelularSigueRecibiendoLaOrdenDeDevolverInternet() {
        for (d in WhitelistCatalog.INFRASTRUCTURE.filter { "mtalk" in it }) {
            assertTrue(d, InternetCutPolicy.isRescueDomain(d))
        }
        assertTrue(InternetCutPolicy.isRescueDomain("MTALK.google.com."))
        assertTrue(InternetCutPolicy.isRescueDomain("time.android.com"))
        assertTrue(InternetCutPolicy.isRescueDomain("2.android.pool.ntp.org"))
        assertTrue(InternetCutPolicy.isRescueDomain("epdg.epc.mnc007.mcc722.pub.3gppnetwork.org"))
    }

    @Test
    fun todoLoDemasSeCorta() {
        for (d in listOf(
            "www.google.com", "google.com", "accounts.google.com", "play.google.com", "www.googleapis.com",
            "fonts.gstatic.com", "g.whatsapp.net", "whatsapp.com", "youtube.com", "clients3.google.com",
            "evilmtalk.google.com", "mtalk.google.com.ejemplo.com", "3gppnetwork.org.ejemplo.com", "", null
        )) {
            assertFalse("$d", InternetCutPolicy.isRescueDomain(d))
        }
    }
}
