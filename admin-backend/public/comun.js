/* ═══════════════════════════════════════════════════════════════════════════
 * comun.js — lo que comparten las pantallas nuevas del panel (10/9/2026).
 *
 * Existe porque a partir de hoy el panel tiene más de una página:
 *
 *   · index.html    — el panel de siempre (lista de celulares, grupos, ajustes).
 *   · celular.html  — la ficha COMPLETA de UN celular, que se abre en pestaña nueva.
 *   · dominios.html — el editor GLOBAL de "qué dominio de cada app es kosher".
 *
 * NO toca `app.js` ni `index.html`. Fue la condición del pedido —"rediseñá todo
 * desde cero sin arruinar el código"— y además es lo prudente: si algo de las
 * pantallas nuevas falla, el panel viejo sigue entero y sigue siendo la vía para
 * administrar la flota. Por eso hay algo de código parecido al de `app.js` en vez
 * de refactorizarlo: refactorizar 220 KB de panel en producción, sin poder
 * probarlo, sería exactamente la clase de cosa que este proyecto ya pagó caro.
 * ═══════════════════════════════════════════════════════════════════════════ */

(function () {
  "use strict";

  const LS = {};
  window.LS = LS;

  LS.auth = firebase.auth();
  LS.db = firebase.database();

  /** Las claves de Firebase no pueden llevar punto. Mismo criterio que app.js. */
  LS.pkgKey = (pkg) => String(pkg).replace(/\./g, "_");
  LS.keyPkg = (key) => String(key).replace(/_/g, ".");

  /**
   * Paquetes habilitados para bloqueo de internet por dominios (B.127).
   * Mantener alineado con PerAppInternetBlockPolicy.SUPPORTED_PACKAGES en Android.
   */
  LS.PER_APP_INTERNET_SUPPORTED = new Set([
    "com.rhmsoft.pulsar",
    "com.rhmsoft.pulsar.pro",
    "com.kiloo.subwaysurf",
    "com.camerasideas.instashot",
  ]);
  LS.supportsAppInternetBlock = (pkg) =>
    LS.PER_APP_INTERNET_SUPPORTED.has(String(pkg || "").trim());

  LS.esc = (s) =>
    String(s == null ? "" : s).replace(/[&<>"']/g, (c) => ({
      "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;"
    }[c]));

  LS.qs = (name) => new URLSearchParams(location.search).get(name) || "";

  /* ─────────────────────────────────────────────────────────────────────────
   * PUERTA DE ENTRADA
   *
   * La sesión de Firebase Auth es del ORIGEN, no de la pestaña, así que quien ya
   * entró al panel entra acá sin volver a escribir nada. Si no hay sesión no se
   * dibuja un segundo formulario de login: se manda al panel, que es el único
   * lugar donde el login está probado (y donde vive el rodeo de
   * `signInWithRedirect` para el WebView de :admin-app — ver B.22/B.23).
   * ───────────────────────────────────────────────────────────────────────── */
  LS.requireAuth = function (onReady) {
    let initialized = false;
    LS.auth.onAuthStateChanged(async function (user) {
      if (!user || user.isAnonymous) {
        document.body.innerHTML =
          '<div style="max-width:520px;margin:15vh auto;text-align:center;padding:0 20px">' +
          '<h2 style="color:var(--text-light)">Sesión no iniciada</h2>' +
          '<p style="color:var(--text-gray)">Entrá al panel y volvé a abrir esta ficha.</p>' +
          '<p><a class="ls-btn ls-btn-primary" href="index.html">Ir al panel</a></p></div>';
        return;
      }
      if (initialized) return;
      try {
        const snap = await LS.db.ref("authorizedAdminsUids/" + user.uid).once("value");
        if (!snap.exists() || snap.val() !== true) {
          document.body.innerHTML =
            '<div style="max-width:520px;margin:15vh auto;text-align:center;padding:0 20px">' +
            '<h2 style="color:var(--text-light)">Cuenta no autorizada</h2>' +
            '<p style="color:var(--text-gray)">Esta cuenta no figura en <code>authorizedAdminsUids</code>.</p>' +
            '<p><a class="ls-btn ls-btn-primary" href="index.html">Volver al panel</a></p></div>';
          return;
        }
      } catch (err) {
        const code = (err && (err.code || err.message)) || "";
        if (/permission_denied|PERMISSION_DENIED/i.test(code)) {
          document.body.innerHTML =
            '<div style="max-width:520px;margin:15vh auto;text-align:center;padding:0 20px">' +
            '<h2 style="color:var(--text-light)">Cuenta no autorizada</h2>' +
            '<p style="color:var(--text-gray)">Esta cuenta no tiene permisos de administrador.</p>' +
            '<p><a class="ls-btn ls-btn-primary" href="index.html">Volver al panel</a></p></div>';
          return;
        }
      }
      if (initialized) return;
      initialized = true;
      onReady(user);
    });
  };

  /* ─────────────────────────────────────────────────────────────────────────
   * AVISOS
   * ───────────────────────────────────────────────────────────────────────── */
  let toastBox = null;
  LS.toast = function (msg, kind) {
    if (!toastBox) {
      toastBox = document.createElement("div");
      toastBox.className = "ls-toasts";
      document.body.appendChild(toastBox);
    }
    const el = document.createElement("div");
    el.className = "ls-toast " + (kind || "info");
    el.textContent = msg;
    toastBox.appendChild(el);
    // Los avisos que EXPLICAN algo se quedan más tiempo. Es la misma corrección
    // que B.41 hizo en la pantalla del celular: 1,8 s alcanzan para "✓ listo" y
    // no para una frase de dos renglones.
    const ms = kind === "error" ? (msg.length > 140 ? 15000 : 9000) : msg.length > 60 ? 6000 : 3200;
    setTimeout(() => {
      el.style.opacity = "0";
      setTimeout(() => el.remove(), 300);
    }, ms);
  };

  /* ─────────────────────────────────────────────────────────────────────────
   * COMANDOS AL CELULAR
   *
   * Mismo endpoint y mismo contrato que `runCommandOnDevice` de `app.js`, con dos
   * diferencias que importan:
   *
   *  1. Devuelve una promesa con el desenlace REAL (`applied` / `failed` /
   *     `rejected` / `timeout`) en vez de escribir en una barra de estado. Sin eso
   *     no se puede hacer una cola: la ficha nueva manda N comandos de un click y
   *     necesita saber cuál falló para poder decirlo.
   *  2. NUNCA llama "✓" al silencio. Es literal la corrección de B.42: hasta el
   *     3/9 el panel decía "✓ Comando enviado (sin confirmación del celular)" con
   *     tilde verde, que es indistinguible de que haya funcionado y también de un
   *     equipo apagado.
   * ───────────────────────────────────────────────────────────────────────── */
  const URL_CMD = "/api/sendCommand";

  /** PIN por dispositivo recordado en memoria, igual que el panel viejo. */
  LS.pins = {};

  /**
   * Lo que la Function contesta (412 `DEVICE_PIN_NOT_ENROLLED`) cuando la nube no tiene el
   * verificador del PIN de ese celular (1/11/2026, B.104). Es un problema del CELULAR, no del
   * administrador: pedirle un PIN acá no sirve de nada, no hay contra qué compararlo. Antes caía
   * en la rama `/PIN/i` de abajo, que pedía un PIN, reenviaba, y terminaba mostrando el código
   * crudo («No se pudo: DEVICE_PIN_NOT_ENROLLED»).
   */
  LS.TEXTO_PIN_NO_PUBLICADO =
    "Este celular todavía no le avisó a la nube su PIN de administrador, así que el panel no puede " +
    "verificar el tuyo. Lo publica solo en cuanto tenga internet (unos minutos). Si tiene una versión " +
    "vieja de LockSuite, mandale antes «Actualizar LockSuite (OTA)»: esa acción no pide PIN.";

  LS.askPin = function (deviceId, nombre, aviso) {
    return new Promise((resolve) => {
      if (typeof document === "undefined" || !document.body) {
        const v = typeof window !== "undefined" && typeof window.prompt === "function"
          ? window.prompt((aviso ? aviso + "\n\n" : "") + "PIN de administrador de " + (nombre || "este celular") + ":")
          : null;
        if (v) LS.pins[deviceId] = v;
        resolve(v || null);
        return;
      }
      const overlay = document.createElement("div");
      overlay.className = "ls-pin-backdrop";
      overlay.style.cssText =
        "position:fixed;inset:0;z-index:1000;background:rgba(9,13,18,0.78);display:flex;" +
        "align-items:center;justify-content:center;padding:16px;";
      const card = document.createElement("div");
      card.style.cssText =
        "width:100%;max-width:360px;background:var(--md-sys-color-surface-container-high,#1E293B);" +
        "color:var(--md-sys-color-on-surface,#E2E8F0);border:1px solid var(--md-sys-color-outline-variant,#334155);" +
        "border-radius:18px;padding:20px;box-shadow:0 16px 36px rgba(0,0,0,0.45);";
      const title = document.createElement("h3");
      title.style.cssText = "margin:0 0 6px;font-size:16px;";
      title.textContent = "PIN de " + (nombre || "este celular");
      const hint = document.createElement("p");
      hint.style.cssText = "margin:0 0 14px;font-size:12px;color:var(--text-muted,#94A3B8);";
      hint.textContent = "Se pide una sola vez por sesión de esta pestaña.";
      const warn = document.createElement("p");
      warn.className = "ls-pin-aviso";
      warn.setAttribute("role", "alert");
      warn.style.cssText = "margin:0 0 10px;font-size:13px;color:var(--md-sys-color-error,#F87171);";
      warn.textContent = aviso || "";
      if (!aviso) warn.style.display = "none";
      const input = document.createElement("input");
      input.type = "password";
      input.inputMode = "numeric";
      input.autocomplete = "off";
      input.placeholder = "Ingresá el PIN (4 a 16 dígitos)";
      input.className = "ls-input";
      input.style.cssText = "width:100%;box-sizing:border-box;margin-bottom:14px;";
      const actions = document.createElement("div");
      actions.style.cssText = "display:flex;gap:8px;justify-content:flex-end;";
      const btnCancel = document.createElement("button");
      btnCancel.type = "button";
      btnCancel.className = "ls-btn";
      btnCancel.textContent = "Cancelar";
      const btnOk = document.createElement("button");
      btnOk.type = "button";
      btnOk.className = "ls-btn ls-btn-primary";
      btnOk.textContent = "Confirmar";
      actions.appendChild(btnCancel);
      actions.appendChild(btnOk);
      card.appendChild(title);
      card.appendChild(hint);
      card.appendChild(warn);
      card.appendChild(input);
      card.appendChild(actions);
      overlay.appendChild(card);
      document.body.appendChild(overlay);

      let done = false;
      const finish = (val) => {
        if (done) return;
        done = true;
        overlay.remove();
        const clean = val ? String(val).trim() : "";
        if (clean) LS.pins[deviceId] = clean;
        resolve(clean || null);
      };
      btnCancel.addEventListener("click", () => finish(null));
      btnOk.addEventListener("click", () => finish(input.value));
      overlay.addEventListener("click", (ev) => { if (ev.target === overlay) finish(null); });
      input.addEventListener("keydown", (ev) => {
        if (ev.key === "Enter") { ev.preventDefault(); finish(input.value); }
        else if (ev.key === "Escape") { ev.preventDefault(); finish(null); }
      });
      setTimeout(() => input.focus(), 20);
    });
  };

  /** Cuántas veces, como mucho, se le pide el PIN al administrador en un mismo comando. */
  const MAX_PEDIDOS_PIN = 3;

  /** Texto del aviso cuando el PIN escrito no era. `quedan` lo dice la Function (puede faltar). */
  function avisoPinMalo(quedan) {
    if (typeof quedan !== "number") return "PIN incorrecto. Probá de nuevo.";
    if (quedan <= 0) return "PIN incorrecto. Si el próximo tampoco es, el panel queda bloqueado unos minutos para este celular.";
    if (quedan <= 3) return "PIN incorrecto. " + (quedan === 1 ? "Queda 1 intento" : "Quedan " + quedan + " intentos") + " antes del bloqueo temporal.";
    return "PIN incorrecto. Probá de nuevo.";
  }

  /**
   * Manda un comando y espera el ACK real.
   * @returns {Promise<{ok:boolean, status:string, reason:string}>}
   */
  LS.sendCommand = async function (deviceId, command, packages, extra, opts) {
    opts = opts || {};
    const timeoutMs = opts.timeoutMs || 12000;
    let pin = LS.pins[deviceId] || null;

    for (let pedidos = 0; ; ) {
      let res;
      try {
        const user = LS.auth.currentUser;
        if (!user) {
          return { ok: false, status: "sesion", reason: "tu sesión del panel se cerró. Volvé a entrar desde el panel principal." };
        }
        const idToken = await user.getIdToken();
        const payload = {
          deviceId: deviceId,
          command: command,
          packages: packages
            ? Array.isArray(packages) ? packages.join(",") : String(packages)
            : null,
          devicePin: pin,
          rememberDevice: false
        };
        if (extra) Object.assign(payload, extra);
        res = await fetch(URL_CMD, {
          method: "POST",
          headers: { "Content-Type": "application/json", Authorization: "Bearer " + idToken },
          body: JSON.stringify(payload)
        });
      } catch (e) {
        return { ok: false, status: "red", reason: "No se pudo hablar con el servidor: " + e.message };
      }

      if (!res.ok) {
        const err = (await res.json().catch(() => null)) || {};
        const msg = String(err.error || "HTTP_" + res.status);
        // La nube no tiene el PIN de ese celular: no se pregunta nada ni se reintenta (B.104).
        if (msg === "DEVICE_PIN_NOT_ENROLLED") {
          return { ok: false, status: "pin_no_publicado", reason: LS.TEXTO_PIN_NO_PUBLICADO };
        }
        // 9/11/2026 (auditoría): la Function ahora contesta 401 cuando la sesión venció o fue revocada
        // (antes llegaba como un 500 con el texto de la excepción), y 429 cuando hubo demasiados PIN
        // incorrectos desde esta cuenta para este celular. Ninguno de los dos se arregla pidiendo el PIN.
        if (res.status === 401) {
          return { ok: false, status: "sesion", reason: msg.replace(/^SESSION_(INVALID|REVOKED):\s*/, "") };
        }
        // 30/12/2026 (B.173): un PIN que el servidor NO aceptó no puede quedar recordado. Hasta hoy
        // quedaba en `LS.pins`, así que cada botón que se tocaba después lo volvía a mandar solo y
        // gastaba otro de los intentos: sin escribir nada más, el administrador se quedaba bloqueado.
        const pinMalo = msg === "PIN_INCORRECT";
        const pinTrabado = res.status === 429 || /^PIN_LOCKED/.test(msg);
        if (pinMalo || pinTrabado) delete LS.pins[deviceId];
        if (pinTrabado) {
          return { ok: false, status: "pin_bloqueado", reason: msg.replace(/^PIN_LOCKED:\s*/, "") };
        }
        // Falta el PIN de ese equipo, o el que se mandó no era: se pide (y se dice que no era).
        if (pinMalo || msg === "PIN_REQUIRED") {
          if (pedidos >= MAX_PEDIDOS_PIN) {
            return { ok: false, status: "pin_incorrecto", reason: "el PIN no es el de este celular." };
          }
          pedidos++;
          pin = await LS.askPin(deviceId, opts.nombre, pinMalo ? avisoPinMalo(err.attemptsLeft) : "");
          if (!pin) return { ok: false, status: "sin_pin", reason: "Hace falta el PIN de este celular." };
          continue;
        }
        return { ok: false, status: "rechazado", reason: msg };
      }

      // Un 200 que no se puede leer (un proxy o un corte a mitad de camino) no puede dejar el botón
      // trabado para siempre: se avisa que no se sabe si salió, que es la verdad.
      const data = await res.json().catch(() => null);
      if (!data || typeof data !== "object") {
        return { ok: false, status: "respuesta",
          reason: "el servidor contestó algo que el panel no entiende. Fijate si el cambio se aplicó antes de repetirlo." };
      }
      if (!data.commandId) return { ok: true, status: "enviado", reason: "" };

      // ─────────────────────────────────────────────────────────────────────
      // 26/10/2026 (B.95) — B.94 devolvía acá "encolado" apenas la Function decía
      // `queued: true`, sin esperar al celular. Pero `queued: true` viene en CASI TODO
      // comando (la copia del buzón se deja siempre, haya salido el FCM o no), así que
      // la ficha daba por "listo" lo que no sabía si había llegado, y nunca mostraba el
      // ✓ real. Lo que decide es si salió el FCM (`delivered`; con la Function vieja,
      // la ausencia de `fcmError`). Si salió, se espera el ack como siempre. Si no, el
      // comando va solo por el buzón: un celular que lo escucha en vivo (0.6.67+,
      // `mailboxLive`) lo aplica en segundos y se lo espera un rato; uno viejo lo ve en
      // su vuelta de 15 min y no tiene sentido trabar la pantalla esperándolo.
      //
      // Contrato de lo que devuelve, para quien llama:
      //   { ok: true,  status: "applied" }                     → el celular lo aplicó.
      //   { ok: true,  status: "pendiente", pendiente: true }  → NO falló: está en el
      //       buzón del celular y se aplica solo cuando lo levante. Mostrarlo con ⏳,
      //       nunca con ✓ (ver LS.resultado()).
      //   { ok: false, status: "failed" | "rejected" | … }     → falló de verdad.
      // ─────────────────────────────────────────────────────────────────────
      const porFcm = (typeof data.delivered === "boolean") ? data.delivered : !data.fcmError;
      let esperaMs = timeoutMs;
      if (!porFcm) {
        let enVivo = false;
        try {
          enVivo = (await LS.db.ref("devices/" + deviceId + "/mailboxLive").once("value")).val() === true;
        } catch (e) { enVivo = false; }
        esperaMs = enVivo ? Math.max(timeoutMs, 20000) : 1500;
      }
      const motivo = data.fcmError === "NO_FCM_TOKEN" ? "el equipo no tiene FCM"
        : data.fcmError ? "FCM: " + data.fcmError : "";

      return await new Promise((resolve) => {
        const ref = LS.db.ref("devices/" + deviceId + "/commandAcks/" + data.commandId);
        const t = setTimeout(() => {
          ref.off();
          resolve({
            ok: true,
            pendiente: true,
            status: "pendiente",
            // El texto nombra las causas reales, como pide B.42. Desde el 22/9 además
            // dice que el comando NO se perdió: quedó en el buzón del equipo
            // (devices/<id>/pendingCommands) y se aplica solo cuando vuelva a tener red.
            reason: porFcm
              ? "El celular no confirmó en " + Math.round(esperaMs / 1000) + " s (dormido o sin red). " +
                "Quedó en su buzón y se aplica solo cuando se conecte (hasta 15 min). " +
                "Si nunca se aplica, revisá el canal de comandos (\"Re-vincular\")."
              : "Quedó en el buzón del celular" + (motivo ? " (" + motivo + ")" : "") + ". " +
                "Se aplica solo cuando lo levante: en segundos si está con red y tiene LockSuite 0.6.67+, " +
                "si no, en su próxima vuelta (hasta 15 min)."
          });
        }, esperaMs);
        ref.on("value", (snap) => {
          if (!snap.exists()) return;
          const v = snap.val() || {};
          // ⚠️ 22/9/2026 — "sent" NO es un desenlace final: lo escribe la Cloud
          // Function ANTES de responder, así que casi siempre es lo PRIMERO que se ve.
          // "queued" tampoco: es la Function diciendo que el FCM no salió. Se sigue
          // esperando lo que diga el celular.
          if (v.status === "sent" || v.status === "queued") return;
          clearTimeout(t);
          ref.off();
          if (v.status === "applied") resolve({ ok: true, status: "applied", reason: porFcm ? "" : "llegó por el buzón" });
          else resolve({ ok: false, status: v.status || "failed", reason: v.reason || v.error || "" });
        });
      });
    }
  };

  /**
   * Texto y tipo de aviso para el resultado de LS.sendCommand (26/10/2026, B.95).
   * `textoOk` es lo que se dice cuando el celular CONFIRMÓ. Un comando pendiente no es
   * un error ni un éxito: se avisa con ⏳ y tipo "warn", y no se deshace nada en
   * pantalla — está en el buzón del celular y se va a aplicar solo.
   * @returns {[string, string]} [texto, tipo de toast]
   */
  LS.resultado = function (r, textoOk) {
    if (r && r.ok && r.pendiente) return ["⏳ Todavía sin confirmar: " + (r.reason || "quedó en el buzón del celular."), "warn"];
    if (r && r.ok) return [textoOk || "Listo.", "ok"];
    return ["No se pudo: " + ((r && (r.reason || r.status)) || "error desconocido"), "error"];
  };

  /* ─────────────────────────────────────────────────────────────────────────
   * TIENDA PLAY — «Verificar en Play» (29/10/2026, B.101)
   *
   * Le pregunta a la Cloud Function `checkPlayApps` si Google Play tiene cada paquete.
   * Va por el servidor porque el navegador no puede leer play.google.com (CORS) y porque
   * así el panel no depende de cómo cambie el marcado de esa página.
   *
   * ⚠️ La URL sigue el patrón de las demás funciones de segunda generación
   * (`<nombre en minúsculas>-<número de proyecto>.<región>.run.app`) pero NO está
   * confirmada contra un despliegue real: al desplegar hay que verificar que sea
   * exactamente esta (firebase deploy --only functions imprime la URL de cada función).
   *
   * @param {string[]} packages
   * @returns {Promise<Array<{packageName:string, status:"found"|"missing"|"unknown", title?:string, iconUrl?:string}>>}
   * @throws Error con el motivo, para que la pantalla lo muestre. Un error acá NUNCA debe
   *         leerse como «la app no existe»: solo `status: "missing"` dice eso.
   */
  const URL_CHECK_PLAY = "/api/checkPlayApps";
  const CHECK_PLAY_LOTE = 40; // mismo tope que play_lookup.js
  LS.checkPlayApps = async function (packages) {
    const lista = Array.from(new Set((packages || []).filter((p) => typeof p === "string" && p)));
    const out = [];
    for (let i = 0; i < lista.length; i += CHECK_PLAY_LOTE) {
      const lote = lista.slice(i, i + CHECK_PLAY_LOTE);
      let res;
      try {
        const idToken = await LS.auth.currentUser.getIdToken();
        res = await fetch(URL_CHECK_PLAY, {
          method: "POST",
          headers: { "Content-Type": "application/json", Authorization: "Bearer " + idToken },
          body: JSON.stringify({ packages: lote })
        });
      } catch (e) {
        throw new Error("no se pudo hablar con el servidor: " + e.message);
      }
      if (!res.ok) {
        const err = await res.json().catch(() => ({}));
        throw new Error(err.error || ("HTTP " + res.status +
          (res.status === 404 ? " — la función checkPlayApps no está desplegada, o su URL cambió" : "")));
      }
      const data = await res.json().catch(() => ({}));
      if (!data || !Array.isArray(data.results)) throw new Error("respuesta inesperada del servidor");
      for (const r of data.results) out.push(r);
    }
    return out;
  };

  /* ─────────────────────────────────────────────────────────────────────────
   * TIENDA CLÁSICA DE APKs — subida directa desde PC y borrado en Storage.
   * ───────────────────────────────────────────────────────────────────────── */
  const URL_CLASSIC_STORE_APK = "/api/classicStoreApk";

  async function postAuthJson(url, body) {
    if (!LS.auth.currentUser) throw new Error("Sesión no iniciada.");
    const idToken = await LS.auth.currentUser.getIdToken();
    let res;
    try {
      res = await fetch(url, {
        method: "POST",
        headers: { "Content-Type": "application/json", Authorization: "Bearer " + idToken },
        body: JSON.stringify(body),
      });
    } catch (e) {
      throw new Error("no se pudo hablar con el servidor: " + e.message);
    }
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      if (res.status === 504) {
        throw new Error("La operación tardó más de 60 s y el servidor web cortó la espera; puede seguir completándose en segundo plano — actualizá en unos segundos.");
      }
      throw new Error(data.error || ("HTTP " + res.status));
    }
    return data;
  }

  LS.classicStoreInitUpload = function (params) {
    return postAuthJson(URL_CLASSIC_STORE_APK, {
      action: "initUpload",
      packageName: params.packageName,
      fileName: params.fileName,
      sizeBytes: params.sizeBytes,
    });
  };

  LS.classicStoreDeleteObject = function (objectPath) {
    return postAuthJson(URL_CLASSIC_STORE_APK, { action: "deleteObject", objectPath });
  };

  /* ─────────────────────────────────────────────────────────────────────────
   * TIENDA AURORA — Descarga FDFE desde Google Play en servidor (B.132).
   * ───────────────────────────────────────────────────────────────────────── */
  const URL_AURORA_STORE = "/api/auroraStore";
  LS.URL_AURORA_STORE = URL_AURORA_STORE;

  function callAuroraStoreFn(body) {
    return postAuthJson(URL_AURORA_STORE, body);
  }

  LS.auroraGetStatus = () => callAuroraStoreFn({ action: "getStatus" });
  LS.auroraSaveConfig = (payload) => callAuroraStoreFn(Object.assign({ action: "saveConfig" }, payload || {}));
  LS.auroraClearConfig = () => callAuroraStoreFn({ action: "clearConfig" });
  LS.auroraTestAuth = (packageName) => callAuroraStoreFn({ action: "testAuth", packageName: packageName || "com.whatsapp" });
  LS.auroraSyncPackage = (packageName, force) => callAuroraStoreFn({ action: "syncPackage", packageName, force: !!force });
  LS.auroraSyncCatalog = (opts) => callAuroraStoreFn(Object.assign({ action: "syncCatalog" }, opts || {}));
  LS.auroraDeletePackage = (packageName) => callAuroraStoreFn({ action: "deletePackage", packageName });
  LS.auroraPoolStatus = () => callAuroraStoreFn({ action: "poolStatus" });
  LS.auroraPoolAddAccount = (payload) => callAuroraStoreFn(Object.assign({ action: "poolAddAccount" }, payload || {}));
  LS.auroraPoolRemoveAccount = (slotId) => callAuroraStoreFn({ action: "poolRemoveAccount", slotId });
  LS.auroraPoolToggleAccount = (slotId, enabled) => callAuroraStoreFn({ action: "poolToggleAccount", slotId, enabled: !!enabled });
  LS.auroraPoolTestAccount = (slotId) => callAuroraStoreFn({ action: "poolTestAccount", slotId });
  LS.auroraSetLegacySyncConfig = (payload) => callAuroraStoreFn(Object.assign({ action: "setLegacySyncConfig" }, payload || {}));

  LS.uploadToSignedUrl = function (uploadUrl, file, onProgress, contentType) {
    return new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      xhr.open("PUT", uploadUrl, true);
      xhr.setRequestHeader("Content-Type", contentType || "application/vnd.android.package-archive");
      xhr.upload.onprogress = function (ev) {
        if (ev.lengthComputable && typeof onProgress === "function") {
          onProgress(Math.round((ev.loaded * 100) / ev.total));
        }
      };
      xhr.onload = function () {
        if (xhr.status >= 200 && xhr.status < 300) {
          if (typeof onProgress === "function") onProgress(100);
          resolve();
        } else {
          reject(new Error("Error al subir archivo a Cloud Storage (HTTP " + xhr.status + ")."));
        }
      };
      xhr.onerror = function () {
        reject(new Error("Error de red o CORS al subir el APK a Cloud Storage."));
      };
      xhr.onabort = function () {
        reject(new Error("Subida cancelada."));
      };
      xhr.send(file);
    });
  };

  /* ─────────────────────────────────────────────────────────────────────────
   * ESTADO "EN LÍNEA"
   *
   * Mismos umbrales que el panel viejo, y por el motivo que dejó anotado B.29:
   * llamarle "desconectado" a los 5 minutos es engañoso, porque un FCM de alta
   * prioridad despierta al equipo igual. Un celular "en reposo" se administra sin
   * problema; por eso el estado del medio existe y no dice "desconectado".
   * ───────────────────────────────────────────────────────────────────────── */
  LS.estadoConexion = function (lastSeen) {
    const mins = (Date.now() - (lastSeen || 0)) / 60000;
    if (!lastSeen) return { txt: "sin datos", cls: "off" };
    if (mins < 5) return { txt: "en línea", cls: "on" };
    if (mins < 20) return { txt: "en reposo", cls: "idle" };
    if (mins < 60 * 24) return { txt: "hace " + Math.round(mins / 60) + " h", cls: "off" };
    return { txt: "hace " + Math.round(mins / 1440) + " d", cls: "off" };
  };

  LS.fecha = function (ms) {
    if (!ms) return "—";
    try { return new Date(ms).toLocaleString("es-AR"); } catch (e) { return "—"; }
  };

  /* ─────────────────────────────────────────────────────────────────────────
   * CATÁLOGO
   * ───────────────────────────────────────────────────────────────────────── */
  LS.catalogo = function () {
    const c = window.LOCKSUITE_CATALOG;
    if (!c) {
      LS.toast("Falta catalog.js: corré python tools/gen_catalog_js.py y desplegá.", "error");
      return { apps: [], infrastructure: [], blockAlways: [], sharedCdn: [], neverBlock: [] };
    }
    return c;
  };

  LS.politicas = function () {
    const p = window.LOCKSUITE_POLICIES;
    if (!p) {
      LS.toast("Falta policies.js: corré python tools/gen_policies_js.py y desplegá.", "error");
      return { policies: [] };
    }
    return p;
  };

  /**
   * Los dominios EFECTIVOS de una app: catálogo de fábrica corregido con lo que el
   * panel haya guardado. Es la misma cuenta que hace `WhitelistManager` en el
   * celular (`allowedDomainsOf` / `blockedDomainsOf`), y tiene que dar lo mismo:
   * si no, el panel muestra una cosa y el equipo aplica otra, que es la familia
   * de bugs que este proyecto arrastra desde B.28.
   */
  LS.dominiosDe = function (pkg, custom) {
    const base = (LS.catalogo().apps || []).find((a) => a.pkg === pkg) || { allow: [], block: [], label: pkg };
    const c = (custom || {})[LS.pkgKey(pkg)] || {};
    const norm = (d) => String(d).trim().replace(/\.$/, "").toLowerCase();
    const desbloq = new Set((c.unblock || []).map(norm));
    return {
      label: base.label || pkg,
      note: base.note || "",
      allow: (base.allow || []).map((d) => ({ d: d, origen: "fabrica" }))
        .concat((c.allow || []).map((d) => ({ d: d, origen: "panel" }))),
      block: (base.block || []).filter((d) => !desbloq.has(norm(d))).map((d) => ({ d: d, origen: "fabrica" }))
        .concat((c.block || []).map((d) => ({ d: d, origen: "panel" }))),
      unblocked: (base.block || []).filter((d) => desbloq.has(norm(d)))
    };
  };

  /* ─────────────────────────────────────────────────────────────────────────
   * MODO CLARO / OSCURO (Material Design 3)
   * ───────────────────────────────────────────────────────────────────────── */
  LS.applyTheme = function (theme) {
    document.documentElement.setAttribute("data-theme", theme);
    document.documentElement.classList.toggle("theme-light", theme === "light");
    try { localStorage.setItem("ls_theme", theme); } catch (_) {}
    const btn = document.getElementById("theme-toggle-btn");
    if (btn) {
      btn.textContent = theme === "light" ? "🌙 Oscuro" : "☀️ Claro";
    }
  };

  LS.initTheme = function () {
    const savedTheme = localStorage.getItem("ls_theme") || "light";
    LS.applyTheme(savedTheme);

    const btn = document.getElementById("theme-toggle-btn");
    if (btn) {
      btn.addEventListener("click", function () {
        const current = document.documentElement.getAttribute("data-theme") || "light";
        const next = current === "light" ? "dark" : "light";
        LS.applyTheme(next);
      });
    }
  };

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", LS.initTheme);
  } else {
    LS.initTheme();
  }

  // Confinamiento kosher en :admin-app: los enlaces internos navegan en la misma vista
  if (/LockSuiteAdminApp/.test(navigator.userAgent)) {
    const retarget = () => {
      document.querySelectorAll('a[target="_blank"]').forEach((a) => {
        if (!a.href || a.href.startsWith("javascript:")) return;
        try {
          const u = new URL(a.href, location.href);
          if (u.origin === location.origin) a.target = "_self";
        } catch (_) {}
      });
    };
    if (document.readyState === "loading") {
      document.addEventListener("DOMContentLoaded", retarget);
    } else {
      retarget();
    }
  }
})();
