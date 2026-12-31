// ARCHIVO GENERADO — NO EDITAR A MANO.
//
// Lo genera `tools/gen_catalog_js.py` desde
// `app/src/main/java/com/ejemplo/locksuite/mdm/WhitelistCatalog.kt`, que es la
// fuente de verdad: el Kotlin es el que decide qué dominio resuelve en el celular.
// Esta copia existe solo para que el panel pueda DIBUJAR la lista y ofrecer
// corregirla; las correcciones se guardan en `globalSettings/whitelist/custom`
// (campos `allow`, `block` y `unblock`) y NUNCA acá.
//
// Para regenerarlo:  python tools/gen_catalog_js.py
// Para verificarlo:  python tools/gen_catalog_js.py --check
window.LOCKSUITE_CATALOG = {
  "apps": [
    {
      "pkg": "com.waze",
      "label": "Waze",
      "allow": [
        "waze.com",
        "wazestatic.com",
        "waze-cdn.com"
      ],
      "block": [
        "support.waze.com",
        "help.waze.com",
        "forum.waze.com",
        "blog.waze.com",
        "careers.waze.com"
      ],
      "note": "Los mapas salen por googleapis.com/gstatic.com (infraestructura)."
    },
    {
      "pkg": "com.didiglobal.passenger",
      "label": "DiDi",
      "allow": [
        "didiglobal.com",
        "xiaojukeji.com",
        "diditaxi.com.cn",
        "didistatic.com"
      ],
      "block": [
        "game.diditaxi.com.cn",
        "minigame.didiglobal.com",
        "play.didiglobal.com",
        "game.xiaojukeji.com",
        "drama.didiglobal.com",
        "webcast.didiglobal.com",
        "live.didiglobal.com"
      ],
      "note": "DiDi mete juegos, streaming y video dentro de la app: por eso los 7 bloqueos."
    },
    {
      "pkg": "com.mercadopago.wallet",
      "label": "Mercado Pago",
      "allow": [
        "mercadopago.com",
        "mercadopago.com.ar",
        "mercadolibre.com",
        "mercadolibre.com.ar",
        "mlstatic.com",
        "login-mobile.mercadolibre.com",
        "mobile.mercadolibre.com",
        "mobile.mercadolibre.com.ar",
        "www.mercadolibre.com",
        "www.mercadolibre.com.ar"
      ],
      "block": [
        "click1.mercadolibre.com",
        "click1.mercadolibre.com.ar",
        "listado.mercadolibre.com",
        "listado.mercadolibre.com.ar",
        "snoopy.mercadolibre.com",
        "snoopy.mercadolibre.com.ar",
        "ofertas.mercadopago.com.ar",
        "ofertas.mercadolibre.com.ar",
        "discounts-center.mercadopago.com"
      ],
      "note": "PAGOS: probar una transferencia real en simulación antes de pasar a estricto. "
    },
    {
      "pkg": "com.google.android.apps.walletnfcrel",
      "label": "Google Wallet / Pay",
      "allow": [
        "pay.google.com",
        "wallet.google.com",
        "payments.google.com",
        "paymentsresources.googleapis.com"
      ],
      "block": [],
      "note": "El pago NFC en sí no usa DNS; lo que resuelve es el alta de la tarjeta."
    },
    {
      "pkg": "ar.com.personalpay",
      "label": "Personal Pay",
      "allow": [
        "personalpay.com.ar",
        "personal.com.ar",
        "telecom.com.ar",
        "personalpay.com"
      ],
      "block": [],
      "note": "Sin fuente pública de sus dominios de backend: ES DE LAS QUE MÁS NECESITA LA SIMULACIÓN."
    },
    {
      "pkg": "com.google.android.gm",
      "label": "Gmail",
      "allow": [
        "mail.google.com",
        "gmail.com",
        "inbox.google.com"
      ],
      "block": [],
      "note": "Las imágenes remotas de los correos vienen de dominios de terceros: con la lista blanca estricta no van a cargar. Es el comportamiento deseado, pero conviene saberlo."
    },
    {
      "pkg": "com.google.android.apps.dynamite",
      "label": "Google Chat",
      "allow": [
        "chat.google.com"
      ],
      "block": [
        "tenor.googleapis.com",
        "tenor.com",
        "giphy.com"
      ],
      "note": "Chat tiene selector de GIF propio: por eso los bloqueos aunque esté permitida. Los audios y adjuntos se descargan de usercontent.google.com (infraestructura)."
    },
    {
      "pkg": "com.google.android.apps.messaging",
      "label": "Google Messages",
      "allow": [
        "messages.google.com",
        "jibe.google.com",
        "instantmessaging-pa.googleapis.com"
      ],
      "block": [
        "tenor.googleapis.com",
        "tenor.com",
        "media.tenor.com",
        "giphy.com",
        "gboard-stickers.googleapis.com"
      ],
      "note": "RCS pasa por jibe.google.com; si los mensajes quedan en 'enviando', mirar ahí primero."
    },
    {
      "pkg": "com.google.android.apps.docs",
      "label": "Google Drive",
      "allow": [
        "drive.google.com",
        "docs.google.com",
        "drive.usercontent.google.com"
      ],
      "block": [],
      "note": "Los archivos se descargan de googleusercontent.com (infraestructura)."
    },
    {
      "pkg": "com.ubercab",
      "label": "Uber",
      "allow": [
        "uber.com",
        "uber-assets.com",
        "uberinternal.com"
      ],
      "block": [],
      "note": "Uber sirve buena parte de sus recursos desde CloudFront: si con la lista estricta no carga, es el grupo 'CDN compartidos'."
    },
    {
      "pkg": "com.google.android.apps.adm",
      "label": "Localizador de dispositivos",
      "allow": [
        "androiddeviceregistration-pa.googleapis.com",
        "maps.google.com",
        "khm.google.com",
        "khms.google.com",
        "khm0.google.com",
        "khm1.google.com",
        "khm2.google.com",
        "khm3.google.com",
        "khms0.google.com",
        "khms1.google.com",
        "khms2.google.com",
        "khms3.google.com",
        "mt.google.com",
        "mt0.google.com",
        "mt1.google.com",
        "mt2.google.com",
        "mt3.google.com",
        "mts.google.com",
        "mts0.google.com",
        "mts1.google.com",
        "mts2.google.com",
        "mts3.google.com"
      ],
      "block": [],
      "note": "Permite inicialización de mapas y descarga de teselas en la app. A propósito NO se permite google.com/android/find (interfaz web)."
    },
    {
      "pkg": "life.channel.accurate.local.weather.forecast",
      "label": "Centro de información / Clima",
      "allow": [
        "koshersystem.com",
        "hm-news.co.il",
        "lomdaat.co.il"
      ],
      "block": [],
      "note": "⚠️ El paquete que pasaste es 'מרכז המידע' (Centro de información) de Lomdaat, no una app de clima genérica. Su API es news-api.koshersystem.com. Verificá que sea la que querías."
    },
    {
      "pkg": "com.lionscribe.hebdate",
      "label": "HebDate (calendario hebreo)",
      "allow": [
        "lionscribe.com"
      ],
      "block": [],
      "note": "Calendario mayormente offline: es probable que no necesite ningún dominio."
    },
    {
      "pkg": "fm.jewishmusic.application",
      "label": "Zing Music",
      "allow": [
        "zingmusic.app",
        "jewishmusic.fm"
      ],
      "block": [],
      "note": "El streaming del audio puede salir por un CDN: si reproduce cero segundos, mirar la auditoría."
    },
    {
      "pkg": "com.lomdaat.apps.music",
      "label": "Jusic",
      "allow": [
        "jusic.app",
        "jusic.co",
        "lomdaat.co.il",
        "koshersystem.com"
      ],
      "block": [],
      "note": "Mismo desarrollador que el Centro de información (Lomdaat): comparten infraestructura."
    },
    {
      "pkg": "com.whatsapp",
      "label": "WhatsApp",
      "allow": [
        "whatsapp.com",
        "whatsapp.net",
        "wa.me",
        "fbcdn.net"
      ],
      "block": [],
      "note": "Estados y Canales se bloquean por Capa 3 (accesibilidad), no por DNS: comparten los mismos dominios que los chats."
    },
    {
      "pkg": "com.google.android.apps.tachyon",
      "label": "Google Meet",
      "allow": [
        "meet.google.com",
        "tachyon.googleapis.com"
      ],
      "block": [],
      "note": "El audio/video va por UDP directo a IP de Google, sin DNS: si la llamada conecta y no hay imagen, no es este filtro."
    },
    {
      "pkg": "com.google.android.apps.meetings",
      "label": "Google Meet (app aparte)",
      "allow": [
        "meet.google.com",
        "tachyon.googleapis.com"
      ],
      "block": [],
      "note": "Google tiene dos paquetes distintos según el equipo: se permiten los dos."
    },
    {
      "pkg": "com.beatmobile.ak",
      "label": "Ajdut Kosher",
      "allow": [
        "kosher.org.ar",
        "beatmobile.com.ar"
      ],
      "block": [],
      "note": "Desarrollador Beatmobile; el sitio de la certificación es kosher.org.ar. Confirmar con la simulación."
    },
    {
      "pkg": "com.thetransitapp.droid",
      "label": "Transit",
      "allow": [
        "transitapp.com",
        "thetransitapp.com",
        "transit.land",
        "mapbox.com",
        "maps.google.com",
        "khm.google.com",
        "khms.google.com",
        "khm0.google.com",
        "khm1.google.com",
        "khm2.google.com",
        "khm3.google.com",
        "khms0.google.com",
        "khms1.google.com",
        "khms2.google.com",
        "khms3.google.com",
        "mt.google.com",
        "mt0.google.com",
        "mt1.google.com",
        "mt2.google.com",
        "mt3.google.com",
        "mts.google.com",
        "mts0.google.com",
        "mts1.google.com",
        "mts2.google.com",
        "mts3.google.com"
      ],
      "block": [],
      "note": "Usa Google Maps SDK para mapas y rutas, Mapbox y CDN compartidos."
    },
    {
      "pkg": "com.google.android.apps.chromecast.app",
      "label": "Google Home",
      "allow": [
        "home.google.com",
        "googlecast.com"
      ],
      "block": [],
      "note": "El control de los dispositivos es local (mDNS), no pasa por este filtro."
    },
    {
      "pkg": "com.tuya.smartlife",
      "label": "Smart Life (Tuya)",
      "allow": [
        "tuya.com",
        "tuyaus.com",
        "tuyaeu.com",
        "tuyacn.com",
        "tuyain.com",
        "smart-life.com"
      ],
      "block": [],
      "note": "Tuya asigna región por cuenta: en Argentina cae en tuyaus.com, pero se permiten las cuatro regiones para no romper cuentas viejas."
    },
    {
      "pkg": "com.google.android.apps.translate",
      "label": "Traductor de Google",
      "allow": [
        "translate.googleapis.com"
      ],
      "block": [
        "translate.google.com"
      ],
      "note": "translate.google.com queda BLOQUEADO a propósito: es un proxy de navegación. La app usa translate.googleapis.com y funciona igual."
    },
    {
      "pkg": "com.google.android.keep",
      "label": "Google Keep",
      "allow": [
        "keep.google.com"
      ],
      "block": [],
      "note": ""
    },
    {
      "pkg": "com.google.android.contacts",
      "label": "Contactos de Google",
      "allow": [
        "contacts.google.com",
        "people-pa.googleapis.com"
      ],
      "block": [],
      "note": "El selector de foto de contacto ya tiene su propio bloqueo (B.47)."
    },
    {
      "pkg": "com.google.android.calendar",
      "label": "Calendario de Google",
      "allow": [
        "calendar.google.com"
      ],
      "block": [],
      "note": ""
    },
    {
      "pkg": "com.locksuite.maps",
      "label": "Mapas sin internet",
      "allow": [
        "osmand.net",
        "openstreetmap.org",
        "cdn.proj.org"
      ],
      "block": [
        "facebook.com",
        "twitter.com",
        "x.com",
        "youtube.com",
        "vk.com"
      ],
      "note": "Navegación y mapas vectoriales offline de OpenStreetMap (auto, transporte público y a pie), sin navegadores ni rastreadores."
    },
    {
      "pkg": "ar.vaad.catalogo.app",
      "label": "Iahadut HaTorah",
      "allow": [
        "kosher.org.ar",
        "iahadut.org.ar",
        "vaad.org.ar"
      ],
      "block": [],
      "note": "Catálogo de certificación kosher en Argentina (Iahadut HaTorah). Confirmar con la simulación."
    },
    {
      "pkg": "ar.com.bancar.uala",
      "label": "Ualá",
      "allow": [
        "uala.com.ar",
        "uala.ar",
        "uala.io",
        "ua.la",
        "bancar.com.ar",
        "uilo.com.ar",
        "wilobank.com",
        "ualabis.com.ar",
        "ualafondos.com.ar",
        "ualainversiones.com.ar",
        "ualintec.com.ar",
        "coelsa.com.ar",
        "prismamediosdepago.com",
        "servicios.renaper.gob.ar",
        "cdn.auth0.com",
        "uala-arg-app-prod.us.auth0.com",
        "uala-arg-bank-app-prod.us.auth0.com"
      ],
      "block": [
        "blog.uala.com.ar",
        "www.uala.com.ar",
        "promocionesuala.bonda.com",
        "seguros.uala.com.ar",
        "prestamos.uala.com.ar"
      ],
      "note": "Billetera digital Ualá Argentina. Se bloquea blog/web/promos."
    },
    {
      "pkg": "com.brubank",
      "label": "Brubank",
      "allow": [
        "brubank.com",
        "brubank.com.ar",
        "coelsa.com.ar",
        "payway.com.ar",
        "prismamediosdepago.com",
        "servicios.renaper.gob.ar",
        "acuant.net",
        "saas-api.incodesmile.com"
      ],
      "block": [
        "blog.brubank.com",
        "help.brubank.com",
        "www.brubank.com",
        "www.brubank.com.ar"
      ],
      "note": "Banco digital Brubank Argentina."
    },
    {
      "pkg": "com.mosync.app_Banco_Galicia",
      "label": "Banco Galicia",
      "allow": [
        "galicia.ar",
        "bancogalicia.com.ar",
        "galiciamas.com.ar",
        "coelsa.com.ar",
        "prismamediosdepago.com",
        "modo.com.ar",
        "servicios.renaper.gob.ar"
      ],
      "block": [
        "beneficios.galicia.ar",
        "catalogodepromociones.galicia.ar",
        "finanzasamano.galicia.ar",
        "tienda.galicia.ar",
        "quiero.com.ar",
        "www.quiero.com.ar"
      ],
      "note": "Banca móvil Banco Galicia Argentina. Se bloquean tienda y promociones."
    },
    {
      "pkg": "ar.com.santander.rio.mbanking",
      "label": "Santander",
      "allow": [
        "santander.com.ar",
        "santanderrio.com.ar",
        "coelsa.com.ar",
        "prismamediosdepago.com",
        "modo.com.ar",
        "servicios.renaper.gob.ar"
      ],
      "block": [
        "www.santander.com.ar",
        "ayuda.santander.com.ar"
      ],
      "note": "Banca móvil Santander Argentina (complementado con el bloqueo quirúrgico de WebViews externos)."
    }
  ],
  "infrastructure": [
    "mtalk.google.com",
    "mtalk4.google.com",
    "alt1-mtalk.google.com",
    "alt2-mtalk.google.com",
    "alt3-mtalk.google.com",
    "alt4-mtalk.google.com",
    "alt5-mtalk.google.com",
    "alt6-mtalk.google.com",
    "alt7-mtalk.google.com",
    "alt8-mtalk.google.com",
    "device-provisioning.googleapis.com",
    "play.google.com",
    "android.clients.google.com",
    "play.googleapis.com",
    "playatoms-pa.googleapis.com",
    "dl.google.com",
    "gvt1.com",
    "gvt2.com",
    "gvt3.com",
    "googleusercontent.com",
    "usercontent.google.com",
    "ggpht.com",
    "googleapis.com",
    "gstatic.com",
    "connectivitycheck.gstatic.com",
    "connectivitycheck.android.com",
    "clients3.google.com",
    "clients4.google.com",
    "connect.klm.com",
    "wifi.klm.com",
    "klm.com",
    "flyingblue.com",
    "airfranceklm.com",
    "viasat.com",
    "airfrance.viasat.com",
    "klm.viasat.com",
    "panasonic.aero",
    "pacx.aero",
    "gogoair.com",
    "inflightinternet.com",
    "onair.aero",
    "boardconnect.aero",
    "time.google.com",
    "time.android.com",
    "ntp.org",
    "pki.goog",
    "lencr.org",
    "digicert.com",
    "amazontrust.com",
    "sectigo.com",
    "globalsign.com",
    "accounts.google.com",
    "oauth2.googleapis.com",
    "cable.ua5v.com",
    "locksuite.download",
    "locksuite-nueva.web.app",
    "locksuite-nueva.firebaseapp.com",
    "firebaseio.com",
    "firebasedatabase.app",
    "cloudfunctions.net",
    "firebaseinstallations.googleapis.com",
    "identitytoolkit.googleapis.com",
    "securetoken.googleapis.com",
    "ospserver.net",
    "samsungdm.com"
  ],
  "blockAlways": [
    "tenor.googleapis.com",
    "tenor.com",
    "giphy.com",
    "gboard-stickers.googleapis.com",
    "youtubei.googleapis.com",
    "youtube.googleapis.com",
    "youtubeembeddedplayer.googleapis.com",
    "youtubeanalytics.googleapis.com",
    "youtubereporting.googleapis.com",
    "yt3.ggpht.com",
    "discover.google.com",
    "rides.sng.link",
    "apps.apple.com",
    "x.com",
    "webcache.googleusercontent.com",
    "translate.googleusercontent.com",
    "translate.goog",
    "croxyproxy.com",
    "proxysite.com",
    "torproject.org",
    "dns.google",
    "dns.google.com",
    "dns64.dns.google",
    "cloudflare-dns.com",
    "mozilla.cloudflare-dns.com",
    "chrome.cloudflare-dns.com",
    "family.cloudflare-dns.com",
    "security.cloudflare-dns.com",
    "odoh.cloudflare-dns.com",
    "dns.cloudflare.com",
    "one.one.one.one",
    "1dot1dot1dot1.cloudflare-dns.com",
    "dns.quad9.net",
    "dns9.quad9.net",
    "dns10.quad9.net",
    "dns11.quad9.net",
    "doh.opendns.com",
    "doh.familyshield.opendns.com",
    "dns.adguard.com",
    "dns.adguard-dns.com",
    "dns-unfiltered.adguard.com",
    "dns.nextdns.io",
    "doh.cleanbrowsing.org",
    "dns.mullvad.net",
    "doh.dns.sb",
    "dns.alidns.com",
    "doh.pub",
    "freedns.controld.com",
    "wikimedia-dns.org",
    "doh.dns.apple.com",
    "use-application-dns.net",
    "mask.icloud.com",
    "mask-h2.icloud.com",
    "parodebondis.com.ar",
    "torrezm.dev",
    "itunes.apple.com",
    "doubleclick.net",
    "googlesyndication.com",
    "googleadservices.com",
    "imasdk.googleapis.com",
    "fundingchoicesmessages.google.com",
    "mediation.goog",
    "admob-gmats.uc.r.appspot.com",
    "unityads.unity3d.com",
    "unity3dusercontent.com"
  ],
  "sharedCdn": [
    "cloudfront.net",
    "akamaized.net",
    "akamaihd.net",
    "akamai.net",
    "fastly.net",
    "cloudflare.com",
    "cdn77.org",
    "bunnycdn.com",
    "b-cdn.net"
  ],
  "neverBlock": [
    "com.ejemplo.locksuite",
    "com.android.vending",
    "com.google.android.gms",
    "com.google.android.gsf",
    "com.android.settings",
    "com.android.phone",
    "com.android.dialer",
    "com.google.android.dialer",
    "com.android.systemui",
    "com.android.providers.telephony",
    "com.android.captiveportallogin"
  ]
};
