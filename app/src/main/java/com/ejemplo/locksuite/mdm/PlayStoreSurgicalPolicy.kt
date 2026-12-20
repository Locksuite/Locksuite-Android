package com.ejemplo.locksuite.mdm

import java.text.Normalizer
import java.util.Locale

/**
 * Pure policy for the "Surgical Window" around Google Play Store installs/updates.
 * Computes curtain bounds, detects non-app/escape screens, confirmation dialogs,
 * promo sheets, and Google sign-in/re-auth flows. Zero Android dependencies.
 */
object PlayStoreSurgicalPolicy {

    enum class Phase {
        IDLE,
        LAUNCHING,
        LISTING,
        PASS_THROUGH_AUTH,
        HANDED_OFF,
        ERROR_FALLBACK
    }

    enum class ScreenDecision {
        /** Inside expected app listing or confirmation dialog: apply tight curtains around action slot. */
        CURTAIN_TARGET,
        /** Google account sign-in / verification / consent screen: lift curtains to allow user sign-in. */
        PASS_THROUGH_AUTH,
        /** Promo/upsell sheet detected inside Play Store: keep curtains safe and try dismiss/relaunch. */
        PROMO_DISMISSABLE,
        /** Disallowed Play Store section (Home, Books, Games, Search, Settings, Similar apps): redirect back. */
        ESCAPE_REDIRECT,
        /** Still loading or indeterminate state: keep generous safe curtains / loading or fallback bar. */
        WAIT_OR_FALLBACK
    }

    data class CurtainRect(
        val topCurtainBottomPx: Int,
        val bottomCurtainTopPx: Int,
        val fallbackBarMode: Boolean
    ) {
        val slotHeightPx: Int get() = (bottomCurtainTopPx - topCurtainBottomPx).coerceAtLeast(0)
    }

    data class ScreenSignals(
        val packageName: String,
        val allTexts: List<String>,
        val hasTargetActionButton: Boolean,
        val hasProgressOrCancel: Boolean,
        val targetAppLabel: String? = null,
        val topTitleText: String? = null,
        val isDialogWindow: Boolean = false
    )

    private val GMS_AUTH_KEYWORDS = listOf(
        "iniciar sesion", "sign in", "acceder",
        "verifica que eres tu", "verify it's you", "verify your identity",
        "ingresa tu contrasena", "enter your password", "contrasena", "password",
        "olvidaste tu contrasena", "forgot password",
        "cuenta de google", "google account",
        "agrega tu cuenta", "add your account", "agregar cuenta", "add account",
        "elige una cuenta", "choose an account",
        "aceptar condiciones", "condiciones del servicio", "terms of service", "i agree", "acepto",
        "verificacion en dos pasos", "2-step verification",
        "permiso de tus padres", "ask your parent", "supervisor",
        "היכנס", "התחבר", "כניסה", "אימות", "אשר את זהותך", "הזן את הסיסמה",
        "סיסמה", "חשבון google", "הוסף חשבון", "בחר חשבון", "תנאי שימוש", "אני מסכים"
    )

    private val VENDING_AUTH_PHRASES = listOf(
        "iniciar sesion", "sign in",
        "agrega tu cuenta", "add your account", "agregar cuenta", "add account",
        "verifica que eres tu", "verify it's you",
        "elige una cuenta", "choose an account",
        "completar la configuracion de la cuenta", "complete account setup",
        "היכנס", "התחבר", "הוסף חשבון"
    )

    private val DIALOG_EXACT_WORDS = listOf(
        "now", "ahora", "ok", "aceptar", "accept",
        "continuar", "continue", "confirmar", "confirm",
        "entendido", "got it", "reintentar", "retry",
        "אישור", "המשך", "עכשיו"
    )

    private val DIALOG_PHRASES = listOf(
        "descargar por wi-fi", "download over wi-fi",
        "wait for wi-fi", "esperar a tener wi-fi",
        "descargar ahora", "download now", "solo por wi-fi",
        "volver a intentar", "try again",
        "liberar espacio", "free up space",
        "complete account setup", "completar la configuracion"
    )

    private val PROMO_KEYWORDS = listOf(
        "play pass", "play points", "probar gratis", "try it free", "try free",
        "no, gracias", "no thanks", "ahora no", "not now", "quizas mas tarde", "maybe later",
        "omitir", "skip", "mas adelante",
        "לא תודה", "לא, תודה", "לא עכשיו", "דלג", "אולי אחר כך", "נסה בחינם"
    )

    private val ESCAPE_NAV_TABS = listOf(
        "juegos", "games", "ofertas", "offers", "libros", "books", "peliculas", "movies",
        "buscar", "search", "para ti", "for you", "listas de exitos", "top charts",
        "categorias", "categories", "novedades", "new releases",
        "משחקים", "אפליקציות", "ספרים", "הצעות", "חיפוש"
    )

