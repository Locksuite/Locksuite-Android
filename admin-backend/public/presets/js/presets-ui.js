/* =========================================================================
   LockSuite Preset Studio — 5-Step Guided Wizard UI
   ES (default) / EN / HE · Light (default) / Dark synced with ls_theme
   Uses LockSuiteCatalog + LockSuitePresetCodec (100% client-side)
   ========================================================================= */
(function () {
  "use strict";

  var Cat = window.LockSuiteCatalog;
  var Codec = window.LockSuitePresetCodec;
  if (!Cat || !Codec) return;

  var LANGS = ["es", "en", "he"];
  var I18N = {
    es: {
      brandSub: "Preset Studio", navPanel: "Panel Web", navPresets: "Preset Studio", navInstaller: "Instalador WebADB",
      heroTitle: "Creá tu perfil personalizado (.locksuite)",
      heroSub: "Elegí un perfil base, personalizá la Tienda Play (incluye Argentina), protecciones, marca de agua, reglas DNS y PIN preconfigurado — e instalalo directo por WebADB.",
      importBtn: "Importar .locksuite", jumpPreviewBtn: "Vista previa y descarga",
      summaryTitle: "Resumen en vivo", summarySigned: "Firmado local",
      installOnPhoneCta: "Instalar en celular (WebADB) →", downloadBtn: "Descargar .locksuite",
      resetBaseBtn: "Restaurar perfil base",
      privacyNote: "100% en tu navegador: el archivo y el PIN nunca salen de tu computadora.",
      footerCopy: "LockSuite — Preset Studio local compatible con WebADB y panel remoto.",
      steps: ["Perfil base", "Tienda Play", "Protecciones", "PIN y DNS", "Resumen"],
      prev: "← Anterior", next: "Siguiente →",
      presetNameLabel: "Nombre del perfil", presetNamePlaceholder: "Ej: Kosher Argentina — David",
      step1Title: "1. Elegí el perfil base de LockSuite", step1Sub: "Partí de uno de los perfiles oficiales y luego personalizá cada detalle.",
      recommended: "Recomendado",
      step2Title: "2. Personalizá la Tienda Play", step2Sub: "Elegí el modo de la tienda, activá o quitá categorías enteras con un toque y agregá apps por paquete o enlace de Play.",
      storeModeLabel: "Modo de la Tienda Play",
      searchAppsPlaceholder: "Buscar app o paquete…",
      enableAll: "Activar todo", disableAll: "Quitar todo",
      addAppTitle: "Agregar app personalizada", addAppPkgPlaceholder: "com.ejemplo.app o enlace de Play Store",
      addAppNamePlaceholder: "Nombre visible", addAppBtn: "Agregar app",
      accessFull: "Completa", accessNoWeb: "Sin web",
      customAppsTitle: "Apps personalizadas agregadas", remove: "Quitar",
      step3Title: "3. Protecciones, filtros y marca de agua", step3Sub: "Ajustá restricciones del sistema, filtros de contenido, Compras Seguras IA, marca de agua y modo oculto.",
      secRestrictions: "Restricciones anti-manipulación y sistema",
      secFilters: "Filtros de contenido y apps",
      secShopping: "Compras y Viajes Seguros con IA",
      secWatermark: "Marca de agua kosher y modo oculto",
      wmEnabled: "Mostrar marca de agua en pantalla", wmStyle: "Estilo", wmSize: "Tamaño", wmPos: "Esquina", wmOpacity: "Opacidad",
      stealthEnabled: "Modo oculto (oculta el ícono de LockSuite al salir)",
      step4Title: "4. PIN de administrador y reglas DNS", step4Sub: "El PIN se cifra localmente con doble hash (SHA-256 + PBKDF2 120k) — nunca se guarda en texto plano.",
      pinLabel: "PIN preconfigurado (opcional, 4–12 dígitos)", pinConfirmLabel: "Confirmar PIN",
      pinApplyBtn: "Cifrar y guardar PIN", pinClearBtn: "Quitar PIN",
      pinSetBadge: "PIN preconfigurado (doble hash)", pinNoneBadge: "Sin PIN (se pedirá en el equipo)",
      pinMismatch: "Los PIN no coinciden.", pinInvalid: "Usá entre 4 y 12 dígitos, evitando secuencias triviales (1111, 1234, 1212).",
      dnsTitle: "Reglas DNS personalizadas", dnsPlaceholder: "ejemplo.com", dnsAddBtn: "Agregar regla",
      dnsNote: "Permitir google.com o www.google.com solo habilita ese host exacto sin abrir otros subdominios.",
      step5Title: "5. Revisión final e instalación", step5Sub: "Descargá el archivo .locksuite o pasalo directo al instalador WebADB para dejar el celular preconfigurado.",
      sumProfile: "Perfil base", sumStore: "Tienda Play", sumApps: "Apps habilitadas", sumExtras: "Ajustes tienda (extras)",
      sumDns: "Reglas DNS", sumPin: "PIN admin", sumStealth: "Modo oculto",
      yes: "Sí", no: "No", previewLabel: "JSON firmado (HMAC-SHA256)",
      importOk: "Preset importado y firma HMAC verificada.", importFail: "Archivo inválido o firma HMAC incorrecta.",
      downloaded: "Archivo .locksuite descargado.", handoffOk: "Preset listo. Abriendo Instalador WebADB…"
    },
    en: {
      brandSub: "Preset Studio", navPanel: "Web Panel", navPresets: "Preset Studio", navInstaller: "WebADB Installer",
      heroTitle: "Build your custom profile (.locksuite)",
      heroSub: "Pick a base profile, customize Play Store (including Argentina), protections, watermark, DNS rules, and pre-hashed PIN — and install directly via WebADB.",
      importBtn: "Import .locksuite", jumpPreviewBtn: "Preview & download",
      summaryTitle: "Live summary", summarySigned: "Signed locally",
      installOnPhoneCta: "Install on phone (WebADB) →", downloadBtn: "Download .locksuite",
      resetBaseBtn: "Reset to base profile",
      privacyNote: "100% in your browser: your preset and PIN never leave your computer.",
      footerCopy: "LockSuite — Local Preset Studio compatible with WebADB and remote panel.",
      steps: ["Base profile", "Play Store", "Protections", "PIN & DNS", "Summary"],
      prev: "← Back", next: "Next →",
      presetNameLabel: "Preset name", presetNamePlaceholder: "e.g. Kosher Argentina — David",
      step1Title: "1. Choose a base LockSuite profile", step1Sub: "Start from an official profile and customize every option.",
      recommended: "Recommended",
      step2Title: "2. Customize Play Store", step2Sub: "Select store mode, toggle whole categories in one tap, and add custom apps by package or Play link.",
      storeModeLabel: "Play Store mode",
      searchAppsPlaceholder: "Search app or package…",
      enableAll: "Enable all", disableAll: "Disable all",
      addAppTitle: "Add custom app", addAppPkgPlaceholder: "com.example.app or Play Store link",
      addAppNamePlaceholder: "Display name", addAppBtn: "Add app",
      accessFull: "Full", accessNoWeb: "No web",
      customAppsTitle: "Added custom apps", remove: "Remove",
      step3Title: "3. Protections, filters & watermark", step3Sub: "Adjust system restrictions, content filters, Safe Shopping AI, watermark, and stealth mode.",
      secRestrictions: "Anti-tamper & system restrictions",
      secFilters: "Content & app filters",
      secShopping: "Safe Shopping & Travel AI",
      secWatermark: "Kosher watermark & stealth mode",
      wmEnabled: "Show watermark overlay", wmStyle: "Style", wmSize: "Size", wmPos: "Corner", wmOpacity: "Opacity",
      stealthEnabled: "Stealth mode (hides LockSuite icon after leaving)",
      step4Title: "4. Admin PIN & DNS rules", step4Sub: "PIN is hashed locally with dual hashes (SHA-256 + PBKDF2 120k) — never stored in plain text.",
      pinLabel: "Pre-configured PIN (optional, 4–12 digits)", pinConfirmLabel: "Confirm PIN",
      pinApplyBtn: "Hash & save PIN", pinClearBtn: "Remove PIN",
      pinSetBadge: "PIN configured (dual-hash)", pinNoneBadge: "No PIN (will prompt on device)",
      pinMismatch: "PINs do not match.", pinInvalid: "Use 4–12 digits, avoiding trivial patterns (1111, 1234, 1212).",
      dnsTitle: "Custom DNS rules", dnsPlaceholder: "example.com", dnsAddBtn: "Add rule",
      dnsNote: "Allowing google.com or www.google.com matches that exact host without opening other subdomains.",
      step5Title: "5. Review & install", step5Sub: "Download the .locksuite file or send it directly to the WebADB Installer to pre-configure the phone.",
      sumProfile: "Base profile", sumStore: "Play Store", sumApps: "Enabled apps", sumExtras: "Store overrides",
      sumDns: "DNS rules", sumPin: "Admin PIN", sumStealth: "Stealth mode",
      yes: "Yes", no: "No", previewLabel: "Signed JSON (HMAC-SHA256)",
      importOk: "Preset imported and HMAC verified.", importFail: "Invalid preset file or HMAC mismatch.",
      downloaded: ".locksuite file downloaded.", handoffOk: "Preset ready. Opening WebADB Installer…"
    },
    he: {
      brandSub: "סטודיו פרופילים", navPanel: "פאנל ניהול", navPresets: "סטודיו פרופילים", navInstaller: "מתקין WebADB",
      heroTitle: "בניית פרופיל אישי (.locksuite)",
      heroSub: "בחרו פרופיל בסיס, התאימו חנות (כולל ארגנטינה), הגנות, סימן מים, כללי DNS ו-PIN מוצפן — והתקינו ישירות דרך WebADB.",
      importBtn: "ייבוא .locksuite", jumpPreviewBtn: "תצוגה מקדימה והורדה",
      summaryTitle: "סיכום חי", summarySigned: "חתום מקומית",
      installOnPhoneCta: "התקן בטלפון (WebADB) ←", downloadBtn: "הורד .locksuite",
      resetBaseBtn: "איפוס לפרופיל בסיס",
      privacyNote: "100% בדפדפן: הקובץ וה-PIN נשארים במחשב שלכם ואינם נשלחים לשום שרת.",
      footerCopy: "LockSuite — סטודיו פרופילים מקומי תואם WebADB ופאנל מרוחק.",
      steps: ["פרופיל בסיס", "חנות Play", "הגנות", "PIN ו-DNS", "סיכום"],
      prev: "→ הקודם", next: "הבא ←",
      presetNameLabel: "שם הפרופיל", presetNamePlaceholder: "למשל: כשר ארגנטינה — דוד",
      step1Title: "1. בחרו פרופיל בסיס של LockSuite", step1Sub: "התחילו מפרופיל רשמי והתאימו כל פרט.",
      recommended: "מומלץ",
      step2Title: "2. התאימו את חנות Play", step2Sub: "בחרו מצב חנות, הפעילו/כבו קטגוריות בלחיצה אחת והוסיפו אפליקציות מותאמות.",
      storeModeLabel: "מצב חנות Play",
      searchAppsPlaceholder: "חיפוש אפליקציה או חבילה…",
      enableAll: "הפעל הכל", disableAll: "כבה הכל",
      addAppTitle: "הוספת אפליקציה מותאמת", addAppPkgPlaceholder: "com.example.app או קישור Play",
      addAppNamePlaceholder: "שם לתצוגה", addAppBtn: "הוסף",
      accessFull: "מלא", accessNoWeb: "ללא ווב",
      customAppsTitle: "אפליקציות מותאמות", remove: "הסר",
      step3Title: "3. הגנות, מסננים וסימן מים", step3Sub: "כוונו הגבלות מערכת, מסנני תוכן, קניות בטוחות AI, סימן מים ומצב מוסתר.",
      secRestrictions: "הגבלות אנטי-חבלה ומערכת",
      secFilters: "מסנני תוכן ואפליקציות",
      secShopping: "קניות ונסיעות בטוחות AI",
      secWatermark: "סימן מים כשר ומצב מוסתר",
      wmEnabled: "הצג סימן מים על המסך", wmStyle: "סגנון", wmSize: "גודל", wmPos: "פינה", wmOpacity: "שקיפות",
      stealthEnabled: "מצב מוסתר (מסתיר את הסמל ביציאה)",
      step4Title: "4. PIN מנהל וכללי DNS", step4Sub: "ה-PIN מוצפן מקומית בהצפנה כפולה (SHA-256 + PBKDF2 120k).",
      pinLabel: "PIN מוגדר מראש (אופציונלי, 4–12 ספרות)", pinConfirmLabel: "אישור PIN",
      pinApplyBtn: "הצפן ושמור PIN", pinClearBtn: "הסר PIN",
      pinSetBadge: "PIN מוגדר (הצפנה כפולה)", pinNoneBadge: "ללא PIN (יוגדר בטלפון)",
      pinMismatch: "הקודים אינם תואמים.", pinInvalid: "השתמשו ב-4–12 ספרות ללא רצפים פשוטים.",
      dnsTitle: "כללי DNS מותאמים", dnsPlaceholder: "example.com", dnsAddBtn: "הוסף כלל",
      dnsNote: "פתיחת google.com או www.google.com פותחת רק את הכתובת המדויקת.",
      step5Title: "5. סיכום והתקנה", step5Sub: "הורידו את הקובץ .locksuite או שלחו ישירות למתקין WebADB.",
      sumProfile: "פרופיל בסיס", sumStore: "חנות Play", sumApps: "אפליקציות פעילות", sumExtras: "חריגות חנות",
      sumDns: "כללי DNS", sumPin: "PIN מנהל", sumStealth: "מצב מוסתר",
      yes: "כן", no: "לא", previewLabel: "JSON חתום (HMAC-SHA256)",
      importOk: "הפרופיל יובא והחתימה אומתה.", importFail: "קובץ לא תקין או חתימה שגויה.",
      downloaded: "קובץ .locksuite הורד.", handoffOk: "הפרופיל מוכן. פותח מתקין WebADB…"
    }
  };

  var RESTRICTIONS_UI = [
    ["no_factory_reset", "Bloquear restablecimiento de fábrica"],
    ["no_safe_boot", "Bloquear modo seguro"],
    ["no_debugging_features", "Bloquear depuración USB (ADB diferido 15 s)"],
    ["no_user_switch", "Bloquear cambio de usuario"],
    ["no_config_vpn", "Bloquear edición de VPN"],
    ["no_install_apps", "Bloquear instalación de apps externas"],
    ["no_install_unknown_sources", "Bloquear orígenes desconocidos"],
    ["no_config_private_dns", "Bloquear cambio de DNS privado"],
    ["no_uninstall_apps", "Bloquear desinstalación de apps"],
    ["no_content_capture", "Bloquear captura de contenido"],
    ["no_assist_content", "Bloquear asistente de pantalla"],
    ["no_add_clone_profile", "Bloquear apps clonadas / duales"],
    ["no_add_private_space", "Bloquear Espacio Privado"],
    ["no_modify_accounts", "Bloquear modificación de cuentas"],
    ["no_config_tethering", "Bloquear zona Wi-Fi / hotspot"],
    ["no_config_locale", "Bloquear cambio de idioma"]
  ];

  var FILTERS_UI = [
    ["playStoreAppBlocked", "Bloquear app de Google Play"],
    ["playStoreAccessibilityBlocked", "Bloqueo de Google Play por Accesibilidad"],
    ["adBlockingEnabled", "Filtro DNS anuncios y rastreo"],
    ["hageziDohBypassBlocked", "Bloquear bypass DoH/VPN"],
    ["hageziNsfwBlocked", "Filtro HaGeZi NSFW"],
    ["hageziGamblingFakeBlocked", "Filtro HaGeZi apuestas / fake"],
    ["chromePolicyEnabled", "Política segura en Chrome"],
    ["gifsBlocked", "Bloquear GIFs"],
    ["mapsImagesBlocked", "Tapar imágenes en Google Maps"],
    ["assistantBlocked", "Bloquear Asistente / Gemini"],
    ["whatsappBlockStatus", "Bloquear Estados de WhatsApp"],
    ["whatsappBlockChannels", "Bloquear Canales de WhatsApp"],
    ["whatsappMediaStrictBlocked", "WhatsApp multimedia estricto"],
    ["mercadoPagoBlockOffersAccessibility", "Ocultar ofertas en Mercado Pago"],
    ["blockMlInMp", "Bloquear Mercado Libre dentro de MP"],
    ["mercadoLibreClipsBlocked", "Bloquear Clips en Mercado Libre"],
    ["blockPopularNonKosher", "Bloquear apps populares no kosher"],
    ["googleAccountWebBlocked", "Restringir web de cuenta Google"],
    ["captivePortalGuard", "Guardián de portal cautivo Wi-Fi"],
    ["iabFinderEnabled", "Detector inteligente de WebView/IAB"],
    ["accBounceSettings", "Rebotar Ajustes sin permiso"],
    ["accSuspendAll", "Suspender apps si cae Accesibilidad"],
    ["bootGateEnabled", "Bloqueo protector en arranque"],
    ["bootGateWaitAccessibility", "Esperar Accesibilidad en arranque"]
  ];

  var SHOPPING_UI = [
    ["safeShoppingEnabled", "Activar Compras y Viajes Seguros IA"],
    ["safeShoppingMercadoLibre", "Mercado Libre Seguro"],
    ["safeShoppingShein", "SHEIN Seguro"],
    ["safeShoppingAliExpress", "AliExpress Seguro"],
    ["safeShoppingAmazon", "Amazon Seguro"],
    ["safeShoppingAirbnb", "Airbnb Seguro"],
    ["safeShoppingBooking", "Booking Seguro"]
  ];

  var lang = "es";
  try {
    var savedLang = localStorage.getItem("ls_presets_lang");
    if (LANGS.indexOf(savedLang) >= 0) lang = savedLang;
  } catch (_) {}

  var step = 0;
  var appSearch = "";
  var state = Codec.createDefaultState("trabajo");

  function $(id) { return document.getElementById(id); }
  function t(k) { return (I18N[lang] && I18N[lang][k]) || I18N.es[k] || k; }
  function esc(s) {
    return String(s == null ? "" : s)
      .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
  }
  function labelLoc(obj, prefix) {
    var key = prefix ? (prefix + lang.charAt(0).toUpperCase() + lang.slice(1)) : lang;
    return obj[key] || obj[prefix ? prefix + "Es" : "es"] || "";
  }
  function toast(msg) {
    var el = $("ps-toast");
    if (!el) return;
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(toast._t);
    toast._t = setTimeout(function () { el.classList.add("hidden"); }, 3200);
  }

  function applyTheme(theme) {
    var next = theme === "dark" ? "dark" : "light";
    document.documentElement.setAttribute("data-theme", next);
    try { localStorage.setItem("ls_theme", next); } catch (_) {}
    var moon = $("icon-moon"), sun = $("icon-sun");
    if (moon && sun) {
      moon.classList.toggle("hidden", next === "dark");
      sun.classList.toggle("hidden", next !== "dark");
    }
  }

  function applyLang(nextLang) {
    lang = LANGS.indexOf(nextLang) >= 0 ? nextLang : "es";
    try { localStorage.setItem("ls_presets_lang", lang); } catch (_) {}
    document.documentElement.setAttribute("data-lang", lang);
    document.documentElement.setAttribute("lang", lang);
    document.documentElement.setAttribute("dir", lang === "he" ? "rtl" : "ltr");
    var lb = $("btn-lang");
    if (lb) lb.textContent = lang.toUpperCase();
    document.querySelectorAll("[data-i18n]").forEach(function (el) {
      el.textContent = t(el.getAttribute("data-i18n"));
    });
    render();
  }

  function countEnabledApps() {
    var c = 0;
    Cat.CATALOG.forEach(function (a) { if (state.storeApps[a.packageName]) c++; });
    return c + state.customApps.length;
  }

  function renderStepper() {
    var nav = $("ps-stepper");
    if (!nav) return;
    var names = t("steps");
    nav.innerHTML = names.map(function (name, i) {
      var cls = "ps-step-btn" + (i === step ? " active" : (i < step ? " done" : ""));
      return '<button type="button" class="' + cls + '" data-step="' + i + '">' +
        '<span class="ps-step-num">' + (i < step ? "✓" : (i + 1)) + '</span>' +
        '<span>' + esc(name) + '</span></button>';
    }).join("");
    nav.querySelectorAll("[data-step]").forEach(function (b) {
      b.addEventListener("click", function () { step = Number(b.getAttribute("data-step")); render(); });
    });
  }

  function renderSummary() {
    var box = $("ps-summary-list");
    if (!box) return;
    var built = Codec.buildPresetFromState(state);
    var prof = Cat.PROFILES_BY_ID[state.masterProfileId] || Cat.PROFILES[0];
    var extrasCount = Array.isArray(built.data.playStoreExtras) ? built.data.playStoreExtras.length : 0;
    var dnsCount = built.data.dnsRules ? Object.keys(built.data.dnsRules).length : 0;
    box.innerHTML =
      '<div class="ps-sum-item"><span>' + esc(t("sumProfile")) + '</span><strong>' + esc(labelLoc(prof)) + '</strong></div>' +
      '<div class="ps-sum-item"><span>' + esc(t("sumStore")) + '</span><strong>' + esc(state.storeMode) + '</strong></div>' +
      '<div class="ps-sum-item"><span>' + esc(t("sumApps")) + '</span><strong>' + countEnabledApps() + '</strong></div>' +
      '<div class="ps-sum-item"><span>' + esc(t("sumExtras")) + '</span><strong>' + extrasCount + '</strong></div>' +
      '<div class="ps-sum-item"><span>' + esc(t("sumDns")) + '</span><strong>' + dnsCount + '</strong></div>' +
      '<div class="ps-sum-item"><span>' + esc(t("sumPin")) + '</span><strong>' + (state.adminPin ? ('<span class="ls-pill ls-pill-ok">✓</span>') : esc(t("no"))) + '</strong></div>' +
      '<div class="ps-sum-item"><span>' + esc(t("sumStealth")) + '</span><strong>' + esc(state.stealthModeEnabled ? t("yes") : t("no")) + '</strong></div>';
  }

  function toggleRowHtml(id, label, checked, sub) {
    return '<div class="ps-toggle-row"><div><strong>' + esc(label) + '</strong>' +
      (sub ? '<small>' + esc(sub) + '</small>' : '') + '</div>' +
      '<label class="ls-switch"><input type="checkbox" data-toggle="' + esc(id) + '"' + (checked ? ' checked' : '') + ' />' +
      '<span class="ls-switch-track"></span></label></div>';
  }

  function stepNavHtml() {
    return '<div class="ps-step-nav">' +
      (step > 0 ? '<button type="button" class="ls-btn ls-btn-outline" id="ps-prev">' + esc(t("prev")) + '</button>' : '<span></span>') +
      (step < 4 ? '<button type="button" class="ls-btn ls-btn-primary" id="ps-next">' + esc(t("next")) + '</button>' :
        '<button type="button" class="ls-btn ls-btn-primary" id="ps-final-install">' + esc(t("installOnPhoneCta")) + '</button>') +
      '</div>';
  }

  function renderStep0() {
    var html = '<div class="ps-step-head"><h2>' + esc(t("step1Title")) + '</h2><p>' + esc(t("step1Sub")) + '</p></div>';
    html += '<div><label class="ps-field-label" for="ps-name">' + esc(t("presetNameLabel")) + '</label>' +
      '<input class="ls-input" id="ps-name" type="text" maxlength="80" value="' + esc(state.presetName) + '" placeholder="' + esc(t("presetNamePlaceholder")) + '" /></div>';
    html += '<div class="ps-card-grid">';
    Cat.PROFILES.forEach(function (p) {
      var sel = state.masterProfileId === p.id;
      html += '<button type="button" class="ps-choice-card' + (sel ? ' selected' : '') + '" data-profile="' + esc(p.id) + '">' +
        '<div style="display:flex;align-items:center;justify-content:space-between;gap:6px;">' +
        '<strong>' + esc(labelLoc(p)) + '</strong>' +
        (p.recommended ? '<span class="ls-pill ls-pill-gold">' + esc(t("recommended")) + '</span>' : '') +
        '</div><span>' + esc(labelLoc(p, "desc")) + '</span></button>';
    });
    html += '</div>';
    return html + stepNavHtml();
  }

  function renderStep1() {
    var q = appSearch.trim().toLowerCase();
    var html = '<div class="ps-step-head"><h2>' + esc(t("step2Title")) + '</h2><p>' + esc(t("step2Sub")) + '</p></div>';
    html += '<div><div class="ps-field-label">' + esc(t("storeModeLabel")) + '</div><div class="ps-chip-row">';
    Cat.STORE_MODES.forEach(function (m) {
      html += '<button type="button" class="ps-chip' + (state.storeMode === m.id ? ' active' : '') + '" data-store-mode="' + esc(m.id) + '">' +
        esc(labelLoc(m)) + '</button>';
    });
    html += '</div></div>';
    html += '<input class="ls-input" id="ps-app-search" type="search" value="' + esc(appSearch) + '" placeholder="' + esc(t("searchAppsPlaceholder")) + '" />';

    Cat.CATEGORIES.forEach(function (cat) {
      var apps = Cat.CATALOG.filter(function (a) {
        if (a.category !== cat.id) return false;
        if (!q) return true;
        return a.label.toLowerCase().indexOf(q) >= 0 || a.packageName.toLowerCase().indexOf(q) >= 0;
      });
      if (apps.length === 0) return;
      var enabledInCat = apps.filter(function (a) { return Boolean(state.storeApps[a.packageName]); }).length;
      html += '<div class="ps-cat-group"><div class="ps-cat-head">' +
        '<div class="ps-cat-title">' + esc(labelLoc(cat)) + ' <span class="ls-pill ls-pill-acc">' + enabledInCat + '/' + apps.length + '</span></div>' +
        '<div class="ps-chip-row">' +
        '<button type="button" class="ls-btn ls-btn-tonal ls-btn-sm" data-cat-on="' + esc(cat.id) + '">' + esc(t("enableAll")) + '</button>' +
        '<button type="button" class="ls-btn ls-btn-outline ls-btn-sm" data-cat-off="' + esc(cat.id) + '">' + esc(t("disableAll")) + '</button>' +
        '</div></div><div class="ps-cat-body">';
      apps.forEach(function (a) {
        var on = Boolean(state.storeApps[a.packageName]);
        var acc = state.appAccess[a.packageName] === "noweb" ? "noweb" : "full";
        html += '<div class="ps-app-row' + (on ? ' on' : '') + '">' +
          '<div class="ps-app-meta"><div class="ps-app-name">' + esc(a.label) + '</div><div class="ps-app-pkg">' + esc(a.packageName) + '</div></div>' +
          '<div class="ps-app-ctrl">' +
          (on ? '<button type="button" class="ps-chip ps-chip-gold' + (acc === "noweb" ? " active" : "") + '" data-acc-pkg="' + esc(a.packageName) + '">' +
            esc(acc === "noweb" ? t("accessNoWeb") : t("accessFull")) + '</button>' : '') +
          '<label class="ls-switch"><input type="checkbox" data-app-pkg="' + esc(a.packageName) + '"' + (on ? ' checked' : '') + ' /><span class="ls-switch-track"></span></label>' +
          '</div></div>';
      });
      html += '</div></div>';
    });

    html += '<div class="ls-card" style="padding:14px;">' +
      '<div class="ps-field-label">' + esc(t("addAppTitle")) + '</div>' +
      '<div class="ps-add-app-bar">' +
      '<input class="ls-input" id="ps-custom-pkg" placeholder="' + esc(t("addAppPkgPlaceholder")) + '" />' +
      '<input class="ls-input" id="ps-custom-label" placeholder="' + esc(t("addAppNamePlaceholder")) + '" />' +
      '<select class="ls-select" id="ps-custom-access"><option value="full">' + esc(t("accessFull")) + '</option><option value="noweb">' + esc(t("accessNoWeb")) + '</option></select>' +
      '<button type="button" class="ls-btn ls-btn-primary" id="ps-add-custom">' + esc(t("addAppBtn")) + '</button>' +
      '</div>';
    if (state.customApps.length > 0) {
      html += '<div style="margin-top:12px;"><strong style="font-size:0.84rem;">' + esc(t("customAppsTitle")) + '</strong><div class="ps-chip-row" style="margin-top:8px;">';
      state.customApps.forEach(function (ca, idx) {
        html += '<span class="ls-pill ls-pill-acc">' + esc(ca.label) + ' (' + esc(ca.packageName) + ' · ' + esc(ca.access) + ') ' +
          '<button type="button" data-rm-custom="' + idx + '" style="border:none;background:none;color:inherit;cursor:pointer;font-weight:800;">✕</button></span>';
      });
      html += '</div></div>';
    }
    html += '</div>';
    return html + stepNavHtml();
  }

  function renderStep2() {
    var html = '<div class="ps-step-head"><h2>' + esc(t("step3Title")) + '</h2><p>' + esc(t("step3Sub")) + '</p></div>';
    html += '<h3 style="margin:4px 0 0;">' + esc(t("secRestrictions")) + '</h3><div class="ps-toggle-grid">';
    RESTRICTIONS_UI.forEach(function (r) { html += toggleRowHtml("r:" + r[0], r[1], Boolean(state.restrictions[r[0]])); });
    html += '</div>';
    html += '<h3 style="margin:6px 0 0;">' + esc(t("secFilters")) + '</h3><div class="ps-toggle-grid">';
    FILTERS_UI.forEach(function (sw) { html += toggleRowHtml("s:" + sw[0], sw[1], Boolean(state.switches[sw[0]])); });
    html += '</div>';
    html += '<h3 style="margin:6px 0 0;">' + esc(t("secShopping")) + '</h3><div class="ps-toggle-grid">';
    SHOPPING_UI.forEach(function (sw) { html += toggleRowHtml("s:" + sw[0], sw[1], Boolean(state.switches[sw[0]])); });
    html += '</div>';
    html += '<h3 style="margin:6px 0 0;">' + esc(t("secWatermark")) + '</h3><div class="ps-toggle-grid">';
    html += toggleRowHtml("wm:enabled", t("wmEnabled"), state.watermarkEnabled);
    html += toggleRowHtml("stealth", t("stealthEnabled"), state.stealthModeEnabled);
    html += '</div>';
    if (state.watermarkEnabled) {
      html += '<div class="ls-card" style="padding:14px;display:flex;flex-direction:column;gap:12px;">';
      html += '<div><div class="ps-field-label">' + esc(t("wmStyle")) + '</div><div class="ps-chip-row">';
      [["CIRCLE", "Sello"], ["LABEL", "Etiqueta"], ["LOGO", "Logo"]].forEach(function (x) {
        html += '<button type="button" class="ps-chip' + (state.watermarkStyle === x[0] ? ' active' : '') + '" data-wm-style="' + x[0] + '">' + x[1] + '</button>';
      });
      html += '</div></div><div><div class="ps-field-label">' + esc(t("wmSize")) + '</div><div class="ps-chip-row">';
      [["small", "Chico"], ["medium", "Mediano"], ["large", "Grande"]].forEach(function (x) {
        html += '<button type="button" class="ps-chip' + (state.watermarkSize === x[0] ? ' active' : '') + '" data-wm-size="' + x[0] + '">' + x[1] + '</button>';
      });
      html += '</div></div><div><div class="ps-field-label">' + esc(t("wmPos")) + '</div><div class="ps-chip-row">';
      [["TOP_START", "Arr-Izq"], ["TOP_END", "Arr-Der"], ["BOTTOM_START", "Abj-Izq"], ["BOTTOM_END", "Abj-Der"]].forEach(function (x) {
        html += '<button type="button" class="ps-chip' + (state.watermarkPosition === x[0] ? ' active' : '') + '" data-wm-pos="' + x[0] + '">' + x[1] + '</button>';
      });
      html += '</div></div><div><label class="ps-field-label" for="ps-wm-op">' + esc(t("wmOpacity")) + ': ' + state.watermarkOpacity + '%</label>' +
        '<input id="ps-wm-op" type="range" min="15" max="100" value="' + state.watermarkOpacity + '" style="width:100%;" /></div></div>';
    }
    return html + stepNavHtml();
  }

  function renderStep3() {
    var html = '<div class="ps-step-head"><h2>' + esc(t("step4Title")) + '</h2><p>' + esc(t("step4Sub")) + '</p></div>';
    html += '<div class="ls-card" style="padding:16px;display:flex;flex-direction:column;gap:12px;">';
    html += '<div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;">' +
      '<strong>' + esc(t("sumPin")) + '</strong>' +
      '<span class="ls-pill ' + (state.adminPin ? 'ls-pill-ok' : '') + '">' + esc(state.adminPin ? t("pinSetBadge") : t("pinNoneBadge")) + '</span></div>';
    html += '<div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(180px,1fr));gap:10px;">' +
      '<div><label class="ps-field-label" for="ps-pin1">' + esc(t("pinLabel")) + '</label>' +
      '<input class="ls-input" id="ps-pin1" type="password" inputmode="numeric" maxlength="12" placeholder="••••" /></div>' +
      '<div><label class="ps-field-label" for="ps-pin2">' + esc(t("pinConfirmLabel")) + '</label>' +
      '<input class="ls-input" id="ps-pin2" type="password" inputmode="numeric" maxlength="12" placeholder="••••" /></div></div>';
    html += '<div class="ps-chip-row">' +
      '<button type="button" class="ls-btn ls-btn-primary ls-btn-sm" id="ps-pin-save">' + esc(t("pinApplyBtn")) + '</button>' +
      (state.adminPin ? '<button type="button" class="ls-btn ls-btn-danger ls-btn-sm" id="ps-pin-clear">' + esc(t("pinClearBtn")) + '</button>' : '') +
      '</div><div id="ps-pin-msg" class="ps-field-hint"></div></div>';

    html += '<div class="ls-card" style="padding:16px;display:flex;flex-direction:column;gap:10px;">';
    html += '<strong>' + esc(t("dnsTitle")) + '</strong>';
    html += '<div class="ls-banner ls-banner-info">' + esc(t("dnsNote")) + '</div>';
    html += '<div style="display:grid;grid-template-columns:1fr auto auto;gap:8px;">' +
      '<input class="ls-input" id="ps-dns-dom" placeholder="' + esc(t("dnsPlaceholder")) + '" />' +
      '<select class="ls-select" id="ps-dns-type">' +
      '<option value="ALLOW">ALLOW</option><option value="FORCE_ALLOW">FORCE_ALLOW</option>' +
      '<option value="BLOCK">BLOCK</option><option value="FORCE_BLOCK">FORCE_BLOCK</option></select>' +
      '<button type="button" class="ls-btn ls-btn-tonal" id="ps-dns-add">' + esc(t("dnsAddBtn")) + '</button></div>';
    var domKeys = Object.keys(state.dnsRules).sort();
    if (domKeys.length > 0) {
      html += '<div class="ps-chip-row">';
      domKeys.forEach(function (d) {
        var r = state.dnsRules[d];
        var cls = (r === "BLOCK" || r === "FORCE_BLOCK") ? "ls-pill-danger" : "ls-pill-ok";
        html += '<span class="ls-pill ' + cls + '">' + esc(d) + ' · ' + esc(r) +
          ' <button type="button" data-rm-dns="' + esc(d) + '" style="border:none;background:none;color:inherit;cursor:pointer;font-weight:800;">✕</button></span>';
      });
      html += '</div>';
    }
    html += '</div>';
    return html + stepNavHtml();
  }

  function renderStep4() {
    var preset = Codec.buildPresetFromState(state);
    var jsonStr = JSON.stringify(preset, null, 2);
    var html = '<div class="ps-step-head"><h2>' + esc(t("step5Title")) + '</h2><p>' + esc(t("step5Sub")) + '</p></div>';
    html += '<div class="ps-chip-row">' +
      '<button type="button" class="ls-btn ls-btn-primary" id="ps-p5-install">' + esc(t("installOnPhoneCta")) + '</button>' +
      '<button type="button" class="ls-btn ls-btn-tonal" id="ps-p5-download">' + esc(t("downloadBtn")) + '</button>' +
      '</div>';
    html += '<div><div class="ps-field-label">' + esc(t("previewLabel")) + '</div>' +
      '<pre class="ps-code-preview">' + esc(jsonStr) + '</pre></div>';
    return html + stepNavHtml();
  }

  function downloadPreset() {
    var preset = Codec.buildPresetFromState(state);
    var jsonStr = JSON.stringify(preset, null, 2);
    var slug = String(state.presetName || "locksuite-preset").toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-+|-+$/g, "") || "locksuite-preset";
    var blob = new Blob([jsonStr], { type: "application/json" });
    var a = document.createElement("a");
    a.href = URL.createObjectURL(blob);
    a.download = slug + ".locksuite";
    document.body.appendChild(a);
    a.click();
    setTimeout(function () { URL.revokeObjectURL(a.href); a.remove(); }, 400);
    toast(t("downloaded"));
  }

  function handoffToInstaller() {
    var preset = Codec.buildPresetFromState(state);
    Codec.saveHandoffPreset(JSON.stringify(preset, null, 2), { presetName: state.presetName, savedAt: Date.now() });
    toast(t("handoffOk"));
    setTimeout(function () { window.location.href = "../installer/?from=presets"; }, 220);
  }

  function bindPanelEvents() {
    var prev = $("ps-prev"), next = $("ps-next");
    if (prev) prev.addEventListener("click", function () { step = Math.max(0, step - 1); render(); });
    if (next) next.addEventListener("click", function () { step = Math.min(4, step + 1); render(); });
    var finalInst = $("ps-final-install"), p5Inst = $("ps-p5-install"), p5Dl = $("ps-p5-download");
    if (finalInst) finalInst.addEventListener("click", handoffToInstaller);
    if (p5Inst) p5Inst.addEventListener("click", handoffToInstaller);
    if (p5Dl) p5Dl.addEventListener("click", downloadPreset);

    var nameInput = $("ps-name");
    if (nameInput) nameInput.addEventListener("input", function () { state.presetName = nameInput.value; renderSummary(); });

    document.querySelectorAll("[data-profile]").forEach(function (btn) {
      btn.addEventListener("click", function () {
        var pid = btn.getAttribute("data-profile");
        var keepPin = state.adminPin;
        var keepDns = state.dnsRules;
        state = Codec.createDefaultState(pid);
        state.adminPin = keepPin;
        state.dnsRules = keepDns;
        render();
      });
    });

    document.querySelectorAll("[data-store-mode]").forEach(function (btn) {
      btn.addEventListener("click", function () {
        var mode = btn.getAttribute("data-store-mode");
        state.storeMode = mode;
        Cat.CATALOG.forEach(function (item) { state.storeApps[item.packageName] = Cat.isAppInModeDefault(item, mode); });
        render();
      });
    });

    var search = $("ps-app-search");
    if (search) search.addEventListener("input", function () {
      appSearch = search.value;
      var pos = search.selectionStart;
      render();
      var s2 = $("ps-app-search");
      if (s2) { s2.focus(); try { s2.setSelectionRange(pos, pos); } catch (_) {} }
    });

    document.querySelectorAll("[data-cat-on],[data-cat-off]").forEach(function (btn) {
      btn.addEventListener("click", function () {
        var catId = btn.getAttribute("data-cat-on") || btn.getAttribute("data-cat-off");
        var on = btn.hasAttribute("data-cat-on");
        Cat.CATALOG.forEach(function (item) { if (item.category === catId) state.storeApps[item.packageName] = on; });
        render();
      });
    });

    document.querySelectorAll("input[data-app-pkg]").forEach(function (cb) {
      cb.addEventListener("change", function () { state.storeApps[cb.getAttribute("data-app-pkg")] = cb.checked; render(); });
    });
    document.querySelectorAll("[data-acc-pkg]").forEach(function (btn) {
      btn.addEventListener("click", function () {
        var pkg = btn.getAttribute("data-acc-pkg");
        state.appAccess[pkg] = state.appAccess[pkg] === "noweb" ? "full" : "noweb";
        render();
      });
    });

    var addBtn = $("ps-add-custom");
    if (addBtn) addBtn.addEventListener("click", function () {
      var pkg = Codec.extractPackageFromInput(($("ps-custom-pkg") || {}).value);
      if (!pkg || Cat.isNeverOffered(pkg)) { toast("Paquete inválido o protegido."); return; }
      var lbl = String(($("ps-custom-label") || {}).value || "").trim() || pkg;
      var acc = ($("ps-custom-access") || {}).value === "noweb" ? "noweb" : "full";
      if (!state.customApps.some(function (a) { return a.packageName === pkg; })) {
        state.customApps.push({ packageName: pkg, label: lbl.slice(0, Cat.MAX_LABEL_CHARS), access: acc });
      }
      render();
    });
    document.querySelectorAll("[data-rm-custom]").forEach(function (btn) {
      btn.addEventListener("click", function () { state.customApps.splice(Number(btn.getAttribute("data-rm-custom")), 1); render(); });
    });

    document.querySelectorAll("input[data-toggle]").forEach(function (cb) {
      cb.addEventListener("change", function () {
        var key = cb.getAttribute("data-toggle");
        if (key === "wm:enabled") { state.watermarkEnabled = cb.checked; render(); }
        else if (key === "stealth") { state.stealthModeEnabled = cb.checked; renderSummary(); }
        else if (key.indexOf("r:") === 0) { state.restrictions[key.slice(2)] = cb.checked; renderSummary(); }
        else if (key.indexOf("s:") === 0) { state.switches[key.slice(2)] = cb.checked; renderSummary(); }
      });
    });

    document.querySelectorAll("[data-wm-style]").forEach(function (b) { b.addEventListener("click", function () { state.watermarkStyle = b.getAttribute("data-wm-style"); render(); }); });
    document.querySelectorAll("[data-wm-size]").forEach(function (b) { b.addEventListener("click", function () { state.watermarkSize = b.getAttribute("data-wm-size"); render(); }); });
    document.querySelectorAll("[data-wm-pos]").forEach(function (b) { b.addEventListener("click", function () { state.watermarkPosition = b.getAttribute("data-wm-pos"); render(); }); });
    var op = $("ps-wm-op");
    if (op) op.addEventListener("input", function () { state.watermarkOpacity = Number(op.value) || 70; });

    var pinSave = $("ps-pin-save");
    if (pinSave) pinSave.addEventListener("click", async function () {
      var p1 = String(($("ps-pin1") || {}).value || "").trim();
      var p2 = String(($("ps-pin2") || {}).value || "").trim();
      var msg = $("ps-pin-msg");
      if (p1 !== p2) { if (msg) msg.textContent = t("pinMismatch"); return; }
      var check = Codec.validatePin(p1);
      if (!check.valid) { if (msg) msg.textContent = t("pinInvalid"); return; }
      pinSave.disabled = true;
      try {
        state.adminPin = await Codec.hashAdminPin(p1);
        toast(t("pinSetBadge"));
        render();
      } catch (e) {
        if (msg) msg.textContent = String(e.message || e);
      } finally {
        pinSave.disabled = false;
      }
    });
    var pinClear = $("ps-pin-clear");
    if (pinClear) pinClear.addEventListener("click", function () { state.adminPin = null; render(); });

    var dnsAdd = $("ps-dns-add");
    if (dnsAdd) dnsAdd.addEventListener("click", function () {
      var dom = Codec.cleanDomainInput(($("ps-dns-dom") || {}).value);
      var rule = ($("ps-dns-type") || {}).value || "BLOCK";
      if (!dom) { toast("Dominio inválido."); return; }
      state.dnsRules[dom] = rule;
      render();
    });
    document.querySelectorAll("[data-rm-dns]").forEach(function (btn) {
      btn.addEventListener("click", function () { delete state.dnsRules[btn.getAttribute("data-rm-dns")]; render(); });
    });
  }

  function render() {
    renderStepper();
    var panel = $("ps-step-panel");
    if (!panel) return;
    panel.innerHTML = [renderStep0, renderStep1, renderStep2, renderStep3, renderStep4][step]();
    bindPanelEvents();
    renderSummary();
  }

  document.addEventListener("DOMContentLoaded", function () {
    var savedTheme = "light";
    try { savedTheme = localStorage.getItem("ls_theme") || "light"; } catch (_) {}
    applyTheme(savedTheme);
    applyLang(lang);

    $("btn-theme").addEventListener("click", function () {
      var cur = document.documentElement.getAttribute("data-theme") || "light";
      applyTheme(cur === "light" ? "dark" : "light");
    });
    $("btn-lang").addEventListener("click", function () {
      var idx = LANGS.indexOf(lang);
      applyLang(LANGS[(idx + 1) % LANGS.length]);
    });
    $("btn-jump-export").addEventListener("click", function () { step = 4; render(); });
    $("btn-side-download").addEventListener("click", downloadPreset);
    $("btn-side-install").addEventListener("click", handoffToInstaller);
    $("btn-reset-base").addEventListener("click", function () {
      state = Codec.createDefaultState(state.masterProfileId);
      render();
    });
    $("input-import-file").addEventListener("change", function (ev) {
      var file = ev.target.files && ev.target.files[0];
      if (!file) return;
      var reader = new FileReader();
      reader.onload = function () {
        try {
          var obj = JSON.parse(String(reader.result || ""));
          var res = Codec.parsePresetIntoState(obj);
          if (!res.ok) { toast(t("importFail")); return; }
          state = res.state;
          step = 4;
          toast(t("importOk"));
          render();
        } catch (_) {
          toast(t("importFail"));
        }
      };
      reader.readAsText(file);
    });
  });
})();
