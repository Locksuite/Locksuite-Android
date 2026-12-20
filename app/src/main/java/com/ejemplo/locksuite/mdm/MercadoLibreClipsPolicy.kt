package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Política pura para bloquear Clips y Mercado Play dentro de Mercado Libre
 * (`com.mercadolibre`) y en Chrome / DNS (B.163-C).
 *
 * Mismo patrón seguro que `MercadoPagoOffersPolicy`:
 * - Nunca bloquea `mlstatic.com` (fotos de productos) ni `www.mercadolibre.*` /
 *   `mobile.mercadolibre.*` / `api.mercadolibre.*` (autenticación/captcha, B.71/B.72).
 * - Nunca bloquea ficha de producto (`vip`), buscador editable, carrito ni checkout.
 */
object MercadoLibreClipsPolicy {

    const val PKG_MERCADOLIBRE = "com.mercadolibre"

    const val PREF_KEY = "mercadolibre_clips_blocked"
    const val FIELD_NAME = "mercadoLibreClipsBlocked"
    const val CMD_ENABLE = "BLOCK_MERCADOLIBRE_CLIPS"
    const val CMD_DISABLE = "UNBLOCK_MERCADOLIBRE_CLIPS"
    const val DEFAULT_ENABLED = true

    const val MAX_CARACTERES_TITULO = 48

    val BLOCKED_PLAY_DOMAINS: List<String> = listOf(
        "play.mercadolibre.com",
        "play.mercadolibre.com.ar",
        "play.mercadolibre.com.mx",
        "play.mercadolivre.com.br",
        "play.mercadolibre.cl",
        "play.mercadolibre.com.co",
        "play.mercadolibre.com.uy",
        "play.mercadolibre.com.pe"
    )

    val CHROME_BLOCKLIST_PATTERNS: List<String> = listOf(
        "mercadolibre.com.ar/clips*",
        "mercadolibre.com.ar/mercado-play*",
        "play.mercadolibre.com.ar",
        "mercadolibre.com/clips*",
        "mercadolibre.com/mercado-play*",
        "play.mercadolibre.com",
        "mercadolibre.com.mx/clips*",
        "mercadolibre.com.mx/mercado-play*",
        "play.mercadolibre.com.mx",
        "mercadolivre.com.br/clips*",
        "mercadolivre.com.br/mercado-play*",
        "play.mercadolivre.com.br",
        "mercadolibre.cl/clips*",
        "mercadolibre.com.co/clips*",
        "mercadolibre.com.uy/clips*"
    )

    private val SAFE_ACTIVITY_TOKENS: List<String> = listOf(
        ".vip", "vipactivity", "itemdetail",
        "checkout", "cart", "carrito",
        "orders", "purchases", "compras",
        "shipping", "questions", "messages",
        "login", "auth", "signin", "captcha",
        "search"
    )

    private val BLOCKED_ACTIVITY_TOKENS: List<String> = listOf(
        "clips",
        "short_video",
        "video_feed",
        "mercadoplay",
        "mplay",
        "play_player",
        "reels"
    )

    private val BLOCKED_VIEW_ID_TOKENS: List<String> = listOf(
        "clips_",
        "clip_player",
        "mplay_",
        "mercado_play",
        "short_video_player",
        "video_clips_feed",
        "clips_viewer"
    )

    private val STRONG_PHRASES: List<String> = listOf(
        "mercado play",
        "ver en mercado play",
        "clips de mercado libre",
        "explorar clips"
    )

    private val BLOCKED_NAV_TAB_LABELS: Set<String> = setOf(
        "clips",
        "mercado play"
    )

    enum class Veredicto { CLIPS_O_PLAY, PERMITIR }

    data class TabCandidate(
        val label: String,
        val isSelected: Boolean,
        val inNavChrome: Boolean
    )

    data class Retrato(
        val activityClass: String? = null,
        val idsDeVista: List<String> = emptyList(),
        val textosCortos: List<String> = emptyList(),
        val tabs: List<TabCandidate> = emptyList(),
        val hayCampoEditable: Boolean = false
    )

    fun isBlockedPlayDomain(domain: String?): Boolean {
        if (domain.isNullOrBlank()) return false
        val norm = domain.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (!norm.contains("mercadolibre") && !norm.contains("mercadolivre")) return false
        return BLOCKED_PLAY_DOMAINS.any { norm == it || norm.endsWith(".$it") }
    }

    private fun isSafeActivity(cls: String): Boolean =
        cls.isNotEmpty() && SAFE_ACTIVITY_TOKENS.any { cls.contains(it) }

    private fun blockedActivityToken(cls: String): String? =
        if (cls.isEmpty()) null else BLOCKED_ACTIVITY_TOKENS.firstOrNull { cls.contains(it) }

    private fun blockedViewIdToken(ids: List<String>): String? {
        for (raw in ids) {
            val id = raw.lowercase(Locale.ROOT)
            for (tok in BLOCKED_VIEW_ID_TOKENS) {
                if (id.contains(tok)) return tok
            }
        }
        return null
    }

    private fun blockedSelectedTab(tabs: List<TabCandidate>): String? {
        for (tab in tabs) {
            if (!tab.isSelected || !tab.inNavChrome) continue
            val norm = MercadoPagoOffersPolicy.plegarAcentos(tab.label).trim()
            if (norm in BLOCKED_NAV_TAB_LABELS) return norm
        }
        return null
    }

    private fun matchedStrongPhrase(textos: List<String>): String? {
        for (raw in textos) {
            val t = MercadoPagoOffersPolicy.plegarAcentos(raw).trim()
            if (t.isEmpty() || t.length > MAX_CARACTERES_TITULO) continue
            for (phrase in STRONG_PHRASES) {
                if (t.contains(phrase)) return phrase
            }
        }
        return null
    }

    fun evaluar(retrato: Retrato): Veredicto {
        val cls = retrato.activityClass?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val safeAct = isSafeActivity(cls)

        if (!safeAct && blockedActivityToken(cls) != null) {
            return Veredicto.CLIPS_O_PLAY
        }
        if (blockedViewIdToken(retrato.idsDeVista) != null) {
            return Veredicto.CLIPS_O_PLAY
        }
        if (blockedSelectedTab(retrato.tabs) != null) {
            return Veredicto.CLIPS_O_PLAY
        }
        if (retrato.hayCampoEditable || safeAct) {
            return Veredicto.PERMITIR
        }
        if (matchedStrongPhrase(retrato.textosCortos) != null) {
            return Veredicto.CLIPS_O_PLAY
        }
        return Veredicto.PERMITIR
    }

    fun motivo(retrato: Retrato): String {
        val cls = retrato.activityClass?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val safeAct = isSafeActivity(cls)
        if (!safeAct) {
            blockedActivityToken(cls)?.let { return "activity «$it»" }
        }
        blockedViewIdToken(retrato.idsDeVista)?.let { return "id de vista «$it»" }
        blockedSelectedTab(retrato.tabs)?.let { return "pestaña «$it»" }
        if (retrato.hayCampoEditable) return "permitida: campo editable"
        if (safeAct) return "permitida: pantalla segura"
        matchedStrongPhrase(retrato.textosCortos)?.let { return "frase «$it»" }
        return "permitida: sin señales de Clips/Mercado Play"
    }
}
