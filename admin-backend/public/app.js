const auth = firebase.auth(),
    database = firebase.database(),
    functionsRef = firebase.functions(),
    loginScreen = document.getElementById("login-screen"),
    dashboardScreen = document.getElementById("dashboard-screen"),
    emailInput = document.getElementById("email-input"),
    passwordInput = document.getElementById("password-input"),
    loginButton = document.getElementById("login-button"),
    googleLoginButton = document.getElementById("google-login-button"),
    loginError = document.getElementById("login-error"),
    logoutButton = document.getElementById("logout-button"),
    refreshButton = document.getElementById("refresh-button"),
    devicesContainer = document.getElementById("devices-container"),
    globalError = document.getElementById("global-error"),
    cardTemplate = document.getElementById("device-card-template"),
    sidebar = document.getElementById("device-sidebar"),
    sidebarCloseBtn = document.getElementById("sidebar-close-btn"),
    sidebarDeviceName = document.getElementById("sidebar-device-name"),
    sidebarDeviceId = document.getElementById("sidebar-device-id"),
    sidebarDeviceVersion = document.getElementById("sidebar-device-version"),
    sidebarTabButtons = document.querySelectorAll(".sidebar-tabs .tab-btn"),
    sidebarTabPanels = document.querySelectorAll(".tab-panel"),
    deviceNameInput = document.getElementById("device-name-input"),
    saveNameBtn = document.getElementById("save-name-btn"),
    sidebarAppsList = document.getElementById("sidebar-apps-list"),
    appSearchInput = document.getElementById("app-search-input"),
    sidebarAllowlistInput = document.getElementById("sidebar-allowlist-input"),
    sidebarAllowlistBtn = document.getElementById("sidebar-allowlist-btn"),
    sidebarLockBtn = document.getElementById("sidebar-lock-btn"),
    sidebarUnsuspendAllBtn = document.getElementById("sidebar-unsuspend-all-btn"),
    sidebarTrustStatus = document.getElementById("sidebar-trust-status"),
    sidebarForgetPinBtn = document.getElementById("sidebar-forget-pin-btn"),
    sidebarArchiveBtn = document.getElementById("sidebar-archive-btn"),
    sidebarDeleteBtn = document.getElementById("sidebar-delete-btn"),
    sidebarStatusMsg = document.getElementById("sidebar-status-msg"),
    playstoreHidden = document.getElementById("playstore-hidden"),
    playstoreSuspended = document.getElementById("playstore-suspended"),
    pinModal = document.getElementById("pin-modal"),
    pinModalDeviceName = document.querySelector(".modal-device-name"),
    pinModalInput = document.getElementById("pin-modal-input"),
    pinModalRemember = document.getElementById("pin-modal-remember"),
    pinModalError = document.getElementById("pin-modal-error"),
    pinModalCancel = document.getElementById("pin-modal-cancel"),
    pinModalConfirm = document.getElementById("pin-modal-confirm"),
    sidebarNewPinInput = document.getElementById("sidebar-new-pin-input"),
    sidebarChangePinBtn = document.getElementById("sidebar-change-pin-btn"),
    sidebarUpdateLocksuiteBtn = document.getElementById("sidebar-update-locksuite-btn"),
    sidebarUpdateLocksuiteBetaBtn = document.getElementById("sidebar-update-locksuite-beta-btn"),
    globalUpdateLocksuiteBtn = document.getElementById("global-update-locksuite-btn");
let selectedDeviceId = null,
    currentDevicesData = {},
    activeTabId = "panel-policies",
    devicesListener = null,
    verifiedDevicePins = {},
    verifiedDevicePinHashes = {};

function field(device, key, fallback = null) {
    if (device && device[key] !== undefined && device[key] !== null) return device[key];
    if (device && device.info && device.info[key] !== undefined && device.info[key] !== null) {
        return device.info[key];
    }
    return fallback;
}

let deviceAppsCache = {};
let activeDeviceAppsId = null;
let activeDeviceAppsRef = null;
let activeDeviceAppsCb = null;

function subscribeDeviceApps(deviceId) {
    if (!deviceId) return;
    if (activeDeviceAppsId === deviceId && activeDeviceAppsRef) return;
    unsubscribeDeviceApps();
    activeDeviceAppsId = deviceId;
    activeDeviceAppsRef = database.ref(`deviceApps/${deviceId}`);
    activeDeviceAppsCb = activeDeviceAppsRef.on("value", snap => {
        deviceAppsCache[deviceId] = snap.val() || {};
        if (selectedDeviceId === deviceId && currentDevicesData[deviceId]) {
            updateSidebarUI(deviceId, currentDevicesData[deviceId]);
        }
        if (activeUpdateModalDeviceId === deviceId) {
            renderAppsUpdateModalList(appsOf(currentDevicesData[deviceId] || {}, deviceId));
        }
    });
}

function unsubscribeDeviceApps() {
    if (activeDeviceAppsRef && activeDeviceAppsCb) {
        activeDeviceAppsRef.off("value", activeDeviceAppsCb);
    }
    activeDeviceAppsId = null;
    activeDeviceAppsRef = null;
    activeDeviceAppsCb = null;
}

function appsOf(device, deviceId = selectedDeviceId) {
    const legacy = field(device, "apps", null);
    if (legacy && typeof legacy === "object" && Object.keys(legacy).length > 0) return legacy;
    const separated = deviceId && deviceAppsCache[deviceId];
    return separated && typeof separated === "object" ? separated : {};
}

function arrayOrCsv(value) {
    if (Array.isArray(value)) return value.join(", ");
    return value || "";
}

let groupsListener = null,
    allowedPackagesListener = null,
    storeAppsListener = null;

function startRealtimeSync() {
    devicesListener && database.ref("devices").off("value", devicesListener), devicesListener = database.ref("devices").on("value", e => {
        const t = e.val() || {};
        currentDevicesData = t, renderDevicesList(t);
        // 22/9/2026 — antes la barra lateral se redibujaba con el latido de CUALQUIER
        // celular de la flota (este listener mira `devices` entero): con varios equipos,
        // cada pocos segundos se cerraba el panel ⚙️ de la app que se estaba mirando y se
        // perdía lo elegido en un desplegable. Ahora solo si cambió el equipo abierto.
        if (selectedDeviceId && t[selectedDeviceId]) {
            const firma = JSON.stringify(t[selectedDeviceId]);
            if (firma !== lastSidebarSignature) {
                lastSidebarSignature = firma;
                updateSidebarUI(selectedDeviceId, t[selectedDeviceId]);
            }
        }
        renderDeviceClaims();
        // B.59 — los pedidos viven dentro de este mismo árbol, así que se refrescan
        // acá y no con un listener aparte sobre `devices` (sería bajarlo dos veces).
        // El número de la pestaña se actualiza siempre; la lista, solo si está abierta.
        typeof updateAppRequestsBadge === "function" && updateAppRequestsBadge();
        requestsContainer && !requestsContainer.classList.contains("hidden") && renderAppRequests();
        // B.60 — la auditoría del detector vive en Ajustes; se refresca sola
        // mientras la pestaña esté abierta, que es justo cuando se está mirando.
        globalSettingsContainer && !globalSettingsContainer.classList.contains("hidden") &&
            typeof renderIabAudit === "function" && (renderIabAudit(), renderQrPendientes());
        // Si hay un grupo abierto, refrescar la lista de dispositivos seleccionables por si cambiaron de nombre o estado
        if (selectedGroupId && currentGroupsData[selectedGroupId]) {
            renderGroupDevicesSelector(currentGroupsData[selectedGroupId]);
        }
    }, e => {
        globalError.textContent = "Error de sincronización en tiempo real: " + e.message
    });

    groupsListener && database.ref("groups").off("value", groupsListener), groupsListener = database.ref("groups").on("value", e => {
        currentGroupsData = e.val() || {};
        renderGroupsList(currentGroupsData);
        if (selectedGroupId && currentGroupsData[selectedGroupId]) {
            updateGroupSidebarUI(selectedGroupId, currentGroupsData[selectedGroupId]);
        }
    }, e => {
        console.error("Error de sync de grupos:", e);
    });

    archivedListener && database.ref("archivedDevices").off("value", archivedListener), archivedListener = database.ref("archivedDevices").on("value", e => {
        currentArchivedDevicesData = e.val() || {};
        renderArchivedDevicesList(currentArchivedDevicesData);
    }, e => {
        console.error("Error de sync de archivados:", e);
    });

    claimsListener && database.ref("deviceClaims").off("value", claimsListener), claimsListener = database.ref("deviceClaims").on("value", e => {
        currentDeviceClaims = e.val() || {};
        renderDeviceClaims();
    }, e => {
        // Reglas viejas sin el nodo `deviceClaims`: no es un error del panel.
        console.warn("Pedidos de re-vinculación no disponibles:", e && e.message);
    });

    allowedPackagesListener && database.ref("globalSettings/allowedPackages").off("value", allowedPackagesListener),
    allowedPackagesListener = database.ref("globalSettings/allowedPackages").on("value", snap => {
        if (globalAllowedPackagesInput) {
            const val = snap.val() || [];
            globalAllowedPackagesInput.value = Array.isArray(val) ? val.join(", ") : Object.values(val).join(", ");
        }
    });

    storeAppsListener && database.ref("storeApps").off("value", storeAppsListener),
    storeAppsListener = database.ref("storeApps").on("value", snap => {
        renderStoreApps(snap.val() || {});
    });
}

// ─────────────────────────────────────────────────────────────────────────────
// PEDIDOS DE RE-VINCULACIÓN (22/9/2026) — ver database.rules.json y
// FirebaseDeviceSync.requestRebind() en la app.
//
// Las reglas nuevas atan el nodo de cada celular al uid anónimo que lo creó: ya nadie
// puede adueñarse del nodo de otro equipo. Si el PROPIO equipo cambia de uid (se
// reinstaló LockSuite o se le borraron los datos), deja de poder escribir y pide
// volver a vincularse en `deviceClaims/<id>/<uid>`. Aprobar pasa el nodo al uid
// nuevo y borra el secreto de comandos viejo para que el equipo publique el suyo.
//
// ⚠️ Solo aprobar si el equipo se reinstaló de verdad: un pedido que no se espera
// puede ser alguien que conoce el id del equipo e intenta quedárselo.
// ─────────────────────────────────────────────────────────────────────────────
let claimsListener = null,
    currentDeviceClaims = {},
    lastSidebarSignature = "";

function renderDeviceClaims() {
    let box = document.getElementById("device-claims-banner");
    if (!box && devicesContainer && devicesContainer.parentNode) {
        box = document.createElement("div");
        box.id = "device-claims-banner";
        box.style.cssText = "display:none; margin:0 0 16px 0;";
        devicesContainer.parentNode.insertBefore(box, devicesContainer);
    }
    if (!box) return;
    box.innerHTML = "";
    const filas = [];
    Object.entries(currentDeviceClaims || {}).forEach(([deviceId, porUid]) => {
        const dev = currentDevicesData[deviceId];
        if (!dev || !porUid || typeof porUid !== "object") return;   // equipo inexistente: se ignora
        Object.entries(porUid).forEach(([uid, c]) => filas.push({ deviceId, uid, c: c || {}, dev }));
    });
    if (!filas.length) { box.style.display = "none"; return; }
    box.style.display = "block";
    filas.slice(0, 20).forEach(({ deviceId, uid, c, dev }) => {
        const card = document.createElement("div");
        card.style.cssText = "background:rgba(255,159,10,0.12); border:1px solid rgba(255,159,10,0.5); border-radius:12px; padding:12px 14px; margin-bottom:8px;";
        const titulo = document.createElement("div");
        titulo.style.cssText = "font-weight:bold; color:var(--text-light);";
        titulo.textContent = "🔗 " + (field(dev, "deviceName", "") || field(dev, "model", "") || deviceId) +
            " pide volver a vincularse";
        const detalle = document.createElement("div");
        detalle.style.cssText = "font-size:12px; color:var(--text-gray); margin-top:4px;";
        const cuando = c.at ? new Date(c.at).toLocaleString("es-AR") : "—";
        detalle.textContent = "Pasa cuando se reinstala LockSuite o se le borran los datos. Modelo informado: " +
            (c.model || "?") + " · versión " + (c.versionName || "?") + " · " + cuando + ". " +
            "Hasta que lo apruebes, el panel no recibe nada de ese equipo.";
        const acciones = document.createElement("div");
        acciones.style.cssText = "display:flex; gap:8px; margin-top:10px; flex-wrap:wrap;";
        const ok = document.createElement("button");
        ok.className = "action-btn";
        ok.style.cssText = "background:var(--accent); color:var(--navy-dark); font-weight:bold; border:none; padding:6px 12px; border-radius:8px; cursor:pointer; font-size:12px;";
        ok.textContent = "✔ Aprobar";
        ok.addEventListener("click", async () => {
            if (!confirm("¿Ese celular se reinstaló recién (o le borraste los datos)?\n\nSi NO lo reconocés, NO lo apruebes: podría ser alguien intentando quedarse con el equipo.")) return;
            ok.disabled = true;
            try {
                const up = {};
                up["devices/" + deviceId + "/ownerUid"] = uid;
                up["devices/" + deviceId + "/info/ownerUid"] = uid;
                up["devices/" + deviceId + "/commandSecretMismatch"] = false;
                up["deviceSecrets/" + deviceId + "/ownerUid"] = uid;
                up["deviceSecrets/" + deviceId + "/commandSecret"] = null;
                up["deviceClaims/" + deviceId] = null;
                await database.ref().update(up);
                alert("✅ Vinculado. El equipo vuelve a sincronizar en su próximo latido (hasta 3 min) y publica su nueva credencial de comandos.");
            } catch (err) {
                ok.disabled = false;
                alert("✗ No se pudo aprobar: " + err.message);
            }
        });
        const no = document.createElement("button");
        no.className = "action-btn";
        no.style.cssText = "background:var(--navy-light); color:var(--text-light); border:none; padding:6px 12px; border-radius:8px; cursor:pointer; font-size:12px;";
        no.textContent = "Descartar";
        no.addEventListener("click", () => {
            database.ref("deviceClaims/" + deviceId + "/" + uid).remove().catch(err => alert("✗ " + err.message));
        });
        acciones.appendChild(ok);
        acciones.appendChild(no);
        card.appendChild(titulo);
        card.appendChild(detalle);
        card.appendChild(acciones);
        box.appendChild(card);
    });
}

function stopRealtimeSync() {
    claimsListener && (database.ref("deviceClaims").off("value", claimsListener), claimsListener = null)
    devicesListener && (database.ref("devices").off("value", devicesListener), devicesListener = null)
    groupsListener && (database.ref("groups").off("value", groupsListener), groupsListener = null)
    archivedListener && (database.ref("archivedDevices").off("value", archivedListener), archivedListener = null)
    allowedPackagesListener && (database.ref("globalSettings/allowedPackages").off("value", allowedPackagesListener), allowedPackagesListener = null)
    storeAppsListener && (database.ref("storeApps").off("value", storeAppsListener), storeAppsListener = null)
}

function renderDevicesList(e) {
    devicesContainer.innerHTML = "";
    const t = Object.entries(e);
    const totalBadge = document.getElementById("devices-total-badge");
    if (totalBadge) totalBadge.textContent = t.length;
    0 !== t.length ? (t.sort((e, t) => {
        const n = field(e[1], "lastSeen", 0);
        return field(t[1], "lastSeen", 0) - n
    }), t.forEach(([e, t]) => {
        const n = cardTemplate.content.cloneNode(!0),
            a = n.querySelector(".device-card"),
            i = field(t, "deviceName", "Dispositivo sin nombre"),
            d = field(t, "model", "Modelo desconocido"),
            s = field(t, "lastSeen", null),
            fcm = field(t, "fcmToken", ""),
            secretMismatch = field(t, "commandSecretMismatch", false) === true,
            // 2/9/2026 — POR QUÉ LA VENTANA PASÓ DE 5 MIN A 20, Y POR QUÉ HAY UN ESTADO
            // INTERMEDIO. El latido del celular va en un Handler del servicio de primer
            // plano, y los Handler NO CUENTAN mientras el equipo duerme (uptimeMillis se
            // congela en sueño profundo). Con la pantalla apagada un rato el latido se
            // espacia solo, y con 5 minutos de ventana el equipo aparecía "Desconectado"
            // estando perfecto. Y "Desconectado" es engañoso además por otro motivo: un
            // comando FCM de alta prioridad DESPIERTA al equipo igual, así que un celular
            // dormido se puede administrar sin problema. Ahora: "En línea" hasta 20 min,
            // "En reposo" (ámbar, se puede administrar) mientras haya token, y
            // "Desconectado" recién cuando pasó más de un día o nunca latió.
            fresco = s && Date.now() - s < 12e5,
            visto = s && Date.now() - s < 864e5;
        n.querySelector(".device-name").textContent = i, n.querySelector(".device-model-label").textContent = d, n.querySelector(".device-id").textContent = e;
        const c = n.querySelector(".status-badge");
        if (secretMismatch) {
            // El equipo late y recibe, pero descarta cada comando por firma inválida.
            // Es el peor estado posible de diagnosticar si no se nombra.
            c.textContent = "Re-vincular";
            c.className = "badge warning";
            c.title = "El equipo perdió la credencial de comandos: recibe los comandos pero los descarta. Abrilo y usá «Re-vincular comandos».";
        } else if (fresco && fcm) {
            c.textContent = "En línea";
            c.className = "badge active";
        } else if (fresco && !fcm) {
            c.textContent = "Sin FCM";
            c.className = "badge warning";
            // 26/10/2026 (B.95): el porqué, que el celular publica desde el 2/9 y nadie
            // mostraba. Sin FCM los comandos van solo por el buzón del equipo.
            const errFcm = field(t, "fcmTokenError", "");
            const vivoBuzon = field(t, "mailboxLive", null) === true;
            c.title = "Este celular no tiene FCM" + (errFcm ? " (" + errFcm + ")" : "") +
                ". Los comandos le llegan por su buzón" +
                (vivoBuzon ? ", que escucha en vivo." : ": desde LockSuite 0.6.67 lo escucha en vivo; antes, cada 15 min.");
        } else if (visto && fcm) {
            c.textContent = "En reposo";
            c.className = "badge warning";
            c.title = "No late hace un rato (pantalla apagada). Los comandos igual llegan: FCM despierta el equipo.";
        } else {
            c.textContent = "Desconectado";
            c.className = "badge inactive";
        }
        n.querySelector(".last-seen").textContent = s ? "Última conexión: " + new Date(s).toLocaleString("es-AR") : "Sin conexión registrada";
        const r = () => openDeviceSidebar(e, t);
        a.addEventListener("click", ev => {
            // Si estamos en modo "solo nombre", un toque expande/colapsa el acordeón ("solo al apretar baje")
            if (currentDevicesViewMode === "names-only") {
                a.classList.toggle("is-expanded");
                return;
            }
            r();
        });
        const chevron = n.querySelector(".expand-chevron");
        if (chevron) {
            chevron.addEventListener("click", ev => {
                ev.stopPropagation();
                a.classList.toggle("is-expanded");
            });
        }
        n.querySelector(".view-details-btn").addEventListener("click", ev => {
            ev.stopPropagation();
            r();
        });
        n.querySelector(".quick-update-btn").addEventListener("click", ev => {
            ev.stopPropagation();
            openAppsUpdateModal(e, t);
        });
        // 10/9/2026 — ficha completa en pestaña nueva (celular.html). Va envuelto en
        // un guard por si esta version de index.html no tiene el boton: el panel
        // viejo tiene que seguir funcionando igual si las dos partes se despliegan
        // desfasadas, que es justo lo que paso el 31/8 y costo media sesion (B.22).
        const fullBtn = n.querySelector(".open-full-btn");
        if (fullBtn) {
            fullBtn.addEventListener("click", ev => {
                ev.stopPropagation();
                const targetUrl = "celular.html?id=" + encodeURIComponent(e);
                if (/LockSuiteAdminApp/.test(navigator.userAgent)) {
                    window.location.href = targetUrl;
                } else {
                    window.open(targetUrl, "_blank", "noopener");
                }
            });
        }
        devicesContainer.appendChild(n);
    })) : devicesContainer.innerHTML = '<p class="loading-text">Todavía no hay dispositivos registrados.</p>'
}

/**
 * Verifica el PIN de un celular contra la Cloud Function (comando VERIFY_PIN) y, si el administrador
 * tildó «recordar», le pide a la Function que lo anote como confiable.
 *
 * 9/11/2026 (auditoría de seguridad). ANTES este código leía `deviceSecrets/<id>` (hash y sal del PIN)
 * directo desde el navegador, comparaba acá y escribía `devices/<id>/trustedAdmins/<uid>` él mismo.
 * Eso obligaba a que CUALQUIER administrador pudiera leer el verificador de todos los celulares (y la
 * clave con la que se firman los comandos) y a que pudiera marcarse de confiable sin saber ningún PIN.
 * Ahora las reglas de la base no dejan leer `deviceSecrets` ni escribir `trustedAdmins` a ningún cliente:
 * todo pasa por la Function, que además limita los intentos y compara en tiempo constante.
 *
 * Errores: `DEVICE_PIN_NOT_ENROLLED` (la nube no tiene el verificador), `PIN_INCORRECT` (con
 * `attemptsLeft`) y bloqueo por intentos (`pinLocked = true`, con el texto ya listo para mostrar).
 */
const SEND_COMMAND_URL = "/api/sendCommand";

async function verifyPinBackend(deviceId, pin, remember) {
    const idToken = await auth.currentUser.getIdToken();
    const response = await fetch(SEND_COMMAND_URL, {
        method: "POST",
        headers: { "Content-Type": "application/json", "Authorization": "Bearer " + idToken },
        body: JSON.stringify({ deviceId, command: "VERIFY_PIN", devicePin: pin, rememberDevice: !!remember })
    });
    if (response.ok) return { success: true };
    const body = await response.json().catch(() => ({}));
    const msg = String(body.error || ("HTTP_" + response.status));
    const err = new Error(msg);
    if (msg.startsWith("PIN_LOCKED")) {
        err.pinLocked = true;
        err.message = msg.replace(/^PIN_LOCKED:\s*/, "");
    } else if (msg === "PIN_INCORRECT" && typeof body.attemptsLeft === "number") {
        err.attemptsLeft = body.attemptsLeft;
    }
    throw err;
}

/**
 * Re-vincula la credencial de firma de comandos de un equipo.
 *
 * ⚠️ 2/9/2026 — QUÉ PROBLEMA RESUELVE ESTO (era invisible y dejaba el equipo sordo).
 *
 * Cada comando del panel viaja firmado con un HMAC cuyo secreto comparten el servidor
 * (`deviceSecrets/<id>/commandSecret`) y el celular (en su almacén cifrado). El secreto
 * del celular NO sobrevive a reinstalar la app ni a que se invalide la clave del Keystore
 * — pero el deviceId (ANDROID_ID) SÍ. Cuando se desincronizan, la regla de seguridad le
 * prohíbe al equipo pisar el valor viejo (es lo correcto: si no, cualquiera que adivine un
 * deviceId se apropiaría del equipo). Resultado: el servidor firma con el secreto viejo,
 * el celular verifica con el nuevo, y **descarta todos los comandos en silencio**. El
 * panel dice "enviado" y en el celular no pasa nada. Sin este botón, la única salida que
 * se encontraba por prueba y error era cambiar el PIN varias veces.
 *
 * Un administrador autorizado SÍ puede borrar el secreto del servidor. Borrado, la
 * siguiente sincronización del equipo lo vuelve a escribir (ya con `!data.exists()`) y el
 * canal queda alineado.
 */
async function relinkCommandSecret(deviceId) {
    await database.ref(`deviceSecrets/${deviceId}/commandSecret`).remove();
    await database.ref(`devices/${deviceId}/commandSecretMismatch`).set(false).catch(() => {});
    await database.ref(`devices/${deviceId}/info/commandSecretMismatch`).set(false).catch(() => {});
}

/**
 * 1/11/2026 (B.104). Se muestra cuando la nube no tiene el verificador del PIN de un celular
 * (la Function contesta 412 `DEVICE_PIN_NOT_ENROLLED`). Es un problema del CELULAR: no publicó su
 * PIN (o el panel se lo borró) y se corrige solo cuando vuelve a publicarlo. Antes esto era un
 * cartel «no tiene un PIN de administrador configurado» que además CERRABA la ficha lateral, así
 * que ni siquiera se podía mandar la actualización que lo arregla. Mismo texto que la ficha
 * completa (comun.js, LS.TEXTO_PIN_NO_PUBLICADO).
 */
const TEXTO_PIN_NO_PUBLICADO =
    "Este celular todavía no le avisó a la nube su PIN de administrador, así que el panel no puede " +
    "verificar el tuyo. Lo publica solo en cuanto tenga internet (unos minutos). Si tiene una versión " +
    "vieja de LockSuite, mandale antes «Actualizar LockSuite (OTA)»: esa acción no pide PIN.";

async function openDeviceSidebar(e, t) {
    selectedDeviceId = e;
    subscribeDeviceApps(e);

    // 10/9/2026 — el enlace a la ficha completa apunta a ESTE equipo. Con guard,
    // por lo mismo de arriba: si index.html y app.js se despliegan desfasados, el
    // panel viejo tiene que seguir entero.
    const openFull = document.getElementById("sidebar-open-full");
    if (openFull) {
        openFull.href = "celular.html?id=" + encodeURIComponent(e);
        if (/LockSuiteAdminApp/.test(navigator.userAgent)) openFull.target = "_self";
    }

    // Antes que nada: si el equipo avisó que perdió la credencial de comandos, ofrecer
    // arreglarlo. Si no, el administrador entra al panel, toca interruptores, y ninguno
    // hace efecto — sin ningún cartel que explique por qué.
    if (field(t, "commandSecretMismatch", false) === true) {
        const nombreEquipo = t.deviceName || (t.info && t.info.deviceName) || t.model || e;
        if (confirm(
            `El equipo "${nombreEquipo}" perdió la credencial con la que se firman los comandos ` +
            `(pasa al reinstalar LockSuite). Recibe los comandos del panel pero los descarta, ` +
            `así que ningún cambio le hace efecto.\n\n` +
            `¿Re-vincular ahora? El equipo vuelve a quedar administrable en cuanto sincronice ` +
            `(hasta 15 minutos, o al instante si abrís LockSuite en el celular).`
        )) {
            try {
                await relinkCommandSecret(e);
                alert("✅ Credencial borrada. El equipo la va a volver a publicar en su próxima sincronización.");
            } catch (err) {
                alert("✗ No se pudo re-vincular: " + err.message);
            }
        }
    }

    const trustedAdmins = t.trustedAdmins || (t.info && t.info.trustedAdmins) || {};
    const adminUid = auth.currentUser ? auth.currentUser.uid : null;
    const isTrusted = adminUid && trustedAdmins[adminUid] === true;
    
    // Verificamos si tiene PIN configurado según la bandera pública hasPinConfigured
    const hasPinConfigured = t.hasPinConfigured || (t.info && t.info.hasPinConfigured) === true;
    
    // Si la nube no tiene el PIN de este celular no hay nada contra qué verificar el que escriba el
    // administrador: se abre la ficha igual (con un aviso) en vez de cerrarla, para poder seguir
    // viendo el equipo y mandarle la actualización, que no pide PIN.
    let pinNoPublicado = false;

    if (hasPinConfigured && !isTrusted && !verifiedDevicePins[e]) {
        const r = t.deviceName || (t.info && t.info.deviceName) || t.model || (t.info && t.info.model) || "Celular";
        let isPinCorrect = false;
        let errorMessage = "";
        
        while (!isPinCorrect) {
            const pinData = await showPinModal(r, errorMessage);
            if (!pinData) {
                closeDeviceSidebar();
                return;
            }
            
            try {
                pinModalError.textContent = "Verificando PIN...";
                pinModalError.style.color = "var(--accent-orange)";
                
                await verifyPinBackend(e, pinData.pin, pinData.remember);
                
                isPinCorrect = true;
                verifiedDevicePins[e] = pinData.pin;
            } catch (err) {
                // «La nube no tiene el PIN de este celular» es un estado esperado (B.104), no una falla del panel.
                (err.message === "DEVICE_PIN_NOT_ENROLLED" ? console.warn : console.error)("Error al verificar PIN:", err);
                if (err.message === "PIN_INCORRECT") {
                    errorMessage = "PIN incorrecto. Intentá de nuevo." +
                        (typeof err.attemptsLeft === "number" && err.attemptsLeft <= 3
                            ? ` (quedan ${err.attemptsLeft} intentos antes del bloqueo temporal)` : "");
                } else if (err.pinLocked) {
                    // Demasiados PIN incorrectos para este celular desde esta cuenta: la Function ya no
                    // deja probar (ni siquiera el correcto) hasta que pase el bloqueo. Texto listo.
                    errorMessage = err.message;
                } else if (err.message === "DEVICE_PIN_NOT_ENROLLED") {
                    // La bandera pública decía que sí, pero deviceSecrets no tiene el verificador.
                    pinNoPublicado = true;
                    break;
                } else {
                    errorMessage = "Error al verificar PIN: " + err.message;
                }
            }
        }
    } else if (!hasPinConfigured && !isTrusted) {
        pinNoPublicado = true;
    }
    
    const quickSearchEl = document.getElementById("quick-policy-search");
    if (quickSearchEl) {
        quickSearchEl.value = "";
        if (typeof filtrarPoliticasRapidas === "function") filtrarPoliticasRapidas();
    }
    sidebar.classList.remove("hidden");
    updateSidebarUI(e, t);
    if (pinNoPublicado) setCommandStatus("⚠️ " + TEXTO_PIN_NO_PUBLICADO);
}

function closeDeviceSidebar() {
    selectedDeviceId = null, sidebar.classList.add("hidden"), sidebar.classList.remove("expanded");
    if (!activeUpdateModalDeviceId) unsubscribeDeviceApps();
}

