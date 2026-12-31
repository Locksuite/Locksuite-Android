package com.ejemplo.locksuite.util

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/** Cómo pedirle un hijo a un nodo: el servicio pasa el suyo, que no se cuelga con la app (FrozenWindowGuard). */
typealias ChildOf = (AccessibilityNodeInfo, Int) -> AccessibilityNodeInfo?

/**
 * Encuentra, en la ficha de una app de Google Play, los botones que le interesan
 * al flujo de actualización — sin depender de que el equipo esté en español — y
 * además DIAGNOSTICA las pantallas donde Play Store no va a poder actualizar nada
 * (sin espacio, sin cuenta, app incompatible, ficha inexistente, error de red).
 *
 * Por qué existe (16/8/2026)
 * ─────────────────────────
 * La versión anterior buscaba el botón comparando el texto contra una lista de
 * palabras. Pasó por los dos extremos y los dos fallaron:
 *
 *   • Con `contains` sobre palabras cortísimas ("ok", "yes", "open", "install")
 *     matcheaba decenas de nodos que no eran botones, y como "installing" contiene
 *     "install", mientras descargaba volvía a apretar sobre la fila de progreso —
 *     que es justo donde Play Store pone el botón de cancelar la descarga.
 *   • Con igualdad exacta dejaba de encontrar el botón real, porque Play Store lo
 *     expone como "Actualizar Waze" en el contentDescription, o como "עדכון" y no
 *     "עדכן", o directamente en un idioma que no está en la lista.
 *
 * La salida de acá NO es "el botón": es una lista de CANDIDATOS ordenada por
 * confianza. Quien llama aprieta el primero, espera, y si no pasó nada (no apareció
 * una sesión de instalación ni cambió el versionCode) prueba el siguiente. Esa
 * verificación es lo que hace que funcione en un idioma que nadie previó.
 *
 * Para que probar candidatos sea seguro, el flujo llama antes a
 * `dpm.setUninstallBlocked(target, true)`: aunque se apretara "Desinstalar" en un
 * idioma desconocido, Android lo rechaza. Sin esa red, este enfoque no va.
 *
 * Tres formas de reconocer un candidato, de más a menos confiable:
 *   1. ID de vista de Play Store — independiente del idioma, pero las versiones
 *      nuevas basadas en Compose ya casi no exponen IDs.
 *   2. Palabra completa contra la tabla multiidioma de abajo.
 *   3. Posición — en TODAS las variantes de la ficha, el botón primario es el que
 *      está más a la derecha de la fila de botones, debajo del encabezado.
 *
 * ── CORRECCIÓN DEL 3/9/2026 (equipo CAT S22 Flip, Android 11) ──
 *
 * La franja de botones estaba expresada en FRACCIÓN de la pantalla (10 % a 62 %).
 * Eso asume una pantalla de teléfono normal (~800 dp de alto). En un CAT S22 Flip
 * —480×640 px, 2,8", ~286 ppi, o sea entre 320 y 366 dp de alto— la fila de
 * botones de Play Store cae alrededor del **70-80 %**, porque el encabezado de la
 * ficha (barra de búsqueda + ícono + título + fila de métricas) mide lo mismo en
 * dp en cualquier equipo: unos 250 dp. O sea que en ese equipo el corte del 62 %
 * descartaba justo al botón bueno, y de paso dejaba **vacías las etiquetas de
 * diagnóstico** que el panel muestra — el único dato con el que se podía haber
 * diagnosticado el equipo a distancia.
 *
 * El arreglo es dejar de medir en fracciones y medir en **dp desde arriba**, que es
 * la unidad en la que el encabezado es constante. De paso queda MÁS estricto que
 * antes en un teléfono normal (340 dp de 800 dp son 42 %, contra el 62 % viejo),
 * así que también achica el riesgo del bug 4 de B.9 (agarrar el "Instalar" de un
 * carrusel de "apps similares" que está más abajo).
 *
 * El documento de diseño del 16/8 (§1.3) ya había anticipado esto: la franja tenía
 * que ser criterio de ORDEN y no un corte duro. Quedó implementado como corte duro.
 * Ahora es las dos cosas: hay una franja preferida (más puntaje) y una franja
 * tolerada (menos puntaje), y el corte duro quedó solo en los bordes.
 */
object PlayButtonFinder {

    // Topes de seguridad del recorrido, iguales a los del servicio.
    private const val MAX_DEPTH = 40
    private const val MAX_NODES = 2_500

    const val SCORE_VIEW_ID = 100
    const val SCORE_WORD = 80
    const val SCORE_POSITION = 40
    /** Candidato por posición fuera de la franja preferida pero dentro de la tolerada. */
    const val SCORE_POSITION_WIDE = 25

    /**
     * Alto del encabezado de la ficha de Play Store, en dp. Es constante entre
     * equipos: barra de estado + barra de búsqueda + bloque de ícono/título +
     * fila de métricas. La fila de botones arranca justo debajo.
     *
     * PREFERRED es donde está en la enorme mayoría de los casos; BAND es hasta
     * dónde se la sigue aceptando (con menos puntaje) antes de darla por perdida.
     */
    private const val PREFERRED_BOTTOM_DP = 320f
    private const val BAND_BOTTOM_DP = 480f

    /**
     * Borde superior mínimo en dp para descartar la barra de estado y la barra de herramientas (toolbar).
     * En Android, la barra de estado (~24dp) + toolbar (~56dp) ocupan ~80dp.
     * Ningún botón de instalación o actualización de una app está jamás en esta zona.
     * En esa franja solo viven la flecha Atrás (<-), la búsqueda y el menú.
     */
    private const val TOOLBAR_TOP_DP = 68f
    /** Nunca se considera botón lo que está pegado al borde de arriba (toolbar). */
    private const val BAND_TOP_FRACTION = 0.08f
    /** Ni lo que está pegado al borde de abajo (barra de navegación / gestos). */
    private const val BAND_BOTTOM_MAX_FRACTION = 0.95f

