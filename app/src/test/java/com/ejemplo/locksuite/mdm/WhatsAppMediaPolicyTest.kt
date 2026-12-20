package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsAppMediaPolicyTest {

    @Test
    fun `estricto bloquea mmg y media cdn pero deja texto y llamadas`() {
        assertTrue(WhatsAppMediaPolicy.isStrictBlockedDomain("mmg.whatsapp.net"))
        assertTrue(WhatsAppMediaPolicy.isStrictBlockedDomain("mmg-fna.whatsapp.net"))
        assertTrue(WhatsAppMediaPolicy.isStrictBlockedDomain("sub.mmg.whatsapp.net"))
        assertTrue(WhatsAppMediaPolicy.isStrictBlockedDomain("media-eze1-1.cdn.whatsapp.net"))
        assertTrue(WhatsAppMediaPolicy.isStrictBlockedDomain("media.fsst1-1.fna.whatsapp.net"))

        assertFalse(WhatsAppMediaPolicy.isStrictBlockedDomain("g.whatsapp.net"))
        assertFalse(WhatsAppMediaPolicy.isStrictBlockedDomain("e1.whatsapp.net"))
        assertFalse(WhatsAppMediaPolicy.isStrictBlockedDomain("static.whatsapp.net"))
        assertFalse(WhatsAppMediaPolicy.isStrictBlockedDomain("whatsapp.net"))
        assertFalse(WhatsAppMediaPolicy.isStrictBlockedDomain("web.whatsapp.com"))
    }

    @Test
    fun `equilibrado bloquea dominios GIF externos y visor de video o GIF`() {
        assertTrue(WhatsAppMediaPolicy.isBalancedBlockedGifDomain("tenor.com"))
        assertTrue(WhatsAppMediaPolicy.isBalancedBlockedGifDomain("tenor.googleapis.com"))
        assertTrue(WhatsAppMediaPolicy.isBalancedBlockedGifDomain("media.giphy.com"))
        assertFalse(WhatsAppMediaPolicy.isBalancedBlockedGifDomain("mmg.whatsapp.net"))

        assertTrue(
            WhatsAppMediaPolicy.isBlockedVideoOrGifScreen(
                "com.whatsapp.mediaview.MediaViewActivity",
                setOf("com.whatsapp:id/video_player", "com.whatsapp:id/exo_play")
            )
        )
        assertTrue(
            WhatsAppMediaPolicy.isBlockedVideoOrGifScreen(
                "com.whatsapp.gifsearch.GifSearchActivity",
                emptySet()
            )
        )
        assertTrue(
            WhatsAppMediaPolicy.isBlockedVideoOrGifScreen(
                "com.whatsapp.Conversation",
                setOf("com.whatsapp:id/gif_trending_grid")
            )
        )
    }

    @Test
    fun `equilibrado permite fotos estaticas PDFs y chats normales`() {
        assertFalse(
            WhatsAppMediaPolicy.isBlockedVideoOrGifScreen(
                "com.whatsapp.mediaview.MediaViewActivity",
                setOf("com.whatsapp:id/photo_view", "com.whatsapp:id/toolbar")
            )
        )
        assertFalse(
            WhatsAppMediaPolicy.isBlockedVideoOrGifScreen(
                "com.whatsapp.Conversation",
                setOf("com.whatsapp:id/entry", "com.whatsapp:id/voice_note_player")
            )
        )
        assertFalse(
            WhatsAppMediaPolicy.isBlockedVideoOrGifScreen(
                "com.whatsapp.documentpicker.DocumentPickerActivity",
                setOf("com.whatsapp:id/list")
            )
        )
    }
}