function updateSidebarUI(e, t) {
    const n = field(t, "deviceName", ""),
        a = field(t, "model", "Celular");
    const vName = field(t, "versionName", "");
    const vCode = field(t, "versionCode", "");
    let vText = "";
    if (vName) {
        vText = `Versión: ${vName} (${vCode})`;
    } else {
        vText = "Versión: Desconocida (actualizá la app)";
    }
    const progress = field(t, "updateProgress", null);
    if (progress !== null && progress !== undefined) {
        vText += ` [Descargando: ${progress}%]`;
        sidebarUpdateLocksuiteBtn.textContent = `🔄 Descargando: ${progress}%`;
        sidebarUpdateLocksuiteBtn.disabled = true;
    } else {
        sidebarUpdateLocksuiteBtn.textContent = `🔄 Actualizar LockSuite (Sistema)`;
        sidebarUpdateLocksuiteBtn.disabled = false;
    }
    sidebarDeviceName.textContent = n || a || "Celular sin nombre", sidebarDeviceId.textContent = e, sidebarDeviceVersion.textContent = vText, document.activeElement !== deviceNameInput && (deviceNameInput.value = n);

    // 9/9/2026 — con qué perfil de alta se configuró este equipo (ver
    // app/mdm/EnrollmentProfiles.kt). Sin este dato, un celular que se porta distinto
    // a los demás obliga a comparar sesenta interruptores a mano.
    const masterProfileEl = document.getElementById("device-master-profile");
    if (masterProfileEl) {
        const mpId = field(t, "masterProfileId", "");
        const mpAt = field(t, "masterProfileAt", 0);
        if (mpId) {
            const label = masterProfileLabel(mpId) || mpId;
            const when = mpAt ? ` · ${new Date(mpAt).toLocaleDateString()}` : "";
            masterProfileEl.textContent = `⚡ Configurado con: ${label}${when}`;
        } else {
            masterProfileEl.textContent = "⚡ Sin perfil de alta: se configuró a mano.";
        }
    }

    sidebar.querySelectorAll(".policy-switch").forEach(e => {
        const n = e.getAttribute("data-policy");
        // "Bloquear de verdad" es el INVERSO de whitelistSimulation, que el celular
        // reporta con true por omisión (la simulación viene encendida a propósito: ver
        // WhitelistManager). Se resuelve acá y no pidiéndole al equipo un campo más,
        // porque son dos nombres para un mismo estado y duplicarlo es lo que se
        // desincroniza después.
        if (n === "whitelistEnforce") {
            e.checked = field(t, "whitelistSimulation", true) === false;
            return;
        }
        if (n === "iabFinderEnforce") {
            e.checked = field(t, "iabFinderSimulation", true) === false;
            return;
        }
        if (n === "iabFinderStrict") {
            e.checked = field(t, "iabFinderMode", "standard") === "strict";
            return;
        }
        if (n === "playStoreAppBlocked") {
            const raw = field(t, "playStoreAppBlocked", undefined);
            if (raw !== undefined) {
                e.checked = raw === true;
            } else {
                const v = appsOf(t, e).com_android_vending;
                e.checked = v ? (v.isSuspended === true || v.isHidden === true) : field(t, "installAppsBlocked", false) === true;
            }
            return;
        }
        if (n === "playStoreAccessibilityBlocked") {
            const raw = field(t, "playStoreAccessibilityBlocked", undefined);
            e.checked = raw !== undefined ? raw === true : field(t, "installAppsBlocked", false) === true;
            return;
        }
        const defVal = (n === "googleAccountWebBlocked" || n === "contactPhotoPickerBlocked" || n === "geminiMessagesBlocked"
                        || n === "santanderBlocked" || n === "whitelistSharedCdn" || n === "nokiaTouchEnabled"
                        || n === "captivePortalGuard" || n === "captivePortalCoverImages" || n === "mapsImagesBlocked"
                        || n === "hageziDohBypassBlocked" || n === "assistantBlocked" || n === "mercadoLibreClipsBlocked");
        e.checked = field(t, n, defVal) === true;
    });
    const diagUploadToggle = document.getElementById("sidebar-diag-upload-toggle");
    if (diagUploadToggle) {
        diagUploadToggle.checked = field(t, "diagUploadEnabled", true) !== false;
    }
    // 26/10/2026 (B.95): lo que todavía está en camino se muestra como pedido, con la
    // marca «⏳», en vez de "volver solo" al valor viejo. Y la tarjeta del canal de
    // comandos dice por dónde le llegan las cosas a este equipo. Ver cada función.
    try {
        marcarInterruptoresPendientes(t);
        pintarCanalDeComandos(t);
    } catch (err) {
        console.warn("canal de comandos: no se pudo dibujar", err);
    }
    try {
        updateTempInstallUI(t);
    } catch (err) {
        console.warn("temp install ui: no se pudo dibujar", err);
    }

    // ── Resumen de lista blanca por dispositivo (oculta cuando está apagada) ──
    try {
        const wlOn = field(t, "whitelistEnabled", false) === true;
        const wlSim = field(t, "whitelistSimulation", true) === true;
        const wlDom = field(t, "whitelistDomainCount", 0);
        const wlAud = field(t, "whitelistAuditCount", 0);
        const box = document.getElementById("whitelist-device-active-box");
        if (box) box.classList.toggle("hidden", !wlOn);
        const openLink = document.getElementById("whitelist-open-full-link");
        if (openLink && e) openLink.href = "celular.html?id=" + encodeURIComponent(e) + "#whitelist";
        const resumen = document.getElementById("whitelist-device-summary");
        if (resumen) {
            resumen.innerHTML = wlOn
                ? `Estado: <strong style="color:${wlSim ? "var(--accent)" : "#00E676"}">` +
                  `${wlSim ? "SIMULANDO (no bloquea)" : "BLOQUEANDO"}</strong> · ` +
                  `${Number(wlDom) || 0} dominios cargados · ${Number(wlAud) || 0} dominios afuera`
                : "";
        }
    } catch (err) {
        console.warn("lista blanca: no se pudo dibujar el resumen", err);
    }

    // ── Filas que este equipo no soporta (2/9/2026) ──
    // Android acepta y descarta en silencio una restricción que su versión no conoce, así
    // que un interruptor encendido sobre un equipo viejo sería una mentira. El celular
    // reporta un campo <id>Supported por cada restricción del registro; si dice que no,
    // la fila se deshabilita y se explica por qué.
    const sdk = field(t, "androidSdkInt", 0);
    sidebar.querySelectorAll(".toggle-row[data-needs]").forEach(row => {
        const clave = row.getAttribute("data-needs");
        const sw = row.querySelector(".policy-switch");
        // Si el equipo todavía no reportó el campo (versión vieja de la app), no se
        // deshabilita nada: es mejor dejar probar que bloquear por una lectura ausente.
        const reportado = field(t, clave, null);
        const soportada = reportado === null || reportado === true;
        row.style.opacity = soportada ? "" : "0.45";
        row.title = soportada ? "" :
            `La versión de Android de este equipo (API ${sdk || "?"}) no soporta esta restricción.`;
        if (sw) sw.disabled = !soportada;
    });

    // ── Divergencia entre lo pedido y lo aplicado (2/9/2026) ──
    // Ver PolicyManager.divergentRestrictions(). Esto es lo que convierte "el interruptor
    // dice bloqueado pero el equipo está abierto" de invisible a visible.
    const driftEl = document.getElementById("policy-drift");
    if (driftEl) {
        const drift = field(t, "policyDrift", "");
        const driftCount = field(t, "policyDriftCount", 0);
        if (drift && driftCount > 0) {
            driftEl.style.display = "block";
            driftEl.style.background = "rgba(255,159,10,0.12)";
            driftEl.style.color = "var(--accent-orange, #ff9f0a)";
            driftEl.textContent =
                `⚠ ${driftCount} restricción(es) figuran activadas pero el sistema NO las tiene puestas: ` +
                `${drift}. El equipo está menos protegido de lo que muestra esta lista. ` +
                `Suele arreglarse solo en la próxima reaplicación (hasta 15 min); si persiste, ` +
                `puede ser que el fabricante las ignore.`;
        } else {
            driftEl.style.display = "none";
        }
    }

    // ── Arranque protegido: mostrar cómo terminó el último arranque ──
    // Sin esto no hay forma de saber si el bloqueo preventivo se liberó porque el
    // filtro levantó bien o porque venció la ventana de seguridad, que es
    // justamente el caso que hay que ir a mirar.
    const bootGateStatus = document.getElementById("boot-gate-status");
    if (bootGateStatus) {
        const last = field(t, "bootGateLastResult", "");
        if (!last) {
            bootGateStatus.textContent = "";
        } else if (last === "filtro listo") {
            bootGateStatus.textContent = "Último arranque: la red se reabrió cuando el filtro estuvo listo. ✓";
            bootGateStatus.style.color = "";
        } else if (last === "en curso") {
            bootGateStatus.textContent = "Arranque protegido EN CURSO: la red está cerrada esperando al filtro.";
            bootGateStatus.style.color = "#f0b429";
        } else if (last.indexOf("vencido") === 0) {
            bootGateStatus.textContent = "⚠ Último arranque: venció la ventana sin confirmar el filtro. La red se reabrió igual. Revisar la VPN de este equipo.";
            bootGateStatus.style.color = "#e0574b";
        } else {
            bootGateStatus.textContent = "Último arranque: " + last;
            bootGateStatus.style.color = "";
        }
    }

    // ── Suspensión de LockSuite: resaltar la tarjeta cuando está activa ──
    const isSuspended = field(t, "locksuiteSuspended", false) === true;
    const suspendCard = document.getElementById("suspend-card");
    const suspendTitle = document.getElementById("suspend-card-title");
    const suspendHint = document.getElementById("suspend-card-hint");
    if (suspendCard) {
        suspendCard.style.background = isSuspended ? "#7f3b12" : "";
        suspendCard.style.border = isSuspended ? "1px solid #e67e22" : "";
    }
    if (suspendTitle) {
        suspendTitle.textContent = isSuspended ? "⚠️ LockSuite SUSPENDIDO" : "⏸️ Suspender LockSuite";
    }
    if (suspendHint) {
        if (isSuspended) {
            const since = field(t, "locksuiteSuspendedAt", 0);
            const sinceTxt = since ? " (desde " + new Date(since).toLocaleString() + ")" : "";
            suspendHint.textContent = "Este celular no tiene ninguna restricción activa" + sinceTxt + ". Desactivá la suspensión para que todo vuelva a como estaba.";
        } else {
            suspendHint.textContent = "Levanta temporalmente TODAS las restricciones y desbloquea todas las aplicaciones, como si LockSuite no estuviera instalado. Al desactivarla, todo vuelve exactamente a como estaba.";
        }
    }

    // ── Estado en vivo de la actualización por Google Play ──
    const flow = field(t, "updateFlow", null) || {};
    const flowCard = document.getElementById("update-flow-card");
    if (flowCard) {
        if (flow.running === true) {
            flowCard.classList.remove("hidden");
            const appEl = document.getElementById("update-flow-app");
            const statusEl = document.getElementById("update-flow-status");
            const apps = appsOf(t, e);
            const entry = apps[(flow.packageName || "").replace(/\./g, "_")];
            if (appEl) appEl.textContent = (entry && entry.label ? entry.label : (flow.packageName || "")) + ((flow.source === "local") ? "  ·  iniciada desde el celular" : "  ·  iniciada desde el panel");
            if (statusEl) statusEl.textContent = flow.statusText || flow.stage || "";
            const debugRow = document.getElementById("update-flow-debug-row");
            const debugText = document.getElementById("update-flow-debug-text");
            if (debugRow && debugText) {
                if (flow.debugLabels) {
                    debugText.textContent = flow.debugLabels;
                    debugRow.style.display = "block";
                } else {
                    debugRow.style.display = "none";
                }
            }
            const cancelBtn = document.getElementById("update-flow-cancel-btn");
            if (cancelBtn) cancelBtn.disabled = false;
        } else {
            flowCard.classList.add("hidden");
        }
    }
    // Resultado de la ÚLTIMA actualización, visible aunque no haya ninguna en curso.
    // El motivo (p.ej. "faltan 180 MB") y el espacio libre se publican al panel pero
    // no se dibujaban en la tarjeta: solo se veían en la línea efímera del comando al
    // mandarlo. Reabrir el panel no mostraba en qué quedó. Ver index.html y B.54.
    const lastResultCard = document.getElementById("update-last-result-card");
    if (lastResultCard) {
        const lr = flow.lastResult || "";
        if (flow.running !== true && lr) {
            const lrText = document.getElementById("update-last-result-text");
            const lrFree = document.getElementById("update-last-result-free");
            if (lrText) lrText.textContent = updateResultText(lr, flow.lastResultReason);
            const freeMb = (typeof flow.freeSpaceMb === "number") ? flow.freeSpaceMb : null;
            if (lrFree) {
                if (freeMb !== null && freeMb >= 0) {
                    lrFree.textContent = "Espacio libre en el celular: " + freeMb + " MB";
                    lrFree.style.display = "block";
                } else {
                    lrFree.style.display = "none";
                }
            }
            lastResultCard.classList.remove("hidden");
        } else {
            lastResultCard.classList.add("hidden");
        }
    }
    const apps = appsOf(t, e);
    const i = apps.com_android_vending || null,
        d = field(t, "installAppsBlocked", false) === true;
    playstoreHidden.checked = i ? i.isHidden === true : d, playstoreSuspended.checked = i ? i.isSuspended === true : d;
    const hideSuspEl = document.getElementById("hide-suspended-apps-toggle");
    if (hideSuspEl) {
        hideSuspEl.checked = field(t, "hideSuspendedApps", false) === true;
    }
    // 22/9/2026: la lista de apps solo se rearma si cambió (o si es otro equipo). Antes
    // se rearmaba con cada latido y cerraba el panel ⚙️ abierto.
    const firmaApps = e + "|" + JSON.stringify(apps);
    if (firmaApps !== lastAppsListSignature) {
        lastAppsListSignature = firmaApps;
        renderAppsList(apps);
    }
    document.activeElement !== sidebarAllowlistInput && (sidebarAllowlistInput.value = arrayOrCsv(field(t, "allowedPackages", "")));

    // Comandos en el buzón del equipo (22/9/2026): lo que el panel mandó y el celular
    // todavía no aplicó (dormido, sin red, FCM perdido). Se aplican solos al conectarse.
    let pendHint = document.getElementById("pending-commands-hint");
    if (!pendHint && sidebarTrustStatus && sidebarTrustStatus.parentNode) {
        pendHint = document.createElement("p");
        pendHint.id = "pending-commands-hint";
        pendHint.style.cssText = "font-size:12px; color:var(--accent-orange, #ff9f0a); margin:6px 0 0 0;";
        sidebarTrustStatus.parentNode.insertBefore(pendHint, sidebarTrustStatus.nextSibling);
    }
    if (pendHint) {
        const pend = field(t, "pendingCommands", null);
        const nPend = pend && typeof pend === "object" ? Object.keys(pend).length : 0;
        pendHint.textContent = nPend > 0
            ? "⏳ " + nPend + " comando(s) en cola: se aplican solos cuando el celular se conecte (hasta 15 min)."
            : "";
        pendHint.style.display = nPend > 0 ? "block" : "none";
    }
    const s = !!(field(t, "hasPinConfigured") || field(t, "pinHash") && field(t, "pinSalt")),
        o = auth.currentUser ? auth.currentUser.uid : "",
        c = !!field(t, "trustedAdmins", {})[o];
    s ? (sidebarForgetPinBtn.classList.remove("hidden"), sidebarTrustStatus.textContent = c ? "🔓 PIN de administrador recordado en esta sesión." : "🔒 Se requerirá el PIN para realizar acciones críticas.") : (sidebarForgetPinBtn.classList.add("hidden"), sidebarTrustStatus.textContent = "⚠️ La nube todavía no tiene el PIN de este celular (lo publica solo cuando tenga internet).")
}
sidebarCloseBtn.addEventListener("click", closeDeviceSidebar), sidebarTabButtons.forEach(e => {
    e.addEventListener("click", () => {
        sidebarTabButtons.forEach(btn => btn.classList.remove("active"));
        sidebarTabPanels.forEach(panel => panel.classList.remove("active"));
        e.classList.add("active");
        activeTabId = e.getAttribute("data-tab");
        const targetPanel = document.getElementById(activeTabId);
        if (targetPanel) targetPanel.classList.add("active");
        const sc = sidebar && sidebar.querySelector(".sidebar-content");
        if (sc) sc.scrollTop = 0;
    });
});
const sidebarExpandBtn = document.getElementById("sidebar-expand-btn");
if (sidebarExpandBtn) {
    sidebarExpandBtn.addEventListener("click", () => {
        sidebar.classList.toggle("expanded");
    });
}
function getAppIconUrl(packageName) {
    const presetIcons = {
        "com.whatsapp": "https://upload.wikimedia.org/wikipedia/commons/6/6b/WhatsApp.svg",
        "com.android.chrome": "https://upload.wikimedia.org/wikipedia/commons/e/e1/Google_Chrome_icon_%28February_2022%29.svg",
        "com.google.android.youtube": "https://upload.wikimedia.org/wikipedia/commons/0/09/YouTube_full-color_icon_%282017%29.svg",
        "com.google.android.apps.maps": "https://upload.wikimedia.org/wikipedia/commons/a/a9/Google_Maps_icon_2020.svg",
        "com.google.android.gm": "https://upload.wikimedia.org/wikipedia/commons/7/7e/Gmail_icon_%282020%29.svg",
        "com.google.android.googlequicksearchbox": "https://upload.wikimedia.org/wikipedia/commons/c/c1/Google_%22G%22_logo.svg",
        "com.google.android.apps.photos": "https://upload.wikimedia.org/wikipedia/commons/4/4e/Google_Photos_Logo_2020.svg",
        "com.android.settings": "https://upload.wikimedia.org/wikipedia/commons/5/58/Android_Settings_Icon.svg",
        "com.android.vending": "https://upload.wikimedia.org/wikipedia/commons/d/d0/Google_Play_Arrow_logo.svg",
        "com.google.android.contacts": "https://upload.wikimedia.org/wikipedia/commons/a/a2/Google_Contacts_icon_%282022%29.svg",
        "com.google.android.calendar": "https://upload.wikimedia.org/wikipedia/commons/a/a5/Google_Calendar_icon_%282020%29.svg",
        "com.google.android.apps.messaging": "https://upload.wikimedia.org/wikipedia/commons/5/51/Google_Messages_logo.svg",
        "com.google.android.dialer": "https://upload.wikimedia.org/wikipedia/commons/c/cd/Google_Phone_icon_%282020%29.svg",
        "com.android.dialer": "https://upload.wikimedia.org/wikipedia/commons/c/cd/Google_Phone_icon_%282020%29.svg",
        "com.mercadopago": "https://upload.wikimedia.org/wikipedia/commons/c/c5/Logo_Mercado_Pago.svg",
        "com.mercadolibre": "https://upload.wikimedia.org/wikipedia/commons/2/29/MercadoLibre_logo.svg",
        "org.telegram.messenger": "https://upload.wikimedia.org/wikipedia/commons/8/82/Telegram_logo.svg",
        "com.facebook.katana": "https://upload.wikimedia.org/wikipedia/commons/5/51/Facebook_f_logo_%282019%29.svg",
        "com.instagram.android": "https://upload.wikimedia.org/wikipedia/commons/e/e7/Instagram_logo_2016.svg",
        "com.microsoft.teams": "https://upload.wikimedia.org/wikipedia/commons/c/c9/Microsoft_Office_Teams_%282018%E2%80%93present%29.svg"
    };

    if (presetIcons[packageName]) {
        return presetIcons[packageName];
    }
    return "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAABgAAAAYCAYAAADgdz34AAAAKklEQVR42mNgGAWDDixYd+A/MiZXfNQC8i0YTUWjFoymotFIHk1FIxIAAKijt2CeA9AhAAAAAElFTkSuQmCC";
}

const PER_APP_INTERNET_SUPPORTED = new Set([
    "com.rhmsoft.pulsar",
    "com.rhmsoft.pulsar.pro",
    "com.kiloo.subwaysurf",
    "com.camerasideas.instashot",
]);

function supportsAppInternetBlock(pkg) {
    return PER_APP_INTERNET_SUPPORTED.has(String(pkg || "").trim());
}

let currentSearchQuery = "", currentAppFilter = "all", lastAppsListSignature = "";

function renderAppsList(e) {
    sidebarAppsList.innerHTML = "";
    const t = Object.values(e).filter(e => "com.android.vending" !== e.packageName);
    if (0 === t.length) return void(sidebarAppsList.innerHTML = '<p class="loading-text">No hay aplicaciones reportadas por la app.</p>');
    
    // Update blocked count display
    const blockedCountEl = document.getElementById("blocked-apps-count");
    if (blockedCountEl) {
        const totalBlocked = t.filter(app => app.isHidden || app.isSuspended || app.isWebViewBlocked ||
            (app.isInternetBlocked && supportsAppInternetBlock(app.packageName))).length;
        blockedCountEl.textContent = totalBlocked;
    }

    // Filter by type
    let filtered = t;
    if (currentAppFilter === "blocked") {
        filtered = t.filter(app => app.isHidden || app.isSuspended || app.isWebViewBlocked ||
            (app.isInternetBlocked && supportsAppInternetBlock(app.packageName)));
    } else if (currentAppFilter === "user") {
        filtered = t.filter(app => app.appType === "Usuario");
    } else if (currentAppFilter === "system") {
        filtered = t.filter(app => app.appType === "Sistema" || app.appType === "Preinstalada");
    }

    const n = filtered.filter(e => String(e.label || "").toLowerCase().includes(currentSearchQuery) || String(e.packageName || "").toLowerCase().includes(currentSearchQuery));
    0 !== n.length ? n.forEach(e => {
        const t = document.createElement("div");
        t.className = "app-item", e.isCritical && (t.style.borderLeft = "3px solid #7F8C8D");
        
        t.style.flexDirection = "column";
        t.style.alignItems = "stretch";
        t.style.gap = "8px";

        const mainRow = document.createElement("div");
        mainRow.className = "app-main-row";
        mainRow.style.display = "flex";
        mainRow.style.alignItems = "center";
        mainRow.style.justifyContent = "space-between";
        mainRow.style.width = "100%";
        mainRow.style.gap = "10px";
        t.appendChild(mainRow);

        const appHeaderLeft = document.createElement("div");
        appHeaderLeft.className = "app-header-left";
        appHeaderLeft.style.display = "flex";
        appHeaderLeft.style.alignItems = "center";
        appHeaderLeft.style.gap = "10px";
        appHeaderLeft.style.flex = "1";
        appHeaderLeft.style.minWidth = "0";
        mainRow.appendChild(appHeaderLeft);

        const img = document.createElement("img");
        img.src = getAppIconUrl(e.packageName);
        img.style.width = "32px";
        img.style.height = "32px";
        img.style.borderRadius = "6px";
        img.style.objectFit = "contain";
        img.style.backgroundColor = "rgba(255, 255, 255, 0.05)";
        img.style.padding = "2px";
        appHeaderLeft.appendChild(img);

        const n = document.createElement("div");
        n.className = "app-meta";
        const a = document.createElement("p");
        a.className = "app-title", a.textContent = e.label;
        a.title = e.label;
        const i = document.createElement("p");
        i.className = "app-pkg", i.textContent = e.packageName;
        i.title = e.packageName;
        n.appendChild(a), n.appendChild(i);
        const wvMode = e.webViewMode || "inherit";
        if (!e.isCritical && wvMode !== "inherit") {
            const wvBadge = document.createElement("span");
            wvBadge.className = "badge " + (wvMode === "allow" ? "active" : "inactive");
            wvBadge.style.fontSize = "10px";
            wvBadge.style.marginTop = "2px";
            wvBadge.style.display = "inline-block";
            wvBadge.textContent = wvMode === "allow" ? "IAB: Permitir" : (wvMode === "strict" ? "IAB: Estricto" : "IAB: Estándar");
            n.appendChild(wvBadge);
        }
        appHeaderLeft.appendChild(n);
        
        const d = document.createElement("div");
        d.className = "app-toggles";
        if (e.isCritical) {
            const e = document.createElement("span");
            e.className = "badge inactive", e.textContent = "Crítica", d.appendChild(e);
            mainRow.appendChild(d);
        } else {
            const tBtn = document.createElement("button");
            tBtn.className = "app-toggle-btn" + (e.isHidden ? " active-block" : ""), tBtn.textContent = e.isHidden ? "Bloqueada" : "Bloquear", tBtn.addEventListener("click", () => {
                const n = e.isHidden ? "UNHIDE_APP" : "HIDE_APP";
                runCommandOnDevice(selectedDeviceId, n, [e.packageName], tBtn)
            });
            const nBtn = document.createElement("button");
            nBtn.className = "app-toggle-btn" + (e.isSuspended ? " active-suspend" : ""), nBtn.textContent = e.isSuspended ? "Suspendida" : "Suspender", nBtn.addEventListener("click", () => {
                const t = e.isSuspended ? "UNSUSPEND_APP" : "SUSPEND_APP";
                runCommandOnDevice(selectedDeviceId, t, [e.packageName], nBtn)
            });
            const aBtn = document.createElement("button");
            aBtn.className = "app-toggle-btn" + (e.isWebViewBlocked ? " active-webview" : ""), aBtn.textContent = e.isWebViewBlocked ? "Sin Web" : "Bloquear Web", aBtn.addEventListener("click", () => {
                const t = e.isWebViewBlocked ? "UNBLOCK_WEBVIEW" : "BLOCK_WEBVIEW";
                runCommandOnDevice(selectedDeviceId, t, [e.packageName], aBtn)
            });
            
            const wvMode = e.webViewMode || "inherit";
            const canBlockInternet = supportsAppInternetBlock(e.packageName);
            const gearBtn = document.createElement("button");
            gearBtn.className = "app-toggle-btn gear-btn";
            gearBtn.textContent = "⚙️";
            gearBtn.style.padding = "4px 6px";
            gearBtn.style.fontSize = "12px";
            if ((canBlockInternet && e.isInternetBlocked) || wvMode !== "inherit") {
                gearBtn.style.borderColor = "var(--accent-orange)";
                gearBtn.style.color = "var(--accent-orange)";
                gearBtn.style.boxShadow = "0 0 5px rgba(241, 196, 15, 0.4)";
            }

            d.appendChild(tBtn), d.appendChild(nBtn), d.appendChild(aBtn), d.appendChild(gearBtn);
            mainRow.appendChild(d);

            const advancedPanel = document.createElement("div");
            advancedPanel.className = "advanced-settings hidden";
            advancedPanel.style.marginTop = "6px";
            advancedPanel.style.padding = "8px 12px";
            advancedPanel.style.backgroundColor = "rgba(0, 0, 0, 0.25)";
            advancedPanel.style.borderRadius = "8px";
            advancedPanel.style.border = "1px solid rgba(255, 255, 255, 0.05)";
            advancedPanel.style.width = "100%";
            advancedPanel.style.display = "flex";
            advancedPanel.style.flexDirection = "column";
            advancedPanel.style.gap = "8px";

            // Fila WebView / IAB por app (B.154): controla WebViews sin cortar las APIs normales.
            const wvModeRow = document.createElement("div");
            wvModeRow.style.display = "flex";
            wvModeRow.style.alignItems = "center";
            wvModeRow.style.justifyContent = "space-between";
            wvModeRow.style.width = "100%";
            wvModeRow.style.gap = "8px";

            const wvModeLabel = document.createElement("span");
            wvModeLabel.textContent = "Modo WebView / IAB:";
            wvModeLabel.style.fontSize = "11px";
            wvModeLabel.style.color = "var(--text-gray)";

            const wvModeSelect = document.createElement("select");
            wvModeSelect.className = "app-wv-mode-select";
            wvModeSelect.style.backgroundColor = "var(--navy-dark)";
            wvModeSelect.style.color = "var(--text-light)";
            wvModeSelect.style.border = "1px solid var(--navy-light)";
            wvModeSelect.style.borderRadius = "6px";
            wvModeSelect.style.padding = "4px 8px";
            wvModeSelect.style.fontSize = "11px";
            [
                ["inherit", "Según perfil"],
                ["allow", "Permitir WebViews"],
                ["standard", "Estándar (anti-navegador)"],
                ["strict", "Estricto (bloquear WebViews)"]
            ].forEach(([val, txt]) => {
                const opt = document.createElement("option");
                opt.value = val;
                opt.textContent = txt;
                wvModeSelect.appendChild(opt);
            });
            wvModeSelect.value = wvMode;
            wvModeSelect.dataset.prev = wvMode;
            wvModeSelect.addEventListener("change", () => {
                const prevVal = wvModeSelect.dataset.prev || wvMode;
                const nextVal = wvModeSelect.value;
                wvModeSelect.dataset.prev = nextVal;
                runCommandOnDevice(
                    selectedDeviceId,
                    "SET_APP_WEBVIEW_MODE",
                    [e.packageName],
                    wvModeSelect,
                    () => {
                        wvModeSelect.value = prevVal;
                        wvModeSelect.dataset.prev = prevVal;
                    },
                    { webViewMode: nextVal }
                );
            });
            wvModeRow.appendChild(wvModeLabel);
            wvModeRow.appendChild(wvModeSelect);
            advancedPanel.appendChild(wvModeRow);
            if (e.isWebViewBlocked) {
                const hardBlockHint = document.createElement("div");
                hardBlockHint.style.fontSize = "11px";
                hardBlockHint.style.color = "#f5c438";
                hardBlockHint.style.marginTop = "-2px";
                hardBlockHint.textContent = "⚠️ Bloqueo duro DNS+WebView activo; elegí «Permitir WebViews» para quitarlo.";
                advancedPanel.appendChild(hardBlockHint);
            }

            if (canBlockInternet) {
                // Bloqueo de Internet por dominios (solo Pulsar y Subway Surfers)
                const netRow = document.createElement("div");
                netRow.style.display = "flex";
                netRow.style.alignItems = "center";
                netRow.style.justifyContent = "space-between";
                netRow.style.width = "100%";
                netRow.style.borderTop = "1px solid rgba(255, 255, 255, 0.05)";
                netRow.style.paddingTop = "6px";

                const netLabel = document.createElement("span");
                netLabel.textContent = "Bloqueo de Internet (dominios):";
                netLabel.style.fontSize = "11px";
                netLabel.style.color = "var(--text-gray)";

                const netBtn = document.createElement("button");
                netBtn.className = "app-toggle-btn" + (e.isInternetBlocked ? " active-block" : "");
                netBtn.style.fontSize = "11px";
                netBtn.style.padding = "4px 8px";
                netBtn.textContent = e.isInternetBlocked ? "🚫 Sin Internet (Bloqueado)" : "🌐 Internet Permitido";
                netBtn.addEventListener("click", () => {
                    const cmd = e.isInternetBlocked ? "UNBLOCK_APP_INTERNET" : "BLOCK_APP_INTERNET";
                    runCommandOnDevice(selectedDeviceId, cmd, [e.packageName], netBtn);
                });

                netRow.appendChild(netLabel);
                netRow.appendChild(netBtn);
                advancedPanel.appendChild(netRow);
            }
            // Fila 3: Actualizar App
            const updateRow = document.createElement("div");
            updateRow.style.display = "flex";
            updateRow.style.alignItems = "center";
            updateRow.style.justifyContent = "space-between";
            updateRow.style.width = "100%";
            updateRow.style.borderTop = "1px solid rgba(255, 255, 255, 0.05)";
            updateRow.style.paddingTop = "6px";

            const updateLabel = document.createElement("span");
            updateLabel.textContent = "Actualizar Aplicación:";
            updateLabel.style.fontSize = "11px";
            updateLabel.style.color = "var(--text-gray)";

            const updateBtn = document.createElement("button");
            updateBtn.className = "app-toggle-btn";
            updateBtn.textContent = "Actualizar desde Play Store";
            updateBtn.style.padding = "4px 8px";
            updateBtn.style.fontSize = "10px";
            updateBtn.style.backgroundColor = "#16a085";
            updateBtn.style.color = "white";
            updateBtn.style.border = "none";
            updateBtn.style.borderRadius = "4px";
            updateBtn.style.cursor = "pointer";

            updateBtn.addEventListener("click", (evt) => {
                evt.stopPropagation();
                if (confirm(`¿Enviar comando para actualizar "${e.label}"? El celular abrirá temporalmente la Play Store y se cerrará automáticamente al finalizar la instalación.`)) {
                    runCommandOnDevice(selectedDeviceId, "UPDATE_APP", [e.packageName], updateBtn);
                }
            });

            updateRow.appendChild(updateLabel);
            updateRow.appendChild(updateBtn);
            advancedPanel.appendChild(updateRow);

            gearBtn.addEventListener("click", (evt) => {
                evt.stopPropagation();
                advancedPanel.classList.toggle("hidden");
            });

            t.appendChild(advancedPanel);
        }
        sidebarAppsList.appendChild(t);
    }) : sidebarAppsList.innerHTML = '<p class="loading-text">Ninguna aplicación coincide con la búsqueda.</p>';
}
function setCommandStatus(text) {
    if (sidebarStatusMsg) sidebarStatusMsg.textContent = text;
    const modalStatus = document.getElementById("apps-update-status-msg");
    if (modalStatus) {
        modalStatus.textContent = text;
    }
}

// ──────────────────────────────────────────────
// Seguimiento en vivo de una actualización de app (3/9/2026)
//
// Por qué existe: el ack de UPDATE_APP solo dice que el flujo ARRANCÓ. Todo lo
// que le importa al administrador pasa después — y el celular ya lo publica en
// `devices/<id>/updateFlow` (etapa, texto de estado, resultado y motivo), que es
// literalmente el mismo texto que el usuario ve en la pantalla negra del
// teléfono. Antes el panel no lo miraba: mostraba "✓ Comando enviado" a los 10 s
// y no volvía a decir nada, aunque el celular terminara con "no hay espacio".
//
// El texto final sale de `lastResultReason`, que es donde vive la explicación
// accionable ("faltan 180 MB"). Sin eso el administrador ve "ERROR" a secas.
// ──────────────────────────────────────────────
let activeUpdateFlowRef = null;
let activeUpdateFlowHandler = null;

function stopFollowingUpdateFlow() {
    if (activeUpdateFlowRef && activeUpdateFlowHandler) {
        activeUpdateFlowRef.off("value", activeUpdateFlowHandler);
    }
    activeUpdateFlowRef = null;
    activeUpdateFlowHandler = null;
}

function updateResultText(result, reason) {
    const detail = reason ? ` — ${reason}` : "";
    switch (result) {
        case "UPDATED":       return "✓ Actualización completada en el celular";
        case "UP_TO_DATE":    return "✓ La app ya estaba actualizada";
        case "NO_SPACE":      return "✗ No hay espacio en el celular" + detail;
        case "NEEDS_ACCOUNT": return "✗ El celular no tiene cuenta de Google configurada" + detail;
        case "NOT_AVAILABLE": return "✗ Google Play no ofrece esa actualización para este equipo" + detail;
        case "STORE_ERROR":   return "✗ Error de Google Play" + detail;
        case "CANCELLED":     return "Actualización cancelada";
        case "TIMEOUT":       return "✗ La actualización tardó demasiado y se canceló" + detail;
        case "ERROR":         return "✗ No se pudo actualizar" + detail;
        default:              return "Actualización finalizada" + detail;
    }
}

function followUpdateFlow(deviceId, buttonEl, onDone) {
    stopFollowingUpdateFlow();
    const startedAt = Date.now();
    const ref = database.ref(`devices/${deviceId}/updateFlow`);
    let sawRunning = false;

    const finishWith = (text) => {
        stopFollowingUpdateFlow();
        clearTimeout(giveUpId);
        setCommandStatus(text);
        if (buttonEl) buttonEl.disabled = false;
        if (onDone) onDone();
    };

    // El watchdog del celular corta a los 10 minutos. Un minuto más de margen y
    // se suelta el listener: nunca se queda escuchando para siempre.
    const giveUpId = setTimeout(() => {
        finishWith("⚠ Se dejó de seguir la actualización (11 min sin terminar). Mirá el estado del dispositivo en el panel.");
    }, 11 * 60 * 1000);

    const handler = ref.on("value", (snap) => {
        const f = snap.val();
        if (!f) return;
        if (f.running) {
            sawRunning = true;
            setCommandStatus(f.statusText || "Actualizando en el celular...");
            return;
        }
        // Ya no está corriendo. Solo se cree el resultado si es de AHORA: el nodo
        // conserva el último resultado histórico, y sin este chequeo el panel
        // mostraría el desenlace de una actualización de la semana pasada.
        const resultAt = f.lastResultAt || 0;
        if (resultAt >= startedAt - 5000) {
            finishWith(updateResultText(f.lastResult, f.lastResultReason));
        } else if (!sawRunning && Date.now() - startedAt > 25000) {
            // Arrancó (hubo ack "applied") pero el flujo nunca se publicó como
            // corriendo. Casi siempre es que el celular perdió la red justo
            // después de aceptar el comando.
            finishWith("⚠ El celular aceptó el comando pero no reportó la actualización. Revisá que tenga red.");
        }
    });
    activeUpdateFlowRef = ref;
    activeUpdateFlowHandler = handler;
}

// ─────────────────────────────────────────────────────────────────────────────
// CANAL DE COMANDOS: ¿SALIÓ EL FCM?, ¿QUÉ ESTÁ PENDIENTE?  (26/10/2026, B.95)
// ─────────────────────────────────────────────────────────────────────────────

/**
 * ¿El comando salió por FCM? Es lo que decide si hay que esperar el ack del celular o
 * si va solo por el buzón. La Cloud Function nueva lo dice en `delivered`. La anterior
 * (desplegada hasta 0.6.66) mandaba `queued: true` SIEMPRE —la copia del buzón se deja
 * en todo comando—, y lo único que distinguía un FCM que no salió era `fcmError`.
 */
function commandWentByFcm(resData) {
    if (resData && typeof resData.delivered === "boolean") return resData.delivered;
    return !(resData && resData.fcmError);
}

/** El motivo de un FCM que no salió, en castellano y entre paréntesis (o vacío). */
function describeFcmError(code) {
    if (!code) return "";
    if (code === "NO_FCM_TOKEN") return " (el equipo nunca registró FCM)";
    if (/registration-token-not-registered|invalid-registration-token|invalid-argument/i.test(code)) {
        return " (su token de FCM ya no sirve)";
    }
    return " (FCM: " + code + ")";
}

/**
 * Sigue el ack de un comando que quedó sin confirmar, hasta 16 min (el Worker del
 * celular revisa el buzón cada 15). Cuando el celular lo aplica, lo dice en la línea de
 * estado — si se sigue mirando ese mismo equipo; si no, se calla. Antes, pasado el
 * timeout el panel no volvía a decir nada nunca más, y un comando aplicado diez minutos
 * después era indistinguible de uno perdido.
 */
const acksEnSegundoPlano = new Map();
function seguirAckEnSegundoPlano(deviceId, commandId, comando) {
    if (!deviceId || !commandId || acksEnSegundoPlano.has(commandId)) return;
    const ref = database.ref(`devices/${deviceId}/commandAcks/${commandId}`);
    const soltar = () => {
        const x = acksEnSegundoPlano.get(commandId);
        if (!x) return;
        acksEnSegundoPlano.delete(commandId);
        clearTimeout(x.timer);
        try { x.ref.off("value", x.handler); } catch (err) {}
    };
    const handler = ref.on("value", (snap) => {
        const v = snap.val();
        if (!v || v.status === "sent" || v.status === "queued") return;
        soltar();
        if (selectedDeviceId !== deviceId) return;
        if (v.status === "applied") {
            setCommandStatus("✓ " + comando + ": el celular lo aplicó (llegó por el buzón).");
        } else {
            setCommandStatus("✗ " + comando + ": el celular lo " +
                (v.status === "rejected" ? "rechazó" : "intentó aplicar y falló") +
                (v.reason ? " (" + v.reason + ")" : "") + ".");
        }
    });
    const timer = setTimeout(soltar, 16 * 60 * 1000);
    acksEnSegundoPlano.set(commandId, { ref, handler, timer });
}

/**
 * comando → [campo del interruptor, valor que pide]. Sale de `policies.js` (generado de
 * index.html + app.js por tools/gen_policies_js.py, así que no se puede desincronizar a
 * mano) más los tres que ese archivo deja aparte porque piden confirmación propia.
 */
let mapaComandoAInterruptor = null;
function comandoAInterruptor(cmd) {
    if (!mapaComandoAInterruptor) {
        const m = {};
        const pol = (window.LOCKSUITE_POLICIES && window.LOCKSUITE_POLICIES.policies) || [];
        pol.forEach(p => {
            if (p.on) m[p.on] = [p.field, true];
            if (p.off) m[p.off] = [p.field, false];
        });
        m.SUSPEND_LOCKSUITE = ["locksuiteSuspended", true];
        m.RESUME_LOCKSUITE = ["locksuiteSuspended", false];
        m.ENABLE_KIOSK_LOCK_TASK = ["kioskLockTaskEnabled", true];
        m.DISABLE_KIOSK_LOCK_TASK = ["kioskLockTaskEnabled", false];
        m.ENABLE_NOKIA_TOUCH = ["nokiaTouchEnabled", true];
        m.DISABLE_NOKIA_TOUCH = ["nokiaTouchEnabled", false];
        mapaComandoAInterruptor = m;
    }
    return mapaComandoAInterruptor[cmd] || null;
}

/** Comandos que siguen esperando en el buzón del equipo (sin los ya vencidos). */
function comandosEnBuzon(t) {
    const pend = (t && t.pendingCommands) || {};
    const ahora = Date.now();
    return Object.keys(pend).map(k => {
        const x = pend[k] || {};
        const d = x.data || {};
        return { key: k, command: d.command || "?", packages: d.packages || "",
                 at: Number(d.timestamp) || Number(x.queuedAt) || 0, expiresAt: Number(x.expiresAt) || 0 };
    }).filter(x => !(x.expiresAt && x.expiresAt < ahora)).sort((a, b) => a.at - b.at);
}

/**
 * INTERRUPTORES CON UN COMANDO EN CAMINO.
 *
 * La barra lateral dibuja cada interruptor con lo que REPORTA el celular. Apenas se
 * manda un comando, la Cloud Function escribe su ack y su copia del buzón adentro del
 * mismo nodo del equipo, eso redibuja la barra, y el interruptor vuelve a mostrar el
 * valor viejo porque el celular todavía no lo aplicó. Para el administrador eso se lee
 * como "lo toqué y se volvió solo" = "no lo mandó". Con FCM dura dos o tres segundos; en
 * un equipo sin FCM, hasta que levanta el buzón.
 *
 * Ahora, mientras haya un comando de ese interruptor en el buzón —o aplicado hace menos
 * de 45 s y el reporte del equipo todavía sin reflejarlo (la sincronización del celular
 * sale ~2,5 s después del ack)— se muestra el valor PEDIDO con la marca «⏳». Cuando el
 * reporte coincide, la marca se va sola. Nada de esto escribe en ningún lado.
 */
