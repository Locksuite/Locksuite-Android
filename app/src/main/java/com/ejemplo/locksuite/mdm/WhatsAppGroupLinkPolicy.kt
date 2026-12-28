package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Política DNS para bloquear **enlaces de invitación a grupos de WhatsApp** (`chat.whatsapp.com`).
 * Mensajes, llamadas y demás funciones siguen funcionando con normalidad.
 */
object WhatsAppGroupLinkPolicy {

    const val PREF_KEY = "whatsapp_block_group_links"
    const val FIELD_NAME = "whatsappGroupLinksBlocked"
    const val CMD_BLOCK = "BLOCK_WHATSAPP_GROUP_LINKS"
    const val CMD_UNBLOCK = "UNBLOCK_WHATSAPP_GROUP_LINKS"
    const val DEFAULT_ENABLED = false

    val BLOCK_DOMAINS: List<String> = listOf(
        "chat.whatsapp.com"
    )

    fun isEffectivelyActive(
        switchEnabled: Boolean,
        lockSuiteSuspended: Boolean,
        isRomOffline: Boolean
    ): Boolean = switchEnabled && !lockSuiteSuspended && !isRomOffline

    fun isBlockedDomain(domain: String?): Boolean {
        if (domain.isNullOrBlank()) return false
        val norm = domain.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (norm.isEmpty()) return false
        return BLOCK_DOMAINS.any { norm == it || norm.endsWith(".$it") }
    }
}
