/* =========================================================================
   LockSuite Preset Catalog (UMD: window.LockSuiteCatalog / module.exports)
   Exact parity with EnrollmentProfiles.kt, PlayStoreCatalog.kt, and
   StoreCategoryCatalog.kt (including all 9 Argentina apps).
   ========================================================================= */
(function (root, factory) {
  if (typeof module === "object" && module.exports) {
    module.exports = factory();
  } else {
    root.LockSuiteCatalog = factory();
  }
})(typeof self !== "undefined" ? self : this, function () {
  "use strict";

  var MAX_EXTRAS = 100;
  var MAX_LABEL_CHARS = 60;

  var NEVER_OFFERED = [
    "com.ejemplo.locksuite",
    "com.android.vending",
    "com.google.android.gms",
    "com.google.android.gsf",
    "com.android.settings",
    "com.android.packageinstaller",
    "com.google.android.packageinstaller",
    "com.google.android.permissioncontroller",
    "com.android.providers.downloads",
    "com.google.android.apps.work.clouddpc"
  ];

  var STORE_MODES = [
    { id: "cerrada", es: "Cerrada", en: "Closed", he: "סגורה", descEs: "Sin tienda de apps visible.", descEn: "Store hidden and closed.", descHe: "חנות האפליקציות סגורה." },
    { id: "kosher", es: "Kosher (Nivel 1)", en: "Kosher (Tier 1)", he: "כשר (רמה 1)", descEs: "Solo apps kosher esenciales.", descEn: "Essential kosher apps only.", descHe: "אפליקציות כשרות בסיסיות בלבד." },
    { id: "trabajo", es: "Trabajo (Niveles 1–2)", en: "Work (Tiers 1–2)", he: "עבודה (רמות 1–2)", descEs: "Kosher + apps de trabajo y bancos.", descEn: "Kosher + work and banking apps.", descHe: "כשר + עבודה ובנקים." },
    { id: "lite", es: "Lite (Niveles 1–3)", en: "Lite (Tiers 1–3)", he: "לייט (רמות 1–3)", descEs: "Catálogo completo aprobado.", descEn: "Full approved catalog.", descHe: "הקטלוג המאושר המלא." }
  ];

  var CATEGORIES = [
    { id: "argentina", es: "Argentina", en: "Argentina", he: "ארגנטינה" },
    { id: "transport", es: "Transporte y mapas", en: "Transport & Maps", he: "תחבורה ומפות" },
    { id: "banking", es: "Bancos y pagos", en: "Banking & Payments", he: "בנקים ותשלומים" },
    { id: "jewish", es: "Judaísmo y Torá", en: "Jewish & Torah", he: "יהדות ותורה" },
    { id: "messaging", es: "Mensajería y correo", en: "Messaging & Mail", he: "הודעות ודוא״ל" },
    { id: "work", es: "Trabajo y oficina", en: "Work & Office", he: "עבודה ומשרד" },
    { id: "utilities", es: "Utilidades", en: "Utilities", he: "כלים" },
    { id: "health", es: "Salud", en: "Health", he: "בריאות" },
    { id: "government", es: "Gobierno y emergencias", en: "Government & Alerts", he: "ממשלה וחירום" },
    { id: "media", es: "Música y audio", en: "Music & Audio", he: "מוזיקה ושמע" }
  ];

  var CATALOG = [
    // Argentina (all 9)
    { packageName: "com.beatmobile.ak", label: "Ajdut Kosher", category: "argentina", tier: 1, access: "full" },
    { packageName: "ar.vaad.catalogo.app", label: "Iahadut HaTorah", category: "argentina", tier: 1, access: "full" },
    { packageName: "com.didiglobal.passenger", label: "DiDi", category: "argentina", tier: 2, access: "noweb" },
    { packageName: "com.mercadopago.wallet", label: "Mercado Pago", category: "argentina", tier: 2, access: "full" },
    { packageName: "ar.com.bancar.uala", label: "Ualá", category: "argentina", tier: 2, access: "full" },
    { packageName: "ar.com.personalpay", label: "Personal Pay", category: "argentina", tier: 2, access: "full" },
    { packageName: "com.brubank", label: "Brubank", category: "argentina", tier: 2, access: "full" },
    { packageName: "com.mosync.app_Banco_Galicia", label: "Banco Galicia", category: "argentina", tier: 2, access: "full" },
    { packageName: "ar.com.santander.rio.mbanking", label: "Santander", category: "argentina", tier: 2, access: "full" },

    // Transport & Maps
    { packageName: "com.waze", label: "Waze", category: "transport", tier: 1, access: "noweb" },
    { packageName: "com.ubercab", label: "Uber", category: "transport", tier: 2, access: "full" },
    { packageName: "com.tranzmate", label: "Moovit", category: "transport", tier: 1, access: "full" },
    { packageName: "com.unicell.pangoandroid", label: "Pango", category: "transport", tier: 2, access: "full" },
    { packageName: "com.thetransitapp.droid", label: "Transit", category: "transport", tier: 2, access: "full" },
    { packageName: "com.pcentra.ravkavonlinemobile", label: "Rav-Kav Online", category: "transport", tier: 2, access: "full" },
    { packageName: "co.hopon.client", label: "HopOn Rav-Pass", category: "transport", tier: 2, access: "full" },
    { packageName: "com.gettaxi.android", label: "Gett", category: "transport", tier: 2, access: "full" },
    { packageName: "air.com.cellogroup.Cellopark", label: "Cello", category: "transport", tier: 2, access: "full" },
    { packageName: "com.moblin.israeltrain", label: "Israel Railways", category: "transport", tier: 2, access: "full" },
    { packageName: "com.google.android.apps.maps", label: "Google Maps", category: "transport", tier: 2, access: "full" },
    { packageName: "com.locksuite.maps", label: "Mapas sin internet", category: "transport", tier: 1, access: "full" },

    // Jewish & Torah
    { packageName: "tfilon.tfilon", label: "Siddur Tfilon", category: "jewish", tier: 1, access: "full" },
    { packageName: "com.lionscribe.hebdate", label: "HebDate", category: "jewish", tier: 1, access: "full" },
    { packageName: "net.sf.times", label: "Zmanim", category: "jewish", tier: 1, access: "full" },
    { packageName: "org.chabad.tehillim", label: "Tehillim", category: "jewish", tier: 1, access: "full" },
    { packageName: "org.sefaria.sefaria", label: "Sefaria", category: "jewish", tier: 1, access: "full" },

    // Banking & Payments
    { packageName: "com.playdigital.modo", label: "MODO", category: "banking", tier: 2, access: "full" },
    { packageName: "com.bnhp.payments.paymentsapp", label: "bit", category: "banking", tier: 2, access: "full" },
    { packageName: "com.payboxapp", label: "PayBox", category: "banking", tier: 2, access: "full" },
    { packageName: "com.pepper.ldb", label: "Pepper", category: "banking", tier: 2, access: "full" },
    { packageName: "com.ideomobile.hapoalim", label: "Bank Hapoalim", category: "banking", tier: 2, access: "full" },
    { packageName: "com.leumi.leumiwallet", label: "Bank Leumi", category: "banking", tier: 2, access: "full" },
    { packageName: "com.ideomobile.discount", label: "Discount Bank", category: "banking", tier: 2, access: "full" },
    { packageName: "com.MizrahiTefahot.nh", label: "Mizrahi-Tefahot", category: "banking", tier: 2, access: "full" },
    { packageName: "com.fibi.nativeapp", label: "First International", category: "banking", tier: 2, access: "full" },
    { packageName: "com.ideomobile.mercantile", label: "Mercantile", category: "banking", tier: 2, access: "full" },
    { packageName: "il.co.yahav.mobbanking", label: "Bank Yahav", category: "banking", tier: 2, access: "full" },
    { packageName: "com.ubank.nativeapp", label: "UBank", category: "banking", tier: 2, access: "full" },
    { packageName: "com.masad.nativeapp", label: "Bank Massad", category: "banking", tier: 2, access: "full" },
    { packageName: "com.ideomobile.leumicard", label: "Max", category: "banking", tier: 2, access: "full" },
    { packageName: "com.isracard.hatavot", label: "Isracard", category: "banking", tier: 2, access: "full" },
    { packageName: "com.onoapps.cal4u", label: "Cal4U", category: "banking", tier: 2, access: "full" },

    // Health
    { packageName: "clalit.android", label: "Clalit", category: "health", tier: 2, access: "full" },
    { packageName: "com.ideomobile.maccabi", label: "Maccabi", category: "health", tier: 2, access: "full" },
    { packageName: "org.meuhedet.android", label: "Meuhedet", category: "health", tier: 2, access: "full" },
    { packageName: "leumit.mobile", label: "Leumit", category: "health", tier: 2, access: "full" },

    // Government
    { packageName: "com.alert.meserhadash", label: "Home Front Command", category: "government", tier: 1, access: "full" },
    { packageName: "com.israelpost.israelpost", label: "Israel Post", category: "government", tier: 2, access: "full" },
    { packageName: "com.govil.mygov", label: "MyGov (gov.il)", category: "government", tier: 2, access: "full" },

    // Utilities
    { packageName: "org.breezyweather", label: "Breezy Weather", category: "utilities", tier: 2, access: "full" },
    { packageName: "com.gitlab.mudlej.MjPdfReader", label: "MJ PDF Reader", category: "utilities", tier: 1, access: "full" },
    { packageName: "com.google.android.inputmethod.latin", label: "Gboard", category: "utilities", tier: 1, access: "full" },
    { packageName: "ru.zdevs.zarchiver", label: "ZArchiver", category: "utilities", tier: 2, access: "full" },
    { packageName: "com.google.android.apps.translate", label: "Google Translate", category: "utilities", tier: 2, access: "full" },
    { packageName: "com.google.android.keep", label: "Google Keep", category: "utilities", tier: 2, access: "full" },
    { packageName: "com.google.android.apps.adm", label: "Google Find Hub", category: "utilities", tier: 2, access: "full" },
    { packageName: "com.google.android.calendar", label: "Google Calendar", category: "utilities", tier: 1, access: "full" },
    { packageName: "com.google.android.contacts", label: "Google Contacts", category: "utilities", tier: 1, access: "full" },
    { packageName: "com.google.android.projection.gearhead", label: "Android Auto", category: "utilities", tier: 2, access: "full" },
    { packageName: "com.duokan.phone.remotecontroller", label: "Mi Remote", category: "utilities", tier: 3, access: "full" },
    { packageName: "com.google.android.apps.walletnfcrel", label: "Google Wallet", category: "utilities", tier: 2, access: "full" },
    { packageName: "com.google.android.apps.authenticator2", label: "Google Authenticator", category: "utilities", tier: 1, access: "full" },
    { packageName: "com.azure.authenticator", label: "Microsoft Authenticator", category: "utilities", tier: 2, access: "full" },
    { packageName: "com.akylas.documentscanner", label: "OSS Document Scanner", category: "utilities", tier: 2, access: "full" },
    { packageName: "org.fossify.voicerecorder", label: "Fossify Voice Recorder", category: "utilities", tier: 1, access: "full" },
    { packageName: "org.fossify.notes", label: "Fossify Notes", category: "utilities", tier: 1, access: "full" },

    // Work & Office
    { packageName: "com.google.android.apps.docs", label: "Google Drive", category: "work", tier: 2, access: "full" },
    { packageName: "com.google.android.apps.docs.editors.docs", label: "Google Docs", category: "work", tier: 2, access: "full" },
    { packageName: "com.google.android.apps.docs.editors.sheets", label: "Google Sheets", category: "work", tier: 2, access: "full" },
    { packageName: "com.google.android.apps.docs.editors.slides", label: "Google Slides", category: "work", tier: 2, access: "full" },
    { packageName: "com.microsoft.office.officehubrow", label: "Microsoft 365", category: "work", tier: 2, access: "full" },
    { packageName: "com.adobe.reader", label: "Adobe Acrobat", category: "work", tier: 2, access: "full" },
    { packageName: "com.dropbox.android", label: "Dropbox", category: "work", tier: 2, access: "full" },
    { packageName: "com.anydesk.anydeskandroid", label: "AnyDesk", category: "work", tier: 3, access: "full" },
    { packageName: "com.tuya.smartlife", label: "Smart Life", category: "work", tier: 3, access: "full" },
    { packageName: "com.google.android.apps.chromecast.app", label: "Google Home", category: "work", tier: 3, access: "full" },

    // Media
    { packageName: "in.krosbits.musicolet", label: "Musicolet", category: "media", tier: 1, access: "full" },
    { packageName: "fm.jewishmusic.application", label: "Zing", category: "media", tier: 1, access: "full" },
    { packageName: "com.lomdaat.apps.music", label: "Jusic", category: "media", tier: 1, access: "full" },
    { packageName: "app.tfs.music", label: "24Six Music", category: "media", tier: 2, access: "full" },
    { packageName: "de.ph1b.audiobook", label: "Voice Audiobook Player", category: "media", tier: 2, access: "full" },
    { packageName: "com.rhmsoft.pulsar", label: "Pulsar Music Player", category: "media", tier: 2, access: "full" },
    { packageName: "org.videolan.vlc", label: "VLC", category: "media", tier: 3, access: "full" },
    { packageName: "com.shazam.android", label: "Shazam", category: "media", tier: 3, access: "full" },

    // Messaging & Mail
    { packageName: "com.whatsapp", label: "WhatsApp", category: "messaging", tier: 1, access: "full" },
    { packageName: "com.whatsapp.w4b", label: "WhatsApp Business", category: "messaging", tier: 2, access: "full" },
    { packageName: "com.google.android.gm", label: "Gmail", category: "messaging", tier: 2, access: "full" },
    { packageName: "com.google.android.apps.dynamite", label: "Google Chat", category: "messaging", tier: 2, access: "full" },
    { packageName: "com.google.android.apps.tachyon", label: "Google Meet", category: "messaging", tier: 2, access: "full" },
    { packageName: "com.google.android.apps.meetings", label: "Google Meet (alt)", category: "messaging", tier: 2, access: "full" },
    { packageName: "com.microsoft.office.outlook", label: "Microsoft Outlook", category: "messaging", tier: 2, access: "full" },
    { packageName: "com.fsck.k9", label: "Thunderbird / K-9 Mail", category: "messaging", tier: 2, access: "full" },
    { packageName: "org.thoughtcrime.securesms", label: "Signal", category: "messaging", tier: 3, access: "full" },
    { packageName: "us.zoom.videomeetings", label: "Zoom", category: "messaging", tier: 2, access: "full" },
    { packageName: "com.microsoft.teams", label: "Microsoft Teams", category: "messaging", tier: 2, access: "full" },
    { packageName: "com.Slack", label: "Slack", category: "messaging", tier: 2, access: "full" }
  ];

  var CATALOG_BY_PKG = {};
  CATALOG.forEach(function (item) { CATALOG_BY_PKG[item.packageName] = item; });

  // Exact EnrollmentProfiles.kt ANTI_TAMPER / UNIFIED / BASE maps
  var ANTI_TAMPER_RESTRICTIONS = {
    no_factory_reset: true,
    no_safe_boot: true,
    no_debugging_features: true,
    no_uninstall_apps: false,
    no_user_switch: true,
    no_config_vpn: true
  };

  var UNIFIED_RESTRICTIONS = Object.assign({}, ANTI_TAMPER_RESTRICTIONS, {
    no_install_apps: true,
    no_install_unknown_sources: true,
    no_config_private_dns: true,
    no_content_capture: true,
    no_assist_content: true,
    no_add_clone_profile: true,
    no_add_private_space: true,
    no_config_tethering: false,
    no_wallpaper: false,
    no_config_locale: false,
    no_modify_accounts: false,
    no_control_apps: false,
    no_physical_media: false
  });

  var BASE_RESTRICTIONS = Object.assign({}, ANTI_TAMPER_RESTRICTIONS, {
    no_add_clone_profile: false,
    no_add_private_space: false
  });

  var UNIFIED_SWITCHES = {
    playStoreAppBlocked: true,
    playStoreAccessibilityBlocked: true,
    playStoreOpenNoImages: false,
    classicStoreEnabled: false,
    adBlockingEnabled: true,
    hageziDohBypassBlocked: true,
    hageziNsfwBlocked: true,
    hageziGamblingFakeBlocked: true,
    chromePolicyEnabled: true,
    chromeWhitelistOnly: false,
    gifsBlocked: true,
    mapsImagesBlocked: true,
    assistantBlocked: true,
    whatsappMediaStrictBlocked: false,
    whatsappMediaBalancedBlocked: false,
    whatsappGroupLinksBlocked: false,
    whatsappExternalVideoBlocked: false,
    spotifyImagesBlocked: false,
    mercadoLibreClipsBlocked: true,
    sheinImagesBlocked: false,
    aliExpressImagesBlocked: false,
    cookidooImagesBlocked: false,
    zonapropImagesBlocked: false,
    myheritageImagesBlocked: false,
    safeShoppingEnabled: false,
    safeShoppingMercadoLibre: false,
    safeShoppingShein: false,
    safeShoppingAliExpress: false,
    safeShoppingAmazon: false,
    safeShoppingAirbnb: false,
    safeShoppingBooking: false,
    whatsappBlockStatus: true,
    whatsappBlockChannels: true,
    mercadoPagoBlockOffersAccessibility: true,
    mercadoPagoBlockOffersVpn: true,
    blockMlInMp: true,
    blockPopularNonKosher: true,
    googleAccountWebBlocked: true,
    googleAccountBlockStrict: false,
    captivePortalGuard: true,
    captivePortalCoverImages: true,
    contactPhotoPickerBlocked: true,
    geminiMessagesBlocked: true,
    santanderBlocked: true,
    kosherLauncherEnabled: false,
    hideSuspendedApps: true,
    accessibilityProtection: true,
    accBounceSettings: true,
    accNag: true,
    bootGateEnabled: true,
    bootGateWaitAccessibility: true,
    accSuspendAll: true,
    kioskLockTask: false,
    nokiaKeypadMode: false,
    nokiaTouchEnabled: true,
    internetBlocked: false,
    cameraDisabled: false,
    screenCaptureBlocked: false,
    statusBarDisabled: false,
    persistentNotificationsEnabled: false,
    watermarkEnabled: false,
    keyguardDisabled: false,
    iabFinderEnabled: true,
    iabFinderSimulation: false
  };

  var BASE_SWITCHES = {
    playStoreAppBlocked: false,
    playStoreAccessibilityBlocked: false,
    playStoreOpenNoImages: false,
    classicStoreEnabled: false,
    accessibilityProtection: true,
    hageziDohBypassBlocked: false,
    hageziNsfwBlocked: false,
    hageziGamblingFakeBlocked: false,
    chromePolicyEnabled: false,
    chromeWhitelistOnly: false,
    mapsImagesBlocked: true,
    assistantBlocked: false,
    whatsappMediaStrictBlocked: false,
    whatsappMediaBalancedBlocked: false,
    whatsappGroupLinksBlocked: false,
    whatsappExternalVideoBlocked: false,
    spotifyImagesBlocked: false,
    mercadoLibreClipsBlocked: false,
    sheinImagesBlocked: false,
    aliExpressImagesBlocked: false,
    cookidooImagesBlocked: false,
    zonapropImagesBlocked: false,
    myheritageImagesBlocked: false,
    safeShoppingEnabled: false,
    safeShoppingMercadoLibre: false,
    safeShoppingShein: false,
    safeShoppingAliExpress: false,
    safeShoppingAmazon: false,
    safeShoppingAirbnb: false,
    safeShoppingBooking: false,
    watermarkEnabled: false,
    geminiMessagesBlocked: true,
    santanderBlocked: true,
    bootGateEnabled: true,
    captivePortalGuard: true,
    captivePortalCoverImages: true,
    internetBlocked: false,
    accSuspendAll: false,
    kioskLockTask: false,
    nokiaKeypadMode: false,
    nokiaTouchEnabled: true,
    statusBarDisabled: false,
    persistentNotificationsEnabled: false,
    keyguardDisabled: false,
    iabFinderEnabled: false,
    iabFinderSimulation: true
  };

  var PROFILES = [
    {
      id: "trabajo",
      recommended: true,
      es: "Nivel 2 — Trabajo",
      en: "Level 2 — Work",
      he: "רמה 2 — עבודה",
      descEs: "Protecciones unificadas + WebView Estándar + Tienda en modo trabajo (niveles 1 y 2).",
      descEn: "Unified protections + Standard WebView + Work Store (tiers 1 & 2).",
      descHe: "הגנות מאוחדות + סינון WebView רגיל + חנות עבודה (רמות 1 ו-2).",
      storeMode: "trabajo",
      iabMode: "standard",
      restrictions: UNIFIED_RESTRICTIONS,
      switches: UNIFIED_SWITCHES
    },
    {
      id: "kosher_estricto",
      es: "Nivel 1 — Kosher estricto",
      en: "Level 1 — Strict Kosher",
      he: "רמה 1 — כשר מחמיר",
      descEs: "Protecciones unificadas + Tienda Play solo nivel kosher (nivel 1).",
      descEn: "Unified protections + Play Store kosher tier only (tier 1).",
      descHe: "הגנות מאוחדות + חנות כשרה בלבד (רמה 1).",
      storeMode: "kosher",
      iabMode: "standard",
      restrictions: UNIFIED_RESTRICTIONS,
      switches: UNIFIED_SWITCHES
    },
    {
      id: "lite",
      es: "Nivel 6 — Lite",
      en: "Level 6 — Lite",
      he: "רמה 6 — לייט",
      descEs: "Protecciones unificadas + Tienda Play abierta completa (niveles 1, 2 y 3).",
      descEn: "Unified protections + Full approved Play Store (tiers 1, 2 & 3).",
      descHe: "הגנות מאוחדות + חנות מלאה מאושרת (רמות 1, 2 ו-3).",
      storeMode: "lite",
      iabMode: "standard",
      restrictions: UNIFIED_RESTRICTIONS,
      switches: UNIFIED_SWITCHES
    },
    {
      id: "solo_llamadas",
      es: "Nivel 5 — Solo llamadas",
      en: "Level 5 — Calls Only",
      he: "רמה 5 — שיחות בלבד",
      descEs: "Máximo cierre: WebView Estricto y Tienda Play cerrada.",
      descEn: "Maximum lockdown: Strict WebView and closed Play Store.",
      descHe: "חסימה מרבית: WebView מחמיר וחנות סגורה.",
      storeMode: "cerrada",
      iabMode: "strict",
      restrictions: UNIFIED_RESTRICTIONS,
      switches: UNIFIED_SWITCHES
    },
    {
      id: "base_minima",
      es: "Nivel 3 — Base mínima",
      en: "Level 3 — Minimal Base",
      he: "רמה 3 — בסיס מינימלי",
      descEs: "Solo piso anti-manipulación (diagnóstico, sin filtros de contenido).",
      descEn: "Anti-tamper floor only (diagnostics, no content filters).",
      descHe: "אנטי-חבלה בסיסי בלבד (לאבחון, ללא מסנני תוכן).",
      storeMode: "cerrada",
      iabMode: "standard",
      restrictions: BASE_RESTRICTIONS,
      switches: BASE_SWITCHES
    }
  ];

  var PROFILES_BY_ID = {};
  PROFILES.forEach(function (p) { PROFILES_BY_ID[p.id] = p; });

  function canonicalProfileId(id) {
    return PROFILES_BY_ID[id] ? id : "trabajo";
  }

  function canonicalStoreMode(mode) {
    if (mode === "cerrada" || mode === "kosher" || mode === "trabajo" || mode === "lite") return mode;
    return "trabajo";
  }

  function maxTierForMode(mode) {
    switch (canonicalStoreMode(mode)) {
      case "kosher": return 1;
      case "trabajo": return 2;
      case "lite": return 3;
      default: return 0;
    }
  }

  function isAppInModeDefault(app, mode) {
    var max = maxTierForMode(mode);
    return max > 0 && app.tier >= 1 && app.tier <= max;
  }

  function isNeverOffered(pkg) {
    return NEVER_OFFERED.indexOf(String(pkg || "").trim()) >= 0;
  }

  return {
    MAX_EXTRAS: MAX_EXTRAS,
    MAX_LABEL_CHARS: MAX_LABEL_CHARS,
    NEVER_OFFERED: NEVER_OFFERED,
    STORE_MODES: STORE_MODES,
    CATEGORIES: CATEGORIES,
    CATALOG: CATALOG,
    CATALOG_BY_PKG: CATALOG_BY_PKG,
    PROFILES: PROFILES,
    PROFILES_BY_ID: PROFILES_BY_ID,
    canonicalProfileId: canonicalProfileId,
    canonicalStoreMode: canonicalStoreMode,
    maxTierForMode: maxTierForMode,
    isAppInModeDefault: isAppInModeDefault,
    isNeverOffered: isNeverOffered
  };
});
