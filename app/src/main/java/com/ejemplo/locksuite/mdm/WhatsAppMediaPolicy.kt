package com.ejemplo.locksuite.mdm

import android.os.Environment
import java.io.File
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
 *    - Limpieza de carpetas (`WhatsAppMediaCleaner`): borra videos y GIFs que llegan a
 *      `WhatsApp Video` y `WhatsApp Animated Gifs` (incluidas `Sent` y `Private`).
 *    - Capa 3 (Accesibilidad): rebota el visor/reproductor de video y el selector de GIFs
 *      dentro de WhatsApp, sin tocar fotos estáticas, PDFs, notas de voz ni chats normales.
 *
 * 3. **Opcional externo (`whatsappExternalVideoBlocked`)**: habilita `VideoViewStubActivity`
 *    para interceptar `ACTION_VIEW` de tipos MIME de video.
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

    const val PREF_EXTERNAL_VIDEO = "whatsapp_block_video_intents"
    const val FIELD_EXTERNAL_VIDEO = "whatsappExternalVideoBlocked"
    const val CMD_BLOCK_EXTERNAL_VIDEO = "BLOCK_WHATSAPP_EXTERNAL_VIDEO"
    const val CMD_UNBLOCK_EXTERNAL_VIDEO = "UNBLOCK_WHATSAPP_EXTERNAL_VIDEO"
    const val DEFAULT_EXTERNAL_VIDEO = false

    private val WHATSAPP_PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")
    val VIDEO_GIF_EXTENSIONS = setOf("mp4", "3gp", "mkv", "mov", "avi", "webm", "gif")

    fun isVideoOrGifFileName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase(Locale.ROOT) in VIDEO_GIF_EXTENSIONS

    fun mediaFolders(): List<File> {
        val ext = try { Environment.getExternalStorageDirectory() } catch (_: Throwable) { null } ?: return emptyList()
        val roots = ArrayList<File>(8)
        for (pkg in WHATSAPP_PACKAGES) {
            val label = if (pkg == "com.whatsapp.w4b") "WhatsApp Business" else "WhatsApp"
            val videoLabel = if (pkg == "com.whatsapp.w4b") "WhatsApp Business Video" else "WhatsApp Video"
            val gifLabel = if (pkg == "com.whatsapp.w4b") "WhatsApp Business Animated Gifs" else "WhatsApp Animated Gifs"

            val modernBase = File(ext, "Android/media/$pkg/$label/Media")
            roots.add(File(modernBase, videoLabel))
            roots.add(File(modernBase, gifLabel))

            val legacyBase = File(ext, "$label/Media")
            roots.add(File(legacyBase, videoLabel))
            roots.add(File(legacyBase, gifLabel))
        }
        val out = LinkedHashSet<File>()
        for (dir in roots) {
            if (dir.isDirectory) {
                out.add(dir)
                val sent = File(dir, "Sent")
                if (sent.isDirectory) out.add(sent)
                val priv = File(dir, "Private")
                if (priv.isDirectory) out.add(priv)
            }
        }
        return out.toList()
    }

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