    private val ESCAPE_SECTIONS = listOf(
        "buscar apps y juegos", "search apps & games", "buscar en google play", "search google play",
        "pagos y suscripciones", "payments & subscriptions",
        "administrar apps y dispositivo", "manage apps & device",
        "play protect", "presupuesto e historial", "budget & order history",
        "configuracion general", "notificaciones y ofertas", "notifications & offers",
        "biblioteca", "library", "lista de deseos", "wishlist"
    )

    private val LISTING_POSITIVE_MARKERS = listOf(
        "acerca de esta app", "about this app", "acerca de este juego", "about this game",
        "seguridad de los datos", "data safety", "calificaciones y opiniones", "ratings and reviews",
        "novedades", "what's new", "instalar", "install", "actualizar", "update",
        "desinstalar", "uninstall", "abrir", "open", "cancelar", "cancel",
        "pendiente", "pending", "descargando", "downloading", "instalando", "installing",
        "להתקין", "התקנה", "עדכון", "ביטול"
    )

    /**
     * Computes top and bottom opaque curtain bounds around a target UI slot (in pixels).
     * Never exposes the top toolbar (above safeMinTopPx) or bottom area (below safeMaxBottomPx)
     * unless displaying a full dialog inside safe bounds.
     */
    fun computeCurtains(
        screenHeightPx: Int,
        density: Float,
        targetTopPx: Int?,
        targetBottomPx: Int?,
        isDialogWindow: Boolean = false
    ): CurtainRect {
        val h = screenHeightPx.coerceAtLeast(320)
        val d = density.coerceAtLeast(1f)
        val safeStatusTop = (36f * d).toInt().coerceAtMost(h / 4)
        val safeToolbarTop = (86f * d).toInt().coerceAtMost(h / 3)
        val minBottomReserve = (52f * d).toInt().coerceAtMost(h / 4)
        val padTop = (10f * d).toInt()
        val padBottom = (12f * d).toInt()
        val minSlotHeight = (54f * d).toInt()

        if (targetTopPx == null || targetBottomPx == null || targetBottomPx <= targetTopPx) {
            // Fallback safe view: cover top bar & lower 58% while showing central retry/action region + bottom control card
            val fallbackTop = safeToolbarTop
            val fallbackBottom = (h * 0.62f).toInt().coerceAtLeast(fallbackTop + minSlotHeight)
            return CurtainRect(
                topCurtainBottomPx = fallbackTop,
                bottomCurtainTopPx = fallbackBottom.coerceAtMost(h - minBottomReserve),
                fallbackBarMode = true
            )
        }

        val floorTop = if (isDialogWindow) safeStatusTop else safeToolbarTop
        val ceilingBottom = if (isDialogWindow) (h - safeStatusTop) else (h - minBottomReserve)

        var topCurtainBottom = (targetTopPx - padTop).coerceAtLeast(floorTop)
        var bottomCurtainTop = (targetBottomPx + padBottom).coerceAtMost(ceilingBottom)

        if (bottomCurtainTop - topCurtainBottom < minSlotHeight) {
            val mid = ((targetTopPx + targetBottomPx) / 2).coerceIn(floorTop + minSlotHeight / 2, ceilingBottom - minSlotHeight / 2)
            topCurtainBottom = (mid - minSlotHeight / 2).coerceAtLeast(floorTop)
            bottomCurtainTop = (topCurtainBottom + minSlotHeight).coerceAtMost(ceilingBottom)
        }

        return CurtainRect(
            topCurtainBottomPx = topCurtainBottom,
            bottomCurtainTopPx = bottomCurtainTop,
            fallbackBarMode = false
        )
    }

