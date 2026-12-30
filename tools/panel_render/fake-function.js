// Cloud Function FALSA (sendCommandV8) para la prueba: escribe en la base falsa lo mismo
// que la real (ack "sent" + copia en el buzón) y contesta según window.__fnMode.
(function () {
  const realFetch = window.fetch;
  window.__fnMode = "fcm_old";
  window.__calls = [];
  // 30/12/2026 (B.173): la ficha pide el PIN con su propio cuadro (LS.askPin, `.ls-pin-backdrop`), no con
  // window.prompt. `__pinAuto(["0000", "1234"])` lo contesta solo, un elemento por pedido (null = Cancelar;
  // si se terminan, cancela). `__pinPedidos` guarda, por cada pedido, el aviso que mostró ("" si ninguno).
  window.__pinPedidos = [];
  let respuestasPin = null;
  window.__pinAuto = (lista) => { window.__pinPedidos = []; respuestasPin = lista ? lista.slice() : null; };
  new MutationObserver((cambios) => cambios.forEach((c) => c.addedNodes.forEach((n) => {
    if (!(n instanceof HTMLElement) || !n.classList.contains("ls-pin-backdrop")) return;
    window.__pinPedidos.push((n.querySelector(".ls-pin-aviso") || {}).textContent || "");
    if (respuestasPin === null) return;   // la prueba lo va a contestar a mano
    const v = respuestasPin.length ? respuestasPin.shift() : null;
    const [cancelar, confirmar] = n.querySelectorAll("button");
    if (v === null) cancelar.click();
    else { n.querySelector("input").value = v; confirmar.click(); }
  }))).observe(document.documentElement, { childList: true, subtree: true });
  window.fetch = async (url, opts) => {
    // Tienda Play (B.101): «Verificar en Play». `window.__playTable` dice qué contesta Play por
    // paquete ({status, title, iconUrl}); lo que no está en la tabla se contesta como «missing».
    // `window.__playMode = "down"` imita una función no desplegada (HTTP 404).
    if (String(url).includes("checkplayapps") || String(url).includes("/api/checkPlayApps")) {
      const body = JSON.parse(opts.body);
      window.__checkCalls = (window.__checkCalls || []).concat([body]);
      if (window.__playMode === "down") {
        return new Response(JSON.stringify({ error: "Not Found" }), { status: 404, headers: { "Content-Type": "application/json" } });
      }
      const table = window.__playTable || {};
      const results = body.packages.map((pk) => Object.assign({ packageName: pk, status: "missing" }, table[pk] || {}));
      return new Response(JSON.stringify({ success: true, results }), { status: 200, headers: { "Content-Type": "application/json" } });
    }
    if (String(url).includes("sendcommandv8") || String(url).includes("/api/sendCommand")) {
      const body = JSON.parse(opts.body);
      window.__calls.push(body);
      // Puerta del PIN de la Function real (B.104): salvo UPDATE_LOCKSUITE, UPDATE_APP,
      // CANCEL_UPDATE_APP y (6/11/2026, B.110) COLLECT_DIAGNOSTICS —de solo lectura—, todo
      // comando pasa por verifyDevicePin ANTES de escribir nada.
      //   "pin_no_publicado": la nube no tiene el verificador → 412 DEVICE_PIN_NOT_ENROLLED.
      //   "pin_requerido":    tiene verificador (PIN "1234") → 412 PIN_REQUIRED sin PIN, 403 PIN_INCORRECT si no coincide.
      // Pasada la puerta se contesta como "fcm_new".
      const EXENTOS = ["UPDATE_LOCKSUITE", "UPDATE_APP", "CANCEL_UPDATE_APP", "COLLECT_DIAGNOSTICS"];
      const modo0 = window.__fnMode;
      // Un 200 que no es JSON: un proxy en el medio o un corte a mitad de la respuesta.
      if (modo0 === "ilegible") return new Response("<html>gateway</html>", { status: 200, headers: { "Content-Type": "text/html" } });
      // 9/11/2026 (auditoría): lo que la Function real contesta ahora en dos casos nuevos.
      //   "sesion_revocada": 401 SESSION_REVOKED (el ID token se verifica con checkRevoked).
      //   "pin_bloqueado":   429 PIN_LOCKED (demasiados PIN incorrectos de esta cuenta para ese celular).
      const respuesta = (status, body) => new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
      if (modo0 === "sesion_revocada") return respuesta(401, { error: "SESSION_REVOKED: tu sesión fue revocada o la cuenta está deshabilitada. Cerrá sesión y volvé a entrar." });
      if (modo0 === "pin_bloqueado" && !EXENTOS.includes(body.command)) return respuesta(429, { error: "PIN_LOCKED: demasiados PIN incorrectos para este celular desde tu cuenta. Probá de nuevo en 5 min.", retryAfterSec: 300 });
      if ((modo0 === "pin_no_publicado" || modo0 === "pin_requerido") && !EXENTOS.includes(body.command)) {
        const fallo = (status, error) => new Response(JSON.stringify({ error }), { status, headers: { "Content-Type": "application/json" } });
        if (modo0 === "pin_no_publicado") return fallo(412, "DEVICE_PIN_NOT_ENROLLED");
        if (!body.devicePin) return fallo(412, "PIN_REQUIRED");
        if (body.devicePin !== "1234") return respuesta(403, { error: "PIN_INCORRECT", attemptsLeft: 2 });
      }
      const cid = "c" + Math.random().toString(36).slice(2, 8);
      window.__lastCid = cid;
      const d = "devices/" + body.deviceId;
      __fakeDb.setAt(d + "/commandAcks/" + cid, { status: "sent", command: body.command, timestamp: Date.now() });
      __fakeDb.setAt(d + "/pendingCommands/" + cid, { data: { command: body.command, commandId: cid, timestamp: String(Date.now()), signature: "s" }, family: body.command, queuedAt: Date.now(), expiresAt: Date.now() + 86400000 });
      const m = (modo0 === "pin_no_publicado" || modo0 === "pin_requerido") ? "fcm_new" : modo0;
      let resp;
      if (m === "fcm_old") resp = { success: true, commandId: cid, queued: true };
      else if (m === "fcm_new") resp = { success: true, commandId: cid, queued: true, delivered: true, channel: "fcm" };
      else if (m === "notoken_old") resp = { success: true, commandId: cid, queued: true, fcmError: "NO_FCM_TOKEN" };
      else if (m === "notoken_new") resp = { success: true, commandId: cid, queued: true, delivered: false, channel: "buzon", fcmError: "NO_FCM_TOKEN" };
      if (m.startsWith("notoken")) __fakeDb.setAt(d + "/commandAcks/" + cid, { status: "queued", command: body.command, timestamp: Date.now(), reason: "sin token" });
      return new Response(JSON.stringify(resp), { status: 200, headers: { "Content-Type": "application/json" } });
    }
    // Tienda Aurora (B.132): lo que la pantalla de la tienda pide al abrir. Sin cuenta configurada.
    if (String(url).includes("/api/auroraStore")) {
      const body = JSON.parse((opts && opts.body) || "{}");
      window.__auroraCalls = (window.__auroraCalls || []).concat([body]);
      const vacio = body.action === "poolStatus"
        ? { success: true, accounts: [], usingLegacyFallback: false, activeCount: 0, totalCount: 0 }
        : { success: true, auth: { configured: false }, packages: __fakeDb.getAt("auroraStore/packages") || {}, meta: __fakeDb.getAt("auroraStore/meta") || {} };
      return new Response(JSON.stringify(vacio), { status: 200, headers: { "Content-Type": "application/json" } });
    }
    if (String(url).includes("/api/usageMetrics") || String(url).includes("usagemetrics")) {
      const body = JSON.parse((opts && opts.body) || "{}");
      if (body.action === "saveCloudflareConfig") {
        return new Response(JSON.stringify({ success: true, cloudflareConfig: { configured: true, accountIdMasked: "1234...cdef" } }), { status: 200, headers: { "Content-Type": "application/json" } });
      }
      if (body.action === "clearCloudflareConfig") {
        return new Response(JSON.stringify({ success: true, cloudflareConfig: { configured: false, accountIdMasked: "" } }), { status: 200, headers: { "Content-Type": "application/json" } });
      }
      const mockReport = window.__usageReportOverride || {
        generatedAt: Date.now(),
        generatedIso: new Date().toISOString(),
        plan: "Blaze (Pay-as-you-go)",
        projectId: "locksuite-nueva",
        region: "us-central1",
        window: { monthKey: "2026-12", dayOfMonth: 7, daysInMonth: 31, daysRemaining: 25 },
        cached: Boolean(!body.forceRefresh),
        overallCounts: { over: 2, warn: 1, ok: 5 },
        quotas: [
          { id: "rtdb_storage", group: "firebase", service: "Realtime Database", name: "Almacenamiento RTDB", unit: "bytes", used: 7600000, limit: 1073741824, limitLabel: "1 GB", remaining: 1066141824, pct: 0.7, period: "instant", status: "ok", behaviorOnExceed: "Cobra excedente en Blaze." },
          { id: "rtdb_egress", group: "firebase", service: "Realtime Database", name: "Descarga mensual RTDB", unit: "bytes", used: 1435000000, limit: 10737418240, limitLabel: "10 GB / mes", remaining: 9302418240, pct: 13.4, projected: 6350000000, projectedPct: 59.1, period: "month", status: "warn", behaviorOnExceed: "Cobra ~$1 USD/GB." },
          { id: "hosting_storage", group: "firebase", service: "Firebase Hosting", name: "Almacenamiento Hosting", unit: "bytes", used: 21149668761, limit: 10737418240, limitLabel: "10 GB", remaining: 0, pct: 197, period: "instant", status: "over", behaviorOnExceed: "Cobra por versiones retenidas." },
          { id: "gcs_storage", group: "firebase", service: "Cloud Storage", name: "Almacenamiento GCS", unit: "bytes", used: 30924531537, limit: 5368709120, limitLabel: "5 GB", remaining: 0, pct: 576, period: "instant", status: "over", behaviorOnExceed: "Cobra almacenamiento extra." },
          { id: "r2_storage", group: "other", service: "Cloudflare R2", name: "Almacenamiento R2", unit: "bytes", used: 1905120947, limit: 10000000000, limitLabel: "10 GB / mes", remaining: 8094879053, pct: 19.1, period: "instant", status: "ok", behaviorOnExceed: "Egress $0." },
          { id: "workers_requests_today", group: "other", service: "Cloudflare Workers", name: "Peticiones hoy", unit: "count", used: 310, limit: 100000, limitLabel: "100,000 / día", remaining: 99690, pct: 0.3, period: "day", status: "ok", behaviorOnExceed: "Corta hasta 00:00 UTC." }
        ],
        trends: {
          rtdbEgressDaily: [{ date: "2026-12-06", value: 234811156 }, { date: "2026-12-07", value: 344747812 }],
          runEgressDaily: [{ date: "2026-12-06", value: 120000000 }, { date: "2026-12-07", value: 250000000 }],
          runRequestsDaily: [{ date: "2026-12-07", value: 96 }],
          workersRequestsDaily: [{ date: "2026-12-07", value: 310 }]
        },
        breakdown: {
          rtdb: { measuredBytes: 7600000, deviceCount: 37, nodes: [{ key: "devices", bytes: 5400000, items: 37 }], deviceFields: [{ field: "info", bytes: 2880000 }], topDevices: [{ id: "d1", label: "Unidad 1", kb: 210, topField: "info (110 KB)" }], hitsMtd: [{ type: "get", count: 1000 }], hitsTotalMtd: 1000 },
          functions: { services: [{ service: "aurorasynccatalogscheduled", requestsMtd: 14, egressBytes: 25000000000, cpuVcpuSec: 7105, memGibSec: 13980 }], schedulerJobs: [{ name: "auroraSyncCatalogScheduled", schedule: "every 12 hours", state: "ENABLED" }], artifactRegistry: { totalBytes: 0, repositories: [] } },
          gcs: { totalBytes: 30924531537, totalObjects: 337, prefixes: [{ prefix: "aurora", bytes: 30800000000, objects: 336 }], topPackages: [{ packageKey: "com_didiglobal_passenger", packageNameGuess: "com.didiglobal.passenger", bytes: 1640000000, objects: 6 }], bucketsMonitoring: [{ bucketName: "locksuite-nueva-store-apks", bytes: 28672309645 }] },
          hosting: { storageBytes: 21149668761, egressBytesMtd: 111709950, domains: [{ domain: "locksuite-nueva.web.app", bytesMtd: 110539904 }], versionsCounted: 200, versionsTruncated: true, latestVersionFileCount: 59 },
          cloudflare: { configured: true, r2Buckets: [{ bucketName: "locksuite-ota", bytes: 649000000, objectCount: 24 }], workersByScript: [{ scriptName: "locksuite-panel", requestsMtd: 2394, requestsToday: 120, cpuP99Ms: 2.5 }], r2EgressBytes: 50000000 },
          auroraAndDeviceLimits: { catalogPackagesCount: 141, cronAuroraMaxPerRun: 10, deviceSyncMaxPerHour: 6, deviceSearchMaxPerHour: 15, activeDeviceSyncBuckets: 0, lastAutoSummary: { auroraUsedCount: 5, budgetHit: true, synced: 33, upToDate: 37, failed: 2, sourcesUsed: { apkpure: 35, aurora: 23 } } }
        },
        recommendations: [{ severity: "over", target: "Firebase Hosting", title: "Hosting supera 197%", detail: "Versiones históricas retenidas.", actionTip: "Limpiar versiones." }],
        cloudflareConfig: { configured: true, accountIdMasked: "1234...cdef" },
        errors: []
      };
      return new Response(JSON.stringify({ success: true, report: mockReport }), { status: 200, headers: { "Content-Type": "application/json" } });
    }
    return realFetch(url, opts);
  };
  // "El celular aplica": ack applied, se borra la copia del buzón y (opcional) reporta el estado.
  window.__deviceApplies = (deviceId, cid, campo, valor, status) => {
    const d = "devices/" + deviceId;
    const ack = __fakeDb.getAt(d + "/commandAcks/" + cid) || {};
    __fakeDb.setAt(d + "/commandAcks/" + cid, { status: status || "applied", command: ack.command, timestamp: Date.now(), reason: status === "rejected" ? "BAD_SIGNATURE" : undefined });
    __fakeDb.setAt(d + "/pendingCommands/" + cid, null);
    if (campo) __fakeDb.setAt(d + "/" + campo, valor);
  };
})();