function marcarInterruptoresPendientes(t) {
    const pedidos = {};
    comandosEnBuzon(t).forEach(x => {
        const par = comandoAInterruptor(x.command);
        if (!par) return;
        if (!pedidos[par[0]] || pedidos[par[0]].at <= x.at) pedidos[par[0]] = { valor: par[1], at: x.at, enBuzon: true };
    });
    const acks = (t && t.commandAcks) || {};
    const ahora = Date.now();
    Object.keys(acks).forEach(k => {
        const v = acks[k] || {};
        if (v.status !== "applied") return;
        const at = Number(v.timestamp) || 0;
        if (!at || ahora - at > 45000) return;
        const par = comandoAInterruptor(v.command);
        if (!par) return;
        if (!pedidos[par[0]] || pedidos[par[0]].at < at) pedidos[par[0]] = { valor: par[1], at, enBuzon: false };
    });
    sidebar.querySelectorAll(".policy-switch").forEach(sw => {
        const campo = sw.getAttribute("data-policy");
        const row = sw.closest(".toggle-row");
        let marca = row ? row.querySelector(".ls-pendiente") : null;
        const p = pedidos[campo];
        if (!p || sw.checked === p.valor) {
            if (marca) marca.remove();
            return;
        }
        sw.checked = p.valor;
        if (!marca && row) {
            marca = document.createElement("small");
            marca.className = "ls-pendiente";
            marca.style.cssText = "color:#f0b429; font-size:11px; margin-left:6px; white-space:nowrap;";
            const span = row.querySelector("span");
            (span || row).appendChild(marca);
        }
        if (marca) {
            marca.textContent = p.enBuzon ? "⏳ pendiente" : "⏳ aplicando";
            marca.title = p.enBuzon
                ? "El comando está en el buzón del celular: todavía no lo aplicó."
                : "El celular ya lo aplicó; falta que reporte su estado nuevo.";
        }
    });
}

function haceCuanto(ms) {
    if (!ms) return "nunca";
    const s = Math.max(0, Math.round((Date.now() - ms) / 1000));
    if (s < 60) return "hace " + s + " s";
    const m = Math.round(s / 60);
    if (m < 90) return "hace " + m + " min";
    const h = Math.round(m / 60);
    if (h < 36) return "hace " + h + " h";
    return "hace " + Math.round(h / 24) + " días";
}

/**
 * Tarjeta «📡 Canal de comandos». Se calla cuando todo está bien (FCM y buzón vacío),
 * por la misma regla que la pestaña Inicio del celular: un aviso que se muestra siempre
 * no se mira. Cuando algo no está bien, dice QUÉ: si el equipo no tiene FCM y por qué,
 * si escucha su buzón en vivo, cuándo lo revisó por última vez y qué hay esperando.
 * Sin esto, "el panel no le manda nada a este celular" no se podía diagnosticar desde
 * el panel: el motivo de FCM (`fcmTokenError`) se publicaba desde el 2/9 y nadie lo dibujaba.
 */
function pintarCanalDeComandos(t) {
    const el = document.getElementById("device-command-channel");
    if (!el) return;
    const fcm = field(t, "fcmToken", "");
    const fcmErr = field(t, "fcmTokenError", "");
    const vivo = field(t, "mailboxLive", null);
    const vivoMotivo = field(t, "mailboxLiveReason", "");
    const ultimo = field(t, "mailboxLastCheckAt", 0);
    const resultado = field(t, "mailboxLastResult", "");
    const enCola = comandosEnBuzon(t);
    if (fcm && enCola.length === 0) {
        el.style.display = "none";
        el.textContent = "";
        return;
    }
    const lineas = [];
    if (!fcm) {
        lineas.push("⚠ Este celular no tiene FCM" + (fcmErr ? " — " + fcmErr : "") +
            ". Los comandos le llegan solo por su buzón.");
        if (vivo === true) lineas.push("✓ Escucha su buzón en vivo: los comandos se aplican en segundos mientras tenga red.");
        else if (vivo === false) lineas.push("⚠ Ahora NO está escuchando su buzón en vivo" + (vivoMotivo ? " (" + vivoMotivo + ")" : "") + ": lo revisa cada 15 min.");
        else lineas.push("Con su versión de LockSuite revisa el buzón cada 15 min. Desde 0.6.67 lo escucha en vivo.");
    }
    if (enCola.length) {
        const muestra = enCola.slice(0, 5).map(x =>
            x.command + (x.packages ? " " + x.packages : "") + " (" + haceCuanto(x.at) + ")").join(" · ");
        lineas.push("📬 " + enCola.length + " comando(s) esperando en su buzón: " + muestra +
            (enCola.length > 5 ? " · …" : ""));
    }
    if (ultimo) lineas.push("Último chequeo del buzón: " + haceCuanto(ultimo) + (resultado ? " — " + resultado : "") + ".");
    else if (enCola.length) lineas.push("Este equipo todavía no informó ningún chequeo del buzón (versión anterior a 0.6.67).");

    el.style.display = "block";
    el.style.borderLeft = "3px solid #f0b429";
    el.textContent = "";
    const h = document.createElement("h3");
    h.textContent = "📡 Canal de comandos";
    el.appendChild(h);
    lineas.forEach(txt => {
        const p = document.createElement("p");
        p.className = "hint-text";
        p.style.margin = "4px 0";
        p.textContent = txt;
        el.appendChild(p);
    });
}

/**
 * Lo que se le muestra al administrador cuando la Function rechaza un comando: sin el código interno
 * (`PIN_LOCKED:`, `SESSION_REVOKED:`…), que ya viene seguido de una explicación en castellano.
 */
function textoErrorServidor(msg) {
    return String(msg || "desconocido").replace(/^(PIN_LOCKED|SESSION_INVALID|SESSION_REVOKED):\s*/, "");
}

/** Aviso para el pedido de PIN cuando el anterior no era. `quedan` lo informa la Function. */
function avisoPinIncorrecto(quedan) {
    if (typeof quedan !== "number" || quedan > 3) return "PIN incorrecto. Intentá de nuevo.";
    if (quedan <= 0) return "PIN incorrecto. Si el próximo tampoco es, el panel queda bloqueado unos minutos para este celular.";
    return "PIN incorrecto. " + (quedan === 1 ? "Queda 1 intento" : `Quedan ${quedan} intentos`) + " antes del bloqueo temporal.";
}

async function runCommandOnDevice(e, t, n = null, a = null, i = null, extraParams = null) {
    a && (a.disabled = !0), setCommandStatus("Enviando comando al celular...");
    let d = verifiedDevicePins[e] || null,
        s = !1,
        o = "";
    const c = currentDevicesData[e],
        r = c && (c.model || c.info && c.info.model) || "Celular";
    for (;;) try {
        const idToken = await auth.currentUser.getIdToken();
        const payload = {
            deviceId: e,
            command: t,
            packages: n ? (Array.isArray(n) ? n.join(",") : String(n)) : null,
            devicePin: d,
            rememberDevice: s
        };
        if (extraParams) {
            Object.assign(payload, extraParams);
        }
        
        const response = await fetch(SEND_COMMAND_URL, {
            method: "POST",
            headers: {
                "Content-Type": "application/json",
                "Authorization": `Bearer ${idToken}`
            },
            body: JSON.stringify(payload)
        });

        if (!response.ok) {
            const errData = await response.json().catch(() => ({}));
            const errMsg = errData.error || `HTTP_${response.status}`;
            const fallo = new Error(errMsg);
            fallo.attemptsLeft = errData.attemptsLeft;
            throw fallo;
        }

        // Un 200 ilegible (un proxy, un corte a mitad de camino) no puede terminar en un error críptico.
        const resData = await response.json().catch(() => null);
        if (!resData || typeof resData !== "object") {
            throw new Error("el servidor contestó algo que el panel no entiende. Fijate si el cambio se aplicó antes de repetirlo.");
        }
        const commandId = resData.commandId;
        if (commandId) {
            // ─────────────────────────────────────────────────────────────────────
            // 26/10/2026 (B.95) — "EL PANEL NO MANDA LOS COMANDOS".
            //
            // B.94 cortaba acá apenas la Cloud Function contestaba `queued: true`, con
            // el texto "Comando encolado en el buzón… hasta 15 min" y DESHACIENDO el
            // interruptor. Pero la Function contesta `queued: true` en CASI TODO comando:
            // significa "quedó la copia en el buzón", y esa copia se deja SIEMPRE, haya
            // salido el FCM o no. Resultado: en TODOS los celulares el panel decía que no
            // había llegado y volvía el interruptor atrás, aunque el equipo lo aplicara en
            // dos segundos. La pregunta que importa es otra: ¿salió el FCM?
            //
            //  · Salió  → se espera el ack del celular, como siempre (10 s).
            //  · No salió (equipo sin FCM, o FCM rechazado) → el comando va SOLO por el
            //    buzón. Un celular con LockSuite 0.6.67+ lo escucha en vivo y lo aplica en
            //    segundos; uno más viejo lo levanta en su vuelta de 15 min.
            //
            // En ningún caso "en cola" deshace el interruptor: el comando NO falló, está
            // en camino, y la barra ya muestra lo que el celular reporta (con la marca
            // «⏳ pendiente» mientras tanto, ver marcarInterruptoresPendientes()). Solo un
            // `failed`/`rejected` real llama a `i` (deshacer).
            // ─────────────────────────────────────────────────────────────────────
            const salioPorFcm = commandWentByFcm(resData);
            const isSelfUpdateCmd = (t === "UPDATE_LOCKSUITE" || t === "UPDATE_LOCKSUITE_BETA");
            // 3/9/2026: UPDATE_APP quedaba fuera de esta bandera, asi que se le
            // aplicaba el timeout corto y el mensaje generico. Ahora tiene su
            // propio camino: sigue en vivo el nodo updateFlow que el celular
            // publica, que es LO MISMO que el usuario ve en la pantalla del
            // telefono. Era el pedido textual del dueno: "tiene que pasar lo
            // mismo que si el usuario actualiza desde su cel".
            const isAppUpdateCmd = (t === "UPDATE_APP");
            // Un celular sin FCM que ya escucha su buzón en vivo (lo reporta en
            // `mailboxLive`) lo aplica en segundos: vale la pena esperarlo un rato. Uno
            // que no (versión vieja) recién lo ve en su vuelta de 15 min: esperarlo con
            // el botón trabado no sirve de nada, se avisa y se sigue en segundo plano.
            const buzonEnVivo = !!(c && field(c, "mailboxLive", false) === true);
            // Sin FCM y sin escucha en vivo, no hay a quién esperar: ni siquiera la
            // autoactualización (llega en la vuelta de 15 min del Worker).
            const sinNadieQueEscuche = !salioPorFcm && !buzonEnVivo;
            const timeoutMs = sinNadieQueEscuche ? 1500 : (isSelfUpdateCmd ? 120000 : (salioPorFcm ? 10000 : 25000));
            const motivoBuzon = describeFcmError(resData.fcmError);
            if (salioPorFcm) {
                setCommandStatus(isSelfUpdateCmd ? "Esperando descarga y actualización del celular..." : "Comando enviado. Esperando respuesta del celular...");
            } else {
                setCommandStatus("⏳ Este celular no recibe FCM" + motivoBuzon + ": el comando quedó en su buzón. Esperando que lo levante...");
            }
            const ackRef = database.ref(`devices/${e}/commandAcks/${commandId}`);
            const timeoutId = setTimeout(() => {
                ackRef.off();
                if (isSelfUpdateCmd && !sinNadieQueEscuche) {
                    setCommandStatus("✓ Comando enviado. El celular se está actualizando en segundo plano.");
                } else {
                    // ⚠️ NO PONER UN ✓ ACA. Esto NO es un exito: es silencio.
                    //
                    // Hasta el 3/9/2026 decia "✓ Comando enviado (sin confirmacion
                    // del celular)", con tilde verde. Es indistinguible de que haya
                    // funcionado, y es exactamente lo que el dueno reporto como
                    // "mando actualizar desde la web y no pasa nada": el panel
                    // decia que si. Un equipo que no contesta esta dormido, sin red,
                    // o con el canal de comandos desincronizado — y esa ultima causa
                    // (B.26) se arregla con el boton "Re-vincular".
                    // 22/9/2026: el comando no se pierde — quedó en el buzón del equipo
                    // (devices/<id>/pendingCommands) y se aplica solo cuando se conecte.
                    // 26/10/2026: y el panel lo sigue esperando en segundo plano, así que
                    // cuando el celular lo aplica, lo dice acá mismo.
                    setCommandStatus(salioPorFcm
                        ? "⏳ El celular no confirmó en 10 s (dormido o sin red). El comando NO se perdió: quedó en su buzón y se aplica solo cuando se conecte (hasta 15 min). Te aviso acá cuando lo confirme. Si nunca llega, revisá el aviso de canal de comandos y probá \"Re-vincular\"."
                        : (buzonEnVivo
                            ? "⏳ Sigue en el buzón: el celular no lo levantó todavía (dormido o sin red). Se aplica solo cuando se conecte; te aviso acá cuando lo confirme."
                            : "⏳ En el buzón del celular" + motivoBuzon + ". Este equipo todavía no escucha su buzón en vivo (LockSuite anterior a 0.6.67): lo levanta en su próxima vuelta, hasta 15 min. Te aviso acá cuando lo aplique."));
                    seguirAckEnSegundoPlano(e, commandId, t);
                }
                if (a) a.disabled = false;
            }, timeoutMs);

            ackRef.on("value", (snap) => {
                if (!snap.exists()) return;
                const v = snap.val() || {};
                const status = v.status;
                // "sent" y "queued" NO son desenlaces: los escribe la Cloud Function antes
                // de contestar, así que casi siempre son lo primero que se ve. Se sigue
                // esperando el del celular.
                if (status === "applied") {
                    clearTimeout(timeoutId);
                    ackRef.off();
                    if (isAppUpdateCmd) {
                        // El ack "applied" de UPDATE_APP solo dice que el flujo
                        // ARRANCO. Lo que importa recien pasa despues, y el
                        // celular lo publica en vivo: seguirlo.
                        setCommandStatus("El celular abrió Google Play. Siguiendo la actualización...");
                        followUpdateFlow(e, a, i);
                    } else {
                        setCommandStatus(salioPorFcm
                            ? "✓ Comando aplicado con éxito en el celular"
                            : "✓ Comando aplicado en el celular (llegó por el buzón)");
                        if (a) a.disabled = false;
                    }
                } else if (status === "failed" || status === "rejected") {
                    clearTimeout(timeoutId);
                    ackRef.off();
                    const reason = v.reason ? ` (${v.reason})` : "";
                    const prefix = status === "rejected" ? "✗ El comando fue rechazado por el celular" : "✗ El comando falló en el celular";
                    setCommandStatus(prefix + reason);
                    if (a) a.disabled = false;
                    if (i) i();
                }
            });
            return true;
        } else {
            setCommandStatus("✓ Comando enviado");
            setTimeout(() => {
                "✓ Comando enviado" === sidebarStatusMsg.textContent && setCommandStatus("");
                if (a) a.disabled = false;
                if (i) i();
            }, 4000);
            return true;
        }
    } catch (err) {
        // 22/9/2026: este catch se llamaba `e`, igual que el parámetro con el id del
        // equipo. `verifiedDevicePins[e]` guardaba y borraba el PIN con la clave del
        // ERROR ("Error: PIN_REQUIRED"), así que el PIN nunca quedaba recordado por
        // equipo y un PIN equivocado no se olvidaba: se volvía a pedir de más.
        if ("PIN_REQUIRED" === err.message || "PIN_INCORRECT" === err.message) {
            if ("PIN_INCORRECT" === err.message) {
                delete verifiedDevicePins[e];
            }
            o = "PIN_INCORRECT" === err.message ? avisoPinIncorrecto(err.attemptsLeft) : "";
            const t = await showPinModal(r, o);
            if (!t) {
                setCommandStatus("Cancelado — PIN requerido.");
                if (a) a.disabled = false;
                if (i) i();
                return false;
            }
            d = t.pin, s = t.remember;
            verifiedDevicePins[e] = t.pin;
            const dHash = c && (c.pinHash || (c.info && c.info.pinHash));
            if (dHash) {
                verifiedDevicePinHashes[e] = dHash;
            }
            continue;
        }
        // La nube no tiene el PIN de este celular (B.104): se dice como es, no con el código crudo.
        if ("DEVICE_PIN_NOT_ENROLLED" === err.message) {
            setCommandStatus("✗ " + TEXTO_PIN_NO_PUBLICADO);
            if (a) a.disabled = false;
            if (i) i();
            return false;
        }
        // Bloqueado por demasiados PIN malos: el que quedó recordado no sirve (30/12/2026, B.173).
        if (/^PIN_LOCKED/.test(err.message || "")) delete verifiedDevicePins[e];
        setCommandStatus("✗ Error: " + textoErrorServidor(err.message));
        if (a) a.disabled = false;
        if (i) i();
        return false;
    }
}

let activeUpdateModalDeviceId = null;
let activeUpdateModalSearchQuery = "";

function openAppsUpdateModal(deviceId, deviceData) {
    activeUpdateModalDeviceId = deviceId;
    activeUpdateModalSearchQuery = "";
    subscribeDeviceApps(deviceId);
    
    const modal = document.getElementById("apps-update-modal");
    const title = document.getElementById("apps-update-device-name");
    const searchInput = document.getElementById("apps-update-search");
    const closeBtn = document.getElementById("apps-update-close");
    const statusMsg = document.getElementById("apps-update-status-msg");
    
    const deviceName = deviceData.deviceName || (deviceData.info && deviceData.info.deviceName) || deviceData.model || (deviceData.info && deviceData.info.model) || "Celular";
    title.textContent = `Dispositivo: ${deviceName} (${deviceId})`;
    
    searchInput.value = "";
    if (statusMsg) statusMsg.textContent = "";
    modal.classList.remove("hidden");
    
    closeBtn.onclick = () => {
        modal.classList.add("hidden");
        activeUpdateModalDeviceId = null;
        if (!selectedDeviceId) unsubscribeDeviceApps();
    };
    
    searchInput.oninput = (ev) => {
        activeUpdateModalSearchQuery = ev.target.value.toLowerCase();
        renderAppsUpdateModalList(appsOf(currentDevicesData[deviceId] || deviceData, deviceId));
    };
    
    renderAppsUpdateModalList(appsOf(deviceData, deviceId));
}

function renderAppsUpdateModalList(apps) {
    const listContainer = document.getElementById("apps-update-list");
    if (!listContainer) return;
    listContainer.innerHTML = "";
    
    // 1. Entrada especial para LockSuite
    const lockSuiteItem = document.createElement("div");
    lockSuiteItem.className = "apps-update-item";
    lockSuiteItem.style.backgroundColor = "rgba(41, 128, 185, 0.15)";
    lockSuiteItem.style.border = "1px solid rgba(41, 128, 185, 0.3)";
    
    lockSuiteItem.innerHTML = `
        <div style="display: flex; align-items: center; gap: 10px; min-width: 0; flex: 1;">
            <div style="width: 32px; height: 32px; border-radius: 6px; background-color: var(--accent); display: flex; align-items: center; justify-content: center; font-size: 16px;">🛡️</div>
            <div style="min-width: 0; flex: 1;">
                <p style="margin: 0; font-weight: bold; color: var(--text-light); font-size: 13px;">LockSuite (MDM Principal)</p>
                <p style="margin: 0; color: var(--text-gray); font-size: 10px; text-overflow: ellipsis; overflow: hidden; white-space: nowrap;">com.ejemplo.locksuite</p>
            </div>
        </div>
    `;
    
    const lockSuiteBtn = document.createElement("button");
    lockSuiteBtn.className = "apps-update-btn";
    lockSuiteBtn.style.backgroundColor = "#2980b9";
    lockSuiteBtn.style.color = "white";
    lockSuiteBtn.textContent = "Actualizar MDM";
    lockSuiteBtn.addEventListener("click", (evt) => {
        evt.stopPropagation();
        if (confirm("¿Enviar comando de actualización de LockSuite al celular?")) {
            runCommandOnDevice(activeUpdateModalDeviceId, "UPDATE_LOCKSUITE", null, lockSuiteBtn);
        }
    });
    lockSuiteItem.appendChild(lockSuiteBtn);
    
    if (!activeUpdateModalSearchQuery || "locksuite".includes(activeUpdateModalSearchQuery) || "com.ejemplo.locksuite".includes(activeUpdateModalSearchQuery)) {
        listContainer.appendChild(lockSuiteItem);
    }
    
    // 2. Lista de otras aplicaciones instaladas
    const t = Object.values(apps).filter(e => "com.android.vending" !== e.packageName);
    t.sort((a, b) => (a.label || "").localeCompare(b.label || ""));
    
    const filtered = t.filter(e => (e.label || "").toLowerCase().includes(activeUpdateModalSearchQuery) || (e.packageName || "").toLowerCase().includes(activeUpdateModalSearchQuery));
    
    if (filtered.length === 0 && listContainer.children.length === 0) {
        listContainer.innerHTML = '<p class="loading-text" style="text-align: center; color: var(--text-gray); margin-top: 20px;">Ninguna aplicación coincide con la búsqueda.</p>';
        return;
    }
    
    filtered.forEach(app => {
        const item = document.createElement("div");
        item.className = "apps-update-item";
        
        const label = app.label || "Sin nombre";
        const pkg = app.packageName;
        const iconUrl = getAppIconUrl(pkg);
        
        item.innerHTML = `
            <div style="display: flex; align-items: center; gap: 10px; min-width: 0; flex: 1;">
                <img src="${escapeHtml(iconUrl)}" style="width: 32px; height: 32px; border-radius: 6px; object-fit: contain; background-color: rgba(255, 255, 255, 0.05); padding: 2px;" />
                <div style="min-width: 0; flex: 1;">
                    <p style="margin: 0; font-weight: bold; color: var(--text-light); font-size: 13px; text-overflow: ellipsis; overflow: hidden; white-space: nowrap;" title="${escapeHtml(label)}">${escapeHtml(label)}</p>
                    <p style="margin: 0; color: var(--text-gray); font-size: 10px; text-overflow: ellipsis; overflow: hidden; white-space: nowrap;" title="${escapeHtml(pkg)}">${escapeHtml(pkg)}</p>
                </div>
            </div>
        `;
        
        const updateBtn = document.createElement("button");
        updateBtn.className = "apps-update-btn";
        updateBtn.style.backgroundColor = "#16a085";
        updateBtn.style.color = "white";
        updateBtn.textContent = "Actualizar";
        updateBtn.addEventListener("click", (evt) => {
            evt.stopPropagation();
            if (confirm(`¿Enviar comando para actualizar "${label}"? El celular abrirá temporalmente la Play Store y se cerrará automáticamente al finalizar la instalación.`)) {
                runCommandOnDevice(activeUpdateModalDeviceId, "UPDATE_APP", [pkg], updateBtn);
            }
        });
        
        item.appendChild(updateBtn);
        listContainer.appendChild(item);
    });
}

function showPinModal(e, t) {
    return new Promise(n => {
        function a() {
            pinModalConfirm.removeEventListener("click", i), pinModalCancel.removeEventListener("click", d), pinModalInput.removeEventListener("keydown", s), pinModal.classList.add("hidden")
        }

        function i() {
            const e = pinModalInput.value.trim();
            e ? (a(), n({
                pin: e,
                remember: pinModalRemember.checked
            })) : pinModalError.textContent = "Ingresá el PIN."
        }

        function d() {
            a(), n(null)
        }

        function s(e) {
            "Enter" === e.key && i(), "Escape" === e.key && d()
        }
        pinModalDeviceName.textContent = e, pinModalInput.value = "", pinModalRemember.checked = !1, pinModalError.textContent = t || "", pinModal.classList.remove("hidden"), pinModalInput.focus(), pinModalConfirm.addEventListener("click", i), pinModalCancel.addEventListener("click", d), pinModalInput.addEventListener("keydown", s)
    })
}

function traducirErrorAuth(e) {
    return {
        "auth/invalid-email": "Email inválido.",
        "auth/user-not-found": "No existe una cuenta con ese email.",
        "auth/wrong-password": "Contraseña incorrecta.",
        "auth/invalid-credential": "Email o contraseña incorrectos.",
        "auth/too-many-requests": "Demasiados intentos. Probá de nuevo en unos minutos."
    } [e] || "No se pudo iniciar sesión."
}
appSearchInput.addEventListener("input", e => {
    currentSearchQuery = e.target.value.toLowerCase(), selectedDeviceId && currentDevicesData[selectedDeviceId] && renderAppsList(appsOf(currentDevicesData[selectedDeviceId], selectedDeviceId))
});
document.querySelectorAll(".apps-filters .filter-chip").forEach(btn => {
    btn.addEventListener("click", () => {
        document.querySelectorAll(".apps-filters .filter-chip").forEach(b => b.classList.remove("active"));
        btn.classList.add("active");
        currentAppFilter = btn.getAttribute("data-filter");
        if (selectedDeviceId && currentDevicesData[selectedDeviceId]) {
            renderAppsList(appsOf(currentDevicesData[selectedDeviceId], selectedDeviceId));
        }
    });
});
saveNameBtn.addEventListener("click", async () => {
    if (!selectedDeviceId) return;
    const e = deviceNameInput.value.trim();
    saveNameBtn.disabled = !0, sidebarStatusMsg.textContent = "Guardando nombre...";
    try {
        await database.ref(`devices/${selectedDeviceId}`).update({
            deviceName: e
        }), await database.ref(`devices/${selectedDeviceId}/info`).update({
            deviceName: e
        }).catch(() => {}), sidebarStatusMsg.textContent = "✓ Nombre guardado con éxito.", setTimeout(() => {
            sidebarStatusMsg.textContent.includes("✓") && (sidebarStatusMsg.textContent = "")
        }, 4e3)
    } catch (e) {
        sidebarStatusMsg.textContent = "✗ Error al guardar: " + e.message
    } finally {
        saveNameBtn.disabled = !1
    }
}), sidebar.addEventListener("change", e => {
    if (!e.target.classList.contains("policy-switch")) return;
    const t = e.target,
        n = t.getAttribute("data-policy"),
        a = t.checked;
    // Suspensión de LockSuite: no es un bloqueo más, apaga todos los demás.
    // Va aparte del mapa genérico porque necesita confirmación explícita y un
    // texto que diga con todas las letras qué implica.
    // Kiosco real: es la unica opcion del panel que puede dejar un equipo sin forma de
    // marcar el codigo de recuperacion. Se pide confirmacion explicita al ENCENDERLO.
    // Apagar el tactil es la unica opcion que puede dejar un equipo sin forma de operarlo
    // en la mano. Se confirma al APAGARLO (o sea cuando el interruptor queda en false).
    if (n === "nokiaTouchEnabled" && !a) {
        if (!confirm(
            "¿Apagar el táctil del launcher en este equipo?\n\n" +
            "La pantalla de inicio va a responder únicamente a las teclas físicas.\n\n" +
            "⚠️ Si este celular NO tiene cruceta ni teclas de navegación, la pantalla de inicio " +
            "va a quedar manejable solo desde este panel.\n\n" +
            "Salida de emergencia en el equipo: mantener 3 segundos el dedo en la esquina " +
            "superior derecha abre la pantalla de administrador."
        )) {
            t.checked = true;
            return;
        }
    }
    if (n === "kioskLockTaskEnabled" && a) {
        if (!confirm(
            "¿Anclar este equipo al launcher kosher?\n\n" +
            "A partir de ahora Android va a permitir abrir ÚNICAMENTE las apps de la lista " +
            "permitida. Ninguna notificación ni enlace va a poder abrir otra cosa.\n\n" +
            "⚠️ IMPORTANTE: si el marcador telefónico NO está en la lista de apps permitidas, " +
            "en este equipo no se va a poder marcar el código de recuperación *#*#9999#*#*.\n\n" +
            "Revisá la lista de apps antes de continuar."
        )) {
            t.checked = false;
            return;
        }
    }
    if (n === "iabFinderEnforce" && a) {
        if (!confirm(
            "A partir de ahora el detector de navegadores embebidos va a BLOQUEAR de verdad en este celular.\n\n" +
            "Antes de seguir, mirá la auditoría en la ficha completa: un falso positivo puede dejar una " +
            "app sin funcionar sin mensaje que lo explique.\n\n¿Seguimos?"
        )) {
            t.checked = false;
            return;
        }
    }
    if (n === "locksuiteSuspended") {
        if (a && !confirm("¿Suspender LockSuite en este celular?\n\nSe van a levantar TODAS las restricciones y a desbloquear todas las aplicaciones, incluidas las protecciones que impiden desinstalar LockSuite y restaurar de fábrica. Mientras dure la suspensión el equipo queda sin ninguna protección.\n\nAl desactivarla, todo vuelve exactamente a como estaba.")) {
            t.checked = false;
            return;
        }
        t.disabled = true;
        runCommandOnDevice(selectedDeviceId, a ? "SUSPEND_LOCKSUITE" : "RESUME_LOCKSUITE", null, t, () => {
            t.checked = !a;
        });
        return;
    }
    const i = {
            playStoreAppBlocked: ["BLOCK_PLAY_STORE_APP", "UNBLOCK_PLAY_STORE_APP"],
            playStoreAccessibilityBlocked: ["BLOCK_PLAY_STORE_ACCESSIBILITY", "UNBLOCK_PLAY_STORE_ACCESSIBILITY"],
            playStoreOpenNoImages: ["ENABLE_PLAY_STORE_OPEN_NO_IMAGES", "DISABLE_PLAY_STORE_OPEN_NO_IMAGES"],
            classicStoreEnabled: ["ENABLE_CLASSIC_STORE", "DISABLE_CLASSIC_STORE"],
            factoryResetBlocked: ["BLOCK_FACTORY_RESET", "UNBLOCK_FACTORY_RESET"],
            frpEnabled: ["ENABLE_FRP", "DISABLE_FRP"],
            installAppsBlocked: ["BLOCK_INSTALL_APPS", "UNBLOCK_INSTALL_APPS"],
            uninstallAppsBlocked: ["BLOCK_UNINSTALL_APPS", "UNBLOCK_UNINSTALL_APPS"],
            adbBlocked: ["BLOCK_ADB", "UNBLOCK_ADB"],
            userSwitchBlocked: ["BLOCK_USER_SWITCH", "UNBLOCK_USER_SWITCH"],
            modifyAccountsBlocked: ["BLOCK_MODIFY_ACCOUNTS", "UNBLOCK_MODIFY_ACCOUNTS"],
            safeBootBlocked: ["BLOCK_SAFE_BOOT", "UNBLOCK_SAFE_BOOT"],
            unknownSourcesBlocked: ["BLOCK_UNKNOWN_SOURCES", "UNBLOCK_UNKNOWN_SOURCES"],
            wifiBlocked: ["BLOCK_WIFI", "UNBLOCK_WIFI"],
            vpnBlocked: ["BLOCK_VPN", "UNBLOCK_VPN"],
            appsControlBlocked: ["BLOCK_APPS_CONTROL", "UNBLOCK_APPS_CONTROL"],
            adjustVolumeBlocked: ["BLOCK_VOLUME", "UNBLOCK_VOLUME"],
            cameraDisabled: ["DISABLE_CAMERA", "ENABLE_CAMERA"],
            screenCaptureBlocked: ["BLOCK_SCREEN_CAPTURE", "UNBLOCK_SCREEN_CAPTURE"],
            statusBarDisabled: ["DISABLE_STATUSBAR", "ENABLE_STATUSBAR"],
            keyguardDisabled: ["DISABLE_KEYGUARD", "ENABLE_KEYGUARD"],
            internetBlocked: ["BLOCK_INTERNET", "UNBLOCK_INTERNET"],
            browsersSuspended: ["SUSPEND_BROWSERS", "UNSUSPEND_BROWSERS"],
            systemWebViewSuspended: ["SUSPEND_SYSTEM_WEBVIEW", "UNSUSPEND_SYSTEM_WEBVIEW"],
            bluetoothBlocked: ["BLOCK_BLUETOOTH", "UNBLOCK_BLUETOOTH"],
            bluetoothSharingBlocked: ["BLOCK_BLUETOOTH_SHARING", "UNBLOCK_BLUETOOTH_SHARING"],
            externalMediaBlocked: ["BLOCK_EXTERNAL_MEDIA", "UNBLOCK_EXTERNAL_MEDIA"],
            tetheringBlocked: ["BLOCK_TETHERING", "UNBLOCK_TETHERING"],
            adBlockingEnabled: ["ENABLE_ADBLOCK", "DISABLE_ADBLOCK"],
            hageziDohBypassBlocked: ["BLOCK_HAGEZI_DOH_BYPASS", "UNBLOCK_HAGEZI_DOH_BYPASS"],
            hageziNsfwBlocked: ["BLOCK_HAGEZI_NSFW", "UNBLOCK_HAGEZI_NSFW"],
            hageziGamblingFakeBlocked: ["BLOCK_HAGEZI_GAMBLING_FAKE", "UNBLOCK_HAGEZI_GAMBLING_FAKE"],
            chromePolicyEnabled: ["ENABLE_CHROME_POLICY", "DISABLE_CHROME_POLICY"],
            chromeWhitelistOnly: ["ENABLE_CHROME_WHITELIST_ONLY", "DISABLE_CHROME_WHITELIST_ONLY"],
            gifsBlocked: ["BLOCK_GIFS", "UNBLOCK_GIFS"],
            mapsImagesBlocked: ["BLOCK_MAPS_IMAGES", "UNBLOCK_MAPS_IMAGES"],
            assistantBlocked: ["BLOCK_ASSISTANT", "UNBLOCK_ASSISTANT"],
            whatsappMediaStrictBlocked: ["BLOCK_WHATSAPP_MEDIA_STRICT", "UNBLOCK_WHATSAPP_MEDIA_STRICT"],
            whatsappMediaBalancedBlocked: ["BLOCK_WHATSAPP_MEDIA_BALANCED", "UNBLOCK_WHATSAPP_MEDIA_BALANCED"],
            whatsappGroupLinksBlocked: ["BLOCK_WHATSAPP_GROUP_LINKS", "UNBLOCK_WHATSAPP_GROUP_LINKS"],
            whatsappExternalVideoBlocked: ["BLOCK_WHATSAPP_EXTERNAL_VIDEO", "UNBLOCK_WHATSAPP_EXTERNAL_VIDEO"],
            spotifyImagesBlocked: ["BLOCK_SPOTIFY_IMAGES", "UNBLOCK_SPOTIFY_IMAGES"],
            mercadoLibreClipsBlocked: ["BLOCK_MERCADOLIBRE_CLIPS", "UNBLOCK_MERCADOLIBRE_CLIPS"],
            sheinImagesBlocked: ["BLOCK_SHEIN_IMAGES", "UNBLOCK_SHEIN_IMAGES"],
            aliExpressImagesBlocked: ["BLOCK_ALIEXPRESS_IMAGES", "UNBLOCK_ALIEXPRESS_IMAGES"],
            cookidooImagesBlocked: ["BLOCK_COOKIDOO_IMAGES", "UNBLOCK_COOKIDOO_IMAGES"],
            zonapropImagesBlocked: ["BLOCK_ZONAPROP_IMAGES", "UNBLOCK_ZONAPROP_IMAGES"],
            myheritageImagesBlocked: ["BLOCK_MYHERITAGE_IMAGES", "UNBLOCK_MYHERITAGE_IMAGES"],
            safeShoppingEnabled: ["ENABLE_SAFE_SHOPPING", "DISABLE_SAFE_SHOPPING"],
            safeShoppingMercadoLibre: ["ENABLE_SAFE_SHOPPING_ML", "DISABLE_SAFE_SHOPPING_ML"],
            safeShoppingShein: ["ENABLE_SAFE_SHOPPING_SHEIN", "DISABLE_SAFE_SHOPPING_SHEIN"],
            safeShoppingAliExpress: ["ENABLE_SAFE_SHOPPING_ALIEXPRESS", "DISABLE_SAFE_SHOPPING_ALIEXPRESS"],
            safeShoppingAmazon: ["ENABLE_SAFE_SHOPPING_AMAZON", "DISABLE_SAFE_SHOPPING_AMAZON"],
            safeShoppingAirbnb: ["ENABLE_SAFE_SHOPPING_AIRBNB", "DISABLE_SAFE_SHOPPING_AIRBNB"],
            safeShoppingBooking: ["ENABLE_SAFE_SHOPPING_BOOKING", "DISABLE_SAFE_SHOPPING_BOOKING"],
            whatsappBlockStatus: ["BLOCK_WHATSAPP_STATUS", "UNBLOCK_WHATSAPP_STATUS"],
            whatsappBlockChannels: ["BLOCK_WHATSAPP_CHANNELS", "UNBLOCK_WHATSAPP_CHANNELS"],
            mercadoPagoBlockOffers: ["BLOCK_MERCADOPAGO_OFFERS", "UNBLOCK_MERCADOPAGO_OFFERS"],
            mercadoPagoBlockOffersAccessibility: ["BLOCK_MP_OFFERS_ACCESSIBILITY", "UNBLOCK_MP_OFFERS_ACCESSIBILITY"],
            mercadoPagoBlockOffersVpn: ["BLOCK_MP_OFFERS_VPN", "UNBLOCK_MP_OFFERS_VPN"],
            blockMlInMp: ["BLOCK_ML_IN_MP", "UNBLOCK_ML_IN_MP"],
            blockPopularNonKosher: ["BLOCK_POPULAR_NON_KOSHER", "UNBLOCK_POPULAR_NON_KOSHER"],
            hideSuspendedApps: ["ENABLE_HIDE_SUSPENDED_APPS", "DISABLE_HIDE_SUSPENDED_APPS"],
            stealthModeEnabled: ["ENABLE_STEALTH", "DISABLE_STEALTH"],
            kosherLauncherEnabled: ["ENABLE_KOSHER_LAUNCHER", "DISABLE_KOSHER_LAUNCHER"],
            accessibilityProtected: ["PROTECT_ACCESSIBILITY", "UNPROTECT_ACCESSIBILITY"],
            // Protecciones de Accesibilidad (17/8/2026)
            // 4/9/2026 — ajustes/actividad de la cuenta de Google (historial de YouTube).
            googleAccountWebBlocked: ["BLOCK_GOOGLE_ACCOUNT_WEB", "UNBLOCK_GOOGLE_ACCOUNT_WEB"],
            googleAccountBlockStrict: ["SET_GOOGLE_ACCOUNT_MODE_STRICT", "SET_GOOGLE_ACCOUNT_MODE_NORMAL"],
            captivePortalGuard: ["ENABLE_CAPTIVE_PORTAL_GUARD", "DISABLE_CAPTIVE_PORTAL_GUARD"],
            captivePortalCoverImages: ["ENABLE_CAPTIVE_PORTAL_IMAGES", "DISABLE_CAPTIVE_PORTAL_IMAGES"],
            // Modo lista blanca (8/9/2026). Ojo con el orden de whitelistEnforce: el
            // switch ENCENDIDO significa "bloquear de verdad" (SET_WHITELIST_ENFORCE) y
            // APAGADO significa "solo simular". Es el inverso del campo que reporta el
            // celular (whitelistSimulation) y está resuelto en updateSidebarUI.
            //
            // A propósito NO está en el mapa de GRUPOS: encender el filtro estricto
            // sobre un grupo entero con un clic es justo la clase de acción que B.12
            // decidió no ofrecer, y acá el costo de equivocarse es toda la flota sin
            // internet a la vez.
            whitelistEnabled: ["ENABLE_WHITELIST_MODE", "DISABLE_WHITELIST_MODE"],
            whitelistEnforce: ["SET_WHITELIST_ENFORCE", "SET_WHITELIST_SIMULATION"],
            whitelistSharedCdn: ["ENABLE_WHITELIST_SHARED_CDN", "DISABLE_WHITELIST_SHARED_CDN"],
            contactPhotoPickerBlocked: ["BLOCK_CONTACT_PHOTO_PICKER", "UNBLOCK_CONTACT_PHOTO_PICKER"],
            geminiMessagesBlocked: ["BLOCK_GEMINI_MESSAGES", "UNBLOCK_GEMINI_MESSAGES"],
            santanderBlocked: ["BLOCK_SANTANDER", "UNBLOCK_SANTANDER"],
            localeChangeBlocked: ["BLOCK_LOCALE_CHANGE", "UNBLOCK_LOCALE_CHANGE"],
            settingsEvasionEnabled: ["ENABLE_SETTINGS_EVASION", "DISABLE_SETTINGS_EVASION"],
            accBounceSettings: ["ENABLE_ACC_BOUNCE_SETTINGS", "DISABLE_ACC_BOUNCE_SETTINGS"],
            accNag: ["ENABLE_ACC_NAG", "DISABLE_ACC_NAG"],
            persistentNotificationsEnabled: ["ENABLE_PERSISTENT_NOTIFICATIONS", "DISABLE_PERSISTENT_NOTIFICATIONS"],
            accSuspendAll: ["ENABLE_ACC_SUSPEND_ALL", "DISABLE_ACC_SUSPEND_ALL"],
            bootGateWaitAccessibility: ["ENABLE_BOOT_GATE_ACCESSIBILITY", "DISABLE_BOOT_GATE_ACCESSIBILITY"],
            iabFinderEnabled: ["ENABLE_IAB_FINDER", "DISABLE_IAB_FINDER"],
            iabFinderStrict: ["SET_IAB_MODE_STRICT", "SET_IAB_MODE_STANDARD"],
            iabFinderEnforce: ["DISABLE_IAB_SIMULATION", "ENABLE_IAB_SIMULATION"],
            // Arranque protegido
            bootGateEnabled: ["ENABLE_BOOT_GATE", "DISABLE_BOOT_GATE"],
            // Kiosco real del SO (2/9/2026, copiado de A Bloq)
            kioskLockTaskEnabled: ["ENABLE_KIOSK_LOCK_TASK", "DISABLE_KIOSK_LOCK_TASK"],
            nokiaKeypadMode: ["ENABLE_NOKIA_MODE", "DISABLE_NOKIA_MODE"],
            // Ojo con el sentido: el interruptor dice "táctil habilitado", asi que
            // encenderlo manda ENABLE y apagarlo manda DISABLE, al reves que un "bloquear".
            nokiaTouchEnabled: ["ENABLE_NOKIA_TOUCH", "DISABLE_NOKIA_TOUCH"],
            // ── Restricciones del registro declarativo (app/mdm/PolicySpec.kt) ──
            // Esta tabla se corresponde 1 a 1 con esa lista y con ALLOWED_COMMANDS de
            // functions/index.js. Si agregás una restricción allá, agregala en los tres.
            privateDnsBlocked: ["BLOCK_PRIVATE_DNS", "UNBLOCK_PRIVATE_DNS"],
            smsBlocked: ["BLOCK_SMS", "UNBLOCK_SMS"],
            outgoingCallsBlocked: ["BLOCK_OUTGOING_CALLS", "UNBLOCK_OUTGOING_CALLS"],
            configLocationBlocked: ["BLOCK_CONFIG_LOCATION", "UNBLOCK_CONFIG_LOCATION"],
            shareLocationBlocked: ["BLOCK_SHARE_LOCATION", "UNBLOCK_SHARE_LOCATION"],
            autofillBlocked: ["BLOCK_AUTOFILL", "UNBLOCK_AUTOFILL"],
            contentCaptureBlocked: ["BLOCK_CONTENT_CAPTURE", "UNBLOCK_CONTENT_CAPTURE"],
            assistContentBlocked: ["BLOCK_ASSIST_CONTENT", "UNBLOCK_ASSIST_CONTENT"],
            printingBlocked: ["BLOCK_PRINTING", "UNBLOCK_PRINTING"],
            usbFileTransferBlocked: ["BLOCK_USB_FILE_TRANSFER", "UNBLOCK_USB_FILE_TRANSFER"],
            dataRoamingBlocked: ["BLOCK_DATA_ROAMING", "UNBLOCK_DATA_ROAMING"],
            airplaneModeBlocked: ["BLOCK_AIRPLANE_MODE", "UNBLOCK_AIRPLANE_MODE"],
            ambientDisplayBlocked: ["BLOCK_AMBIENT_DISPLAY", "UNBLOCK_AMBIENT_DISPLAY"],
            systemErrorDialogsBlocked: ["BLOCK_SYSTEM_ERROR_DIALOGS", "UNBLOCK_SYSTEM_ERROR_DIALOGS"],
            setWallpaperBlocked: ["BLOCK_SET_WALLPAPER", "UNBLOCK_SET_WALLPAPER"],
            setUserIconBlocked: ["BLOCK_SET_USER_ICON", "UNBLOCK_SET_USER_ICON"],
            configCredentialsBlocked: ["BLOCK_CONFIG_CREDENTIALS", "UNBLOCK_CONFIG_CREDENTIALS"],
            configCellBroadcastsBlocked: ["BLOCK_CONFIG_CELL_BROADCASTS", "UNBLOCK_CONFIG_CELL_BROADCASTS"],
            outgoingBeamBlocked: ["BLOCK_OUTGOING_BEAM", "UNBLOCK_OUTGOING_BEAM"],
            unmuteMicrophoneBlocked: ["BLOCK_UNMUTE_MICROPHONE", "UNBLOCK_UNMUTE_MICROPHONE"],
            removeManagedProfileBlocked: ["BLOCK_REMOVE_MANAGED_PROFILE", "UNBLOCK_REMOVE_MANAGED_PROFILE"],
            addCloneProfileBlocked: ["BLOCK_ADD_CLONE_PROFILE", "UNBLOCK_ADD_CLONE_PROFILE"],
            addPrivateSpaceBlocked: ["BLOCK_ADD_PRIVATE_SPACE", "UNBLOCK_ADD_PRIVATE_SPACE"],
            watermarkEnabled: ["ENABLE_WATERMARK", "DISABLE_WATERMARK"]
        } [n];
    if (!i) return;
    const d = a ? i[0] : i[1];
    t.disabled = !0, runCommandOnDevice(selectedDeviceId, d, null, t, () => {
        t.checked = !a
    })
}), playstoreHidden.addEventListener("change", () => {
    const e = playstoreHidden.checked,
        t = e ? "HIDE_APP" : "UNHIDE_APP";
    playstoreHidden.disabled = !0, runCommandOnDevice(selectedDeviceId, t, ["com.android.vending"], playstoreHidden, () => {
        playstoreHidden.checked = !e
    })
}), playstoreSuspended.addEventListener("change", () => {
    const e = playstoreSuspended.checked,
        t = e ? "SUSPEND_APP" : "UNSUSPEND_APP";
    playstoreSuspended.disabled = !0, runCommandOnDevice(selectedDeviceId, t, ["com.android.vending"], playstoreSuspended, () => {
        playstoreSuspended.checked = !e
    })
});
const hideSuspendedAppsToggle = document.getElementById("hide-suspended-apps-toggle");
if (hideSuspendedAppsToggle) {
    hideSuspendedAppsToggle.addEventListener("change", () => {
        const e = hideSuspendedAppsToggle.checked;
        hideSuspendedAppsToggle.disabled = !0;
        runCommandOnDevice(selectedDeviceId, "SET_HIDE_SUSPENDED_APPS", null, hideSuspendedAppsToggle, () => {
            hideSuspendedAppsToggle.checked = !e;
        }, { enabled: e });
    });
}
const sidebarDiagUploadToggle = document.getElementById("sidebar-diag-upload-toggle");
if (sidebarDiagUploadToggle) {
    sidebarDiagUploadToggle.addEventListener("change", () => {
        const e = sidebarDiagUploadToggle.checked;
        sidebarDiagUploadToggle.disabled = !0;
        runCommandOnDevice(selectedDeviceId, "SET_DIAGNOSTICS_UPLOAD", null, sidebarDiagUploadToggle, () => {
            sidebarDiagUploadToggle.checked = !e;
        }, { enabled: e });
    });
}

