package com.ejemplo.locksuite.ui.playstore

import com.ejemplo.locksuite.mdm.PlayStoreCatalog

/**
 * Textos de la Tienda unificada de LockSuite (B.101 / B.134), en español, inglés y hebreo.
 *
 * Es Kotlin puro (sin Android) para verificar en JVM (`PlayStoreUiLogicTest`) que ninguna
 * clave quede vacía ni sin traducir.
 */
object PlayStoreText {

    enum class Key {
        TITLE,
        HINT,
        CLOSED_TITLE,
        CLOSED_BODY,
        CLOSED_UPDATES_ONLY,
        EMPTY,
        INSTALL,
        UPDATE,
        UPDATE_ALL_FMT,
        UPDATING,
        INSTALLING,
        OPEN,
        UP_TO_DATE,
        REQUEST,
        REQUESTED,
        TAG_NO_WEB,
        TAG_DOMAINS,
        TAG_ON_REQUEST,
        TAG_PAUSED,
        BACK,
        REFRESH,
        REFRESHING,
        SYNC_DONE,
        SEARCH_HINT,
        VIA_GOOGLE_PLAY,
        PLAY_FALLBACK_TITLE,
        PLAY_FALLBACK_BODY,
        PLAY_FALLBACK_NO_ACCOUNT,
        PLAY_FALLBACK_ACCOUNT_BLOCKED,
        PLAY_FALLBACK_CONTINUE,
        PLAY_FALLBACK_ADD_ACCOUNT,
        CANCEL,
        SILENT_FAILED_TITLE,
        SILENT_FAILED_PLAY_PROMPT,
        OK,
        OPEN_FAILED,
        WIDGET_LABEL,
        MODE_CLOSED,
        MODE_KOSHER,
        MODE_WORK,
        MODE_LITE,
        POLICY_HINT,
        MODE_CLOSED_DETAIL,
        MODE_KOSHER_DETAIL,
        MODE_WORK_DETAIL,
        MODE_LITE_DETAIL,
        BUSY_INSTALLING,
        QUEUED_FMT,
        ADDED_TO_QUEUE,
        DOWNLOAD_CANCELLED,
        CANCEL_ALL_QUEUE_FMT,
        CHECKING_INSTALLED,
        DOWNLOADING_FMT,
        INSTALLING_SYSTEM,
        HINT_DIRECT_PLAY,
        OPEN_PLAY_STORE_BTN,
        PLAY_NOT_AVAILABLE,
        UNAUTHORIZED_APP_TITLE,
        UNAUTHORIZED_APP_BODY_FMT,
        SOURCE_LABEL,
        SOURCE_SERVERS,
        SOURCE_PLAY,
        APP_SOURCE_TITLE,
        APP_SOURCE_INHERIT,
        APP_SOURCE_SERVERS,
        APP_SOURCE_PLAY,
        CHECK_UPDATE_PLAY,
        TAG_SOURCE_PLAY,
        TAG_SOURCE_SERVERS,
        SURGICAL_LOADING,
        SURGICAL_TAP_INSTALL,
        SURGICAL_SEARCHING,
        SURGICAL_RETRY,
        SURGICAL_RETURN_STORE,
        SURGICAL_SCROLL_DOWN,
        SURGICAL_AUTH_HINT,
        SURGICAL_CANCEL_FAILED
    }

    const val LANG_ES = "es"
    const val LANG_EN = "en"
    const val LANG_HE = "he"

    val LANGS: List<String> = listOf(LANG_ES, LANG_EN, LANG_HE)

    fun isRtl(lang: String?): Boolean = lang == LANG_HE

    fun t(key: Key, lang: String?): String = when (lang) {
        LANG_EN -> english(key)
        LANG_HE -> hebrew(key)
        else -> spanish(key)
    }