    /** Un botón real ocupa al menos esta fracción del ancho. Descarta íconos. */
    private const val MIN_BUTTON_WIDTH_FRACTION = 0.15f
    private const val MIN_POSITIONAL_HEIGHT_DP = 28f
    private const val MAX_POSITIONAL_HEIGHT_DP = 96f

    /** Decisión pura por ciclo de [LockSuiteAccessibilityService.scanAndAct]. */
    enum class AutoStep {
        CLICK_DEFINITE_ACTION,
        CLICK_DIALOG,
        DISMISS_OVERLAY,
        WAIT_RENDER,
        SCROLL,
        UP_TO_DATE,
        CLICK_POSITIONAL,
        RELAUNCH_WRONG_SCREEN,
        NOT_AVAILABLE,
        STALLED,
        WAIT
    }

    /**
     * Orden estricto de decisión sobre una pantalla escaneada de Google Play:
     *   1. Botón explícito de acción ("Actualizar" / "Instalar" / viewId).
     *   2. Diálogo de confirmación (datos móviles / permiso).
     *   3. Descarte de BottomSheets/avisos ("Cerrar hoja", "No gracias"), incluso si hay
     *      contenedores sin texto posicionales (B.139).
     *   4. Esperar a que termine de dibujar la ficha.
     *   5. Scroll en pantallas chicas (2,8") ANTES de probar clics posicionales ciegos.
     *   6. Detección de app ya al día ("Abrir" sin acción).
     *   7. Clic posicional solo tras agotar descartes y scrolls y esperar estabilidad.
     *   8. Relanzar ficha si se probó clics y Play se desvió a otra pantalla.
     *   9. Cierre por botón no disponible o estancamiento.
     */
    fun decideNextStep(
        hasDefiniteAction: Boolean,
        hasPositionalAction: Boolean,
        hasDialog: Boolean,
        hasDismissal: Boolean,
        hasOpen: Boolean,
        rendered: Boolean,
        hasScrollable: Boolean,
        sawProgress: Boolean,
        cooledDown: Boolean,
        candidatesTried: Int,
        maxCandidates: Int,
        dismissalsCount: Int,
        maxDismissals: Int,
        scrolls: Int,
        maxScrolls: Int,
        relaunches: Int,
        maxRelaunches: Int,
        waitedForCardMs: Long,
        renderedForMs: Long,
        sinceLastClickMs: Long,
        elapsedMs: Long,
        cardGiveupMs: Long,
        cardRenderMs: Long,
        upToDateGraceMs: Long,
        stallMs: Long
    ): AutoStep {
        if (hasDefiniteAction && cooledDown && candidatesTried < maxCandidates) {
            return AutoStep.CLICK_DEFINITE_ACTION
        }
        if (hasDialog && cooledDown && (candidatesTried > 0 || (!hasDefiniteAction && !hasOpen))) {
            return AutoStep.CLICK_DIALOG
        }
        if (!hasDefiniteAction && !hasDialog && hasDismissal && dismissalsCount < maxDismissals && cooledDown) {
            return AutoStep.DISMISS_OVERLAY
        }
        if (!rendered && waitedForCardMs < cardGiveupMs) {
            return AutoStep.WAIT_RENDER
        }
        if (candidatesTried == 0 && !hasDefiniteAction && !hasOpen && rendered && hasScrollable && scrolls < maxScrolls) {
            return AutoStep.SCROLL
        }
        if (!hasDefiniteAction && hasOpen && rendered && renderedForMs > upToDateGraceMs) {
            return AutoStep.UP_TO_DATE
        }
        if (hasPositionalAction &&
            !hasOpen &&
            cooledDown &&
            candidatesTried < maxCandidates &&
            rendered &&
            renderedForMs >= 2_500L &&
            (!hasScrollable || scrolls >= maxScrolls) &&
            (!hasDismissal || dismissalsCount >= maxDismissals)
        ) {
            return AutoStep.CLICK_POSITIONAL
        }
        if (candidatesTried >= 2 &&
            !hasDefiniteAction &&
            !hasOpen &&
            !sawProgress &&
            sinceLastClickMs >= 6_000L &&
            relaunches < maxRelaunches
        ) {
            return AutoStep.RELAUNCH_WRONG_SCREEN
        }
        if (candidatesTried == 0 &&
            !hasDefiniteAction &&
            !hasPositionalAction &&
            !hasOpen &&
            (renderedForMs > cardRenderMs || waitedForCardMs > cardGiveupMs)
        ) {
            return AutoStep.NOT_AVAILABLE
        }
        if (elapsedMs > stallMs) {
            return AutoStep.STALLED
        }
        return AutoStep.WAIT
    }

    /**
     * Un texto más largo que esto es prosa (la descripción de la app, las novedades
     * de la versión), no una etiqueta de botón ni un mensaje de error de la tienda.
     * Se usa para no dejar que la descripción de una app dispare un diagnóstico.
     */
    private const val MAX_LABEL_LEN = 40
    private const val MAX_NOTICE_LEN = 90

    private val ACTION_VIEW_IDS = setOf(
        "com.android.vending:id/buy_button",
        "com.android.vending:id/action_button",
        "com.android.vending:id/right_button",
        "com.android.vending:id/positive_button",
        "com.android.vending:id/download_button"
    )

