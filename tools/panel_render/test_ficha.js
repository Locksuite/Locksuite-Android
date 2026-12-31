// Pruebas de la ficha completa (celular.html + comun.js + celular.js) con Firebase y
// Cloud Function FALSOS (ver README.md). Sin red y sin tocar el Firebase de verdad.
//
// 1. El contrato de LS.sendCommand (applied / pendiente / falla) y el «Canal de comandos».
// 2. (26/10/2026, B.98) La ficha rearmada: que esté TODO lo de la vista rápida y que cada
//    control mande el comando correcto, con el paquete correcto; la sección
//    Actualizaciones (estado en vivo, camino, barra, paso a paso, cancelar, último
//    resultado, elegir el camino); Diagnóstico; archivar; olvidar el PIN; y que en un
//    teléfono (390 px) ninguna sección se salga de la pantalla.
const { chromium } = require('playwright');
const path = require('path');
const now = Date.now();

const APPS_DEV1 = {
  com_whatsapp: { packageName: "com.whatsapp", label: "WhatsApp", appType: "Usuario", isHidden: false, isSuspended: false,
    isWebViewBlocked: false, isInternetBlocked: false, isCritical: false, versionName: "2.24.1", versionCode: 241 },
  com_waze: { packageName: "com.waze", label: "Waze", appType: "Usuario", isHidden: false, isSuspended: true,
    isWebViewBlocked: true, isInternetBlocked: false, isCritical: false, versionName: "4.9", versionCode: 1049 },
  com_kiloo_subwaysurf: { packageName: "com.kiloo.subwaysurf", label: "Subway Surfers", appType: "Usuario", isHidden: false, isSuspended: false,
    isWebViewBlocked: false, isInternetBlocked: false, isCritical: false, versionName: "3.36.0", versionCode: 3360 },
  com_android_vending: { packageName: "com.android.vending", label: "Play Store", appType: "Sistema", isHidden: false, isSuspended: true,
    isWebViewBlocked: false, isInternetBlocked: false, isCritical: false, versionName: "40.1", versionCode: 84 },
  com_android_phone: { packageName: "com.android.phone", label: "Teléfono", appType: "Sistema", isHidden: false, isSuspended: false,
    isWebViewBlocked: false, isInternetBlocked: false, isCritical: true, versionName: "14", versionCode: 34 }
};

const SEED = {
  authorizedAdminsUids: { admin1: true }, globalSettings: {},
  storeApps: { com_waze: { label: "Waze", packageName: "com.waze", apkUrl: "https://x/waze.apk", sha256: "a".repeat(64) } },
  devices: {
    dev1: { deviceName: "itzi", model: "Cat", lastSeen: now - 30000, fcmToken: "tok1", hasPinConfigured: true,
      trustedAdmins: { admin1: true }, versionName: "0.6.68", versionCode: 131, apps: APPS_DEV1,
      allowedPackages: ["com.whatsapp", "com.android.dialer"], hideSuspendedApps: false, enrollmentPending: true,
      commandAcks: { old1: { status: "applied", command: "BLOCK_WIFI", timestamp: now - 3600000 } },
      updateFlow: { running: true, packageName: "com.waze", stage: "HOSTED_DOWNLOADING", statusText: "Descargando de la Tienda de LockSuite... 45%",
        route: "HOSTED", routePref: "auto", routeWhy: "A esta app no la instaló Google Play.", progress: 45, installer: "com.ejemplo.locksuite",
        versionBefore: "4.9 (1049)", source: "panel", cancelable: true, startedAt: now - 20000, keyguardLocked: false, stepsCount: 3 },
      updateFlowSteps: [
        { t: now - 20000, k: "info", m: "Pedido desde el panel: actualizar Waze (versión 4.9, código 1049)." },
        { t: now - 19000, k: "info", m: "Camino elegido: copia de la Tienda de LockSuite, en silencio." },
        { t: now - 18000, k: "act", m: "Descargando de la Tienda de LockSuite" }
      ] },
    dev2: { deviceName: "R shaul said", model: "Q-Tel Q1", lastSeen: now - 60000, fcmTokenError: "SERVICE_NOT_AVAILABLE",
      pendingCommands: { k1: { data: { command: "BLOCK_WHATSAPP_STATUS", commandId: "k1", timestamp: String(now - 120000), signature: "x" }, queuedAt: now - 120000, expiresAt: now + 86400000 } } },
    dev3: { deviceName: "nuevo", model: "X", lastSeen: now - 10000, mailboxLive: true, mailboxLastCheckAt: now - 5000, mailboxLastResult: "sin pendientes" },
    dev4: { deviceName: "viejo", model: "Y", lastSeen: now - 10000, fcmToken: "tok4", versionName: "0.6.67", versionCode: 130,
      apps: { com_whatsapp: APPS_DEV1.com_whatsapp },
      updateFlow: { running: false, lastResult: "NO_SPACE", lastResultPackage: "com.whatsapp", lastResultReason: "Faltan 180 MB", lastResultAt: now - 60000, freeSpaceMb: 120 },
    },
    // Como «Shuli» de la captura del dueño (1/11/2026, B.104): celular nuevo cuyo PIN no llegó a la nube.
    // Sin hasPinConfigured ni trustedAdmins; el celular dejó anotado por qué no pudo publicarlo.
    dev5: { deviceName: "Shuli", model: "Google Pixel", lastSeen: now - 10000, fcmToken: "tok5", versionName: "0.6.69", versionCode: 132,
      pinPublishError: "verificador: Permission denied" }
  }
};

let fallas = 0; const ok = (c, m) => { console.log((c ? "ok   " : "FALLA") + " " + m); if (!c) fallas++; };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