function formatTempInstallRemaining(ms) {
    const s = Math.max(0, Math.floor(Number(ms) / 1000));
    if (s < 60) return `${s} s`;
    const m = Math.floor(s / 60);
    if (m < 60) return `${m} min`;
    const h = Math.floor(m / 60);
    const remM = m % 60;
    if (h < 24) return remM ? `${h} h ${remM} min` : `${h} h`;
    const d = Math.floor(h / 24);
    const remH = h % 24;
    return remH ? `${d} d ${remH} h` : `${d} d`;
}

function updateTempInstallUI(deviceData) {
    const box = document.getElementById("temp-install-status");
    const startBtn = document.getElementById("temp-install-start-btn");
    if (!box) return;
    const activa = field(deviceData, "tempInstallActive", false) === true;
    const deadline = Number(field(deviceData, "tempInstallDeadline", 0)) || 0;
    const remRaw = field(deviceData, "tempInstallRemainingMs", null);
    const rem = activa
        ? (deadline > 0 ? Math.max(0, Math.min(deadline - Date.now(), remRaw != null ? Number(remRaw) : Infinity)) : Number(remRaw) || 0)
        : 0;
    const lastReason = field(deviceData, "tempInstallLastCloseReason", "");

    if (activa && rem > 0) {
        const vence = deadline > 0 ? new Date(deadline).toLocaleString("es-AR", {
            day: "2-digit", month: "2-digit", hour: "2-digit", minute: "2-digit"
        }) : "";
        box.innerHTML =
            `<div style="background:rgba(46,204,113,0.14); border:1px solid rgba(46,204,113,0.4); border-radius:8px; padding:9px; font-size:12px;">` +
            `<div style="color:#58D68D; font-weight:bold;">🔓 Habilitado ahora — faltan ${escapeHtml(formatTempInstallRemaining(rem))}</div>` +
            (vence ? `<div style="color:var(--text-gray); font-size:11px; margin-top:2px;">Se cierra solo: ${escapeHtml(vence)}</div>` : "") +
            `<button type="button" id="temp-install-stop-btn" class="action-btn" style="margin-top:8px; width:100%; background:#c0392b; color:#fff; border:none; padding:7px 10px; border-radius:7px; cursor:pointer; font-size:12px; font-weight:bold;">🔒 Bloquear ahora</button>` +
            `</div>`;
        if (startBtn) startBtn.textContent = "🔄 Reiniciar";
        const stopBtn = document.getElementById("temp-install-stop-btn");
        if (stopBtn) {
            stopBtn.addEventListener("click", () => {
                if (!selectedDeviceId) return;
                runCommandOnDevice(selectedDeviceId, "STOP_TEMP_INSTALL_WINDOW", null, stopBtn);
            });
        }
    } else {
        box.innerHTML = lastReason
            ? `<div style="font-size:11px; color:var(--text-gray);">Inactivo · último cierre: ${escapeHtml(String(lastReason))}</div>`
            : "";
        if (startBtn) startBtn.textContent = "🔓 Permitir";
    }
}

document.querySelectorAll(".temp-install-preset").forEach(btn => {
    btn.addEventListener("click", () => {
        const amtEl = document.getElementById("temp-install-amount");
        const unitEl = document.getElementById("temp-install-unit");
        if (amtEl) amtEl.value = btn.getAttribute("data-amt") || "30";
        if (unitEl) unitEl.value = btn.getAttribute("data-unit") || "60000";
    });
});

const tempInstallStartBtn = document.getElementById("temp-install-start-btn");
if (tempInstallStartBtn) {
    tempInstallStartBtn.addEventListener("click", () => {
        if (!selectedDeviceId) return;
        const amt = Number((document.getElementById("temp-install-amount") || {}).value);
        const unit = Number((document.getElementById("temp-install-unit") || {}).value);
        const durationMs = Math.round(amt * unit);
        const MIN = 60 * 1000;
        const MAX = 30 * 24 * 60 * 60 * 1000;
        if (!Number.isFinite(durationMs) || durationMs < MIN || durationMs > MAX) {
            alert("Elegí una duración entre 1 minuto y 30 días.");
            return;
        }
        const legible = formatTempInstallRemaining(durationMs);
        if (!confirm(`¿Desbloquear Google Play Store y permitir instalar apps durante ${legible}?\n\nAl vencer ese tiempo todo vuelve automáticamente a su bloqueo anterior.`)) {
            return;
        }
        runCommandOnDevice(selectedDeviceId, "START_TEMP_INSTALL_WINDOW", null, tempInstallStartBtn, null, { durationMs });
    });
}
const quickPolicySearch = document.getElementById("quick-policy-search");
function normPolicyText(str) {
    return String(str || "").normalize("NFD").replace(/[\u0300-\u036f]/g, "").toLowerCase().trim();
}
function filtrarPoliticasRapidas() {
    const panel = document.getElementById("panel-policies");
    if (!panel || !quickPolicySearch) return;
    const q = normPolicyText(quickPolicySearch.value);
    panel.querySelectorAll(".sidebar-card").forEach(card => {
        if (card.id === "device-command-channel") return;
        const rows = card.querySelectorAll(".toggle-row");
        if (!rows.length) {
            card.style.display = q ? "none" : "";
            return;
        }
        const h3 = card.querySelector("h3");
        const groupMatch = q && h3 && normPolicyText(h3.textContent).includes(q);
        let anyVisible = false;
        rows.forEach(row => {
            const inp = row.querySelector("[data-policy]");
            const policyKey = inp ? normPolicyText(inp.getAttribute("data-policy")) : "";
            const labelMatch = normPolicyText(row.textContent).includes(q) || (policyKey && policyKey.includes(q));
            const show = !q || groupMatch || labelMatch;
            row.style.display = show ? "" : "none";
            if (show) anyVisible = true;
        });
        card.style.display = (!q || anyVisible) ? "" : "none";
    });
}
if (quickPolicySearch) {
    quickPolicySearch.addEventListener("input", filtrarPoliticasRapidas);
}
sidebarAllowlistBtn.addEventListener("click", () => {
    const e = sidebarAllowlistInput.value.split(",").map(e => e.trim()).filter(Boolean);
    if (e.length === 0) {
        // La Function rechaza una lista vacía (30/12/2026, B.173): antes se pedía confirmación para algo
        // que después fallaba con un error. Lo que de verdad la vacía es el otro botón.
        setCommandStatus("✗ La lista no se puede mandar vacía. Para vaciarla usá «Desbloquear todas», " +
            "que además saca las suspensiones.");
        return;
    }
    sidebarAllowlistBtn.disabled = !0, runCommandOnDevice(selectedDeviceId, "UPDATE_ALLOWLIST", e, sidebarAllowlistBtn);
});
const updateFlowCancelBtn = document.getElementById("update-flow-cancel-btn");
if (updateFlowCancelBtn) {
    updateFlowCancelBtn.addEventListener("click", () => {
        if (!selectedDeviceId) return;
        updateFlowCancelBtn.disabled = true;
        runCommandOnDevice(selectedDeviceId, "CANCEL_UPDATE_APP", null, updateFlowCancelBtn);
    });
}
sidebarLockBtn.addEventListener("click", () => {
    sidebarLockBtn.disabled = !0, runCommandOnDevice(selectedDeviceId, "LOCK_DEVICE", null, sidebarLockBtn)
}), sidebarUnsuspendAllBtn.addEventListener("click", () => {
    if (confirm("¿Seguro que querés desbloquear todas las aplicaciones de este celular?")) {
        sidebarUnsuspendAllBtn.disabled = !0, runCommandOnDevice(selectedDeviceId, "UNSUSPEND_ALL_APPS", null, sidebarUnsuspendAllBtn)
    }
}), sidebarForgetPinBtn.addEventListener("click", async () => {
    if (selectedDeviceId) {
        sidebarForgetPinBtn.disabled = !0, sidebarStatusMsg.textContent = "Olvidando confianza del PIN...";
        try {
            // Borrado directo en la base de datos (no requiere Cloud Function)
            const adminUid = auth.currentUser && auth.currentUser.uid;
            if (adminUid) {
                await database.ref(`devices/${selectedDeviceId}/trustedAdmins/${adminUid}`).remove();
                await database.ref(`devices/${selectedDeviceId}/info/trustedAdmins/${adminUid}`).remove();
            }
            // 30/12/2026 (B.173): y el PIN que esta pestaña tenía en memoria. Sin esto el botón no
            // servía de nada: el comando siguiente lo volvía a mandar solo y no se pedía ningún PIN.
            delete verifiedDevicePins[selectedDeviceId];
            delete verifiedDevicePinHashes[selectedDeviceId];
            sidebarStatusMsg.textContent = "Confianza del PIN olvidada.";
        } catch (e) {
            sidebarStatusMsg.textContent = "Error al olvidar confianza: " + e.message
        } finally {
            sidebarForgetPinBtn.disabled = !1
        }
    }
}), sidebarUpdateLocksuiteBtn.addEventListener("click", () => {
    if (selectedDeviceId && currentDevicesData[selectedDeviceId]) {
        openAppsUpdateModal(selectedDeviceId, currentDevicesData[selectedDeviceId]);
    }
}), sidebarUpdateLocksuiteBetaBtn && sidebarUpdateLocksuiteBetaBtn.addEventListener("click", () => {
    if (!selectedDeviceId) return;
    if (confirm("¿Enviar actualización del canal BETA de LockSuite a este celular?")) {
        runCommandOnDevice(selectedDeviceId, "UPDATE_LOCKSUITE_BETA", null, sidebarUpdateLocksuiteBetaBtn);
    }
}), sidebarChangePinBtn.addEventListener("click", () => {
    const pin = sidebarNewPinInput.value.trim();
    if (!pin || pin.length < 4 || pin.length > 16 || !/^\d+$/.test(pin)) {
        alert("El PIN debe ser puramente numérico y tener entre 4 y 16 dígitos.");
        return;
    }
    if (!confirm("¿Seguro que querés cambiar el PIN de administrador de este celular?")) {
        return;
    }
    // 30/12/2026 (B.173): la Function cambia el verificador apenas acepta el comando, así que desde ese
    // momento el PIN recordado en esta pestaña es el VIEJO y el comando siguiente decía «PIN incorrecto»
    // sin que nadie hubiera escrito nada. Se recuerda el nuevo, como hace la ficha completa.
    const equipoDelPin = selectedDeviceId;
    runCommandOnDevice(equipoDelPin, "CHANGE_PIN", null, sidebarChangePinBtn, null, { newPin: pin })
        .then(aceptado => { if (aceptado) verifiedDevicePins[equipoDelPin] = pin; });
    sidebarNewPinInput.value = "";
}), auth.onAuthStateChanged(async e => {
    if (e && !e.isAnonymous) {
        loginError.textContent = "Verificando permisos...";
        const esHtml = v => String(v || "").replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);
        const leerFlag = async ruta => {
            try {
                const snap = await database.ref(ruta).once("value");
                return snap.exists() && !0 === snap.val();
            } catch (err) {
                const codigo = (err && (err.code || err.message)) || "";
                if (/permission_denied|PERMISSION_DENIED/i.test(codigo)) return !1;
                throw err;
            }
        };
        try {
            const autorizado = await leerFlag(`authorizedAdminsUids/${e.uid}`);
            if (!autorizado) {
                loginError.innerHTML = "Esta cuenta no está autorizada para administrar.<br>Cuenta: <b>" + esHtml(e.email || "(sin email)") +
                    "</b><br>UID: <b style=\"word-break:break-all\">" + esHtml(e.uid) + "</b><br>" +
                    "<span style=\"color:var(--text-gray)\">Para autorizarla: Firebase Console \u2192 Realtime Database \u2192 " +
                    "<code>authorizedAdminsUids</code> \u2192 agregar el UID de arriba con valor <code>true</code>.</span>";
                return void auth.signOut();
            }
            loginError.textContent = "", loginScreen.classList.add("hidden"), dashboardScreen.classList.remove("hidden"), startRealtimeSync()
        } catch (err) {
            loginError.textContent = "Error al verificar permisos: " + err.message, auth.signOut()
        }
    } else {
        if (e && e.isAnonymous) auth.signOut().catch(() => {});
        stopRealtimeSync(), closeDeviceSidebar(), dashboardScreen.classList.add("hidden"), loginScreen.classList.remove("hidden");
    }
}), loginButton.addEventListener("click", async () => {
    loginError.textContent = "";
    try {
        await auth.signInWithEmailAndPassword(emailInput.value.trim(), passwordInput.value)
    } catch (e) {
        loginError.textContent = traducirErrorAuth(e.code)
    }
}), googleLoginButton.addEventListener("click", async () => {
    loginError.textContent = "";
    try {
        const e = new firebase.auth.GoogleAuthProvider;
        // Dentro de la app Android (LockSuite Admin) el panel corre en un WebView donde
        // las ventanas nuevas están deshabilitadas a propósito (confinamiento kosher).
        // signInWithPopup necesita window.open, así que ahí siempre fallaba con
        // "auth/popup-blocked" y el botón parecía no hacer nada. El flujo por
        // redirección navega en la misma ventana y sí funciona.
        // El token "LockSuiteAdminApp" lo agrega la app al User-Agent
        // (MainActivity.setupWebView). Si se cambia allá, cambiarlo acá.
        if (/LockSuiteAdminApp/.test(navigator.userAgent)) {
            await auth.signInWithRedirect(e)
        } else {
            await auth.signInWithPopup(e)
        }
    } catch (e) {
        loginError.textContent = "Error al iniciar sesión con Google: " + e.message
    }
}), logoutButton.addEventListener("click", () => auth.signOut()), refreshButton.addEventListener("click", () => {
    devicesListener && database.ref("devices").once("value").then(e => {
        currentDevicesData = e.val() || {}, renderDevicesList(currentDevicesData)
    })
});

const mobileRefreshBtn = document.getElementById("mobile-refresh-btn"),
      mobileMenuBtn = document.getElementById("mobile-menu-btn"),
      headerActionsMenu = document.getElementById("header-actions-menu");

mobileRefreshBtn && mobileRefreshBtn.addEventListener("click", () => {
    refreshButton && refreshButton.click();
});

mobileMenuBtn && headerActionsMenu && (
    mobileMenuBtn.addEventListener("click", (e) => {
        e.stopPropagation();
        headerActionsMenu.classList.toggle("menu-open");
    }),
    document.addEventListener("click", (e) => {
        if (!headerActionsMenu.contains(e.target) && e.target !== mobileMenuBtn) {
            headerActionsMenu.classList.remove("menu-open");
        }
    })
);

// ── MODO CLARO / OSCURO & SELECTOR DE VISTA DE CELULARES ──
let currentDevicesViewMode = localStorage.getItem("ls_devices_view") || "grid-large";

function setDevicesViewMode(mode) {
    currentDevicesViewMode = mode;
    try { localStorage.setItem("ls_devices_view", mode); } catch (_) {}
    if (devicesContainer) {
        devicesContainer.classList.remove(
            "view-grid-large",
            "view-grid-small",
            "view-list",
            "view-details",
            "view-names-only"
        );
        devicesContainer.classList.add("view-" + mode);
    }
    document.querySelectorAll(".devices-view-selector .view-btn").forEach(btn => {
        btn.classList.toggle("active", btn.getAttribute("data-view") === mode);
    });
}

function initDevicesViewSelector() {
    const selector = document.querySelector(".devices-view-selector");
    if (selector) {
        selector.addEventListener("click", ev => {
            const btn = ev.target.closest(".view-btn");
            if (btn) {
                const mode = btn.getAttribute("data-view");
                if (mode) setDevicesViewMode(mode);
            }
        });
    }
    setDevicesViewMode(currentDevicesViewMode);
}

function applyTheme(theme) {
    document.documentElement.setAttribute("data-theme", theme);
    document.documentElement.classList.toggle("theme-light", theme === "light");
    try { localStorage.setItem("ls_theme", theme); } catch (_) {}

    const toggleBtn = document.getElementById("theme-toggle-btn");
    const mobileToggleBtn = document.getElementById("mobile-theme-btn");
    if (toggleBtn) {
        toggleBtn.textContent = theme === "light" ? "🌙 Modo Oscuro" : "☀️ Modo Claro";
    }
    if (mobileToggleBtn) {
        mobileToggleBtn.textContent = theme === "light" ? "🌙" : "☀️";
    }
}

function initTheme() {
    const savedTheme = localStorage.getItem("ls_theme") || "light";
    applyTheme(savedTheme);

    const toggleBtn = document.getElementById("theme-toggle-btn");
    const mobileToggleBtn = document.getElementById("mobile-theme-btn");

    function handleToggle() {
        const current = document.documentElement.getAttribute("data-theme") || "light";
        const next = current === "light" ? "dark" : "light";
        applyTheme(next);
    }

    if (toggleBtn) toggleBtn.addEventListener("click", handleToggle);
    if (mobileToggleBtn) mobileToggleBtn.addEventListener("click", handleToggle);
}

function initInstallGuideModal() {
    const modal = document.getElementById("install-guide-modal");
    const openBtn = document.getElementById("help-install-btn");
    const mobileOpenBtn = document.getElementById("mobile-help-btn");
    const closeBtn = document.getElementById("install-guide-close-btn");
    const closeX = document.getElementById("install-guide-close-x");
    const tabSinPc = document.getElementById("guide-tab-sinpc");
    const tabGeneral = document.getElementById("guide-tab-general");
    const tabMultimedia = document.getElementById("guide-tab-multimedia");
    const secSinPc = document.getElementById("guide-sec-sinpc");
    const secGeneral = document.getElementById("guide-sec-general");
    const secMultimedia = document.getElementById("guide-sec-multimedia");

    function openModal(defaultTab) {
        if (!modal) return;
        modal.classList.remove("hidden");
        switchTab(defaultTab || "sinpc");
    }

    function closeModal() {
        if (!modal) return;
        modal.classList.add("hidden");
    }

    function switchTab(tab) {
        const tabs = [
            ["sinpc", tabSinPc, secSinPc],
            ["general", tabGeneral, secGeneral],
            ["multimedia", tabMultimedia, secMultimedia]
        ];
        tabs.forEach(([key, btn, sec]) => {
            const active = key === tab;
            if (btn) btn.classList.toggle("active", active);
            if (sec) sec.classList.toggle("hidden", !active);
        });
    }

    if (openBtn) openBtn.addEventListener("click", () => openModal("sinpc"));
    if (mobileOpenBtn) mobileOpenBtn.addEventListener("click", () => openModal("sinpc"));
    if (closeBtn) closeBtn.addEventListener("click", closeModal);
    if (closeX) closeX.addEventListener("click", closeModal);

    if (tabSinPc) tabSinPc.addEventListener("click", () => switchTab("sinpc"));
    if (tabGeneral) tabGeneral.addEventListener("click", () => switchTab("general"));
    if (tabMultimedia) tabMultimedia.addEventListener("click", () => switchTab("multimedia"));

    if (modal) {
        modal.addEventListener("click", (e) => {
            if (e.target === modal) closeModal();
        });
    }
}

initTheme();
initInstallGuideModal();
initDevicesViewSelector();

globalUpdateLocksuiteBtn.addEventListener("click", () => {
    const deviceIds = Object.keys(currentDevicesData);
    if (deviceIds.length === 0) {
        alert("No hay ningún dispositivo registrado.");
        return;
    }
    if (confirm(`¿Enviar orden de actualización de LockSuite (sistema) a los ${deviceIds.length} celulares registrados?`)) {
        globalUpdateLocksuiteBtn.disabled = true;
        let successCount = 0;
        let failCount = 0;
        const promises = deviceIds.map(deviceId => {
            return runCommandOnDevice(deviceId, "UPDATE_LOCKSUITE")
                .then(ok => { if (ok) successCount++; else failCount++; })
                .catch(() => { failCount++; });
        });
        Promise.all(promises).finally(() => {
            globalUpdateLocksuiteBtn.disabled = false;
            alert(`Orden de actualización enviada. Éxito: ${successCount}, Fallidos: ${failCount}`);
        });
    }
});

// --- Archivar dispositivo ---
if (sidebarArchiveBtn) {
    sidebarArchiveBtn.addEventListener("click", async () => {
        if (!selectedDeviceId) return;
        const deviceData = currentDevicesData[selectedDeviceId] || {};
        const name = field(deviceData, "deviceName") || field(deviceData, "model") || selectedDeviceId;
        const confirmed = window.confirm(`¿Archivar el dispositivo "${name}"?\n\nEl dispositivo quedará oculto del panel pero sus datos se conservarán en la base de datos (en la sección "archivedDevices"). Podrás restaurarlo manualmente desde Firebase Console.`);
        if (!confirmed) return;
        sidebarArchiveBtn.disabled = true;
        sidebarStatusMsg.textContent = "Archivando...";
        try {
            // Copiar datos a archivedDevices y borrar de devices y deviceApps
            const [snapshot, appsSnap] = await Promise.all([
                database.ref(`devices/${selectedDeviceId}`).once("value"),
                database.ref(`deviceApps/${selectedDeviceId}`).once("value")
            ]);
            const data = snapshot.val();
            if (data) {
                if (!data.apps && appsSnap.val()) {
                    data.apps = appsSnap.val();
                }
                data._archivedAt = new Date().toISOString();
                await database.ref(`archivedDevices/${selectedDeviceId}`).set(data);
            }
            await database.ref(`devices/${selectedDeviceId}`).remove();
            await database.ref(`deviceApps/${selectedDeviceId}`).remove().catch(() => {});
            delete deviceAppsCache[selectedDeviceId];
            sidebarStatusMsg.textContent = "✔ Dispositivo archivado.";
            closeDeviceSidebar();
        } catch (e) {
            sidebarStatusMsg.textContent = "✘ Error al archivar: " + e.message;
        } finally {
            sidebarArchiveBtn.disabled = false;
        }
    });
}

// --- Eliminar dispositivo definitivamente ---
if (sidebarDeleteBtn) {
    sidebarDeleteBtn.addEventListener("click", async () => {
        if (!selectedDeviceId) return;
        const deviceData = currentDevicesData[selectedDeviceId] || {};
        const name = field(deviceData, "deviceName") || field(deviceData, "model") || selectedDeviceId;
        const confirmed1 = window.confirm(`⚠️ ¿Eliminar permanentemente el dispositivo "${name}"?\n\nEsta acción NO se puede deshacer. Todos los datos del dispositivo serán borrados para siempre.`);
        if (!confirmed1) return;
        const confirmed2 = window.confirm(`¿Confirmás que querés eliminar "${name}" de forma irreversible?`);
        if (!confirmed2) return;
        sidebarDeleteBtn.disabled = true;
        sidebarStatusMsg.textContent = "Eliminando...";
        try {
            await database.ref(`devices/${selectedDeviceId}`).remove();
            await database.ref(`deviceApps/${selectedDeviceId}`).remove().catch(() => {});
            delete deviceAppsCache[selectedDeviceId];
            await database.ref(`deviceSecrets/${selectedDeviceId}`).remove().catch(() => {});
            // 6/11/2026 (B.110): "todos los datos del dispositivo" incluye su registro de errores y claims.
            await database.ref(`deviceDiag/${selectedDeviceId}`).remove().catch(() => {});
            await database.ref(`deviceClaims/${selectedDeviceId}`).remove().catch(() => {});
            await database.ref(`deviceWhitelists/${selectedDeviceId}`).remove().catch(() => {});
            await database.ref(`deviceWhitelistBackups/${selectedDeviceId}`).remove().catch(() => {});
            sidebarStatusMsg.textContent = "✔ Dispositivo eliminado.";
            closeDeviceSidebar();
        } catch (e) {
            sidebarStatusMsg.textContent = "✘ Error al eliminar: " + e.message;
        } finally {
            sidebarDeleteBtn.disabled = false;
        }
    });
}

// ==========================================
// LÓGICA DE GRUPOS
// ==========================================
const mainTabDevices = document.getElementById("main-tab-devices");
const mainTabGroups = document.getElementById("main-tab-groups");
const groupsContainer = document.getElementById("groups-container");
const groupsList = document.getElementById("groups-list");
const createGroupBtn = document.getElementById("create-group-btn");

const groupSidebar = document.getElementById("group-sidebar");
const groupSidebarName = document.getElementById("group-sidebar-name");
const groupSidebarId = document.getElementById("group-sidebar-id");
const groupSidebarCloseBtn = document.getElementById("group-sidebar-close-btn");
const groupNameInput = document.getElementById("group-name-input");
const saveGroupNameBtn = document.getElementById("save-group-name-btn");
const groupDevicesSelectorList = document.getElementById("group-devices-selector-list");
const groupSidebarStatusMsg = document.getElementById("group-sidebar-status-msg");

