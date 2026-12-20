package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Política pura de Capa 3 para bloquear Asistente de Google, Gemini, Circle to Search,
 * Google Lens y Bixby (B.163-A).
 *
 * Complementa a `UserManager.DISALLOW_CONTENT_CAPTURE` (Android 10+) y
 * `no_assist_content` / `DISALLOW_ASSIST_CONTENT` (Android 15+) para evitar búsquedas
 * web por gesto o botón Home sin pasar por Chrome ni IAB Blocker.
 */
object AssistantBlockPolicy {

    const val PREF_KEY = "block_assistant_overlay"
    const val FIELD_NAME = "assistantBlocked"
    const val CMD_ENABLE = "BLOCK_ASSISTANT"
    const val CMD_DISABLE = "UNBLOCK_ASSISTANT"
    const val DEFAULT_ENABLED = true

    const val PKG_GOOGLE_SEARCH = "com.google.android.googlequicksearchbox"

    private val ALWAYS_BLOCKED_PACKAGES: Set<String> = setOf(
        "com.google.android.apps.bard",             // Gemini standalone
        "com.google.android.apps.googleassistant",  // Google Assistant standalone
        "com.samsung.android.bixby.agent",          // Bixby
        "com.samsung.android.visionintelligence"    // Bixby Vision
    )

    val CANDIDATE_PACKAGES: Set<String> = ALWAYS_BLOCKED_PACKAGES + PKG_GOOGLE_SEARCH

    // Exclusiones seguras dentro de googlequicksearchbox (nunca romper login ni permisos).
    private val SAFE_CLASS_TOKENS: List<String> = listOf(
        "account",
        "signin",
        "sign_in",
        "login",
        "permission",
        "oauth",
        "auth",
        "credential",
        "grantpermissions"
    )

    // Pantallas/overlays de búsqueda, Asistente, Circle to Search, Gemini y Lens.
    private val BLOCKED_GOOGLE_APP_TOKENS: List<String> = listOf(
        "omnient",          // Circle to Search
        "opa",              // Google Assistant overlay
        "robin",            // Gemini en app de Google
        "assistant",
        "bard",
        "lens",
        "voiceinteraction",
        "search.googleapp",
        "searchactivity",
        "velvet.ui.velvetactivity",
        "discover",
        "feed",
        "nowoverlay"
    )

    fun isCandidatePackage(pkg: String?): Boolean =
        pkg != null && pkg in CANDIDATE_PACKAGES

    fun shouldBlock(pkg: String?, activityClass: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        if (pkg in ALWAYS_BLOCKED_PACKAGES) return true
        if (pkg != PKG_GOOGLE_SEARCH) return false

        val cls = activityClass?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (cls.isEmpty()) return false

        // Ignorar clases de sistema o contenedores genéricos sin actividad real.
        if (cls.startsWith("android.widget.") ||
            cls.startsWith("android.view.") ||
            cls.startsWith("androidx.")
        ) {
            return false
        }

        // Exclusiones seguras primero.
        if (SAFE_CLASS_TOKENS.any { cls.contains(it) }) {
            return false
        }

        return BLOCKED_GOOGLE_APP_TOKENS.any { cls.contains(it) }
    }
}