    fun modeLabel(mode: String?, lang: String?): String = when (PlayStoreCatalog.normalizeMode(mode)) {
        PlayStoreCatalog.MODE_KOSHER -> t(Key.MODE_KOSHER, lang)
        PlayStoreCatalog.MODE_WORK -> t(Key.MODE_WORK, lang)
        PlayStoreCatalog.MODE_LITE -> t(Key.MODE_LITE, lang)
        else -> t(Key.MODE_CLOSED, lang)
    }

    private fun spanish(key: Key): String = when (key) {
        Key.TITLE -> "Tienda"
        Key.HINT -> "Instalá apps permitidas y mantené tus apps al día."
        Key.CLOSED_TITLE -> "La tienda está cerrada"
        Key.CLOSED_BODY -> "Tu administrador no la habilitó en este equipo."
        Key.CLOSED_UPDATES_ONLY -> "Modo cerrada · solo actualizaciones de apps instaladas."
        Key.EMPTY -> "Todavía no hay apps para mostrar."
        Key.INSTALL -> "Instalar"
        Key.UPDATE -> "Actualizar"
        Key.UPDATE_ALL_FMT -> "Actualizar todas (%d)"
        Key.UPDATING -> "Actualizando…"
        Key.INSTALLING -> "Instalando…"
        Key.OPEN -> "Abrir"
        Key.UP_TO_DATE -> "Sin actualizaciones"
        Key.REQUEST -> "Pedir"
        Key.REQUESTED -> "Pedida"
        Key.TAG_NO_WEB -> "Sin web"
        Key.TAG_DOMAINS -> "Sitios limitados"
        Key.TAG_ON_REQUEST -> "A pedido"
        Key.TAG_PAUSED -> "En pausa hasta que la aprueben"
        Key.BACK -> "Volver"
        Key.REFRESH -> "Recargar"
        Key.REFRESHING -> "Actualizando catálogo…"
        Key.SYNC_DONE -> "Lista actualizada"
        Key.SEARCH_HINT -> "Buscar aplicación…"
        Key.VIA_GOOGLE_PLAY -> "Por Google Play"
        Key.PLAY_FALLBACK_TITLE -> "Descargar desde Google Play"
        Key.PLAY_FALLBACK_BODY -> "Esta app no está disponible en los servidores directos ahora, así que se descargará desde Google Play con la pantalla tapada mientras dura el proceso.\n\nRecordá que es necesario tener una cuenta de Google iniciada en el celular."
        Key.PLAY_FALLBACK_NO_ACCOUNT -> "⚠ No detectamos ninguna cuenta de Google iniciada en este celular. Sin una cuenta, Google Play no va a poder descargar ni actualizar la app."
        Key.PLAY_FALLBACK_ACCOUNT_BLOCKED -> "⚠ Este equipo tiene bloqueado agregar cuentas desde Ajustes. Pedile ayuda al administrador si Play pide sesión."
        Key.PLAY_FALLBACK_CONTINUE -> "Continuar con Google Play"
        Key.PLAY_FALLBACK_ADD_ACCOUNT -> "Agregar cuenta Google"
        Key.CANCEL -> "Cancelar"
        Key.SILENT_FAILED_TITLE -> "No se pudo descargar directo"
        Key.SILENT_FAILED_PLAY_PROMPT -> "¿Querés descargarla desde Google Play? Se cubrirá la pantalla mientras dura y requiere una cuenta de Google en el celular."
        Key.OK -> "Entendido"
        Key.OPEN_FAILED -> "No se pudo abrir la app."
        Key.WIDGET_LABEL -> "Tienda"
        Key.MODE_CLOSED -> "Cerrada"
        Key.MODE_KOSHER -> "Kosher"
        Key.MODE_WORK -> "Trabajo"
        Key.MODE_LITE -> "Lite"
        Key.POLICY_HINT -> "Qué apps puede instalar el usuario desde la Tienda de este equipo. Las apps de cada nivel las define el administrador en el panel web."
        Key.MODE_CLOSED_DETAIL -> "La tienda no se muestra."
        Key.MODE_KOSHER_DETAIL -> "Pocas apps (nivel 1)."
        Key.MODE_WORK_DETAIL -> "Más apps: nivel 1 + nivel 2."
        Key.MODE_LITE_DETAIL -> "Toda la tienda: niveles 1, 2 y 3."
        Key.BUSY_INSTALLING -> "Esperá a que termine la descarga actual…"
        Key.QUEUED_FMT -> "En cola #%d"
        Key.ADDED_TO_QUEUE -> "Agregada a la cola"
        Key.DOWNLOAD_CANCELLED -> "Descarga cancelada"
        Key.CANCEL_ALL_QUEUE_FMT -> "Cancelar cola (%d)"
        Key.CHECKING_INSTALLED -> "Buscando actualizaciones de tus apps…"
        Key.DOWNLOADING_FMT -> "Descargando %d%%"
        Key.INSTALLING_SYSTEM -> "Instalando en el equipo…"
        Key.HINT_DIRECT_PLAY -> "Elegí una app autorizada para abrir su ficha en Google Play (sin imágenes)."
        Key.OPEN_PLAY_STORE_BTN -> "🛍️ Abrir Google Play (sin imágenes)"
        Key.PLAY_NOT_AVAILABLE -> "Google Play Store no está disponible en este celular."
        Key.UNAUTHORIZED_APP_TITLE -> "App no autorizada eliminada"
        Key.UNAUTHORIZED_APP_BODY_FMT -> "%s no está autorizada y fue desinstalada. Podés ver o pedir apps permitidas en la Tienda."
        Key.SOURCE_LABEL -> "Origen de descargas:"
        Key.SOURCE_SERVERS -> "Servidores (auto)"
        Key.SOURCE_PLAY -> "Google Play (segura)"
        Key.APP_SOURCE_TITLE -> "Origen para %s"
        Key.APP_SOURCE_INHERIT -> "Seguir ajuste general (%s)"
        Key.APP_SOURCE_SERVERS -> "Siempre servidores (auto)"
        Key.APP_SOURCE_PLAY -> "Siempre Google Play (segura)"
        Key.CHECK_UPDATE_PLAY -> "Buscar actualización en Google Play"
        Key.TAG_SOURCE_PLAY -> "Vía Google Play"
        Key.TAG_SOURCE_SERVERS -> "Vía servidores"
        Key.SURGICAL_LOADING -> "Abriendo ficha segura de %s…"
        Key.SURGICAL_TAP_INSTALL -> "Tocá Instalar o Actualizar arriba"
        Key.SURGICAL_SEARCHING -> "Buscando el botón de instalación…"
        Key.SURGICAL_RETRY -> "Reintentar"
        Key.SURGICAL_RETURN_STORE -> "Volver a la Tienda"
        Key.SURGICAL_SCROLL_DOWN -> "Bajar"
        Key.SURGICAL_AUTH_HINT -> "Iniciá sesión con tu cuenta de Google para continuar"
        Key.SURGICAL_CANCEL_FAILED -> "Instalación cancelada"
    }