(async () => {
  const b = await chromium.launch();
  const p = await b.newPage({ viewport: { width: 1300, height: 900 } });
  const errores = []; p.on('pageerror', e => errores.push(e.message)); p.on('console', m => { if (m.type() === 'error') errores.push(m.text()); });
  p.on('dialog', d => d.accept());   // los confirm() de la ficha se aceptan
  await p.addInitScript(s => { window.__SEED__ = s; }, SEED);

  // ══ 1. Contrato de LS.sendCommand y «Canal de comandos» (B.95) ══════════════════════
  await p.goto('file://' + path.resolve('celular.html') + '?id=dev2');
  await p.waitForTimeout(1500);
  const resumen = await p.evaluate(() => (document.getElementById('c-salud') || {}).textContent || '');
  ok(/Canal de comandos/.test(resumen) && /sin FCM/.test(resumen) && /1 en su buzón/.test(resumen), 'Resumen: «Canal de comandos» sin FCM y 1 en su buzón → ' + resumen.replace(/\s+/g, ' ').slice(0, 220));
  const avisos = await p.evaluate(() => document.body.textContent.includes('no está escuchando su buzón en vivo'));
  ok(avisos, 'Resumen: aviso de equipo sin FCM y sin escucha en vivo');
  const r1 = await p.evaluate(async () => { window.__fnMode = 'fcm_old'; setTimeout(() => __deviceApplies('dev1', __lastCid, null), 500); return await LS.sendCommand('dev1', 'BLOCK_WIFI', null, null, {}); });
  ok(r1.ok && r1.status === 'applied', '1) FCM salió (Function vieja): espera y devuelve applied ' + JSON.stringify(r1));
  const t0 = Date.now();
  const r2 = await p.evaluate(async () => { window.__fnMode = 'notoken_old'; return await LS.sendCommand('dev2', 'BLOCK_WIFI', null, null, {}); });
  const dt = Date.now() - t0;
  ok(r2.ok && r2.pendiente && dt < 4000, '2) sin FCM ni escucha en vivo: pendiente en ~1,5 s (' + dt + ' ms), sin trabar ' + JSON.stringify(r2).slice(0, 160));
  const r3 = await p.evaluate(async () => { window.__fnMode = 'notoken_new'; setTimeout(() => __deviceApplies('dev3', __lastCid, null), 1000); return await LS.sendCommand('dev3', 'BLOCK_WIFI', null, null, {}); });
  ok(r3.ok && r3.status === 'applied' && /buzón/.test(r3.reason), '3) sin FCM con escucha en vivo: espera y llega applied ' + JSON.stringify(r3));
  const r4 = await p.evaluate(async () => { window.__fnMode = 'fcm_new'; setTimeout(() => __deviceApplies('dev1', __lastCid, null, null, 'rejected'), 300); return await LS.sendCommand('dev1', 'BLOCK_WIFI', null, null, {}); });
  ok(!r4.ok && r4.status === 'rejected', '4) rechazo real: ok=false ' + JSON.stringify(r4));
  const txt = await p.evaluate(() => LS.resultado({ ok: true, pendiente: true, reason: 'x' }, 'Listo.'));
  ok(txt[1] === 'warn' && /^⏳/.test(txt[0]), '5) LS.resultado: pendiente se avisa con ⏳ y tipo warn, nunca ✓ ' + JSON.stringify(txt));

  // ══ 2. La ficha rearmada (B.98) ═════════════════════════════════════════════════
  await p.goto('file://' + path.resolve('celular.html') + '?id=dev1');
  await p.waitForTimeout(1200);

  // Todas las secciones visibles por defecto existen (y whitelist permanece oculta con whitelistEnabled=false).
  const secciones = await p.evaluate(() => [...document.querySelectorAll('#c-rail button:not(.hidden)')].map(x => x.dataset.sec));
  ok(['resumen', 'rapida', 'celapps', 'politicas', 'actualizaciones', 'dns', 'tiendaplay', 'acciones', 'diag']
    .every(s => secciones.includes(s)) && !secciones.includes('whitelist'),
    'riel con todas las secciones y whitelist oculta por defecto: ' + secciones.join(','));
  for (const s of secciones) {
    await p.click('#c-rail button[data-sec="' + s + '"]');
    const visible = await p.evaluate((s) => { const el = document.querySelector('.ls-section[data-sec="' + s + '"]'); return !!el && el.offsetHeight > 0; }, s);
    if (!visible) ok(false, 'la sección ' + s + ' no se ve al tocarla en el riel');
  }
  ok(true, 'cada sección se muestra al tocarla en el riel');

  // Resumen: «Terminar alta» (antes solo en la pestaña de QR del panel).
  await p.click('#c-rail button[data-sec="resumen"]');
  const n0 = await p.evaluate(() => __calls.length);
  await p.evaluate(() => { window.__fnMode = 'fcm_new'; });
  await p.click('#c-alta-btn');
  await sleep(200);
  const altaCmd = await p.evaluate((n0) => __calls.slice(n0).map(c => c.command), n0);
  ok(altaCmd.includes('FINISH_ENROLLMENT'), 'Resumen: «Terminar alta» manda FINISH_ENROLLMENT ' + JSON.stringify(altaCmd));
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  ok(await p.evaluate(() => /Actualizando Waze/.test(document.getElementById('c-upd-resumen').textContent)), 'Resumen: tarjeta con la actualización en curso');

  // ── Apps del celular ──
  await p.click('#c-rail button[data-sec="celapps"]');
  await sleep(150);
  const lista = await p.evaluate(() => [...document.querySelectorAll('#c-inst .ls-irow')].map(x => x.dataset.pkg));
  ok(lista.includes('com.whatsapp') && lista.includes('com.waze') && !lista.includes('com.android.vending') && !lista.includes('com.android.phone'),
    'Apps del celular: por omisión las del usuario, sin Play Store ni las del sistema: ' + JSON.stringify(lista));
  const chipsWaze = await p.evaluate(() => document.querySelector('#c-inst .ls-irow[data-pkg="com.waze"]').textContent);
  ok(/suspendida/.test(chipsWaze) && /sin web/.test(chipsWaze) && /v4\.9/.test(chipsWaze),
    'Apps del celular: chips de estado y versión de Waze → ' + chipsWaze.replace(/\s+/g, ' ').slice(0, 160));

  // Ocultar WhatsApp → HIDE_APP con el paquete; ⏳ hasta que el celular reporta.
  let n = await p.evaluate(() => __calls.length);
  await p.click('#c-inst .ls-irow[data-pkg="com.whatsapp"] button[data-acc="oculta"]');
  await sleep(250);
  const hide = await p.evaluate((n) => __calls.slice(n)[0], n);
  ok(hide && hide.command === 'HIDE_APP' && hide.packages === 'com.whatsapp', 'Ocultar → HIDE_APP com.whatsapp ' + JSON.stringify(hide));
  const espera = await p.evaluate(() => document.querySelector('#c-inst .ls-irow[data-pkg="com.whatsapp"] button[data-acc="oculta"]').textContent);
  ok(/⏳/.test(espera), 'mientras el celular no confirma, el botón muestra ⏳: ' + espera);
  await p.evaluate(() => { __deviceApplies('dev1', __lastCid, 'apps/com_whatsapp/isHidden', true); });
  await sleep(300);
  const tras = await p.evaluate(() => document.querySelector('#c-inst .ls-irow[data-pkg="com.whatsapp"] button[data-acc="oculta"]').textContent);
  ok(/Mostrar/.test(tras), 'cuando el celular reporta la app oculta, el botón ofrece «Mostrar»: ' + tras);

  // «Más»: en Waze NO aparece el botón de internet (restringido a Pulsar / Subway Surfers), pero sí WebView y el selector por app.
  await p.click('#c-inst .ls-irow[data-pkg="com.waze"] button[data-mas]');
  await sleep(100);
  const wazeNet = await p.evaluate(() => !!document.querySelector('#c-inst .ls-irow[data-pkg="com.waze"] button[data-acc="internet"]'));
  const wazeWeb = await p.evaluate(() => !!document.querySelector('#c-inst .ls-irow[data-pkg="com.waze"] button[data-acc="web"]'));
  const wazeSel = await p.evaluate(() => !!document.querySelector('#c-inst .ls-irow[data-pkg="com.waze"] select[data-wvmode]'));
  ok(!wazeNet && wazeWeb && wazeSel, '«Más» en Waze: no ofrece cortar internet, conserva WebView y selector Modo WebView');
  n = await p.evaluate(() => __calls.length);
  await p.selectOption('#c-inst .ls-irow[data-pkg="com.waze"] select[data-wvmode]', 'strict');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  const wvAppCmd = await p.evaluate((n) => __calls.slice(n)[0], n);
  ok(wvAppCmd && wvAppCmd.command === 'SET_APP_WEBVIEW_MODE' && wvAppCmd.packages === 'com.waze' && wvAppCmd.webViewMode === 'strict',
    '«Más» en Waze: cambiar Modo WebView manda SET_APP_WEBVIEW_MODE ' + JSON.stringify(wvAppCmd));

  // En Subway Surfers SÍ aparece «Cortarle internet» y manda BLOCK_APP_INTERNET.
  await p.click('#c-inst .ls-irow[data-pkg="com.kiloo.subwaysurf"] button[data-mas]');
  await sleep(100);
  n = await p.evaluate(() => __calls.length);
  await p.click('#c-inst .ls-irow[data-pkg="com.kiloo.subwaysurf"] button[data-acc="internet"]');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  const masCmds = await p.evaluate((n) => __calls.slice(n).map(c => c.command + ':' + c.packages), n);
  ok(masCmds.includes('BLOCK_APP_INTERNET:com.kiloo.subwaysurf'),
    '«Más» en Subway Surfers: cortar internet manda BLOCK_APP_INTERNET ' + JSON.stringify(masCmds));

  // Filtros de la lista.
  await p.click('#c-inst-filtro button[data-f="sistema"]');
  await sleep(100);
  const sis = await p.evaluate(() => document.querySelector('#c-inst').textContent);
  ok(/Teléfono/.test(sis) && /Crítica para el sistema/.test(sis), 'filtro «Del sistema»: aparece la app crítica, sin controles');
  await p.click('#c-inst-filtro button[data-f="usuario"]');

  // Play Store: suspendida (sacar), ocultar íconos.
  n = await p.evaluate(() => __calls.length);
  await p.click('label[for="play-suspendida"]');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  await p.click('label[for="play-iconos"]');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  const play = await p.evaluate((n) => __calls.slice(n).map(c => ({ c: c.command, p: c.packages, e: c.enabled })), n);
  ok(play.some(x => x.c === 'UNSUSPEND_APP' && x.p === 'com.android.vending') && play.some(x => x.c === 'SET_HIDE_SUSPENDED_APPS' && x.e === true),
    'Play Store: reanudar y «ocultar íconos» mandan lo que manda la vista rápida ' + JSON.stringify(play));

  // Lista de apps permitidas.
  const prell = await p.evaluate(() => document.getElementById('c-allowlist').value);
  ok(/com\.whatsapp/.test(prell) && /com\.android\.dialer/.test(prell), 'lista de permitidas precargada con lo que reporta el equipo: ' + prell);
  n = await p.evaluate(() => __calls.length);
  await p.fill('#c-allowlist', 'com.whatsapp, com.waze');
  await p.click('#c-allowlist-btn');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  const allow = await p.evaluate((n) => __calls.slice(n)[0], n);
  ok(allow && allow.command === 'UPDATE_ALLOWLIST' && allow.packages === 'com.whatsapp,com.waze', 'UPDATE_ALLOWLIST con los paquetes ' + JSON.stringify(allow));

  // ── Actualizaciones ──
  await p.click('#c-rail button[data-sec="actualizaciones"]');
  await sleep(150);
  const vivo = await p.evaluate(() => {
    const c = document.querySelector('#c-upd-vivo .ls-live');
    const bar = c && c.querySelector('.ls-bar span');
    return { txt: c ? c.textContent : '', ancho: bar ? bar.style.width : '' };
  });
  ok(/Tienda de LockSuite/.test(vivo.txt) && /45%/.test(vivo.txt) && vivo.ancho === '45%' && /Por qué este camino/.test(vivo.txt),
    'en curso: camino, etapa, barra al 45 % y el porqué → ' + vivo.txt.replace(/\s+/g, ' ').slice(0, 200));
  const pasos = await p.evaluate(() => document.querySelectorAll('#c-upd-pasos .ls-steps li').length);
  ok(pasos === 3, 'paso a paso: los 3 pasos publicados (' + pasos + ')');
  ok(await p.evaluate(() => !document.getElementById('c-upd-chip').classList.contains('hidden')), 'cabecera: chip «actualizando…» visible');

  // Un paso nuevo llega en vivo.
  await p.evaluate(() => __fakeDb.setAt('devices/dev1/updateFlowSteps/3', { t: Date.now(), k: 'ok', m: 'La copia sirve: versión 4.10' }));
  await sleep(200);
  ok(await p.evaluate(() => document.querySelectorAll('#c-upd-pasos .ls-steps li').length === 4), 'paso a paso: un paso nuevo aparece en vivo');

  n = await p.evaluate(() => __calls.length);
  await p.click('#c-upd-cancelar');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  ok(await p.evaluate((n) => __calls.slice(n).some(c => c.command === 'CANCEL_UPDATE_APP'), n), 'Cancelar → CANCEL_UPDATE_APP');

  // Termina: último resultado con motivo y versiones.
  await p.evaluate(() => __fakeDb.setAt('devices/dev1/updateFlow', { running: false, lastResult: 'UPDATED', lastResultPackage: 'com.waze',
    lastResultAt: Date.now(), route: 'HOSTED', versionBefore: '4.9 (1049)', versionAfter: '4.10 (1050)', freeSpaceMb: 900 }));
  await sleep(250);
  const ult = await p.evaluate(() => document.getElementById('c-upd-ultimo').textContent);
  ok(/Actualizada a la versión 4\.10/.test(ult) && /4\.9 \(1049\) → 4\.10 \(1050\)/.test(ult) && /Tienda de LockSuite/.test(ult),
    'último resultado: versión nueva, de → a y camino → ' + ult.replace(/\s+/g, ' ').slice(0, 200));
  ok(await p.evaluate(() => document.getElementById('c-upd-chip').classList.contains('hidden')), 'cabecera: el chip se va al terminar');

  // B.173: la lista «Actualizar apps» se dibuja (llamaba a una función que no existía: quedaba SIEMPRE
  // vacía y, de paso, cortaba el dibujo de todo lo que venía detrás).
  const listaUpd = await p.evaluate(() => [...document.querySelectorAll('#c-upd-lista .ls-updrow')].map((x) => x.dataset.pkg + '|' + /en la Tienda/.test(x.textContent)));
  ok(listaUpd.length === 3 && listaUpd.includes('com.waze|true') && listaUpd.includes('com.whatsapp|false'),
    'B.173 «Actualizar apps»: están las apps del usuario y solo Waze figura «en la Tienda» → ' + JSON.stringify(listaUpd));

  // Elegir el camino: «Solo Google Play» viaja como route=play; «Automático» no viaja.
  await p.click('#c-upd-ruta button[data-ruta="play"]');
  n = await p.evaluate(() => __calls.length);
  await p.click('#c-upd-lista .ls-updrow[data-pkg="com.whatsapp"] button[data-upd]');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  await sleep(100);
  const updPlay = await p.evaluate((n) => __calls.slice(n)[0], n);
  ok(updPlay && updPlay.command === 'UPDATE_APP' && updPlay.packages === 'com.whatsapp' && updPlay.route === 'play', 'UPDATE_APP con route=play ' + JSON.stringify(updPlay));
  await p.click('#c-upd-ruta button[data-ruta="auto"]');
  n = await p.evaluate(() => __calls.length);
  await p.click('#c-upd-lista .ls-updrow[data-pkg="com.whatsapp"] button[data-upd]');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  await sleep(100);
  const updAuto = await p.evaluate((n) => __calls.slice(n)[0], n);
  ok(updAuto && updAuto.command === 'UPDATE_APP' && !('route' in updAuto), 'UPDATE_APP en automático: sin campo route (idéntico al de siempre) ' + JSON.stringify(updAuto));

  // Tienda: «Actualizar desde la Tienda» fuerza route=hosted sin cambiar la elección.
  await p.evaluate(() => document.querySelector('#c-rail button[data-sec="tienda"]').click());
  n = await p.evaluate(() => __calls.length);
  await p.click('#c-tienda button[data-tienda-upd="com.waze"]');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  await sleep(100);
  const updT = await p.evaluate((n) => __calls.slice(n)[0], n);
  ok(updT && updT.command === 'UPDATE_APP' && updT.route === 'hosted' && updT.packages === 'com.waze', 'Tienda: «Actualizar desde la Tienda» → route=hosted ' + JSON.stringify(updT));
  ok(await p.evaluate(() => document.querySelector('#c-upd-ruta button.on-allow').dataset.ruta === 'auto'), 'la elección de camino de la sección no cambió');

  // ── Políticas: detector de navegadores embebidos ──
  await p.click('#c-rail button[data-sec="politicas"]');
  n = await p.evaluate(() => __calls.length);
  await p.click('#c-iab-on');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  ok(await p.evaluate((n) => __calls.slice(n).some(c => c.command === 'ENABLE_IAB_FINDER'), n), 'Políticas: «Encender detector» → ENABLE_IAB_FINDER');
  n = await p.evaluate(() => __calls.length);
  await p.click('#c-iab-mode-strict');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  ok(await p.evaluate((n) => __calls.slice(n).some(c => c.command === 'SET_IAB_MODE_STRICT'), n), 'Políticas: «Modo: Estricto» → SET_IAB_MODE_STRICT');
  await p.evaluate(() => __fakeDb.setAt('devices/dev1/embeddedBrowserAudit/com_ejemplo_nueva', {
    packageName: 'com.ejemplo.nueva', reason: 'barra URL', detectedUrl: 'google.com', effectiveMode: 'strict', blocked: true, hits: 2
  }));
  await sleep(250);
  n = await p.evaluate(() => __calls.length);
  await p.click('#c-iab button[data-iab-pkg="com.ejemplo.nueva"][data-iab-mode="allow"]');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, null));
  const iabEx = await p.evaluate((n) => __calls.slice(n).find(c => c.command === 'SET_APP_WEBVIEW_MODE'), n);
  ok(iabEx && iabEx.packages === 'com.ejemplo.nueva' && iabEx.webViewMode === 'allow',
    'Políticas auditoría IAB: botón Permitir manda SET_APP_WEBVIEW_MODE allow ' + JSON.stringify(iabEx));

  // ── Diagnóstico ──
  await p.click('#c-rail button[data-sec="diag"]');
  await sleep(150);
  const diag = await p.evaluate(() => ({ campos: document.getElementById('c-diag-campos').textContent, acks: document.getElementById('c-diag-acks').textContent }));
  ok(/model/.test(diag.campos) && /Cat/.test(diag.campos) && /HIDE_APP/.test(diag.acks), 'Diagnóstico: campos del equipo y comandos recientes');
  await p.click('#c-diag-json-box summary');
  await sleep(100);
  ok(await p.evaluate(() => /"deviceName": "itzi"/.test(document.getElementById('c-diag-json').textContent)), 'Diagnóstico: JSON completo al abrirlo');
  ok(await p.evaluate(() => !/tok1/.test(document.getElementById('c-diag-campos').textContent) && !/tok1/.test(document.getElementById('c-diag-json').textContent)),
    'Diagnóstico: el token de FCM no se muestra entero (ni en la tabla ni en el JSON)');

  // ── Acciones: olvidar la confianza del PIN ──
  await p.click('#c-rail button[data-sec="acciones"]');
  await p.click('#c-pin-olvidar');
  await sleep(200);
  ok(await p.evaluate(() => __fakeDb.getAt('devices/dev1/trustedAdmins/admin1') === null), 'Acciones: «Olvidar la confianza del PIN» borra trustedAdmins/<uid>');

  // ── Lista blanca por dispositivo: switch en Resumen → sección oculta hasta activar ──
  await p.click('#c-rail button[data-sec="resumen"]');
  await sleep(100);
  ok(await p.evaluate(() => !!document.getElementById('c-wl-master-sw') && document.getElementById('c-rail-whitelist').classList.contains('hidden')),
    'Lista blanca: interruptor presente en Resumen y sección oculta cuando está apagada');
  n = await p.evaluate(() => __calls.length);
  await p.evaluate(() => { window.__fnMode = 'fcm_new'; });
  await p.click('label.ls-sw:has(#c-wl-master-sw)');
  await sleep(200);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, 'whitelistEnabled', true));
  await sleep(300);
  const wlCmds = await p.evaluate((n) => __calls.slice(n).map(c => c.command), n);
  ok(wlCmds.includes('ENABLE_WHITELIST_MODE') && await p.evaluate(() => !document.getElementById('c-rail-whitelist').classList.contains('hidden')),
    'Lista blanca: activar interruptor manda ENABLE_WHITELIST_MODE y muestra la sección en el riel');
  await p.click('#c-rail button[data-sec="whitelist"]');
  await sleep(200);
  const wlAppsCount = await p.evaluate(() => document.querySelectorAll('#wl-apps-grid .ls-wl-card').length);
  ok(wlAppsCount === 25, 'Lista blanca: precarga 25 apps del catálogo por defecto (' + wlAppsCount + ')');
  await p.click('#wl-history-btn');
  await sleep(200);
  await p.evaluate(() => { window.prompt = () => 'nota test'; });
  await p.click('#wl-history-manual-save');
  await sleep(300);
  const bkCount = await p.evaluate(() => Object.keys(__fakeDb.getAt('deviceWhitelistBackups/dev1') || {}).length);
  ok(bkCount >= 1, 'Lista blanca: guarda respaldo manual en deviceWhitelistBackups/dev1 (' + bkCount + ')');
  await p.click('#wl-history-cancel');
  await sleep(100);

  // ── B.171: «Bloqueo de apps» con 25 tarjetas e íconos ──
  await p.click('#c-rail button[data-sec="bloqapps"]');
  await sleep(200);
  const baCheck = await p.evaluate(() => {
    const cards = [...document.querySelectorAll('#c-bloqapps .ls-ba-card')];
    const ids = cards.map(c => c.dataset.baId);
    const sinIcono = cards.filter(c => !c.querySelector('.ls-ba-icon svg, .ls-ba-icon img')).map(c => c.dataset.baId);
    return { count: cards.length, ids, sinIcono };
  });
  const baEsperadas = ['inshot', 'cookidoo', 'zonaprop', 'myheritage', 'amazon', 'airbnb', 'booking', 'santander', 'shein', 'aliexpress', 'whatsapp'];
  const baFaltan = baEsperadas.filter(id => !baCheck.ids.includes(id));
  ok(baCheck.count === 25 && baCheck.sinIcono.length === 0 && baFaltan.length === 0,
    'B.171 Bloqueo de apps: 25 tarjetas con ícono y las esperadas (' + baCheck.count + ', sinIcono=' + JSON.stringify(baCheck.sinIcono) + ', faltan=' + JSON.stringify(baFaltan) + ')');

  // Toggle Cookidoo → carrito muestra 1 cambio → Aplicar manda BLOCK_COOKIDOO_IMAGES
  await p.evaluate(() => { window.__fnMode = 'fcm_new'; });
  await p.click('span.ls-sw:has(#ba-pol-cookidooImagesBlocked)');
  await sleep(150);
  const cartTxt = await p.evaluate(() => document.getElementById('c-cart-n').textContent);
  ok(/1 cambio/.test(cartTxt), 'B.171 Bloqueo de apps: toggle Cookidoo suma 1 cambio al carrito → ' + cartTxt);
  const nBa0 = await p.evaluate(() => __calls.length);
  await p.click('#c-cart-aplicar');
  await sleep(250);
  await p.evaluate(() => __deviceApplies('dev1', __lastCid, 'cookidooImagesBlocked', true));
  await sleep(250);
  const baCmds = await p.evaluate((n) => __calls.slice(n).map(c => c.command), nBa0);
  ok(baCmds.includes('BLOCK_COOKIDOO_IMAGES'), 'B.171 Bloqueo de apps: Aplicar manda BLOCK_COOKIDOO_IMAGES → ' + JSON.stringify(baCmds));

  // B.173: sin el PIN no se insiste con cada cambio del carrito (antes lo pedía una vez por cambio), y lo
  // que no se mandó queda en el carrito para el próximo intento.
  await p.evaluate(() => { __pinAuto([null]); window.__fnMode = 'pin_requerido'; delete LS.pins['dev1']; });
  await p.click('#c-rail button[data-sec="bloqapps"]');   // «Aplicar» lleva a Acciones (ahí está el detalle)
  for (const id of ['spotifyImagesBlocked', 'zonapropImagesBlocked', 'myheritageImagesBlocked']) await p.click('span.ls-sw:has(#ba-pol-' + id + ')');
  await sleep(100);
  const nCar0 = await p.evaluate(() => __calls.length);
  await p.click('#c-cart-aplicar');
  await sleep(500);
  const car = await p.evaluate((n) => ({ pedidos: __pinPedidos.length, mandados: __calls.length - n, cart: document.getElementById('c-cart-n').textContent,
    trabado: document.getElementById('c-cart-aplicar').disabled, avisos: [...document.querySelectorAll('.ls-toast.error')].map((t) => t.textContent) }), nCar0);
  ok(car.pedidos === 1 && car.mandados === 1 && /3 cambio/.test(car.cart) && !car.trabado && car.avisos.some((t) => /Hace falta el PIN/.test(t)),
    'B.173 carrito: si se cancela el PIN se pide UNA vez, no se manda el resto, los 3 cambios siguen ahí y el botón queda libre → ' + JSON.stringify(car).slice(0, 260));
  await p.evaluate(() => { __pinAuto(['1234']); });
  await p.evaluate(() => { window.__auto = setInterval(() => { const a = __fakeDb.getAt('devices/dev1/commandAcks') || {}; for (const c of Object.keys(a)) if (a[c].status === 'sent') __deviceApplies('dev1', c, null); }, 50); });
  await p.click('#c-cart-aplicar');
  await p.waitForFunction(() => !document.getElementById('c-cart').classList.contains('show'), null, { timeout: 15000 }).catch(() => {});
  const car2 = await p.evaluate((n) => ({ pedidos: __pinPedidos.length, cmds: [...new Set(__calls.slice(n).filter((c) => c.devicePin === '1234').map((c) => c.command))] }), nCar0);
  ok(car2.pedidos === 1 && ['BLOCK_SPOTIFY_IMAGES', 'BLOCK_ZONAPROP_IMAGES', 'BLOCK_MYHERITAGE_IMAGES'].every((c) => car2.cmds.includes(c)),
    'B.173 carrito: con el PIN bueno se mandan los tres con un solo pedido de PIN → ' + JSON.stringify(car2));
  await p.evaluate(() => { clearInterval(window.__auto); __pinAuto(null); window.__fnMode = 'fcm_new'; });

  // ── Teléfono: ninguna sección se sale de la pantalla (incluida Lista blanca y Bloqueo de apps) ──
  await p.setViewportSize({ width: 390, height: 844 });
  const seccionesFinal = await p.evaluate(() => [...document.querySelectorAll('#c-rail button:not(.hidden)')].map(x => x.dataset.sec));
  ok(seccionesFinal.includes('whitelist') && seccionesFinal.includes('bloqapps'), 'Lista blanca y Bloqueo de apps visibles para prueba responsive 390 px');
  const anchos = [];
  for (const s of seccionesFinal) {
    await p.click('#c-rail button[data-sec="' + s + '"]');
    await sleep(60);
    const w = await p.evaluate(() => document.documentElement.scrollWidth);
    if (w > 392) anchos.push(s + ':' + w);
  }
  ok(anchos.length === 0, 'a 390 px ninguna sección se desborda de costado ' + JSON.stringify(anchos));
  await p.setViewportSize({ width: 1300, height: 900 });

  // ── Archivar: copia a archivedDevices y la ficha lo dice ──
  // Como publica el celular hoy: la lista de apps va aparte, en `deviceApps/<id>` (B.173: la ficha la perdía
  // al archivar y dejaba el nodo huérfano).
  await p.evaluate(() => { const apps = __fakeDb.getAt('devices/dev1/apps'); __fakeDb.setAt('deviceApps/dev1', apps); __fakeDb.setAt('devices/dev1/apps', null); });
  await p.click('#c-rail button[data-sec="acciones"]');
  await p.click('#c-archivar');
  await sleep(300);
  const arch = await p.evaluate(() => ({ a: !!__fakeDb.getAt('archivedDevices/dev1/deviceName'), d: __fakeDb.getAt('devices/dev1'), t: document.body.textContent,
    apps: Object.keys(__fakeDb.getAt('archivedDevices/dev1/apps') || {}).length, suelto: __fakeDb.getAt('deviceApps/dev1') }));
  ok(arch.a && arch.d === null && /archivado/.test(arch.t), 'Archivar: copia en archivedDevices, borra de devices y la ficha lo dice');
  ok(arch.apps === 5 && arch.suelto === null, 'B.173 Archivar: la lista de apps va con el archivado y deviceApps/<id> no queda huérfano (' + arch.apps + ' apps)');

  // ══ 3. Equipo con LockSuite anterior a B.97 ══════════════════════════════════════
  await p.goto('file://' + path.resolve('celular.html') + '?id=dev4#actualizaciones');
  await p.waitForTimeout(1000);
  const viejo = await p.evaluate(() => document.querySelector('.ls-section[data-sec="actualizaciones"]').textContent);
  ok(/solo por Google Play/.test(viejo) && /No hay espacio/.test(viejo) && /Faltan 180 MB/.test(viejo),
    'equipo viejo: avisa que actualiza solo por Google Play, y muestra el último resultado con su motivo');

  // ══ 4. Celular cuyo PIN la nube no tiene (1/11/2026, B.104) ═══════════════════════════
  // El caso del dueño: pone un celular nuevo y el panel dice «no tiene PIN de administrador»; la
  // Function contesta 412 DEVICE_PIN_NOT_ENROLLED a todo salvo UPDATE_LOCKSUITE. Antes la ficha
  // pedía igual un PIN (que no sirve: no hay contra qué compararlo), reenviaba, y terminaba con
  // el código crudo en un aviso rojo.
  await p.goto('file://' + path.resolve('celular.html') + '?id=dev5#acciones');
  await p.waitForTimeout(1000);
  let estadoPin = await p.evaluate(() => document.getElementById('c-pin-estado').textContent);
  ok(/La nube todavía no tiene el PIN/.test(estadoPin) && !/no configuró/.test(estadoPin),
    'B.104 ficha: el estado del PIN dice que falta en la NUBE (no que el celular no lo configuró) → ' + estadoPin.slice(0, 90));
  ok(/Último intento fallido del celular: verificador: Permission denied/.test(estadoPin),
    'B.104 ficha: muestra el motivo que anotó el celular (pinPublishError)');
  await p.evaluate(() => __fakeDb.setAt('devices/dev5/pinPublishError', null));
  await sleep(300);
  estadoPin = await p.evaluate(() => document.getElementById('c-pin-estado').textContent);
  ok(/La nube todavía no tiene el PIN/.test(estadoPin) && !/Último intento fallido/.test(estadoPin),
    'B.104 ficha: sin error anotado no inventa uno, y se redibuja al cambiar');

  await p.evaluate(() => { __pinAuto([]); window.__fnMode = 'pin_no_publicado'; });
  const nPin0 = await p.evaluate(() => __calls.length);
  const rNo = await p.evaluate(async () => await LS.sendCommand('dev5', 'BLOCK_WIFI', null, null, { nombre: 'Shuli' }));
  const callsNo = await p.evaluate((n) => __calls.slice(n).map(c => c.command + ':' + (c.devicePin || '-')), nPin0);
  ok(!rNo.ok && rNo.status === 'pin_no_publicado' && /todavía no le avisó a la nube/.test(rNo.reason) && !/NOT_ENROLLED/.test(rNo.reason),
    'B.104 sendCommand: DEVICE_PIN_NOT_ENROLLED vuelve como pin_no_publicado con texto claro → ' + JSON.stringify(rNo).slice(0, 140));
  ok((await p.evaluate(() => __pinPedidos.length)) === 0, 'B.104 sendCommand: NO pide un PIN que no serviría de nada');
  ok(callsNo.length === 1, 'B.104 sendCommand: un solo pedido, sin reintento inútil → ' + JSON.stringify(callsNo));

  await p.click('#c-acciones button[data-cmd="LOCK_DEVICE"]');
  await sleep(500);
  const avisosPin = await p.evaluate(() => [...document.querySelectorAll('.ls-toast')].map(t => t.className + ' | ' + t.textContent));
  ok(avisosPin.some(t => /error/.test(t.split('|')[0]) && /No se pudo: Este celular todavía no le avisó a la nube su PIN/.test(t)) && !avisosPin.some(t => /NOT_ENROLLED/.test(t)),
    'B.104 ficha: el botón muestra el aviso claro, no «No se pudo: DEVICE_PIN_NOT_ENROLLED» → ' + JSON.stringify(avisosPin).slice(0, 200));
  ok((await p.evaluate(() => __pinPedidos.length)) === 0, 'B.104 ficha: tampoco desde el botón se pide PIN');

  // Lo único que sigue funcionando sin verificador es lo que la Function exceptúa: la actualización de LockSuite.
  const rUpd = await p.evaluate(async () => { setTimeout(() => __deviceApplies('dev5', __lastCid, null), 400); return await LS.sendCommand('dev5', 'UPDATE_LOCKSUITE', null, null, { nombre: 'Shuli', timeoutMs: 5000 }); });
  ok(rUpd.ok && rUpd.status === 'applied', 'B.104: UPDATE_LOCKSUITE sigue pasando sin PIN en la nube (es la vía para arreglar un celular viejo) ' + JSON.stringify(rUpd));

  // 9/11/2026 (auditoría): la Function contesta 401 si la sesión venció o fue revocada y 429 si hubo demasiados
  // PIN incorrectos desde esta cuenta. Con ninguno de los dos sirve pedir el PIN del celular: se muestra el
  // motivo, sin el código interno, y no se reintenta.
  await p.evaluate(() => { __pinAuto([]); window.__fnMode = 'sesion_revocada'; });
  const nSes0 = await p.evaluate(() => __calls.length);
  const rSes = await p.evaluate(async () => await LS.sendCommand('dev1', 'BLOCK_WIFI', null, null, { nombre: 'itzi' }));
  ok(!rSes.ok && rSes.status === 'sesion' && /sesión fue revocada/.test(rSes.reason) && !/SESSION_/.test(rSes.reason),
    '401: sendCommand devuelve status «sesion» con el motivo legible → ' + JSON.stringify(rSes).slice(0, 150));
  ok((await p.evaluate(() => __pinPedidos.length)) === 0 && (await p.evaluate((n) => __calls.length - n, nSes0)) === 1,
    '401: no pide PIN y manda un solo pedido, sin reintento');
  await p.evaluate(() => { window.__fnMode = 'pin_bloqueado'; LS.pins['dev1'] = '9999'; });
  const nBlq0 = await p.evaluate(() => __calls.length);
  const rBlq = await p.evaluate(async () => await LS.sendCommand('dev1', 'BLOCK_WIFI', null, null, { nombre: 'itzi' }));
  ok(!rBlq.ok && rBlq.status === 'pin_bloqueado' && /demasiados PIN incorrectos/.test(rBlq.reason) && /5 min/.test(rBlq.reason) && !/PIN_LOCKED/.test(rBlq.reason),
    '429: sendCommand devuelve status «pin_bloqueado» con cuánto esperar → ' + JSON.stringify(rBlq).slice(0, 170));
  ok((await p.evaluate(() => __pinPedidos.length)) === 0 && (await p.evaluate((n) => __calls.length - n, nBlq0)) === 1,
    '429: no pide PIN y manda un solo pedido, sin reintento');
  ok(await p.evaluate(() => LS.pins['dev1'] === undefined), 'B.173 429: el PIN que estaba recordado se olvida (si no, cada botón lo vuelve a mandar)');
  const txtBlq = await p.evaluate((r) => LS.resultado(r)[0], rBlq);
  ok(/^No se pudo: demasiados PIN incorrectos/.test(txtBlq), '429: el texto que ve el administrador es claro → ' + txtBlq.slice(0, 80));
  await p.evaluate(() => { window.__fnMode = 'pin_no_publicado'; });

  // Controles: con el verificador en la nube todo sigue como antes (se pide el PIN, una sola vez, y se manda).
  const mandar = (id) => p.evaluate(async (id) => {
    const t = setInterval(() => { const a = __fakeDb.getAt('devices/' + id + '/commandAcks') || {}; for (const c of Object.keys(a)) if (a[c].status === 'sent') __deviceApplies(id, c, null); }, 50);
    const n = __calls.length;
    try { const r = await LS.sendCommand(id, 'BLOCK_WIFI', null, null, { nombre: 'Shuli' }); return { r, pins: __calls.slice(n).map((c) => c.devicePin || '-'), avisos: __pinPedidos.slice(), guardado: LS.pins[id] || null }; }
    finally { clearInterval(t); }
  }, id);
  await p.evaluate(() => { __pinAuto(['1234']); window.__fnMode = 'pin_requerido'; delete LS.pins['dev5']; });
  const rOk = await mandar('dev5');
  ok(rOk.r.ok && rOk.r.status === 'applied' && rOk.avisos.length === 1 && rOk.avisos[0] === '' && rOk.guardado === '1234',
    'control: con el PIN en la nube, PIN_REQUIRED sigue pidiendo el PIN (1 vez) y manda el comando ' + JSON.stringify(rOk));

  // ── B.173: un PIN equivocado no queda recordado ──
  // Antes quedaba guardado aunque el servidor lo hubiera rechazado: cada botón siguiente lo volvía a mandar
  // y gastaba otro intento, hasta bloquear al administrador sin que hubiera escrito nada más.
  await p.evaluate(() => { __pinAuto(['0000', '1234']); delete LS.pins['dev5']; });
  const rDos = await mandar('dev5');
  ok(rDos.r.ok && rDos.avisos.length === 2 && rDos.avisos[0] === '' && /PIN incorrecto/.test(rDos.avisos[1]) && /Quedan 2 intentos/.test(rDos.avisos[1]) && rDos.guardado === '1234',
    'B.173 PIN malo y después bueno: vuelve a pedirlo diciendo cuántos intentos quedan, y recuerda solo el bueno ' + JSON.stringify(rDos));
  await p.evaluate(() => { __pinAuto(['0000', null]); delete LS.pins['dev5']; });
  const rCan = await mandar('dev5');
  ok(!rCan.r.ok && rCan.r.status === 'sin_pin' && rCan.guardado === null, 'B.173 PIN malo y cancelar: el malo NO queda recordado ' + JSON.stringify(rCan));
  await p.evaluate(() => { __pinAuto([null]); });
  const rSig = await mandar('dev5');
  ok(rSig.pins.length === 1 && rSig.pins[0] === '-', 'B.173 …y el comando siguiente no gasta otro intento con el PIN malo ' + JSON.stringify(rSig.pins));
  await p.evaluate(() => { __pinAuto(['0000', '1111', '2222', '3333']); });
  const rMal = await mandar('dev5');
  ok(!rMal.r.ok && rMal.r.status === 'pin_incorrecto' && !/PIN_INCORRECT/.test(rMal.r.reason) && rMal.avisos.length === 3 && rMal.guardado === null,
    'B.173 tres PIN malos seguidos: corta, con texto claro y sin recordar ninguno (no se confunde con «no publicado») ' + JSON.stringify(rMal));

  // ── B.173: respuestas rotas y sesión cerrada no dejan el botón trabado ni un texto críptico ──
  await p.evaluate(() => { window.__fnMode = 'ilegible'; });
  const rRoto = await mandar('dev5');
  ok(!rRoto.r.ok && rRoto.r.status === 'respuesta' && /Fijate si el cambio se aplicó/.test(rRoto.r.reason), 'B.173 un 200 ilegible devuelve un aviso (antes lanzaba y el botón quedaba trabado) ' + JSON.stringify(rRoto.r));
  await p.evaluate(() => { window.__fnMode = 'fcm_new'; window.__usuario = LS.auth.currentUser; LS.auth.currentUser = null; });
  const rSin = await mandar('dev5');
  ok(!rSin.r.ok && rSin.r.status === 'sesion' && /Volvé a entrar/.test(rSin.r.reason) && rSin.pins.length === 0, 'B.173 sin sesión: lo dice y no manda nada ' + JSON.stringify(rSin.r));
  await p.evaluate(() => { LS.auth.currentUser = window.__usuario; });

  ok(errores.length === 0, 'sin errores de consola/página: ' + JSON.stringify(errores.slice(0, 5)));
  await b.close(); console.log(fallas ? fallas + ' FALLAS' : 'TODO VERDE'); process.exit(fallas ? 1 : 0);
})();
