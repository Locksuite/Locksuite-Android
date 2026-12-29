/* app_blocks_ui.js — Catálogo visual de «Bloqueo de apps» para celular.html (B.171).
 *
 * Agrupa todos los switches específicos por app (WhatsApp, Maps, Spotify, Mercado Libre,
 * Mercado Pago, Santander, SHEIN, AliExpress, Amazon, Airbnb, Booking, Cookidoo, ZonaProp,
 * MyHeritage, InShot, Pulsar, Subway Surfers, Samsung Themes, Canva, Chrome, Mensajes,
 * Contactos, Play Store, Gboard y Asistente/Cuenta Google) con el ícono de cada app.
 *
 * Los íconos son SVG de marca inline (100 % confiables, sin red, sin errores CSP). Si
 * el catálogo de Tienda Play (`globalSettings/playStore/apps`) tiene `iconUrl` para el
 * paquete, se muestra primero con fallback automático al SVG inline.
 */
(function () {
  "use strict";

  const svgWrap = (bg, inner) =>
    '<svg viewBox="0 0 48 48" width="40" height="40" aria-hidden="true">' +
    '<rect width="48" height="48" rx="12" fill="' + bg + '"/>' +
    inner +
    "</svg>";

  const ICONS = {
    whatsapp: svgWrap("#25D366",
      '<path d="M24 10c-7.7 0-14 6-14 13.4 0 2.6.8 5.1 2.2 7.2L10 38l7.7-2c1.9 1 4.1 1.6 6.3 1.6 7.7 0 14-6 14-13.4S31.7 10 24 10z" fill="none" stroke="#fff" stroke-width="3.2" stroke-linejoin="round"/>' +
      '<path d="M19.5 18.8c-.4-.9-.9-.9-1.4-.9h-1c-.4 0-1 .2-1.4.8-.5.6-1.7 1.6-1.7 3.9s1.7 4.6 1.9 4.9c.2.3 3.2 5.2 8 7.1 4 1.6 4.8 1.3 5.7 1.2.9-.1 2.8-1.1 3.2-2.2.4-1.1.4-2 .3-2.2-.1-.2-.5-.3-1-.6s-2.9-1.4-3.3-1.6c-.4-.1-.8-.2-1.1.3s-1.2 1.5-1.5 1.8-.6.3-1 .1c-.5-.2-2-.7-3.8-2.3-1.4-1.2-2.4-2.8-2.6-3.3-.3-.5 0-.7.2-.9.2-.2.5-.6.7-.8.2-.3.3-.5.5-.8.1-.3.1-.6 0-.8l-1.3-3.1z" fill="#fff"/>'
    ),
    maps: svgWrap("#E8F0FE",
      '<path d="M24 8c-6.6 0-12 5.2-12 11.7 0 8.5 12 20.3 12 20.3s12-11.8 12-20.3C36 13.2 30.6 8 24 8z" fill="#EA4335"/>' +
      '<path d="M24 8c-3.5 0-6.7 1.5-8.9 3.9l8.9 7.8V8z" fill="#1A73E8"/>' +
      '<path d="M12 19.7c0 2.1.7 4.4 1.8 6.8l10.2-6.8-8.9-7.8A11.6 11.6 0 0 0 12 19.7z" fill="#FBBC04"/>' +
      '<circle cx="24" cy="19.5" r="5" fill="#fff"/>'
    ),
    spotify: svgWrap("#1DB954",
      '<path d="M13 19c7.5-2.3 15.6-1.8 22 1.7" fill="none" stroke="#111" stroke-width="3.6" stroke-linecap="round"/>' +
      '<path d="M15 25.5c6.2-1.8 13-1.3 18.2 1.5" fill="none" stroke="#111" stroke-width="3.1" stroke-linecap="round"/>' +
      '<path d="M16.8 31.5c5-1.3 10.4-.9 14.5 1.3" fill="none" stroke="#111" stroke-width="2.6" stroke-linecap="round"/>'
    ),
    mercadolibre: svgWrap("#FFE600",
      '<ellipse cx="24" cy="24" rx="16" ry="11.5" fill="#2D3277"/>' +
      '<path d="M18.5 21v-2.2a5.5 5.5 0 0 1 11 0V21" fill="none" stroke="#fff" stroke-width="2.4" stroke-linecap="round"/>' +
      '<path d="M16 21h16l-1.3 9.5a2 2 0 0 1-2 1.7h-9.4a2 2 0 0 1-2-1.7z" fill="#fff"/>' +
      '<path d="M20.2 26q3.8 3.2 7.6 0" fill="none" stroke="#2D3277" stroke-width="2" stroke-linecap="round"/>'
    ),
    mercadopago: svgWrap("#009EE3",
      '<ellipse cx="24" cy="24" rx="16" ry="11.5" fill="#fff"/>' +
      '<path d="M14 24.5c3.5-4.5 7-4.5 10-1.5 3-3 6.5-3 10 1.5" fill="none" stroke="#009EE3" stroke-width="3.2" stroke-linecap="round"/>' +
      '<path d="M18.5 27.5l3 2.5 5-4.5" fill="none" stroke="#003087" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>'
    ),
    santander: svgWrap("#EC0000",
      '<path d="M24 10c2.2 3.2 5.2 5.5 5.2 9.2 0 2-1.2 3.5-2.6 4.5 1.8.8 5.4 2.5 5.4 6.2 0 4.2-3.6 7.1-8 7.1s-8-2.9-8-7.1c0-3.7 3.6-5.4 5.4-6.2-1.4-1-2.6-2.5-2.6-4.5 0-3.7 3-6 5.2-9.2z" fill="#fff"/>'
    ),
    shein: svgWrap("#111111",
      '<path d="M30 16.5c-2-2.7-10-3-11.7.7-1.6 3.5 2.7 5.2 6.2 6.5 3.9 1.4 6.9 3.6 5.2 7.5-1.8 4-9.9 4-12.1.6" fill="none" stroke="#fff" stroke-width="4.2" stroke-linecap="round"/>'
    ),
    aliexpress: svgWrap("#E62E04",
      '<path d="M18 19v-2.5a6 6 0 0 1 12 0V19" fill="none" stroke="#fff" stroke-width="3" stroke-linecap="round"/>' +
      '<path d="M12.5 19h23l-2.4 16.5a2.5 2.5 0 0 1-2.5 2.1H17.4a2.5 2.5 0 0 1-2.5-2.1z" fill="#fff"/>' +
      '<path d="M19 26.5c2 3.8 8 3.8 10 0" fill="none" stroke="#E62E04" stroke-width="2.8" stroke-linecap="round"/>'
    ),
    amazon: svgWrap("#232F3E",
      '<path d="M16.5 26L24 12.5 31.5 26M18.8 21.6h10.4" fill="none" stroke="#fff" stroke-width="3.6" stroke-linecap="round" stroke-linejoin="round"/>' +
      '<path d="M13.5 30Q24 37 34.5 29" fill="none" stroke="#FF9900" stroke-width="2.8" stroke-linecap="round"/>' +
      '<path d="M31 28.6l3.8.2-1.4 3.6" fill="none" stroke="#FF9900" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>'
    ),
    airbnb: svgWrap("#FF385C",
      '<path d="M24 11c-4.5 7.2-9.5 12.6-9.5 17 0 3.7 2.8 6 5.5 6 1.8 0 3.1-1.3 4-2.7.9 1.4 2.2 2.7 4 2.7 2.7 0 5.5-2.3 5.5-6 0-4.4-5-9.8-9.5-17z" fill="none" stroke="#fff" stroke-width="2.9" stroke-linejoin="round"/>' +
      '<path d="M24 22.5c-2.2 0-3.5 1.8-3.5 3.6 0 1.8 1.4 3.6 3.5 5.2 2.1-1.6 3.5-3.4 3.5-5.2 0-1.8-1.3-3.6-3.5-3.6z" fill="none" stroke="#fff" stroke-width="2.4" stroke-linejoin="round"/>'
    ),
    booking: svgWrap("#003580",
      '<path d="M15 13v20M15 13h7.5c3.5 0 5.5 1.8 5.5 4.5s-2 4.5-5.5 4.5H15M15 22h8.8c4 0 6.2 2.2 6.2 5.4S27.8 33 23.8 33H15" fill="none" stroke="#fff" stroke-width="4" stroke-linecap="round" stroke-linejoin="round"/>' +
      '<circle cx="35" cy="30.5" r="3" fill="#00A8E8"/>'
    ),
    cookidoo: svgWrap("#00A651",
      '<path d="M15 27c0-6.5 4-11.5 9-11.5s9 5 9 11.5H15z" fill="none" stroke="#fff" stroke-width="3" stroke-linejoin="round"/>' +
      '<rect x="13" y="27" width="22" height="6.5" rx="3" fill="#fff"/>' +
      '<path d="M24 11.5v4" stroke="#fff" stroke-width="3" stroke-linecap="round"/>'
    ),
    zonaprop: svgWrap("#FF5500",
      '<path d="M11 23.5L24 12l13 11.5" fill="none" stroke="#fff" stroke-width="3.5" stroke-linecap="round" stroke-linejoin="round"/>' +
      '<path d="M15 21.5V35h18V21.5" fill="none" stroke="#fff" stroke-width="3.2" stroke-linejoin="round"/>' +
      '<rect x="21" y="26.5" width="6" height="8.5" rx="1" fill="#fff"/>'
    ),
    myheritage: svgWrap("#FF7B00",
      '<circle cx="24" cy="14" r="3.4" fill="#fff"/>' +
      '<circle cx="15" cy="27" r="3.4" fill="#fff"/>' +
      '<circle cx="33" cy="27" r="3.4" fill="#fff"/>' +
      '<circle cx="24" cy="35" r="2.8" fill="#FFE0B2"/>' +
      '<path d="M24 17.4v14.8M24 22l-7 3.5M24 22l7 3.5" stroke="#fff" stroke-width="2.6" stroke-linecap="round"/>'
    ),
    inshot: svgWrap("#E1306C",
      '<rect x="11" y="13" width="26" height="22" rx="6" fill="none" stroke="#fff" stroke-width="3.2"/>' +
      '<circle cx="24" cy="24" r="5.5" fill="none" stroke="#fff" stroke-width="3"/>' +
      '<circle cx="31.5" cy="18" r="1.8" fill="#fff"/>'
    ),
    pulsar: svgWrap("#00ACC1",
      '<path d="M21 31V14l13-3v17" fill="none" stroke="#fff" stroke-width="3.2" stroke-linecap="round" stroke-linejoin="round"/>' +
      '<circle cx="17.5" cy="31.5" r="4" fill="#fff"/>' +
      '<circle cx="30.5" cy="28.5" r="4" fill="#fff"/>'
    ),
    subway: svgWrap("#F59E0B",
      '<rect x="13" y="12" width="22" height="20" rx="5" fill="#1E3A8A"/>' +
      '<rect x="16" y="15.5" width="16" height="8" rx="2" fill="#93C5FD"/>' +
      '<circle cx="18.5" cy="27.5" r="2" fill="#FDE047"/>' +
      '<circle cx="29.5" cy="27.5" r="2" fill="#FDE047"/>' +
      '<path d="M16 36l3-4M32 36l-3-4" stroke="#1E3A8A" stroke-width="3" stroke-linecap="round"/>'
    ),
    themestore: svgWrap("#7C3AED",
      '<path d="M24 11c-7 0-13 5.2-13 11.7 0 5.5 4.2 9.3 9 9.3h2.2c1.6 0 2.8 1.2 2.8 2.8 0 1.4 1.1 2.2 2.4 2.2 5.4 0 9.6-5.2 9.6-12.1C37 17.2 31.2 11 24 11z" fill="none" stroke="#fff" stroke-width="2.8"/>' +
      '<circle cx="18.5" cy="19.5" r="2.2" fill="#FDE047"/>' +
      '<circle cx="25" cy="16.5" r="2.2" fill="#34D399"/>' +
      '<circle cx="30.5" cy="20.5" r="2.2" fill="#60A5FA"/>'
    ),
    canva: svgWrap("#00C4CC",
      '<path d="M30.5 18.2c-2-2.2-5-3.2-7.8-2.4-4.2 1.2-6.7 5.5-5.8 10 .9 4.5 5 7.4 9.5 6.4 2.2-.5 3.8-1.6 4.9-3.1" fill="none" stroke="#fff" stroke-width="4" stroke-linecap="round"/>'
    ),
    chrome: svgWrap("#FFFFFF",
      '<circle cx="24" cy="24" r="15" fill="#4285F4"/>' +
      '<path d="M24 9a15 15 0 0 1 13 7.5H24z" fill="#EA4335"/>' +
      '<path d="M37 16.5A15 15 0 0 1 24 39l6.5-11.3z" fill="#FBBC04"/>' +
      '<path d="M24 39A15 15 0 0 1 11 16.5L17.5 28z" fill="#34A853"/>' +
      '<circle cx="24" cy="24" r="7" fill="#fff"/>' +
      '<circle cx="24" cy="24" r="5" fill="#4285F4"/>'
    ),
    messages: svgWrap("#1A73E8",
      '<path d="M12 15a4 4 0 0 1 4-4h16a4 4 0 0 1 4 4v12a4 4 0 0 1-4 4H21l-7 6v-6h-0a2 2 0 0 1-2-2V15z" fill="#fff"/>' +
      '<path d="M18 19h12M18 24h8" stroke="#1A73E8" stroke-width="2.6" stroke-linecap="round"/>'
    ),
    contacts: svgWrap("#1A73E8",
      '<circle cx="24" cy="18.5" r="5.5" fill="#fff"/>' +
      '<path d="M13.5 34.5c1.5-5.5 5.5-8 10.5-8s9 2.5 10.5 8" fill="#fff"/>'
    ),
    playstore: svgWrap("#F8FAFC",
      '<path d="M14 11l19 13-19 13z" fill="#34A853"/>' +
      '<path d="M14 11l14 13-14 13z" fill="#4285F4"/>' +
      '<path d="M14 11l14 13 5-3.4z" fill="#FBBC04"/>' +
      '<path d="M14 37l14-13 5 3.4z" fill="#EA4335"/>'
    ),
    gboard: svgWrap("#334155",
      '<rect x="9" y="14" width="30" height="20" rx="4" fill="#E2E8F0"/>' +
      '<path d="M14 19h3m3 0h3m3 0h3m3 0h2M14 24h3m3 0h3m3 0h3m3 0h2M16 29h16" stroke="#334155" stroke-width="2.5" stroke-linecap="round"/>'
    ),
    google: svgWrap("#FFFFFF",
      '<path d="M36 24.4c0-.9-.1-1.7-.2-2.4H24v4.6h6.7c-.3 1.5-1.1 2.8-2.4 3.6v3h3.9c2.3-2.1 3.8-5.2 3.8-8.8z" fill="#4285F4"/>' +
      '<path d="M24 36.5c3.4 0 6.2-1.1 8.2-3l-3.9-3c-1.1.8-2.6 1.2-4.3 1.2-3.3 0-6.1-2.2-7.1-5.2h-4v3.1c2 4 6.2 6.9 11.1 6.9z" fill="#34A853"/>' +
      '<path d="M16.9 26.5a7.3 7.3 0 0 1 0-4.8v-3.1h-4a12.4 12.4 0 0 0 0 11z" fill="#FBBC04"/>' +
      '<path d="M24 16.3c1.8 0 3.5.6 4.8 1.9l3.6-3.6c-2.2-2-5-3.1-8.4-3.1-4.9 0-9.1 2.9-11.1 6.9l4 3.1c1-3 3.8-5.2 7.1-5.2z" fill="#EA4335"/>'
    ),
  };

  // Las 25 tarjetas ordenadas por relevancia y uso diario.
  // categories: "ia" | "dns" | "offline" | "bloqueada" | "sistema"
  const APPS = [
    {
      id: "whatsapp",
      name: "WhatsApp",
      pkg: "com.whatsapp",
      altPkgs: ["com.whatsapp.w4b"],
      icon: "whatsapp",
      cats: ["dns", "sistema"],
      desc: "Estados, Canales, multimedia, enlaces a grupos y apertura externa de videos.",
      policies: [
        { field: "whatsappBlockStatus", label: "Bloquear Estados" },
        { field: "whatsappBlockChannels", label: "Bloquear Canales" },
        { field: "whatsappMediaStrictBlocked", label: "Media estricto (DNS: sin fotos ni videos)" },
        { field: "whatsappMediaBalancedBlocked", label: "Media equilibrado (sin videos ni GIFs)" },
        { field: "whatsappGroupLinksBlocked", label: "Bloquear enlaces a grupos" },
        { field: "whatsappExternalVideoBlocked", label: "Bloquear apertura externa de videos" },
      ],
    },
    {
      id: "maps",
      name: "Google Maps",
      pkg: "com.google.android.apps.maps",
      icon: "maps",
      cats: ["dns"],
      desc: "Corta fotos de lugares, reseñas y panorámicas 360° de Street View; conserva mapas, rutas y horarios.",
      policies: [
        { field: "mapsImagesBlocked", label: "Bloquear imágenes y Street View (DNS)" },
      ],
    },
    {
      id: "spotify",
      name: "Spotify",
      pkg: "com.spotify.music",
      icon: "spotify",
      cats: ["dns"],
      desc: "Corta portadas, videos y Canvas manteniendo la música funcionando.",
      policies: [
        { field: "spotifyImagesBlocked", label: "Bloquear imágenes, videos y Canvas (DNS)" },
      ],
    },
    {
      id: "mercadolibre",
      name: "Mercado Libre",
      pkg: "com.mercadolibre",
      icon: "mercadolibre",
      cats: ["ia", "dns"],
      desc: "Bloqueo DNS de Clips/Mercado Play en la app nativa y versión segura con IA en WebView.",
      policies: [
        { field: "mercadoLibreClipsBlocked", label: "Bloquear Clips y Mercado Play" },
        { field: "safeShoppingMercadoLibre", label: "App segura con IA (WebView)", requiresMaster: true },
      ],
    },
    {
      id: "mercadopago",
      name: "Mercado Pago",
      pkg: "com.mercadopago.wallet",
      icon: "mercadopago",
      cats: ["dns", "sistema"],
      desc: "Bloquea ofertas y acceso al catálogo de Mercado Libre dentro de la billetera.",
      policies: [
        { field: "mercadoPagoBlockOffersAccessibility", label: "Bloquear Ofertas (Accesibilidad)" },
        { field: "mercadoPagoBlockOffersVpn", label: "Bloquear Ofertas (VPN / DNS)" },
        { field: "blockMlInMp", label: "Bloquear Mercado Libre dentro de MP" },
      ],
    },
    {
      id: "santander",
      name: "Santander",
      pkg: "ar.com.santander.rio.mbanking",
      icon: "santander",
      cats: ["sistema"],
      desc: "Frena escapes a navegadores/tiendas externas desde la app bancaria.",
      policies: [
        { field: "santanderBlocked", label: "Bloqueo quirúrgico de navegación externa" },
      ],
    },
    {
      id: "shein",
      name: "SHEIN",
      pkg: "com.zzkko",
      icon: "shein",
      cats: ["ia", "dns"],
      desc: "Bloqueo DNS de fotos/videos en la app nativa o versión segura con IA en WebView.",
      policies: [
        { field: "sheinImagesBlocked", label: "Bloquear imágenes y videos en app nativa (DNS)" },
        { field: "safeShoppingShein", label: "App segura con IA (WebView)", requiresMaster: true },
      ],
    },
    {
      id: "aliexpress",
      name: "AliExpress",
      pkg: "com.alibaba.aliexpresshd",
      icon: "aliexpress",
      cats: ["ia", "dns"],
      desc: "Bloqueo DNS de fotos/videos en la app nativa o versión segura con IA en WebView.",
      policies: [
        { field: "aliExpressImagesBlocked", label: "Bloquear imágenes y videos en app nativa (DNS)" },
        { field: "safeShoppingAliExpress", label: "App segura con IA (WebView)", requiresMaster: true },
      ],
    },
    {
      id: "amazon",
      name: "Amazon",
      pkg: "com.amazon.mShop.android.shopping",
      icon: "amazon",
      cats: ["ia"],
      desc: "CDN mixto (no separable por DNS). Usar la versión segura con IA y suspender la app nativa.",
      policies: [
        { field: "safeShoppingAmazon", label: "App segura con IA (WebView)", requiresMaster: true },
      ],
      quickSuspend: true,
    },
    {
      id: "airbnb",
      name: "Airbnb",
      pkg: "com.airbnb.android",
      icon: "airbnb",
      cats: ["ia"],
      desc: "CDN mixto (no separable por DNS). Usar la versión segura con IA (censura personas y deja ambientes).",
      policies: [
        { field: "safeShoppingAirbnb", label: "App segura con IA (WebView)", requiresMaster: true },
      ],
      quickSuspend: true,
    },
    {
      id: "booking",
      name: "Booking",
      pkg: "com.booking",
      icon: "booking",
      cats: ["ia"],
      desc: "Fotos y JS/CSS comparten cf.bstatic.com. Versión segura con IA en WebView (validar AWS WAF en equipo real).",
      policies: [
        { field: "safeShoppingBooking", label: "App segura con IA (WebView)", requiresMaster: true },
      ],
      quickSuspend: true,
    },
    {
      id: "cookidoo",
      name: "Cookidoo (Thermomix)",
      pkg: "com.vorwerk.cookidoo",
      icon: "cookidoo",
      cats: ["dns"],
      desc: "100 % separable por DNS: corta fotos y videos de assets.tmecosys.com; deja recetas, ingredientes y pasos intactos.",
      policies: [
        { field: "cookidooImagesBlocked", label: "Bloquear fotos y videos (DNS)" },
      ],
    },
    {
      id: "zonaprop",
      name: "ZonaProp",
      pkg: "com.zonaprop.android",
      icon: "zonaprop",
      cats: ["dns"],
      desc: "Corta fotos (imgar.zonapropcdn.com), banners (img10.naventcdn.com) y tours 360° externos.",
      policies: [
        { field: "zonapropImagesBlocked", label: "Bloquear fotos y tours 360° (DNS)" },
      ],
    },
    {
      id: "myheritage",
      name: "MyHeritage",
      pkg: "air.com.myheritage.mobile",
      icon: "myheritage",
      cats: ["dns"],
      desc: "Corta fotos de árboles, registros y galería LiveMemory. Preserva cf.mhcache.com para no romper JS/CSS web.",
      policies: [
        { field: "myheritageImagesBlocked", label: "Bloquear fotos y galería IA (DNS)" },
      ],
    },
    {
      id: "inshot",
      name: "InShot",
      pkg: "com.camerasideas.instashot",
      icon: "inshot",
      cats: ["offline"],
      desc: "Edita video/foto 100 % offline. Al cortar internet bloquea tienda de stickers, GIFs, IA en la nube y anuncios.",
      internetBlock: true,
    },
    {
      id: "pulsar",
      name: "Pulsar Music Player",
      pkg: "com.rhmsoft.pulsar",
      altPkgs: ["com.rhmsoft.pulsar.pro"],
      icon: "pulsar",
      cats: ["offline"],
      desc: "Reproductor local sin descarga de carátulas, fotos de artistas ni Last.fm.",
      internetBlock: true,
    },
    {
      id: "subway",
      name: "Subway Surfers",
      pkg: "com.kiloo.subwaysurf",
      icon: "subway",
      cats: ["offline"],
      desc: "Juego offline sin eventos en vivo ni redes de anuncios.",
      internetBlock: true,
    },
    {
      id: "themestore",
      name: "Samsung Galaxy Themes",
      pkg: "com.samsung.android.themestore",
      icon: "themestore",
      cats: ["bloqueada"],
      badge: "Bloqueada de fábrica",
      badgeCls: "bad",
      desc: "Tienda online de fondos y temas. Suspendida por defecto en LockSuite (no toca themecenter).",
      quickSuspend: true,
      quickHide: true,
    },
    {
      id: "canva",
      name: "Canva",
      pkg: "com.canva.editor",
      icon: "canva",
      cats: ["bloqueada"],
      badge: "No kosher (IA / stock abierto)",
      badgeCls: "bad",
      desc: "Incluye generador IA sin filtro y apps de terceros embebidas. Incluida en el catálogo de no kosher.",
      quickSuspend: true,
      quickHide: true,
    },
    {
      id: "chrome",
      name: "Google Chrome",
      pkg: "com.android.chrome",
      icon: "chrome",
      cats: ["sistema"],
      desc: "Políticas administradas por Device Owner (SafeSearch, sin incógnito, sin DoH) y modo lista blanca.",
      policies: [
        { field: "chromePolicyEnabled", label: "Políticas seguras en Chrome (DO)" },
        { field: "chromeWhitelistOnly", label: "Chrome solo Lista Blanca (URLBlocklist *)" },
      ],
    },
    {
      id: "messages",
      name: "Google Mensajes",
      pkg: "com.google.android.apps.messaging",
      icon: "messages",
      cats: ["sistema"],
      desc: "Bloquea el bot Gemini dentro de Mensajes conservando SMS/RCS con personas.",
      policies: [
        { field: "geminiMessagesBlocked", label: "Bloquear Gemini en Mensajes" },
      ],
    },
    {
      id: "contacts",
      name: "Google Contactos",
      pkg: "com.google.android.contacts",
      icon: "contacts",
      cats: ["sistema"],
      desc: "Bloquea el selector de fotos e ilustraciones en contactos.",
      policies: [
        { field: "contactPhotoPickerBlocked", label: "Bloquear selector de fotos/ilustraciones" },
      ],
    },
    {
      id: "playstore",
      name: "Google Play Store",
      pkg: "com.android.vending",
      icon: "playstore",
      cats: ["dns", "sistema"],
      desc: "Modo confinado sin imágenes, suspensión, bloqueo por Accesibilidad y visibilidad de Tienda clásica.",
      policies: [
        { field: "playStoreOpenNoImages", label: "Play confinada sin imágenes" },
        { field: "playStoreAppBlocked", label: "Bloquear app Play Store" },
        { field: "playStoreAccessibilityBlocked", label: "Bloquear Play Store (Accesibilidad)" },
        { field: "classicStoreEnabled", label: "Mostrar Tienda clásica (APKs directos)" },
      ],
    },
    {
      id: "gboard",
      name: "Gboard (GIFs / Tenor)",
      pkg: "com.google.android.inputmethod.latin",
      icon: "gboard",
      cats: ["dns"],
      desc: "Corta búsquedas de GIFs y stickers de Tenor/GIPHY en teclados y chats.",
      policies: [
        { field: "gifsBlocked", label: "Bloquear GIFs y Stickers (Tenor)" },
      ],
    },
    {
      id: "google",
      name: "Asistente y Cuenta Google",
      pkg: "com.google.android.googlequicksearchbox",
      icon: "google",
      cats: ["sistema"],
      desc: "Bloquea Asistente, Gemini, Circle to Search y ajustes web de la cuenta Google (historial YouTube).",
      policies: [
        { field: "assistantBlocked", label: "Bloquear Asistente / Gemini / Circle to Search" },
        { field: "googleAccountWebBlocked", label: "Bloquear ajustes web de Cuenta Google" },
        { field: "googleAccountBlockStrict", label: "Modo estricto (ninguna pantalla de Cuenta)" },
      ],
    },
  ];

  const POLICY_FIELDS = new Set(["safeShoppingEnabled"]);
  APPS.forEach((a) => {
    (a.policies || []).forEach((p) => POLICY_FIELDS.add(p.field));
  });

  function iconSvg(key) {
    return ICONS[key] || svgWrap("#334155", '<text x="24" y="30" text-anchor="middle" fill="#fff" font-size="18" font-family="sans-serif">?</text>');
  }

  function norm(s) {
    return String(s || "").normalize("NFD").replace(/[\u0300-\u036f]/g, "").toLowerCase();
  }

  function matchesQuery(rawQ) {
    const q = norm((rawQ || "").trim());
    if (!q) return false;
    return APPS.some((a) => {
      if (norm(a.name).includes(q) || norm(a.pkg).includes(q) || norm(a.desc).includes(q)) return true;
      if ((a.altPkgs || []).some((p) => norm(p).includes(q))) return true;
      return (a.policies || []).some((p) => norm(p.label).includes(q) || norm(p.field).includes(q));
    });
  }

  function findInstalledApp(app, instaladas) {
    if (!instaladas) return null;
    if (instaladas[app.pkg]) return instaladas[app.pkg];
    for (const alt of (app.altPkgs || [])) {
      if (instaladas[alt]) return instaladas[alt];
    }
    return null;
  }

  function findPlayIconUrl(app, tpGlobal) {
    if (!Array.isArray(tpGlobal)) return "";
    const row = tpGlobal.find((r) => r && r.packageName === app.pkg && r.iconUrl);
    return row ? String(row.iconUrl) : "";
  }

  window.LSAppBlocks = {
    APPS,
    POLICY_FIELDS,
    iconSvg,
    matchesQuery,
    findInstalledApp,
    findPlayIconUrl,
    norm,
  };
})();
