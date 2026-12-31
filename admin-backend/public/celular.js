/* ═══════════════════════════════════════════════════════════════════════════
 * celular.js — la ficha completa de UN celular (10/9/2026; rearmada el 26/10/2026, B.98).
 *
 * LA IDEA QUE ORDENA TODO, Y CONVIENE LEERLA ANTES DE TOCAR ALGO
 * ─────────────────────────────────────────────────────────────────────────
 * Una app está en uno de TRES estados, y ese estado decide las tres cosas a la
 * vez: si se ve y se puede abrir, si se puede bajar de la Tienda, y qué dominios
 * suyos resuelven. Eso ya lo hacía `WhitelistManager.setState()` en el celular
 * desde B.53 ("un solo toque"); lo que faltaba era que fuera **la** interfaz, por
 * equipo, en vez de una pestaña global escondida.
 *
 * "Lista negra" y "lista blanca" dejan de ser dos pantallas distintas: son la
 * MISMA lista, y lo único que cambia entre los modos es qué le pasa a las apps
 * SIN MARCAR. Eso es lo que saca de encima la sensación de "cosas en distintas
 * pestañas": no hay dos configuraciones que mantener en la cabeza, hay una sola
 * con un interruptor arriba.
 *
 * LAS TRES DECISIONES DE DISEÑO
 * ─────────────────────────────────────────────────────────────────────────
 * 1. **El carrito de cambios.** Cada interruptor del panel viejo es un comando
 *    FCM que espera hasta 10 s la confirmación del celular. Con 71 interruptores,
 *    configurar un equipo a mano son 71 esperas — literal el *"configurar un
 *    equipo desde cero lleva tiempo y paciencia"* que B.57 cita del dueño. Acá se
 *    marca todo lo que se quiera y se manda con un botón.
 *
 *    Y la parte honesta: **lo que se puede mandar junto de verdad se manda junto,
 *    y lo que no, no se disfraza.** Las decisiones de apps viajan por la base de
 *    datos (`devices/<id>/appPolicy`) y se cierran con UN solo `SYNC_WHITELIST`,
 *    así que 30 apps son 30 escrituras y 1 comando. Las políticas sí son un
 *    comando cada una —así está hecho el canal—, pero salen de un click y con una
 *    lista de progreso al lado, que es la diferencia entre esperar y volver más
 *    tarde. Ninguna de las dos cosas se marca como aplicada hasta que el celular
 *    lo confirma (B.42: nunca un ✓ sobre el silencio).
 *
 * 2. **Lo global se ve como global.** El catálogo de dominios y la Tienda son de
 *    toda la flota. Antes eso no se notaba —eran pestañas iguales a las demás— y
 *    tocar ahí le cambiaba la configuración a todos los equipos. Acá, lo que es
 *    global lleva la palabra "global" al lado y se edita en otra pantalla.
 *
 * 3. **No se toca `app.js` ni `index.html`.** Si algo de acá falla, el panel de
 *    siempre sigue entero. Era la condición del pedido y además es lo prudente.
 *
 * 26/10/2026 (B.98) — LO QUE SE AGREGÓ PARA QUE SEA COMPLETA
 * ─────────────────────────────────────────────────────────────────────────
 * El dueño: «en ficha completa faltan cosas que se pueden hacer solo desde vista
 * rápida». Estaban afuera: los controles por app (ocultar, suspender, web,
 * internet, imágenes, actualizar), Play Store (oculta/suspendida, ocultar íconos),
 * la lista de apps permitidas, «desbloquear todas», olvidar la confianza del PIN,
 * archivar y eliminar el equipo, el detector de navegadores embebidos y «terminar
 * un alta». Ahora están todos, y se sumaron dos secciones: **Actualizaciones** (el
 * proceso de cada actualización paso a paso, en vivo, con su camino y su motivo —
 * ver B.97 en el celular) y **Diagnóstico** (todo lo que reporta el equipo).
 *
 * Los controles por app NO pasan por el carrito: son de un toque, como en la vista
 * rápida, porque se usan de a uno ("ocultale esta app ya"). Mientras el celular no
 * reporta el estado nuevo, el botón muestra ⏳ en vez de volver solo al valor viejo.
 *
 * ⚠️ CHEQUEO DE COMANDOS: `tools/check_panel_commands.py` encuentra los comandos de
 * este archivo por su FORMA: el nombre entre comillas como segundo argumento de
 * LS.sendCommand, la primera celda de una tabla de arrays, las claves on/off de un
 * objeto, un push(…) o las dos ramas de un ternario. Un comando armado de otra manera
 * (concatenado, en una variable) es un punto ciego del chequeo: escribilo en una de
 * esas formas. (Este comentario no lleva ejemplos literales a propósito: el chequeo
 * los tomaría por comandos de verdad.)
 * ═══════════════════════════════════════════════════════════════════════════ */