// Toggles de políticas grupales
const groupPolicyPlaystore = document.getElementById("group-policy-playstore");
const groupPolicyCamera = document.getElementById("group-policy-camera");
const groupPolicyAdblock = document.getElementById("group-policy-adblock");
const groupPolicyGifs = document.getElementById("group-policy-gifs");
const groupPolicyWebview = document.getElementById("group-policy-webview");

// Acciones de mantenimiento de grupo
const groupActionUnsuspendAll = document.getElementById("group-action-unsuspend-all");
const groupUpdatePackageInput = document.getElementById("group-update-package-input");
const groupActionUpdateApp = document.getElementById("group-action-update-app");
const groupActionUpdateLocksuite = document.getElementById("group-action-update-locksuite");
const groupActionUpdateLocksuiteBeta = document.getElementById("group-action-update-locksuite-beta");
const groupDeleteBtn = document.getElementById("group-delete-btn");

let selectedGroupId = null;
let currentGroupsData = {};

// 1. Alternancia de Pestañas Principales (Celulares / Grupos / Archivados)
const mainTabArchived = document.getElementById("main-tab-archived");
const archivedContainer = document.getElementById("archived-container");
const archivedList = document.getElementById("archived-list");

let currentArchivedDevicesData = {};
let archivedListener = null;

const mainTabGlobalSettings = document.getElementById("main-tab-global-settings");
const globalSettingsContainer = document.getElementById("global-settings-container");

const globalAllowedPackagesInput = document.getElementById("global-allowed-packages-input");
const saveGlobalAllowedPackagesBtn = document.getElementById("save-global-allowed-packages-btn");
const globalAllowedStatusMsg = document.getElementById("global-allowed-status-msg");

const storeAppLabel = document.getElementById("store-app-label");
const storeAppPackage = document.getElementById("store-app-package");
const storeAppUrl = document.getElementById("store-app-url");
const addStoreAppBtn = document.getElementById("add-store-app-btn");
const storeAppsList = document.getElementById("store-apps-list");

const mainTabPresets = document.getElementById("main-tab-presets");
const presetsContainer = document.getElementById("presets-container");
const presetsList = document.getElementById("presets-list");

// ─────────────────────────────────────────────────────────────────────────────
// MODO LISTA BLANCA — ahora es por dispositivo dentro de celular.html (#whitelist)
// ─────────────────────────────────────────────────────────────────────────────
/** Clave de Firebase: los paquetes llevan `.`, que RTDB no admite en una clave. */
const pkgKey = pkg => pkg.replace(/\./g, "_");

// ── PEDIDOS DE APPS (10/9/2026, B.59) — ver app/mdm/AppRequestManager.kt ──
const mainTabRequests = document.getElementById("main-tab-requests");
const requestsContainer = document.getElementById("requests-container");
const appRequestsList = document.getElementById("app-requests-list");
const appRequestsBadge = document.getElementById("app-requests-badge");
const requestsStatusMsg = document.getElementById("requests-status-msg");
const requestsShowResolved = document.getElementById("requests-show-resolved");
const mainTabUsage = document.getElementById("main-tab-usage");
const usageContainer = document.getElementById("usage-container");

const mainNavTabs = [
    { btn: mainTabDevices, container: devicesContainer },
    { btn: mainTabGroups, container: groupsContainer, onOpen: () => closeDeviceSidebar() },
    { btn: mainTabArchived, container: archivedContainer, onOpen: () => { closeDeviceSidebar(); closeGroupSidebar(); } },
    { btn: mainTabPresets, container: presetsContainer, onOpen: () => { closeDeviceSidebar(); closeGroupSidebar(); loadPresetsList && loadPresetsList(); } },
    { btn: mainTabGlobalSettings, container: globalSettingsContainer, onOpen: () => { closeDeviceSidebar(); closeGroupSidebar(); renderIabAudit(); renderQrPendientes(); } },
    { btn: mainTabRequests, container: requestsContainer, onOpen: () => { closeDeviceSidebar(); closeGroupSidebar(); renderAppRequests(); } },
    { btn: mainTabUsage, container: usageContainer, onOpen: () => { closeDeviceSidebar(); closeGroupSidebar(); window.LSUsageLimits && window.LSUsageLimits.onOpen(); } }
];

function switchMainTab(activeTabObj) {
    mainNavTabs.forEach(tab => {
        if (tab.btn && tab.container) {
            if (tab === activeTabObj) {
                tab.btn.classList.add("active");
                tab.btn.style.background = "";
                tab.btn.style.color = "";
                tab.container.classList.remove("hidden");
                if (tab.onOpen) tab.onOpen();
            } else {
                tab.btn.classList.remove("active");
                tab.btn.style.background = "";
                tab.btn.style.color = "";
                tab.container.classList.add("hidden");
            }
        }
    });
}

mainNavTabs.forEach(tab => {
    if (tab.btn) {
        tab.btn.addEventListener("click", () => switchMainTab(tab));
    }
});

// ─────────────────────────────────────────────
// GESTIÓN DE PERFILES GUARDADOS (PRESETS)
// ─────────────────────────────────────────────

async function computeHmacSha256(dataStr) {
    try {
        const encoder = new TextEncoder();
        const keyData = encoder.encode("LockSuiteMDM_Preset_HMAC_SecretKey_2026");
        const msgData = encoder.encode(dataStr);

        const cryptoKey = await crypto.subtle.importKey(
            "raw",
            keyData,
            { name: "HMAC", hash: "SHA-256" },
            false,
            ["sign"]
        );

        const signatureBuffer = await crypto.subtle.sign("HMAC", cryptoKey, msgData);
        const hashArray = Array.from(new Uint8Array(signatureBuffer));
        return hashArray.map(b => b.toString(16).padStart(2, '0')).join('');
    } catch (e) {
        console.error("Error al calcular HMAC:", e);
        return "";
    }
}

function canonicalizeJson(obj) {
    if (obj === null || typeof obj !== 'object') {
        return JSON.stringify(obj);
    }
    if (Array.isArray(obj)) {
        return '[' + obj.map(canonicalizeJson).join(',') + ']';
    }
    const sortedKeys = Object.keys(obj).sort();
    const parts = sortedKeys.map(key => {
        return JSON.stringify(key) + ':' + canonicalizeJson(obj[key]);
    });
    return '{' + parts.join(',') + '}';
}

// ─────────────────────────────────────────────────────────────────────────────
// PERFILES MAESTROS DE ALTA (9/9/2026) — ver app/mdm/EnrollmentProfiles.kt
// ─────────────────────────────────────────────────────────────────────────────
//
// La definición REAL de cada nivel (qué restricciones, qué interruptores) vive en
// el Kotlin y viaja dentro del APK. Acá se duplica SOLO lo que el panel necesita
// para dibujar la tarjeta: el id, el nombre, el resumen y el aviso. Los valores no
// se duplican — es la misma decisión que se tomó con el catálogo de la lista
// blanca en B.53, y por el mismo motivo: dos copias de la misma tabla en dos
// lenguajes distintos se desincronizan solas y nadie se entera (B.28).
//
// Lo único que TIENE que coincidir es el `id`, porque es lo que viaja por FCM. Un
// id que el celular no reconozca se descarta allá sin hacer nada. Eso lo verifica
// `tools/check_profile_sync.py` contra la lista LEVELS de la Cloud Function.
const MASTER_PROFILES = [
    {
        id: "kosher_estricto",
        label: "Nivel 1 — Kosher estricto",
        icon: "🕍",
        summary: "Mismas protecciones unificadas con bloqueo WebView/IAB en modo ESTÁNDAR endurecido (Custom Tabs, barras y escapes bloqueados sin romper bancos ni correo) y la Tienda Play en modo Kosher (nivel 1).",
        warning: "Activa la suspensión de apps si la Accesibilidad se apaga y la espera de Accesibilidad en el arranque protegido: dejá el servicio de Accesibilidad activo.",
        tone: "strict"
    },
    {
        id: "trabajo",
        label: "Nivel 2 — Trabajo",
        icon: "💼",
        summary: "Mismas protecciones unificadas con bloqueo WebView/IAB en modo ESTÁNDAR y la Tienda Play en modo Trabajo (niveles 1 y 2).",
        warning: "Activa la suspensión de apps si la Accesibilidad se apaga y la espera de Accesibilidad en el arranque protegido: dejá el servicio de Accesibilidad activo.",
        tone: "work"
    },
    {
        id: "gracia",
        label: "Nivel 4 — Período de gracia",
        icon: "⏳",
        summary: "Mismas protecciones unificadas con WebView/IAB en modo ESTÁNDAR y Tienda Play abierta completa por el plazo elegido. Al vencer pasa al Nivel 1 (Tienda Kosher + WebView Estándar endurecido).",
        warning: "Mientras dure, la Tienda Play queda abierta completa y al vencer pasa a modo Kosher. Activa la suspensión de apps sin Accesibilidad y su espera en el arranque protegido.",
        tone: "grace",
        // El único nivel que pide un dato más al aplicarlo. Ver GracePeriodManager.
        needsDuration: true
    },
    // 29/10/2026 (B.101). Los números 5 y 6 NO siguen el orden de las tarjetas: se agregaron después y los
    // viejos no se renumeran. La definición real (restricciones, interruptores, modo de la Tienda Play)
    // vive en EnrollmentProfiles.kt; acá solo el id y los textos (ver check_profile_sync.py).
    {
        id: "solo_llamadas",
        label: "Nivel 5 — Solo llamadas",
        icon: "📞",
        summary: "Mismas protecciones unificadas con bloqueo WebView/IAB en modo ESTRICTO y la Tienda Play CERRADA: no se puede instalar nada desde la tienda.",
        warning: "Activa la suspensión de apps si la Accesibilidad se apaga y la espera de Accesibilidad en el arranque protegido: dejá el servicio de Accesibilidad activo.",
        tone: "strict"
    },
    {
        id: "lite",
        label: "Nivel 6 — Lite",
        icon: "🛍️",
        summary: "Mismas protecciones unificadas con WebView/IAB en modo ESTÁNDAR y la Tienda Play abierta COMPLETA: los niveles 1, 2 y 3 del catálogo.",
        warning: "Activa la suspensión de apps si la Accesibilidad se apaga y la espera de Accesibilidad en el arranque protegido: dejá el servicio de Accesibilidad activo.",
        tone: "work"
    },
    {
        id: "base_minima",
        label: "Nivel 3 — Base mínima",
        icon: "🛠️",
        summary: "Solo el piso anti-manipulación: no se puede formatear, ni entrar en modo seguro, ni desinstalar LockSuite. Ningún filtro de contenido.",
        warning: "Este perfil APAGA los filtros de contenido (anuncios, GIFs, estados de WhatsApp, ofertas, cuenta de Google, launcher kosher). Usalo para diagnosticar, no para entregar un equipo.",
        tone: "loose"
    }
];

// Mismos valores que `GracePeriodManager.DURACIONES` en el Kotlin. Se cierran a una
// lista en vez de aceptar un número libre porque un valor mal tipeado no da error en
// ningún lado: el equipo se cierra al instante o no se cierra nunca.
const GRACE_DURACIONES = [
    ["2 horas", 2 * 60 * 60 * 1000],
    ["12 horas", 12 * 60 * 60 * 1000],
    ["1 día", 24 * 60 * 60 * 1000],
    ["2 días", 2 * 24 * 60 * 60 * 1000],
    ["3 días", 3 * 24 * 60 * 60 * 1000],
    ["1 semana", 7 * 24 * 60 * 60 * 1000],
    ["2 semanas", 14 * 24 * 60 * 60 * 1000],
    ["1 mes", 30 * 24 * 60 * 60 * 1000]
];

/** "2 d 4 h" / "3 h 20 min" / "8 min". Vacío si no queda nada. */
function formatearRestante(ms) {
    if (!ms || ms <= 0) return "";
    const min = Math.floor(ms / 60000);
    const dias = Math.floor(min / 1440);
    const horas = Math.floor((min % 1440) / 60);
    const mins = min % 60;
    if (dias > 0) return `${dias} d ${horas} h`;
    if (horas > 0) return `${horas} h ${mins} min`;
    return `${mins} min`;
}

function masterProfileLabel(id) {
    const p = MASTER_PROFILES.find(x => x.id === id);
    return p ? p.label : "";
}

function renderMasterProfiles() {
    const host = document.getElementById("master-profiles-list");
    if (!host) return;

    // ── EL SELECTOR DE CELULAR (10/9/2026) ────────────────────────────────────
    //
    // Antes, tocar "Aplicar" sin un celular seleccionado abría un prompt() pidiendo que
    // se PEGARA el ID del dispositivo. El dueño lo reportó así: "si pongo aplicar, ¿a qué
    // usuario se lo pondrá?" — y tenía razón: pedirle a alguien que copie un ANDROID_ID
    // es exactamente la fricción que estos perfiles venían a eliminar. Este desplegable
    // lo reemplaza, y de paso deja escrito en el botón a quién se le va a aplicar, que es
    // lo que evita el clic equivocado.
    const picker = document.getElementById("master-profile-device");
    if (picker) {
        const previo = picker.value || selectedDeviceId || "";
        const entradas = Object.entries(currentDevicesData || {});
        picker.innerHTML = "";
        if (entradas.length === 0) {
            const opt = document.createElement("option");
            opt.value = "";
            opt.textContent = "— no hay celulares dados de alta —";
            picker.appendChild(opt);
        } else {
            const vacio = document.createElement("option");
            vacio.value = "";
            vacio.textContent = "— elegí un celular —";
            picker.appendChild(vacio);
            entradas
                .map(([id, d]) => ({
                    id,
                    nombre: field(d, "deviceName", "") || field(d, "model", "") || id,
                    perfil: field(d, "masterProfileId", "")
                }))
                .sort((a, b) => a.nombre.localeCompare(b.nombre))
                .forEach(d => {
                    const opt = document.createElement("option");
                    opt.value = d.id;
                    const sufijo = d.perfil ? ` — ${masterProfileLabel(d.perfil) || d.perfil}` : "";
                    opt.textContent = d.nombre + sufijo;
                    picker.appendChild(opt);
                });
        }
        picker.value = (previo && currentDevicesData[previo]) ? previo : "";
        if (!picker.dataset.wired) {
            picker.dataset.wired = "1";
            picker.addEventListener("change", renderMasterProfiles);
        }
    }

    const targetId = picker ? picker.value : selectedDeviceId;
    const dev = targetId ? currentDevicesData[targetId] : null;
    const devName = dev ? (field(dev, "deviceName", "") || field(dev, "model", "") || targetId) : null;
    const appliedId = dev ? field(dev, "masterProfileId", "") : "";
    const graceActive = dev ? field(dev, "graceActive", false) === true : false;
    const graceRestante = dev ? field(dev, "graceRemainingMs", 0) : 0;

    host.innerHTML = "";

    // Si el celular elegido está en período de gracia, se dice arriba de todo y con el
    // tiempo que falta: es el dato que decide si hay que hacer algo o esperar.
    const aviso = document.getElementById("master-profile-grace");
    if (aviso) {
        if (graceActive) {
            const destino = masterProfileLabel(field(dev, "graceTargetProfile", "")) || "Nivel 1";
            aviso.innerHTML =
                `⏳ <strong>${escapeHtml(devName)}</strong> está en período de gracia: ` +
                `faltan <strong>${escapeHtml(formatearRestante(graceRestante) || "menos de un minuto")}</strong> ` +
                `y después se aplica solo <strong>${escapeHtml(destino)}</strong>. ` +
                `<button id="grace-cancel-btn" style="margin-left:8px; background:var(--navy-light); color:var(--text-light); border:none; padding:4px 10px; border-radius:6px; cursor:pointer; font-size:11px;">Cancelar el vencimiento</button>`;
            aviso.style.display = "block";
            const cancelBtn = document.getElementById("grace-cancel-btn");
            if (cancelBtn) {
                cancelBtn.addEventListener("click", () => {
                    if (confirm(`Cancelar el vencimiento de ${devName}.\n\nEl equipo se QUEDA como está ahora (más abierto) y ya no se cierra solo. ¿Seguimos?`)) {
                        runCommandOnDevice(targetId, "CANCEL_GRACE_PERIOD");
                    }
                });
            }
        } else {
            const motivo = dev ? field(dev, "graceLastCloseReason", "") : "";
            if (motivo) {
                // "vencido (tiempo de uso…)" significa que cerró por el acumulador y no
                // por el reloj: alguien movió la hora del equipo. Vale mostrarlo.
                aviso.textContent = `⏳ Último período de gracia: ${motivo}.`;
                aviso.style.display = "block";
            } else {
                aviso.style.display = "none";
            }
        }
    }

    MASTER_PROFILES.forEach(profile => {
        const card = document.createElement("div");
        card.style.cssText =
            "background: var(--navy-medium); border-radius: 16px; padding: 18px; display: flex;" +
            "flex-direction: column; gap: 10px; border: 1px solid " +
            (appliedId === profile.id ? "var(--success-green)" : "var(--navy-light)") + ";";

        const head = document.createElement("div");
        head.style.cssText = "display:flex; align-items:center; gap:10px;";
        head.innerHTML =
            `<span style="font-size:22px; line-height:1;">${profile.icon}</span>` +
            `<h3 style="margin:0; font-size:15px; color: var(--accent);">${profile.label}</h3>`;

        if (appliedId === profile.id) {
            const badge = document.createElement("span");
            badge.textContent = "aplicado";
            badge.style.cssText =
                "margin-left:auto; font-size:10px; text-transform:uppercase; letter-spacing:.5px;" +
                "background: var(--success-green); color:#fff; padding:3px 8px; border-radius:999px;";
            head.appendChild(badge);
        }

        const summary = document.createElement("p");
        summary.style.cssText = "margin:0; font-size:12px; line-height:1.5; color: var(--text-light);";
        summary.textContent = profile.summary;

        // El aviso NO va escondido en un tooltip ni en la documentación: es lo único
        // que la persona lee seguro antes de tocar el botón, y en tres de los cuatro
        // niveles dice algo que puede arruinar un alta si se ignora.
        const warn = document.createElement("p");
        const fondo = profile.tone === "loose"
            ? "background: rgba(231,76,60,.12); color:#e79b93; border-left:3px solid #e74c3c;"
            : (profile.tone === "grace"
                ? "background: rgba(52,152,219,.12); color:#8fc4e8; border-left:3px solid #3498db;"
                : "background: rgba(241,196,15,.10); color:#e6c86a; border-left:3px solid #f1c40f;");
        warn.style.cssText =
            "margin:0; font-size:11px; line-height:1.5; padding:8px 10px; border-radius:8px;" + fondo;
        warn.textContent = (profile.tone === "loose" ? "⚠️ " : "ℹ️ ") + profile.warning;

        // Solo el Nivel 4 pide datos extra: cuánto dura y con qué cierra.
        let duracionSel = null;
        let destinoSel = null;
        if (profile.needsDuration) {
            const fila = document.createElement("div");
            fila.style.cssText = "display:flex; flex-direction:column; gap:6px; font-size:11px; color: var(--text-gray);";

            const l1 = document.createElement("label");
            l1.textContent = "Se cierra dentro de:";
            duracionSel = document.createElement("select");
            duracionSel.style.cssText = "background: var(--navy-dark); border:1px solid var(--navy-light); color: var(--text-light); padding:6px 8px; border-radius:6px; font-size:12px;";
            GRACE_DURACIONES.forEach(([etiqueta, ms]) => {
                const o = document.createElement("option");
                o.value = String(ms);
                o.textContent = etiqueta;
                if (etiqueta === "2 días") o.selected = true;
                duracionSel.appendChild(o);
            });

            const l2 = document.createElement("label");
            l2.textContent = "Y al cerrar aplica:";
            destinoSel = document.createElement("select");
            destinoSel.style.cssText = duracionSel.style.cssText;
            MASTER_PROFILES.filter(p => !p.needsDuration).forEach(p => {
                const o = document.createElement("option");
                o.value = p.id;
                o.textContent = p.label;
                if (p.id === "kosher_estricto") o.selected = true;
                destinoSel.appendChild(o);
            });

            fila.appendChild(l1); fila.appendChild(duracionSel);
            fila.appendChild(l2); fila.appendChild(destinoSel);
            card.appendChild(head);
            card.appendChild(summary);
            card.appendChild(warn);
            card.appendChild(fila);
        } else {
            card.appendChild(head);
            card.appendChild(summary);
            card.appendChild(warn);
        }

        const btn = document.createElement("button");
        btn.className = "action-btn";
        btn.style.cssText =
            "margin-top:auto; background: var(--success-green); color:#fff; font-weight:bold;" +
            "font-size:12px; padding:10px 12px; border:none; border-radius:8px; cursor:pointer; width:100%;";
        // Sin celular elegido el botón queda DESHABILITADO y lo dice, en vez de abrir un
        // prompt pidiendo un ID. Un botón que se puede tocar y después te pide datos que
        // no tenés es peor que uno que dice qué falta.
        if (!targetId) {
            btn.textContent = "Elegí un celular arriba";
            btn.disabled = true;
            btn.style.background = "var(--navy-light)";
            btn.style.color = "var(--text-gray)";
            btn.style.cursor = "not-allowed";
        } else {
            btn.textContent = `⚡ Aplicar a ${devName}`;
            btn.addEventListener("click", () => applyMasterProfile(profile, targetId, {
                graceMs: duracionSel ? Number(duracionSel.value) : 0,
                graceTarget: destinoSel ? destinoSel.value : "kosher_estricto"
            }));
        }

        card.appendChild(btn);
        host.appendChild(card);
    });
}

function applyMasterProfile(profile, targetId, extras) {
    const status = document.getElementById("master-profile-status");
    if (!targetId) return;
    const dev = currentDevicesData[targetId];
    const devName = dev ? (field(dev, "deviceName", "") || field(dev, "model", "") || targetId) : targetId;

    // Confirmación con el aviso adentro. Aplicar un perfil toca ~50 políticas de una;
    // que la persona lo confirme leyendo lo que puede salir mal es más barato que
    // deshacerlo después, y en el Nivel 1 lo que puede salir mal es que el equipo
    // quede sin poder dar de alta la cuenta de Google.
    let detalle = "";
    if (profile.needsDuration) {
        const etiqueta = (GRACE_DURACIONES.find(d => d[1] === extras.graceMs) || ["?"])[0];
        const destino = masterProfileLabel(extras.graceTarget) || extras.graceTarget;
        detalle = `\nDura ${etiqueta}, y al vencer se aplica solo "${destino}".\n`;
    }
    const ok = confirm(
        `Aplicar "${profile.label}" a ${devName}.\n\n` +
        `${profile.summary}\n` + detalle + `\n` +
        `⚠️ ${profile.warning}\n\n` +
        `¿Seguimos?`
    );
    if (!ok) return;

    if (status) status.textContent = `Enviando "${profile.label}" a ${devName}…`;
    const params = { level: profile.id };
    if (profile.needsDuration) {
        params.graceMs = extras.graceMs;
        params.graceTarget = extras.graceTarget;
    }
    runCommandOnDevice(targetId, "APPLY_MASTER_PROFILE", null, null, null, params);
}

function loadPresetsList() {
    renderMasterProfiles();
    const presetsList = document.getElementById("presets-list");
    if (!presetsList) return;
    presetsList.innerHTML = '<p class="loading-text">Cargando perfiles guardados…</p>';

    database.ref("presets").once("value", snapshot => {
        const presets = snapshot.val() || {};
        renderPresetsList(presets);
    }).catch(err => {
        presetsList.innerHTML = `<p class="error-text">Error al cargar perfiles: ${escapeHtml(err.message)}</p>`;
    });
}

function renderPresetsList(presets) {
    const presetsList = document.getElementById("presets-list");
    if (!presetsList) return;
    presetsList.innerHTML = "";

    const entries = Object.entries(presets);
    if (entries.length === 0) {
        presetsList.innerHTML = '<p class="loading-text" style="grid-column: 1/-1;">No hay ningún perfil guardado aún. Hace clic en "+ Guardar Perfil Actual" o importa un respaldo .locksuite.</p>';
        return;
    }

    entries.forEach(([presetId, preset]) => {
        const card = document.createElement("div");
        card.className = "card";
        card.style.background = "var(--navy-medium)";
        card.style.borderRadius = "16px";
        card.style.padding = "20px";
        card.style.display = "flex";
        card.style.flexDirection = "column";
        card.style.justifyContent = "space-between";
        card.style.gap = "12px";

        const title = document.createElement("h3");
        title.style.margin = "0";
        title.style.fontSize = "16px";
        title.style.color = "var(--accent)";
        title.textContent = preset.presetName || "Perfil Sin Nombre";

        const dateStr = preset.createdAt ? new Date(preset.createdAt).toLocaleString() : "Fecha desconocida";
        const dateEl = document.createElement("p");
        dateEl.style.margin = "2px 0 8px 0";
        dateEl.style.fontSize = "11px";
        dateEl.style.color = "var(--text-gray)";
        dateEl.textContent = `Creado: ${dateStr}`;

        const details = document.createElement("div");
        details.style.fontSize = "12px";
        details.style.color = "var(--text-light)";
        details.style.display = "flex";
        details.style.flexDirection = "column";
        details.style.gap = "4px";

        const d = preset.data || {};
        const restr = d.restrictions || {};
        const restrCount = Object.values(restr).filter(Boolean).length;
        const perAppCount = (d.perAppInternetBlocked || []).filter(supportsAppInternetBlock).length;

        details.innerHTML = `
            <span>🔒 Restricciones de Sistema: <strong>${restrCount} activas</strong></span>
            <span>🌐 Anuncios: <strong>${d.adBlockingEnabled ? "Bloqueados" : "Permitidos"}</strong></span>
            <span>📱 Bloqueo Total Internet Apps: <strong>${perAppCount} apps</strong></span>
            <span>🛒 Mercado Pago (Acc/VPN): <strong>${d.mercadoPagoBlockOffersAccessibility ? "Sí" : "No"} / ${d.mercadoPagoBlockOffersVpn ? "Sí" : "No"}</strong></span>
        `;

        const actions = document.createElement("div");
        actions.style.display = "flex";
        actions.style.gap = "8px";
        actions.style.marginTop = "8px";

        const applyBtn = document.createElement("button");
        applyBtn.className = "action-btn";
        applyBtn.style.background = "var(--success-green)";
        applyBtn.style.color = "white";
        applyBtn.style.fontWeight = "bold";
        applyBtn.style.fontSize = "12px";
        applyBtn.style.padding = "8px 12px";
        applyBtn.style.flex = "1";
        applyBtn.textContent = "⚡ Aplicar a Dispositivo";
        applyBtn.addEventListener("click", () => applyPresetToDeviceModal(preset, presetId));

        const exportBtn = document.createElement("button");
        exportBtn.className = "action-btn";
        exportBtn.style.background = "var(--navy-light)";
        exportBtn.style.color = "var(--text-light)";
        exportBtn.style.fontSize = "12px";
        exportBtn.style.padding = "8px 12px";
        exportBtn.textContent = "💾 Exportar";
        exportBtn.addEventListener("click", () => exportPresetToFile(preset));

        const deleteBtn = document.createElement("button");
        deleteBtn.className = "action-btn";
        deleteBtn.style.background = "#e74c3c";
        deleteBtn.style.color = "white";
        deleteBtn.style.fontSize = "12px";
        deleteBtn.style.padding = "8px 12px";
        deleteBtn.textContent = "🗑️";
        deleteBtn.addEventListener("click", () => {
            if (confirm(`¿Eliminar el perfil "${preset.presetName}"?`)) {
                database.ref(`presets/${presetId}`).remove().then(() => loadPresetsList());
            }
        });

        actions.appendChild(applyBtn);
        actions.appendChild(exportBtn);
        actions.appendChild(deleteBtn);

        card.appendChild(title);
        card.appendChild(dateEl);
        card.appendChild(details);
        card.appendChild(actions);

        presetsList.appendChild(card);
    });
}

// 📌 Guardar Estado Actual como Nuevo Perfil
const savePresetBtn = document.getElementById("save-current-preset-btn");
if (savePresetBtn) {
    savePresetBtn.addEventListener("click", async () => {
        const masterSelect = document.getElementById("master-profile-device");
        const targetId = (selectedDeviceId && currentDevicesData[selectedDeviceId])
            ? selectedDeviceId
            : (masterSelect && masterSelect.value && currentDevicesData[masterSelect.value] ? masterSelect.value : null);
        if (!targetId) {
            alert("Seleccioná primero un celular en la pestaña 'Celulares' o en el desplegable superior para usar su configuración como plantilla.");
            return;
        }

        const name = prompt("Escribí el nombre para este perfil de bloqueo (ej. 'Bloqueo Fuerte A'):");
        if (!name || !name.trim()) return;

        const dev = currentDevicesData[targetId];
        let targetApps = appsOf(dev, targetId);
        if (!targetApps || Object.keys(targetApps).length === 0) {
            try {
                const appsSnap = await database.ref(`deviceApps/${targetId}`).once("value");
                targetApps = appsSnap.val() || {};
            } catch (_) {
                targetApps = {};
            }
        }
        const dataObj = {
            restrictions: {
                no_factory_reset: !!dev.factoryResetBlocked,
                no_install_apps: !!dev.installAppsBlocked,
                no_uninstall_apps: !!dev.uninstallAppsBlocked,
                no_debugging_features: !!dev.adbBlocked,
                no_user_switch: !!dev.userSwitchBlocked,
                no_modify_accounts: !!dev.modifyAccountsBlocked,
                no_safe_boot: !!dev.safeBootBlocked,
                no_install_unknown_sources: !!dev.unknownSourcesBlocked,
                no_config_wifi: !!dev.wifiBlocked,
                no_config_vpn: !!dev.vpnBlocked,
                no_adjust_volume: !!dev.adjustVolumeBlocked,
                // ⚠️ 2/9/2026 — LA CLAVE ERA "no_apps_control" Y ESA NO EXISTE EN ANDROID.
                // La constante real es UserManager.DISALLOW_APPS_CONTROL == "no_control_apps".
                // addUserRestriction() con una clave desconocida no da error: la acepta y
                // no hace nada. O sea que "Bloquear control de apps" viajaba en todos los
                // perfiles hechos desde el panel y no se aplicaba NUNCA, en silencio.
                no_control_apps: !!dev.appsControlBlocked,
                no_bluetooth_sharing: !!dev.bluetoothSharingBlocked,
                no_physical_media: !!dev.externalMediaBlocked,
                no_config_tethering: !!dev.tetheringBlocked,
                // Faltaban, aunque la app las exporta y el panel las controla por comando:
                // un perfil que no las nombra no las toca al aplicarse.
                no_network_reset: !!dev.networkResetBlocked,
                no_bluetooth: !!dev.bluetoothBlocked,
                no_config_locale: !!dev.localeChangeBlocked,
                no_config_date_time: !!dev.dateTimeBlocked,
                no_config_mobile_networks: !!dev.mobileNetworksBlocked,
                // Restricciones de PolicySpec.EXTRA_RESTRICTIONS
                no_config_private_dns: !!dev.privateDnsBlocked,
                no_sms: !!dev.smsBlocked,
                no_outgoing_calls: !!dev.outgoingCallsBlocked,
                no_config_location: !!dev.configLocationBlocked,
                no_share_location: !!dev.shareLocationBlocked,
                no_autofill: !!dev.autofillBlocked,
                no_content_capture: !!dev.contentCaptureBlocked,
                no_assist_content: !!dev.assistContentBlocked,
                no_printing: !!dev.printingBlocked,
                no_usb_file_transfer: !!dev.usbFileTransferBlocked,
                no_data_roaming: !!dev.dataRoamingBlocked,
                no_airplane_mode: !!dev.airplaneModeBlocked,
                no_ambient_display: !!dev.ambientDisplayBlocked,
                no_system_error_dialogs: !!dev.systemErrorDialogsBlocked,
                no_set_wallpaper: !!dev.setWallpaperBlocked,
                no_set_user_icon: !!dev.setUserIconBlocked,
                no_config_credentials: !!dev.configCredentialsBlocked,
                no_config_cell_broadcasts: !!dev.configCellBroadcastsBlocked,
                no_outgoing_beam: !!dev.outgoingBeamBlocked,
                no_unmute_microphone: !!dev.unmuteMicrophoneBlocked,
                no_remove_managed_profile: !!dev.removeManagedProfileBlocked,
                no_add_clone_profile: !!dev.addCloneProfileBlocked,
                no_add_private_space: !!dev.addPrivateSpaceBlocked
            },
            cameraDisabled: !!dev.cameraDisabled,
            screenCaptureBlocked: !!dev.screenCaptureBlocked,
            statusBarDisabled: !!dev.statusBarDisabled,
            keyguardDisabled: !!dev.keyguardDisabled,
            internetBlocked: !!dev.internetBlocked,
            adBlockingEnabled: !!dev.adBlockingEnabled,
            gifsBlocked: !!dev.gifsBlocked,
            whatsappBlockStatus: !!dev.whatsappBlockStatus,
            whatsappBlockChannels: !!dev.whatsappBlockChannels,
            mercadoPagoBlockOffersAccessibility: !!dev.mercadoPagoBlockOffersAccessibility,
            mercadoPagoBlockOffersVpn: !!dev.mercadoPagoBlockOffersVpn,
            blockMlInMp: !!dev.blockMlInMp,
            blockPopularNonKosher: !!dev.blockPopularNonKosher,
            kosherLauncherEnabled: !!dev.kosherLauncherEnabled,
            // 2/9/2026 — interruptores que el panel controla por comando pero que el
            // perfil no guardaba. Los nombres de la izquierda son las claves del perfil
            // (las que lee PolicyManager.importPolicyPresetJson); los de la derecha, los
            // campos tal como los reporta el celular.
            hideSuspendedApps: !!dev.hideSuspendedApps,
            settingsEvasionEnabled: !!dev.settingsEvasionEnabled,
            browsersSuspended: !!dev.browsersSuspended,
            systemWebViewSuspended: !!dev.systemWebViewSuspended,
            accessibilityProtection: !!dev.accessibilityProtected,
            // 4/9/2026 — la clave tiene que llamarse igual que en
            // PolicyManager.importPolicyPresetJson(): "googleAccountWebBlocked".
            // Una clave que la app no conoce se acepta y no hace nada (bug de B.28).
            googleAccountWebBlocked: dev.googleAccountWebBlocked !== false,
            googleAccountBlockStrict: !!dev.googleAccountBlockStrict,
            captivePortalGuard: dev.captivePortalGuard !== false,
            captivePortalCoverImages: dev.captivePortalCoverImages !== false,
            contactPhotoPickerBlocked: dev.contactPhotoPickerBlocked !== false,
            geminiMessagesBlocked: dev.geminiMessagesBlocked !== false,
            santanderBlocked: dev.santanderBlocked !== false,
            mapsImagesBlocked: dev.mapsImagesBlocked !== false,
            hageziDohBypassBlocked: dev.hageziDohBypassBlocked !== false,
            hageziNsfwBlocked: !!dev.hageziNsfwBlocked,
            hageziGamblingFakeBlocked: !!dev.hageziGamblingFakeBlocked,
            chromePolicyEnabled: !!dev.chromePolicyEnabled,
            chromeWhitelistOnly: !!dev.chromeWhitelistOnly,
            assistantBlocked: dev.assistantBlocked !== false,
            whatsappMediaStrictBlocked: !!dev.whatsappMediaStrictBlocked,
            whatsappMediaBalancedBlocked: !!dev.whatsappMediaBalancedBlocked,
            whatsappGroupLinksBlocked: !!dev.whatsappGroupLinksBlocked,
            whatsappExternalVideoBlocked: !!dev.whatsappExternalVideoBlocked,
            spotifyImagesBlocked: !!dev.spotifyImagesBlocked,
            watermarkEnabled: !!dev.watermarkEnabled,
            mercadoLibreClipsBlocked: dev.mercadoLibreClipsBlocked !== false,
            sheinImagesBlocked: !!dev.sheinImagesBlocked,
            aliExpressImagesBlocked: !!dev.aliExpressImagesBlocked,
            cookidooImagesBlocked: !!dev.cookidooImagesBlocked,
            zonapropImagesBlocked: !!dev.zonapropImagesBlocked,
            myheritageImagesBlocked: !!dev.myheritageImagesBlocked,
            safeShoppingEnabled: !!dev.safeShoppingEnabled,
            safeShoppingMercadoLibre: !!dev.safeShoppingMercadoLibre,
            safeShoppingShein: !!dev.safeShoppingShein,
            safeShoppingAliExpress: !!dev.safeShoppingAliExpress,
            safeShoppingAmazon: !!dev.safeShoppingAmazon,
            safeShoppingAirbnb: !!dev.safeShoppingAirbnb,
            safeShoppingBooking: !!dev.safeShoppingBooking,
            playStoreAppBlocked: dev.playStoreAppBlocked !== undefined ? !!dev.playStoreAppBlocked : !!dev.installAppsBlocked,
            playStoreAccessibilityBlocked: dev.playStoreAccessibilityBlocked !== undefined ? !!dev.playStoreAccessibilityBlocked : !!dev.installAppsBlocked,
            playStoreOpenNoImages: !!dev.playStoreOpenNoImages,
            classicStoreEnabled: !!dev.classicStoreEnabled,
            accBounceSettings: !!dev.accBounceSettings,
            accNag: !!dev.accNag,
            persistentNotificationsEnabled: !!dev.persistentNotificationsEnabled,
            accSuspendAll: !!dev.accSuspendAll,
            bootGateEnabled: !!dev.bootGateEnabled,
            bootGateWaitAccessibility: !!dev.bootGateWaitAccessibility,
            kioskLockTask: !!(dev.kioskLockTask || dev.kioskLockTaskEnabled),
            nokiaKeypadMode: !!dev.nokiaKeypadMode,
            nokiaTouchEnabled: dev.nokiaTouchEnabled !== false,
            // 9/9/2026 — los tres de la lista blanca (B.53) faltaban. Es la TERCERA vez
            // que el perfil se queda atrás de las protecciones nuevas (ya lo anotaron
            // B.28 y el punto 8 de B.40). Ahora `tools/check_profile_sync.py` compara
            // este objeto contra PolicyManager.importPolicyPresetJson() y falla si
            // alguna clave de acá no se lee allá — que es como se detectó
            // `captivePortalCoverImages`, que viajaba desde el 8/9 sin hacer nada.
            whitelistEnabled: !!dev.whitelistEnabled,
            whitelistSimulation: dev.whitelistSimulation !== false,
            whitelistSharedCdn: dev.whitelistSharedCdn !== false,
            iabFinderEnabled: !!dev.iabFinderEnabled,
            iabFinderSimulation: dev.iabFinderSimulation !== false,
            iabFinderMode: dev.iabFinderMode === "strict" ? "strict" : "standard",
            appWebViewModes: Object.values(targetApps || {})
                .filter(a => a && a.packageName && a.webViewMode && a.webViewMode !== "inherit")
                .map(a => `${a.packageName}=${a.webViewMode}`)
                .sort(),
            perAppInternetBlocked: Object.values(targetApps || {})
                .filter(a => a && a.isInternetBlocked && supportsAppInternetBlock(a.packageName))
                .map(a => a.packageName)
        };

        // ⚠️ 2/9/2026 — ESTE ERA EL BUG DE "LOS PRESETS NO ANDAN".
        //
        // Realtime Database NO GUARDA arrays vacíos: son equivalentes a null y la clave
        // desaparece del nodo. Antes se firmaba el objeto CON `perAppInternetBlocked: []`
        // y después se guardaba, así que lo que quedaba en `presets/` ya no era lo que se
        // había firmado. Al aplicarlo, el celular recalculaba el HMAC sobre el objeto sin
        // esa clave, no coincidía nunca, y rechazaba el perfil con "archivo alterado".
        //
        // Y como la enorme mayoría de los equipos no tiene ninguna app con internet
        // bloqueado, ESO PASABA CASI SIEMPRE: prácticamente todo perfil creado desde el
        // panel era imposible de aplicar.
        //
        // Se borra la clave ANTES de firmar, para firmar exactamente lo que se guarda.
        if (!dataObj.perAppInternetBlocked || dataObj.perAppInternetBlocked.length === 0) {
            delete dataObj.perAppInternetBlocked;
        }
        if (!dataObj.appWebViewModes || dataObj.appWebViewModes.length === 0) {
            delete dataObj.appWebViewModes;
        }

        const dataStr = canonicalizeJson(dataObj);
        const signature = await computeHmacSha256(dataStr);

        const presetPayload = {
            presetName: name.trim(),
            createdAt: Date.now(),
            version: 1,
            data: dataObj,
            signature: signature
        };

        database.ref("presets").push(presetPayload).then(() => {
            alert(`✅ Perfil "${name.trim()}" guardado con éxito.`);
            loadPresetsList();
        }).catch(err => alert("Error al guardar perfil: " + err.message));
    });
}

