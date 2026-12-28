package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsAppGroupLinkPolicyTest {

    @Test
    fun blocksChatWhatsappComOnly() {
        assertTrue(WhatsAppGroupLinkPolicy.isBlockedDomain("chat.whatsapp.com"))
        assertTrue(WhatsAppGroupLinkPolicy.isBlockedDomain("CHAT.WHATSAPP.COM."))
        assertTrue(WhatsAppGroupLinkPolicy.isBlockedDomain("sub.chat.whatsapp.com"))
        assertFalse(WhatsAppGroupLinkPolicy.isBlockedDomain("whatsapp.com"))
        assertFalse(WhatsAppGroupLinkPolicy.isBlockedDomain("g.whatsapp.net"))
        assertFalse(WhatsAppGroupLinkPolicy.isBlockedDomain("mmg.whatsapp.net"))
        assertFalse(WhatsAppGroupLinkPolicy.isBlockedDomain("mychat.whatsapp.com"))
        assertFalse(WhatsAppGroupLinkPolicy.isBlockedDomain(""))
        assertFalse(WhatsAppGroupLinkPolicy.isBlockedDomain(null))
    }

    @Test
    fun videoOrGifExtensionCheck() {
        assertTrue(WhatsAppMediaPolicy.isVideoOrGifFileName("VID-20261227-WA0001.mp4"))
        assertTrue(WhatsAppMediaPolicy.isVideoOrGifFileName("clip.MKV"))
        assertTrue(WhatsAppMediaPolicy.isVideoOrGifFileName("funny.gif"))
        assertTrue(WhatsAppMediaPolicy.isVideoOrGifFileName("old.3gp"))
        assertFalse(WhatsAppMediaPolicy.isVideoOrGifFileName("IMG-20261227.jpg"))
        assertFalse(WhatsAppMediaPolicy.isVideoOrGifFileName("receipt.pdf"))
        assertFalse(WhatsAppMediaPolicy.isVideoOrGifFileName("PTT-001.opus"))
        assertFalse(WhatsAppMediaPolicy.isVideoOrGifFileName("noext"))
    }
}