    /**
     * Palabras de "actualizar / instalar". Van sin tildes porque se comparan
     * después de pasar por [fold], que además baja a minúsculas.
     */
    private val ACTION_WORDS = setOf(
        // español / portugués
        "actualizar", "actualizacion", "actualiza", "instalar", "instala",
        "atualizar", "atualizacao",
        // inglés
        "update", "install", "enable", "resume",
        // francés / italiano / alemán
        "actualiser", "installer", "activer",
        "aggiorna", "aggiornare", "installa",
        "aktualisieren", "installieren", "aktualisierung",
        // ruso / ucraniano
        "обновить", "обновление", "установить",
        // hebreo
        "עדכן", "עדכון", "עדכנו", "התקן", "התקנה",
        // árabe
        "تحديث", "تثبيت"
    )

    /**
     * Palabras de "abrir". Que aparezca una de estas SIN un candidato de acción es
     * la señal de "la app ya está al día".
     *
     * ⚠️ Acá NO puede entrar ninguna palabra que también aparezca en la pantalla de
     * iniciar sesión de Play Store ni el nombre de la propia tienda ("play").
     * La palabra "play" causaba falsos positivos masivos con "Google Play",
     * "Play Store", "Play Pass", etc., cerrando prematuramente el flujo con error.
     */
    private val OPEN_WORDS = setOf(
        "abrir", "open", "ouvrir", "aprire", "offnen", "oeffnen",
        "открыть", "פתח", "פתיחה", "فتح", "launch", "jugar"
    )

    /**
     * Acciones para descartar hojas emergentes, avisos promocionales o BottomSheets
     * que tapan la ficha (ej. "Descubre el asistente de IA", Google Play Points, etc.).
     *
     * IMPORTANTE: No se descarta una hoja si contiene un botón de DIALOG_WORDS o ACTION_WORDS
     * (por ejemplo, si la hoja es para confirmar la descarga por datos móviles).
     */
    private val DISMISS_WORDS = setOf(
        "cerrar hoja", "cerrar ventana", "cerrar", "close sheet", "close",
        "no gracias", "no, gracias", "no thanks",
        "ahora no", "not now", "quizas mas tarde", "maybe later", "mas tarde", "later",
        "omitir", "skip", "ignorar", "dismiss", "entendido", "got it",
        "סגור", "לא עכשיו", "לא תודה", "דלג", "הבנתי",
        "إغلاق", "ليس الآن", "لا شكرا", "تخطي"
    )

    private val DIALOG_WORDS = setOf(
        "continuar", "continue", "aceptar", "ok", "proceder", "descargar",
        "download", "si", "yes", "reintentar", "retry", "volver a intentar", "try again",
        "usar datos", "datos moviles", "use mobile data", "descargar ahora", "download now",
        "cualquier red", "download over any network",
        "continuer", "accepter", "telecharger",
        "continua", "accetta", "scarica",
        "weiter", "akzeptieren", "herunterladen",
        "продолжить", "принять", "скачать", "да",
        "המשך", "אישור", "הורד", "כן", "נסה שוב",
        "متابعة", "موافق", "تنزيل", "نعم"
    )

    /**
     * Frases de metadatos de la ficha que contienen "actualizacion" / "updated" pero NO son
     * botones de actualizar (ej. "Última actualización: 15 nov 2026" / "Last updated").
     */
    private val ACTION_EXCLUSION_PHRASES = setOf(
        "ultima actualizacion",
        "last updated",
        "last update",
        "ultima atualizacao",
        "updated on",
        "actualizado el"
    )

    fun isExcludedActionMetadata(folded: String): Boolean {
        if (folded.isEmpty()) return false
        return ACTION_EXCLUSION_PHRASES.any { containsWord(folded, it) }
    }

    /** ¿Un texto normalizado con [fold] corresponde a un botón real de Actualizar / Instalar? */
    fun isActionText(folded: String): Boolean {
        if (folded.isEmpty()) return false
        if (isExcludedActionMetadata(folded)) return false
        if (FORBIDDEN_WORDS.any { containsWord(folded, it) }) return false
        return ACTION_WORDS.any { containsWord(folded, it) }
    }

    /**
     * Nunca probar candidatos por posición (`score < SCORE_WORD`) cuando ya hay un botón "Abrir"
     * visible en la ficha: evita hacer clic en tarjetas promocionales/eventos cuando la app ya
     * está actualizada.
     */
    fun shouldAllowCandidateWhenOpenVisible(score: Int, hasOpenButton: Boolean): Boolean =
        !hasOpenButton || score >= SCORE_WORD

    /**
     * Nunca apretar algo que matchee esto. Es una defensa en profundidad, no la
     * principal: la principal es `setUninstallBlocked` durante todo el flujo.
     */
    private val FORBIDDEN_WORDS = setOf(
        "desinstalar", "uninstall", "desinstaller", "disinstalla", "deinstallieren",
        "удалить", "הסר", "הסרה", "الغاء التثبيت",
        "cancelar", "cancel", "annuler", "annulla", "abbrechen", "отмена", "بطل", "בטל",
        "detener", "stop", "arreter", "pausar", "pause", "eliminar", "remove",
        // 3/9/2026: en la pantalla de "sin espacio", el botón que ofrece Play Store
        // abre el administrador de almacenamiento del sistema. Apretarlo saca al
        // usuario de la tienda y lo deja en Ajustes con la pantalla tapada.
        "liberar espacio", "liberar espaco", "free up space", "manage storage",
        "administrar almacenamiento", "gestionar almacenamiento",
        // Navegación de la barra superior: NUNCA retroceder ni salir de la ficha
        "atras", "back", "navigate up", "navegar hacia arriba", "volver", "regresar",
        "buscar", "search", "mas opciones", "more options", "compartir", "share"
    )