(function () {
  "use strict";

  const $ = (id) => document.getElementById(id);
  const esc = LS.esc;

  const deviceId = LS.qs("id");
  if (!deviceId) {
    document.body.innerHTML =
      '<div style="max-width:520px;margin:15vh auto;text-align:center">' +
      '<h2 style="color:var(--text-light)">Falta el celular</h2>' +
      '<p style="color:var(--text-gray)">Esta página se abre desde el panel.</p>' +
      '<p><a class="ls-btn ls-btn-primary" href="index.html">Ir al panel</a></p></div>';
    return;
  }

  /** Paquete propio: no se ofrece "actualizar LockSuite por Play Store" (eso es el OTA). */
  const PKG_LOCKSUITE = "com.ejemplo.locksuite";
  const PKG_PLAY = "com.android.vending";

  /**
   * Primera versión de LockSuite con el camino de la Tienda y el registro paso a paso
   * (B.97). Solo se usa para AVISAR que un equipo más viejo actualiza como antes.
   * ⚠️ Si al desplegar B.97 la versión no es 0.6.68 (131), ajustar este número.
   */
  const VERSION_CON_B97 = 131;
  const VERSION_CON_INSTALL_APP = 167;

  /* ═════════════════════════════════════════════════════════════════════════
   * ESTADO
   * ═══════════════════════════════════════════════════════════════════════ */
  const S = {
    device: {},            // devices/<id>
    appPolicy: {},         // devices/<id>/appPolicy      (override de ESTE equipo)
    allowedPackages: [],   // globalSettings/allowedPackages (tienda)
    storeApps: {},         // storeApps
    auroraPackages: {},    // auroraStore/packages
    presets: {},           // presets guardados
    tpGlobal: [],          // globalSettings/playStore/apps como filas (TiendaLogic.rowsFromSaved)
    tp: { trabajo: null }, // apps extra de este celular que se están editando (null = nada sin guardar)
    installed: [],         // apps instaladas reportadas por el equipo (solo paquetes)
    instaladas: {},        // paquete -> datos que reporta el equipo (devices/<id>/apps)
    // Carrito
    pendPol: {},           // campo -> boolean
    aplicando: false,
    // Estado de la pantalla (no se pierde al redibujar)
    ui: {
      instAbiertos: new Set(),  // filas de Apps del celular con "Más" abierto
      instFiltro: "usuario",
      baFiltro: "todas",
      rutaUpd: "auto",
      esperando: {},            // "pkg|accion" -> { quiere, hasta, buzon }
      remoteInstallMsg: "",
      remoteInstallBusy: false,
      cerrado: false            // el equipo se archivó o eliminó desde esta ficha
    }
  };

  const nombreDispositivo = () =>
    S.device.deviceName || (S.device.info && S.device.info.deviceName) ||
    S.device.model || (S.device.info && S.device.info.model) || "Celular";

  /** Igual que `field()` del panel viejo: los campos viven arriba o en `info`. */
  function campo(key, fallback) {
    const d = S.device;
    if (d && d[key] !== undefined && d[key] !== null) return d[key];
    if (d && d.info && d.info[key] !== undefined && d.info[key] !== null) return d.info[key];
    return fallback;
  }

  /**
   * ¿Cambió lo que dibuja esta parte desde la última vez? El celular reescribe su nodo
   * cada pocos segundos (y cada 1,5 s durante una actualización): redibujar la lista de
   * apps en cada latido cerraba lo que el administrador tenía abierto y le cerraba el
   * desplegable de la mano.
   */
  const firmas = {};
  function cambio(clave, datos) {
    const f = JSON.stringify(datos);
    if (firmas[clave] === f) return false;
    firmas[clave] = f;
    return true;
  }

  /** Comando a ESTE celular, con el nombre para el pedido de PIN. */
  const opc = (extra) => Object.assign({ nombre: nombreDispositivo() }, extra || {});

  function hace(ms) {
    const s = Math.max(0, Math.round(ms / 1000));
    if (s < 60) return s + " s";
    const m = Math.floor(s / 60);
    if (m < 60) return m + " min" + (s % 60 ? " " + (s % 60) + " s" : "");
    const h = Math.floor(m / 60);
    if (h < 48) return h + " h" + (m % 60 ? " " + (m % 60) + " min" : "");
    return Math.round(h / 24) + " días";
  }

  /* ═════════════════════════════════════════════════════════════════════════
   * ESTADO EFECTIVO DE UNA APP (filtro)
   *
   * Es la MISMA cuenta que hace `WhitelistManager.allDecisions()` en el celular:
   * catálogo global primero, override del equipo encima. Si esto y el Kotlin
   * dieran distinto, el panel mostraría una cosa y el equipo aplicaría otra —
   * que es la familia de bugs que este proyecto arrastra desde B.28.
   * ═══════════════════════════════════════════════════════════════════════ */
  function normalizarEstadoApp(raw) {
    return raw === "allow" || raw === "block" ? raw : "unset";
  }

  function estadoDe(pkg) {
    const k = LS.pkgKey(pkg);
    if (campo("whitelistEnabled", false) && window.LSWhitelistUI && window.LSWhitelistUI.working) {
      const app = window.LSWhitelistUI.working.apps.find((a) => a.packageName === pkg);
      if (app) {
        if (app.status === "blocked") return "block";
        if (app.status === "enabled") return "allow";
        return "unset";
      }
    }
    return normalizarEstadoApp(S.appPolicy[k]);
  }

  /* ═════════════════════════════════════════════════════════════════════════
   * NAVEGACIÓN
   * ═══════════════════════════════════════════════════════════════════════ */
  $("c-rail").addEventListener("click", (e) => {
    const b = e.target.closest("button[data-sec]");
    if (!b) return;
    irA(b.dataset.sec);
  });

  // Enlaces internos (`data-ir="seccion"`) en cualquier parte de la ficha.
  document.addEventListener("click", (e) => {
    const a = e.target.closest("[data-ir]");
    if (!a) return;
    e.preventDefault();
    irA(a.dataset.ir);
  });

  function irA(sec) {
    if (sec === "apps") sec = "whitelist";
    if (sec === "whitelist" && Object.keys(S.device || {}).length && !campo("whitelistEnabled", false)) {
      sec = "resumen";
    }
    if (!document.querySelector('.ls-section[data-sec="' + sec + '"]')) sec = "resumen";
    document.querySelectorAll("#c-rail button").forEach((x) =>
      x.classList.toggle("active", x.dataset.sec === sec));
    document.querySelectorAll(".ls-section").forEach((x) =>
      x.classList.toggle("active", x.dataset.sec === sec));
    history.replaceState(null, "", "?id=" + encodeURIComponent(deviceId) + "#" + sec);
    window.scrollTo(0, 0);
  }
  if (location.hash) irA(location.hash.slice(1));

  // Buscador de arriba: manda a la sección donde está lo que se buscó. Es lo que
  // reemplaza a "acordarse en qué pestaña estaba tal cosa".
  $("c-buscar").addEventListener("input", function () {
    const q = this.value.trim().toLowerCase();
    if (!q) return;
    const hayInst = Object.values(S.instaladas)
      .some((a) => (a.label || "").toLowerCase().includes(q) || (a.packageName || "").toLowerCase().includes(q));
    const hayBa = window.LSAppBlocks && window.LSAppBlocks.matchesQuery(q);
    const hayPol = (LS.politicas().policies || [])
      .some((p) => (!window.LSAppBlocks || !window.LSAppBlocks.POLICY_FIELDS.has(p.field)) &&
        (p.label.toLowerCase().includes(q) || p.field.toLowerCase().includes(q)));
    const hayWl = window.LSWhitelistUI && window.LSWhitelistUI.matchesQuery(q);
    if (hayBa) {
      $("c-ba-buscar").value = q;
      S.ui.baFiltro = "todas";
      irA("bloqapps"); pintarBloqApps();
    } else if (hayInst) {
      $("c-inst-buscar").value = q;
      S.ui.instFiltro = "todas";
      irA("celapps"); pintarInstaladas();
    } else if (hayWl) {
      $("wl-apps-search").value = q;
      irA("whitelist");
      window.LSWhitelistUI.renderApps();
    } else if (hayPol) { $("c-pol-buscar").value = q; irA("politicas"); pintarPoliticas(); }
  });
  document.addEventListener("keydown", (e) => {
    if (e.key === "/" && document.activeElement.tagName !== "INPUT" &&
        document.activeElement.tagName !== "TEXTAREA") {
      e.preventDefault();
      $("c-buscar").focus();
    }
  });

  /* ═════════════════════════════════════════════════════════════════════════
   * CARRITO
   * ═══════════════════════════════════════════════════════════════════════ */
  function cuentaCarrito() {
    return Object.keys(S.pendPol).length;
  }

  function pintarCarrito() {
    const n = cuentaCarrito();
    const cart = $("c-cart");
    cart.classList.toggle("show", n > 0);
    if (!n) return;
    $("c-cart-n").textContent = n === 1 ? "1 cambio sin aplicar" : n + " cambios sin aplicar";
    $("c-cart-detalle").textContent = n + (n === 1 ? " política" : " políticas") + " (1 comando cada una)";
  }

  $("c-cart-descartar").addEventListener("click", () => {
    if (!cuentaCarrito()) return;
    if (!confirm("¿Descartar los cambios sin aplicar?")) return;
    S.pendPol = {};
    pintarTodo();
  });

  $("c-cart-aplicar").addEventListener("click", aplicarCarrito);

  // Aviso al cerrar con cambios sin aplicar. Sin esto, cerrar la pestaña por
  // costumbre tira el trabajo sin decir nada.
  window.addEventListener("beforeunload", (e) => {
    if (cuentaCarrito() && !S.aplicando) { e.preventDefault(); e.returnValue = ""; }
  });

  /**
   * Motivos por los que NINGÚN otro cambio del carrito puede salir bien (30/12/2026, B.173): falta el
   * PIN, el panel está bloqueado por PIN incorrectos, venció la sesión, la nube no tiene el PIN del
   * celular. Hasta hoy se seguía igual con el siguiente, y con diez cambios pedía el PIN diez veces.
   */
  const SIN_REMEDIO = new Set(["sin_pin", "pin_incorrecto", "pin_bloqueado", "pin_no_publicado", "sesion"]);

  async function aplicarCarrito() {
    if (S.aplicando || !cuentaCarrito()) return;
    S.aplicando = true;
    const btn = $("c-cart-aplicar");
    btn.disabled = true;
    const log = $("c-acciones-log");
    irA("acciones");
    log.innerHTML = "";

    const linea = (txt, cls) => {
      const d = document.createElement("div");
      d.className = cls || "wait";
      d.textContent = txt;
      log.appendChild(d);
      return d;
    };

    let fallaron = 0;
    let enCola = 0;   // 26/10/2026 (B.95): mandados pero sin confirmar (en el buzón)
    let corte = "";   // 30/12/2026 (B.173): por qué se dejó de mandar (ver SIN_REMEDIO)

    try {
    // ── POLÍTICAS: un comando cada una, en fila ───────────────────────
    const pols = LS.politicas().policies || [];
    for (const campoNombre of Object.keys(S.pendPol)) {
      const def = pols.find((p) => p.field === campoNombre);
      if (!def) continue;
      const encender = S.pendPol[campoNombre];
      const cmd = encender ? def.on : def.off;
      const l = linea("… " + def.label);
      const r = await LS.sendCommand(deviceId, cmd, null, null,
        { nombre: nombreDispositivo(), timeoutMs: 12000 });
      if (r.ok && r.pendiente) {
        // 26/10/2026 (B.95): está en el buzón del celular. Se saca del carrito porque
        // la orden ya quedó guardada del lado del equipo (reenviarla no agrega nada).
        enCola++;
        l.className = "wait";
        l.textContent = "⏳ " + def.label + " — en el buzón del celular, sin confirmar todavía";
        delete S.pendPol[campoNombre];
      } else if (r.ok) {
        l.className = "ok";
        l.textContent = "✓ " + def.label;
        delete S.pendPol[campoNombre];
      } else {
        fallaron++;
        l.className = "bad";
        l.textContent = "✗ " + def.label + " — " + (r.reason || r.status);
        // Se DEJA en el carrito a propósito: lo que no se aplicó tiene que
        // seguir viéndose como pendiente, no desaparecer como si hubiera salido.
        if (SIN_REMEDIO.has(r.status)) { corte = r.reason || r.status; break; }
      }
    }

    if (corte) {
      linea("No se mandó nada más: " + corte + " Lo que falta sigue marcado abajo.", "bad");
      LS.toast("No se aplicó todo: " + corte, "error");
    } else if (!fallaron && enCola) {
      S.pendPol = {};
      linea("⏳ " + enCola + " cambio(s) quedaron en el buzón del celular sin confirmar todavía. " +
        "No hace falta mandarlos de nuevo: se aplican solos cuando el celular los levante.", "wait");
      LS.toast("Mandado. " + enCola + " sin confirmar todavía: quedaron en el buzón del celular.", "warn");
    } else if (!fallaron) {
      S.pendPol = {};
      linea("✓ Listo, todo aplicado.", "ok");
      LS.toast("Cambios aplicados.", "ok");
    } else {
      linea("Quedaron " + fallaron + " sin aplicar. Lo que falló sigue marcado abajo.", "bad");
      LS.toast("Quedaron " + fallaron + " cambios sin aplicar. Mirá la lista de arriba.", "error");
    }
    } catch (e) {
      linea("Se cortó: " + e.message + ". Lo que falta sigue marcado abajo.", "bad");
      LS.toast("No se pudo terminar de aplicar: " + e.message, "error");
    } finally {
      // Pase lo que pase, el botón vuelve: si no, el carrito quedaba «aplicando» hasta recargar.
      S.aplicando = false;
      btn.disabled = false;
      pintarTodo();
    }
  }

  /**
   * Mantiene `globalSettings/allowedPackages` alineado con las apps permitidas.
   *
   * ⚠️ Es GLOBAL (la Tienda lo es), así que se toca lo mínimo: se agrega lo que se
   * permitió acá y se saca solo lo que se prohibió acá. No se reescribe la lista
   * entera desde este equipo — eso le cambiaría la Tienda a toda la flota por
   * configurar un teléfono, que es justo la sorpresa que esta pantalla viene a
   * eliminar.
   */
  async function sincronizarAllowedPackages(pkgs) {
    const ref = LS.db.ref("globalSettings/allowedPackages");
    const snap = await ref.once("value");
    const crudo = snap.val();
    const lista = Array.isArray(crudo)
      ? crudo.slice()
      : typeof crudo === "string" ? crudo.split(",").map((s) => s.trim()).filter(Boolean) : [];
    let cambiada = false;
    for (const pkg of pkgs) {
      const st = estadoDe(pkg);
      const i = lista.indexOf(pkg);
      if (st === "allow" && i < 0) { lista.push(pkg); cambiada = true; }
      if (st === "block" && i >= 0) { lista.splice(i, 1); cambiada = true; }
    }
    if (cambiada) await ref.set(lista);
  }

  /* ═════════════════════════════════════════════════════════════════════════
   * MODO DEL FILTRO Y SWITCH DE LISTA BLANCA
   * ═══════════════════════════════════════════════════════════════════════ */
  const MODOS = [
    {
      id: "negra",
      titulo: "Lista negra",
      desc: "Lo normal. Solo se bloquean los dominios prohibidos y reglas propias del celular."
    },
    {
      id: "simulacion",
      titulo: "Lista blanca — simulación",
      desc: "No bloquea nada todavía: anota qué habría bloqueado, para completar las listas mirando el equipo real."
    },
    {
      id: "estricta",
      titulo: "Lista blanca — estricta",
      desc: "Solo resuelven los dominios permitidos de la lista blanca propia de este celular."
    }
  ];

  function modoActual() {
    if (!campo("whitelistEnabled", false)) return "negra";
    return campo("whitelistSimulation", true) ? "simulacion" : "estricta";
  }

  function pintarSwitchListaBlanca() {
    const wlOn = campo("whitelistEnabled", false) === true;
    const isSim = campo("whitelistSimulation", true) !== false;
    const railBtn = $("c-rail-whitelist");
    if (railBtn) railBtn.classList.toggle("hidden", !wlOn);

    if (!wlOn) {
      const sec = document.querySelector(".ls-section.active");
      if (sec && sec.dataset.sec === "whitelist") irA("resumen");
    }

    const cont = $("c-wl-switch-card");
    if (!cont || !cambio("wl-switch", [wlOn, isSim])) return;

    cont.innerHTML =
      '<div class="ls-wl-switch-row">' +
        '<div>' +
          '<h3 style="margin:0">🛡️ Modo lista blanca</h3>' +
          '<p class="ls-hint" style="margin:4px 0 0">' +
            (wlOn
              ? "Activado en este celular (" + (isSim ? "en Simulación" : "ESTRICTA") + "). Cada dispositivo mantiene su propio catálogo, respaldos y auditoría."
              : "Desactivado: el celular funciona en modo lista negra normal y la sección Lista blanca permanece oculta.") +
          '</p>' +
        '</div>' +
        '<div style="display:flex; align-items:center; gap:12px">' +
          (wlOn ? '<button type="button" class="ls-btn ls-btn-sm ls-btn-primary" data-ir="whitelist">Abrir Lista blanca →</button>' : "") +
          '<label class="ls-sw" title="Activar o desactivar modo lista blanca"><input type="checkbox" id="c-wl-master-sw"' + (wlOn ? " checked" : "") + '><span></span></label>' +
        '</div>' +
      '</div>';

    $("c-wl-master-sw").addEventListener("change", async function () {
      const encender = this.checked;
      this.disabled = true;
      const r = await LS.sendCommand(deviceId, encender ? "ENABLE_WHITELIST_MODE" : "DISABLE_WHITELIST_MODE",
        null, null, { nombre: nombreDispositivo() });
      this.disabled = false;
      if (!r.ok) {
        this.checked = !encender;
        LS.toast("No se pudo cambiar el modo: " + (r.reason || r.status), "error");
        return;
      }
      LS.toast(...LS.resultado(r, encender ? "Modo lista blanca activado." : "Modo lista blanca apagado."));
      if (encender) {
        if (railBtn) railBtn.classList.remove("hidden");
        irA("whitelist");
      }
    });
  }

  /* ═════════════════════════════════════════════════════════════════════════
   * DETECTOR DE NAVEGADORES EMBEBIDOS (B.60) — antes solo en la pestaña Lista
   * blanca del panel, eligiendo el celular en una lista. Mismo flujo: encender,
   * dejarlo en simulación unos días mirando lo que anota, y recién ahí bloquear.
   * ═══════════════════════════════════════════════════════════════════════ */
  function pintarIab() {
    const on = campo("iabFinderEnabled", false) === true;
    const sim = campo("iabFinderSimulation", true) !== false;
    const mode = campo("iabFinderMode", "standard") === "strict" ? "strict" : "standard";
    const appModes = campo("iabAppModes", {}) || {};
    const audit = campo("embeddedBrowserAudit", {}) || {};
    const descartadas = campo("iabFinderDropped", 0);
    if (!cambio("iab", [on, sim, mode, audit, appModes, descartadas])) return;

    const filas = Object.keys(audit).map((k) => audit[k]).filter(Boolean)
      .sort((a, b) => (b.hits || 0) - (a.hits || 0));
    const modeLbl = mode === "strict" ? "Estricto" : "Estándar";
    const estado = !on ? '<span class="ls-chip">apagado</span>'
      : sim ? '<span class="ls-chip warn">encendido · simulación (' + modeLbl + ')</span>'
      : '<span class="ls-chip bad">encendido · BLOQUEA (' + modeLbl + ')</span>';

    $("c-iab").innerHTML =
      "<h3>🕵️ Detector de navegadores embebidos (WebView / IAB)</h3>" +
      '<p class="ls-hint">Controla navegadores embebidos y Custom Tabs sin cortar las APIs normales de la app. ' +
      "<b>Estándar</b> bloquea barras de URL, controles de navegador y URLs prohibidas; " +
      "<b>Estricto</b> además bloquea WebViews grandes sin URL verificada.</p>" +
      '<div class="ls-row" style="margin-bottom:10px">' + estado + "</div>" +
      '<div class="ls-row" style="flex-wrap:wrap; gap:8px">' +
        '<button class="ls-btn" id="c-iab-on">' + (on ? "Apagar detector" : "Encender detector") + "</button>" +
        '<button class="ls-btn' + (mode === "standard" ? " ls-btn-primary" : "") + '" id="c-iab-mode-std">Modo: Estándar</button>' +
        '<button class="ls-btn' + (mode === "strict" ? " ls-btn-primary" : "") + '" id="c-iab-mode-strict">Modo: Estricto</button>' +
        '<button class="ls-btn" id="c-iab-sim"' + (on ? "" : " disabled") + ">" +
          (sim ? "Pasar a bloquear de verdad" : "Volver a simulación") + "</button>" +
        '<button class="ls-btn" id="c-iab-clear">Vaciar la lista</button>' +
      "</div>" +
      '<div class="ls-domtitle" style="margin-top:14px">Lo que detectó en este celular</div>' +
      (filas.length
        ? '<div class="ls-tablewrap"><table class="ls-table"><thead><tr><th>App</th><th>Motivo y URL</th><th>Veces</th><th>Estado / Excepción</th></tr></thead><tbody>' +
          filas.map((f) => {
            const pkg = f.packageName || "";
            const effLbl = f.effectiveMode === "strict" ? "Estricto" : "Estándar";
            const curAppMode = pkg ? (appModes[String(pkg).replace(/\./g, "_")] || "inherit") : "inherit";
            const actions = pkg ? (
              '<div style="display:flex; gap:4px; flex-wrap:wrap; margin-top:4px">' +
              [["allow", "Permitir"], ["standard", "Estándar"], ["strict", "Estricto"], ["inherit", "Perfil"]].map(([mv, ml]) =>
                '<button class="ls-btn ls-btn-sm' + (curAppMode === mv ? " ls-on" : "") +
                '" data-iab-pkg="' + esc(pkg) + '" data-iab-mode="' + mv + '">' + ml + "</button>"
              ).join("") + "</div>"
            ) : "";
            return "<tr><td style=\"font-family:monospace\">" + esc(pkg || "?") + "</td><td>" +
              esc(f.reason || "") +
              (f.detectedUrl ? '<br><small style="color:var(--accent)">URL: ' + esc(f.detectedUrl) + "</small>" : "") +
              (f.antiLoopTriggered ? '<br><span class="ls-chip warn">🛡️ anti-bucle</span>' : "") +
              "</td><td>" + esc(String(Number(f.hits) || 0)) + "</td><td>" +
              (f.blocked ? '<span class="ls-chip bad">bloqueada · ' + effLbl + "</span>" : '<span class="ls-chip">solo anotada · ' + effLbl + "</span>") +
              actions + "</td></tr>";
          }).join("") + "</tbody></table></div>" +
          (descartadas > 0 ? '<p class="ls-hint">Y ' + esc(String(descartadas)) + " app(s) más que no entraron por el tope de la lista.</p>" : "")
        : '<p class="ls-empty">' + (on ? "Todavía no detectó ningún navegador embebido." : "El detector está apagado en este celular.") + "</p>");

    $("c-iab-on").addEventListener("click", async function () {
      this.disabled = true;
      const r = await LS.sendCommand(deviceId, on ? "DISABLE_IAB_FINDER" : "ENABLE_IAB_FINDER", null, null, opc());
      this.disabled = false;
      LS.toast(...LS.resultado(r, on ? "Detector apagado." : "Detector encendido, en simulación: no bloquea nada todavía."));
    });
    $("c-iab-mode-std").addEventListener("click", async function () {
      this.disabled = true;
      const r = await LS.sendCommand(deviceId, "SET_IAB_MODE_STANDARD", null, null, opc());
      this.disabled = false;
      LS.toast(...LS.resultado(r, "Modo IAB cambiado a Estándar."));
    });
    $("c-iab-mode-strict").addEventListener("click", async function () {
      this.disabled = true;
      const r = await LS.sendCommand(deviceId, "SET_IAB_MODE_STRICT", null, null, opc());
      this.disabled = false;
      LS.toast(...LS.resultado(r, "Modo IAB cambiado a Estricto."));
    });
    $("c-iab-sim").addEventListener("click", async function () {
      if (sim && !confirm(
        "A partir de ahora el detector va a BLOQUEAR de verdad en este celular.\n\n" +
        "Antes de seguir, mirá la lista: eso es lo que se va a empezar a bloquear. Si hay alguna " +
        "app que el usuario necesita, va a dejar de funcionar sin ningún mensaje que lo explique.\n\n¿Seguimos?"
      )) return;
      this.disabled = true;
      const r = await LS.sendCommand(deviceId, sim ? "DISABLE_IAB_SIMULATION" : "ENABLE_IAB_SIMULATION", null, null, opc());
      this.disabled = false;
      LS.toast(...LS.resultado(r, sim ? "El detector ahora bloquea en este celular." : "Vuelto a simulación: no bloquea."));
    });
    $("c-iab-clear").addEventListener("click", async function () {
      this.disabled = true;
      const r = await LS.sendCommand(deviceId, "CLEAR_IAB_AUDIT", null, null, opc());
      this.disabled = false;
      LS.toast(...LS.resultado(r, "Lista vaciada."));
    });
    $("c-iab").querySelectorAll("button[data-iab-pkg]").forEach((btn) => {
      btn.addEventListener("click", async function () {
        const targetPkg = this.dataset.iabPkg;
        const targetMode = this.dataset.iabMode;
        this.disabled = true;
        const r = await LS.sendCommand(deviceId, "SET_APP_WEBVIEW_MODE", [targetPkg], { webViewMode: targetMode }, opc());
        this.disabled = false;
        LS.toast(...LS.resultado(r, "Regla WebView actualizada para " + targetPkg + "."));
      });
    });
  }

  /* ═════════════════════════════════════════════════════════════════════════
   * POLÍTICAS
   * ═══════════════════════════════════════════════════════════════════════ */
  function normPol(s) {
    return String(s || "").normalize("NFD").replace(/[\u0300-\u036f]/g, "").toLowerCase();
  }

  function valorActualPolitica(f) {
    if (f === "whitelistEnforce") return campo("whitelistSimulation", true) === false;
    if (f === "iabFinderEnforce") return campo("iabFinderSimulation", true) === false;
    if (f === "iabFinderStrict") return campo("iabFinderMode", "standard") === "strict";
    if (f === "playStoreAppBlocked") {
      const raw = campo(f, undefined);
      if (raw !== undefined) return raw === true;
      const v = S.instaladas && S.instaladas[PKG_PLAY];
      return v ? (v.isSuspended === true || v.isHidden === true) : campo("installAppsBlocked", false) === true;
    }
    if (f === "playStoreAccessibilityBlocked") {
      const raw = campo(f, undefined);
      return raw !== undefined ? raw === true : campo("installAppsBlocked", false) === true;
    }
    const defVal = (f === "googleAccountWebBlocked" || f === "contactPhotoPickerBlocked" ||
      f === "geminiMessagesBlocked" || f === "santanderBlocked" || f === "whitelistSharedCdn" ||
      f === "captivePortalGuard" || f === "captivePortalCoverImages" || f === "mapsImagesBlocked" ||
      f === "hageziDohBypassBlocked" || f === "assistantBlocked" || f === "mercadoLibreClipsBlocked");
    return campo(f, defVal) === true;
  }

  function pintarPoliticas() {
    const allDefs = LS.politicas().policies || [];
    const baFields = window.LSAppBlocks ? window.LSAppBlocks.POLICY_FIELDS : null;
    const defs = baFields ? allDefs.filter((p) => !baFields.has(p.field)) : allDefs;
    const q = normPol(($("c-pol-buscar").value || "").trim());
    const soloOn = $("c-pol-solo-on").checked;

    const valor = (f) => Object.prototype.hasOwnProperty.call(S.pendPol, f)
      ? S.pendPol[f] : valorActualPolitica(f);

    $("cnt-pol").textContent = defs.filter((p) => valor(p.field)).length + "/" + defs.length;
    // Se compara contra lo DIBUJADO: abrir/cerrar los grupos no tiene que perderse
    // en cada latido del celular.
    if (!cambio("pol", [q, soloOn, defs.map((p) => valor(p.field)), S.pendPol])) return;

    let lista = defs;
    if (q) lista = lista.filter((p) => normPol(p.label).includes(q) ||
      normPol(p.field).includes(q) || normPol(p.group).includes(q));
    if (soloOn) lista = lista.filter((p) => valor(p.field));

    const grupos = [];
    for (const p of lista) {
      let g = grupos.find((x) => x.nombre === p.group);
      if (!g) { g = { nombre: p.group, items: [] }; grupos.push(g); }
      g.items.push(p);
    }

    const avisoBa = baFields
      ? '<div class="ls-ba-banner" style="padding:10px 12px; margin-bottom:10px; border-radius:10px; background:rgba(245,196,56,0.09); border:1px solid rgba(245,196,56,0.28);">' +
        '<span class="ls-hint" style="margin:0">🔐 Los controles específicos por app (WhatsApp, Maps, Spotify, Mercado Libre, Santander, SHEIN, AliExpress, Amazon, Airbnb, Booking, Cookidoo, ZonaProp, MyHeritage, InShot, Chrome, Play Store, etc.) ahora están agrupados con sus íconos en <b>Bloqueo de apps</b>.</span>' +
        '<button type="button" class="ls-btn ls-btn-sm" data-ir="bloqapps">Ir a Bloqueo de apps →</button></div>'
      : "";

    if (!grupos.length) {
      $("c-politicas").innerHTML = avisoBa + '<p class="ls-empty">Ninguna política coincide.</p>';
      return;
    }

    const abiertos = new Set(Array.from(document.querySelectorAll("#c-politicas details[open]"))
      .map((d) => d.dataset.grupo));
    $("c-politicas").innerHTML = avisoBa + grupos.map((g) => {
      const encendidas = g.items.filter((p) => valor(p.field)).length;
      return '<details class="ls-polgroup" data-grupo="' + esc(g.nombre) + '" ' +
        (q || soloOn || abiertos.has(g.nombre) ? "open" : "") + ">" +
        "<summary>" + esc(g.nombre) +
        ' <span style="color:var(--text-muted); font-weight:400; font-size:12px">' +
        encendidas + "/" + g.items.length + " encendidas</span></summary>" +
        g.items.map((p) => {
          const pend = Object.prototype.hasOwnProperty.call(S.pendPol, p.field);
          return '<div class="ls-polrow' + (pend ? " pending" : "") + '">' +
            '<label for="pol-' + esc(p.field) + '">' + esc(p.label) +
            (pend ? ' <span class="ls-polmark">· sin aplicar</span>' : "") + "</label>" +
            '<span class="ls-sw"><input type="checkbox" id="pol-' + esc(p.field) + '" ' +
            'data-field="' + esc(p.field) + '" ' + (valor(p.field) ? "checked" : "") +
            "><span></span></span></div>";
        }).join("") + "</details>";
    }).join("");
  }

  $("c-politicas").addEventListener("change", (e) => {
    const inp = e.target.closest("input[data-field]");
    if (!inp) return;
    const f = inp.dataset.field;
    const actual = valorActualPolitica(f);
    if (f === "iabFinderEnforce" && inp.checked && !actual) {
      if (!confirm(
        "A partir de ahora el detector de navegadores embebidos va a BLOQUEAR de verdad en este celular.\n\n" +
        "Antes de seguir, mirá la auditoría más arriba: un falso positivo puede dejar una " +
        "app sin funcionar sin mensaje que lo explique.\n\n¿Seguimos?"
      )) {
        inp.checked = false;
        return;
      }
    }
    if (inp.checked === actual) delete S.pendPol[f];
    else S.pendPol[f] = inp.checked;
    pintarPoliticas();
    pintarBloqApps();
    pintarCarrito();
  });
  $("c-pol-buscar").addEventListener("input", pintarPoliticas);
  $("c-pol-solo-on").addEventListener("change", pintarPoliticas);
  $("c-pol-expandir").addEventListener("click", function () {
    const abrir = this.textContent.startsWith("Abrir");
    document.querySelectorAll("#c-politicas details").forEach((d) => { d.open = abrir; });
    this.textContent = abrir ? "Cerrar todo" : "Abrir todo";
  });

  /* ═════════════════════════════════════════════════════════════════════════
   * BLOQUEO DE APPS (B.171)
   * ═══════════════════════════════════════════════════════════════════════ */
  function pintarBloqApps(forzar) {
    const BA = window.LSAppBlocks;
    const cont = $("c-bloqapps");
    const masterCont = $("c-ba-master");
    if (!BA || !cont || !masterCont) return;

    const q = BA.norm(($("c-ba-buscar") && $("c-ba-buscar").value || "").trim());
    const filtro = S.ui.baFiltro || "todas";
    const valor = (f) => Object.prototype.hasOwnProperty.call(S.pendPol, f)
      ? S.pendPol[f] : valorActualPolitica(f);

    const masterVal = valor("safeShoppingEnabled");
    const masterPend = Object.prototype.hasOwnProperty.call(S.pendPol, "safeShoppingEnabled");
    const modelsReady = campo("safeShoppingModelsReady", false) === true;

    const activeCount = BA.APPS.filter((a) => {
      const polOn = (a.policies || []).some((p) => valor(p.field));
      const inst = BA.findInstalledApp(a, S.instaladas);
      const netOn = !!(a.internetBlock && inst && inst.isInternetBlocked);
      const suspOn = !!(a.cats.includes("bloqueada") && inst && (inst.isSuspended || inst.isHidden));
      return polOn || netOn || suspOn;
    }).length;
    const cntEl = $("cnt-ba");
    if (cntEl) cntEl.textContent = activeCount + "/" + BA.APPS.length;

    const espera = Object.keys(S.ui.esperando).map((k) => [k, S.ui.esperando[k].quiere, S.ui.esperando[k].buzon]);
    const polSig = Array.from(BA.POLICY_FIELDS).map((f) => valor(f));
    const instSig = BA.APPS.map((a) => {
      const inst = BA.findInstalledApp(a, S.instaladas);
      return inst ? [inst.packageName, !!inst.isHidden, !!inst.isSuspended, !!inst.isInternetBlocked] : null;
    });
    if (!forzar && !cambio("bloqapps", [q, filtro, polSig, S.pendPol, modelsReady, instSig, espera, S.tpGlobal.length])) return;

    document.querySelectorAll("#c-ba-filtro button").forEach((b) =>
      b.classList.toggle("on", b.dataset.f === filtro));

    masterCont.innerHTML =
      '<div class="ls-ba-master">' +
        '<div class="ls-ba-master-info">' +
          '<h3 style="margin:0 0 4px">🛡️ Tiendas y Viajes Seguros con IA (WebView confinado)</h3>' +
          '<p class="ls-hint" style="margin:0">Interruptor maestro para las apps seguras con filtro IA local ' +
            '(Mercado Libre, SHEIN, AliExpress, Amazon, Airbnb y Booking). ' +
            (modelsReady
              ? '<span class="ls-ba-badge ok">Modelos IA listos</span>'
              : '<span class="ls-ba-badge warn">Descarga ~7 MB bajo demanda al activar</span>') +
            (masterPend ? ' <span class="ls-polmark">· sin aplicar</span>' : "") +
          "</p>" +
        "</div>" +
        '<span class="ls-sw"><input type="checkbox" id="ba-master-sw" data-field="safeShoppingEnabled"' +
          (masterVal ? " checked" : "") + "><span></span></span>" +
      "</div>";

    const lista = BA.APPS.filter((a) => {
      const inst = BA.findInstalledApp(a, S.instaladas);
      const isAct = (a.policies || []).some((p) => valor(p.field)) ||
        !!(a.internetBlock && inst && inst.isInternetBlocked) ||
        !!(a.cats.includes("bloqueada") && inst && (inst.isSuspended || inst.isHidden));
      if (filtro === "activas" && !isAct) return false;
      if (filtro === "instaladas" && !inst) return false;
      if (filtro === "ia" && !a.cats.includes("ia")) return false;
      if (filtro === "dns" && !a.cats.includes("dns")) return false;
      if (filtro === "offline" && !a.cats.includes("offline")) return false;
      if (q) {
        const hit = BA.norm(a.name).includes(q) || BA.norm(a.pkg).includes(q) || BA.norm(a.desc).includes(q) ||
          (a.altPkgs || []).some((p) => BA.norm(p).includes(q)) ||
          (a.policies || []).some((p) => BA.norm(p.label).includes(q) || BA.norm(p.field).includes(q));
        if (!hit) return false;
      }
      return true;
    });

    if (!lista.length) {
      cont.innerHTML = '<p class="ls-empty" style="grid-column:1/-1">Ninguna app coincide con el filtro.</p>';
      return;
    }

    const btnAcc = (pkg, accId, actual, hacer, deshacer) => {
      const e = esperandoDe(pkg, accId, actual);
      const quiere = e ? e.quiere : !actual;
      const txt = e ? "⏳ " + (e.quiere ? hacer : deshacer) + (e.buzon ? " (buzón)" : "…")
        : (actual ? deshacer : hacer);
      return '<button type="button" class="ls-btn ls-btn-sm' + (actual && !e ? " ls-on" : "") +
        '" data-ba-pkg="' + esc(pkg) + '" data-ba-acc="' + esc(accId) +
        '" data-ba-quiere="' + (quiere ? "1" : "0") + '"' + (e ? " disabled" : "") + ">" + esc(txt) + "</button>";
    };

    cont.innerHTML = lista.map((a) => {
      const inst = BA.findInstalledApp(a, S.instaladas);
      const targetPkg = inst ? inst.packageName : a.pkg;
      const iconUrl = BA.findPlayIconUrl(a, S.tpGlobal);
      const svg = BA.iconSvg(a.icon);
      const iconHtml = iconUrl
        ? '<img class="ba-icon-img" src="' + esc(iconUrl) + '" alt="" loading="lazy" referrerpolicy="no-referrer" /><span class="ba-icon-fb hidden">' + svg + "</span>"
        : svg;

      const isAct = (a.policies || []).some((p) => valor(p.field)) ||
        !!(a.internetBlock && inst && inst.isInternetBlocked);
      const isBlockedCat = a.cats.includes("bloqueada");
      const cls = isBlockedCat ? " blocked" : (isAct ? " active" : "");

      const badges = [];
      if (a.badge) badges.push('<span class="ls-ba-badge ' + esc(a.badgeCls || "") + '">' + esc(a.badge) + "</span>");
      badges.push(inst
        ? '<span class="ls-ba-badge ok">Instalada</span>'
        : '<span class="ls-ba-badge">No instalada</span>');
      if (inst && inst.isSuspended) badges.push('<span class="ls-ba-badge bad">Suspendida</span>');
      if (inst && inst.isHidden) badges.push('<span class="ls-ba-badge bad">Oculta</span>');

      const rows = [];
      (a.policies || []).forEach((p) => {
        const pend = Object.prototype.hasOwnProperty.call(S.pendPol, p.field);
        const checked = valor(p.field);
        const note = p.requiresMaster && !masterVal
          ? '<div class="ls-ba-note">Requiere activar el maestro IA arriba</div>'
          : "";
        rows.push(
          '<div class="ls-ba-row' + (pend ? " pending" : "") + '">' +
            '<label for="ba-pol-' + esc(p.field) + '">' + esc(p.label) +
            (pend ? ' <span class="ls-polmark">· sin aplicar</span>' : "") + note + "</label>" +
            '<span class="ls-sw"><input type="checkbox" id="ba-pol-' + esc(p.field) +
            '" data-field="' + esc(p.field) + '"' + (checked ? " checked" : "") + "><span></span></span>" +
          "</div>"
        );
      });

      if (a.internetBlock) {
        if (inst) {
          rows.push(
            '<div class="ls-ba-row">' +
              '<label>Modo offline (bloquea dominios + datos móviles)</label>' +
              '<div class="ls-ba-actions">' +
                btnAcc(targetPkg, "internet", inst.isInternetBlocked === true, "Cortar internet", "Devolver internet") +
              "</div>" +
            "</div>"
          );
        } else {
          rows.push(
            '<div class="ls-ba-row"><label class="ls-hint" style="margin:0">Modo offline listo: aparece al instalar la app en el equipo.</label></div>'
          );
        }
      }

      if ((a.quickSuspend || a.quickHide) && inst) {
        const btns = [];
        if (a.quickSuspend) btns.push(btnAcc(targetPkg, "suspendida", inst.isSuspended === true, "Suspender nativa", "Reactivar nativa"));
        if (a.quickHide) btns.push(btnAcc(targetPkg, "oculta", inst.isHidden === true, "Ocultar nativa", "Mostrar nativa"));
        rows.push(
          '<div class="ls-ba-row">' +
            '<label>App nativa instalada</label>' +
            '<div class="ls-ba-actions">' + btns.join("") + "</div>" +
          "</div>"
        );
      }

      return '<article class="ls-ba-card' + cls + '" data-ba-id="' + esc(a.id) + '">' +
        '<div class="ls-ba-head">' +
          '<div class="ls-ba-icon">' + iconHtml + "</div>" +
          '<div class="ls-ba-meta">' +
            '<div class="ls-ba-name">' + esc(a.name) + "</div>" +
            '<div class="ls-ba-pkg">' + esc(targetPkg) + "</div>" +
            '<div class="ls-ba-badges">' + badges.join("") + "</div>" +
          "</div>" +
        "</div>" +
        '<p class="ls-ba-desc">' + esc(a.desc) + "</p>" +
        (rows.length ? '<div class="ls-ba-rows">' + rows.join("") + "</div>" : "") +
      "</article>";
    }).join("");

    // Fallback seguro si algún iconUrl remoto falla (no inline onerror por CSP)
    cont.querySelectorAll("img.ba-icon-img").forEach((img) => {
      img.addEventListener("error", () => {
        img.classList.add("hidden");
        const fb = img.nextElementSibling;
        if (fb) fb.classList.remove("hidden");
      }, { once: true });
    });
  }

  function manejarCambioPolBa(e) {
    const inp = e.target.closest("input[data-field]");
    if (!inp) return;
    const f = inp.dataset.field;
    const actual = valorActualPolitica(f);
    if (inp.checked === actual) delete S.pendPol[f];
    else S.pendPol[f] = inp.checked;
    pintarBloqApps(true);
    pintarPoliticas();
    pintarCarrito();
  }

  if ($("c-ba-master")) $("c-ba-master").addEventListener("change", manejarCambioPolBa);
  if ($("c-bloqapps")) {
    $("c-bloqapps").addEventListener("change", manejarCambioPolBa);
    $("c-bloqapps").addEventListener("click", (e) => {
      const btn = e.target.closest("button[data-ba-acc]");
      if (!btn) return;
      const pkg = btn.dataset.baPkg;
      const accId = btn.dataset.baAcc;
      const quiere = btn.dataset.baQuiere === "1";
      const def = ACCIONES_APP.find((d) => d.id === accId);
      if (!def || !pkg) return;
      mandarAccionApp(pkg, def, quiere);
    });
  }
  if ($("c-ba-buscar")) $("c-ba-buscar").addEventListener("input", () => pintarBloqApps());
  if ($("c-ba-filtro")) {
    $("c-ba-filtro").addEventListener("click", (e) => {
      const b = e.target.closest("button[data-f]");
      if (!b) return;
      S.ui.baFiltro = b.dataset.f;
      pintarBloqApps();
    });
  }

  /* ── Los interruptores especiales ─────────────────────────────────────── */
  const ESPECIALES = [
    {
      field: "locksuiteSuspended", label: "Suspender LockSuite",
      on: "SUSPEND_LOCKSUITE", off: "RESUME_LOCKSUITE",
      confirmarAl: "encender",
      texto: "¿Suspender LockSuite en este celular?\n\nSe levantan TODAS las restricciones, " +
        "incluidas las que impiden desinstalar LockSuite y restaurar de fábrica. Mientras dure, " +
        "el equipo queda sin ninguna protección.\n\nAl desactivarla vuelve todo como estaba."
    },
    {
      field: "kioskLockTaskEnabled", label: "Modo kiosco (Lock Task)",
      on: "ENABLE_KIOSK_LOCK_TASK", off: "DISABLE_KIOSK_LOCK_TASK",
      confirmarAl: "encender",
      texto: "¿Anclar este equipo al launcher kosher?\n\nAndroid va a permitir abrir ÚNICAMENTE " +
        "las apps de la lista permitida.\n\n⚠️ Si el marcador telefónico NO está en esa lista, " +
        "en este equipo no se va a poder marcar el código de recuperación *#*#9999#*#*."
    },
    {
      field: "nokiaKeypadMode", label: "Modo teléfono de teclas (Nokia)",
      on: "ENABLE_NOKIA_MODE", off: "DISABLE_NOKIA_MODE"
    },
    {
      field: "nokiaTouchEnabled", label: "Táctil del launcher de teclas",
      on: "ENABLE_NOKIA_TOUCH", off: "DISABLE_NOKIA_TOUCH",
      confirmarAl: "apagar",
      texto: "¿Apagar el táctil del launcher?\n\nLa pantalla de inicio va a responder solo a las " +
        "teclas físicas.\n\n⚠️ Si este celular no tiene cruceta, la pantalla de inicio queda " +
        "manejable solo desde el panel.\n\nSalida de emergencia en el equipo: mantener 3 segundos " +
        "el dedo en la esquina superior derecha."
    }
  ];

  function pintarEspeciales() {
    const vals = ESPECIALES.map((p) => campo(p.field, p.field === "nokiaTouchEnabled"));
    if (!cambio("esp", vals)) return;
    $("c-especiales").innerHTML = ESPECIALES.map((p, i) => {
      const val = vals[i];
      return '<div class="ls-polrow">' +
        '<label for="esp-' + p.field + '">' + esc(p.label) + "</label>" +
        '<span class="ls-sw"><input type="checkbox" id="esp-' + p.field + '" data-esp="' + p.field +
        '" ' + (val ? "checked" : "") + "><span></span></span></div>";
    }).join("");
  }

  $("c-especiales").addEventListener("change", async (e) => {
    const inp = e.target.closest("input[data-esp]");
    if (!inp) return;
    const def = ESPECIALES.find((x) => x.field === inp.dataset.esp);
    const enc = inp.checked;
    const hayQueConfirmar = (def.confirmarAl === "encender" && enc) ||
                            (def.confirmarAl === "apagar" && !enc);
    if (hayQueConfirmar && !confirm(def.texto)) { inp.checked = !enc; return; }
    inp.disabled = true;
    const r = await LS.sendCommand(deviceId, enc ? def.on : def.off, null, null,
      { nombre: nombreDispositivo() });
    inp.disabled = false;
    if (!r.ok) { inp.checked = !enc; LS.toast("No se pudo: " + (r.reason || r.status), "error"); }
    else LS.toast(...LS.resultado(r, def.label + ": listo."));
  });

  /* ═════════════════════════════════════════════════════════════════════════
   * RESUMEN
   * ═══════════════════════════════════════════════════════════════════════ */
  /**
   * «Canal de comandos» del Resumen (26/10/2026, B.95): por dónde le llegan los comandos
   * a este equipo. FCM es lo normal; sin FCM, solo por su buzón (`pendingCommands`), en
   * vivo desde 0.6.67 o cada 15 min antes. Devuelve HTML ya escapado.
   */
  function canalDeComandos() {
    const pend = campo("pendingCommands", null) || {};
    const ahora = Date.now();
    const enCola = Object.keys(pend).filter((k) => {
      const x = pend[k] || {};
      return !(x.expiresAt && x.expiresAt < ahora);
    }).length;
    const cola = enCola ? ' · <span class="ls-chip warn">' + enCola + " en su buzón</span>" : "";
    if (campo("fcmToken", "")) return '<span class="ls-chip ok">FCM</span>' + cola;
    const vivo = campo("mailboxLive", null);
    const ult = campo("mailboxLastCheckAt", 0);
    return '<span class="ls-chip warn">sin FCM</span> · ' +
      (vivo === true ? "buzón en vivo" : vivo === false ? "buzón cada 15 min (sin conexión en vivo)" : "buzón cada 15 min") +
      (ult ? "<br><small>último chequeo " + esc(LS.fecha(ult)) + " — " + esc(String(campo("mailboxLastResult", ""))) + "</small>" : "") +
      cola;
  }

  // 19/11/2026 (B.125, T2.4): «52 h 25 min» / «7 min» para una caída de LockSuite (milisegundos).
  function durCaida(ms) {
    const m = Math.max(0, Math.floor(Number(ms) / 60000));
    return m >= 60 ? Math.floor(m / 60) + " h " + (m % 60) + " min" : m + " min";
  }

  function pintarResumen() {
    const kv = (k, v) => '<div class="ls-kv"><span>' + esc(k) + "</span><span>" + v + "</span></div>";

    const vName = campo("versionName", campo("appVersionName", "—"));
    const vCode = campo("versionCode", campo("appVersionCode", "—"));
    const accActiva = campo("accessibilityRunning", campo("accessibilityActive", null));
    const exitReason = campo("lastExitReason", null);
    const exitTs = campo("lastExitTimestamp", 0);
    const redTransp = campo("networkTransport", null);
    const redValid = campo("networkValidated", null);
    const redCelular = campo("cellularDataConnected", null);
    const redTexto = redTransp
      ? esc(String(redTransp)) +
        (redValid === false ? " (sin validar)" : "") +
        (redCelular === true && redTransp !== "Datos móviles" ? " + datos activos" : "")
      : "";

    $("c-ident").innerHTML =
      kv("Modelo", esc(campo("model", "—"))) +
      kv("Android", esc(String(campo("androidVersion", campo("androidSdkInt", "—"))))) +
      kv("LockSuite", esc(String(vName)) + " (" + esc(String(vCode)) + ")") +
      kv("Última vez", LS.fecha(campo("lastSeen", 0))) +
      (redTexto ? kv("Red", redTexto) : "") +
      kv("Batería", campo("batteryLevel", null) != null ? esc(String(campo("batteryLevel"))) + " %" : "—") +
      (campo("freeSpaceMb", null) != null ? kv("Espacio libre", esc(String(campo("freeSpaceMb"))) + " MB") : "");

    const salud = campo("dnsTunnelHealth", null);
    const chipSalud = salud === "OK" ? '<span class="ls-chip ok">OK</span>'
      : salud ? '<span class="ls-chip bad">' + esc(salud) + "</span>"
      : '<span class="ls-chip">sin datos</span>';
    $("c-salud").innerHTML =
      kv("Túnel DNS", chipSalud) +
      kv("Paquetes filtrados", esc(String(campo("dnsTunnelPacketsIn", "—")))) +
      kv("Auto-reparaciones", esc(String(campo("dnsTunnelHeals", 0)))) +
      kv("Accesibilidad", accActiva === true
        ? '<span class="ls-chip ok">activa</span>'
        : accActiva === false
          ? (campo("accessibilityZombie", false)
              ? '<span class="ls-chip bad" title="Detenida por Android tras reinicio/crash: el switch figura ON pero el sistema no la ejecuta. Desactivar y volver a activar en Ajustes, o reiniciar el celular">detenida por sistema (zombie)</span>'
              : '<span class="ls-chip bad">caída</span>')
          : "—") +
      (campo("a11yHealCount", 0) > 0
        ? kv("Autorreparación a11y", "Se reparó sola " + campo("a11yHealCount") + " veces" +
            (campo("a11yHealLastAt") ? " · última: " + LS.fecha(campo("a11yHealLastAt")) : "") +
            (campo("a11yHealLastResult") ? " (" + esc(String(campo("a11yHealLastResult"))) + ")" : ""))
        : "") +
      kv("Dominios en el filtro", esc(String(campo("whitelistDomainCount", "—")))) +
      kv("Canal de comandos", canalDeComandos()) +
      // 19/11/2026 (B.125, T2.4 y T3.1): última caída larga del proceso y el último «despertar»
      // por FCM que mandó el servidor. Los dos los calcula/escribe el celular o la función
      // `despertarEquiposSilenciosos`; acá solo se muestran.
      (campo("lastOutageMs", 0) > 0
        ? kv("Última caída de LockSuite", '<span class="ls-chip ' + (campo("lastOutageMs") > 600000 ? "bad" : "") + '">' +
            esc(durCaida(campo("lastOutageMs"))) + "</span><br><small>murió " + LS.fecha(campo("lastOutageFrom", 0)) +
            " (" + esc(String(campo("lastOutageReason", "?"))) + ") · volvió " + LS.fecha(campo("lastOutageTo", 0)) + "</small>")
        : "") +
      (campo("wake", null) && campo("wake").lastSentAt && Date.now() - campo("wake").lastSentAt < 24 * 3600000
        ? kv("Despertar por FCM", "se intentó " + LS.fecha(campo("wake").lastSentAt) + " (" + esc(String(campo("wake").count || 1)) + " hoy)")
        : "") +
      (exitReason ? kv("Última salida", esc(String(exitReason)) + (campo("lastExitDetail") ? " · " + esc(String(campo("lastExitDetail"))) : "") + (exitTs ? " · " + LS.fecha(exitTs) : "") + (campo("lastExitTrace") ? '<br><details style="font-size:11px;margin-top:4px;"><summary style="cursor:pointer;color:var(--ls-primary,#3498db)">Ver stack trace del crash</summary><pre style="white-space:pre-wrap;word-break:break-all;max-height:160px;overflow-y:auto;background:rgba(0,0,0,0.15);padding:6px;border-radius:4px;font-family:monospace;">' + esc(String(campo("lastExitTrace"))) + '</pre></details>' : "")) : "");

    const m = MODOS.find((x) => x.id === modoActual());
    const perfil = campo("masterProfileId", null);
    $("c-config").innerHTML =
      kv("Modo del filtro", '<span class="ls-chip">' + esc(m.titulo) + "</span>") +
      kv("Perfil aplicado", perfil ? esc(perfil) + "<br><small>" + LS.fecha(campo("masterProfileAt", 0)) + "</small>" : "ninguno") +
      kv("Apps con decisión propia", String(Object.keys(S.appPolicy).length)) +
      kv("Reglas DNS propias", String(Object.keys(campo("dnsRules", {}) || {}).length)) +
      kv("Dominios afuera (auditoría)", esc(String(campo("whitelistAuditCount", 0))));

    // Avisos: solo lo que está mal AHORA. Un panel que grita siempre no se mira.
    const avisos = [];
    if (campo("locksuiteSuspended", false)) {
      avisos.push(["bad", "LockSuite está SUSPENDIDO en este equipo: no hay ninguna protección activa."]);
    }
    if (accActiva === false) {
      if (campo("accessibilityZombie", false)) {
        avisos.push(["bad", "El servicio de Accesibilidad fue detenido por Android tras un reinicio/crash (estado zombi). " +
          (Number(campo("androidSdkInt", 99)) <= 28
            ? "En Android 7 a 9 se arregla reiniciando el celular: la pantalla roja trae el botón."
            : "LockSuite lo está reparando solo; si en 10 min sigue, apagar y prender en Ajustes, o reiniciar el celular.")]);
      } else {
        avisos.push(["bad", "El servicio de Accesibilidad está caído: el filtro visual (Capa 3) no está funcionando."]);
      }
    }
    if (salud && salud !== "OK" && salud !== "SIN_DATOS") {
      avisos.push(["warn", "El túnel DNS reporta «" + salud + "»: el filtro de dominios puede no estar filtrando."]);
    }
    if (campo("commandSecretMismatch", false)) {
      avisos.push(["bad", "El canal de comandos está desincronizado: los comandos del panel no llegan. Usá «Re-vincular» en Acciones."]);
    }
    // 26/10/2026 (B.95): un equipo sin FCM solo recibe por su buzón. Si además no lo
    // escucha en vivo, cada cambio tarda hasta 15 min y parece que "el panel no manda".
    if (!campo("fcmToken", "") && campo("mailboxLive", null) !== true) {
      avisos.push(["warn", "Este celular no tiene FCM" +
        (campo("fcmTokenError", "") ? " (" + campo("fcmTokenError", "") + ")" : "") +
        " y no está escuchando su buzón en vivo: los comandos le llegan cada 15 min. " +
        "Actualizalo a LockSuite 0.6.67+ para que le lleguen en segundos."]);
    }
    if (campo("policyDriftCount", 0) > 0) {
      avisos.push(["warn", campo("policyDriftCount") + " políticas figuran encendidas pero el sistema no las tiene puestas."]);
    }
    if (modoActual() === "simulacion") {
      avisos.push(["warn", "La lista blanca está en simulación: registra, pero no bloquea nada todavía."]);
    }
    // 19/11/2026 (B.125, T2.4): una caída larga reciente. Durante ese lapso no hubo filtro DNS
    // ni accesibilidad (las políticas de Device Owner siguen, viven en el sistema).
    if (campo("lastOutageMs", 0) > 600000 && Date.now() - campo("lastOutageTo", 0) < 7 * 24 * 3600000) {
      avisos.push(["warn", "LockSuite estuvo caído " + durCaida(campo("lastOutageMs")) + " (murió " +
        LS.fecha(campo("lastOutageFrom", 0)) + " por " + campo("lastOutageReason", "?") +
        "). Mientras tanto no hubo filtro DNS ni accesibilidad."]);
    }
    if (exitReason === "ANR" || exitReason === "CRASH" || exitReason === "CRASH_NATIVE") {
      const det = campo("lastExitDetail", "");
      avisos.push(["warn", "Último cierre anormal del proceso: " + exitReason +
        (exitTs ? " (" + LS.fecha(exitTs) + ")" : "") + (det ? " — " + det : "")]);
    }
    const alta = campo("enrollmentPending", false) === true;
    const tempInstActiva = campo("tempInstallActive", false) === true;
    const tempInstHasta = campo("tempInstallDeadline", 0);
    const tempInstRem = campo("tempInstallRemainingMs", tempInstHasta ? Math.max(0, tempInstHasta - Date.now()) : 0);
    const tempInstVisible = tempInstActiva && (!tempInstHasta || tempInstHasta > Date.now());
    $("c-alertas").innerHTML = avisos.map(([cls, txt]) =>
      '<div class="ls-card ls-alert ' + cls + '">' + esc(txt) + "</div>").join("") +
      (tempInstVisible
        ? '<div class="ls-card ls-alert warn">⏱️ <b>Instalación temporal activa</b>: Google Play y la instalación de apps están habilitadas' +
          (tempInstRem > 0 ? " por <b>" + esc(hace(tempInstRem)) + "</b>" : "") +
          (tempInstHasta ? " (vence " + esc(LS.fecha(tempInstHasta)) + ")" : "") +
          '. <button class="ls-btn ls-btn-sm" id="c-temp-inst-alerta-stop" style="margin-left:8px">🔒 Bloquear ahora</button></div>'
        : "") +
      // B.98: "Terminar un alta" estaba solo en la pestaña de QR del panel.
      (alta
        ? '<div class="ls-card ls-alert warn">Este equipo tiene un <b>alta a medio terminar</b>: falta ' +
          'bloquear el cambio de cuentas y de idioma. Hacelo cuando la cuenta de Google y el idioma ya ' +
          'estén como tienen que quedar. <button class="ls-btn ls-btn-sm" id="c-alta-btn" style="margin-left:8px">✔ Terminar alta</button></div>'
        : "");
    if (tempInstVisible) {
      $("c-temp-inst-alerta-stop").addEventListener("click", async function () {
        this.disabled = true;
        const r = await LS.sendCommand(deviceId, "STOP_TEMP_INSTALL_WINDOW", null, null, opc());
        this.disabled = false;
        LS.toast(...LS.resultado(r, "Instalación temporal cerrada. Restricciones restauradas."));
      });
    }
    if (alta) {
      $("c-alta-btn").addEventListener("click", async function () {
        if (!confirm("¿Terminar el alta de " + nombreDispositivo() + "?\n\nSe bloquea el cambio de cuentas y de idioma.")) return;
        this.disabled = true;
        const r = await LS.sendCommand(deviceId, "FINISH_ENROLLMENT", null, null, opc());
        this.disabled = false;
        LS.toast(...LS.resultado(r, "Alta terminada."));
      });
    }

    pintarRapidas();
    pintarLayer3();

    if (document.activeElement !== $("c-nombre-input")) {
      $("c-nombre-input").value = campo("deviceName", "") || "";
    }

    // Cabecera
    $("c-nombre").textContent = nombreDispositivo();
    $("c-id").textContent = deviceId;
    const con = LS.estadoConexion(campo("lastSeen", 0));
    $("c-conexion").innerHTML = '<span class="ls-dot ' + con.cls + '"></span>' + esc(con.txt);
    const bat = campo("batteryLevel", null);
    $("c-bateria").textContent = "🔋 " + (bat != null ? bat + " %" : "—");
    $("c-version").textContent = vName;
    document.title = nombreDispositivo() + " — LockSuite";
  }

  /** Los atajos del Resumen: lo que más se usa, a un toque. */
  function pintarRapidas() {
    if (!cambio("rapidas", [1])) return;
    $("c-rapidas").innerHTML =
      '<button class="ls-btn" id="c-q-lock">🔒 Bloquear la pantalla ahora</button>' +
      '<button class="ls-btn" data-ir="celapps">📱 Apps del celular</button>' +
      '<button class="ls-btn" data-ir="actualizaciones">⬆️ Actualizar una app</button>' +
      '<button class="ls-btn" data-ir="diag">🩺 Diagnóstico</button>';
    $("c-q-lock").addEventListener("click", async function () {
      this.disabled = true;
      const r = await LS.sendCommand(deviceId, "LOCK_DEVICE", null, null, opc());
      this.disabled = false;
      LS.toast(...LS.resultado(r, "Pantalla bloqueada."));
    });
  }

  /* Registro de rebotes de la Capa 3 (mdm/Layer3Audit.kt).
   *
   * El formato es texto plano a propósito, una línea por entrada y siete campos
   * separados por "|": ts|origen|paquete|detalle|motivo|bloqueado|veces. Se eligió así
   * para que también se pueda leer de un vistazo por ADB; acá solo se parsea.
   *
   * Una línea con menos de 7 campos se ignora en vez de romper la tarjeta: el celular
   * puede estar corriendo una versión más vieja o más nueva que el panel. */
  const ORIGEN_LEGIBLE = {
    "selector-de-foto": "Selector de foto",
    "mp-ofertas": "Ofertas de Mercado Pago",
    "webview": "Navegador interno",
    "whatsapp": "WhatsApp",
    "cuenta-google": "Cuenta de Google",
    "menu-accesibilidad": "Menú de Accesibilidad",
    "legales": "Pantallas legales",
    "portal-cautivo": "Portal cautivo",
    "play-store": "Play Store",
    "anti-evasion": "Anti-evasión en Ajustes"
  };

  function pintarLayer3() {
    const cont = $("c-layer3");
    if (!cont) return;
    const crudo = campo("layer3Audit", "") || "";
    if (!cambio("layer3", crudo)) return;
    const filas = [];
    crudo.split("\n").forEach(function (linea) {
      if (!linea) return;
      const c = linea.split("|");
      if (c.length < 7) return;
      filas.push({
        ts: parseInt(c[0], 10) || 0,
        origen: c[1], paquete: c[2], detalle: c[3], motivo: c[4],
        bloqueado: c[5] === "1", veces: parseInt(c[6], 10) || 1
      });
    });

    if (!filas.length) {
      cont.innerHTML = '<p class="ls-hint" style="margin:0">Todavía no cerró nada. ' +
        'Si una app se cierra sola, abrila una vez y volvé acá.</p>';
      return;
    }

    cont.innerHTML = filas.map(function (f) {
      const chip = f.bloqueado
        ? '<span class="ls-chip bad">rebotó</span>'
        : '<span class="ls-chip">solo anotado</span>';
      const veces = f.veces > 1 ? ' <small>×' + f.veces + "</small>" : "";
      const nombre = ORIGEN_LEGIBLE[f.origen] || f.origen;
      return '<div style="padding:8px 0; border-bottom:1px solid var(--navy-border)">' +
        "<div>" + chip + " <strong>" + esc(nombre) + "</strong>" + veces +
        ' <small style="opacity:.7">' + LS.fecha(f.ts) + "</small></div>" +
        '<div style="font-size:12px; opacity:.85">' + esc(f.paquete) +
        (f.detalle ? " · " + esc(f.detalle) : "") + "</div>" +
        '<div style="font-size:12px; opacity:.7">' + esc(f.motivo) + "</div>" +
        "</div>";
    }).join("");
  }

  $("c-nombre-btn").addEventListener("click", async function () {
    const v = $("c-nombre-input").value.trim();
    if (!v) return;
    this.disabled = true;
    try {
      await LS.db.ref("devices/" + deviceId + "/deviceName").set(v);
      await LS.db.ref("devices/" + deviceId + "/info/deviceName").set(v);
      LS.toast("Nombre guardado.", "ok");
    } catch (e) { LS.toast("No se pudo guardar: " + e.message, "error"); }
    this.disabled = false;
  });

  /* ═════════════════════════════════════════════════════════════════════════
   * CONFIGURACIÓN RÁPIDA
   * ═══════════════════════════════════════════════════════════════════════ */
  const NIVELES = [
    { id: "kosher_estricto", nombre: "Nivel 1 — Kosher estricto",
      desc: "Mismas protecciones unificadas con bloqueo WebView/IAB en modo ESTÁNDAR endurecido (Custom Tabs, barras y escapes bloqueados sin romper bancos ni correo) y la Tienda Play en modo Kosher (nivel 1).",
      aviso: "Activa la suspensión de apps si la Accesibilidad se apaga y la espera de Accesibilidad en el arranque protegido: dejá el servicio de Accesibilidad activo." },
    { id: "trabajo", nombre: "Nivel 2 — Trabajo",
      desc: "Mismas protecciones unificadas con bloqueo WebView/IAB en modo ESTÁNDAR y la Tienda Play en modo Trabajo (niveles 1 y 2).",
      aviso: "Activa la suspensión de apps si la Accesibilidad se apaga y la espera de Accesibilidad en el arranque protegido: dejá el servicio de Accesibilidad activo." },
    { id: "base_minima", nombre: "Nivel 3 — Base mínima",
      desc: "Solo el piso anti-manipulación (no se puede formatear, modo seguro ni desinstalar LockSuite). Ningún filtro de contenido.",
      aviso: "Apaga los filtros de contenido. Usalo solo para diagnosticar, no para entregar un equipo." },
    { id: "gracia", nombre: "Nivel 4 — Período de gracia",
      desc: "Mismas protecciones unificadas con WebView/IAB en modo ESTÁNDAR y Tienda Play abierta completa por el plazo elegido. Al vencer se cierra aplicando el Nivel 1 (Tienda Kosher + WebView Estándar endurecido).",
      aviso: "Mientras dure, la Tienda Play queda abierta completa y al vencer pasa a modo Kosher. El plazo lo aguantan dos relojes, así que atrasar la hora no lo estira." },
    // 29/10/2026 (B.101). Los números 5 y 6 NO siguen el orden: se agregaron después y los viejos no se renumeran.
    { id: "solo_llamadas", nombre: "Nivel 5 — Solo llamadas",
      desc: "Mismas protecciones unificadas con bloqueo WebView/IAB en modo ESTRICTO y la Tienda Play CERRADA.",
      aviso: "Activa la suspensión de apps si la Accesibilidad se apaga y la espera de Accesibilidad en el arranque protegido: dejá el servicio de Accesibilidad activo." },
    { id: "lite", nombre: "Nivel 6 — Lite",
      desc: "Mismas protecciones unificadas con WebView/IAB en modo ESTÁNDAR y la Tienda Play abierta COMPLETA (niveles 1, 2 y 3).",
      aviso: "Activa la suspensión de apps si la Accesibilidad se apaga y la espera de Accesibilidad en el arranque protegido: dejá el servicio de Accesibilidad activo." }
  ];

  function pintarPerfiles() {
    if (!cambio("perfiles", nombreDispositivo())) return;
    $("c-perfiles").innerHTML = NIVELES.map((n) =>
      '<div class="ls-card">' +
        "<h3>" + esc(n.nombre) + "</h3>" +
        '<p class="ls-hint">' + esc(n.desc) + (n.aviso ? "<br><b>" + esc(n.aviso) + "</b>" : "") + "</p>" +
        (n.id === "gracia"
          ? '<div class="ls-row">' +
            '<label style="font-size:12.5px; color:var(--text-gray)">Plazo:</label>' +
            '<select class="ls-select" id="gracia-horas">' +
              '<option value="2">2 horas (para probar)</option>' +
              '<option value="24">1 día</option>' +
              '<option value="48" selected>2 días</option>' +
              '<option value="168">1 semana</option></select>' +
            '<button class="ls-btn ls-btn-primary" data-nivel="gracia">Aplicar a ' + esc(nombreDispositivo()) + "</button></div>"
          : '<button class="ls-btn ls-btn-primary" data-nivel="' + n.id + '">Aplicar a ' +
            esc(nombreDispositivo()) + "</button>") +
      "</div>").join("");
  }

  $("c-perfiles").addEventListener("click", async (e) => {
    const b = e.target.closest("[data-nivel]");
    if (!b) return;
    const n = NIVELES.find((x) => x.id === b.dataset.nivel);
    if (!n) return;
    const extra = { level: n.id };
    if (n.id === "gracia") {
      const h = parseInt($("gracia-horas").value, 10) || 48;
      extra.graceMs = String(h * 3600000);
      extra.graceTarget = "kosher_estricto";
    }
    if (!confirm("¿Aplicar «" + n.nombre + "» a " + nombreDispositivo() + "?\n\n" +
      n.desc + (n.aviso ? "\n\n" + n.aviso : ""))) return;
    b.disabled = true;
    const r = await LS.sendCommand(deviceId, "APPLY_MASTER_PROFILE", null, extra,
      { nombre: nombreDispositivo(), timeoutMs: 20000 });
    b.disabled = false;
    LS.toast(...LS.resultado(r, "Perfil aplicado."));
  });

  function pintarGracia() {
    const activa = campo("graceActive", false);
    const hasta = campo("graceDeadline", campo("graceEndsAt", 0));
    const rem = campo("graceRemainingMs", hasta ? Math.max(0, hasta - Date.now()) : 0);
    if (!activa && (!hasta || hasta < Date.now())) { $("c-gracia").innerHTML = ""; return; }
    const faltan = Math.max(0, rem || (hasta - Date.now()));
    const h = Math.floor(faltan / 3600000);
    const m = Math.floor((faltan % 3600000) / 60000);
    $("c-gracia").innerHTML =
      '<div class="ls-card" style="border-left:4px solid var(--accent)">' +
      "<h3>⏳ Período de gracia activo</h3>" +
      '<p class="ls-hint">Faltan <b>' + h + " h " + m + " min</b>" +
      (hasta ? " (vence " + LS.fecha(hasta) + ")" : "") + ". " +
      "Mientras dura, la Tienda Play está abierta completa; al vencer se aplica el perfil de cierre (por omisión el Nivel 1) y la Tienda Play queda en modo Kosher.</p>" +
      '<button class="ls-btn" id="c-gracia-cancelar">Cancelar el vencimiento</button></div>';
    $("c-gracia-cancelar").addEventListener("click", async function () {
      if (!confirm("¿Cancelar el vencimiento?\n\nEl equipo se queda como está ahora, sin cerrar.")) return;
      this.disabled = true;
      const r = await LS.sendCommand(deviceId, "CANCEL_GRACE_PERIOD", null, null,
        { nombre: nombreDispositivo() });
      this.disabled = false;
      LS.toast(...LS.resultado(r, "Vencimiento cancelado."));
    });
  }

  function pintarTempInstall() {
    const cont = $("c-pol-temp-install");
    if (!cont) return;
    const activa = campo("tempInstallActive", false) === true;
    const hasta = campo("tempInstallDeadline", 0);
    const remRaw = campo("tempInstallRemainingMs", null);
    const faltan = activa
      ? Math.max(0, hasta ? Math.min(hasta - Date.now(), remRaw != null ? Number(remRaw) : Infinity) : Number(remRaw) || 0)
      : 0;
    const ultimoCierre = campo("tempInstallLastCloseReason", "");
    if (!cambio("tempInstall", [activa, hasta, Math.floor(faltan / 15000), ultimoCierre])) return;

    const amtPrev = $("c-ti-amt") ? $("c-ti-amt").value : "30";
    const unitPrev = $("c-ti-unit") ? $("c-ti-unit").value : "60000";

    cont.innerHTML =
      "<h3>" + (activa ? "⏱️ Instalación temporal ACTIVA" : "⏱️ Permitir instalar apps (temporal)") + "</h3>" +
      '<p class="ls-hint">Desbloquea Google Play Store y desactiva las restricciones de instalación durante el tiempo que elijas. Al vencer ese tiempo, todo vuelve automáticamente a su configuración anterior.</p>' +
      (activa && faltan > 0
        ? '<div class="ls-card ls-alert warn" style="margin:0 0 12px; display:flex; align-items:center; justify-content:space-between; gap:10px; flex-wrap:wrap">' +
          '<span>Faltan <b>' + esc(hace(faltan)) + "</b>" +
          (hasta ? " · vence " + esc(LS.fecha(hasta)) : "") + "</span>" +
          '<button class="ls-btn ls-btn-danger ls-btn-sm" id="c-ti-stop">🔒 Bloquear ahora</button></div>'
        : (ultimoCierre ? '<p class="ls-hint" style="margin:-4px 0 10px">Último cierre: ' + esc(String(ultimoCierre)) + "</p>" : "")) +
      '<div class="ls-row" style="gap:6px; margin-bottom:10px; flex-wrap:wrap">' +
      '<button type="button" class="ls-btn ls-btn-sm" data-ti-amt="15" data-ti-unit="60000">15 min</button>' +
      '<button type="button" class="ls-btn ls-btn-sm" data-ti-amt="30" data-ti-unit="60000">30 min</button>' +
      '<button type="button" class="ls-btn ls-btn-sm" data-ti-amt="1" data-ti-unit="3600000">1 h</button>' +
      '<button type="button" class="ls-btn ls-btn-sm" data-ti-amt="2" data-ti-unit="3600000">2 h</button>' +
      '<button type="button" class="ls-btn ls-btn-sm" data-ti-amt="24" data-ti-unit="3600000">24 h</button>' +
      "</div>" +
      '<div class="ls-row">' +
      '<input class="ls-input" id="c-ti-amt" type="number" min="1" max="43200" value="' + esc(amtPrev) + '" style="width:96px" />' +
      '<select class="ls-select" id="c-ti-unit">' +
      '<option value="60000"' + (unitPrev === "60000" ? " selected" : "") + ">Minutos</option>" +
      '<option value="3600000"' + (unitPrev === "3600000" ? " selected" : "") + ">Horas</option>" +
      '<option value="86400000"' + (unitPrev === "86400000" ? " selected" : "") + ">Días</option>" +
      "</select>" +
      '<button type="button" class="ls-btn ls-btn-primary" id="c-ti-start">' +
      (activa ? "🔄 Reiniciar tiempo" : "🔓 Permitir instalación temporal") + "</button>" +
      "</div>";
  }

  $("c-pol-temp-install").addEventListener("click", async (e) => {
    const preset = e.target.closest("[data-ti-amt]");
    if (preset) {
      if ($("c-ti-amt")) $("c-ti-amt").value = preset.dataset.tiAmt;
      if ($("c-ti-unit")) $("c-ti-unit").value = preset.dataset.tiUnit;
      return;
    }
    if (e.target.id === "c-ti-stop") {
      e.target.disabled = true;
      const r = await LS.sendCommand(deviceId, "STOP_TEMP_INSTALL_WINDOW", null, null, opc());
      e.target.disabled = false;
      LS.toast(...LS.resultado(r, "Instalación temporal cerrada. Restricciones restauradas."));
      return;
    }
    if (e.target.id === "c-ti-start") {
      const amt = Number(($("c-ti-amt") || {}).value);
      const unit = Number(($("c-ti-unit") || {}).value);
      const durationMs = Math.round(amt * unit);
      if (!Number.isFinite(durationMs) || durationMs < 60000 || durationMs > 30 * 24 * 3600000) {
        LS.toast("Elegí una duración entre 1 minuto y 30 días.", "error");
        return;
      }
      if (!confirm("¿Desbloquear Google Play Store y permitir instalar apps durante " + hace(durationMs) + "?\n\nAl vencer ese tiempo todo vuelve solo a su bloqueo anterior.")) {
        return;
      }
      e.target.disabled = true;
      const r = await LS.sendCommand(deviceId, "START_TEMP_INSTALL_WINDOW", null, { durationMs: durationMs }, opc());
      e.target.disabled = false;
      LS.toast(...LS.resultado(r, "Instalación temporal habilitada por " + hace(durationMs) + "."));
    }
  });

  function pintarPresets() {
    const keys = Object.keys(S.presets);
    if (!keys.length) {
      $("c-presets").innerHTML = '<p class="ls-empty">No hay perfiles guardados. Se crean desde la pestaña Perfiles del panel.</p>';
      return;
    }
    $("c-presets").innerHTML = keys.map((k) => {
      const p = S.presets[k] || {};
      const nombre = p.presetName || p.name || k;
      return '<div class="ls-polrow"><label>' + esc(nombre) +
        '<br><small style="color:var(--text-muted)">' + LS.fecha(p.createdAt || 0) + "</small></label>" +
        '<button class="ls-btn ls-btn-sm" data-preset="' + esc(k) + '">Aplicar</button></div>';
    }).join("");
  }

  $("c-presets").addEventListener("click", async (e) => {
    const b = e.target.closest("[data-preset]");
    if (!b) return;
    const presetId = b.dataset.preset;
    const p = S.presets[presetId] || {};
    const nombre = p.presetName || p.name || presetId;
    if (!confirm("¿Aplicar el perfil «" + nombre + "» a " + nombreDispositivo() + "?")) return;
    b.disabled = true;
    try {
      const cloudId = /^[A-Za-z0-9_-]{1,128}$/.test(presetId) ? presetId : "p" + Date.now().toString(36);
      await LS.db.ref("globalSettings/profiles/" + cloudId).set({
        name: nombre,
        createdAt: Date.now(),
        json: JSON.stringify(p)
      });
      const r = await LS.sendCommand(deviceId, "APPLY_PROFILE", null, { profileId: cloudId },
        { nombre: nombreDispositivo(), timeoutMs: 20000 });
      LS.toast(...LS.resultado(r, "Perfil aplicado."));
    } catch (err) {
      LS.toast("No se pudo publicar el perfil: " + err.message, "error");
    }
    b.disabled = false;
  });

  /* ═════════════════════════════════════════════════════════════════════════
   * APPS DEL CELULAR (B.98) — lo que estaba solo en la vista rápida
   *
   * Los datos son los que el equipo reporta en `devices/<id>/apps` (uno por app
   * instalada: oculta, suspendida, web, internet, modo de imágenes, tipo, crítica y,
   * desde B.97, la versión). Cada control es UN comando inmediato, igual que en la
   * vista rápida: se usan de a uno.
   * ═══════════════════════════════════════════════════════════════════════ */
  const ACCIONES_APP = [
    { id: "oculta", campo: "isHidden", on: "HIDE_APP", off: "UNHIDE_APP",
      hacer: "Ocultar", deshacer: "Mostrar", chip: "oculta", cls: "bad",
      ayuda: "Desaparece del celular (ícono, ajustes, todo) hasta que se la vuelva a mostrar." },
    { id: "suspendida", campo: "isSuspended", on: "SUSPEND_APP", off: "UNSUSPEND_APP",
      hacer: "Suspender", deshacer: "Reanudar", chip: "suspendida", cls: "bad",
      ayuda: "Queda en gris: se ve pero no abre." },
    { id: "web", campo: "isWebViewBlocked", on: "BLOCK_WEBVIEW", off: "UNBLOCK_WEBVIEW",
      hacer: "Bloquear su navegador interno", deshacer: "Permitir su navegador interno", chip: "sin web", cls: "warn",
      ayuda: "Corta las páginas web que la app abre adentro suyo (enlaces, publicidad)." },
    { id: "internet", campo: "isInternetBlocked", on: "BLOCK_APP_INTERNET", off: "UNBLOCK_APP_INTERNET",
      hacer: "Cortarle internet", deshacer: "Devolverle internet", chip: "sin internet", cls: "warn",
      ayuda: "Bloquea los dominios de esta app en el filtro DNS (y datos móviles en Android 9+). Solo disponible para Pulsar, Subway Surfers e InShot." }
  ];

  function accionAplicaA(def, pkg) {
    return !!def && (def.id !== "internet" || LS.supportsAppInternetBlock(pkg));
  }

  function leerInstaladas() {
    const legacyApps = S.device.apps && Object.keys(S.device.apps).length ? S.device.apps : null;
    const legacyInfoApps = S.device.info && S.device.info.apps && Object.keys(S.device.info.apps).length ? S.device.info.apps : null;
    const inv = legacyApps || legacyInfoApps || S.deviceApps ||
      S.device.installedApps || (S.device.info && S.device.info.installedApps) || [];
    const mapa = {};
    if (Array.isArray(inv)) {
      inv.forEach((x) => {
        if (typeof x === "string") mapa[x] = { packageName: x, label: x };
        else if (x && x.packageName) mapa[x.packageName] = x;
      });
    } else {
      Object.keys(inv).forEach((k) => {
        const x = inv[k] || {};
        const pkg = x.packageName || LS.keyPkg(k);
        mapa[pkg] = Object.assign({ packageName: pkg }, x);
      });
    }
    S.instaladas = mapa;
    S.installed = Object.keys(mapa);
  }

  /** "⏳" de un control por app: hasta que el celular reporta lo pedido, o vence. */
  function esperandoDe(pkg, id, actual) {
    const k = pkg + "|" + id;
    const e = S.ui.esperando[k];
    if (!e) return null;
    if (Date.now() > e.hasta || (e.quiere !== undefined && actual === e.quiere)) {
      delete S.ui.esperando[k];
      return null;
    }
    return e;
  }

  async function mandarAccionApp(pkg, def, encender) {
    const k = pkg + "|" + def.id;
    S.ui.esperando[k] = { quiere: encender, hasta: Date.now() + 30000, buzon: false };
    pintarInstaladas(true);
    pintarBloqApps(true);
    pintarPlayStore(true);
    const r = await LS.sendCommand(deviceId, encender ? def.on : def.off, [pkg], null, opc());
    if (r.ok && r.pendiente) {
      // En el buzón: se aplica solo. Se sigue mostrando ⏳ (hasta 15 min), no se deshace.
      S.ui.esperando[k] = { quiere: encender, hasta: Date.now() + 15 * 60000, buzon: true };
    } else if (!r.ok) {
      delete S.ui.esperando[k];
    }
    LS.toast(...LS.resultado(r, (encender ? def.hacer : def.deshacer) + ": listo."));
    pintarInstaladas(true);
    pintarBloqApps(true);
    pintarPlayStore(true);
  }

  function chipsDeApp(a) {
    const chips = [];
    if (a.isCritical) chips.push('<span class="ls-chip">crítica</span>');
    ACCIONES_APP.forEach((d) => {
      if (accionAplicaA(d, a.packageName) && a[d.campo] === true) {
        chips.push('<span class="ls-chip ' + d.cls + '">' + d.chip + "</span>");
      }
    });
    const st = estadoDe(a.packageName);
    if (st === "block") chips.push('<span class="ls-chip bad">prohibida en el filtro</span>');
    else if (st === "allow") chips.push('<span class="ls-chip ok">permitida en el filtro</span>');
    const wvMode = a.webViewMode || "inherit";
    if (wvMode === "allow") chips.push('<span class="ls-chip ok">IAB: permitir</span>');
    else if (wvMode === "standard") chips.push('<span class="ls-chip warn">IAB: estándar</span>');
    else if (wvMode === "strict") chips.push('<span class="ls-chip bad">IAB: estricto</span>');
    return chips;
  }

  function versionDe(a) {
    if (!a) return "";
    if (a.versionName) return a.versionName + (a.versionCode != null ? " (" + a.versionCode + ")" : "");
    return a.versionCode != null ? String(a.versionCode) : "";
  }

  function pintarInstaladas(forzar) {
    const cont = $("c-inst");
    const q = ($("c-inst-buscar").value || "").trim().toLowerCase();
    const filtro = S.ui.instFiltro;
    const espera = Object.keys(S.ui.esperando).map((k) => [k, S.ui.esperando[k].quiere, S.ui.esperando[k].buzon]);
    if (!cambio("inst", [q, filtro, S.instaladas, espera, Array.from(S.ui.instAbiertos),
      S.appPolicy, campo("whitelistEnabled", false), S.ui.rutaUpd]) && !forzar) return;

    document.querySelectorAll("#c-inst-filtro button").forEach((b) =>
      b.classList.toggle("on", b.dataset.f === filtro));

    let apps = Object.values(S.instaladas).filter((a) => a.packageName !== PKG_PLAY);
    $("cnt-cel").textContent = apps.filter((a) => a.appType === "Usuario").length || apps.length || "";
    if (q) {
      apps = apps.filter((a) => (a.label || "").toLowerCase().includes(q) ||
        (a.packageName || "").toLowerCase().includes(q));
    }
    if (filtro === "usuario") apps = apps.filter((a) => a.appType === "Usuario" || !a.appType);
    else if (filtro === "preinstaladas") apps = apps.filter((a) => a.appType === "Preinstalada");
    else if (filtro === "sistema") apps = apps.filter((a) => a.appType === "Sistema");
    else if (filtro === "restringidas") {
      apps = apps.filter((a) => a.isHidden || a.isSuspended || a.isWebViewBlocked ||
        a.webViewMode === "standard" || a.webViewMode === "strict" ||
        (a.isInternetBlocked && LS.supportsAppInternetBlock(a.packageName)));
    }
    apps.sort((a, b) => (a.label || a.packageName).localeCompare(b.label || b.packageName, "es"));

    if (!Object.keys(S.instaladas).length) {
      cont.innerHTML = '<p class="ls-empty">El celular todavía no reportó sus apps.</p>';
      return;
    }
    if (!apps.length) {
      cont.innerHTML = '<p class="ls-empty">No hay apps que coincidan' +
        (filtro !== "todas" ? ' con este filtro. <a href="#" data-instf="todas">Ver todas</a>' : ".") + "</p>";
      return;
    }

    cont.innerHTML = apps.map((a) => {
      const pkg = a.packageName;
      const abierta = S.ui.instAbiertos.has(pkg);
      const chips = chipsDeApp(a);
      const ver = versionDe(a);
      const inicial = String(a.label || pkg).trim().charAt(0).toUpperCase() || "?";
      const botonRapido = (def) => {
        const actual = a[def.campo] === true;
        const e = esperandoDe(pkg, def.id, actual);
        const quiere = e ? e.quiere : !actual;
        const txt = e ? "⏳ " + (e.quiere ? def.hacer : def.deshacer) + (e.buzon ? " (en el buzón)" : "…")
          : (actual ? def.deshacer : def.hacer);
        return '<button class="ls-btn ls-btn-sm' + (actual && !e ? " ls-on" : "") + '" data-acc="' + def.id +
          '" data-quiere="' + (quiere ? "1" : "0") + '"' + (e ? " disabled" : "") + ">" + esc(txt) + "</button>";
      };
      return '<div class="ls-irow' + (a.isHidden || a.isSuspended ? " restr" : "") + '" data-pkg="' + esc(pkg) + '">' +
        '<div class="ls-ihead">' +
          '<span class="ls-avatar">' + esc(inicial) + "</span>" +
          '<div class="ls-appgrow">' +
            '<div class="ls-appname">' + esc(a.label || pkg) + "</div>" +
            '<div class="ls-apppkg">' + esc(pkg) + (ver ? " · v" + esc(ver) : "") + "</div>" +
            (chips.length ? '<div class="ls-chiprow">' + chips.join("") + "</div>" : "") +
          "</div>" +
          (a.isCritical
            ? '<span class="ls-hint" style="margin:0">Crítica para el sistema: no se toca.</span>'
            : botonRapido(ACCIONES_APP[0]) + botonRapido(ACCIONES_APP[1])) +
          '<button class="ls-btn ls-btn-sm" data-mas="1">' + (abierta ? "Menos ▴" : "Más ▾") + "</button>" +
        "</div>" +
        (abierta
          ? '<div class="ls-ibody">' +
            (a.isCritical ? "" :
              ACCIONES_APP.slice(2).filter((d) => accionAplicaA(d, pkg)).map((d) =>
                '<div class="ls-kv"><span>' + esc(d.ayuda) + "</span><span>" + botonRapido(d) + "</span></div>").join("") +
              (function () {
                const wvMode = a.webViewMode || "inherit";
                return '<div class="ls-kv"><span><b>Modo WebView / IAB (esta app)</b>' +
                  '<br><small>Controla navegadores embebidos y Custom Tabs sin cortar las APIs normales.' +
                  (a.isWebViewBlocked ? ' <span style="color:#f5c438">⚠️ Bloqueo duro DNS+WebView activo; elegí «Permitir WebViews» para quitarlo.</span>' : '') +
                  '</small></span>' +
                  '<span><select class="ls-select" data-wvmode="1" data-prev="' + esc(wvMode) + '">' +
                    [["inherit", "Según perfil"], ["allow", "Permitir WebViews"], ["standard", "Estándar"], ["strict", "Estricto"]]
                      .map(([val, lbl]) => '<option value="' + val + '"' + (wvMode === val ? " selected" : "") + ">" + lbl + "</option>").join("") +
                  "</select></span></div>";
              })()) +
            '<div class="ls-kv"><span>Actualizar esta app' +
              '<br><small>Camino: ' + esc(nombreRuta(S.ui.rutaUpd)) + ' · <a href="#" data-ir="actualizaciones">cambiar</a></small></span>' +
              '<span><button class="ls-btn ls-btn-sm" data-upd="1">⬆️ Actualizar</button></span></div>' +
            '<div class="ls-kv"><span>En el filtro de apps</span><span>' +
              '<a href="#" data-filtro-app="' + esc(pkg) + '">' + esc(textoEstadoFiltro(estadoDe(pkg))) + " →</a></span></div>" +
            "</div>"
          : "") +
      "</div>";
    }).join("");
  }

  function textoEstadoFiltro(st) {
    return st === "allow" ? "Permitida" : st === "block" ? "Prohibida" : "Sin marcar";
  }

  $("c-inst-filtro").addEventListener("click", (e) => {
    const b = e.target.closest("button[data-f]");
    if (!b) return;
    S.ui.instFiltro = b.dataset.f;
    pintarInstaladas();
  });
  $("c-inst-buscar").addEventListener("input", () => pintarInstaladas());

  $("c-inst").addEventListener("click", (e) => {
    const verTodas = e.target.closest("[data-instf]");
    if (verTodas) { e.preventDefault(); S.ui.instFiltro = verTodas.dataset.instf; pintarInstaladas(); return; }
    const fila = e.target.closest(".ls-irow");
    if (!fila) return;
    const pkg = fila.dataset.pkg;
    const a = S.instaladas[pkg] || { packageName: pkg };

    if (e.target.closest("[data-mas]")) {
      if (S.ui.instAbiertos.has(pkg)) S.ui.instAbiertos.delete(pkg); else S.ui.instAbiertos.add(pkg);
      pintarInstaladas();
      return;
    }
    const acc = e.target.closest("[data-acc]");
    if (acc) {
      const def = ACCIONES_APP.find((d) => d.id === acc.dataset.acc);
      if (!def || !accionAplicaA(def, pkg)) return;
      const encender = acc.dataset.quiere === "1";
      if (def.id === "oculta" && encender && !confirm("¿Ocultar «" + (a.label || pkg) + "»?\n\n" +
        "Desaparece del celular por completo hasta que se la vuelva a mostrar desde acá.")) return;
      mandarAccionApp(pkg, def, encender);
      return;
    }
    if (e.target.closest("[data-upd]")) {
      pedirActualizacion(pkg, a.label || pkg);
      return;
    }
    const fa = e.target.closest("[data-filtro-app]");
    if (fa) {
      e.preventDefault();
      if (campo("whitelistEnabled", false) && window.LSWhitelistUI) {
        $("wl-apps-search").value = fa.dataset.filtroApp;
        $("wl-apps-filter").value = "all";
        irA("whitelist");
        window.LSWhitelistUI.renderApps();
      } else {
        LS.toast("El modo lista blanca está apagado en este celular.", "info");
      }
    }
  });

  $("c-inst").addEventListener("change", async (e) => {
    const sel = e.target.closest('select[data-wvmode]');
    if (!sel) return;
    const fila = sel.closest(".ls-irow");
    if (!fila) return;
    const pkg = fila.dataset.pkg;
    const nextMode = sel.value;
    const prevMode = sel.dataset.prev || "inherit";
    sel.disabled = true;
    const r = await LS.sendCommand(deviceId, "SET_APP_WEBVIEW_MODE", [pkg], { webViewMode: nextMode }, opc());
    sel.disabled = false;
    if (r && r.ok) {
      sel.dataset.prev = nextMode;
    } else {
      sel.value = prevMode;
    }
    LS.toast(...LS.resultado(r, "Modo WebView actualizado."));
  });

  /* ── Instalación remota silenciosa (B.137) ── */
  const RI_TRUSTED_PREFIXES = [
    "https://storage.googleapis.com/locksuite-nueva-store-apks/",
    "https://store.locksuite.download/",
    "https://ota.locksuite.download/",
    "https://locksuite-nueva.web.app/",
    "https://locksuite-nueva.firebaseapp.com/"
  ];
  const RI_SHA256_RE = /^[0-9a-fA-F]{64}$/;
  const RI_PKG_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/;

  function riTrustedUrl(url) {
    const t = String(url || "").trim();
    if (!t || t.includes("..") || /[\s\u0000-\u001f\u007f]/.test(t)) return false;
    return RI_TRUSTED_PREFIXES.some((p) => t.startsWith(p));
  }

  function riTieneFuenteLista(pkg) {
    const key = LS.pkgKey(pkg);
    const aur = (S.auroraPackages || {})[key];
    if (aur && String(aur.status || "").toLowerCase() === "ready" && aur.variants) {
      const vars = Object.values(aur.variants);
      if (vars.some((v) => v && riTrustedUrl(v.apkUrl) && RI_SHA256_RE.test(String(v.sha256 || "").trim()))) {
        return true;
      }
    }
    const cls = (S.storeApps || {})[key];
    if (cls && riTrustedUrl(cls.apkUrl || cls.url) && RI_SHA256_RE.test(String(cls.sha256 || "").trim())) {
      return true;
    }
    return false;
  }

  function pintarInstalacionRemota(forzar) {
    const sel = $("c-ri-select");
    const st = $("c-ri-status");
    const btn = $("c-ri-btn");
    if (!sel || !st || !btn) return;
    const ri = campo("remoteInstall", null);
    const vc = campo("versionCode", 0);
    if (!cambio("remote-install", [S.auroraPackages, S.storeApps, S.instaladas, ri, vc,
      S.ui.remoteInstallMsg, S.ui.remoteInstallBusy]) && !forzar) return;

    const prevVal = sel.value;
    const mapa = {};
    Object.keys(S.auroraPackages || {}).forEach((k) => {
      const a = S.auroraPackages[k];
      if (!a) return;
      const pkg = a.packageName || LS.keyPkg(k);
      if (riTieneFuenteLista(pkg)) {
        mapa[pkg] = { pkg, label: a.title || pkg };
      }
    });
    Object.keys(S.storeApps || {}).forEach((k) => {
      const a = S.storeApps[k];
      if (!a) return;
      const pkg = a.packageName || LS.keyPkg(k);
      if (!mapa[pkg] && riTieneFuenteLista(pkg)) {
        mapa[pkg] = { pkg, label: a.label || a.name || pkg };
      }
    });
    const lista = Object.values(mapa).sort((a, b) => a.label.localeCompare(b.label, "es"));
    sel.innerHTML = '<option value="">Elegir del catálogo listo (' + lista.length + ')…</option>' +
      lista.map((x) => {
        const inst = S.instaladas[x.pkg] ? " (ya instalada)" : "";
        return '<option value="' + esc(x.pkg) + '">' + esc(x.label + " · " + x.pkg + inst) + "</option>";
      }).join("");
    if (prevVal && mapa[prevVal]) sel.value = prevVal;

    btn.disabled = !!S.ui.remoteInstallBusy;

    const partes = [];
    if (vc > 0 && vc < VERSION_CON_INSTALL_APP) {
      partes.push('<p class="ls-hint" style="color:var(--warning-yellow);margin:0 0 6px">' +
        "⚠️ Este celular tiene LockSuite v" + esc(campo("versionName", "?")) + " (" + esc(vc) +
        "). Actualizalo a <b>v0.7.4+ (167)</b> antes de usar la instalación remota.</p>");
    }
    if (S.ui.remoteInstallMsg) {
      partes.push('<p class="ls-hint" style="margin:0 0 6px">' + esc(S.ui.remoteInstallMsg) + "</p>");
    }
    if (ri && ri.packageName) {
      const lbl = ri.label || ri.packageName;
      if (ri.status === "running") {
        const txt = ri.stage === "installing"
          ? "Instalando " + lbl + " en el celular…"
          : "Descargando " + lbl + " (" + (ri.progress || 0) + "%)…";
        partes.push('<span class="ls-chip warn">⏳ ' + esc(txt) + "</span>");
      } else if (ri.status === "installed") {
        partes.push('<span class="ls-chip ok">✅ ' + esc(lbl) + " instalada (" + esc(LS.fecha(ri.updatedAt)) + ")</span>");
      } else if (ri.status === "failed") {
        partes.push('<span class="ls-chip bad">❌ ' + esc(lbl) + ": " + esc(ri.error || "falló") + "</span>");
      }
    }
    st.innerHTML = partes.join("");
  }

  $("c-ri-select").addEventListener("change", function () {
    if (this.value) $("c-ri-pkg").value = this.value;
  });

  $("c-ri-btn").addEventListener("click", async function () {
    const pkg = ($("c-ri-pkg").value || "").trim();
    if (!pkg || pkg.length > 200 || !RI_PKG_RE.test(pkg)) {
      LS.toast("Ingresá un nombre de paquete válido (ej: com.kiloo.subwaysurf).", "error");
      return;
    }
    if (!confirm("¿Instalar «" + pkg + "» en silencio en " + nombreDispositivo() + "?\n\n" +
      "Se descargará verificada por SHA-256 en el servidor y se instalará sin intervención del usuario.")) return;

    S.ui.remoteInstallBusy = true;
    S.ui.remoteInstallMsg = "";
    pintarInstalacionRemota(true);

    try {
      if (!riTieneFuenteLista(pkg)) {
        S.ui.remoteInstallMsg = "Descargando y verificando " + pkg + " en el servidor (puede demorar unos segundos)…";
        pintarInstalacionRemota(true);
        const syncRes = await LS.auroraSyncPackage(pkg, false);
        if (!syncRes || !syncRes.result || !syncRes.result.ok) {
          const errMsg = (syncRes && syncRes.result && syncRes.result.error) || "No se pudo descargar el paquete en el servidor.";
          S.ui.remoteInstallMsg = "❌ " + errMsg;
          LS.toast(errMsg, "error");
          return;
        }
        if (syncRes.packageData) {
          S.auroraPackages[LS.pkgKey(pkg)] = syncRes.packageData;
        }
      }

      S.ui.remoteInstallMsg = "Enviando orden de instalación segura al celular…";
      pintarInstalacionRemota(true);
      const r = await LS.sendCommand(deviceId, "INSTALL_APP", [pkg], null, opc({ timeoutMs: 30000 }));
      if (r.ok && !r.pendiente) {
        S.ui.remoteInstallMsg = "Orden aceptada. Seguí el progreso abajo.";
      } else if (r.ok && r.pendiente) {
        S.ui.remoteInstallMsg = "⏳ " + (r.reason || "Encolada en el buzón del equipo.");
      } else {
        S.ui.remoteInstallMsg = "❌ " + (r.reason || r.status || "No se pudo enviar.");
      }
      LS.toast(...LS.resultado(r, "Instalación remota iniciada en el celular."));
    } catch (err) {
      const m = (err && err.message) || "Error preparando instalación remota.";
      S.ui.remoteInstallMsg = "❌ " + m;
      LS.toast(m, "error");
    } finally {
      S.ui.remoteInstallBusy = false;
      pintarInstalacionRemota(true);
    }
  });

  /* ── Play Store: lo que en la vista rápida es la tarjeta "Control principal" ── */
  const ACC_PLAY = [ACCIONES_APP[0], ACCIONES_APP[1]];

  function pintarPlayStore(forzar) {
    const vend = S.instaladas[PKG_PLAY] || null;
    const bloqueoInstalacion = campo("installAppsBlocked", false) === true;
    const ocultarIconos = campo("hideSuspendedApps", false) === true;
    const tempInstActiva = campo("tempInstallActive", false) === true;
    const tempInstHasta = campo("tempInstallDeadline", 0);
    const espera = Object.keys(S.ui.esperando).filter((k) => k.startsWith(PKG_PLAY + "|") || k === "hideSuspended")
      .map((k) => [k, S.ui.esperando[k].quiere]);
    if (!cambio("play", [vend, bloqueoInstalacion, ocultarIconos, espera, tempInstActiva, tempInstHasta]) && !forzar) return;

    const fila = (def) => {
      // Sin datos de la app se muestra lo que implica el bloqueo de instalación, como la vista rápida.
      const actual = vend ? vend[def.campo] === true : bloqueoInstalacion;
      const e = esperandoDe(PKG_PLAY, def.id, actual);
      const val = e ? e.quiere : actual;
      return '<div class="ls-polrow"><label for="play-' + def.id + '">' +
        (def.id === "oculta" ? "Oculta (bloqueo total)" : "Suspendida") +
        (e ? ' <span class="ls-polmark">· ⏳ ' + (e.buzon ? "en el buzón" : "aplicando") + "</span>" : "") +
        "</label>" +
        '<span class="ls-sw"><input type="checkbox" id="play-' + def.id + '" data-play="' + def.id + '"' +
        (val ? " checked" : "") + (e ? " disabled" : "") + "><span></span></span></div>";
    };
    const eIco = esperandoDe("hideSuspended", "x", ocultarIconos);
    $("c-play").innerHTML =
      "<h3>Google Play Store</h3>" +
      (tempInstActiva
        ? '<p class="ls-alert warn" style="padding:8px 10px; border-radius:8px; margin-bottom:10px">⏱️ <b>Abierta temporalmente</b>' +
          (tempInstHasta ? " hasta " + esc(LS.fecha(tempInstHasta)) : "") +
          '. <a href="#politicas" data-ir="politicas">Gestionar en Políticas</a></p>'
        : "") +
      '<p class="ls-hint">Se controla aparte del resto porque es la puerta de entrada de todas las apps. ' +
      "Mientras dura una actualización por Google Play, LockSuite la destapa sola y la vuelve a cerrar al terminar." +
      (vend && versionDe(vend) ? " Versión en el equipo: " + esc(versionDe(vend)) + "." : "") + "</p>" +
      ACC_PLAY.map(fila).join("") +
      '<div class="ls-polrow"><label for="play-iconos">Ocultar el ícono de las apps suspendidas<br>' +
      '<small style="color:var(--text-muted)">Vale para todas las apps del celular, no solo Play Store.</small>' +
      (eIco ? ' <span class="ls-polmark">· ⏳ ' + (eIco.buzon ? "en el buzón" : "aplicando") + "</span>" : "") + "</label>" +
      '<span class="ls-sw"><input type="checkbox" id="play-iconos"' + ((eIco ? eIco.quiere : ocultarIconos) ? " checked" : "") +
      (eIco ? " disabled" : "") + "><span></span></span></div>";
  }

  $("c-play").addEventListener("change", async (e) => {
    const inp = e.target;
    if (inp.dataset && inp.dataset.play) {
      const def = ACC_PLAY.find((d) => d.id === inp.dataset.play);
      mandarAccionApp(PKG_PLAY, def, inp.checked);
      return;
    }
    if (inp.id === "play-iconos") {
      const quiere = inp.checked;
      S.ui.esperando["hideSuspended|x"] = { quiere: quiere, hasta: Date.now() + 30000, buzon: false };
      pintarPlayStore(true);
      const r = await LS.sendCommand(deviceId, "SET_HIDE_SUSPENDED_APPS", null, { enabled: quiere }, opc());
      if (r.ok && r.pendiente) S.ui.esperando["hideSuspended|x"] = { quiere: quiere, hasta: Date.now() + 15 * 60000, buzon: true };
      else if (!r.ok) delete S.ui.esperando["hideSuspended|x"];
      LS.toast(...LS.resultado(r, "Listo."));
      pintarPlayStore(true);
    }
  });

  /* ── Desbloquear todas / lista de apps permitidas ── */
  $("c-unsuspend-all").addEventListener("click", async function () {
    if (!confirm("¿Desbloquear todas las apps de " + nombreDispositivo() + "?\n\n" +
      "Se saca la suspensión de todas (menos las críticas) y se vacía la lista de apps permitidas.")) return;
    this.disabled = true;
    const r = await LS.sendCommand(deviceId, "UNSUSPEND_ALL_APPS", null, null, opc());
    this.disabled = false;
    LS.toast(...LS.resultado(r, "Todas las apps desbloqueadas."));
  });

  function pintarAllowlist() {
    const v = campo("allowedPackages", "");
    const txt = Array.isArray(v) ? v.join(", ") : String(v || "");
    if (document.activeElement !== $("c-allowlist") && cambio("allowlist", txt)) $("c-allowlist").value = txt;
  }

  $("c-allowlist-btn").addEventListener("click", async function () {
    const lista = $("c-allowlist").value.split(",").map((s) => s.trim()).filter(Boolean);
    const malos = lista.filter((p) => !/^[a-zA-Z0-9_.]+$/.test(p));
    if (malos.length) { LS.toast("Estos no parecen paquetes: " + malos.join(", "), "error"); return; }
    if (!lista.length) {
      // La Function rechaza una lista vacía (y el celular también: no aplicaría nada). Lo
      // que la vacía de verdad es «Desbloquear todas», que además saca las suspensiones.
      LS.toast("La lista no se puede mandar vacía. Para vaciarla usá «Desbloquear todas» " +
        "(que además saca la suspensión de todas las apps).", "warn");
      return;
    }
    this.disabled = true;
    const r = await LS.sendCommand(deviceId, "UPDATE_ALLOWLIST", lista, null, opc());
    this.disabled = false;
    LS.toast(...LS.resultado(r, "Lista de apps permitidas guardada."));
  });

  /* ═════════════════════════════════════════════════════════════════════════
   * ACTUALIZACIONES (B.97 en el celular, B.98 acá)
   *
   * El celular publica en `devices/<id>/updateFlow` el estado (etapa, camino y por
   * qué, porcentaje, de qué versión a cuál, si espera que lo desbloqueen) y en
   * `devices/<id>/updateFlowSteps` el registro paso a paso. Acá se muestra todo, en
   * vivo, y se puede elegir el camino al pedir una actualización.
   * ═══════════════════════════════════════════════════════════════════════ */
  const RUTAS = {
    auto: ["Automático", "Las apps que instaló Google Play se actualizan por Google Play, que tiene siempre la última " +
      "versión. Las que vinieron de la Tienda de LockSuite, de un APK o por ADB se actualizan en silencio desde la " +
      "Tienda (si están cargadas ahí), porque Google Play no puede reemplazar una app firmada por otro. Si la copia " +
      "de la Tienda no sirve, sigue solo por Google Play."],
    play: ["Solo Google Play", "Abre la ficha de la app en Google Play, tapa la pantalla con el cartel negro y aprieta " +
      "«Actualizar» sola. Necesita la Accesibilidad activa y una cuenta de Google. Si el celular está bloqueado, " +
      "espera a que lo desbloqueen (avisa en la pantalla de bloqueo)."],
    hosted: ["Solo Tienda de LockSuite", "Baja la copia cargada en la Tienda y la instala en silencio, sin abrir " +
      "Google Play ni tocar la pantalla: el usuario sigue usando el teléfono. Solo si esa copia es más nueva que la " +
      "instalada y está firmada igual."]
  };
  const nombreRuta = (r) => (RUTAS[r] || RUTAS.auto)[0];

  const ETIQUETA_CAMINO = {
    PLAY_STORE: ["Google Play", ""],
    HOSTED: ["Tienda de LockSuite (en silencio)", "ok"],
    "": ["eligiendo el camino…", "warn"]
  };

  function instaladorLegible(inst) {
    if (inst === undefined || inst === null) return "";
    if (inst === "") return "desconocido (APK, ADB o de fábrica)";
    if (inst === PKG_PLAY) return "Google Play";
    if (inst === PKG_LOCKSUITE) return "la Tienda de LockSuite";
    return inst;
  }

  function textoResultado(f) {
    const porTienda = f.route === "HOSTED";
    switch (f.lastResult) {
      case "UPDATED": return "✓ Actualizada" + (f.versionAfter ? " a la versión " + f.versionAfter : "");
      case "UP_TO_DATE": return "✓ Ya estaba en la última versión" + (porTienda ? " (la de la Tienda)" : "");
      case "NO_SPACE": return "✗ No hay espacio en el celular";
      case "NEEDS_ACCOUNT": return "✗ El celular no tiene cuenta de Google";
      case "NOT_AVAILABLE": return porTienda ? "✗ No está disponible en la Tienda de LockSuite"
        : "✗ Google Play no ofrece esa actualización para este equipo";
      case "STORE_ERROR": return "✗ Error de Google Play";
      case "CANCELLED": return "Cancelada";
      case "TIMEOUT": return "✗ Tardó demasiado y se cortó";
      case "ERROR": return "✗ No se pudo actualizar";
      default: return "Terminó (" + (f.lastResult || "?") + ")";
    }
  }

  function flujo() { return campo("updateFlow", null) || {}; }

  function pasosDelFlujo() {
    const crudo = S.device.updateFlowSteps;
    const lista = Array.isArray(crudo) ? crudo : crudo && typeof crudo === "object" ? Object.values(crudo) : [];
    return lista.filter((s) => s && s.m).sort((a, b) => (a.t || 0) - (b.t || 0));
  }

  const MARCA_PASO = { ok: ["✓", "ok"], error: ["✗", "bad"], warn: ["!", "warn"], act: ["›", "act"], info: ["·", ""] };

  function etiquetaApp(pkg) {
    const a = S.instaladas[pkg];
    return (a && a.label) || pkg || "";
  }

  function pintarActualizaciones() {
    pintarOta();
    const f = flujo();
    const pasos = pasosDelFlujo();
    const vivo = f.running === true;
    const vCode = Number(campo("versionCode", 0)) || 0;
    if (!cambio("upd", [f, pasos, vivo, vCode, S.instaladas[f.packageName || f.lastResultPackage || ""] || null])) return;

    // Cabecera y rail
    $("c-upd-chip").classList.toggle("hidden", !vivo);
    $("cnt-upd").textContent = vivo ? "●" : "";

    // ── En curso ──
    if (vivo) {
      const cam = ETIQUETA_CAMINO[f.route == null ? "PLAY_STORE" : f.route] || [f.route, ""];
      const pct = typeof f.progress === "number" && f.progress >= 0 ? f.progress : null;
      $("c-upd-vivo").innerHTML =
        '<div class="ls-card ls-live">' +
          '<div class="ls-row" style="justify-content:space-between">' +
            "<h3 style=\"margin:0\">⬆️ Actualizando " + esc(etiquetaApp(f.packageName)) + "</h3>" +
            '<span class="ls-chip ' + cam[1] + '">' + esc(cam[0]) + "</span>" +
          "</div>" +
          '<div class="ls-apppkg" style="margin:2px 0 10px">' + esc(f.packageName || "") +
            (f.versionBefore ? " · ahora v" + esc(f.versionBefore) : "") + "</div>" +
          '<div class="ls-stage">' + esc(f.statusText || f.stage || "…") + "</div>" +
          (pct !== null ? '<div class="ls-bar"><span style="width:' + pct + '%"></span></div>' : '<div class="ls-bar ls-bar-ind"><span></span></div>') +
          (f.keyguardLocked ? '<p class="ls-hint" style="color:var(--warning-yellow); margin:10px 0 0">🔒 El celular está bloqueado: ' +
            "la actualización espera a que lo desbloqueen (la pantalla no se tapa para que se pueda desbloquear).</p>" : "") +
          (f.routeWhy ? '<p class="ls-hint" style="margin:10px 0 0"><b>Por qué este camino:</b> ' + esc(f.routeWhy) + "</p>" : "") +
          '<p class="ls-hint" style="margin:6px 0 0">' +
            (f.source === "local" ? "Pedida desde el celular" : "Pedida desde el panel") +
            (f.startedAt ? ' · hace <span data-desde="' + Number(f.startedAt) + '">' + esc(hace(Date.now() - f.startedAt)) + "</span>" : "") +
            (f.installer !== undefined ? " · la instaló: " + esc(instaladorLegible(f.installer)) : "") +
          "</p>" +
          (f.debugLabels ? '<p class="ls-hint" style="margin:6px 0 0; font-size:11px">Botones que ve en Google Play: ' + esc(f.debugLabels) + "</p>" : "") +
          '<div class="ls-row" style="margin-top:12px"><button class="ls-btn" id="c-upd-cancelar"' +
            (f.cancelable === false ? " disabled" : "") + ">✖ Cancelar</button></div>" +
        "</div>";
      $("c-upd-cancelar").addEventListener("click", async function () {
        if (!confirm("¿Cancelar la actualización en curso?")) return;
        this.disabled = true;
        const r = await LS.sendCommand(deviceId, "CANCEL_UPDATE_APP", null, null, opc());
        this.disabled = false;
        LS.toast(...LS.resultado(r, "Pedido de cancelación enviado."));
      });
    } else {
      $("c-upd-vivo").innerHTML = "";
    }

    // ── Registro paso a paso ──
    if (pasos.length) {
      const base = pasos[0].t || 0;
      const app = etiquetaApp(vivo ? f.packageName : (f.lastResultPackage || f.packageName));
      $("c-upd-pasos").innerHTML =
        '<div class="ls-card">' +
          "<h3>📜 Paso a paso" + (vivo ? " (en vivo)" : " de la última actualización" + (app ? " — " + esc(app) : "")) + "</h3>" +
          '<p class="ls-hint">Cada decisión que tomó el celular, con su tiempo desde el pedido. Es lo mismo ' +
          "que se ve en la pantalla negra del teléfono, completo.</p>" +
          '<ol class="ls-steps">' + pasos.map((s) => {
            const mk = MARCA_PASO[s.k] || MARCA_PASO.info;
            return '<li class="' + mk[1] + '"><span class="ls-steptime">+' + esc(hace((s.t || 0) - base)) + "</span>" +
              '<span class="ls-stepmark">' + mk[0] + "</span><span>" + esc(s.m) + "</span></li>";
          }).join("") + "</ol>" +
          (pasos.length >= 40 ? '<p class="ls-hint">(Se guardan los 40 pasos más recientes; el primero, el pedido, siempre queda.)</p>' : "") +
        "</div>";
    } else {
      $("c-upd-pasos").innerHTML = vCode && vCode < VERSION_CON_B97
        ? '<div class="ls-card ls-alert warn">Este celular tiene LockSuite ' + esc(String(campo("versionName", vCode))) +
          ": actualiza las apps solo por Google Play y no publica el paso a paso. Actualizá LockSuite (abajo) para tener " +
          "el proceso completo a la vista y poder elegir el camino.</div>"
        : "";
    }

    // ── Último resultado ──
    if (!vivo && f.lastResult) {
      const ok = f.lastResult === "UPDATED" || f.lastResult === "UP_TO_DATE";
      $("c-upd-ultimo").innerHTML =
        '<div class="ls-card ls-alert ' + (ok ? "okb" : f.lastResult === "CANCELLED" ? "" : "bad") + '">' +
          "<h3 style=\"margin:0 0 6px\">Última actualización: " + esc(etiquetaApp(f.lastResultPackage)) + "</h3>" +
          '<div class="ls-stage">' + esc(textoResultado(f)) + "</div>" +
          (f.lastResultReason && !ok ? '<p class="ls-hint" style="margin:8px 0 0"><b>Motivo:</b> ' + esc(f.lastResultReason) + "</p>" : "") +
          '<p class="ls-hint" style="margin:8px 0 0">' +
            (f.lastResultAt ? esc(LS.fecha(f.lastResultAt)) : "") +
            (f.route ? " · camino: " + esc((ETIQUETA_CAMINO[f.route] || [f.route])[0]) : "") +
            (f.versionBefore && f.versionAfter && f.lastResult === "UPDATED" ? " · " + esc(f.versionBefore) + " → " + esc(f.versionAfter) : "") +
            (typeof f.freeSpaceMb === "number" && f.freeSpaceMb >= 0 ? " · espacio libre: " + esc(String(f.freeSpaceMb)) + " MB" : "") +
          "</p>" +
        "</div>";
    } else {
      $("c-upd-ultimo").innerHTML = "";
    }

    pintarResumenActualizacion(f, vivo);
  }

  /** Tarjetita del Resumen: la actualización en curso, o el resultado si es de las últimas 24 h. */
  function pintarResumenActualizacion(f, vivo) {
    const reciente = f.lastResultAt && Date.now() - f.lastResultAt < 24 * 3600000;
    if (!vivo && !(f.lastResult && reciente)) { $("c-upd-resumen").innerHTML = ""; return; }
    $("c-upd-resumen").innerHTML =
      '<div class="ls-card ls-row" style="justify-content:space-between">' +
        "<span>" + (vivo
          ? "⬆️ <b>Actualizando " + esc(etiquetaApp(f.packageName)) + "</b> — " + esc(f.statusText || f.stage || "")
          : "⬆️ Última actualización (" + esc(etiquetaApp(f.lastResultPackage)) + "): " + esc(textoResultado(f))) +
        "</span>" +
        '<button class="ls-btn ls-btn-sm" data-ir="actualizaciones">' + (vivo ? "Ver el proceso" : "Ver detalle") + "</button>" +
      "</div>";
  }

  // El "hace N s" de la actualización en curso, sin redibujar la tarjeta entera.
  setInterval(() => {
    document.querySelectorAll("[data-desde]").forEach((el) => {
      el.textContent = hace(Date.now() - Number(el.dataset.desde));
    });
  }, 1000);

  $("c-upd-chip").addEventListener("click", () => irA("actualizaciones"));

  function pintarRutaElegida() {
    document.querySelectorAll("#c-upd-ruta button").forEach((b) => {
      b.className = b.dataset.ruta === S.ui.rutaUpd ? "on-allow" : "";
    });
    $("c-upd-ruta-txt").textContent = (RUTAS[S.ui.rutaUpd] || RUTAS.auto)[1];
  }

  $("c-upd-ruta").addEventListener("click", (e) => {
    const b = e.target.closest("button[data-ruta]");
    if (!b) return;
    S.ui.rutaUpd = b.dataset.ruta;
    pintarRutaElegida();
    pintarListaActualizar();
    pintarInstaladas();
  });

  /** La entrada de la Tienda de LockSuite para ese paquete, o null si no está cargada. */
  function enTienda(pkg) {
    return (S.storeApps || {})[LS.pkgKey(pkg)] || null;
  }

  function pintarListaActualizar() {
    const q = ($("c-upd-buscar").value || "").trim().toLowerCase();
    const sistema = $("c-upd-sistema").checked;
    if (!cambio("updlista", [q, sistema, S.instaladas, S.storeApps, S.ui.rutaUpd])) return;
    let apps = Object.values(S.instaladas).filter((a) =>
      a.packageName !== PKG_PLAY && a.packageName !== PKG_LOCKSUITE);
    if (!sistema) apps = apps.filter((a) => a.appType !== "Sistema");
    if (q) apps = apps.filter((a) => (a.label || "").toLowerCase().includes(q) || (a.packageName || "").toLowerCase().includes(q));
    // Las del usuario primero: son las que se actualizan casi siempre.
    const orden = { Usuario: 0, Preinstalada: 1, Sistema: 2 };
    apps.sort((a, b) => ((orden[a.appType] || 0) - (orden[b.appType] || 0)) ||
      (a.label || a.packageName).localeCompare(b.label || b.packageName, "es"));

    if (!apps.length) {
      $("c-upd-lista").innerHTML = '<p class="ls-empty">' +
        (Object.keys(S.instaladas).length ? "Ninguna app coincide." : "El celular todavía no reportó sus apps.") + "</p>";
      return;
    }
    $("c-upd-lista").innerHTML = '<div class="ls-updlist">' + apps.map((a) => {
      const t = enTienda(a.packageName);
      const chips = [];
      if (t && t.sha256) chips.push('<span class="ls-chip ok" title="Se puede actualizar en silencio">en la Tienda</span>');
      if (a.appType && a.appType !== "Usuario") chips.push('<span class="ls-chip">' + esc(a.appType.toLowerCase()) + "</span>");
      return '<div class="ls-updrow" data-pkg="' + esc(a.packageName) + '">' +
        '<div class="ls-appgrow"><div class="ls-appname">' + esc(a.label || a.packageName) + "</div>" +
        '<div class="ls-apppkg">' + esc(a.packageName) + (versionDe(a) ? " · v" + esc(versionDe(a)) : "") + "</div>" +
        (chips.length ? '<div class="ls-chiprow">' + chips.join("") + "</div>" : "") + "</div>" +
        '<button class="ls-btn ls-btn-sm" data-upd="1">⬆️ Actualizar</button></div>';
    }).join("") + "</div>";
  }

  $("c-upd-buscar").addEventListener("input", pintarListaActualizar);
  $("c-upd-sistema").addEventListener("change", pintarListaActualizar);
  $("c-upd-lista").addEventListener("click", (e) => {
    const b = e.target.closest("[data-upd]");
    if (!b) return;
    const pkg = b.closest(".ls-updrow").dataset.pkg;
    pedirActualizacion(pkg, etiquetaApp(pkg), b);
  });

  /**
   * Pide la actualización con el camino elegido. "auto" NO viaja (es lo que hace el
   * celular sin el campo, y así el comando es idéntico al de siempre); los otros van
   * en `route`, dentro del payload firmado (functions/index.js valida los tres).
   */
  async function pedirActualizacion(pkg, label, boton, rutaForzada) {
    const ruta = rutaForzada || S.ui.rutaUpd;
    const f = flujo();
    if (f.running === true) {
      LS.toast("Ya hay una actualización en curso (" + etiquetaApp(f.packageName) + "). Esperá a que termine o cancelala.", "warn");
      irA("actualizaciones");
      return;
    }
    if (!confirm("¿Actualizar «" + label + "» en " + nombreDispositivo() + "?\n\n" +
      "Camino: " + nombreRuta(ruta) + "\n" + (RUTAS[ruta] || RUTAS.auto)[1])) return;
    if (boton) boton.disabled = true;
    $("c-upd-estado").textContent = "Mandando…";
    const r = await LS.sendCommand(deviceId, "UPDATE_APP", pkg,
      ruta === "auto" ? null : { route: ruta },
      { nombre: nombreDispositivo(), timeoutMs: 20000 });
    if (boton) boton.disabled = false;
    $("c-upd-estado").textContent = r.ok && r.pendiente
      ? "⏳ Todavía no arrancó: " + r.reason
      : r.ok
      ? "✓ Arrancó. El proceso se ve arriba, paso a paso."
      : "✗ No arrancó: " + (r.reason || r.status);
    LS.toast(...LS.resultado(r, "La actualización de " + label + " arrancó."));
    if (r.ok) { irA("actualizaciones"); }
  }

  $("c-upd-btn").addEventListener("click", function () {
    const pkg = $("c-upd-pkg").value.trim();
    if (!pkg) return;
    if (!/^[a-zA-Z0-9_.]+$/.test(pkg)) { LS.toast("Eso no parece un nombre de paquete (ej. com.whatsapp).", "error"); return; }
    pedirActualizacion(pkg, etiquetaApp(pkg), this);
  });

  /** LockSuite mismo (OTA). El progreso lo publica el equipo en `updateProgress`. */
  function pintarOta() {
    const vName = campo("versionName", "—");
    const vCode = campo("versionCode", "—");
    const prog = S.device.updateProgress;
    if (!cambio("ota", [vName, vCode, prog])) return;
    const bajando = typeof prog === "number";
    $("c-ota").innerHTML =
      "<h3>🛡️ LockSuite (este programa)</h3>" +
      '<p class="ls-hint">Versión instalada: <b>' + esc(String(vName)) + "</b> (" + esc(String(vCode)) + "). " +
      "Se actualiza sola desde el servidor de LockSuite (no por Google Play).</p>" +
      (bajando ? '<div class="ls-stage">Descargando: ' + esc(String(prog)) + ' %</div><div class="ls-bar"><span style="width:' +
        Math.max(0, Math.min(100, prog)) + '%"></span></div>' : "") +
      '<div class="ls-row" style="margin-top:10px"><button class="ls-btn" id="c-ota-btn"' + (bajando ? " disabled" : "") +
      ">⬆️ Actualizar LockSuite ahora</button></div>";
    $("c-ota-btn").addEventListener("click", async function () {
      if (!confirm("¿Actualizar LockSuite en " + nombreDispositivo() + "?")) return;
      this.disabled = true;
      const r = await LS.sendCommand(deviceId, "UPDATE_LOCKSUITE", null, null, { nombre: nombreDispositivo(), timeoutMs: 120000 });
      this.disabled = false;
      LS.toast(...LS.resultado(r, "LockSuite se está actualizando."));
    });
  }

  /* ═════════════════════════════════════════════════════════════════════════
   * DNS
   * ═══════════════════════════════════════════════════════════════════════ */
  const NOMBRE_REGLA = {
    FORCE_ALLOW: ["Forzar permitir", "ok"],
    FORCE_BLOCK: ["Forzar prohibir", "bad"],
    ALLOW: ["Permitir", "ok"],
    BLOCK: ["Prohibir", "bad"]
  };

  function pintarDns() {
    const reglas = campo("dnsRules", {}) || {};
    const audit = campo("whitelistAudit", {}) || {};
    if (!cambio("dns", [reglas, audit])) return;
    const keys = Object.keys(reglas);
    if (!keys.length) {
      $("c-dns-lista").innerHTML = '<p class="ls-empty">Este celular no tiene reglas propias.</p>';
    } else {
      $("c-dns-lista").innerHTML =
        '<div class="ls-tablewrap"><table class="ls-table"><thead><tr>' +
        "<th>Dominio</th><th>Regla</th><th></th></tr></thead><tbody>" +
        keys.map((k) => {
          const r = reglas[k] || {};
          const n = NOMBRE_REGLA[r.rule] || [r.rule, ""];
          return "<tr><td style=\"font-family:monospace\">" + esc(r.domain || LS.keyPkg(k)) + "</td>" +
            '<td><span class="ls-chip ' + n[1] + '">' + esc(n[0]) + "</span></td>" +
            '<td style="text-align:right"><button class="ls-btn ls-btn-sm" data-quitar="' +
            esc(r.domain || LS.keyPkg(k)) + '">Quitar</button></td></tr>';
        }).join("") + "</tbody></table></div>";
    }

    const filas = Object.keys(audit).map((k) => audit[k]).filter(Boolean)
      .sort((a, b) => (b.hits || 0) - (a.hits || 0));
    if (!filas.length) {
      $("c-auditoria").innerHTML = '<p class="ls-empty">Sin registro. Aparece cuando la lista blanca está encendida.</p>';
    } else {
      $("c-auditoria").innerHTML =
        '<div class="ls-tablewrap"><table class="ls-table"><thead><tr>' +
        "<th>Dominio</th><th>Intentos</th><th></th></tr></thead><tbody>" +
        filas.slice(0, 200).map((f) =>
          "<tr><td style=\"font-family:monospace\">" + esc(f.domain) + "</td><td>" + esc(String(f.hits || 0)) + "</td>" +
          '<td style="text-align:right"><button class="ls-btn ls-btn-sm" data-permitir="' +
          esc(f.domain) + '">Forzar permitir</button></td></tr>').join("") +
        "</tbody></table></div>";
    }
  }

  async function reglaDns(dominio, tipo) {
    const cmd = tipo === "REMOVE" ? "REMOVE_DOMAIN_RULE" : "SET_DOMAIN_RULE_" + tipo;
    const r = await LS.sendCommand(deviceId, cmd, dominio, null, { nombre: nombreDispositivo() });
    LS.toast(...LS.resultado(r, "Regla aplicada en el celular."));
  }

  $("c-dns-add").addEventListener("click", async function () {
    const d = $("c-dns-dominio").value.trim().toLowerCase().replace(/\.$/, "");
    if (!d || !/^[a-z0-9.-]+\.[a-z]{2,}$/.test(d)) {
      LS.toast("Escribí un dominio válido, por ejemplo ejemplo.com", "error");
      return;
    }
    this.disabled = true;
    await reglaDns(d, $("c-dns-tipo").value);
    this.disabled = false;
    $("c-dns-dominio").value = "";
  });

  $("c-dns-lista").addEventListener("click", async (e) => {
    const b = e.target.closest("[data-quitar]");
    if (!b) return;
    b.disabled = true;
    await reglaDns(b.dataset.quitar, "REMOVE");
    b.disabled = false;
  });

  $("c-auditoria").addEventListener("click", async (e) => {
    const b = e.target.closest("[data-permitir]");
    if (!b) return;
    b.disabled = true;
    await reglaDns(b.dataset.permitir, "FORCE_ALLOW");
    b.disabled = false;
  });

  /* ═════════════════════════════════════════════════════════════════════════
   * TIENDA
   * ═══════════════════════════════════════════════════════════════════════ */
  function pintarTienda() {
    const keys = Object.keys(S.storeApps);
    if (!cambio("tienda", [S.storeApps, S.appPolicy, campo("whitelistEnabled", false),
      keys.map((k) => S.instaladas[(S.storeApps[k] || {}).packageName || LS.keyPkg(k)] || null)])) return;
    if (!keys.length) {
      $("c-tienda").innerHTML = '<p class="ls-empty">No hay apps cargadas en la Tienda.</p>';
      return;
    }
    $("c-tienda").innerHTML =
      '<div class="ls-tablewrap"><table class="ls-table"><thead><tr>' +
      "<th>App</th><th>Estado en este celular</th><th>En el celular</th><th>Huella</th><th>Firmante</th>" +
      "</tr></thead><tbody>" +
      keys.map((k) => {
        const a = S.storeApps[k] || {};
        const pkg = a.packageName || LS.keyPkg(k);
        const st = estadoDe(pkg);
        const inst = S.instaladas[pkg] || null;
        const chipSt = st === "allow" ? '<span class="ls-chip ok">permitida</span>'
          : st === "block" ? '<span class="ls-chip bad">prohibida</span>'
          : '<span class="ls-chip">sin marcar</span>';
        const chipHash = a.sha256
          ? '<span class="ls-chip ok" title="' + esc(a.sha256) + '">✓ verificable</span>'
          : '<span class="ls-chip bad">sin huella — no se instala</span>';
        // El firmante lo publica el equipo al instalar; si no está, se dice que
        // no se sabe en vez de dar a entender que está todo bien.
        const firm = a.signerLabel
          ? (a.signerTrusted === false
              ? '<span class="ls-chip warn" title="' + esc(a.signerLabel) + '">firmante no oficial</span>'
              : '<span class="ls-chip">' + esc(a.signerLabel) + "</span>")
          : '<span class="ls-chip">sin verificar</span>';
        const enCel = inst
          ? "instalada" + (versionDe(inst) ? " · v" + esc(versionDe(inst)) : "") +
            (a.sha256 ? '<br><button class="ls-btn ls-btn-sm" data-tienda-upd="' + esc(pkg) + '" style="margin-top:4px">⬆️ Actualizar desde la Tienda</button>' : "")
          : '<span style="color:var(--text-muted)">no instalada</span>';
        const splitCount = Number(a.splitCount) || 1;
        const fmt = String(a.bundleFormat || "").toLowerCase();
        const isSplit = splitCount > 1 || (fmt && fmt !== "apk");
        const splitChip = isSplit
          ? ' <span class="ls-chip">' + esc(splitCount > 1 ? "Split (" + splitCount + " APKs)" : "Split (" + fmt.toUpperCase() + ")") + "</span>"
          : "";
        return "<tr><td><b>" + esc(a.label || a.name || pkg) + "</b>" + splitChip + "<br>" +
          '<span class="ls-apppkg">' + esc(pkg) + "</span></td>" +
          "<td>" + chipSt + "</td><td>" + enCel + "</td><td>" + chipHash + "</td><td>" + firm + "</td></tr>";
      }).join("") + "</tbody></table></div>" +
      '<p class="ls-hint" style="margin-top:12px">La Tienda es <b>global</b>: las apps y sus huellas ' +
      "se cargan una vez para toda la flota, desde Ajustes → Tienda en el panel. Lo que cambia por " +
      "celular es si esa app está permitida. «Actualizar desde la Tienda» instala en silencio la copia " +
      "cargada, solo si es más nueva que la del celular y está firmada igual.</p>";
  }

  $("c-tienda").addEventListener("click", (e) => {
    const b = e.target.closest("[data-tienda-upd]");
    if (!b) return;
    const pkg = b.dataset.tiendaUpd;
    pedirActualizacion(pkg, etiquetaApp(pkg), b, "hosted");
  });

  function pintarPedidos() {
    // Los pedidos de la Tienda Play (`store:"play"`) se resuelven en SU sección: aprobarlos acá los
    // permitiría en el Filtro de apps, que no es lo que se pidió (ver «Tienda Play»).
    const todos = campo("appRequests", {}) || {};
    const pedidos = {};
    Object.keys(todos).forEach((k) => { if (!todos[k] || todos[k].store !== "play") pedidos[k] = todos[k]; });
    if (!cambio("pedidos", pedidos)) return;
    const keys = Object.keys(pedidos);
    if (!keys.length) {
      $("c-pedidos").innerHTML = '<p class="ls-empty">Sin pedidos.</p>';
      return;
    }
    $("c-pedidos").innerHTML = keys.map((k) => {
      const p = pedidos[k] || {};
      const pkg = p.packageName || LS.keyPkg(k);
      return '<div class="ls-polrow"><label><b>' + esc(p.label || pkg) + "</b><br>" +
        '<span class="ls-apppkg">' + esc(pkg) + "</span> · " + esc(p.status || "pendiente") +
        "</label>" +
        '<span><button class="ls-btn ls-btn-sm" data-aprobar="' + esc(pkg) + '" data-key="' + esc(k) + '">Aprobar</button> ' +
        '<button class="ls-btn ls-btn-sm ls-btn-danger" data-rechazar="' + esc(k) + '">Rechazar</button></span></div>';
    }).join("");
  }

  $("c-pedidos").addEventListener("click", async (e) => {
    const ap = e.target.closest("[data-aprobar]");
    if (ap) {
      // Aprobar = permitir la app en este equipo + marcar el pedido como aprobado.
      const pkg = ap.dataset.aprobar;
      const key = ap.dataset.key || LS.pkgKey(pkg);
      try {
        await LS.db.ref("devices/" + deviceId + "/appRequests/" + key).update({
          status: "approved",
          resolvedAt: Date.now(),
          notified: false
        });
        await LS.db.ref("devices/" + deviceId + "/appPolicy/" + LS.pkgKey(pkg)).set("allow");
        await LS.sendCommand(deviceId, "SYNC_APP_REQUESTS", null, null, { nombre: nombreDispositivo() });
        if (campo("whitelistEnabled", false)) {
          await LS.sendCommand(deviceId, "SYNC_WHITELIST", null, null, { nombre: nombreDispositivo() });
          irA("whitelist");
        }
        LS.toast("Pedido aprobado.", "ok");
      } catch (err) {
        LS.toast("No se pudo aprobar: " + err.message, "error");
      }
      return;
    }
    const re = e.target.closest("[data-rechazar]");
    if (re) {
      re.disabled = true;
      try {
        await LS.db.ref("devices/" + deviceId + "/appRequests/" + re.dataset.rechazar).update({
          status: "rejected",
          resolvedAt: Date.now(),
          notified: false
        });
        await LS.sendCommand(deviceId, "SYNC_APP_REQUESTS", null, null, { nombre: nombreDispositivo() });
        LS.toast("Pedido rechazado y avisado al celular.", "ok");
      } catch (err) {
        LS.toast("No se pudo: " + err.message, "error");
      }
      re.disabled = false;
    }
  });

  /* ═════════════════════════════════════════════════════════════════════════
   * TIENDA PLAY (29/10/2026, B.101)
   *
   * Lo POR USUARIO de la Tienda Play. El catálogo (qué apps hay, en qué nivel, con qué
   * acceso y en qué estado) es GLOBAL y se edita en tienda.html; acá solo hay tres cosas
   * de ESTE celular:
   *
   *   1. El MODO: cerrada / kosher / trabajo / lite → comando SET_PLAY_STORE_MODE. Un perfil
   *      automático también lo fija (Nivel 1 → kosher, 2 → trabajo, 4 → lite mientras dura,
   *      5 → cerrada, 6 → lite); lo que se elija acá rige hasta que se aplique otro perfil.
   *   2. Las apps EXTRA de este celular (`devices/<id>/playStoreExtras`): se suman a las del
   *      modo sin importar el nivel y le ganan a la entrada global del mismo paquete.
   *   3. Los PEDIDOS de las apps «a pedido» (`devices/<id>/appRequests/*` con `store:"play"`).
   *      Aprobar uno = guardar un extra HABILITADO de esa app (TiendaLogic.approveRequest),
   *      nunca permitirla en el catálogo global ni en `allowedPackages`: sería habilitarla
   *      para toda la flota.
   *
   * La vista «Lo que ve este celular» se CALCULA en el panel con el mismo criterio que
   * `PlayStoreCatalog.listed` (TiendaLogic.listedFor, con su banco de pruebas) usando el
   * modo que el celular INFORMA (`info.playStore.mode`); no es lo que el celular tiene
   * "en este instante", y por eso lleva el aviso de cuándo leyó su catálogo.
   * ═══════════════════════════════════════════════════════════════════════ */
  const TL = window.TiendaLogic;
  const MODOS_TIENDA = [
    { id: "cerrada", nombre: "Cerrada", desc: "no hay tienda" },
    { id: "kosher", nombre: "Kosher", desc: "nivel 1" },
    { id: "trabajo", nombre: "Trabajo", desc: "niveles 1 y 2" },
    { id: "lite", nombre: "Lite", desc: "niveles 1, 2 y 3" }
  ];
  const ESTADOS_TIENDA = [["enabled", "Habilitada"], ["request", "A pedido"], ["blocked", "Bloqueada"]];
  const ACCESOS_TIENDA = [["full", "Completa"], ["noweb", "Sin web"], ["domains", "Dominios propios"]];

  /** El modo que INFORMA el celular (`info.playStore.mode`), o null si todavía no informó ninguno. */
  function modoTienda() {
    const ps = campo("playStore", null);
    return ps && typeof ps.mode === "string" ? TL.normalizeMode(ps.mode) : null;
  }
  const extrasGuardados = () => TL.rowsFromSaved(S.device.playStoreExtras, { extra: true });
  const extrasEnPantalla = () => S.tp.trabajo || extrasGuardados();
  const extrasSucios = () => !!S.tp.trabajo && TL.signature(S.tp.trabajo) !== TL.signature(extrasGuardados());

  /** El estado de la tienda que el celular publica en su nodo (`info.playStore`). */
  function infoTienda() {
    const ps = campo("playStore", null);
    return ps && typeof ps === "object" ? ps : {};
  }
  const listaDe = (x) => (Array.isArray(x) ? x : (x && typeof x === "object" ? Object.keys(x).map((k) => x[k]) : []));

  function pintarModoTienda() {
    const modo = modoTienda();
    const ps = infoTienda();
    if (!cambio("tp-modo", [modo, ps.updatedAt || 0, nombreDispositivo()])) return;
    const botones = MODOS_TIENDA.map((m) =>
      '<button data-tp-modo="' + m.id + '" class="' + (modo === m.id ? (m.id === "cerrada" ? "on-block" : "on-allow") : "") +
      '" title="' + esc(m.desc) + '">' + esc(m.nombre) + "</button>").join("");
    const actual = MODOS_TIENDA.find((m) => m.id === modo);
    const html =
      '<div class="ls-seg">' + botones + "</div>" +
      '<p class="ls-hint" style="margin:10px 0 0">' + (actual
        ? "Modo actual: <b>" + esc(actual.nombre) + "</b> (" + esc(actual.desc) + ")" +
          (ps.updatedAt ? " · el celular leyó su catálogo " + esc(LS.fecha(ps.updatedAt)) : "") + "."
        : "Este celular todavía no informó el modo de su Tienda Play (LockSuite anterior a la Tienda Play, " +
          "o no sincronizó desde que se actualizó).") + "</p>" +
      '<p class="ls-hint" style="margin:6px 0 0">Los perfiles automáticos (Niveles 1, 2, 4, 5 y 6) también fijan el modo: ' +
      "lo que elijas acá rige hasta que se aplique otro perfil. Cambiar el modo no desinstala nada; las apps que " +
      "dejen de estar ofrecidas se <b>pausan</b>.</p>";
    $("c-tp-modo").innerHTML = html;
    $("c-pol-tienda").innerHTML = "<h3>🛍️ Tienda Play</h3>" + html;
  }

  document.addEventListener("click", async (e) => {
    const b = e.target.closest("[data-tp-modo]");
    if (!b) return;
    const m = MODOS_TIENDA.find((x) => x.id === b.dataset.tpModo);
    if (!m) return;
    if (!confirm("¿Poner la Tienda Play de " + nombreDispositivo() + " en modo «" + m.nombre + "» (" + m.desc + ")?\n\n" +
      "Cambia lo que la tienda ofrece. Lo ya instalado no se desinstala: las apps que dejen de estar " +
      "ofrecidas se pausan, y vuelven solas si se vuelven a ofrecer.")) return;
    b.disabled = true;
    const r = await LS.sendCommand(deviceId, "SET_PLAY_STORE_MODE", null, { storeMode: m.id }, opc({ timeoutMs: 20000 }));
    b.disabled = false;
    LS.toast(...LS.resultado(r, "Modo de la Tienda Play cambiado a «" + m.nombre + "»."));
  });

  /* ── Lo que ve este celular ───────────────────────────────────────────── */
  function pintarVistaTienda() {
    const modo = modoTienda();
    const ps = infoTienda();
    const extras = extrasGuardados();
    if (!cambio("tp-vista", [modo, S.tpGlobal, extras, ps.installedByStore || null, ps.paused || null, S.installed,
      S.appPolicy, campo("whitelistEnabled", false)])) return;
    const cont = $("c-tp-vista");
    if (modo === null) {
      $("cnt-tp").textContent = "";
      cont.innerHTML = '<p class="ls-empty">Este celular todavía no informó el modo de su Tienda Play, así que no se puede calcular qué ve.</p>';
      return;
    }
    if (modo === "cerrada") {
      $("cnt-tp").textContent = "0";
      cont.innerHTML = '<p class="ls-empty">Tienda cerrada: este celular no tiene Tienda Play (tenga extras o no).</p>';
      return;
    }
    const lista = TL.listedFor(modo, S.tpGlobal, extras);
    const porLaTienda = new Set(listaDe(ps.installedByStore));
    const pausadas = new Set(listaDe(ps.paused));
    const instaladas = new Set(S.installed);
    const extraPkgs = new Set(extras.map((x) => x.pkg));
    // Lo que la lista blanca prohíbe NO se ofrece, aunque esté en el catálogo (igual que en el celular).
    const prohibida = (pkg) => estadoDe(pkg) === "block";
    const instalables = lista.filter((r) => r.status === "enabled" && !prohibida(r.pkg)).length;
    const pedibles = lista.filter((r) => r.status === "request" && !prohibida(r.pkg)).length;
    $("cnt-tp").textContent = String(instalables + pedibles);
    if (!lista.length) {
      cont.innerHTML = '<p class="ls-empty">Con el modo ' + esc(modo) + ' no hay ninguna app para mostrar. ' +
        'Cargalas en <a href="tienda.html" target="_blank" rel="noopener">Tienda Play ↗</a>.</p>';
      return;
    }
    cont.innerHTML =
      '<p class="ls-hint" style="margin:0 0 10px">Con el modo <b>' + esc(modo) + "</b> la tienda de este celular muestra <b>" +
      (instalables + pedibles) + "</b> apps: " + instalables + " para instalar y " + pedibles + " «a pedido».</p>" +
      '<div class="ls-tablewrap"><table class="ls-table"><thead><tr><th>App</th><th>En la tienda</th><th>Origen</th><th>Acceso</th><th>En el celular</th></tr></thead><tbody>' +
      lista.map((r) => {
        const bloqueaFiltro = prohibida(r.pkg);
        const enLaTienda = bloqueaFiltro
          ? '<span class="ls-chip bad" title="Está prohibida en Filtro de apps: la tienda no la ofrece">prohibida en el filtro</span>'
          : r.status === "enabled" ? '<span class="ls-chip ok">Instalar</span>' : '<span class="ls-chip warn">Pedir</span>';
        const origen = extraPkgs.has(r.pkg) ? '<span class="ls-chip warn">extra de este celular</span>' : '<span class="ls-chip">nivel ' + r.tier + "</span>";
        const acceso = r.access === "noweb" ? '<span class="ls-chip warn">sin web</span>'
          : r.access === "domains" ? '<span class="ls-chip warn">dominios propios</span>' : '<span class="ls-chip">completa</span>';
        const enCel = pausadas.has(r.pkg) ? '<span class="ls-chip warn">pausada</span>'
          : porLaTienda.has(r.pkg) ? '<span class="ls-chip ok">instalada por la tienda</span>'
          : instaladas.has(r.pkg) ? '<span class="ls-chip">instalada</span>'
          : '<span style="color:var(--text-muted)">no instalada</span>';
        return "<tr><td><b>" + esc(r.label) + '</b><br><span class="ls-apppkg">' + esc(r.pkg) + "</span></td><td>" +
          enLaTienda + "</td><td>" + origen + "</td><td>" + acceso + "</td><td>" + enCel + "</td></tr>";
      }).join("") + "</tbody></table></div>";
  }

  /* ── Apps extra de este celular ───────────────────────────────────────── */
  function pintarExtrasTienda() {
    const guardadas = extrasGuardados();
    const filas = extrasEnPantalla();
    const sucio = extrasSucios();
    const estado = $("c-tp-estado");
    $("c-tp-guardar").disabled = !sucio;
    $("c-tp-descartar").disabled = !sucio;
    estado.textContent = sucio ? "Hay cambios sin guardar." : "";
    if (!cambio("tp-extras", [guardadas, S.tp.trabajo, S.tpGlobal])) return;
    const cont = $("c-tp-extras");
    if (!filas.length) {
      cont.innerHTML = '<p class="ls-empty">Este celular no tiene apps extra.</p>';
      return;
    }
    cont.innerHTML = filas.map((r) => {
      const g = S.tpGlobal.find((x) => x.pkg === r.pkg);
      const chips = [];
      chips.push(g ? '<span class="ls-chip" title="Este extra reemplaza a la entrada del catálogo global">pisa la global (' +
        esc((ESTADOS_TIENDA.find((x) => x[0] === g.status) || ["", g.status])[1]) + ")</span>"
        : '<span class="ls-chip">no está en el catálogo global</span>');
      if (!guardadas.some((x) => x.pkg === r.pkg)) chips.push('<span class="ls-chip warn">sin guardar</span>');
      const opts = (lista, v) => lista.map((o) => '<option value="' + o[0] + '"' + (o[0] === v ? " selected" : "") + ">" + o[1] + "</option>").join("");
      return '<div class="ls-approw st-' + (r.status === "enabled" ? "allow" : r.status === "blocked" ? "block" : "req") + '" data-tp-pkg="' + esc(r.pkg) + '">' +
        '<div class="ls-apphead"><div class="ls-appgrow">' +
        '<div class="ls-appname">' + esc(r.label) + "</div>" +
        '<div class="ls-apppkg">' + esc(r.pkg) + "</div>" +
        '<div class="ls-chiprow">' + chips.join("") + "</div></div>" +
        '<select class="ls-select" data-tp-f="status" title="Estado en este celular">' + opts(ESTADOS_TIENDA, r.status) + "</select>" +
        '<select class="ls-select" data-tp-f="access" title="Acceso">' + opts(ACCESOS_TIENDA, r.access) + "</select>" +
        '<button class="ls-btn ls-btn-sm ls-btn-danger" data-tp-del="1">Eliminar</button></div>' +
        '<div class="ls-appbody"><div class="ls-row" style="align-items:flex-start; gap:12px; flex-wrap:wrap">' +
        '<div style="flex:1 1 220px"><div class="ls-domtitle">Nombre que ve el usuario</div>' +
        '<input class="ls-input" data-tp-f="label" maxlength="60" value="' + esc(r.label) + '" style="width:100%" /></div>' +
        (r.access === "domains"
          ? '<div style="flex:1 1 220px"><div class="ls-domtitle">Permitidos (uno por renglón)</div>' +
            '<textarea class="ls-input" data-tp-f="allow" rows="3" style="width:100%; font-family:monospace">' + esc(r.allow.join("\n")) + "</textarea></div>" +
            '<div style="flex:1 1 220px"><div class="ls-domtitle">Prohibidos (uno por renglón)</div>' +
            '<textarea class="ls-input" data-tp-f="block" rows="3" style="width:100%; font-family:monospace">' + esc(r.block.join("\n")) + "</textarea></div>"
          : "") +
        "</div></div></div>";
    }).join("");
  }

  /** Toda edición de los extras parte de una COPIA de lo guardado: el celular reescribe su nodo seguido. */
  function editarExtras(fn) {
    if (!S.tp.trabajo) {
      S.tp.trabajo = extrasGuardados().map((r) => Object.assign({}, r, { allow: r.allow.slice(), block: r.block.slice() }));
    }
    fn(S.tp.trabajo);
    pintarExtrasTienda();
  }

  $("c-tp-extras").addEventListener("change", (e) => {
    const campoEl = e.target.closest("[data-tp-f]");
    const fila = e.target.closest("[data-tp-pkg]");
    if (!campoEl || !fila) return;
    const pkg = fila.dataset.tpPkg;
    const f = campoEl.dataset.tpF;
    editarExtras((filas) => {
      const r = filas.find((x) => x.pkg === pkg);
      if (!r) return;
      if (f === "label") { r.label = TL.cleanLabel(campoEl.value, r.pkg); r.labelSet = true; }
      else if (f === "status") r.status = TL.parseStatus(campoEl.value) || r.status;
      else if (f === "access") r.access = TL.parseAccess(campoEl.value) || r.access;
      else if (f === "allow" || f === "block") {
        const res = TL.cleanDomains(TL.splitDomainText(campoEl.value));
        r[f] = res.domains;
        if (res.rejected.length) LS.toast("No se entendió como dominio: " + res.rejected.slice(0, 5).join(", ") + ". Se descartó.", "warn");
      }
    });
  });

  $("c-tp-extras").addEventListener("click", (e) => {
    const b = e.target.closest("[data-tp-del]");
    const fila = e.target.closest("[data-tp-pkg]");
    if (!b || !fila) return;
    editarExtras((filas) => {
      const i = filas.findIndex((x) => x.pkg === fila.dataset.tpPkg);
      if (i >= 0) filas.splice(i, 1);
    });
  });

  $("c-tp-agregar").addEventListener("click", () => {
    const pkg = $("c-tp-nuevo").value.trim();
    if (!pkg) return;
    if (!TL.isValidPackage(pkg)) { LS.toast("Ese no parece un nombre de paquete válido.", "error"); return; }
    if (TL.isNeverOffered(pkg)) { LS.toast("Esa app no se puede ofrecer en la tienda (es del sistema, de Google Play o de LockSuite).", "error"); return; }
    if (extrasEnPantalla().some((x) => x.pkg === pkg)) { LS.toast("Esa app ya está entre los extras.", "warn"); return; }
    const g = S.tpGlobal.find((x) => x.pkg === pkg);
    editarExtras((filas) => {
      // Si la app ya está en el catálogo global, el extra arranca copiándola (nombre, acceso, dominios): lo
      // único que se quiere cambiar casi siempre es el estado. Si no, entra habilitada con acceso completo.
      filas.push(TL.makeRow(g
        ? { pkg: pkg, label: g.label, labelSet: true, tier: 0, access: g.access, status: g.status === "blocked" ? "enabled" : g.status,
            allow: g.allow, block: g.block, iconUrl: g.iconUrl, origin: "new" }
        : { pkg: pkg, tier: 0, access: "full", status: "enabled", origin: "new" }));
      filas.sort(TL.byLabel);
    });
    $("c-tp-nuevo").value = "";
    if (!g) completarDesdePlay(pkg);
  });

  /**
   * Una app agregada solo por su paquete se llamaría «Music» (lo último del paquete). Se le pregunta a
   * Google Play —por la Cloud Function, igual que «Verificar en Play» de la pantalla global— su nombre
   * real y su ícono. Mejor esfuerzo: si falla, el nombre se escribe a mano. Nunca pisa un nombre que
   * alguien ya escribió (`labelSet`), y si entretanto se descartó la edición no hace nada.
   */
  async function completarDesdePlay(pkg) {
    try {
      const res = await LS.checkPlayApps([pkg]);
      const fila = S.tp.trabajo && S.tp.trabajo.find((x) => x.pkg === pkg);
      if (!fila) return;
      TL.applyPlayCheck([fila], res);
      pintarExtrasTienda();
    } catch (_) { /* sin Play el nombre se escribe a mano */ }
  }

  $("c-tp-descartar").addEventListener("click", () => {
    if (!confirm("¿Descartar los cambios de las apps extra sin guardar?")) return;
    S.tp.trabajo = null;
    pintarExtrasTienda();
  });

  $("c-tp-guardar").addEventListener("click", async function () {
    if (!extrasSucios()) return;
    const p = TL.buildPayload(S.tp.trabajo, { extra: true });
    if (p.problems.length) {
      const lista = p.problems.slice(0, 10).map((x) => "• " + x).join("\n") +
        (p.problems.length > 10 ? "\n… y " + (p.problems.length - 10) + " más" : "");
      if (!confirm("Antes de guardar:\n\n" + lista + "\n\n¿Guardar igual?")) return;
    }
    this.disabled = true;
    try {
      await LS.db.ref("devices/" + deviceId + "/playStoreExtras").set(Object.keys(p.apps).length ? p.apps : null);
    } catch (err) {
      LS.toast("No se pudo guardar: " + err.message, "error");
      this.disabled = false;
      return;
    }
    S.tp.trabajo = null;
    pintarExtrasTienda();
    const r = await LS.sendCommand(deviceId, "SYNC_PLAY_STORE", null, null, opc({ timeoutMs: 20000 }));
    LS.toast(...LS.resultado(r, "Guardado y aplicado en el celular."));
  });

  /* ── Pedidos de la Tienda Play ────────────────────────────────────────── */
  const esPedidoPlay = (p) => !!p && p.store === "play";

  function pintarPedidosTienda() {
    const todos = campo("appRequests", {}) || {};
    if (!cambio("tp-pedidos", [todos, S.tpGlobal])) return;
    const keys = Object.keys(todos).filter((k) => esPedidoPlay(todos[k]));
    if (!keys.length) {
      $("c-tp-pedidos").innerHTML = '<p class="ls-empty">Sin pedidos de la Tienda Play.</p>';
      return;
    }
    keys.sort((a, b) => (((todos[a] || {}).status === "pending" ? 0 : 1) - ((todos[b] || {}).status === "pending" ? 0 : 1)) ||
      (((todos[a] || {}).requestedAt || 0) - ((todos[b] || {}).requestedAt || 0)));
    $("c-tp-pedidos").innerHTML = keys.map((k) => {
      const p = todos[k] || {};
      const pkg = p.packageName || LS.keyPkg(k);
      const pendiente = (p.status || "pending") === "pending";
      const etiqueta = p.status === "approved" ? '<span class="ls-chip ok">aprobada</span>'
        : p.status === "rejected" ? '<span class="ls-chip bad">rechazada</span>' : '<span class="ls-chip warn">esperando</span>';
      const g = S.tpGlobal.find((x) => x.pkg === pkg);
      return '<div class="ls-polrow"><label><b>' + esc(p.label || pkg) + "</b> " + etiqueta + "<br>" +
        '<span class="ls-apppkg">' + esc(pkg) + "</span>" +
        (g ? "" : ' · <span style="color:var(--warning-yellow)">ya no está en el catálogo global</span>') +
        (p.requestedAt ? " · " + esc(LS.fecha(p.requestedAt)) : "") +
        (p.note ? '<br><i>«' + esc(p.note) + "»</i>" : "") + "</label>" +
        (pendiente
          ? '<span><button class="ls-btn ls-btn-sm" data-tp-aprobar="' + esc(k) + '">Aprobar</button> ' +
            '<button class="ls-btn ls-btn-sm ls-btn-danger" data-tp-rechazar="' + esc(k) + '">Rechazar</button></span>'
          : "") + "</div>";
    }).join("");
  }

  $("c-tp-pedidos").addEventListener("click", async (e) => {
    const ap = e.target.closest("[data-tp-aprobar]");
    const re = e.target.closest("[data-tp-rechazar]");
    const key = ap ? ap.dataset.tpAprobar : re ? re.dataset.tpRechazar : null;
    if (!key) return;
    const p = (campo("appRequests", {}) || {})[key];
    if (!esPedidoPlay(p)) return;
    const pkg = p.packageName || LS.keyPkg(key);
    const btn = ap || re;
    if (re) {
      btn.disabled = true;
      try {
        await LS.db.ref("devices/" + deviceId + "/appRequests/" + key).update({ status: "rejected", resolvedAt: Date.now(), notified: false });
        const r = await LS.sendCommand(deviceId, "SYNC_APP_REQUESTS", null, null, opc());
        LS.toast(...LS.resultado(r, "Pedido rechazado y avisado al celular."));
      } catch (err) { LS.toast("No se pudo: " + err.message, "error"); }
      btn.disabled = false;
      return;
    }
    if (extrasSucios()) {
      LS.toast("Hay cambios sin guardar en las apps extra: guardalos o descartalos antes de aprobar un pedido.", "warn");
      return;
    }
    const g = S.tpGlobal.find((x) => x.pkg === pkg);
    if (g && g.status === "blocked" &&
      !confirm("«" + (p.label || pkg) + "» está BLOQUEADA en el catálogo global. Aprobarla la habilita solo para " + nombreDispositivo() + ". ¿Seguir?")) return;
    const filas = TL.approveRequest(extrasGuardados(), S.tpGlobal, pkg, p.label);
    const pay = TL.buildPayload(filas, { extra: true });
    if (!pay.apps[LS.pkgKey(pkg)]) {
      LS.toast("No se pudo aprobar: " + (pay.problems[0] || "paquete inválido") + " (el pedido queda como estaba).", "error");
      return;
    }
    btn.disabled = true;
    try {
      // Primero el extra (que es lo que hace instalable la app) y recién después se marca el pedido:
      // si esto falla, el pedido sigue pendiente y no queda "aprobado" sin efecto.
      await LS.db.ref("devices/" + deviceId + "/playStoreExtras").set(pay.apps);
      await LS.db.ref("devices/" + deviceId + "/appRequests/" + key).update({ status: "approved", resolvedAt: Date.now(), notified: false });
      const r1 = await LS.sendCommand(deviceId, "SYNC_PLAY_STORE", null, null, opc({ timeoutMs: 20000 }));
      const r2 = await LS.sendCommand(deviceId, "SYNC_APP_REQUESTS", null, null, opc());
      const ok = r1.ok && r2.ok && !r1.pendiente && !r2.pendiente;
      LS.toast(ok ? "«" + (p.label || pkg) + "» aprobada para " + nombreDispositivo() + "."
        : "Aprobada y guardada. El celular todavía no confirmó: la aplica cuando se conecte. " +
          (!r1.ok ? (r1.reason || r1.status) : !r2.ok ? (r2.reason || r2.status) : ""), ok ? "ok" : "warn");
    } catch (err) {
      LS.toast("No se pudo aprobar: " + err.message, "error");
    }
    btn.disabled = false;
  });

  function pintarTiendaPlay() {
    pintarModoTienda();
    pintarVistaTienda();
    pintarExtrasTienda();
    pintarPedidosTienda();
  }

  /* ═════════════════════════════════════════════════════════════════════════
   * ACCIONES
   * ═══════════════════════════════════════════════════════════════════════ */
  /**
   * ⚠️ CADA COMANDO DE ESTA LISTA TIENE QUE EXISTIR EN LOS DOS LADOS: en el `when`
   * de `CommandProcessor` (el celular) y en `ALLOWED_COMMANDS` (la Cloud
   * Function). Lo verifica `tools/check_panel_commands.py`, y no es un trámite:
   * el modo de falla es MUDO. Un comando que la Function permite y el celular no
   * matchea sale, llega, y el panel muestra el tilde verde igual.
   *
   * Esta lista ya cazó dos: `REAPPLY_RESTRICTIONS` no existe en ningún lado, y
   * `HEAL_VPN` existe pero es una acción INTERNA del servicio de VPN
   * (`KosherVpnService`), no un comando FCM — o sea que el botón "Reparar el túnel"
   * habría sido un botón que no hace nada y contesta que sí. Se sacaron los dos.
   * Si algún día se quiere el de reparar el túnel, hay que agregarlo al `when` del
   * celular primero.
   */
  const ACCIONES = [
    ["SYNC_WHITELIST", "Sincronizar apps y dominios", false],
    ["SYNC_APP_REQUESTS", "Sincronizar pedidos de apps", false],
    ["SYNC_PLAY_STORE", "Sincronizar la Tienda Play", false],
    ["UPDATE_LOCKSUITE", "Actualizar LockSuite (OTA)", false],
    ["UPDATE_LOCKSUITE_BETA", "Actualizar a Beta (OTA)", true],
    ["SYNC_HAGEZI_LISTS", "Actualizar listas HaGeZi", false],
    ["LOCK_DEVICE", "Bloquear la pantalla ahora", false],
    ["UNSUSPEND_ALL_APPS", "Desbloquear todas las apps", true],
    ["CLEAR_WHITELIST_AUDIT", "Borrar el registro de dominios afuera", true]
  ];

  function pintarAcciones() {
    const tienePin = !!(campo("hasPinConfigured", false) || (campo("pinHash", "") && campo("pinSalt", "")));
    const uid = LS.auth.currentUser ? LS.auth.currentUser.uid : "";
    const confianza = !!((campo("trustedAdmins", {}) || {})[uid]);
    const suspendido = campo("locksuiteSuspended", false) === true;
    // Último motivo por el que el celular no pudo publicar su PIN en la nube (B.104). Lo escribe
    // el propio celular; vacío si nunca falló o si ya lo publicó.
    const errPin = String(campo("pinPublishError", "") || "");
    if (!cambio("acciones", [tienePin, confianza, suspendido, errPin])) return;

    $("c-acciones").innerHTML = ACCIONES.map(([cmd, txt]) =>
      '<button class="ls-btn" data-cmd="' + cmd + '">' + esc(txt) + "</button>").join("") +
      '<button class="ls-btn" id="c-relink">Re-vincular canal de comandos</button>';

    // 1/11/2026 (B.104): antes decía «todavía no configuró un PIN», y casi siempre era mentira: el
    // celular SÍ tenía PIN, lo que faltaba era que se lo avisara a la nube (su única escritura
    // había caído). Ahora lo dice como es, con el motivo del último intento si el celular lo anotó.
    $("c-pin-estado").textContent = !tienePin
      ? "⚠️ La nube todavía no tiene el PIN de administrador de este celular. Si ya lo configuró, " +
        "lo publica solo en cuanto tenga internet (unos minutos); si tiene una versión vieja de LockSuite, " +
        "actualizala desde acá (no pide PIN)." +
        (errPin ? " Último intento fallido del celular: " + errPin + "." : "")
      : confianza
        ? "🔓 Este celular te tiene como administrador de confianza: no te pide el PIN para las acciones críticas."
        : "🔒 Las acciones críticas piden el PIN de este celular.";
    $("c-pin-olvidar").classList.toggle("hidden", !tienePin);

    // Dos grupos distintos a propósito: lo que actúa SOBRE EL TELÉFONO (quitar
    // restricciones / borrar LockSuite) y lo que actúa SOBRE EL PANEL (archivar /
    // eliminar de la lista). Antes "Eliminar el dispositivo" solo lo sacaba del panel
    // y se confundía con "borrar del celular"; ahora cada botón dice sobre qué actúa.
    $("c-peligro").innerHTML =
      (suspendido
        ? '<button class="ls-btn ls-btn-primary" data-cmd="RESUME_LOCKSUITE">▶️ Reanudar LockSuite (volver a aplicar todo)</button>'
        : '<button class="ls-btn" id="c-quitar-restric" title="Suspende LockSuite: el equipo queda como si no lo tuviera, pero se puede reanudar">🧹 Quitar todas las restricciones del celular</button>' +
          '<button class="ls-btn" data-cmd="RESUME_LOCKSUITE" title="Por si quedó suspendido y el panel no se enteró">Reanudar LockSuite</button>') +
      '<button class="ls-btn ls-btn-danger" id="c-borrar-celu" title="Libera el equipo y desinstala LockSuite del teléfono. Irreversible.">📵 Borrar LockSuite del celular</button>' +
      '<button class="ls-btn" id="c-archivar" title="Solo lo saca del panel; no toca el teléfono">📦 Archivar (solo saca del panel)</button>' +
      '<button class="ls-btn ls-btn-danger" id="c-eliminar" title="Solo borra sus datos del panel; no toca el teléfono">🗑️ Eliminar del panel</button>';
  }

  $("c-acciones").addEventListener("click", async (e) => {
    if (e.target.id === "c-relink") {
      if (!confirm("¿Re-vincular el canal de comandos?\n\nSe borra el secreto guardado en el " +
        "servidor para que el celular lo vuelva a escribir. Es lo que arregla que el equipo " +
        "reciba los comandos y no los aplique nunca.")) return;
      try {
        await LS.db.ref("deviceSecrets/" + deviceId + "/commandSecret").remove();
        await LS.db.ref("devices/" + deviceId).update({
          commandSecretMismatch: null,
          "info/commandSecretMismatch": null
        });
        LS.toast("Listo. El celular va a reescribir el secreto en su próxima sincronización.", "ok");
      } catch (err) { LS.toast("No se pudo: " + err.message, "error"); }
      return;
    }
    const b = e.target.closest("[data-cmd]");
    if (!b) return;
    const def = ACCIONES.find((a) => a[0] === b.dataset.cmd);
    if (def && def[2] && !confirm("¿" + def[1] + "?")) return;
    b.disabled = true;
    const r = await LS.sendCommand(deviceId, b.dataset.cmd, null, null,
      { nombre: nombreDispositivo(), timeoutMs: (b.dataset.cmd === "UPDATE_LOCKSUITE" || b.dataset.cmd === "UPDATE_LOCKSUITE_BETA") ? 120000 : 15000 });
    b.disabled = false;
    LS.toast(...LS.resultado(r, "Listo."));
  });

  $("c-peligro").addEventListener("click", async (e) => {
    if (e.target.id === "c-archivar") { archivar(e.target); return; }
    if (e.target.id === "c-eliminar") { eliminar(e.target); return; }
    if (e.target.id === "c-quitar-restric") { quitarRestricciones(e.target); return; }
    if (e.target.id === "c-borrar-celu") { borrarDelCelular(e.target); return; }
    const b = e.target.closest("[data-cmd]");
    if (!b) return;
    b.disabled = true;
    const r = await LS.sendCommand(deviceId, b.dataset.cmd, null, null, { nombre: nombreDispositivo() });
    b.disabled = false;
    LS.toast(...LS.resultado(r, "Listo."));
  });

  /** Quita TODAS las restricciones del teléfono de forma REVERSIBLE: manda
   *  SUSPEND_LOCKSUITE, que levanta las protecciones y desbloquea todas las apps. Con
   *  «Reanudar LockSuite» vuelve todo. Pide el PIN del equipo (lo hace LS.sendCommand
   *  solo). No toca el panel: LockSuite sigue instalado. */
  async function quitarRestricciones(boton) {
    const n = nombreDispositivo();
    if (!confirm("¿Quitar TODAS las restricciones de «" + n + "»?\n\n" +
      "El celular queda como si no tuviera LockSuite: se desbloquean todas las apps y " +
      "se levantan todas las protecciones (incluida la que impide desinstalar).\n\n" +
      "Es REVERSIBLE: con «Reanudar LockSuite» vuelve todo. LockSuite sigue instalado.")) return;
    boton.disabled = true;
    const r = await LS.sendCommand(deviceId, "SUSPEND_LOCKSUITE", null, null, { nombre: n });
    boton.disabled = false;
    LS.toast(...LS.resultado(r, "Listo: el celular quedó sin restricciones. Con «Reanudar» vuelve todo."));
  }

  /** Borra LockSuite del teléfono: libera el equipo del todo (quita Device Owner,
   *  levanta restricciones, desbloquea apps) y abre el pedido de desinstalación EN EL
   *  EQUIPO. Irreversible; pide el PIN (lo hace LS.sendCommand). NO saca el equipo del
   *  panel: para eso está «Eliminar del panel». */
  async function borrarDelCelular(boton) {
    const n = nombreDispositivo();
    if (!confirm("📵 ¿Borrar LockSuite del celular «" + n + "»?\n\n" +
      "Esto actúa SOBRE EL TELÉFONO, no sobre el panel:\n" +
      "• Levanta todas las restricciones y desbloquea todas las apps.\n" +
      "• Quita a LockSuite como administrador del equipo (Device Owner).\n" +
      "• Abre en el teléfono el pedido para desinstalar la app.\n\n" +
      "No se puede deshacer: para volver a controlarlo habría que darlo de alta de cero.")) return;
    if (!confirm("¿Seguro? Confirmá que querés liberar y desinstalar LockSuite de «" + n + "».\n\n" +
      "El equipo NO se saca del panel (para eso está «Eliminar del panel»); va a aparecer " +
      "desconectado cuando la app ya no esté.")) return;
    boton.disabled = true;
    const r = await LS.sendCommand(deviceId, "UNINSTALL_LOCKSUITE", null, null,
      { nombre: n, timeoutMs: 20000 });
    boton.disabled = false;
    // El equipo confirma "applied" apenas acepta la orden (después se libera y ya no
    // puede reportar). Un "pendiente" acá es normal si está dormido o sin red.
    if (r.ok && !r.pendiente) {
      LS.toast("📵 «" + n + "» se está liberando. En el teléfono aparece el pedido para " +
        "desinstalar LockSuite: hay que tocar «Desinstalar» ahí para terminar.", "ok");
    } else {
      LS.toast(...LS.resultado(r, "Pedido enviado."));
    }
  }

  /** Lo mismo que «Archivar» de la vista rápida: copia a archivedDevices y saca de devices. */
  async function archivar(boton) {
    if (!confirm("¿Archivar «" + nombreDispositivo() + "»?\n\nDesaparece del panel, pero sus datos se " +
      "conservan en la base (archivedDevices) y se puede restaurar.")) return;
    boton.disabled = true;
    try {
      const [snap, appsSnap] = await Promise.all([
        LS.db.ref("devices/" + deviceId).once("value"),
        LS.db.ref("deviceApps/" + deviceId).once("value"),
      ]);
      const data = snap.val();
      if (data) {
        // La lista de apps vive aparte (`deviceApps/<id>`): se guarda con el archivado, que es de donde
        // la toma «Restaurar», y se borra de ahí. Igual que en la vista rápida (app.js).
        if (!data.apps && appsSnap.val()) data.apps = appsSnap.val();
        data._archivedAt = new Date().toISOString();
        await LS.db.ref("archivedDevices/" + deviceId).set(data);
      }
      S.ui.cerrado = true;
      await LS.db.ref("devices/" + deviceId).remove();
      await LS.db.ref("deviceApps/" + deviceId).remove().catch(() => {});
      cerrarFicha("📦 «" + nombreDispositivo() + "» quedó archivado.");
    } catch (err) {
      S.ui.cerrado = false;
      LS.toast("No se pudo archivar: " + err.message, "error");
      boton.disabled = false;
    }
  }

  async function eliminar(boton) {
    const n = nombreDispositivo();
    if (!confirm("⚠️ ¿Eliminar «" + n + "» DEL PANEL para siempre?\n\n" +
      "Se borran sus datos del panel y no se puede deshacer. NO toca el teléfono: LockSuite sigue " +
      "instalado y controlándolo. Para sacar LockSuite del equipo, usá «Borrar LockSuite del celular».")) return;
    if (!confirm("¿Confirmás que querés eliminar «" + n + "» del panel de forma irreversible?")) return;
    boton.disabled = true;
    try {
      S.ui.cerrado = true;
      await LS.db.ref("devices/" + deviceId).remove();
      await LS.db.ref("deviceApps/" + deviceId).remove().catch(() => {});
      await LS.db.ref("deviceSecrets/" + deviceId).remove().catch(() => {});
      await LS.db.ref("deviceDiag/" + deviceId).remove().catch(() => {});
      await LS.db.ref("deviceClaims/" + deviceId).remove().catch(() => {});
      await LS.db.ref("deviceWhitelists/" + deviceId).remove().catch(() => {});
      await LS.db.ref("deviceWhitelistBackups/" + deviceId).remove().catch(() => {});
      cerrarFicha("🗑️ «" + n + "» quedó eliminado.");
    } catch (err) {
      S.ui.cerrado = false;
      LS.toast("No se pudo eliminar: " + err.message, "error");
      boton.disabled = false;
    }
  }

  function cerrarFicha(texto) {
    window.onbeforeunload = null;
    S.pendPol = {};
    document.body.innerHTML =
      '<div style="max-width:520px;margin:15vh auto;text-align:center;padding:0 20px">' +
      '<h2 style="color:var(--text-light)">' + esc(texto) + "</h2>" +
      '<p><a class="ls-btn ls-btn-primary" href="index.html">Volver al panel</a></p></div>';
  }

  $("c-pin-btn").addEventListener("click", async function () {
    const v = $("c-pin-nuevo").value.trim();
    if (!/^\d{4,16}$/.test(v)) { LS.toast("El PIN tiene que ser de 4 a 16 dígitos.", "error"); return; }
    if (!confirm("¿Cambiar el PIN de administrador de " + nombreDispositivo() + "?")) return;
    this.disabled = true;
    const r = await LS.sendCommand(deviceId, "CHANGE_PIN", null, { newPin: v },
      { nombre: nombreDispositivo() });
    this.disabled = false;
    if (r.ok) { $("c-pin-nuevo").value = ""; LS.pins[deviceId] = v; LS.toast(...LS.resultado(r, "PIN cambiado.")); }
    else LS.toast("No se pudo: " + (r.reason || r.status), "error");
  });

  // B.98: "Olvidar confianza del PIN" estaba solo en la vista rápida. Es un borrado
  // directo en la base, sin comando: el que confía es el servidor, no el celular.
  $("c-pin-olvidar").addEventListener("click", async function () {
    const uid = LS.auth.currentUser && LS.auth.currentUser.uid;
    if (!uid) return;
    this.disabled = true;
    try {
      await LS.db.ref("devices/" + deviceId + "/trustedAdmins/" + uid).remove();
      await LS.db.ref("devices/" + deviceId + "/info/trustedAdmins/" + uid).remove();
      delete LS.pins[deviceId];
      LS.toast("Listo: la próxima acción crítica va a pedir el PIN.", "ok");
    } catch (err) {
      LS.toast("No se pudo: " + err.message, "error");
    }
    this.disabled = false;
  });

  /* ═════════════════════════════════════════════════════════════════════════
   * DIAGNÓSTICO (B.98)
   * ═══════════════════════════════════════════════════════════════════════ */
  /** Nodos grandes que ya se muestran en su sección: en la tabla van resumidos. */
  const NODOS_GRANDES = new Set(["apps", "info", "appPolicy", "commandAcks", "pendingCommands",
    "whitelistAudit", "embeddedBrowserAudit", "layer3Audit", "dnsRules", "updateFlowSteps",
    "appRequests", "trustedAdmins", "installedApps"]);

  /**
   * Campos que no se muestran enteros ni acá ni en el JSON: el token de FCM y restos de
   * PIN de versiones viejas (hoy el PIN vive en deviceSecrets). Con el final alcanza para
   * comparar dos valores sin que la pantalla los exponga enteros.
   */
  const CAMPO_SENSIBLE = /^(fcmToken|token|commandSecret|secret|pinHash|pinSalt|password)$/i;
  function enmascarar(v) {
    const t = String(v);
    return t.length <= 8 ? "••••" : "••••" + t.slice(-6) + " (" + t.length + " caracteres)";
  }
  function jsonSeguro(d) {
    return JSON.stringify(d, (k, v) => (k && CAMPO_SENSIBLE.test(k) && (typeof v === "string" || typeof v === "number")) ? enmascarar(v) : v, 2);
  }

  function valorLegible(v, clave) {
    if (v === null || v === undefined) return "—";
    if (clave && CAMPO_SENSIBLE.test(clave) && typeof v !== "object") return enmascarar(v);
    if (typeof v === "object") {
      const n = Object.keys(v).length;
      return Array.isArray(v) ? "[" + n + (n === 1 ? " elemento]" : " elementos]") : "{" + n + (n === 1 ? " clave}" : " claves}");
    }
    if (typeof v === "number" && v > 1500000000000 && v < 4102444800000) return v + "  (" + LS.fecha(v) + ")";
    return String(v);
  }

  function pintarDiagnostico() {
    const d = S.device || {};
    const acks = campo("commandAcks", {}) || {};
    const pend = campo("pendingCommands", {}) || {};
    const q = ($("c-diag-buscar").value || "").trim().toLowerCase();
    if (!cambio("diag", [d, q])) return;

    // Comandos recientes
    const lista = Object.keys(acks).map((k) => Object.assign({ id: k }, acks[k] || {}))
      .sort((a, b) => (b.timestamp || 0) - (a.timestamp || 0)).slice(0, 25);
    const chipAck = (s) => s === "applied" ? '<span class="ls-chip ok">aplicado</span>'
      : s === "sent" ? '<span class="ls-chip">enviado</span>'
      : s === "queued" ? '<span class="ls-chip warn">en el buzón</span>'
      : '<span class="ls-chip bad">' + esc(s || "?") + "</span>";
    $("c-diag-acks").innerHTML = lista.length
      ? '<div class="ls-tablewrap"><table class="ls-table"><thead><tr><th>Cuándo</th><th>Comando</th><th>Resultado</th><th>Motivo</th></tr></thead><tbody>' +
        lista.map((a) => "<tr><td>" + esc(LS.fecha(a.timestamp)) + '</td><td style="font-family:monospace">' + esc(a.command || "?") +
          "</td><td>" + chipAck(a.status) + "</td><td>" + esc(a.reason || "") + "</td></tr>").join("") +
        "</tbody></table></div>"
      : '<p class="ls-empty">Sin comandos registrados.</p>';

    // Buzón
    const enBuzon = Object.keys(pend).map((k) => Object.assign({ id: k }, pend[k] || {}))
      .sort((a, b) => (a.queuedAt || 0) - (b.queuedAt || 0));
    $("c-diag-buzon").innerHTML = enBuzon.length
      ? '<div class="ls-tablewrap"><table class="ls-table"><thead><tr><th>Comando</th><th>Encolado</th><th>Vence</th></tr></thead><tbody>' +
        enBuzon.map((p) => '<tr><td style="font-family:monospace">' + esc((p.data && p.data.command) || p.family || "?") +
          (p.data && p.data.packages ? " · " + esc(p.data.packages) : "") + "</td><td>" + esc(LS.fecha(p.queuedAt)) +
          "</td><td>" + esc(LS.fecha(p.expiresAt)) + "</td></tr>").join("") + "</tbody></table></div>"
      : '<p class="ls-empty">Vacío: el celular levantó todo lo que se le mandó.</p>';

    // Todos los campos (arriba y en info, sin repetir)
    // Los nodos grandes (NODOS_GRANDES) salen resumidos ("{N claves}"): su contenido
    // ya se ve en su sección, y entero en el JSON de abajo.
    const filas = {};
    const sumar = (obj) => {
      Object.keys(obj || {}).forEach((k) => {
        if (k === "info" || filas[k] !== undefined) return;
        filas[k] = valorLegible(obj[k], k);
      });
    };
    sumar(d);
    sumar(d.info || {});
    let claves = Object.keys(filas).sort((a, b) => a.localeCompare(b));
    if (q) claves = claves.filter((k) => k.toLowerCase().includes(q) || String(filas[k]).toLowerCase().includes(q));
    $("c-diag-campos").innerHTML = claves.length
      ? '<div class="ls-tablewrap ls-diagtable"><table class="ls-table"><tbody>' +
        claves.map((k) => '<tr><td style="font-family:monospace; white-space:nowrap">' + esc(k) + '</td><td style="word-break:break-word">' +
          esc(filas[k]) + "</td></tr>").join("") + "</tbody></table></div>"
      : '<p class="ls-empty">Nada coincide.</p>';

    if ($("c-diag-json-box").open) $("c-diag-json").textContent = jsonSeguro(d);
  }

  $("c-diag-buscar").addEventListener("input", pintarDiagnostico);
  $("c-diag-json-box").addEventListener("toggle", function () {
    if (this.open) $("c-diag-json").textContent = jsonSeguro(S.device || {});
  });
  $("c-diag-copiar").addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(jsonSeguro(S.device || {}));
      LS.toast("Copiado.", "ok");
    } catch (e) {
      LS.toast("El navegador no dejó copiar: seleccioná el texto a mano.", "warn");
    }
  });

  /* ═════════════════════════════════════════════════════════════════════════
   * PINTAR TODO / SUSCRIPCIONES
   * ═══════════════════════════════════════════════════════════════════════ */
  /**
   * Dibuja una parte de la ficha sin dejar que su error frene a las demás (30/12/2026, B.173).
   *
   * Los pintores se llaman en fila: hasta hoy, una excepción en uno cortaba todos los que venían
   * detrás. Fue lo que pasó con «Actualizar apps» (llamaba a una función que no existía): además de
   * quedar vacía esa lista, DNS, Tienda, Pedidos, Acciones y Diagnóstico no se dibujaban hasta el
   * latido siguiente. El error se escribe en la consola, y las pruebas de tools/panel_render fallan
   * con cualquier error de consola: no queda tapado.
   */
  function dibujar(pintor) {
    try { pintor(); }
    catch (e) { console.error("ficha: no se pudo dibujar " + (pintor.name || "una parte") + ":", e); }
  }

  const PINTORES = [
    pintarResumen,
    pintarSwitchListaBlanca,
    function pintarListaBlancaPropia() {
      if (window.LSWhitelistUI) window.LSWhitelistUI.updateDevice(S.device, S.instaladas, nombreDispositivo());
    },
    pintarIab, pintarPoliticas, pintarEspeciales, pintarPerfiles, pintarGracia, pintarTempInstall,
    pintarPresets, pintarPlayStore, pintarInstalacionRemota, pintarInstaladas, pintarBloqApps,
    pintarAllowlist, pintarActualizaciones, pintarListaActualizar, pintarDns, pintarTienda,
    pintarPedidos, pintarTiendaPlay, pintarAcciones, pintarDiagnostico, pintarCarrito
  ];

  function pintarTodo() {
    if (S.ui.cerrado) return;
    PINTORES.forEach(dibujar);
  }

  pintarRutaElegida();

  LS.requireAuth(function () {
    if (window.LSWhitelistUI) {
      window.LSWhitelistUI.init(deviceId, (extra) => Object.assign({ nombre: nombreDispositivo() }, extra || {}));
    }

    LS.db.ref("devices/" + deviceId).on("value", (snap) => {
      if (S.ui.cerrado) return;
      const v = snap.val();
      if (!v) {
        // Lo archivó o eliminó otra pestaña (o la vista rápida): se dice, no se dibuja vacío.
        cerrarFicha("Este celular ya no está en el panel (lo archivaron o lo eliminaron).");
        S.ui.cerrado = true;
        return;
      }
      S.device = v;
      S.appPolicy = S.device.appPolicy || {};
      leerInstaladas();
      pintarTodo();
    }, (err) => {
      LS.toast("No se pudo leer el celular: " + err.message, "error");
    });

    LS.db.ref("deviceApps/" + deviceId).on("value", (snap) => {
      if (S.ui.cerrado) return;
      S.deviceApps = snap.val() || null;
      leerInstaladas();
      pintarTodo();
    });

    LS.db.ref("storeApps").on("value", (snap) => {
      S.storeApps = snap.val() || {};
      [pintarTienda, pintarListaActualizar, pintarInstalacionRemota].forEach(dibujar);
    });
    LS.db.ref("auroraStore/packages").on("value", (snap) => {
      S.auroraPackages = snap.val() || {};
      pintarInstalacionRemota();
    });
    LS.db.ref("presets").on("value", (snap) => {
      S.presets = snap.val() || {};
      pintarPresets();
    });
    // Tienda Play (B.101): el catálogo global, para calcular qué ve este celular y aprobar pedidos.
    LS.db.ref("globalSettings/playStore/apps").on("value", (snap) => {
      S.tpGlobal = TL.rowsFromSaved(snap.val());
      [pintarTiendaPlay, pintarBloqApps].forEach(dibujar);
    });
  });
})();
