package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Política pura para controlar multimedia de WhatsApp (`com.whatsapp` y `com.whatsapp.w4b`)
 * en dos modos independientes (B.163-B):
 *
 * 1. **Estricto (DNS)**: bloquea `mmg.whatsapp.net` y hosts `media*.cdn.whatsapp.net`.
 *    Corta TODO archivo multimedia (fotos, videos, GIFs, stickers, audios, PDFs) con
 *    0 % de impacto en batería y sin depender del idioma ni versión de WhatsApp.
 *    Deja intactos mensajes de texto y llamadas (`g.whatsapp.net`, `e*.whatsapp.net`, etc.).
 *
 * 2. **Equilibrado (PDFs, fotos y audios SÍ / videos y GIFs NO)**:
 *    - DNS: bloquea `tenor.com`, `tenor.googleapis.com` y `giphy.com`.
 *    - Capa 3 (Accesibilidad): rebota el visor/reproductor de video y el selector de GIFs
 *      dentro de WhatsApp, sin tocar fotos estáticas, PDFs, notas de voz ni chats normales.
 */
object WhatsAppMediaPolicy {

    const val PREF_STRICT = "whatsapp_media_strict_blocked"
    const val FIELD_STRICT = "whatsappMediaStrictBlocked"
    const val CMD_BLOCK_STRICT = "BLOCK_WHATSAPP_MEDIA_STRICT"
    const val CMD_UNBLOCK_STRICT = "UNBLOCK_WHATSAPP_MEDIA_STRICT"
    const val DEFAULT_STRICT = false

    const val PREF_BALANCED = "whatsapp_media_balanced_blocked"
    const val FIELD_BALANCED = "whatsappMediaBalancedBlocked"
    const val CMD_BLOCK_BALANCED = "BLOCK_WHATSAPP_MEDIA_BALANCED"
    const val CMD_UNBLOCK_BALANCED = "UNBLOCK_WHATSAPP_MEDIA_BALANCED"
    const val DEFAULT_BALANCED = false

    private val MEDIA_HOST_REGEX =
        Regex("^media[a-z0-9-]*\\.(?:[a-z0-9-]+\\.)*whatsapp\\.net$")

    private val BALANCED_GIF_DOMAINS: List<String> = listOf(
        "tenor.com",
        "tenor.googleapis.com",
        "giphy.com"
    )

    private val BLOCKED_ACTIVITY_TOKENS: List<String> = listOf(
        "videoplayer",
        "gifsearch",
        "gifpicker",
        "mediacomposer.videocomposer"
    )

    private val VIDEO_OR_GIF_VIEW_IDS: Set<String> = setOf(
        "video_player",
        "video_view",
        "exo_content_frame",
        "exo_play",
        "exo_pause",
        "exo_progress",
        "playback_seek_bar",
        "mediaview_video",
        "video_playback_controls",
        "video_play_btn",
        "play_btn_overlay",
        "gif_view",
        "gif_container"
    )

    private val GIF_PICKER_VIEW_IDS: Set<String> = setOf(
        "gif_trending_grid",
        "gif_picker_grid",
        "gif_search_container",
        "gif_tab_selected"
    )

    fun isStrictBlockedDomain(domain: String?): Boolean {
        if (domain.isNullOrBlank()) return false
        val norm = domain.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (norm.isEmpty() || !norm.endsWith("whatsapp.net")) return false
        if (norm == "mmg.whatsapp.net" || norm.endsWith(".mmg.whatsapp.net")) return true
        if (norm == "mmg-fna.whatsapp.net" || norm.endsWith(".mmg-fna.whatsapp.net")) return true
        return MEDIA_HOST_REGEX.matches(norm)
    }

    fun isBalancedBlockedGifDomain(domain: String?): Boolean {
        if (domain.isNullOrBlank()) return false
        val norm = domain.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (norm.isEmpty()) return false
        return BALANCED_GIF_DOMAINS.any { norm == it || norm.endsWith(".$it") }
    }

    fun isBlockedVideoOrGifScreen(activityClass: String?, viewIds: Set<String>): Boolean {
        val cls = activityClass?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (cls.isNotEmpty() && BLOCKED_ACTIVITY_TOKENS.any { cls.contains(it) }) {
            return true
        }

        val normalizedIds = viewIds.asSequence()
            .map { WhatsAppPolicy.normalizeViewId(it) }
            .filter { it.isNotEmpty() }
            .toSet()

        if (normalizedIds.any { it in GIF_PICKER_VIEW_IDS }) {
            return true
        }

        val isMediaViewActivity = cls.contains("mediaview")
        if (isMediaViewActivity && normalizedIds.any { it in VIDEO_OR_GIF_VIEW_IDS }) {
            return true
        }

        // Fallback cuando Android no reportó el nombre de la Activity del visor pero sí sus IDs de video.
        val hasDirectVideoPlayer = ("video_player" in normalizedIds || "mediaview_video" in normalizedIds) &&
            ("exo_progress" in normalizedIds || "playback_seek_bar" in normalizedIds || "video_playback_controls" in normalizedIds)
        return hasDirectVideoPlayer
    }
}