    // ──────────────────────────────────────────────
    // Diagnóstico de pantallas donde no se va a poder actualizar
    //
    // Todo esto es NUEVO el 3/9/2026. Antes, cualquiera de estas pantallas caía en
    // el mismo saco de "no reconocí ningún botón" y el flujo cerraba diciendo "la
    // app ya está actualizada" — mentira, y encima la mentira que hace que el dueño
    // busque el problema en el lugar equivocado.
    //
    // Los marcadores se comparan por PALABRA/FRASE COMPLETA (containsWord) contra
    // texto ya normalizado por fold(), y SOLO sobre nodos cortos (<= MAX_NOTICE_LEN):
    // la descripción de una app puede contener cualquier cosa, y un párrafo de
    // prosa no debe poder disparar un diagnóstico.
    // ──────────────────────────────────────────────

    /** Por qué Play Store no va a poder actualizar. NONE = nada anormal detectado. */
    enum class Diagnosis {
        NONE,
        /** No hay cuenta de Google en el equipo (o la sesión venció). */
        NEED_SIGN_IN,
        /** No hay espacio suficiente en el almacenamiento. */
        NO_SPACE,
        /** Play Store dice que la app no es compatible con este equipo. */
        NOT_COMPATIBLE,
        /** La ficha no existe: la app no está publicada / no está en este país. */
        NOT_FOUND,
        /** Error de red o del servidor de Play Store. */
        NETWORK_ERROR,
        /** La descarga quedó esperando Wi-Fi (o una condición de red). */
        WAITING_NETWORK,
        /** Error genérico de la tienda (DF-DFERH-01 y familia). */
        STORE_ERROR
    }

    private val SIGN_IN_MARKERS = setOf(
        "iniciar sesion", "inicia sesion", "iniciar sesao", "iniciar sessao",
        "sign in", "signin", "sign-in",
        "agregar cuenta", "anadir cuenta", "add account", "adicionar conta",
        "necesitas una cuenta", "you need a google account",
        "התחבר", "התחברות", "войти", "تسجيل الدخول"
    )

    private val NO_SPACE_MARKERS = setOf(
        "espacio insuficiente", "almacenamiento insuficiente",
        "no hay suficiente espacio", "no hay espacio suficiente",
        "sin espacio suficiente", "espaco insuficiente",
        "insufficient storage", "not enough space", "not enough storage",
        "no hay espacio", "necesitas mas espacio", "need more space",
        "libera espacio", "liberar espacio", "free up space",
        "нехватка места", "недостаточно места",
        "אין מספיק מקום", "מקום אחסון", "مساحة غير كافية"
    )

    private val NOT_COMPATIBLE_MARKERS = setOf(
        "no es compatible", "no compatible", "not compatible", "incompatible",
        "incompativel", "nao e compativel",
        "tu dispositivo no es compatible", "your device isnt compatible",
        "no disponible para tu dispositivo", "not available for your device",
        "no disponible en tu pais", "not available in your country",
        "لا يتوافق", "לא תואם", "несовместимо", "не поддерживается"
    )

    private val NOT_FOUND_MARKERS = setOf(
        "no se encontro", "no encontramos", "elemento no encontrado",
        "no se encontro la pagina", "pagina no encontrada",
        "not found", "item not found", "the requested url was not found",
        "nao encontrado", "nao foi encontrado",
        "לא נמצא", "не найдено", "غير موجود"
    )

    private val NETWORK_MARKERS = setOf(
        "sin conexion", "no hay conexion", "comprueba tu conexion",
        "verifica tu conexion", "revisa tu conexion",
        "no connection", "no internet connection", "check your connection",
        "sem conexao", "verifique sua conexao",
        "error de red", "network error",
        "нет подключения", "אין חיבור", "لا يوجد اتصال"
    )

    private val WAITING_NETWORK_MARKERS = setOf(
        "esperando wi-fi", "esperando wifi", "en espera de wi-fi",
        "waiting for wi-fi", "waiting for wifi", "waiting for network",
        "aguardando wi-fi", "esperando red", "descarga en espera",
        "ממתין לwi-fi", "ожидание wi-fi"
    )

    private val STORE_ERROR_MARKERS = setOf(
        "se ha producido un error", "se produjo un error", "algo salio mal",
        "something went wrong", "an error occurred",
        "vuelve a intentarlo mas tarde", "try again later",
        "error al recuperar informacion del servidor",
        "error retrieving information from server",
        "df-dferh-01", "rh-01", "df-dla-15", "rpc:s-5:aec-0",
        "ocorreu um erro", "произошла ошибка", "אירעה שגיאה"
    )

    class Candidate(
        val node: AccessibilityNodeInfo,
        val score: Int,
        /** Por qué se lo eligió. Va a los logs de diagnóstico. */
        val reason: String,
        val top: Int,
        val left: Int,
        val bottom: Int = top
    )

