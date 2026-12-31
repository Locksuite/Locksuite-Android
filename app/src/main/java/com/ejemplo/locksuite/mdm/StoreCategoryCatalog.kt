package com.ejemplo.locksuite.mdm

/**
 * Catálogo puro en Kotlin de categorías para habilitar o deshabilitar grupos enteros de apps
 * con un solo toque desde la pantalla de Tienda / Bloques de apps.
 *
 * No reemplaza el catálogo dinámico de Firebase (`PlayStoreManager`): aporta metadatos de
 * categoría y la lista de las 9 apps de Argentina para que el toggle por categoría funcione
 * incluso sin conexión ni cambios en la base de datos.
 */
object StoreCategoryCatalog {

    enum class StoreCategory(
        val id: String,
        val labelEs: String,
        val labelEn: String,
        val labelHe: String
    ) {
        TRANSPORT("transport", "Transporte y mapas", "Transport & Maps", "תחבורה ומפות"),
        BANKING("banking", "Bancos y pagos", "Banking & Payments", "בנקים ותשלומים"),
        HEALTH("health", "Salud", "Health", "בריאות"),
        GOVERNMENT("government", "Gobierno y emergencias", "Government & Alerts", "ממשלה וחירום"),
        JEWISH("jewish", "Judaísmo y Torá", "Jewish & Torah", "יהדות ותורה"),
        UTILITIES("utilities", "Utilidades", "Utilities", "כלים"),
        WORK("work", "Trabajo y oficina", "Work & Office", "עבודה ומשרד"),
        MEDIA("media", "Música y audio", "Music & Audio", "מוזיקה ושמע"),
        MESSAGING("messaging", "Mensajería y correo", "Messaging & Mail", "הודעות ודוא״ל"),
        ARGENTINA("argentina", "Argentina", "Argentina", "ארגנטינה"),
        OTHER("other", "Otras", "Other", "אחרות")
    }

    data class KnownAppMeta(
        val packageName: String,
        val defaultLabel: String,
        val category: StoreCategory,
        val defaultAccess: String = PlayStoreCatalog.ACCESS_FULL
    )

    val ARGENTINA_APPS: List<KnownAppMeta> = listOf(
        KnownAppMeta("com.beatmobile.ak", "Ajdut Kosher", StoreCategory.ARGENTINA),
        KnownAppMeta("ar.vaad.catalogo.app", "Iahadut HaTorah", StoreCategory.ARGENTINA),
        KnownAppMeta("com.didiglobal.passenger", "DiDi", StoreCategory.ARGENTINA, PlayStoreCatalog.ACCESS_NO_WEB),
        KnownAppMeta("com.mercadopago.wallet", "Mercado Pago", StoreCategory.ARGENTINA),
        KnownAppMeta("ar.com.bancar.uala", "Ualá", StoreCategory.ARGENTINA),
        KnownAppMeta("ar.com.personalpay", "Personal Pay", StoreCategory.ARGENTINA),
        KnownAppMeta("com.brubank", "Brubank", StoreCategory.ARGENTINA),
        KnownAppMeta("com.mosync.app_Banco_Galicia", "Banco Galicia", StoreCategory.ARGENTINA),
        KnownAppMeta("ar.com.santander.rio.mbanking", "Santander", StoreCategory.ARGENTINA)
    )