// 📌 Exportar Perfil a Archivo .locksuite
function exportPresetToFile(preset) {
    const jsonStr = JSON.stringify(preset, null, 2);
    const blob = new Blob([jsonStr], { type: "application/json" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `${(preset.presetName || "perfil").replace(/\s+/g, "_")}.locksuite`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    URL.revokeObjectURL(url);
}

// 📌 Importar Archivo de Respaldo .locksuite
const importFileInput = document.getElementById("import-preset-file-input");
if (importFileInput) {
    importFileInput.addEventListener("change", async e => {
        const file = e.target.files[0];
        if (!file) return;

        const reader = new FileReader();
        reader.onload = async event => {
            try {
                const preset = JSON.parse(event.target.result);
                if (!preset.data || !preset.signature) {
                    alert("🚨 Archivo inválido o corrupto.");
                    return;
                }

                // Verificar Firma HMAC con fallback retrocompatible
                const canonicalData = canonicalizeJson(preset.data);
                const computed = await computeHmacSha256(canonicalData);
                if (computed.toLowerCase() !== preset.signature.toLowerCase()) {
                    // Fallback: verificar con el formato heredado (stringify)
                    const legacyComputed = await computeHmacSha256(JSON.stringify(preset.data));
                    if (legacyComputed.toLowerCase() !== preset.signature.toLowerCase()) {
                        alert("🚨 FIRMA INVÁLIDA: El archivo de respaldo ha sido modificado o alterado de forma no autorizada.");
                        return;
                    }
                }

                await database.ref("presets").push(preset);
                alert(`✅ Perfil "${preset.presetName || 'Importado'}" verificado e importado con éxito.`);
                loadPresetsList();
            } catch (err) {
                alert("Error al leer el archivo: " + err.message);
            }
        };
        reader.readAsText(file);
    });
}

// 📌 Aplicar Perfil a un Dispositivo en 1-Clic
// El tope real de `presetJson` en sendCommandV8. No es un número elegido acá: la
// Function rechaza con HTTP 413 a partir de 3.000 bytes, porque el `data` de un
// mensaje FCM tiene un tope duro de ~4 KB.
const FCM_PRESET_MAX_BYTES = 3000;

/**
 * Aplica un perfil guardado a un celular.
 *
 * ── POR QUÉ HAY DOS CAMINOS Y CUÁNDO SE USA CADA UNO (9/9/2026) ──────────────
 *
 * Está MEDIDO que el perfil completo no entra por FCM: el de políticas de hoy pesa
 * 2.009 bytes (el 67 % del tope de 3.000) y sumándole las listas de apps que B.28
 * dejó anotadas como faltantes llega a 3.580 → 413, rechazado. O sea que la ruta
 * de siempre tiene un techo y ya está cerca de él.
 *
 * Entonces: si el perfil entra, se manda como siempre — es el camino que la flota
 * ya tiene instalado y funcionando, y cambiarlo sin necesidad sería regalar un modo
 * de falla nuevo. Si NO entra, se deja en `globalSettings/profiles/<id>` y por FCM
 * va solo el id (`APPLY_PROFILE`), que es el patrón que estrenó la lista blanca en
 * B.53.
 *
 * ⚠️ El perfil se guarda como una CADENA (`json`), no como un objeto anidado. Es
 * deliberado: Realtime Database descarta los arrays vacíos y no conserva la forma,
 * y el perfil va firmado con HMAC sobre su forma canónica — cualquier cambio y la
 * firma no coincide. **Eso ya pasó y es literalmente B.28**, donde casi ningún
 * perfil creado desde el panel se podía aplicar. Como cadena, la base no puede
 * tocar el contenido.
 *
 * ⚠️ `APPLY_PROFILE` solo lo entienden los celulares con 0.6.48 o superior. Por eso
 * el camino nuevo se usa únicamente cuando el viejo NO PUEDE funcionar: un equipo
 * viejo con un perfil grande hoy recibe un 413 del panel, y con esto va a recibir
 * un rechazo del celular — en los dos casos no se aplica, pero al menos ahora el
 * caso queda diagnosticable en vez de topado.
 */
function applyPresetToDeviceModal(preset, presetId) {
    const deviceId = prompt("Ingresá el ID del dispositivo al que querés aplicar este perfil (o dejalo como está si querés aplicarlo al celular seleccionado actualmente):", selectedDeviceId || "");
    if (!deviceId || !deviceId.trim()) return;

    const targetId = deviceId.trim();
    const presetJsonStr = JSON.stringify(preset);
    const bytes = new TextEncoder().encode(presetJsonStr).length;

    if (bytes <= FCM_PRESET_MAX_BYTES) {
        runCommandOnDevice(targetId, "APPLY_PRESET_PROFILE", null, null, null, { presetJson: presetJsonStr });
        return;
    }

    // Camino grande: se publica el perfil y se manda solo el id.
    const cloudId = (presetId && /^[A-Za-z0-9_-]{1,128}$/.test(presetId))
        ? presetId
        : "p" + Date.now().toString(36);

    database.ref(`globalSettings/profiles/${cloudId}`).set({
        name: preset.presetName || "Perfil",
        createdAt: Date.now(),
        json: presetJsonStr
    }).then(() => {
        runCommandOnDevice(targetId, "APPLY_PROFILE", null, null, null, { profileId: cloudId });
    }).catch(err => {
        alert(
            "No se pudo publicar el perfil para enviarlo.\n\n" +
            `Pesa ${bytes} bytes y el envío directo topa en ${FCM_PRESET_MAX_BYTES}, ` +
            "así que hay que dejarlo en la base primero.\n\n" +
            "Error: " + err.message
        );
    });
}

// 2. Renderizar Lista de Tarjetas de Grupos
function renderGroupsList(groups) {
    if (!groupsList) return;
    groupsList.innerHTML = "";
    
    const groupEntries = Object.entries(groups);
    if (groupEntries.length === 0) {
        groupsList.innerHTML = '<p class="loading-text" style="grid-column: 1/-1;">Todavía no hay ningún grupo creado. Hacé clic en "+ Crear Nuevo Grupo".</p>';
        return;
    }
    
    groupEntries.forEach(([groupId, group]) => {
        const deviceIds = Object.keys(group.devices || {});
        const deviceCount = deviceIds.length;
        
        const card = document.createElement("div");
        card.className = "card";
        card.style.background = "var(--navy-medium)";
        card.style.borderRadius = "16px";
        card.style.padding = "20px";
        card.style.display = "flex";
        card.style.flexDirection = "column";
        card.style.justifyContent = "space-between";
        card.style.gap = "12px";
        
        const header = document.createElement("div");
        header.style.display = "flex";
        header.style.justifyContent = "space-between";
        header.style.alignItems = "flex-start";
        
        const info = document.createElement("div");
        const title = document.createElement("h2");
        title.style.margin = "0";
        title.style.fontSize = "16px";
        title.textContent = group.name || "Grupo sin nombre";
        
        const sub = document.createElement("p");
        sub.style.margin = "4px 0 0 0";
        sub.style.fontSize = "12px";
        sub.style.color = "var(--text-gray)";
        sub.textContent = `${deviceCount} celular${deviceCount === 1 ? "" : "es"} asignado${deviceCount === 1 ? "" : "s"}`;
        
        info.appendChild(title);
        info.appendChild(sub);
        
        const badge = document.createElement("span");
        badge.className = "badge";
        badge.style.backgroundColor = deviceCount > 0 ? "var(--navy-light)" : "rgba(255,255,255,0.05)";
        badge.style.color = deviceCount > 0 ? "var(--text-light)" : "var(--text-gray)";
        badge.textContent = deviceCount > 0 ? "Activo" : "Vacío";
        
        header.appendChild(info);
        header.appendChild(badge);
        card.appendChild(header);
        
        const actionBar = document.createElement("div");
        const adminBtn = document.createElement("button");
        adminBtn.className = "action-btn";
        adminBtn.style.background = "var(--accent-orange)";
        adminBtn.style.color = "var(--navy-dark)";
        adminBtn.style.fontWeight = "bold";
        adminBtn.style.fontSize = "12px";
        adminBtn.style.padding = "8px 16px";
        adminBtn.style.borderRadius = "8px";
        adminBtn.style.cursor = "pointer";
        adminBtn.style.width = "100%";
        adminBtn.textContent = "👥 Configurar Grupo";
        
        adminBtn.addEventListener("click", () => openGroupSidebar(groupId, group));
        actionBar.appendChild(adminBtn);
        card.appendChild(actionBar);
        
        groupsList.appendChild(card);
    });
}

// 3. Crear Nuevo Grupo
if (createGroupBtn) {
    createGroupBtn.addEventListener("click", () => {
        const groupName = prompt("Escribí el nombre para el nuevo grupo:");
        if (!groupName || groupName.trim() === "") return;
        
        database.ref("groups").push({
            name: groupName.trim(),
            devices: {},
            policies: {}
        }).then(() => {
            console.log("Grupo creado con éxito");
        }).catch(err => {
            alert("Error al crear grupo: " + err.message);
        });
    });
}

// 4. Sidebar del Grupo (Abrir / Cerrar)
function openGroupSidebar(groupId, group) {
    selectedGroupId = groupId;
    if (groupSidebar) {
        groupSidebar.classList.remove("hidden");
        updateGroupSidebarUI(groupId, group);
    }
}

function closeGroupSidebar() {
    selectedGroupId = null;
    if (groupSidebar) {
        groupSidebar.classList.add("hidden");
        groupSidebar.classList.remove("expanded");
    }
}

if (groupSidebarCloseBtn) {
    groupSidebarCloseBtn.addEventListener("click", closeGroupSidebar);
}

const groupSidebarExpandBtn = document.getElementById("group-sidebar-expand-btn");
if (groupSidebarExpandBtn && groupSidebar) {
    groupSidebarExpandBtn.addEventListener("click", () => {
        groupSidebar.classList.toggle("expanded");
    });
}

// 5. Alternancia de Pestañas internas del Sidebar del Grupo
const groupTabButtons = document.querySelectorAll(".group-tab-btn");
const groupTabPanels = document.querySelectorAll(".group-tab-panel");
groupTabButtons.forEach(btn => {
    btn.addEventListener("click", () => {
        groupTabButtons.forEach(b => {
            b.classList.remove("active");
            b.style.color = "var(--text-gray)";
            b.style.borderBottomColor = "transparent";
        });
        groupTabPanels.forEach(p => p.style.display = "none");
        
        btn.classList.add("active");
        btn.style.color = "var(--accent-orange)";
        btn.style.borderBottomColor = "var(--accent-orange)";
        
        const tabId = btn.getAttribute("data-tab");
        const panel = document.getElementById(tabId);
        if (panel) {
            panel.style.display = "flex";
        }
    });
});

// 6. Actualizar Interfaz del Sidebar del Grupo
function updateGroupSidebarUI(groupId, group) {
    if (!groupSidebar) return;
    
    groupSidebarName.textContent = group.name || "Grupo sin nombre";
    groupSidebarId.textContent = `ID: ${groupId}`;
    groupNameInput.value = group.name || "";
    
    const policies = group.policies || {};
    groupSidebar.querySelectorAll(".group-policy-switch").forEach(el => {
        const policyKey = el.getAttribute("data-policy");
        el.checked = !!policies[policyKey];
    });
    
    // Renderizar selector de dispositivos
    renderGroupDevicesSelector(group);
}

// 7. Renderizar Lista de Selección de Celulares
function renderGroupDevicesSelector(group) {
    if (!groupDevicesSelectorList) return;
    groupDevicesSelectorList.innerHTML = "";
    
    const deviceEntries = Object.entries(currentDevicesData);
    if (deviceEntries.length === 0) {
        groupDevicesSelectorList.innerHTML = '<p class="hint-text">No hay celulares registrados para asociar.</p>';
        return;
    }
    
    deviceEntries.forEach(([deviceId, device]) => {
        const name = field(device, "deviceName", "Dispositivo sin nombre");
        const model = field(device, "model", "Modelo desconocido");
        const isChecked = group.devices && group.devices[deviceId] === true;
        
        const label = document.createElement("label");
        label.style.display = "flex";
        label.style.justifyContent = "space-between";
        label.style.alignItems = "center";
        label.style.fontSize = "13px";
        label.style.padding = "8px";
        label.style.background = "var(--navy-dark)";
        label.style.borderRadius = "8px";
        label.style.cursor = "pointer";
        
        const textSpan = document.createElement("span");
        textSpan.style.display = "flex";
        textSpan.style.flexDirection = "column";
        
        const nameSpan = document.createElement("span");
        nameSpan.style.fontWeight = "bold";
        nameSpan.textContent = name;
        
        const modelSpan = document.createElement("span");
        modelSpan.style.fontSize = "10px";
        modelSpan.style.color = "var(--text-gray)";
        modelSpan.textContent = `${model} (ID: ${deviceId.substring(0, 8)}...)`;
        
        textSpan.appendChild(nameSpan);
        textSpan.appendChild(modelSpan);
        
        const checkbox = document.createElement("input");
        checkbox.type = "checkbox";
        checkbox.checked = isChecked;
        checkbox.style.width = "auto";
        checkbox.style.margin = "0";
        
        checkbox.addEventListener("change", () => {
            if (checkbox.checked) {
                database.ref(`groups/${selectedGroupId}/devices/${deviceId}`).set(true).then(() => {
                    // Sincronizar políticas del grupo actuales a este nuevo celular de inmediato
                    applyGroupPoliciesToSingleDevice(selectedGroupId, deviceId);
                });
            } else {
                database.ref(`groups/${selectedGroupId}/devices/${deviceId}`).remove();
            }
        });
        
        label.appendChild(textSpan);
        label.appendChild(checkbox);
        groupDevicesSelectorList.appendChild(label);
    });
}

// Guardar cambio de nombre de grupo
if (saveGroupNameBtn && groupNameInput) {
    saveGroupNameBtn.addEventListener("click", () => {
        if (!selectedGroupId) return;
        const newName = groupNameInput.value.trim();
        if (newName === "") return;
        saveGroupNameBtn.disabled = true;
        
        database.ref(`groups/${selectedGroupId}/name`).set(newName).then(() => {
            groupSidebarName.textContent = newName;
            groupSidebarStatusMsg.textContent = "✔ Nombre guardado.";
            setTimeout(() => groupSidebarStatusMsg.textContent = "", 3000);
        }).catch(err => {
            groupSidebarStatusMsg.textContent = "✘ Error: " + err.message;
        }).finally(() => {
            saveGroupNameBtn.disabled = false;
        });
    });
}

// 8. Enviar Comando a Todos los Dispositivos del Grupo
async function runCommandOnGroup(groupId, command, packages = null, buttonEl = null, extraParams = null) {
    const groupSnap = await database.ref(`groups/${groupId}`).once("value");
    if (!groupSnap.exists()) return;
    const group = groupSnap.val();
    const deviceIds = Object.keys(group.devices || {});
    if (deviceIds.length === 0) {
        groupSidebarStatusMsg.textContent = "El grupo no tiene celulares asociados.";
        setTimeout(() => groupSidebarStatusMsg.textContent = "", 4000);
        return;
    }
    
    if (buttonEl) buttonEl.disabled = true;
    groupSidebarStatusMsg.textContent = `Enviando comando a ${deviceIds.length} celulares...`;
    
    let successCount = 0;
    // 30/12/2026 (B.173): con nombre y motivo. Antes decía «3 exitosos, 2 fallidos» y se borraba solo a
    // los 5 segundos: no había forma de saber qué celulares habían quedado sin el cambio.
    const fallaron = [];
    const nombreDelEquipo = id => {
        const d = currentDevicesData[id];
        return field(d, "deviceName") || field(d, "model") || id;
    };
    
    for (const deviceId of deviceIds) {
        try {
            const idToken = await auth.currentUser.getIdToken();
            const payload = {
                deviceId: deviceId,
                command: command,
                packages: packages,
                devicePin: verifiedDevicePins[deviceId] || null,
                // rememberDevice iba fijo en true. Ese parámetro hace que la Cloud
                // Function marque a este administrador como "de confianza" para el
                // dispositivo de forma PERMANENTE, y desde ahí deja de pedirle el PIN.
                // O sea que una sola operación sobre un grupo convertía una verificación
                // puntual en un permiso permanente sobre todos los equipos del grupo, sin
                // que nadie lo pidiera. No hace falta para que el comando funcione: el PIN
                // ya viaja en devicePin y la Function lo valida igual. Si el administrador
                // había tildado "recordar" al ingresar el PIN, la confianza ya se otorgó
                // en ese momento.
                rememberDevice: false
            };
            if (extraParams) {
                Object.assign(payload, extraParams);
            }
            
            const response = await fetch(SEND_COMMAND_URL, {
                method: "POST",
                headers: {
                    "Content-Type": "application/json",
                    "Authorization": `Bearer ${idToken}`
                },
                body: JSON.stringify(payload)
            });
            if (response.ok) {
                successCount++;
            } else {
                const cuerpo = await response.json().catch(() => ({}));
                const codigo = String(cuerpo.error || `HTTP_${response.status}`);
                if (codigo === "PIN_INCORRECT" || /^PIN_LOCKED/.test(codigo)) delete verifiedDevicePins[deviceId];
                fallaron.push({ nombre: nombreDelEquipo(deviceId), motivo: motivoFalloEnGrupo(codigo) });
            }
        } catch (err) {
            fallaron.push({ nombre: nombreDelEquipo(deviceId), motivo: "sin conexión con el servidor" });
        }
    }
    
    if (buttonEl) buttonEl.disabled = false;
    if (fallaron.length === 0) {
        groupSidebarStatusMsg.textContent = `Enviado: ${successCount} exitosos, 0 fallidos.`;
        setTimeout(() => {
            if (groupSidebarStatusMsg.textContent.startsWith("Enviado:")) {
                groupSidebarStatusMsg.textContent = "";
            }
        }, 5000);
        return;
    }
    // Los que fallaron quedan a la vista (no se borran solos): son los que hay que ir a mirar.
    groupSidebarStatusMsg.textContent = `Salió a ${successCount} de ${deviceIds.length}. No se pudo en: ` +
        fallaron.map(f => `${f.nombre} (${f.motivo})`).join("; ") + ".";
}

/** El motivo de un comando de grupo rechazado, en palabras del administrador. */
function motivoFalloEnGrupo(codigo) {
    if (codigo === "PIN_REQUIRED") return "falta su PIN: abrí ese celular una vez y escribilo";
    if (codigo === "PIN_INCORRECT") return "el PIN recordado ya no es el suyo: abrilo y escribilo de nuevo";
    if (codigo === "DEVICE_PIN_NOT_ENROLLED") return "todavía no le avisó a la nube su PIN";
    return textoErrorServidor(codigo).replace(/\.$/, "");
}

// 9. Aplicar Políticas del Grupo al Asociar un Nuevo Celular
async function applyGroupPoliciesToSingleDevice(groupId, deviceId) {
    try {
        const groupSnap = await database.ref(`groups/${groupId}`).once("value");
        if (!groupSnap.exists()) return;
        const group = groupSnap.val();
        const policies = group.policies || {};
        
        const idToken = await auth.currentUser.getIdToken();
        const sendPayload = async (cmd, pkgs = null) => {
            await fetch(SEND_COMMAND_URL, {
                method: "POST",
                headers: { "Content-Type": "application/json", "Authorization": `Bearer ${idToken}` },
                body: JSON.stringify({
                    deviceId: deviceId,
                    command: cmd,
                    packages: pkgs,
                    devicePin: verifiedDevicePins[deviceId] || null,
                    // Ver la nota de runCommandOnGroup: iba fijo en true y otorgaba
                    // confianza permanente sobre cada equipo sin que nadie lo pidiera.
                    rememberDevice: false
                })
            }).catch(() => {});
        };

        const mapping = {
            playStoreAppBlocked: ["BLOCK_PLAY_STORE_APP", "UNBLOCK_PLAY_STORE_APP"],
            playStoreAccessibilityBlocked: ["BLOCK_PLAY_STORE_ACCESSIBILITY", "UNBLOCK_PLAY_STORE_ACCESSIBILITY"],
            playStoreOpenNoImages: ["ENABLE_PLAY_STORE_OPEN_NO_IMAGES", "DISABLE_PLAY_STORE_OPEN_NO_IMAGES"],
            classicStoreEnabled: ["ENABLE_CLASSIC_STORE", "DISABLE_CLASSIC_STORE"],
            factoryResetBlocked: ["BLOCK_FACTORY_RESET", "UNBLOCK_FACTORY_RESET"],
            frpEnabled: ["ENABLE_FRP", "DISABLE_FRP"],
            installAppsBlocked: ["BLOCK_INSTALL_APPS", "UNBLOCK_INSTALL_APPS"],
            uninstallAppsBlocked: ["BLOCK_UNINSTALL_APPS", "UNBLOCK_UNINSTALL_APPS"],
            adbBlocked: ["BLOCK_ADB", "UNBLOCK_ADB"],
            userSwitchBlocked: ["BLOCK_USER_SWITCH", "UNBLOCK_USER_SWITCH"],
            modifyAccountsBlocked: ["BLOCK_MODIFY_ACCOUNTS", "UNBLOCK_MODIFY_ACCOUNTS"],
            safeBootBlocked: ["BLOCK_SAFE_BOOT", "UNBLOCK_SAFE_BOOT"],
            unknownSourcesBlocked: ["BLOCK_UNKNOWN_SOURCES", "UNBLOCK_UNKNOWN_SOURCES"],
            wifiBlocked: ["BLOCK_WIFI", "UNBLOCK_WIFI"],
            vpnBlocked: ["BLOCK_VPN", "UNBLOCK_VPN"],
            appsControlBlocked: ["BLOCK_APPS_CONTROL", "UNBLOCK_APPS_CONTROL"],
            adjustVolumeBlocked: ["BLOCK_VOLUME", "UNBLOCK_VOLUME"],
            cameraDisabled: ["DISABLE_CAMERA", "ENABLE_CAMERA"],
            screenCaptureBlocked: ["BLOCK_SCREEN_CAPTURE", "UNBLOCK_SCREEN_CAPTURE"],
            statusBarDisabled: ["DISABLE_STATUSBAR", "ENABLE_STATUSBAR"],
            keyguardDisabled: ["DISABLE_KEYGUARD", "ENABLE_KEYGUARD"],
            internetBlocked: ["BLOCK_INTERNET", "UNBLOCK_INTERNET"],
            browsersSuspended: ["SUSPEND_BROWSERS", "UNSUSPEND_BROWSERS"],
            systemWebViewSuspended: ["SUSPEND_SYSTEM_WEBVIEW", "UNSUSPEND_SYSTEM_WEBVIEW"],
            bluetoothBlocked: ["BLOCK_BLUETOOTH", "UNBLOCK_BLUETOOTH"],
            bluetoothSharingBlocked: ["BLOCK_BLUETOOTH_SHARING", "UNBLOCK_BLUETOOTH_SHARING"],
            externalMediaBlocked: ["BLOCK_EXTERNAL_MEDIA", "UNBLOCK_EXTERNAL_MEDIA"],
            tetheringBlocked: ["BLOCK_TETHERING", "UNBLOCK_TETHERING"],
            adBlockingEnabled: ["ENABLE_ADBLOCK", "DISABLE_ADBLOCK"],
            hageziDohBypassBlocked: ["BLOCK_HAGEZI_DOH_BYPASS", "UNBLOCK_HAGEZI_DOH_BYPASS"],
            hageziNsfwBlocked: ["BLOCK_HAGEZI_NSFW", "UNBLOCK_HAGEZI_NSFW"],
            hageziGamblingFakeBlocked: ["BLOCK_HAGEZI_GAMBLING_FAKE", "UNBLOCK_HAGEZI_GAMBLING_FAKE"],
            chromePolicyEnabled: ["ENABLE_CHROME_POLICY", "DISABLE_CHROME_POLICY"],
            chromeWhitelistOnly: ["ENABLE_CHROME_WHITELIST_ONLY", "DISABLE_CHROME_WHITELIST_ONLY"],
            gifsBlocked: ["BLOCK_GIFS", "UNBLOCK_GIFS"],
            mapsImagesBlocked: ["BLOCK_MAPS_IMAGES", "UNBLOCK_MAPS_IMAGES"],
            assistantBlocked: ["BLOCK_ASSISTANT", "UNBLOCK_ASSISTANT"],
            whatsappMediaStrictBlocked: ["BLOCK_WHATSAPP_MEDIA_STRICT", "UNBLOCK_WHATSAPP_MEDIA_STRICT"],
            whatsappMediaBalancedBlocked: ["BLOCK_WHATSAPP_MEDIA_BALANCED", "UNBLOCK_WHATSAPP_MEDIA_BALANCED"],
            whatsappGroupLinksBlocked: ["BLOCK_WHATSAPP_GROUP_LINKS", "UNBLOCK_WHATSAPP_GROUP_LINKS"],
            whatsappExternalVideoBlocked: ["BLOCK_WHATSAPP_EXTERNAL_VIDEO", "UNBLOCK_WHATSAPP_EXTERNAL_VIDEO"],
            spotifyImagesBlocked: ["BLOCK_SPOTIFY_IMAGES", "UNBLOCK_SPOTIFY_IMAGES"],
            mercadoLibreClipsBlocked: ["BLOCK_MERCADOLIBRE_CLIPS", "UNBLOCK_MERCADOLIBRE_CLIPS"],
            sheinImagesBlocked: ["BLOCK_SHEIN_IMAGES", "UNBLOCK_SHEIN_IMAGES"],
            aliExpressImagesBlocked: ["BLOCK_ALIEXPRESS_IMAGES", "UNBLOCK_ALIEXPRESS_IMAGES"],
            cookidooImagesBlocked: ["BLOCK_COOKIDOO_IMAGES", "UNBLOCK_COOKIDOO_IMAGES"],
            zonapropImagesBlocked: ["BLOCK_ZONAPROP_IMAGES", "UNBLOCK_ZONAPROP_IMAGES"],
            myheritageImagesBlocked: ["BLOCK_MYHERITAGE_IMAGES", "UNBLOCK_MYHERITAGE_IMAGES"],
            safeShoppingEnabled: ["ENABLE_SAFE_SHOPPING", "DISABLE_SAFE_SHOPPING"],
            safeShoppingMercadoLibre: ["ENABLE_SAFE_SHOPPING_ML", "DISABLE_SAFE_SHOPPING_ML"],
            safeShoppingShein: ["ENABLE_SAFE_SHOPPING_SHEIN", "DISABLE_SAFE_SHOPPING_SHEIN"],
            safeShoppingAliExpress: ["ENABLE_SAFE_SHOPPING_ALIEXPRESS", "DISABLE_SAFE_SHOPPING_ALIEXPRESS"],
            safeShoppingAmazon: ["ENABLE_SAFE_SHOPPING_AMAZON", "DISABLE_SAFE_SHOPPING_AMAZON"],
            safeShoppingAirbnb: ["ENABLE_SAFE_SHOPPING_AIRBNB", "DISABLE_SAFE_SHOPPING_AIRBNB"],
            safeShoppingBooking: ["ENABLE_SAFE_SHOPPING_BOOKING", "DISABLE_SAFE_SHOPPING_BOOKING"],
            whatsappBlockStatus: ["BLOCK_WHATSAPP_STATUS", "UNBLOCK_WHATSAPP_STATUS"],
            whatsappBlockChannels: ["BLOCK_WHATSAPP_CHANNELS", "UNBLOCK_WHATSAPP_CHANNELS"],
            mercadoPagoBlockOffers: ["BLOCK_MERCADOPAGO_OFFERS", "UNBLOCK_MERCADOPAGO_OFFERS"],
            mercadoPagoBlockOffersAccessibility: ["BLOCK_MP_OFFERS_ACCESSIBILITY", "UNBLOCK_MP_OFFERS_ACCESSIBILITY"],
            mercadoPagoBlockOffersVpn: ["BLOCK_MP_OFFERS_VPN", "UNBLOCK_MP_OFFERS_VPN"],
            blockMlInMp: ["BLOCK_ML_IN_MP", "UNBLOCK_ML_IN_MP"],
            blockPopularNonKosher: ["BLOCK_POPULAR_NON_KOSHER", "UNBLOCK_POPULAR_NON_KOSHER"],
            hideSuspendedApps: ["ENABLE_HIDE_SUSPENDED_APPS", "DISABLE_HIDE_SUSPENDED_APPS"],
            stealthModeEnabled: ["ENABLE_STEALTH", "DISABLE_STEALTH"],
            kosherLauncherEnabled: ["ENABLE_KOSHER_LAUNCHER", "DISABLE_KOSHER_LAUNCHER"],
            accessibilityProtected: ["PROTECT_ACCESSIBILITY", "UNPROTECT_ACCESSIBILITY"],
            googleAccountWebBlocked: ["BLOCK_GOOGLE_ACCOUNT_WEB", "UNBLOCK_GOOGLE_ACCOUNT_WEB"],
            googleAccountBlockStrict: ["SET_GOOGLE_ACCOUNT_MODE_STRICT", "SET_GOOGLE_ACCOUNT_MODE_NORMAL"],
            captivePortalGuard: ["ENABLE_CAPTIVE_PORTAL_GUARD", "DISABLE_CAPTIVE_PORTAL_GUARD"],
            captivePortalCoverImages: ["ENABLE_CAPTIVE_PORTAL_IMAGES", "DISABLE_CAPTIVE_PORTAL_IMAGES"],
            contactPhotoPickerBlocked: ["BLOCK_CONTACT_PHOTO_PICKER", "UNBLOCK_CONTACT_PHOTO_PICKER"],
            geminiMessagesBlocked: ["BLOCK_GEMINI_MESSAGES", "UNBLOCK_GEMINI_MESSAGES"],
            santanderBlocked: ["BLOCK_SANTANDER", "UNBLOCK_SANTANDER"],
            localeChangeBlocked: ["BLOCK_LOCALE_CHANGE", "UNBLOCK_LOCALE_CHANGE"],
            settingsEvasionEnabled: ["ENABLE_SETTINGS_EVASION", "DISABLE_SETTINGS_EVASION"],
            accBounceSettings: ["ENABLE_ACC_BOUNCE_SETTINGS", "DISABLE_ACC_BOUNCE_SETTINGS"],
            accNag: ["ENABLE_ACC_NAG", "DISABLE_ACC_NAG"],
            persistentNotificationsEnabled: ["ENABLE_PERSISTENT_NOTIFICATIONS", "DISABLE_PERSISTENT_NOTIFICATIONS"],
            accSuspendAll: ["ENABLE_ACC_SUSPEND_ALL", "DISABLE_ACC_SUSPEND_ALL"],
            bootGateWaitAccessibility: ["ENABLE_BOOT_GATE_ACCESSIBILITY", "DISABLE_BOOT_GATE_ACCESSIBILITY"],
            bootGateEnabled: ["ENABLE_BOOT_GATE", "DISABLE_BOOT_GATE"],
            webviewBlocked: ["BLOCK_WEBVIEW", "UNBLOCK_WEBVIEW"],
            iabFinderEnabled: ["ENABLE_IAB_FINDER", "DISABLE_IAB_FINDER"],
            iabFinderStrict: ["SET_IAB_MODE_STRICT", "SET_IAB_MODE_STANDARD"],
            iabFinderEnforce: ["DISABLE_IAB_SIMULATION", "ENABLE_IAB_SIMULATION"]
        };

        for (const [policyKey, mapCmds] of Object.entries(mapping)) {
            if (!Object.prototype.hasOwnProperty.call(policies, policyKey) || typeof policies[policyKey] !== "boolean") {
                continue;
            }
            const active = policies[policyKey] === true;
            const cmd = active ? mapCmds[0] : mapCmds[1];
            const pkgs = (policyKey === "webviewBlocked") ? ["com.android.chrome"] : null;
            await sendPayload(cmd, pkgs);
        }
    } catch (err) {
        console.error("Error al sincronizar políticas iniciales:", err);
    }
}

// 10. Listeners para Toggles de Políticas Grupales
if (groupSidebar) {
    groupSidebar.addEventListener("change", (e) => {
        if (!e.target.classList.contains("group-policy-switch")) return;
        if (!selectedGroupId) return;
        
        const el = e.target;
        const policyKey = el.getAttribute("data-policy");
        const active = el.checked;
        
        const mapping = {
            playStoreAppBlocked: ["BLOCK_PLAY_STORE_APP", "UNBLOCK_PLAY_STORE_APP"],
            playStoreAccessibilityBlocked: ["BLOCK_PLAY_STORE_ACCESSIBILITY", "UNBLOCK_PLAY_STORE_ACCESSIBILITY"],
            playStoreOpenNoImages: ["ENABLE_PLAY_STORE_OPEN_NO_IMAGES", "DISABLE_PLAY_STORE_OPEN_NO_IMAGES"],
            classicStoreEnabled: ["ENABLE_CLASSIC_STORE", "DISABLE_CLASSIC_STORE"],
            factoryResetBlocked: ["BLOCK_FACTORY_RESET", "UNBLOCK_FACTORY_RESET"],
            frpEnabled: ["ENABLE_FRP", "DISABLE_FRP"],
            installAppsBlocked: ["BLOCK_INSTALL_APPS", "UNBLOCK_INSTALL_APPS"],
            uninstallAppsBlocked: ["BLOCK_UNINSTALL_APPS", "UNBLOCK_UNINSTALL_APPS"],
            adbBlocked: ["BLOCK_ADB", "UNBLOCK_ADB"],
            userSwitchBlocked: ["BLOCK_USER_SWITCH", "UNBLOCK_USER_SWITCH"],
            modifyAccountsBlocked: ["BLOCK_MODIFY_ACCOUNTS", "UNBLOCK_MODIFY_ACCOUNTS"],
            safeBootBlocked: ["BLOCK_SAFE_BOOT", "UNBLOCK_SAFE_BOOT"],
            unknownSourcesBlocked: ["BLOCK_UNKNOWN_SOURCES", "UNBLOCK_UNKNOWN_SOURCES"],
            wifiBlocked: ["BLOCK_WIFI", "UNBLOCK_WIFI"],
            vpnBlocked: ["BLOCK_VPN", "UNBLOCK_VPN"],
            appsControlBlocked: ["BLOCK_APPS_CONTROL", "UNBLOCK_APPS_CONTROL"],
            adjustVolumeBlocked: ["BLOCK_VOLUME", "UNBLOCK_VOLUME"],
            cameraDisabled: ["DISABLE_CAMERA", "ENABLE_CAMERA"],
            screenCaptureBlocked: ["BLOCK_SCREEN_CAPTURE", "UNBLOCK_SCREEN_CAPTURE"],
            statusBarDisabled: ["DISABLE_STATUSBAR", "ENABLE_STATUSBAR"],
            keyguardDisabled: ["DISABLE_KEYGUARD", "ENABLE_KEYGUARD"],
            internetBlocked: ["BLOCK_INTERNET", "UNBLOCK_INTERNET"],
            browsersSuspended: ["SUSPEND_BROWSERS", "UNSUSPEND_BROWSERS"],
            systemWebViewSuspended: ["SUSPEND_SYSTEM_WEBVIEW", "UNSUSPEND_SYSTEM_WEBVIEW"],
            bluetoothBlocked: ["BLOCK_BLUETOOTH", "UNBLOCK_BLUETOOTH"],
            bluetoothSharingBlocked: ["BLOCK_BLUETOOTH_SHARING", "UNBLOCK_BLUETOOTH_SHARING"],
            externalMediaBlocked: ["BLOCK_EXTERNAL_MEDIA", "UNBLOCK_EXTERNAL_MEDIA"],
            tetheringBlocked: ["BLOCK_TETHERING", "UNBLOCK_TETHERING"],
            adBlockingEnabled: ["ENABLE_ADBLOCK", "DISABLE_ADBLOCK"],
            hageziDohBypassBlocked: ["BLOCK_HAGEZI_DOH_BYPASS", "UNBLOCK_HAGEZI_DOH_BYPASS"],
            hageziNsfwBlocked: ["BLOCK_HAGEZI_NSFW", "UNBLOCK_HAGEZI_NSFW"],
            hageziGamblingFakeBlocked: ["BLOCK_HAGEZI_GAMBLING_FAKE", "UNBLOCK_HAGEZI_GAMBLING_FAKE"],
            chromePolicyEnabled: ["ENABLE_CHROME_POLICY", "DISABLE_CHROME_POLICY"],
            chromeWhitelistOnly: ["ENABLE_CHROME_WHITELIST_ONLY", "DISABLE_CHROME_WHITELIST_ONLY"],
            gifsBlocked: ["BLOCK_GIFS", "UNBLOCK_GIFS"],
            mapsImagesBlocked: ["BLOCK_MAPS_IMAGES", "UNBLOCK_MAPS_IMAGES"],
            assistantBlocked: ["BLOCK_ASSISTANT", "UNBLOCK_ASSISTANT"],
            whatsappMediaStrictBlocked: ["BLOCK_WHATSAPP_MEDIA_STRICT", "UNBLOCK_WHATSAPP_MEDIA_STRICT"],
            whatsappMediaBalancedBlocked: ["BLOCK_WHATSAPP_MEDIA_BALANCED", "UNBLOCK_WHATSAPP_MEDIA_BALANCED"],
            whatsappGroupLinksBlocked: ["BLOCK_WHATSAPP_GROUP_LINKS", "UNBLOCK_WHATSAPP_GROUP_LINKS"],
            whatsappExternalVideoBlocked: ["BLOCK_WHATSAPP_EXTERNAL_VIDEO", "UNBLOCK_WHATSAPP_EXTERNAL_VIDEO"],
            spotifyImagesBlocked: ["BLOCK_SPOTIFY_IMAGES", "UNBLOCK_SPOTIFY_IMAGES"],
            mercadoLibreClipsBlocked: ["BLOCK_MERCADOLIBRE_CLIPS", "UNBLOCK_MERCADOLIBRE_CLIPS"],
            sheinImagesBlocked: ["BLOCK_SHEIN_IMAGES", "UNBLOCK_SHEIN_IMAGES"],
            aliExpressImagesBlocked: ["BLOCK_ALIEXPRESS_IMAGES", "UNBLOCK_ALIEXPRESS_IMAGES"],
            cookidooImagesBlocked: ["BLOCK_COOKIDOO_IMAGES", "UNBLOCK_COOKIDOO_IMAGES"],
            zonapropImagesBlocked: ["BLOCK_ZONAPROP_IMAGES", "UNBLOCK_ZONAPROP_IMAGES"],
            myheritageImagesBlocked: ["BLOCK_MYHERITAGE_IMAGES", "UNBLOCK_MYHERITAGE_IMAGES"],
            safeShoppingEnabled: ["ENABLE_SAFE_SHOPPING", "DISABLE_SAFE_SHOPPING"],
            safeShoppingMercadoLibre: ["ENABLE_SAFE_SHOPPING_ML", "DISABLE_SAFE_SHOPPING_ML"],
            safeShoppingShein: ["ENABLE_SAFE_SHOPPING_SHEIN", "DISABLE_SAFE_SHOPPING_SHEIN"],
            safeShoppingAliExpress: ["ENABLE_SAFE_SHOPPING_ALIEXPRESS", "DISABLE_SAFE_SHOPPING_ALIEXPRESS"],
            safeShoppingAmazon: ["ENABLE_SAFE_SHOPPING_AMAZON", "DISABLE_SAFE_SHOPPING_AMAZON"],
            safeShoppingAirbnb: ["ENABLE_SAFE_SHOPPING_AIRBNB", "DISABLE_SAFE_SHOPPING_AIRBNB"],
            safeShoppingBooking: ["ENABLE_SAFE_SHOPPING_BOOKING", "DISABLE_SAFE_SHOPPING_BOOKING"],
            whatsappBlockStatus: ["BLOCK_WHATSAPP_STATUS", "UNBLOCK_WHATSAPP_STATUS"],
            whatsappBlockChannels: ["BLOCK_WHATSAPP_CHANNELS", "UNBLOCK_WHATSAPP_CHANNELS"],
            mercadoPagoBlockOffers: ["BLOCK_MERCADOPAGO_OFFERS", "UNBLOCK_MERCADOPAGO_OFFERS"],
            mercadoPagoBlockOffersAccessibility: ["BLOCK_MP_OFFERS_ACCESSIBILITY", "UNBLOCK_MP_OFFERS_ACCESSIBILITY"],
            mercadoPagoBlockOffersVpn: ["BLOCK_MP_OFFERS_VPN", "UNBLOCK_MP_OFFERS_VPN"],
            blockMlInMp: ["BLOCK_ML_IN_MP", "UNBLOCK_ML_IN_MP"],
            blockPopularNonKosher: ["BLOCK_POPULAR_NON_KOSHER", "UNBLOCK_POPULAR_NON_KOSHER"],
            hideSuspendedApps: ["ENABLE_HIDE_SUSPENDED_APPS", "DISABLE_HIDE_SUSPENDED_APPS"],
            stealthModeEnabled: ["ENABLE_STEALTH", "DISABLE_STEALTH"],
            kosherLauncherEnabled: ["ENABLE_KOSHER_LAUNCHER", "DISABLE_KOSHER_LAUNCHER"],
            accessibilityProtected: ["PROTECT_ACCESSIBILITY", "UNPROTECT_ACCESSIBILITY"],
            // Protecciones de Accesibilidad (17/8/2026) — tambien por grupo
            // 4/9/2026 — ajustes/actividad de la cuenta de Google (historial de YouTube).
            googleAccountWebBlocked: ["BLOCK_GOOGLE_ACCOUNT_WEB", "UNBLOCK_GOOGLE_ACCOUNT_WEB"],
            googleAccountBlockStrict: ["SET_GOOGLE_ACCOUNT_MODE_STRICT", "SET_GOOGLE_ACCOUNT_MODE_NORMAL"],
            captivePortalGuard: ["ENABLE_CAPTIVE_PORTAL_GUARD", "DISABLE_CAPTIVE_PORTAL_GUARD"],
            captivePortalCoverImages: ["ENABLE_CAPTIVE_PORTAL_IMAGES", "DISABLE_CAPTIVE_PORTAL_IMAGES"],
            contactPhotoPickerBlocked: ["BLOCK_CONTACT_PHOTO_PICKER", "UNBLOCK_CONTACT_PHOTO_PICKER"],
            geminiMessagesBlocked: ["BLOCK_GEMINI_MESSAGES", "UNBLOCK_GEMINI_MESSAGES"],
            santanderBlocked: ["BLOCK_SANTANDER", "UNBLOCK_SANTANDER"],
            localeChangeBlocked: ["BLOCK_LOCALE_CHANGE", "UNBLOCK_LOCALE_CHANGE"],
            settingsEvasionEnabled: ["ENABLE_SETTINGS_EVASION", "DISABLE_SETTINGS_EVASION"],
            accBounceSettings: ["ENABLE_ACC_BOUNCE_SETTINGS", "DISABLE_ACC_BOUNCE_SETTINGS"],
            accNag: ["ENABLE_ACC_NAG", "DISABLE_ACC_NAG"],
            persistentNotificationsEnabled: ["ENABLE_PERSISTENT_NOTIFICATIONS", "DISABLE_PERSISTENT_NOTIFICATIONS"],
            accSuspendAll: ["ENABLE_ACC_SUSPEND_ALL", "DISABLE_ACC_SUSPEND_ALL"],
            bootGateWaitAccessibility: ["ENABLE_BOOT_GATE_ACCESSIBILITY", "DISABLE_BOOT_GATE_ACCESSIBILITY"],
            bootGateEnabled: ["ENABLE_BOOT_GATE", "DISABLE_BOOT_GATE"],
            webviewBlocked: ["BLOCK_WEBVIEW", "UNBLOCK_WEBVIEW"],
            iabFinderEnabled: ["ENABLE_IAB_FINDER", "DISABLE_IAB_FINDER"],
            iabFinderStrict: ["SET_IAB_MODE_STRICT", "SET_IAB_MODE_STANDARD"],
            iabFinderEnforce: ["DISABLE_IAB_SIMULATION", "ENABLE_IAB_SIMULATION"]
        } [policyKey];
        
        if (!mapping) return;
        if (policyKey === "iabFinderEnforce" && active) {
            if (!confirm("¿Activar el bloqueo real de navegadores embebidos (IAB) en TODOS los equipos de este grupo?\n\nDejará de estar en simulación y empezará a rebotar pantallas detectadas como navegador embebido o Custom Tab.")) {
                el.checked = false;
                return;
            }
        }
        if (policyKey === "iabFinderStrict" && active) {
            if (!confirm("¿Activar modo ESTRICTO (bloquea WebViews grandes sin URL verificada) en TODOS los equipos de este grupo?\n\nPuede afectar bancos o apps híbridas que no tengan excepción explícita.")) {
                el.checked = false;
                return;
            }
        }
        const cmd = active ? mapping[0] : mapping[1];
        const pkgs = (policyKey === "webviewBlocked") ? ["com.android.chrome"] : null;
        
        database.ref(`groups/${selectedGroupId}/policies/${policyKey}`).set(active)
            .catch(err => alert("✗ No se pudo guardar la política en el grupo: " + err.message));
        runCommandOnGroup(selectedGroupId, cmd, pkgs, el);
    });
}

// 11. Acciones de Mantenimiento
if (groupActionUnsuspendAll) {
    groupActionUnsuspendAll.addEventListener("click", () => {
        if (!selectedGroupId) return;
        if (confirm("¿Desbloquear todas las aplicaciones suspendidas en TODOS los celulares de este grupo?")) {
            runCommandOnGroup(selectedGroupId, "UNSUSPEND_ALL_APPS", null, groupActionUnsuspendAll);
        }
    });
}

if (groupActionUpdateApp && groupUpdatePackageInput) {
    groupActionUpdateApp.addEventListener("click", () => {
        if (!selectedGroupId) return;
        const pkg = groupUpdatePackageInput.value.trim();
        if (pkg === "") {
            alert("Escribí el nombre del paquete para actualizar.");
            return;
        }
        if (confirm(`¿Enviar orden de actualización para "${pkg}" a todos los celulares del grupo?`)) {
            runCommandOnGroup(selectedGroupId, "UPDATE_APP", [pkg], groupActionUpdateApp);
            groupUpdatePackageInput.value = "";
        }
    });
}

if (groupActionUpdateLocksuite) {
    groupActionUpdateLocksuite.addEventListener("click", () => {
        if (!selectedGroupId) return;
        if (confirm("¿Actualizar la aplicación LockSuite (sistema) en todos los celulares de este grupo?")) {
            runCommandOnGroup(selectedGroupId, "UPDATE_LOCKSUITE", null, groupActionUpdateLocksuite);
        }
    });
}

if (groupActionUpdateLocksuiteBeta) {
    groupActionUpdateLocksuiteBeta.addEventListener("click", () => {
        if (!selectedGroupId) return;
        if (confirm("¿Actualizar al canal BETA de LockSuite a todos los celulares de este grupo?")) {
            runCommandOnGroup(selectedGroupId, "UPDATE_LOCKSUITE_BETA", null, groupActionUpdateLocksuiteBeta);
        }
    });
}

// 12. Eliminar Grupo
if (groupDeleteBtn) {
    groupDeleteBtn.addEventListener("click", () => {
        if (!selectedGroupId) return;
        const group = currentGroupsData[selectedGroupId] || {};
        if (confirm(`¿Eliminar el grupo "${group.name || "este grupo"}"?\n\nLos celulares seguirán funcionando individualmente.`)) {
            groupDeleteBtn.disabled = true;
            database.ref(`groups/${selectedGroupId}`).remove().then(() => {
                closeGroupSidebar();
            }).catch(err => {
                alert("Error al eliminar grupo: " + err.message);
            }).finally(() => {
                groupDeleteBtn.disabled = false;
            });
        }
    });
}

// ==========================================
// LÓGICA DE DISPOSITIVOS ARCHIVADOS
// ==========================================
function renderArchivedDevicesList(archived) {
    if (!archivedList) return;
    archivedList.innerHTML = "";
    
    const entries = Object.entries(archived);
    if (entries.length === 0) {
        archivedList.innerHTML = '<p class="loading-text" style="grid-column: 1/-1;">No hay ningún dispositivo archivado en la base de datos.</p>';
        return;
    }
    
    entries.forEach(([deviceId, device]) => {
        const name = field(device, "deviceName", "Dispositivo sin nombre");
        const model = field(device, "model", "Modelo desconocido");
        const archivedAt = device._archivedAt ? new Date(device._archivedAt).toLocaleString("es-AR") : "Fecha desconocida";
        
        const card = document.createElement("div");
        card.className = "card";
        card.style.background = "var(--navy-medium)";
        card.style.borderRadius = "16px";
        card.style.padding = "20px";
        card.style.display = "flex";
        card.style.flexDirection = "column";
        card.style.justifyContent = "space-between";
        card.style.gap = "12px";
        
        const header = document.createElement("div");
        header.style.display = "flex";
        header.style.justifyContent = "space-between";
        header.style.alignItems = "flex-start";
        
        const info = document.createElement("div");
        const title = document.createElement("h2");
        title.style.margin = "0";
        title.style.fontSize = "16px";
        title.textContent = name;
        
        const modelLabel = document.createElement("p");
        modelLabel.style.margin = "4px 0 0 0";
        modelLabel.style.fontSize = "12px";
        modelLabel.style.color = "var(--text-gray)";
        modelLabel.textContent = `${model} (ID: ${deviceId.substring(0, 8)}...)`;
        
        info.appendChild(title);
        info.appendChild(modelLabel);
        
        const badge = document.createElement("span");
        badge.className = "badge inactive";
        badge.textContent = "Archivado";
        
        header.appendChild(info);
        header.appendChild(badge);
        card.appendChild(header);
        
        const dateText = document.createElement("p");
        dateText.style.margin = "0";
        dateText.style.fontSize = "11px";
        dateText.style.color = "var(--text-gray)";
        dateText.textContent = `Archivado el: ${archivedAt}`;
        card.appendChild(dateText);
        
        const actions = document.createElement("div");
        actions.style.display = "flex";
        actions.style.gap = "8px";
        
        const restoreBtn = document.createElement("button");
        restoreBtn.style.flex = "1";
        restoreBtn.style.padding = "8px";
        restoreBtn.style.fontSize = "12px";
        restoreBtn.style.background = "var(--success-green)";
        restoreBtn.style.color = "white";
        restoreBtn.style.borderRadius = "8px";
        restoreBtn.style.border = "none";
        restoreBtn.style.cursor = "pointer";
        restoreBtn.textContent = "🔓 Restaurar";
        restoreBtn.addEventListener("click", () => restoreArchivedDevice(deviceId, device, restoreBtn));
        
        const deleteBtn = document.createElement("button");
        deleteBtn.style.flex = "1";
        deleteBtn.style.padding = "8px";
        deleteBtn.style.fontSize = "12px";
        deleteBtn.style.background = "#7f1d1d";
        deleteBtn.style.color = "white";
        deleteBtn.style.border = "1px solid #ef4444";
        deleteBtn.style.borderRadius = "8px";
        deleteBtn.style.cursor = "pointer";
        deleteBtn.textContent = "🗑️ Eliminar";
        deleteBtn.addEventListener("click", () => deleteArchivedDevicePermanently(deviceId, name, deleteBtn));
        
        actions.appendChild(restoreBtn);
        actions.appendChild(deleteBtn);
        card.appendChild(actions);
        
        archivedList.appendChild(card);
    });
}

// Restaurar dispositivo archivado
async function restoreArchivedDevice(deviceId, device, button) {
    if (confirm(`¿Restaurar el dispositivo "${device.deviceName || device.model || deviceId}" al panel activo?`)) {
        button.disabled = true;
        try {
            // Eliminar marca de archivo temporal
            const restoredData = { ...device };
            delete restoredData._archivedAt;
            // Evitar que trustedAdmins o pendingCommands viejos del snapshot archivado disparen
            // rechazo de reglas (.validate: false) o queden incoherentes al restaurar.
            delete restoredData.trustedAdmins;
            delete restoredData.pendingCommands;
            if (restoredData.info && typeof restoredData.info === "object") {
                restoredData.info = { ...restoredData.info };
                delete restoredData.info.trustedAdmins;
            }
            
            // Escribir apps en deviceApps y datos base en devices, y borrar de archivedDevices
            if (restoredData.apps && typeof restoredData.apps === "object") {
                await database.ref(`deviceApps/${deviceId}`).set(restoredData.apps);
                delete restoredData.apps;
            }
            await database.ref(`devices/${deviceId}`).set(restoredData);
            await database.ref(`archivedDevices/${deviceId}`).remove();
        } catch (err) {
            alert("Error al restaurar dispositivo: " + err.message);
            button.disabled = false;
        }
    }
}

// Eliminar dispositivo archivado definitivamente
async function deleteArchivedDevicePermanently(deviceId, name, button) {
    const confirmed1 = confirm(`⚠️ ¿Eliminar definitivamente "${name}"?\n\nEsta acción eliminará para siempre todos los registros y credenciales de este celular.`);
    if (!confirmed1) return;
    const confirmed2 = confirm(`¿Estás seguro de que querés eliminar permanentemente "${name}"?`);
    if (!confirmed2) return;
    
    button.disabled = true;
    try {
        await database.ref(`archivedDevices/${deviceId}`).remove();
        await database.ref(`deviceSecrets/${deviceId}`).remove().catch(() => {});
        // 6/11/2026 (B.110): también su registro de errores (el aviso promete borrar "todos los registros").
        await database.ref(`deviceDiag/${deviceId}`).remove().catch(() => {});
        await database.ref(`deviceApps/${deviceId}`).remove().catch(() => {});
        await database.ref(`deviceClaims/${deviceId}`).remove().catch(() => {});
        await database.ref(`deviceWhitelists/${deviceId}`).remove().catch(() => {});
        await database.ref(`deviceWhitelistBackups/${deviceId}`).remove().catch(() => {});
    } catch (err) {
        alert("Error al eliminar dispositivo: " + err.message);
        button.disabled = false;
    }
}

// ==========================================
// AJUSTES GLOBALES Y TIENDA KOSHER
// ==========================================
if (saveGlobalAllowedPackagesBtn) {
    saveGlobalAllowedPackagesBtn.addEventListener("click", () => {
        const val = globalAllowedPackagesInput.value.split(",").map(p => p.trim()).filter(Boolean);
        saveGlobalAllowedPackagesBtn.disabled = true;
        globalAllowedStatusMsg.textContent = "Guardando...";
        database.ref("globalSettings/allowedPackages").set(val)
            .then(() => {
                globalAllowedStatusMsg.textContent = "✓ Configuración guardada correctamente.";
                setTimeout(() => globalAllowedStatusMsg.textContent = "", 4000);
            })
            .catch(err => {
                globalAllowedStatusMsg.textContent = "✗ Error al guardar: " + err.message;
            })
            .finally(() => {
                saveGlobalAllowedPackagesBtn.disabled = false;
            });
    });
}

// ─────────────────────────────────────────────────────────────────────────────
// CHECKSUM DE LOS APK DE LA TIENDA (10/9/2026) — cierra B.6. Ver app/util/ApkChecksum.kt
// ─────────────────────────────────────────────────────────────────────────────
//
// El celular instala las apps de la tienda EN SILENCIO y con privilegio de Device Owner.
// `ApkSignatureVerifier` (B.37) no puede protegerlas porque compara contra el paquete YA
// instalado, y estas son primeras instalaciones. Sin el sha256, cualquiera que pudiera
// cambiar el contenido servido en `apkUrl` conseguiría ejecución silenciosa con
// privilegios en toda la flota.
//
// El hash se calcula ACÁ, en el navegador, al cargar la app. No se le pide al
// administrador que lo pegue a mano: un paso manual en un control de seguridad es un
// paso que se va a saltear, y la protección queda decorativa.

/** sha256 en hexadecimal minúscula de un ArrayBuffer, con `crypto.subtle`. */
async function sha256Hex(buffer) {
    const hash = await crypto.subtle.digest("SHA-256", buffer);
    return Array.from(new Uint8Array(hash))
        .map(b => b.toString(16).padStart(2, "0"))
        .join("");
}

/**
 * Descarga el APK y devuelve su sha256.
 *
 * Puede fallar por CORS si el APK está hospedado fuera de Firebase (GitHub Releases, por
 * ejemplo, no manda `Access-Control-Allow-Origin`). En ese caso NO se inventa nada ni se
 * guarda la entrada sin hash: se le dice al administrador cómo calcularlo en su PC. Que
 * el paso manual exista solo para ese caso es distinto de pedirlo siempre.
 */
async function calcularSha256DeUrl(url) {
    const resp = await fetch(url, { cache: "no-store" });
    if (!resp.ok) throw new Error(`el servidor respondió HTTP ${resp.status}`);
    return await sha256Hex(await resp.arrayBuffer());
}

function explicarFalloDeHash(url, err) {
    return (
        "No se pudo descargar el APK desde el panel para calcular su huella.\n\n" +
        `Motivo: ${err.message}\n\n` +
        "Suele ser CORS: el navegador no puede leer archivos de otro dominio (GitHub " +
        "Releases, Drive, etc.) desde esta página. Dos salidas:\n\n" +
        "  1. Subir el APK a Firebase Hosting (admin-backend/public/) y usar esa URL. Es " +
        "lo recomendado: además deja de depender de un tercero.\n" +
        "  2. Calcular la huella en tu PC y pegarla:\n" +
        "       PowerShell:  Get-FileHash .\\app.apk -Algorithm SHA256\n" +
        "       CMD:         certutil -hashfile app.apk SHA256\n\n" +
        "Sin la huella, el celular NO va a instalar esa app: no tiene forma de saber que " +
        "el archivo que baja es el que subiste."
    );
}

// Conmutador discreto de la tienda clásica de APKs
const toggleOldStoreBtn = document.getElementById("toggle-old-store-btn");
const closeOldStoreBtn = document.getElementById("close-old-store-btn");
const oldStoreCard = document.getElementById("old-store-card");

if (toggleOldStoreBtn && oldStoreCard) {
    toggleOldStoreBtn.addEventListener("click", () => {
        const isHidden = oldStoreCard.style.display === "none" || !oldStoreCard.style.display;
        oldStoreCard.style.display = isHidden ? "block" : "none";
        toggleOldStoreBtn.textContent = isHidden ? "📦 Ocultar Tienda de APKs" : "📦 Tienda clásica de APKs (GitHub)";
        if (isHidden) {
            oldStoreCard.scrollIntoView({ behavior: "smooth", block: "nearest" });
        }
    });
}
if (closeOldStoreBtn && oldStoreCard) {
    closeOldStoreBtn.addEventListener("click", () => {
        oldStoreCard.style.display = "none";
        if (toggleOldStoreBtn) toggleOldStoreBtn.textContent = "📦 Tienda clásica de APKs (GitHub)";
    });
}

if (addStoreAppBtn) {
    addStoreAppBtn.addEventListener("click", async () => {
        const label = storeAppLabel.value.trim();
        const pkg = storeAppPackage.value.trim();
        const url = storeAppUrl.value.trim();
        if (!label || !pkg || !url) {
            alert("Por favor, completa todos los campos.");
            return;
        }
        if (!/^[a-zA-Z0-9_.]+$/.test(pkg)) {
            alert("Nombre de paquete inválido.");
            return;
        }
        const key = pkg.replace(/\./g, "_");
        const textoOriginal = addStoreAppBtn.textContent;
        addStoreAppBtn.disabled = true;
        try {
            addStoreAppBtn.textContent = "⏳ Descargando para verificar…";
            let sha256;
            try {
                sha256 = await calcularSha256DeUrl(url);
            } catch (err) {
                const manual = prompt(
                    explicarFalloDeHash(url, err) + "\n\nSi ya la calculaste, pegala acá:",
                    ""
                );
                if (!manual || !/^[0-9a-fA-F]{64}$/.test(manual.trim())) {
                    alert("No se agregó la app: sin una huella sha256 válida de 64 caracteres, el celular no la instalaría.");
                    return;
                }
                sha256 = manual.trim().toLowerCase();
            }
            addStoreAppBtn.textContent = "⏳ Guardando…";
            await database.ref("storeApps/" + key).set({
                label: label,
                packageName: pkg,
                apkUrl: url,
                sha256: sha256,
                sha256At: Date.now()
            });
            storeAppLabel.value = "";
            storeAppPackage.value = "";
            storeAppUrl.value = "";
        } catch (err) {
            alert("Error al agregar: " + err.message);
        } finally {
            addStoreAppBtn.disabled = false;
            addStoreAppBtn.textContent = textoOriginal;
        }
    });
}

/**
 * Recalcula la huella de una entrada existente. Es lo que arregla en un clic las apps
 * cargadas antes del 10/9, que no tienen `sha256` y por eso el celular no instala.
 *
 * ⚠️ Es también lo que hay que correr **cada vez que se reemplaza el APK en esa URL**: el
 * archivo cambia y la huella publicada deja de coincidir, y ahí el celular hace lo
 * correcto —no instalar— pero el administrador lo ve como "dejó de andar". El botón dice
 * la fecha del último cálculo justamente para que eso se pueda razonar.
 */
async function recalcularShaTienda(key, app, boton) {
    const textoOriginal = boton.textContent;
    boton.disabled = true;
    boton.textContent = "⏳ Verificando…";
    try {
        const sha256 = await calcularSha256DeUrl(app.apkUrl);
        await database.ref("storeApps/" + key).update({ sha256: sha256, sha256At: Date.now() });
    } catch (err) {
        const manual = prompt(explicarFalloDeHash(app.apkUrl, err) + "\n\nSi ya la calculaste, pegala acá:", "");
        if (manual && /^[0-9a-fA-F]{64}$/.test(manual.trim())) {
            await database.ref("storeApps/" + key)
                .update({ sha256: manual.trim().toLowerCase(), sha256At: Date.now() });
        } else if (manual !== null) {
            alert("Esa huella no tiene forma de sha256 (64 caracteres hexadecimales). No se guardó.");
        }
    } finally {
        boton.disabled = false;
        boton.textContent = textoOriginal;
    }
}

function renderStoreApps(storeApps) {
    if (!storeAppsList) return;
    storeAppsList.innerHTML = "";
    const entries = Object.entries(storeApps);
    if (entries.length === 0) {
        storeAppsList.innerHTML = '<p class="loading-text" style="grid-column: 1/-1;">No hay aplicaciones en la tienda.</p>';
        return;
    }
    entries.forEach(([key, app]) => {
        const card = document.createElement("div");
        card.className = "group-card";
        card.style.padding = "16px";
        card.style.display = "flex";
        card.style.flexDirection = "column";
        card.style.justifyContent = "space-between";
        // 10/9/2026 (B.6) — el estado del checksum es lo primero que hay que ver de una
        // entrada, porque sin él el celular NO la instala. Una entrada sin sha256 se
        // muestra en rojo y con el botón que lo arregla: si solo se mostrara el error en
        // el celular, el administrador tendría que ir a buscarlo ahí.
        const tieneSha = typeof app.sha256 === "string" && /^[0-9a-f]{64}$/i.test(app.sha256);
        const shaFecha = app.sha256At ? new Date(app.sha256At).toLocaleDateString() : null;
        const splitCount = Number(app.splitCount) || 1;
        const fmt = String(app.bundleFormat || "").toLowerCase();
        const isSplit = splitCount > 1 || (fmt && fmt !== "apk");
        const splitHtml = isSplit
            ? `<p style="font-size:11px; color:var(--accent-cyan); margin:4px 0;">📦 ${escapeHtml(splitCount > 1 ? `Split (${splitCount} APKs)` : `Split (${fmt.toUpperCase()})`)}</p>`
            : "";
        const shaHtml = tieneSha
            ? `<p style="font-size:11px; color:var(--success-green); margin:6px 0 0 0;" title="${escapeHtml(app.sha256)}">
                 ✓ Verificable${shaFecha ? ` — huella calculada el ${shaFecha}` : ""}
               </p>`
            : `<p style="font-size:11px; color:#e79b93; margin:6px 0 0 0;">
                 ⚠ Sin huella sha256: <strong>los celulares no la van a instalar.</strong>
               </p>`;
        card.innerHTML = `
            <div>
                <h3 style="margin-top:0; margin-bottom:8px;">${escapeHtml(app.label)}</h3>
                <p style="font-size:12px; color:var(--text-gray); margin: 4px 0;"><strong>Paquete:</strong> ${escapeHtml(app.packageName)}</p>
                ${splitHtml}
                <p style="font-size:11px; color:var(--accent); word-break:break-all; margin: 4px 0;"><strong>URL:</strong> ${escapeHtml(app.apkUrl)}</p>
                ${shaHtml}
            </div>
            <div style="display:flex; gap:8px; margin-top:12px; flex-wrap:wrap;">
              <button class="action-btn sha-btn" style="background:${tieneSha ? "var(--navy-light)" : "var(--accent)"}; color:${tieneSha ? "var(--text-light)" : "var(--navy-dark)"}; font-size:12px; padding:6px 12px; border-radius:6px; font-weight:bold; border:none; cursor:pointer;">
                ${tieneSha ? "↻ Recalcular huella" : "🔒 Calcular huella"}
              </button>
              <button class="action-btn delete-btn" style="background:var(--alert-red); font-size:12px; padding:6px 12px; color:white; border-radius:6px; font-weight:bold; border:none; cursor:pointer;">Eliminar</button>
            </div>
        `;
        card.querySelector(".sha-btn").addEventListener("click", ev => {
            recalcularShaTienda(key, app, ev.currentTarget);
        });
        card.querySelector(".delete-btn").addEventListener("click", () => {
            if (confirm(`¿Seguro que querés quitar "${app.label}" de la tienda?`)) {
                database.ref("storeApps/" + key).remove();
            }
        });
        storeAppsList.appendChild(card);
    });
}

// Listeners de storeApps / allowedPackages ahora viven dentro de startRealtimeSync() / stopRealtimeSync()
// para no suscribirse antes de validar authorizedAdminsUids ni dejar listeners colgados al cerrar sesión.
// Cache buster: 2026-07-26T18:53


// ─────────────────────────────────────────────────────────────────────────────
// App Android: resultado del login por redirección
// ─────────────────────────────────────────────────────────────────────────────
// signInWithRedirect no devuelve por la promesa del click: el resultado llega en el
// SIGUIENTE arranque de la página. Si Google devuelve un error (consentimiento
// cancelado, cuenta bloqueada, dominio no autorizado en Firebase Auth), sin esto no
// se ve por ningún lado y desde el celular parece que "el botón no hace nada".
// El caso de éxito no necesita nada: lo levanta onAuthStateChanged.
if (typeof auth !== "undefined" && typeof auth.getRedirectResult === "function") {
    auth.getRedirectResult().catch(err => {
        const box = document.getElementById("login-error");
        if (box) box.textContent = "Error al iniciar sesión con Google: " + ((err && err.message) || err);
    });
}

// Helper de tienda compartida: agrega o saca un paquete de `globalSettings/allowedPackages`.
/** Agrega o saca un paquete de `globalSettings/allowedPackages` (tienda administrada). */
async function syncStoreAllowedPackage(pkg, permitir) {
    const ref = database.ref("globalSettings/allowedPackages");
    const snap = await ref.once("value");
    const actual = snap.val() || [];
    const lista = Array.isArray(actual) ? actual.slice() : Object.values(actual);
    const i = lista.indexOf(pkg);
    if (permitir && i < 0) {
        lista.push(pkg);
    } else if (!permitir && i >= 0) {
        lista.splice(i, 1);
    } else {
        return; // ya estaba como corresponde: no se escribe por escribir
    }
    await ref.set(lista);
    // El cuadro de texto de Ajustes lee el mismo nodo y tiene su propio listener, así
    // que se actualiza solo. No se toca acá para no pisar lo que el usuario esté
    // escribiendo en ese momento.
}

// ═════════════════════════════════════════════════════════════════════════════
// ALTA POR QR (10/9/2026, B.61) — ver app/receiver/DeviceAdminReceiver.kt
// ═════════════════════════════════════════════════════════════════════════════
//
// Las claves del JSON están VERIFICADAS contra la documentación de Android y contra
// la guía de aprovisionamiento de Samsung Knox el 10/9/2026, no escritas de memoria:
// el nombre y el formato del checksum cambiaron entre versiones y un QR mal armado
// falla en el equipo con un mensaje inútil.
//
// ⚠️ SE USA SIGNATURE_CHECKSUM Y NO PACKAGE_CHECKSUM, Y LA DIFERENCIA IMPORTA:
//   · SIGNATURE_CHECKSUM identifica a QUIÉN firmó la app (hash del certificado).
//     Un QR impreso sigue sirviendo después de cada actualización.
//   · PACKAGE_CHECKSUM identifica a un APK exacto (hash del archivo). Con ese,
//     **cada versión nueva invalidaría todos los QR ya impresos** — inaceptable en
//     un proyecto que va por la 0.6.48 y publica casi todas las semanas.
// Requiere Android 6.0+ para SHA-256; el minSdk del proyecto es 24 (Android 7).
//
// La huella NO se pide a mano ni se calcula acá: la publica cada equipo en
// `signatureChecksum` (ver ApkSignatureVerifier.checksumDeFirmaParaQr). El primer
// equipo se da de alta por ADB como siempre, y desde ahí el panel ya tiene el dato.

const QR_APK_URL = ((typeof location !== "undefined" && location.origin === "https://panel.locksuite.download") ? location.origin : "https://ota.locksuite.download") + "/locksuite-latest.apk";
const QR_COMPONENTE = "com.ejemplo.locksuite/com.ejemplo.locksuite.receiver.DeviceAdminReceiver";
// ⚠️ Tiene que coincidir EXACTA con DeviceAdminReceiver.EXTRA_NIVEL_PERFIL. Una clave
// desalineada no da error: el equipo se enrola y queda sin configurar (bug de B.28).
const QR_EXTRA_NIVEL = "com.ejemplo.locksuite.PROFILE_LEVEL";

const qrLevelSelect = document.getElementById("qr-level");
const qrBuildBtn = document.getElementById("qr-build-btn");
const qrCopyBtn = document.getElementById("qr-copy-btn");
const qrJsonBox = document.getElementById("qr-json");
const qrStatusMsg = document.getElementById("qr-status-msg");
const qrPendingList = document.getElementById("qr-pending-list");
const qrCanvas = document.getElementById("qr-canvas");

function setQrStatus(msg, isError) {
    if (!qrStatusMsg) return;
    qrStatusMsg.textContent = msg || "";
    qrStatusMsg.style.color = isError ? "var(--alert-red)" : "var(--accent)";
    if (msg) setTimeout(() => { if (qrStatusMsg.textContent === msg) qrStatusMsg.textContent = ""; }, 8000);
}

/**
 * La huella de firma la publican los equipos ya enrolados.
 *
 * 30/12/2026 (B.173): se tomaba la del PRIMER equipo de la lista, sin mirar nada. Es un dato que
 * escribe cada celular: uno solo con un LockSuite compilado con otra clave (o un registro basura)
 * alcanzaba para que TODOS los QR salieran con una huella ajena, y el alta fallaba con «no se puede
 * configurar el dispositivo» sin decir por qué. Ahora gana la que publica la mayoría, y solo si tiene
 * la forma de una huella (SHA-256 en base64 de URL, sin relleno: 43 caracteres).
 */
function huellaDeFirmaConocida() {
    const votos = {};
    Object.values(currentDevicesData || {}).forEach(d => {
        const h = field(d, "signatureChecksum", "");
        if (typeof h === "string" && /^[A-Za-z0-9_-]{43}$/.test(h)) votos[h] = (votos[h] || 0) + 1;
    });
    return Object.keys(votos).sort((a, b) => votos[b] - votos[a])[0] || "";
}

function renderQrLevels() {
    if (!qrLevelSelect || qrLevelSelect.options.length > 0) return;
    // Los mismos ids que EnrollmentProfiles.kt. check_profile_sync.py compara las listas.
    [["kosher_estricto", "Nivel 1 — Kosher estricto"],
     ["trabajo", "Nivel 2 — Trabajo"],
     ["base_minima", "Nivel 3 — Base mínima"],
     ["solo_llamadas", "Nivel 5 — Solo llamadas"],
     ["lite", "Nivel 6 — Lite"]].forEach(([id, etiqueta]) => {
        const o = document.createElement("option");
        o.value = id; o.textContent = etiqueta;
        qrLevelSelect.appendChild(o);
    });
}

qrBuildBtn && qrBuildBtn.addEventListener("click", () => {
    renderQrLevels();
    const huella = huellaDeFirmaConocida();
    if (!huella) {
        setQrStatus("Todavía no hay ningún equipo que haya publicado la huella de firma. " +
            "Da de alta el primero por ADB como siempre; desde ahí el panel ya tiene el dato.", true);
        return;
    }
    const payload = {
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME": QR_COMPONENTE,
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM": huella,
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": QR_APK_URL,
        "android.app.extra.PROVISIONING_SKIP_ENCRYPTION": true,
        "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED": true,
        "android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE": {}
    };
    payload["android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE"][QR_EXTRA_NIVEL] =
        qrLevelSelect.value;
    // El QR lleva el JSON COMPACTO, no el indentado: los espacios y saltos del
    // `null, 2` son bytes de más y empujan el código a una versión más alta, o sea
    // módulos más chicos y más difíciles de escanear con una cámara vieja. Lo
    // indentado es solo para mirarlo.
    const compacto = JSON.stringify(payload);
    if (qrJsonBox) qrJsonBox.value = JSON.stringify(payload, null, 2);
    try {
        if (qrCanvas) {
            qrCanvas.innerHTML = LockSuiteQR.svg(compacto, { lado: 320, margen: 4 });
            qrCanvas.style.display = "block";
        }
        const info = LockSuiteQR.generar(compacto);
        setQrStatus("Listo — código versión " + info.version + ". Escanealo desde la pantalla " +
            "de bienvenida del equipo reseteado (seis toques).");
    } catch (e) {
        // Si el dibujo falla, el JSON igual queda a la vista: se puede armar el
        // código a mano. Lo que no puede pasar es que no se diga nada (B.42).
        if (qrCanvas) qrCanvas.style.display = "none";
        setQrStatus("No se pudo dibujar el código (" + e.message + "). Los datos están " +
            "abajo: pasalos por un generador de QR.", true);
    }
});

qrCopyBtn && qrCopyBtn.addEventListener("click", () => {
    if (!qrJsonBox || !qrJsonBox.value) { setQrStatus("Generá los datos primero.", true); return; }
    qrJsonBox.select();
    try { document.execCommand("copy"); setQrStatus("Copiado."); }
    catch (e) { setQrStatus("No se pudo copiar; seleccionalo a mano.", true); }
});

/** Los equipos con un alta a medio terminar, con su botón "Terminar alta". */
function renderQrPendientes() {
    renderQrLevels();
    if (!qrPendingList) return;
    const pend = Object.entries(currentDevicesData || {})
        .filter(([, d]) => field(d, "enrollmentPending", false));
    qrPendingList.innerHTML = "";
    if (pend.length === 0) {
        qrPendingList.innerHTML = '<p class="loading-text" style="grid-column:1/-1;">Ningún equipo tiene un alta a medio terminar.</p>';
        return;
    }
    pend.forEach(([id, d]) => {
        const card = document.createElement("div");
        card.className = "group-card";
        card.innerHTML =
            '<strong class="js-n" style="font-size:14px;"></strong>' +
            '<div style="font-size:12px; color:var(--text-gray); margin-top:6px;">' +
              'Falta bloquear el cambio de cuentas y de idioma.</div>' +
            '<div class="js-acc" style="margin-top:12px;"></div>';
        card.querySelector(".js-n").textContent =
            field(d, "deviceName", "") || field(d, "model", "") || id;
        const b = document.createElement("button");
        b.className = "action-btn";
        b.style.cssText = "background:var(--accent); color:var(--navy-dark); font-weight:bold; border:none; padding:8px 14px; border-radius:8px; cursor:pointer; font-size:12px;";
        b.textContent = "✔ Terminar alta";
        b.addEventListener("click", async () => {
            try {
                const ok = await runCommandOnDevice(id, "FINISH_ENROLLMENT", null, b);
                if (ok) setQrStatus("Alta terminada.");
                else setQrStatus("No se pudo enviar FINISH_ENROLLMENT (cancelado o con error).", true);
            } catch (e) { setQrStatus("Error: " + e.message, true); }
        });
        card.querySelector(".js-acc").appendChild(b);
        qrPendingList.appendChild(card);
    });
}

// ═════════════════════════════════════════════════════════════════════════════
// DETECTOR DE NAVEGADORES EMBEBIDOS (10/9/2026, B.60)
// Ver app/mdm/EmbeddedBrowserDetector.kt
// ═════════════════════════════════════════════════════════════════════════════
//
// Dos botones separados, y la separación ES la protección: "Encender detector"
// no hace que bloquee. Mientras la simulación esté puesta, el detector solo
// anota — y esa lista es lo único con lo que se puede decidir si apagarla sin
// romper el equipo. Es el mismo flujo que hizo usable el modo lista blanca en
// B.53, y acá pesa más porque el universo de apps es abierto.

const iabDeviceSelect = document.getElementById("iab-device");
const iabToggleBtn = document.getElementById("iab-toggle-btn");
const iabModeStdBtn = document.getElementById("iab-mode-std-btn");
const iabModeStrictBtn = document.getElementById("iab-mode-strict-btn");
const iabSimBtn = document.getElementById("iab-sim-btn");
const iabClearBtn = document.getElementById("iab-clear-btn");
const iabAuditList = document.getElementById("iab-audit-list");
const iabStatusMsg = document.getElementById("iab-status-msg");

function setIabStatus(msg, isError) {
    if (!iabStatusMsg) return;
    iabStatusMsg.textContent = msg || "";
    iabStatusMsg.style.color = isError ? "var(--alert-red)" : "var(--accent)";
    if (msg) setTimeout(() => { if (iabStatusMsg.textContent === msg) iabStatusMsg.textContent = ""; }, 8000);
}

/** Mismo desplegable que el de perfiles (B.58): elegir el celular, no pegar un ID. */
function renderIabDeviceSelect() {
    if (!iabDeviceSelect) return;
    const previo = iabDeviceSelect.value || selectedDeviceId || "";
    const entradas = Object.entries(currentDevicesData || {});
    iabDeviceSelect.innerHTML = "";
    if (entradas.length === 0) {
        const o = document.createElement("option");
        o.value = ""; o.textContent = "— no hay celulares dados de alta —";
        iabDeviceSelect.appendChild(o);
        return;
    }
    const vacio = document.createElement("option");
    vacio.value = ""; vacio.textContent = "— elegí un celular —";
    iabDeviceSelect.appendChild(vacio);
    entradas.forEach(([id, d]) => {
        const o = document.createElement("option");
        o.value = id;
        const nombre = field(d, "deviceName", "") || field(d, "model", "") || id;
        const on = field(d, "iabFinderEnabled", false);
        const sim = field(d, "iabFinderSimulation", true);
        const modeLbl = field(d, "iabFinderMode", "standard") === "strict" ? "Estricto" : "Estándar";
        o.textContent = nombre + (on ? (sim ? ` · simulando (${modeLbl})` : ` · BLOQUEANDO (${modeLbl})`) : " · apagado");
        if (id === previo) o.selected = true;
        iabDeviceSelect.appendChild(o);
    });
}

function renderIabAudit() {
    renderIabDeviceSelect();
    if (!iabAuditList) return;
    const id = iabDeviceSelect && iabDeviceSelect.value;
    const dev = id && currentDevicesData ? currentDevicesData[id] : null;

    const on = dev ? field(dev, "iabFinderEnabled", false) : false;
    const sim = dev ? field(dev, "iabFinderSimulation", true) : true;
    const mode = dev ? field(dev, "iabFinderMode", "standard") : "standard";
    const isStrict = mode === "strict";
    if (iabToggleBtn) iabToggleBtn.textContent = on ? "Apagar detector" : "Encender detector";
    if (iabModeStdBtn) {
        iabModeStdBtn.style.background = !isStrict && on ? "var(--accent)" : "var(--navy-medium)";
        iabModeStdBtn.style.color = !isStrict && on ? "var(--navy-dark)" : "var(--text-light)";
        iabModeStdBtn.textContent = !isStrict ? "✓ Modo: Estándar" : "Modo: Estándar";
    }
    if (iabModeStrictBtn) {
        iabModeStrictBtn.style.background = isStrict && on ? "var(--accent)" : "var(--navy-medium)";
        iabModeStrictBtn.style.color = isStrict && on ? "var(--navy-dark)" : "var(--text-light)";
        iabModeStrictBtn.textContent = isStrict ? "✓ Modo: Estricto" : "Modo: Estricto";
    }
    if (iabSimBtn) {
        iabSimBtn.textContent = sim ? "Pasar a bloquear de verdad" : "Volver a simulación";
        // No se puede pasar a bloquear un detector que está apagado: el botón lo dice
        // en vez de dejar mandar un comando que no hace nada visible (B.42).
        iabSimBtn.disabled = !on;
        iabSimBtn.style.opacity = on ? "1" : "0.45";
    }

    if (!dev) {
        iabAuditList.innerHTML = '<p class="loading-text" style="grid-column:1/-1;">Elegí un celular.</p>';
        return;
    }
    const audit = dev.embeddedBrowserAudit || {};
    const appModes = field(dev, "iabAppModes", {}) || {};
    // 30/12/2026 (B.173) — `iabAppModes` lo escribe el CELULAR, y se dibujaba como HTML sin filtrar:
    // un equipo modificado podía mandar ahí código que se ejecutaba en el panel, con la sesión del
    // administrador. Ahora solo se aceptan los cuatro modos que existen; cualquier otra cosa es «inherit».
    const MODOS_APP = new Set(["allow", "standard", "strict", "inherit"]);
    const filas = Object.values(audit).filter(Boolean)
        .sort((a, b) => (b.hits || 0) - (a.hits || 0));
    iabAuditList.innerHTML = "";
    if (filas.length === 0) {
        iabAuditList.innerHTML = '<p class="loading-text" style="grid-column:1/-1;">' +
            (on ? "Todavía no se detectó ningún navegador embebido en este celular."
                : "El detector está apagado en este celular.") + "</p>";
        return;
    }
    const descartadas = field(dev, "iabFinderDropped", 0);
    filas.forEach(f => {
        const pkg = f.packageName || "";
        const modoInformado = appModes[String(pkg).replace(/\./g, "_")];
        const currentAppMode = MODOS_APP.has(modoInformado) ? modoInformado : "inherit";
        const card = document.createElement("div");
        card.className = "group-card";
        const color = f.blocked ? "var(--alert-red)" : "var(--accent)";
        const etiqueta = f.blocked ? "bloqueada" : "solo anotada";
        const effLbl = f.effectiveMode === "strict" ? "Estricto" : "Estándar";
        card.innerHTML =
            '<div style="display:flex; justify-content:space-between; gap:8px;">' +
              '<strong class="js-pkg" style="font-size:13px; word-break:break-all;"></strong>' +
              '<span style="font-size:11px; font-weight:bold; white-space:nowrap; color:' + color + ';">' + etiqueta + ' · ' + effLbl + '</span>' +
            '</div>' +
            '<div class="js-motivo" style="font-size:12px; color:var(--text-gray); margin-top:6px;"></div>' +
            '<div class="js-url" style="font-size:11px; color:var(--accent); margin-top:3px; word-break:break-all;"></div>' +
            '<div style="font-size:11px; color:var(--text-gray); margin-top:4px;">' + (Number(f.hits) || 0) + ' vez/veces' +
              (f.antiLoopTriggered ? ' · <strong style="color:var(--accent-orange);">🛡️ Anti-bucle activado</strong>' : '') +
              (currentAppMode !== "inherit" ? ' · Regla app: <strong>' + escapeHtml(currentAppMode) + '</strong>' : '') +
            '</div>' +
            '<div class="js-quick-actions" style="display:flex; gap:6px; flex-wrap:wrap; margin-top:8px;"></div>';
        // textContent: el nombre del paquete, URL y el motivo vienen del equipo.
        card.querySelector(".js-pkg").textContent = pkg || "?";
        card.querySelector(".js-motivo").textContent = f.reason || "";
        const urlEl = card.querySelector(".js-url");
        if (f.detectedUrl) {
            urlEl.textContent = "URL: " + f.detectedUrl;
        } else {
            urlEl.remove();
        }
        const actionsBox = card.querySelector(".js-quick-actions");
        if (pkg) {
            [
                ["allow", "Permitir"],
                ["standard", "Estándar"],
                ["strict", "Estricto"],
                ["inherit", "Según perfil"]
            ].forEach(([mVal, mTxt]) => {
                const b = document.createElement("button");
                b.className = "app-toggle-btn";
                b.style.fontSize = "10px";
                b.style.padding = "3px 7px";
                if (currentAppMode === mVal) {
                    b.style.borderColor = "var(--accent)";
                    b.style.color = "var(--accent)";
                }
                b.textContent = mTxt;
                b.addEventListener("click", async () => {
                    try {
                        const ok = await runCommandOnDevice(id, "SET_APP_WEBVIEW_MODE", [pkg], b, null, { webViewMode: mVal });
                        if (ok) setIabStatus(`Regla para ${pkg}: ${mTxt}.`);
                    } catch (err) {
                        setIabStatus("Error: " + err.message, true);
                    }
                });
                actionsBox.appendChild(b);
            });
        }
        iabAuditList.appendChild(card);
    });
    if (descartadas > 0) {
        const aviso = document.createElement("p");
        aviso.className = "loading-text";
        aviso.style.gridColumn = "1/-1";
        aviso.textContent = "Y " + descartadas + " app(s) más que no entraron por el tope de la lista.";
        iabAuditList.appendChild(aviso);
    }
}

iabDeviceSelect && iabDeviceSelect.addEventListener("change", renderIabAudit);

iabModeStdBtn && iabModeStdBtn.addEventListener("click", async () => {
    const id = iabDeviceSelect && iabDeviceSelect.value;
    if (!id) { setIabStatus("Elegí un celular primero.", true); return; }
    try {
        const ok = await runCommandOnDevice(id, "SET_IAB_MODE_STANDARD", null, iabModeStdBtn);
        if (ok) setIabStatus("Modo cambiado a Estándar (respeta WebViews internos de contenido).");
        else setIabStatus("No se pudo cambiar a modo Estándar.", true);
    } catch (e) { setIabStatus("Error: " + e.message, true); }
});

iabModeStrictBtn && iabModeStrictBtn.addEventListener("click", async () => {
    const id = iabDeviceSelect && iabDeviceSelect.value;
    if (!id) { setIabStatus("Elegí un celular primero.", true); return; }
    try {
        const ok = await runCommandOnDevice(id, "SET_IAB_MODE_STRICT", null, iabModeStrictBtn);
        if (ok) setIabStatus("Modo cambiado a Estricto (bloquea WebViews grandes sin URL verificada).");
        else setIabStatus("No se pudo cambiar a modo Estricto.", true);
    } catch (e) { setIabStatus("Error: " + e.message, true); }
});

iabToggleBtn && iabToggleBtn.addEventListener("click", async () => {
    const id = iabDeviceSelect && iabDeviceSelect.value;
    if (!id) { setIabStatus("Elegí un celular primero.", true); return; }
    const on = field(currentDevicesData[id], "iabFinderEnabled", false);
    try {
        const ok = await runCommandOnDevice(id, on ? "DISABLE_IAB_FINDER" : "ENABLE_IAB_FINDER", null, iabToggleBtn);
        if (ok) setIabStatus(on ? "Detector apagado." : "Detector encendido, en simulación: no bloquea nada todavía.");
        else setIabStatus("No se pudo cambiar el estado del detector.", true);
    } catch (e) { setIabStatus("Error: " + e.message, true); }
});

iabSimBtn && iabSimBtn.addEventListener("click", async () => {
    const id = iabDeviceSelect && iabDeviceSelect.value;
    if (!id) { setIabStatus("Elegí un celular primero.", true); return; }
    const sim = field(currentDevicesData[id], "iabFinderSimulation", true);
    // La confirmación va solo en el sentido peligroso. Volver a simulación es
    // siempre seguro y no tiene por qué pedir permiso.
    if (sim && !confirm(
        "A partir de ahora el detector va a BLOQUEAR de verdad en este celular.\n\n" +
        "Antes de seguir, mirá la lista de abajo: eso es lo que se va a empezar a bloquear. " +
        "Si hay alguna app que el usuario necesita, va a dejar de funcionar y no va a haber " +
        "ningún mensaje que lo explique.\n\n¿Seguimos?"
    )) return;
    try {
        const ok = await runCommandOnDevice(id, sim ? "DISABLE_IAB_SIMULATION" : "ENABLE_IAB_SIMULATION", null, iabSimBtn);
        if (ok) setIabStatus(sim ? "El detector ahora bloquea en este celular." : "Vuelto a simulación: no bloquea.");
        else setIabStatus("No se pudo cambiar el modo de simulación.", true);
    } catch (e) { setIabStatus("Error: " + e.message, true); }
});

iabClearBtn && iabClearBtn.addEventListener("click", async () => {
    const id = iabDeviceSelect && iabDeviceSelect.value;
    if (!id) { setIabStatus("Elegí un celular primero.", true); return; }
    try {
        const ok = await runCommandOnDevice(id, "CLEAR_IAB_AUDIT", null, iabClearBtn);
        if (ok) setIabStatus("Lista vaciada.");
        else setIabStatus("No se pudo vaciar la lista.", true);
    } catch (e) { setIabStatus("Error: " + e.message, true); }
});

// ═════════════════════════════════════════════════════════════════════════════
// PEDIDOS DE APPS (10/9/2026, B.59) — ver app/mdm/AppRequestManager.kt
// ═════════════════════════════════════════════════════════════════════════════
//
// Los pedidos viven en `devices/<id>/appRequests/<paquete_con_guiones>`, o sea
// DENTRO del árbol de dispositivos que el panel ya escucha en tiempo real
// (`currentDevicesData`). Por eso acá no hay un `listener` nuevo: agregar uno sobre
// `devices` sería bajar dos veces el mismo árbol entero en cada cambio.
//
// El nombre del paquete se lee del campo `packageName` y NO de la clave: la clave
// cambia `.` por `_` y esa transformación no se puede revertir cuando el paquete ya
// tenía un `_` (`com.a_b` y `com.a.b` producen la misma clave). El campo guardado es
// la única fuente confiable — el mismo criterio que usa el celular al parsear.

/** Todos los pedidos de toda la flota, aplanados. */
function collectAppRequests() {
    const salida = [];
    Object.entries(currentDevicesData || {}).forEach(([deviceId, dev]) => {
        const pedidos = (dev && dev.appRequests) || {};
        Object.entries(pedidos).forEach(([clave, p]) => {
            if (!p) return;
            salida.push({
                deviceId,
                deviceName: (field(dev, "deviceName", "") || field(dev, "model", "") || deviceId),
                key: clave,
                packageName: p.packageName || clave.replace(/_/g, "."),
                label: p.label || p.packageName || clave,
                note: p.note || "",
                // 29/10/2026 (B.101): "play" = pedido de la Tienda Play (app «a pedido»). Se aprueba
                // distinto: como paquete extra de ESE equipo, no permitiéndola para toda la flota.
                store: p.store === "play" ? "play" : "",
                status: p.status || "pending",
                requestedAt: p.requestedAt || 0,
                resolvedAt: p.resolvedAt || 0
            });
        });
    });
    // Pendientes primero y, dentro de cada grupo, el más viejo arriba: lo que más
    // tiempo lleva esperando es lo primero que hay que contestar.
    return salida.sort((a, b) =>
        (a.status === "pending" ? 0 : 1) - (b.status === "pending" ? 0 : 1) ||
        a.requestedAt - b.requestedAt);
}

/** Cantidad de pendientes de toda la flota, para el número de la pestaña. */
function updateAppRequestsBadge() {
    if (!appRequestsBadge) return;
    const n = collectAppRequests().filter(p => p.status === "pending").length;
    appRequestsBadge.textContent = String(n);
    appRequestsBadge.classList.toggle("hidden", n === 0);
}

function setRequestsStatus(msg, isError) {
    if (!requestsStatusMsg) return;
    requestsStatusMsg.textContent = msg || "";
    requestsStatusMsg.style.color = isError ? "var(--alert-red)" : "var(--accent)";
    if (msg) setTimeout(() => { if (requestsStatusMsg.textContent === msg) requestsStatusMsg.textContent = ""; }, 8000);
}

function renderAppRequests() {
    updateAppRequestsBadge();
    if (!appRequestsList) return;
    const verResueltos = requestsShowResolved && requestsShowResolved.checked;
    const todos = collectAppRequests().filter(p => verResueltos || p.status === "pending");

    appRequestsList.innerHTML = "";
    if (todos.length === 0) {
        appRequestsList.innerHTML = '<p class="loading-text" style="grid-column:1/-1;">' +
            (verResueltos ? "Todavía no hay ningún pedido." : "No hay pedidos esperando respuesta.") + "</p>";
        return;
    }

    todos.forEach(p => {
        const card = document.createElement("div");
        card.className = "group-card";
        const cuando = p.requestedAt ? new Date(p.requestedAt).toLocaleString() : "—";
        const color = p.status === "approved" ? "#00E676" : p.status === "rejected" ? "var(--alert-red)" : "var(--accent)";
        const etiqueta = p.status === "approved" ? "Aprobada" : p.status === "rejected" ? "Rechazada" : "Esperando";
        card.innerHTML =
            '<div style="display:flex; justify-content:space-between; align-items:flex-start; gap:8px;">' +
              '<div style="min-width:0;">' +
                '<strong style="font-size:14px;"></strong>' +
                '<div style="font-size:11px; color:var(--text-gray); word-break:break-all;"></div>' +
              '</div>' +
              '<span style="font-size:11px; font-weight:bold; white-space:nowrap; color:' + color + ';">' + etiqueta + '</span>' +
            '</div>' +
            '<div style="font-size:12px; color:var(--text-gray); margin-top:8px;">Pedida por <strong class="js-dev"></strong></div>' +
            '<div style="font-size:11px; color:var(--text-gray);">' + cuando + '</div>' +
            '<div class="js-note" style="font-size:12px; margin-top:6px; font-style:italic;"></div>' +
            '<div class="js-acciones" style="display:flex; gap:8px; margin-top:12px;"></div>';
        // El texto va por textContent y no dentro del HTML de arriba: `label`, `note` y
        // el nombre del equipo los escribe el USUARIO DEL CELULAR, así que meterlos por
        // innerHTML sería dejar que el celular inyecte HTML en el panel del
        // administrador. El paquete ya viene validado desde el equipo, pero el panel no
        // puede confiar en eso: la validación vive en el otro lado de la red.
        card.querySelector("strong").textContent = p.label;
        if (p.store === "play") {
            const tag = document.createElement("span");
            tag.style.cssText = "margin-left:8px; font-size:10px; font-weight:bold; padding:2px 6px; border-radius:6px; background:rgba(241,196,15,0.16); color:var(--accent); white-space:nowrap;";
            tag.textContent = "🛍️ Tienda Play";
            card.querySelector("strong").appendChild(tag);
        }
        // ⚠️ 31/10/2026 (B.101): era `[1]`, que es el <div> que CONTIENE al <strong>: asignarle
        // textContent borraba el nombre de la app y dejaba solo el paquete. El del paquete es `[2]`.
        card.querySelectorAll("div")[2].textContent = p.packageName;
        card.querySelector(".js-dev").textContent = p.deviceName;
        card.querySelector(".js-note").textContent = p.note ? "«" + p.note + "»" : "";

        const acciones = card.querySelector(".js-acciones");
        if (p.status === "pending") {
            const ok = document.createElement("button");
            ok.className = "action-btn";
            ok.style.cssText = "background:#00E676; color:var(--navy-dark); font-weight:bold; border:none; padding:8px 14px; border-radius:8px; cursor:pointer; font-size:12px;";
            ok.textContent = "✔ Aprobar";
            ok.addEventListener("click", () => resolveAppRequest(p, true, ok));
            const no = document.createElement("button");
            no.className = "action-btn";
            no.style.cssText = "background:var(--alert-red); color:#fff; font-weight:bold; border:none; padding:8px 14px; border-radius:8px; cursor:pointer; font-size:12px;";
            no.textContent = "✖ Rechazar";
            no.addEventListener("click", () => resolveAppRequest(p, false, no));
            acciones.appendChild(ok);
            acciones.appendChild(no);
        }
        appRequestsList.appendChild(card);
    });
}

/**
 * Aprueba o rechaza un pedido.
 *
 * APROBAR suma la app a la tienda administrada (`globalSettings/allowedPackages`, decisión
 * de B.59), la permite en la política de ESE equipo y después la despierta ahí.
 *
 * ⚠️ EL ORDEN NO ES CASUAL. Primero se guarda la decisión (que abre los dominios en
 * el catálogo y suma el paquete a `allowedPackages`), después se sincroniza el
 * catálogo al equipo, y recién al final se lo despierta. Al revés, la app quedaría
 * des-suspendida unos segundos ANTES de que sus dominios resuelvan: abriría y no
 * tendría internet, que es exactamente el síntoma que `pullWhitelistConfig` comenta
 * haber tenido que ordenar por la misma razón.
 *
 * Si el celular está apagado, los comandos FCM fallan y se dice cuáles: el estado
 * queda igual guardado en la base y `SYNC_WHITELIST` se reintenta desde el botón de
 * la lista blanca. Lo que NO puede pasar es que falle en silencio (B.42).
 */
/**
 * APROBAR un pedido de la Tienda Play (29/10/2026, B.101): la app queda HABILITADA solo para ese
 * celular, como paquete extra suyo (`devices/<id>/playStoreExtras`). NO se toca `allowedPackages`:
 * eso la permitiría en TODA la flota, que es lo contrario de «solo a pedido». El extra copia lo que el dueño ya decidió en el catálogo
 * (acceso «sin web», dominios…): ver TiendaLogic.approveRequest, que tiene su banco de pruebas.
 *
 * El orden importa: primero el extra (lo que hace instalable la app), después el pedido marcado
 * como aprobado, y recién al final los comandos. Si algo falla antes de marcarlo, el pedido sigue
 * pendiente en vez de quedar "aprobado" sin efecto.
 * @returns {Promise<boolean>} false si no se pudo aprobar (el pedido queda como estaba).
 */
async function approvePlayStoreRequest(p) {
    const TL = window.TiendaLogic;
    if (!TL) { setRequestsStatus("Falta tienda_logic.js: no se puede aprobar un pedido de la Tienda Play.", true); return false; }
    const [globalSnap, extrasSnap] = await Promise.all([
        database.ref("globalSettings/playStore/apps").once("value"),
        database.ref("devices/" + p.deviceId + "/playStoreExtras").once("value")
    ]);
    const global = TL.rowsFromSaved(globalSnap.val());
    const g = global.find(r => r.pkg === p.packageName);
    if (g && g.status === "blocked" && !confirm("«" + p.label + "» está BLOQUEADA en el catálogo de la Tienda Play. Aprobarla la habilita solo para " + p.deviceName + ". ¿Seguir?")) return false;
    const filas = TL.approveRequest(TL.rowsFromSaved(extrasSnap.val(), { extra: true }), global, p.packageName, p.label);
    const pay = TL.buildPayload(filas, { extra: true });
    if (!pay.apps[TL.pkgKey(p.packageName)]) {
        setRequestsStatus("No se pudo aprobar: " + (pay.problems[0] || "paquete inválido") + " (el pedido queda como estaba).", true);
        return false;
    }
    await database.ref("devices/" + p.deviceId + "/playStoreExtras").set(pay.apps);
    return true;
}

async function resolveAppRequest(p, aprobar, btn) {
    if (btn) btn.disabled = true;
    try {
        if (aprobar && p.store === "play") {
            if (!(await approvePlayStoreRequest(p))) return;
        }
        const ref = database.ref("devices/" + p.deviceId + "/appRequests/" + p.key);
        await ref.update({
            status: aprobar ? "approved" : "rejected",
            resolvedAt: Date.now(),
            // Se reinicia el aviso: el equipo tiene que contarle al usuario ESTA
            // respuesta aunque ya le hubiera avisado de una anterior sobre la misma app.
            notified: false
        });

        if (aprobar && p.store === "play") {
            // Pedido de la Tienda Play: el extra ya está guardado (arriba). Falta que el celular lo lea
            // y avisarle al usuario. No hay nada que des-suspender: la app todavía no se instaló.
            const fallidos = [];
            try { if (!(await runCommandOnDevice(p.deviceId, "SYNC_PLAY_STORE"))) fallidos.push("SYNC_PLAY_STORE"); } catch (e) { fallidos.push("SYNC_PLAY_STORE"); }
            try { if (!(await runCommandOnDevice(p.deviceId, "SYNC_APP_REQUESTS"))) fallidos.push("SYNC_APP_REQUESTS"); } catch (e) { fallidos.push("SYNC_APP_REQUESTS"); }
            if (fallidos.length) {
                setRequestsStatus("Aprobada y guardada, pero el celular no contestó a: " +
                    fallidos.join(", ") + ". Se aplica cuando vuelva a estar en línea.", true);
            } else {
                setRequestsStatus("«" + p.label + "» aprobada para " + p.deviceName + " (solo para ese celular).");
            }
        } else if (aprobar) {
            await syncStoreAllowedPackage(p.packageName, true);
            await database.ref("devices/" + p.deviceId + "/appPolicy/" + pkgKey(p.packageName)).set("allow");
            // 2) Que el catálogo llegue a ESE equipo.
            const fallidos = [];
            try { if (!(await runCommandOnDevice(p.deviceId, "SYNC_WHITELIST"))) fallidos.push("SYNC_WHITELIST"); } catch (e) { fallidos.push("SYNC_WHITELIST"); }
            // 3) Despertarla si estaba suspendida u oculta. Si no está instalada, el
            //    equipo responde que no la encontró y no pasa nada: es lo esperable
            //    cuando el pedido es justamente para instalarla por primera vez.
            try { if (!(await runCommandOnDevice(p.deviceId, "UNSUSPEND_APP", p.packageName))) fallidos.push("UNSUSPEND_APP"); } catch (e) { fallidos.push("UNSUSPEND_APP"); }
            try { if (!(await runCommandOnDevice(p.deviceId, "UNHIDE_APP", p.packageName))) fallidos.push("UNHIDE_APP"); } catch (e) { fallidos.push("UNHIDE_APP"); }
            // 4) Avisarle al usuario del celular.
            try { if (!(await runCommandOnDevice(p.deviceId, "SYNC_APP_REQUESTS"))) fallidos.push("SYNC_APP_REQUESTS"); } catch (e) { fallidos.push("SYNC_APP_REQUESTS"); }

            if (fallidos.length) {
                setRequestsStatus("Aprobada y guardada, pero el celular no contestó a: " +
                    fallidos.join(", ") + ". Se aplica cuando vuelva a estar en línea.", true);
            } else {
                setRequestsStatus("«" + p.label + "» aprobada para " + p.deviceName + ".");
            }
        } else {
            try {
                const ok = await runCommandOnDevice(p.deviceId, "SYNC_APP_REQUESTS");
                if (ok) setRequestsStatus("Pedido rechazado. Se le avisó al celular.");
                else setRequestsStatus("Pedido rechazado y guardado, pero el celular no contestó: se le va a avisar cuando vuelva a estar en línea.", true);
            } catch (e) {
                setRequestsStatus("Pedido rechazado y guardado, pero el celular no contestó: se le va a avisar cuando vuelva a estar en línea.", true);
            }
        }
    } catch (err) {
        setRequestsStatus("Error: " + err.message, true);
    } finally {
        if (btn) btn.disabled = false;
        renderAppRequests();
    }
}

requestsShowResolved && requestsShowResolved.addEventListener("change", renderAppRequests);

function escapeHtml(s) {
    return String(s == null ? "" : s)
        .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
        .replace(/"/g, "&quot;").replace(/'/g, "&#39;");
}