    class Result(
        /** Candidatos a "Actualizar / Instalar", el mejor primero. */
        val actions: List<Candidate>,
        /** Candidatos a "Abrir" (la app ya quedó lista o ya estaba al día). */
        val opens: List<Candidate>,
        /** Botones de diálogos de confirmación. */
        val dialogs: List<Candidate>,
        /** Botones para cerrar/descartar hojas emergentes o avisos promocionales que obstruyen la ficha. */
        val dismissals: List<Candidate> = emptyList(),
        val sawProgressBar: Boolean,
        /**
         * Hay una barra de progreso DENTRO de la franja de botones (26/10/2026, B.97).
         *
         * `sawProgressBar` mira TODA la pantalla, y una ficha de Play Store tiene
         * indicadores de carga en lugares que no tienen nada que ver con una descarga:
         * las capturas y el video de la app mientras cargan. El flujo leía cualquiera de
         * esos como "ya está descargando", decía "Descargando actualización…" y NO
         * apretaba el botón; si el indicador quedaba girando (un video que no carga), la
         * pantalla se quedaba así hasta el watchdog de 10 minutos. La barra de una
         * descarga de verdad aparece donde estaban los botones: eso es lo que mide esto.
         */
        val progressInBand: Boolean,
        /**
         * Porcentaje de la barra de la franja de botones, si es una barra con valor
         * (`RangeInfo`), o -1 (26/10/2026, B.97). Una descarga de verdad avanza; una
         * barra indeterminada ("Pendiente…", "Esperando…") no. Con esto el flujo
         * distingue "Google Play está bajando sin sesión de instalación todavía" de
         * "Google Play dejó la descarga en cola y no arranca", que antes se veían igual
         * y esperaban los 10 minutos del watchdog.
         */
        val bandProgressPct: Int,
        /**
         * Etiquetas de los nodos clickeables de la franja de botones. Sirve para
         * diagnosticar sin ADB cuando el escaneo no reconoce nada: se publican en
         * `updateFlow.debugLabels` y el panel las muestra. Sin esto, cada equipo en
         * un idioma nuevo es una sesión entera de adivinanza.
         *
         * ⚠️ 3/9/2026: hasta hoy estas etiquetas se juntaban SOLO dentro de la
         * franja de botones, o sea que en el equipo donde la franja fallaba —el
         * único donde hacían falta— llegaban vacías al panel. Ahora se juntan de
         * toda la pantalla, con la posición anotada.
         */
        val debugLabels: List<String>,
        /**
         * Cuántos nodos con texto propio tiene la pantalla. Es cómo se distingue
         * "la ficha todavía no se dibujó" (equipo lento: el root existe pero está
         * vacío) de "la ficha se dibujó y no tiene botón de actualizar". Antes no
         * se distinguía, y en un equipo lento el flujo daba por "ya actualizada"
         * una ficha que todavía era una pantalla en blanco.
         */
        val renderedNodes: Int,
        /** Qué pantalla de error de Play Store se reconoció, si alguna. */
        val diagnosis: Diagnosis,
        /** El texto exacto que disparó el diagnóstico. Va al panel y al log. */
        val diagnosisEvidence: String?,
        /** Un nodo desplazable de la ficha, para bajar si el botón quedó fuera. */
        val scrollable: AccessibilityNodeInfo?,
        /**
         * Los números que hay en pantalla ("45 %", "12 MB de 30 MB"), juntos (26/10/2026,
         * B.97). Si cambia, la descarga se movió aunque su barra no informe el valor. Ver
         * UpdateRoutePlanner.progressSignature.
         */
        val progressSignature: String = "",
        /** B.157: bounds verticales de la barra de progreso dentro de la franja (si existe). */
        val progressRectTop: Int = -1,
        val progressRectBottom: Int = -1
    ) {
        val isEmpty: Boolean get() = actions.isEmpty() && opens.isEmpty() && dialogs.isEmpty() && dismissals.isEmpty()
        /** true si la ficha ya tiene contenido dibujado (no es una pantalla en blanco). */
        val rendered: Boolean get() = renderedNodes >= PlayButtonFinder.MIN_RENDERED_NODES

        /** Libera todas las copias de [AccessibilityNodeInfo] retenidas en este resultado. */
        fun recycle() {
            fun safeRecycle(n: AccessibilityNodeInfo?) {
                if (n == null) return
                try { n.recycle() } catch (_: Exception) {}
            }
            for (c in actions) safeRecycle(c.node)
            for (c in opens) safeRecycle(c.node)
            for (c in dialogs) safeRecycle(c.node)
            for (c in dismissals) safeRecycle(c.node)
            safeRecycle(scrollable)
        }
    }

    /**
     * Debajo de esto la ficha se considera "todavía cargando". Una ficha de Play
     * Store dibujada tiene decenas de nodos con texto; una pantalla de carga tiene
     * la barra de búsqueda y poco más.
     */
    const val MIN_RENDERED_NODES = 6

    /**
     * @param density píxeles por dp (`resources.displayMetrics.density`). Es lo que
     *   permite medir el encabezado de la ficha en dp en vez de en fracción de
     *   pantalla — ver el comentario de cabecera.
     */
    internal fun isLocaleRtl(locale: java.util.Locale = java.util.Locale.getDefault()): Boolean =
        when (locale.language.lowercase(java.util.Locale.ROOT)) {
            "he", "iw", "ar", "fa", "ur" -> true
            else -> false
        }

    internal fun compareCandidateFields(
        scoreA: Int,
        topA: Int,
        leftA: Int,
        scoreB: Int,
        topB: Int,
        leftB: Int,
        isRtl: Boolean
    ): Int {
        val byScore = scoreB.compareTo(scoreA)
        if (byScore != 0) return byScore
        val byTop = topA.compareTo(topB)
        if (byTop != 0) return byTop
        return if (isRtl) leftA.compareTo(leftB) else leftB.compareTo(leftA)
    }

    internal fun candidateComparator(isRtl: Boolean): Comparator<Candidate> =
        Comparator { a, b ->
            compareCandidateFields(a.score, a.top, a.left, b.score, b.top, b.left, isRtl)
        }