    private val RAW_KNOWN_APPS: List<KnownAppMeta> = ARGENTINA_APPS + listOf(
        // Transporte y mapas
        KnownAppMeta("com.waze", "Waze", StoreCategory.TRANSPORT, PlayStoreCatalog.ACCESS_NO_WEB),
        KnownAppMeta("com.ubercab", "Uber", StoreCategory.TRANSPORT),
        KnownAppMeta("com.tranzmate", "Moovit", StoreCategory.TRANSPORT),
        KnownAppMeta("com.unicell.pangoandroid", "Pango", StoreCategory.TRANSPORT),
        KnownAppMeta("com.thetransitapp.droid", "Transit", StoreCategory.TRANSPORT),
        KnownAppMeta("com.pcentra.ravkavonlinemobile", "Rav-Kav Online", StoreCategory.TRANSPORT),
        KnownAppMeta("co.hopon.client", "HopOn Rav-Pass", StoreCategory.TRANSPORT),
        KnownAppMeta("com.gettaxi.android", "Gett", StoreCategory.TRANSPORT),
        KnownAppMeta("air.com.cellogroup.Cellopark", "Cello", StoreCategory.TRANSPORT),
        KnownAppMeta("com.moblin.israeltrain", "Israel Railways", StoreCategory.TRANSPORT),
        KnownAppMeta("com.google.android.apps.maps", "Google Maps", StoreCategory.TRANSPORT),
        KnownAppMeta("com.locksuite.maps", "Mapas sin internet", StoreCategory.TRANSPORT),

        // Judaísmo y Torá
        KnownAppMeta("tfilon.tfilon", "Siddur Tfilon", StoreCategory.JEWISH),
        KnownAppMeta("com.lionscribe.hebdate", "HebDate", StoreCategory.JEWISH),
        KnownAppMeta("net.sf.times", "Zmanim", StoreCategory.JEWISH),
        KnownAppMeta("org.chabad.tehillim", "Tehillim", StoreCategory.JEWISH),
        KnownAppMeta("org.sefaria.sefaria", "Sefaria", StoreCategory.JEWISH),

        // Utilidades
        KnownAppMeta("org.breezyweather", "Breezy Weather", StoreCategory.UTILITIES),
        KnownAppMeta("com.gitlab.mudlej.MjPdfReader", "MJ PDF Reader", StoreCategory.UTILITIES),
        KnownAppMeta("com.google.android.inputmethod.latin", "Gboard", StoreCategory.UTILITIES),
        KnownAppMeta("ru.zdevs.zarchiver", "ZArchiver", StoreCategory.UTILITIES),
        KnownAppMeta("com.google.android.apps.translate", "Google Translate", StoreCategory.UTILITIES),
        KnownAppMeta("com.google.android.keep", "Google Keep", StoreCategory.UTILITIES),
        KnownAppMeta("com.google.android.apps.adm", "Google Find Hub", StoreCategory.UTILITIES),
        KnownAppMeta("com.google.android.calendar", "Google Calendar", StoreCategory.UTILITIES),
        KnownAppMeta("com.google.android.contacts", "Google Contacts", StoreCategory.UTILITIES),
        KnownAppMeta("com.google.android.projection.gearhead", "Android Auto", StoreCategory.UTILITIES),
        KnownAppMeta("com.duokan.phone.remotecontroller", "Mi Remote", StoreCategory.UTILITIES),
        KnownAppMeta("com.google.android.apps.walletnfcrel", "Google Wallet", StoreCategory.UTILITIES),
        KnownAppMeta("com.google.android.apps.authenticator2", "Google Authenticator", StoreCategory.UTILITIES),
        KnownAppMeta("com.azure.authenticator", "Microsoft Authenticator", StoreCategory.UTILITIES),
        KnownAppMeta("com.akylas.documentscanner", "OSS Document Scanner", StoreCategory.UTILITIES),
        KnownAppMeta("org.fossify.voicerecorder", "Fossify Voice Recorder", StoreCategory.UTILITIES),
        KnownAppMeta("org.fossify.notes", "Fossify Notes", StoreCategory.UTILITIES),

        // Bancos y pagos
        KnownAppMeta("com.playdigital.modo", "MODO", StoreCategory.BANKING),
        KnownAppMeta("com.bnhp.payments.paymentsapp", "bit", StoreCategory.BANKING),
        KnownAppMeta("com.payboxapp", "PayBox", StoreCategory.BANKING),
        KnownAppMeta("com.pepper.ldb", "Pepper", StoreCategory.BANKING),
        KnownAppMeta("com.ideomobile.hapoalim", "Bank Hapoalim", StoreCategory.BANKING),
        KnownAppMeta("com.leumi.leumiwallet", "Bank Leumi", StoreCategory.BANKING),
        KnownAppMeta("com.ideomobile.discount", "Discount Bank", StoreCategory.BANKING),
        KnownAppMeta("com.MizrahiTefahot.nh", "Mizrahi-Tefahot", StoreCategory.BANKING),
        KnownAppMeta("com.fibi.nativeapp", "First International", StoreCategory.BANKING),
        KnownAppMeta("com.ideomobile.mercantile", "Mercantile", StoreCategory.BANKING),
        KnownAppMeta("il.co.yahav.mobbanking", "Bank Yahav", StoreCategory.BANKING),
        KnownAppMeta("com.ubank.nativeapp", "UBank", StoreCategory.BANKING),
        KnownAppMeta("com.masad.nativeapp", "Bank Massad", StoreCategory.BANKING),
        KnownAppMeta("com.ideomobile.leumicard", "Max", StoreCategory.BANKING),
        KnownAppMeta("com.isracard.hatavot", "Isracard", StoreCategory.BANKING),
        KnownAppMeta("com.onoapps.cal4u", "Cal4U", StoreCategory.BANKING),

        // Salud
        KnownAppMeta("clalit.android", "Clalit", StoreCategory.HEALTH),
        KnownAppMeta("com.ideomobile.maccabi", "Maccabi", StoreCategory.HEALTH),
        KnownAppMeta("org.meuhedet.android", "Meuhedet", StoreCategory.HEALTH),
        KnownAppMeta("leumit.mobile", "Leumit", StoreCategory.HEALTH),

        // Gobierno y emergencias
        KnownAppMeta("com.alert.meserhadash", "Home Front Command", StoreCategory.GOVERNMENT),
        KnownAppMeta("com.israelpost.israelpost", "Israel Post", StoreCategory.GOVERNMENT),
        KnownAppMeta("com.govil.mygov", "MyGov (gov.il)", StoreCategory.GOVERNMENT),

        // Trabajo y oficina
        KnownAppMeta("com.google.android.apps.docs", "Google Drive", StoreCategory.WORK),
        KnownAppMeta("com.google.android.apps.docs.editors.docs", "Google Docs", StoreCategory.WORK),
        KnownAppMeta("com.google.android.apps.docs.editors.sheets", "Google Sheets", StoreCategory.WORK),
        KnownAppMeta("com.google.android.apps.docs.editors.slides", "Google Slides", StoreCategory.WORK),
        KnownAppMeta("com.microsoft.office.officehubrow", "Microsoft 365", StoreCategory.WORK),
        KnownAppMeta("com.adobe.reader", "Adobe Acrobat", StoreCategory.WORK),
        KnownAppMeta("com.dropbox.android", "Dropbox", StoreCategory.WORK),
        KnownAppMeta("com.anydesk.anydeskandroid", "AnyDesk", StoreCategory.WORK),
        KnownAppMeta("com.tuya.smartlife", "Smart Life", StoreCategory.WORK),
        KnownAppMeta("com.google.android.apps.chromecast.app", "Google Home", StoreCategory.WORK),

        // Música y audio
        KnownAppMeta("in.krosbits.musicolet", "Musicolet", StoreCategory.MEDIA),
        KnownAppMeta("fm.jewishmusic.application", "Zing", StoreCategory.MEDIA),
        KnownAppMeta("com.lomdaat.apps.music", "Jusic", StoreCategory.MEDIA),
        KnownAppMeta("app.tfs.music", "24Six Music", StoreCategory.MEDIA),
        KnownAppMeta("de.ph1b.audiobook", "Voice Audiobook Player", StoreCategory.MEDIA),
        KnownAppMeta("com.rhmsoft.pulsar", "Pulsar Music Player", StoreCategory.MEDIA),
        KnownAppMeta("org.videolan.vlc", "VLC", StoreCategory.MEDIA),
        KnownAppMeta("com.shazam.android", "Shazam", StoreCategory.MEDIA),

        // Mensajería y correo
        KnownAppMeta("com.whatsapp", "WhatsApp", StoreCategory.MESSAGING),
        KnownAppMeta("com.whatsapp.w4b", "WhatsApp Business", StoreCategory.MESSAGING),
        KnownAppMeta("com.google.android.gm", "Gmail", StoreCategory.MESSAGING),
        KnownAppMeta("com.google.android.apps.dynamite", "Google Chat", StoreCategory.MESSAGING),
        KnownAppMeta("com.google.android.apps.tachyon", "Google Meet", StoreCategory.MESSAGING),
        KnownAppMeta("com.google.android.apps.meetings", "Google Meet", StoreCategory.MESSAGING),
        KnownAppMeta("com.microsoft.office.outlook", "Microsoft Outlook", StoreCategory.MESSAGING),
        KnownAppMeta("com.fsck.k9", "Thunderbird / K-9 Mail", StoreCategory.MESSAGING),
        KnownAppMeta("org.thoughtcrime.securesms", "Signal", StoreCategory.MESSAGING),
        KnownAppMeta("us.zoom.videomeetings", "Zoom", StoreCategory.MESSAGING),
        KnownAppMeta("com.microsoft.teams", "Microsoft Teams", StoreCategory.MESSAGING),
        KnownAppMeta("com.Slack", "Slack", StoreCategory.MESSAGING)
    )