    fun classifyScreen(signals: ScreenSignals): ScreenDecision {
        val pkg = signals.packageName
        val folded = signals.allTexts.map(::fold)
        val joined = folded.joinToString("\n")

        // 1. Auth / Google Account sign-in / Play account setup / TOS
        if (pkg == "com.google.android.gms" || pkg == "com.google.android.gsf.login") {
            if (GMS_AUTH_KEYWORDS.any { joined.contains(it) }) {
                return ScreenDecision.PASS_THROUGH_AUTH
            }
        } else if (pkg == "com.android.vending" &&
            !signals.hasTargetActionButton && !signals.hasProgressOrCancel
        ) {
            if (VENDING_AUTH_PHRASES.any { p -> folded.any { it.contains(p) } }) {
                return ScreenDecision.PASS_THROUGH_AUTH
            }
        }

        if (pkg != "com.android.vending") {
            return ScreenDecision.WAIT_OR_FALLBACK
        }

        // 2. Promo upsell sheet (no target install/update button, promo keywords present)
        val hasDialogConfirm = DIALOG_EXACT_WORDS.any { w -> folded.any { it == w } } ||
            DIALOG_PHRASES.any { p -> folded.any { it.contains(p) } }
        val hasPromo = PROMO_KEYWORDS.any { k -> folded.any { it.contains(k) } }
        if (hasPromo && !signals.hasTargetActionButton && !signals.hasProgressOrCancel && !hasDialogConfirm) {
            return ScreenDecision.PROMO_DISMISSABLE
        }

        // 3. Explicit confirmation / error dialog inside Play Store
        if (signals.isDialogWindow && hasDialogConfirm) {
            return ScreenDecision.CURTAIN_TARGET
        }

        // 4. Disallowed Play Store screens (search bar focused, settings, home feed, books/games tabs)
        val navTabHits = ESCAPE_NAV_TABS.count { tab -> folded.any { it == tab } }
        val escapeSectionHit = ESCAPE_SECTIONS.any { sec -> folded.any { it.contains(sec) } }
        val hasListingMarker = signals.hasTargetActionButton || signals.hasProgressOrCancel ||
            LISTING_POSITIVE_MARKERS.any { m -> folded.any { it.contains(m) } }

        if (!signals.isDialogWindow && escapeSectionHit &&
            !signals.hasTargetActionButton && !signals.hasProgressOrCancel
        ) {
            return ScreenDecision.ESCAPE_REDIRECT
        }
        if (!signals.isDialogWindow && navTabHits >= 2 &&
            !signals.hasTargetActionButton && !signals.hasProgressOrCancel
        ) {
            return ScreenDecision.ESCAPE_REDIRECT
        }
        if (!signals.isDialogWindow && !hasListingMarker && navTabHits >= 2) {
            return ScreenDecision.ESCAPE_REDIRECT
        }

        // 5. Title mismatch check (e.g. user somehow wandered to "Similar apps" or another app's listing)
        if (!signals.targetAppLabel.isNullOrBlank() && !signals.topTitleText.isNullOrBlank() &&
            !signals.isDialogWindow && !hasDialogConfirm
        ) {
            if (!titlesLikelyMatch(signals.targetAppLabel, signals.topTitleText)) {
                return ScreenDecision.ESCAPE_REDIRECT
            }
        }

        if (signals.hasTargetActionButton || signals.hasProgressOrCancel || hasDialogConfirm) {
            return ScreenDecision.CURTAIN_TARGET
        }

        return ScreenDecision.WAIT_OR_FALLBACK
    }

    fun isPromoDismissButton(text: String): Boolean {
        val f = fold(text)
        return f == "no, gracias" || f == "no thanks" || f == "ahora no" || f == "not now" ||
            f == "quizas mas tarde" || f == "maybe later" || f == "omitir" || f == "skip" ||
            f == "לא תודה" || f == "לא, תודה" || f == "לא עכשיו" || f == "דלג" || f == "אולי אחר כך"
    }

    private fun letterScriptsOf(text: String): Set<Character.UnicodeScript> {
        val out = HashSet<Character.UnicodeScript>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (!Character.isLetter(cp)) continue
            val sc = Character.UnicodeScript.of(cp)
            if (sc != Character.UnicodeScript.COMMON && sc != Character.UnicodeScript.INHERITED) {
                out.add(sc)
            }
        }
        return out
    }

    fun titlesLikelyMatch(expectedLabel: String, observedTitle: String): Boolean {
        val a = fold(expectedLabel)
        val b = fold(observedTitle)
        if (a.isEmpty() || b.isEmpty()) return true
        if (a == b || a.contains(b) || b.contains(a)) return true
        val scriptsA = letterScriptsOf(a)
        val scriptsB = letterScriptsOf(b)
        // Solo aceptar discrepancia de título cuando los sistemas de escritura son completamente disjuntos
        // (ej. etiqueta en latín vs título localizado en hebreo). Mismo alfabeto sigue rechazando otra app.
        if (scriptsA.isNotEmpty() && scriptsB.isNotEmpty() && scriptsA.intersect(scriptsB).isEmpty()) {
            return true
        }
        val wordsA = a.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 }.toSet()
        val wordsB = b.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 }.toSet()
        if (wordsA.isEmpty() || wordsB.isEmpty()) return true
        return wordsA.intersect(wordsB).isNotEmpty()
    }

    private fun fold(raw: String): String {
        val nfd = Normalizer.normalize(raw.lowercase(Locale.ROOT).trim(), Normalizer.Form.NFD)
        return nfd.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
    }
}