    fun scan(
        root: AccessibilityNodeInfo?,
        screenWidth: Int,
        screenHeight: Int,
        density: Float,
        childOf: ChildOf,
        isRtl: Boolean = isLocaleRtl()
    ): Result {
        val actions = ArrayList<Candidate>(8)
        val opens = ArrayList<Candidate>(4)
        val dialogs = ArrayList<Candidate>(4)
        val dismissals = ArrayList<Candidate>(4)
        val labels = ArrayList<String>(24)
        val notices = ArrayList<String>(24)
        val state = WalkState(screenWidth, screenHeight, density, childOf)

        if (root != null) {
            try {
                walk(root, 0, state, actions, opens, dialogs, dismissals, labels, notices)
            } catch (e: Exception) {
                // Un árbol de accesibilidad puede desarmarse mientras se lo recorre.
                // Se devuelve lo que se alcanzó a juntar en vez de perder el ciclo.
            }
        }

        val byConfidence = candidateComparator(isRtl)

        val (diagnosis, evidence) = diagnose(notices)

        // Si debugLabels quedó escaso (ej. botones Compose sin texto propio o pantalla de error),
        // anexar hasta 6 textos cortos visibles para diagnóstico remoto desde el panel.
        if (labels.size < 8 && notices.isNotEmpty()) {
            for (n in notices) {
                if (labels.size >= 14) break
                val tag = "[txt] ${n.take(36)}"
                if (!labels.contains(tag)) labels.add(tag)
            }
        }

        return Result(
            actions = actions.sortedWith(byConfidence),
            opens = opens.sortedWith(byConfidence),
            dialogs = dialogs.sortedWith(byConfidence),
            dismissals = dismissals.sortedWith(byConfidence),
            sawProgressBar = state.sawProgressBar,
            progressInBand = state.progressInBand,
            bandProgressPct = state.bandProgressPct,
            debugLabels = labels,
            renderedNodes = state.textNodes,
            diagnosis = diagnosis,
            diagnosisEvidence = evidence,
            scrollable = state.scrollable,
            progressSignature = com.ejemplo.locksuite.mdm.UpdateRoutePlanner.progressSignature(notices),
            progressRectTop = state.progressRectTop,
            progressRectBottom = state.progressRectBottom
        )
    }

    /**
     * Reconoce la pantalla de error de Play Store a partir de los textos cortos.
     * El orden importa: se devuelve la causa más específica y más accionable
     * primero. "Sin espacio" va antes que "error genérico" porque las dos pueden
     * estar en pantalla a la vez y la primera es la que el dueño puede resolver.
     */
    private fun diagnose(notices: List<String>): Pair<Diagnosis, String?> {
        if (notices.isEmpty()) return Diagnosis.NONE to null
        val tables = listOf(
            Diagnosis.NO_SPACE to NO_SPACE_MARKERS,
            Diagnosis.NEED_SIGN_IN to SIGN_IN_MARKERS,
            Diagnosis.NOT_COMPATIBLE to NOT_COMPATIBLE_MARKERS,
            Diagnosis.NOT_FOUND to NOT_FOUND_MARKERS,
            Diagnosis.WAITING_NETWORK to WAITING_NETWORK_MARKERS,
            Diagnosis.NETWORK_ERROR to NETWORK_MARKERS,
            Diagnosis.STORE_ERROR to STORE_ERROR_MARKERS
        )
        for ((diag, markers) in tables) {
            for (notice in notices) {
                for (m in markers) {
                    if (containsWord(notice, m)) return diag to notice
                }
            }
        }
        return Diagnosis.NONE to null
    }

    private class WalkState(val screenWidth: Int, val screenHeight: Int, density: Float, val childOf: ChildOf) {
        var nodes = 0
        /** Nodos con texto o descripción propios: mide si la ficha ya se dibujó. */
        var textNodes = 0
        var sawProgressBar = false
        var progressInBand = false
        var bandProgressPct = -1
        var progressRectTop = -1
        var progressRectBottom = -1
        var scrollable: AccessibilityNodeInfo? = null
        val rect = Rect()

        private val dp = if (density > 0f) density else 1f
        val minButtonHeight = (MIN_POSITIONAL_HEIGHT_DP * dp).toInt()
        val maxButtonHeight = (MAX_POSITIONAL_HEIGHT_DP * dp).toInt()

        /** Borde superior: se descarta la barra de estado y la barra de herramientas (toolbar). */
        val bandTop = maxOf(
            (TOOLBAR_TOP_DP * dp).toInt(),
            (screenHeight * BAND_TOP_FRACTION).toInt()
        )

        /**
         * Franja preferida y franja tolerada, medidas en dp desde arriba y topeadas
         * para que nunca se coman la pantalla entera. En un teléfono normal esto es
         * MÁS estricto que la fracción vieja del 62 %; en una pantalla chica (un
         * flip de 2,8") es mucho más permisivo, que es justo lo que hacía falta.
         */
        val preferredBottom = minOf(
            (PREFERRED_BOTTOM_DP * dp).toInt(),
            (screenHeight * BAND_BOTTOM_MAX_FRACTION).toInt()
        )
        val bandBottom = minOf(
            maxOf((BAND_BOTTOM_DP * dp).toInt(), preferredBottom),
            (screenHeight * BAND_BOTTOM_MAX_FRACTION).toInt()
        )

        val minWidth = (screenWidth * MIN_BUTTON_WIDTH_FRACTION).toInt()
    }

    /**
     * El porcentaje de una barra con valor (`RangeInfo` de tipo entero, real o
     * porcentaje), o -1 si es indeterminada o no lo informa. Los tipos se comparan por
     * número para no depender de constantes de API nuevas (Android 16 agregó un tipo
     * "indeterminado", que acá cae en -1 como cualquier otro desconocido).
     */
    private fun rangePercent(node: AccessibilityNodeInfo): Int = try {
        val ri = node.rangeInfo
        if (ri == null || ri.type !in 0..2) {
            -1
        } else {
            val span = ri.max - ri.min
            if (span <= 0f) -1 else (((ri.current - ri.min) / span) * 100f).toInt().coerceIn(0, 100)
        }
    } catch (e: Exception) {
        -1
    }