    val KNOWN_APPS: List<KnownAppMeta> = RAW_KNOWN_APPS.distinctBy { it.packageName }

    private val META_BY_PKG: Map<String, KnownAppMeta> = KNOWN_APPS.associateBy { it.packageName }

    fun metaOf(packageName: String): KnownAppMeta? = META_BY_PKG[packageName]

    fun categoryOf(packageName: String): StoreCategory =
        META_BY_PKG[packageName]?.category ?: StoreCategory.OTHER

    fun packagesInCategory(
        category: StoreCategory,
        extraCatalog: List<PlayStoreCatalog.StoreApp> = emptyList()
    ): Set<String> {
        val out = LinkedHashSet<String>()
        for (meta in KNOWN_APPS) {
            if (meta.category == category) out.add(meta.packageName)
        }
        for (app in extraCatalog) {
            if (categoryOf(app.packageName) == category) {
                out.add(app.packageName)
            }
        }
        out.removeAll(PlayStoreCatalog.NEVER_OFFERED)
        out.removeAll { !PlayStoreCatalog.isValidPackageName(it) }
        return out
    }

    fun labelFor(category: StoreCategory, langCode: String): String = when (langCode.lowercase().take(2)) {
        "he", "iw" -> category.labelHe
        "en" -> category.labelEn
        else -> category.labelEs
    }
}