    private fun english(key: Key): String = when (key) {
        Key.TITLE -> "App Store"
        Key.HINT -> "Install allowed apps and keep your apps up to date."
        Key.CLOSED_TITLE -> "The store is closed"
        Key.CLOSED_BODY -> "Your administrator has not turned it on for this device."
        Key.CLOSED_UPDATES_ONLY -> "Closed mode · updates only for installed apps."
        Key.EMPTY -> "There are no apps to show yet."
        Key.INSTALL -> "Install"
        Key.UPDATE -> "Update"
        Key.UPDATE_ALL_FMT -> "Update all (%d)"
        Key.UPDATING -> "Updating…"
        Key.INSTALLING -> "Installing…"
        Key.OPEN -> "Open"
        Key.UP_TO_DATE -> "No updates"
        Key.REQUEST -> "Request"
        Key.REQUESTED -> "Requested"
        Key.TAG_NO_WEB -> "No web"
        Key.TAG_DOMAINS -> "Limited sites"
        Key.TAG_ON_REQUEST -> "On request"
        Key.TAG_PAUSED -> "Paused until approved"
        Key.BACK -> "Back"
        Key.REFRESH -> "Reload"
        Key.REFRESHING -> "Refreshing catalog…"
        Key.SYNC_DONE -> "Store updated"
        Key.SEARCH_HINT -> "Search app…"
        Key.VIA_GOOGLE_PLAY -> "Via Google Play"
        Key.PLAY_FALLBACK_TITLE -> "Download from Google Play"
        Key.PLAY_FALLBACK_BODY -> "This app is not currently available from direct servers, so it will download from Google Play with the screen covered while it runs.\n\nA signed-in Google account on the device is required."
        Key.PLAY_FALLBACK_NO_ACCOUNT -> "⚠ No Google account was found on this device. Google Play cannot download or update without an account."
        Key.PLAY_FALLBACK_ACCOUNT_BLOCKED -> "⚠ Adding accounts is restricted on this device. Contact your administrator if Play asks to sign in."
        Key.PLAY_FALLBACK_CONTINUE -> "Continue with Google Play"
        Key.PLAY_FALLBACK_ADD_ACCOUNT -> "Add Google account"
        Key.CANCEL -> "Cancel"
        Key.SILENT_FAILED_TITLE -> "Direct download failed"
        Key.SILENT_FAILED_PLAY_PROMPT -> "Do you want to download it via Google Play? The screen will stay covered and a Google account is required."
        Key.OK -> "OK"
        Key.OPEN_FAILED -> "Could not open the app."
        Key.WIDGET_LABEL -> "Store"
        Key.MODE_CLOSED -> "Closed"
        Key.MODE_KOSHER -> "Kosher"
        Key.MODE_WORK -> "Work"
        Key.MODE_LITE -> "Lite"
        Key.POLICY_HINT -> "Which apps the user can install from this device's Store. The apps in each level are set by the administrator in the web panel."
        Key.MODE_CLOSED_DETAIL -> "The store is hidden."
        Key.MODE_KOSHER_DETAIL -> "A few apps (level 1)."
        Key.MODE_WORK_DETAIL -> "More apps: level 1 + level 2."
        Key.MODE_LITE_DETAIL -> "The whole store: levels 1, 2 and 3."
        Key.BUSY_INSTALLING -> "Please wait for the current download to finish…"
        Key.QUEUED_FMT -> "Queued #%d"
        Key.ADDED_TO_QUEUE -> "Added to queue"
        Key.DOWNLOAD_CANCELLED -> "Download cancelled"
        Key.CANCEL_ALL_QUEUE_FMT -> "Cancel queue (%d)"
        Key.CHECKING_INSTALLED -> "Checking updates for your apps…"
        Key.DOWNLOADING_FMT -> "Downloading %d%%"
        Key.INSTALLING_SYSTEM -> "Installing on device…"
        Key.HINT_DIRECT_PLAY -> "Pick an allowed app to open its Google Play page (no images)."
        Key.OPEN_PLAY_STORE_BTN -> "🛍️ Open Google Play (no images)"
        Key.PLAY_NOT_AVAILABLE -> "Google Play Store is not available on this device."
        Key.UNAUTHORIZED_APP_TITLE -> "Unauthorized app removed"
        Key.UNAUTHORIZED_APP_BODY_FMT -> "%s is not authorized and was uninstalled. You can view or request allowed apps in the Store."
        Key.SOURCE_LABEL -> "Download source:"
        Key.SOURCE_SERVERS -> "Servers (auto)"
        Key.SOURCE_PLAY -> "Google Play (safe)"
        Key.APP_SOURCE_TITLE -> "Source for %s"
        Key.APP_SOURCE_INHERIT -> "Follow general setting (%s)"
        Key.APP_SOURCE_SERVERS -> "Always servers (auto)"
        Key.APP_SOURCE_PLAY -> "Always Google Play (safe)"
        Key.CHECK_UPDATE_PLAY -> "Check update in Google Play"
        Key.TAG_SOURCE_PLAY -> "From Google Play"
        Key.TAG_SOURCE_SERVERS -> "From servers"
        Key.SURGICAL_LOADING -> "Opening safe page for %s…"
        Key.SURGICAL_TAP_INSTALL -> "Tap Install or Update above"
        Key.SURGICAL_SEARCHING -> "Looking for install button…"
        Key.SURGICAL_RETRY -> "Retry"
        Key.SURGICAL_RETURN_STORE -> "Back to Store"
        Key.SURGICAL_SCROLL_DOWN -> "Scroll"
        Key.SURGICAL_AUTH_HINT -> "Sign in to your Google account to continue"
        Key.SURGICAL_CANCEL_FAILED -> "Installation cancelled"
    }