    /**
     * Recolecta texto visible dentro de hijos de un contenedor clickeable (ej. botón Material 3
     * en Jetpack Compose donde `Button` tiene `text == ""` y un `Text` hijo no-clickeable).
     */
    private fun collectDescendantText(
        node: AccessibilityNodeInfo?,
        childOf: ChildOf,
        depth: Int = 0,
        maxDepth: Int = 3,
        budget: IntArray = intArrayOf(12)
    ): String {
        if (node == null || depth > maxDepth || budget[0] <= 0) return ""
        val parts = ArrayList<String>(2)
        val count = try { node.childCount } catch (_: Exception) { 0 }
        for (i in 0 until count) {
            if (budget[0] <= 0) break
            val child = try { childOf(node, i) } catch (_: Exception) { null } ?: continue
            try {
                budget[0]--
                val t = child.text?.toString()?.trim().orEmpty()
                val d = child.contentDescription?.toString()?.trim().orEmpty()
                val piece = t.ifEmpty { d }
                if (piece.isNotEmpty()) {
                    parts.add(piece)
                } else if (depth < maxDepth) {
                    val nested = collectDescendantText(child, childOf, depth + 1, maxDepth, budget)
                    if (nested.isNotEmpty()) parts.add(nested)
                }
            } finally {
                try { child.recycle() } catch (_: Exception) {}
            }
        }
        return parts.joinToString(" ").trim()
    }

    /** Etiqueta legible de un nodo (texto propio, contentDescription o texto de sus hijos). */
    fun describeNode(node: AccessibilityNodeInfo?, childOf: ChildOf): String {
        if (node == null) return "sin texto"
        val own = try {
            node.text?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
                ?: node.contentDescription?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
        } catch (_: Exception) {
            null
        }
        val resolved = own ?: try {
            collectDescendantText(node, childOf).takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
        return (resolved ?: "sin texto").replace('\n', ' ').take(40)
    }

    private fun walk(
        node: AccessibilityNodeInfo?,
        depth: Int,
        state: WalkState,
        actions: MutableList<Candidate>,
        opens: MutableList<Candidate>,
        dialogs: MutableList<Candidate>,
        dismissals: MutableList<Candidate>,
        labels: MutableList<String>,
        notices: MutableList<String>,
        parentMatchedViaDescendant: Boolean = false
    ) {
        if (node == null || depth > MAX_DEPTH || state.nodes >= MAX_NODES) return
        state.nodes++

        val className = node.className?.toString() ?: ""
        val isProgress = className.endsWith("ProgressBar")
        if (isProgress) state.sawProgressBar = true
        if (state.scrollable == null && node.isScrollable) {
            state.scrollable = AccessibilityNodeInfo.obtain(node)
        }

        val rawText = node.text?.toString()?.trim() ?: ""
        val rawDesc = node.contentDescription?.toString()?.trim() ?: ""
        val viewId = node.viewIdResourceName ?: ""
        val clickable = node.isClickable || className.endsWith("Button")

        node.getBoundsInScreen(state.rect)
        val top = state.rect.top
        val left = state.rect.left
        val bottom = state.rect.bottom
        val width = state.rect.width()
        val height = state.rect.height()
        val onScreen = !state.rect.isEmpty && top >= 0 && top < state.screenHeight
        val inPreferred = onScreen && top >= state.bandTop && top <= state.preferredBottom
        val inBand = onScreen && top >= state.bandTop && top <= state.bandBottom
        if (isProgress && inBand) {
            state.progressInBand = true
            if (state.progressRectTop < 0 || top < state.progressRectTop) state.progressRectTop = top
            if (bottom > state.progressRectBottom) state.progressRectBottom = bottom
            if (state.bandProgressPct < 0) state.bandProgressPct = rangePercent(node)
        }

        val ownProbe = fold(if (rawText.isNotEmpty()) rawText else rawDesc)
        val descendantText = if (ownProbe.isEmpty() && clickable) collectDescendantText(node, state.childOf) else ""
        val descendantProbe = if (descendantText.isNotEmpty()) fold(descendantText) else ""
        val usedDescendant = ownProbe.isEmpty() && descendantProbe.isNotEmpty()
        val probe = if (ownProbe.isNotEmpty()) ownProbe else descendantProbe

        if (ownProbe.isNotEmpty()) state.textNodes++

        // Texto candidato a mensaje de la tienda. Solo textos cortos: un párrafo de
        // la descripción de la app no puede disparar un diagnóstico.
        if (ownProbe.isNotEmpty() && ownProbe.length <= MAX_NOTICE_LEN && notices.size < 40) {
            notices.add(ownProbe)
        }
        // El contentDescription y el texto pueden decir cosas distintas (Compose
        // suele poner el mensaje en uno y el título en el otro): se miran los dos.
        if (rawText.isNotEmpty() && rawDesc.isNotEmpty() && notices.size < 40) {
            val alt = fold(rawDesc)
            if (alt.length <= MAX_NOTICE_LEN && alt != ownProbe) notices.add(alt)
        }

        val forbidden = probe.isNotEmpty() &&
            (FORBIDDEN_WORDS.any { containsWord(probe, it) } || isExcludedActionMetadata(probe))

        if (clickable && probe.isNotEmpty() && probe.length <= MAX_LABEL_LEN && labels.size < 20) {
            val where = if (inPreferred) "" else if (inBand) " @${top}px" else " @${top}px!"
            val star = if (usedDescendant) "*" else ""
            val tag = if (viewId.isNotEmpty())
                "$probe$star [${viewId.substringAfterLast('/')}]$where"
            else "$probe$star$where"
            if (!labels.contains(tag)) labels.add(tag)
        }

        var matchedContainerViaDescendant = false
        if (!forbidden && !parentMatchedViaDescendant) {
            var addedToPrimaryList = false
            // 1. Por ID de vista — lo más confiable donde existe (excluyendo barra de toolbar).
            if (viewId in ACTION_VIEW_IDS && onScreen && top >= state.bandTop) {
                actions.add(Candidate(AccessibilityNodeInfo.obtain(node), SCORE_VIEW_ID, "viewId=$viewId", top, left, bottom))
                addedToPrimaryList = true
            } else if (probe.isNotEmpty()) {
                val isActionWord = isActionText(probe)
                // En Compose, el contentDescription puede ser "Instalar [Nombre de la app]" (más de 40 chars).
                val maxAllowedLen = if (isActionWord) 80 else MAX_LABEL_LEN
                if (probe.length <= maxAllowedLen) {
                    when {
                        isActionWord -> {
                            val onScreenNotBottom = onScreen && top >= state.bandTop && top <= (state.screenHeight * 0.85f).toInt()
                            if (inBand || onScreenNotBottom) {
                                val score = when {
                                    inPreferred -> SCORE_WORD
                                    inBand -> SCORE_WORD - 10
                                    else -> SCORE_WORD - 20
                                }
                                actions.add(Candidate(AccessibilityNodeInfo.obtain(node), score, "texto='$probe'", top, left, bottom))
                                addedToPrimaryList = true
                                if (usedDescendant) matchedContainerViaDescendant = true
                            }
                        }
                        OPEN_WORDS.any { containsWord(probe, it) } -> {
                            val isStoreBranding = probe.contains("google play") || probe.contains("play store") ||
                                probe.contains("play pass") || probe.contains("play juegos")
                            if (inBand && !isStoreBranding) {
                                opens.add(Candidate(AccessibilityNodeInfo.obtain(node), SCORE_WORD, "texto='$probe'", top, left, bottom))
                                addedToPrimaryList = true
                                if (usedDescendant) matchedContainerViaDescendant = true
                            }
                        }
                        DIALOG_WORDS.any { containsWord(probe, it) } ->
                            if (clickable) {
                                dialogs.add(Candidate(AccessibilityNodeInfo.obtain(node), SCORE_WORD, "dialogo='$probe'", top, left, bottom))
                                if (usedDescendant) matchedContainerViaDescendant = true
                            }
                        DISMISS_WORDS.any { containsWord(probe, it) } ->
                            if (clickable) {
                                dismissals.add(Candidate(AccessibilityNodeInfo.obtain(node), SCORE_WORD, "descartar='$probe'", top, left, bottom))
                                addedToPrimaryList = true
                                if (usedDescendant) matchedContainerViaDescendant = true
                            }
                    }
                }
            }

            // 3. Por posición — solo botones habilitados con geometría real de botón (no tarjetas enteras ni filas de texto).
            val positionalShapeOk = height in state.minButtonHeight..state.maxButtonHeight &&
                node.isEnabled && node.isVisibleToUser
            if (inBand && clickable && positionalShapeOk && width >= state.minWidth && top >= state.bandTop &&
                !addedToPrimaryList
            ) {
                val score = if (inPreferred) SCORE_POSITION else SCORE_POSITION_WIDE
                actions.add(Candidate(AccessibilityNodeInfo.obtain(node), score, "posicion top=$top h=$height", top, left, bottom))
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = state.childOf(node, i) ?: continue
            try {
                walk(
                    child, depth + 1, state, actions, opens, dialogs, dismissals, labels, notices,
                    parentMatchedViaDescendant = parentMatchedViaDescendant || matchedContainerViaDescendant
                )
            } finally {
                child.recycle()
            }
        }
    }

    /**
     * Minúsculas + quita tildes latinas. En hebreo, árabe y cirílico es
     * prácticamente un no-op, que es lo correcto.
     */
    fun fold(cs: CharSequence): String {
        val sb = StringBuilder(cs.length)
        for (c in cs) {
            val lc = c.lowercaseChar()
            sb.append(
                when (lc) {
                    'á', 'à', 'ä', 'â', 'ã', 'å' -> 'a'
                    'é', 'è', 'ë', 'ê' -> 'e'
                    'í', 'ì', 'ï', 'î' -> 'i'
                    'ó', 'ò', 'ö', 'ô', 'õ' -> 'o'
                    'ú', 'ù', 'ü', 'û' -> 'u'
                    'ç' -> 'c'
                    'ñ' -> 'n'
                    else -> lc
                }
            )
        }
        return sb.toString()
    }

    /**
     * ¿[word] aparece en [haystack] como palabra completa?
     *
     * Es lo que distingue "Actualizar Waze" (sí, matchea "actualizar") de
     * "Installing" (no matchea "install", porque después viene una letra). Ese
     * caso puntual es el que hacía que el flujo apretara sobre la barra de
     * progreso mientras descargaba.
     *
     * Sirve igual para frases ("espacio insuficiente"): el chequeo de borde se hace
     * en el primer y el último carácter de la frase entera.
     */
    fun containsWord(haystack: String, word: String): Boolean {
        if (word.isEmpty() || haystack.length < word.length) return false
        var from = 0
        while (true) {
            val i = haystack.indexOf(word, from)
            if (i < 0) return false
            val before = if (i == 0) ' ' else haystack[i - 1]
            val afterIdx = i + word.length
            val after = if (afterIdx >= haystack.length) ' ' else haystack[afterIdx]
            if (!Character.isLetterOrDigit(before) && !Character.isLetterOrDigit(after)) return true
            from = i + 1
        }
    }
}