    private fun hebrew(key: Key): String = when (key) {
        Key.TITLE -> "חנות"
        Key.HINT -> "התקן אפליקציות מאושרות ושמור על האפליקציות מעודכנות."
        Key.CLOSED_TITLE -> "החנות סגורה"
        Key.CLOSED_BODY -> "המנהל לא הפעיל אותה במכשיר הזה."
        Key.CLOSED_UPDATES_ONLY -> "מצב סגור · עדכונים לאפליקציות מותקנות בלבד."
        Key.EMPTY -> "עדיין אין אפליקציות להצגה."
        Key.INSTALL -> "התקנה"
        Key.UPDATE -> "עדכון"
        Key.UPDATE_ALL_FMT -> "עדכן הכל (%d)"
        Key.UPDATING -> "מעדכן…"
        Key.INSTALLING -> "מתקין…"
        Key.OPEN -> "פתיחה"
        Key.UP_TO_DATE -> "אין עדכונים"
        Key.REQUEST -> "בקשה"
        Key.REQUESTED -> "נשלחה בקשה"
        Key.TAG_NO_WEB -> "ללא אינטרנט"
        Key.TAG_DOMAINS -> "אתרים מוגבלים"
        Key.TAG_ON_REQUEST -> "לפי בקשה"
        Key.TAG_PAUSED -> "מושהית עד לאישור"
        Key.BACK -> "חזרה"
        Key.REFRESH -> "רענון"
        Key.REFRESHING -> "מרענן קטלוג…"
        Key.SYNC_DONE -> "הרשימה עודכנה"
        Key.SEARCH_HINT -> "חיפוש אפליקציה…"
        Key.VIA_GOOGLE_PLAY -> "דרך Google Play"
        Key.PLAY_FALLBACK_TITLE -> "הורדה מ-Google Play"
        Key.PLAY_FALLBACK_BODY -> "אפליקציה זו אינה זמינה כרגע בשרתים הישירים, ולכן תורד דרך Google Play כשהמסך מכוסה בזמן התהליך.\n\nנדרש חשבון Google מחובר במכשיר."
        Key.PLAY_FALLBACK_NO_ACCOUNT -> "⚠ לא זוהה חשבון Google במכשיר זה. ללא חשבון, Google Play לא יוכל להוריד או לעדכן."
        Key.PLAY_FALLBACK_ACCOUNT_BLOCKED -> "⚠ הוספת חשבונות חסומה במכשיר זה. פנה למנהל אם תתבקש כניסה."
        Key.PLAY_FALLBACK_CONTINUE -> "המשך דרך Google Play"
        Key.PLAY_FALLBACK_ADD_ACCOUNT -> "הוסף חשבון Google"
        Key.CANCEL -> "ביטול"
        Key.SILENT_FAILED_TITLE -> "ההורדה הישירה נכשלה"
        Key.SILENT_FAILED_PLAY_PROMPT -> "האם להמשיך להורדה דרך Google Play? המסך יכוסה בזמן ההורדה ונדרש חשבון Google במכשיר."
        Key.OK -> "הבנתי"
        Key.OPEN_FAILED -> "לא ניתן לפתוח את האפליקציה."
        Key.WIDGET_LABEL -> "חנות"
        Key.MODE_CLOSED -> "סגורה"
        Key.MODE_KOSHER -> "כשר"
        Key.MODE_WORK -> "עבודה"
        Key.MODE_LITE -> "Lite"
        Key.POLICY_HINT -> "אילו אפליקציות המשתמש יכול להתקין מהחנות במכשיר הזה. האפליקציות בכל רמה נקבעות על ידי המנהל בלוח האינטרנט."
        Key.MODE_CLOSED_DETAIL -> "החנות מוסתרת."
        Key.MODE_KOSHER_DETAIL -> "מעט אפליקציות (רמה 1)."
        Key.MODE_WORK_DETAIL -> "יותר אפליקציות: רמה 1 + רמה 2."
        Key.MODE_LITE_DETAIL -> "כל החנות: רמות 1, 2 ו-3."
        Key.BUSY_INSTALLING -> "המתן לסיום ההורדה הנוכחית…"
        Key.QUEUED_FMT -> "בתור #%d"
        Key.ADDED_TO_QUEUE -> "נוסף לתור"
        Key.DOWNLOAD_CANCELLED -> "ההורדה בוטלה"
        Key.CANCEL_ALL_QUEUE_FMT -> "בטל תור (%d)"
        Key.CHECKING_INSTALLED -> "בודק עדכונים לאפליקציות שלך…"
        Key.DOWNLOADING_FMT -> "מוריד %d%%"
        Key.INSTALLING_SYSTEM -> "מתקין במכשיר…"
        Key.HINT_DIRECT_PLAY -> "בחר אפליקציה מאושרת כדי לפתוח את הדף שלה ב-Google Play (ללא תמונות)."
        Key.OPEN_PLAY_STORE_BTN -> "🛍️ פתח את Google Play (ללא תמונות)"
        Key.PLAY_NOT_AVAILABLE -> "Google Play אינה זמינה במכשיר זה."
        Key.UNAUTHORIZED_APP_TITLE -> "אפליקציה לא מאושרת הוסרה"
        Key.UNAUTHORIZED_APP_BODY_FMT -> "%s אינה מאושרת והוסרה. ניתן לראות או לבקש אפליקציות מותרות בחנות."
        Key.SOURCE_LABEL -> "מקור הורדות:"
        Key.SOURCE_SERVERS -> "שרתים (אוטומטי)"
        Key.SOURCE_PLAY -> "Google Play (מאובטח)"
        Key.APP_SOURCE_TITLE -> "מקור הורדה עבור %s"
        Key.APP_SOURCE_INHERIT -> "לפי הגדרה כללית (%s)"
        Key.APP_SOURCE_SERVERS -> "תמיד שרתים (אוטומטי)"
        Key.APP_SOURCE_PLAY -> "תמיד Google Play (מאובטח)"
        Key.CHECK_UPDATE_PLAY -> "בדוק עדכון ב-Google Play"
        Key.TAG_SOURCE_PLAY -> "דרך Google Play"
        Key.TAG_SOURCE_SERVERS -> "דרך שרתים"
        Key.SURGICAL_LOADING -> "פותח דף מאובטח עבור %s…"
        Key.SURGICAL_TAP_INSTALL -> "לחץ על התקנה או עדכון למעלה"
        Key.SURGICAL_SEARCHING -> "מחפש את כפתור ההתקנה…"
        Key.SURGICAL_RETRY -> "נסה שוב"
        Key.SURGICAL_RETURN_STORE -> "חזרה לחנות"
        Key.SURGICAL_SCROLL_DOWN -> "גלול"
        Key.SURGICAL_AUTH_HINT -> "התחבר לחשבון Google שלך כדי להמשיך"
        Key.SURGICAL_CANCEL_FAILED -> "ההתקנה בוטלה"
    }
}
