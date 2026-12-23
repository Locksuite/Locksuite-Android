/* ═══════════════════════════════════════════════════════════════════════════
 * tienda_aurora.js — Panel web de Tienda Aurora (B.132).
 *
 * Complementa a tienda.js sin alterar su flujo ni sus selectores:
 *   - Configura la cuenta Google dedicada (OAuth/AAS) o Dispenser del backend.
 *   - Muestra el estado de caché GCS/RTDB de cada app de Tienda Play.
 *   - Permite sincronizar manualmente una app o todo el catálogo en lotes.
 *   - Cuando se guarda `globalSettings/playStore` en tienda.js, dispara
 *     automáticamente la sincronización de las apps nuevas o pendientes.
 * ═══════════════════════════════════════════════════════════════════════════ */
(function () {
  "use strict";

  const $ = (id) => document.getElementById(id);
  const esc = (window.LS && LS.esc) || ((s) => String(s == null ? "" : s));

  const state = {
    auth: { configured: false },
    meta: {},
    packages: {},     // auroraStore/packages
    playApps: {},     // globalSettings/playStore/apps
    pool: { accounts: [], usingLegacyFallback: false, activeCount: 0, totalCount: 0 },
    poolLoaded: false,
    busy: false,
    loadedStatus: false,
  };

  function pkgKey(pkg) {
    return String(pkg || "").replace(/\./g, "_");
  }

  function formatBytes(bytes) {
    const n = Number(bytes || 0);
    if (!n) return "—";
    if (n < 1024 * 1024) return Math.round(n / 1024) + " KB";
    return (n / (1024 * 1024)).toFixed(1) + " MB";
  }

  function updateModeFields() {
    const modeEl = $("au-mode");
    if (!modeEl) return;
    const mode = modeEl.value;
    if ($("au-field-email")) $("au-field-email").style.display = mode === "dispenser" ? "none" : "";
    if ($("au-field-oauth")) $("au-field-oauth").style.display = mode === "oauth" ? "" : "none";
    if ($("au-field-aas")) $("au-field-aas").style.display = mode === "aas" ? "" : "none";
    if ($("au-field-dispenser")) $("au-field-dispenser").style.display = mode === "dispenser" ? "" : "none";
    if ($("au-oauth-help")) $("au-oauth-help").style.display = mode === "oauth" ? "" : "none";
  }

  function renderAuth() {
    const chip = $("au-auth-chip");
    const metaEl = $("au-meta");
    if (!chip) return;
    if (!state.loadedStatus) {
      chip.className = "ls-chip warn";
      chip.textContent = "verificando…";
    } else if (state.auth && state.auth.configured) {
      chip.className = "ls-chip ok";
      chip.textContent = state.auth.mode === "dispenser"
        ? "Conectada (Dispenser)"
        : "Conectada (" + (state.auth.emailMasked || "AAS") + ")";
      const cfgDetails = $("au-config-details");
      if (cfgDetails && !cfgDetails.dataset.userToggled) cfgDetails.open = false;
    } else {
      chip.className = "ls-chip warn";
      chip.textContent = "Sin configurar";
    }

    if (metaEl) {
      const parts = [];
      if (state.meta && state.meta.lastAutoSyncAt && LS.fecha) {
        const sum = state.meta.lastAutoSummary || {};
        const srcSum = sum.sourcesUsed && typeof sum.sourcesUsed === "object"
          ? Object.entries(sum.sourcesUsed).map(([k, v]) => `${k}:${v}`).join(", ")
          : "";
        parts.push(
          "Última auto-sincronización: " + LS.fecha(state.meta.lastAutoSyncAt) +
          (sum.total != null ? ` (${sum.synced || 0} actualizadas, ${sum.upToDate || 0} al día, ${sum.failed || 0} errores` +
            (srcSum ? `; fuentes: ${srcSum}` : "") + ")" : "")
        );
      }
      if (state.meta && state.meta.lastAutoError) {
        parts.push("Último aviso automático: " + state.meta.lastAutoError);
      }
      metaEl.textContent = parts.join(" · ");
    }

    if ($("au-sync-all")) $("au-sync-all").disabled = state.busy;
    if ($("au-sync-force")) $("au-sync-force").disabled = state.busy;
  }

  function renderList() {
    const container = $("au-list");
    if (!container) return;
    const appsMap = state.playApps || {};
    const catalogRows = Object.entries(appsMap)
      .filter(([, e]) => e && typeof e === "object" && String(e.status || "enabled").toLowerCase() !== "blocked")
      .map(([k, e]) => ({
        key: k,
        pkg: (typeof e.packageName === "string" && e.packageName) || k.replace(/_/g, "."),
        label: e.label || k,
        tier: e.tier || 1,
        status: String(e.status || "enabled").toLowerCase(),
        cached: (state.packages && state.packages[k]) || null,
        fleetOnly: false,
      }))
      .sort((a, b) => String(a.label).localeCompare(String(b.label)));

    const catalogKeys = new Set(catalogRows.map((r) => r.key));
    const fleetRows = Object.entries(state.packages || {})
      .filter(([k, c]) => c && typeof c === "object" && !catalogKeys.has(k))
      .map(([k, c]) => ({
        key: k,
        pkg: c.packageName || k.replace(/_/g, "."),
        label: c.title || c.packageName || k,
        tier: 0,
        status: "fleet",
        cached: c,
        fleetOnly: true,
      }))
      .sort((a, b) => String(a.label).localeCompare(String(b.label)));

    const rows = catalogRows.concat(fleetRows);

    if (!rows.length) {
      container.innerHTML = '<p class="ls-hint">No hay apps activas ni cacheadas todavía.</p>';
      return;
    }

    const sourceLabel = (s) => ({
      apkpure: "APKPure",
      fdroid: "F-Droid",
      izzyondroid: "IzzyOnDroid",
      aptoide: "Aptoide",
      aurora: "Aurora / Play",
      custom: "APK propio",
    }[String(s || "").toLowerCase()] || s || "Servidor");

    let html = '<div style="display:flex; flex-direction:column; gap:8px;">';
    for (const r of rows) {
      const c = r.cached;
      let statusChip = '<span class="ls-chip warn">Pendiente en servidor</span>';
      let detailText = "Todavía no descargada al almacenamiento de LockSuite.";

      if (c && c.status === "ready" && c.variants && Object.keys(c.variants).length > 0) {
        const vEntries = Object.entries(c.variants);
        const vKeys = vEntries.map(([k]) => k);
        const firstV = c.variants[vKeys[0]];
        const has64 = vEntries.some(([k, v]) => k.startsWith("arm64_v8a") || k.startsWith("universal") || (Array.isArray(v && v.abis) && v.abis.includes("arm64-v8a")));
        const has32 = vEntries.some(([k, v]) => k.startsWith("armeabi_v7a") || k.startsWith("universal") || (Array.isArray(v && v.abis) && v.abis.includes("armeabi-v7a")));
        const abiLabel = vKeys.includes("universal") && vKeys.length === 1
          ? "Universal"
          : (has64 && has32 ? "64-bit + 32-bit" : has64 ? "64-bit" : has32 ? "32-bit" : vKeys.join(" + "));
        const minSdks = vEntries.map(([, v]) => Number((v && v.minSdk) || 0)).filter((n) => n > 0);
        const minApi = minSdks.length ? Math.min(...minSdks) : 0;
        const apiBadge = minApi > 0 ? ` · API ${minApi}+` : "";
        const srcList = Array.from(new Set(
          Object.values(c.variants).map((v) => v && v.source).filter(Boolean).concat(c.primarySource ? [c.primarySource] : [])
        ));
        const srcText = srcList.length ? srcList.map(sourceLabel).join(" + ") : "Servidor";
        const totalSize = Object.values(c.variants).map((v) => v.sizeBytes || 0);
        const maxSize = totalSize.length ? Math.max(...totalSize) : 0;
        statusChip = `<span class="ls-chip ok">Lista v${esc(c.versionName || c.versionCode)} · ${esc(abiLabel)}${esc(apiBadge)}</span> <span class="ls-chip">${esc(srcText)}</span>`;
        const sdkTiers = vEntries.length > 1
          ? " · variantes: " + vEntries.map(([k, v]) => k + (v && v.minSdk ? `(API${v.minSdk}+ v${v.versionCode})` : "")).join(", ")
          : "";
        detailText = `VersionCode ${esc(c.versionCode)} · ${esc(formatBytes(maxSize))}` +
          (firstV && firstV.splitCount ? ` · ${firstV.splitCount + 1} APKs (.apks)` : " · APK único") +
          (sdkTiers ? esc(sdkTiers) : "") +
          (c.updatedAt && LS.fecha ? ` · ${esc(LS.fecha(c.updatedAt))}` : "") +
          (c.lastSyncError ? ` · ⚠ último reintento: ${esc(c.lastSyncError)}` : "");
      } else if (c && c.status === "play_fallback") {
        statusChip = `<span class="ls-chip warn">Solo Google Play (v${esc(c.versionName || c.versionCode)})</span>`;
        detailText = esc(c.error || "Requiere Google Play en el dispositivo.");
      } else if (c && c.status === "error") {
        statusChip = '<span class="ls-chip bad">Error al descargar</span>';
        detailText = esc(c.error || "Error desconocido");
      }

      html +=
        `<div style="display:flex; align-items:center; gap:10px; flex-wrap:wrap; background:var(--navy-dark); border:1px solid var(--navy-border); border-radius:10px; padding:10px 12px;">` +
        `<div style="min-width:190px; flex:1;">` +
        `<div><b>${esc(r.label)}</b> <code style="font-size:11.5px; color:var(--text-muted)">${esc(r.pkg)}</code> ` +
        (r.status === "request" ? '<span class="ls-chip warn">A pedido</span>' : r.fleetOnly ? '<span class="ls-chip">Flota / Sistema</span>' : "") +
        `</div>` +
        `<div class="ls-hint" style="margin:2px 0 0 0">${detailText}</div>` +
        `</div>` +
        `${statusChip}` +
        `<button type="button" class="ls-btn ls-btn-sm" data-au-sync="${esc(r.pkg)}" ${state.busy ? "disabled" : ""}>↻ Sincronizar</button>` +
        `</div>`;
    }
    html += "</div>";
    container.innerHTML = html;
  }

  function setProgress(msg) {
    const el = $("au-progress");
    if (!el) return;
    if (!msg) {
      el.style.display = "none";
      el.textContent = "";
    } else {
      el.style.display = "";
      el.textContent = msg;
    }
  }

  async function refreshStatus(silent) {
    if (!LS.auroraGetStatus) return;
    try {
      const res = await LS.auroraGetStatus();
      state.auth = (res && res.auth) || { configured: false };
      state.packages = (res && res.packages) || state.packages || {};
      state.meta = (res && res.meta) || {};
      state.loadedStatus = true;
      renderAuth();
      renderList();
    } catch (e) {
      state.loadedStatus = true;
      renderAuth();
      if (!silent) LS.toast("Tienda Aurora: " + e.message, "warn");
    }
  }

  async function runBatchSync({ packages = null, force = false, quietIfUnconfigured = false } = {}) {
    if (state.busy) return;
    state.busy = true;
    renderAuth();
    renderList();
    let offset = 0;
    let totalSynced = 0;
    let totalUpToDate = 0;
    let totalFailed = 0;
    const errors = [];

    try {
      while (true) {
        setProgress("Sincronizando apps de Tienda Aurora desde Google Play (lote desde #" + (offset + 1) + ")…");
        const res = await LS.auroraSyncCatalog({
          packages: packages || undefined,
          force: !!force,
          limit: 1,
          offset,
        });
        totalSynced += res.synced || 0;
        totalUpToDate += res.upToDate || 0;
        totalFailed += res.failed || 0;
        for (const r of (res.results || [])) {
          if (r && !r.ok && r.error) errors.push(`${r.packageName}: ${r.error}`);
        }
        if (!res.remaining || res.processed === 0) break;
        offset = res.nextOffset || (offset + res.processed);
      }

      const summary = `Tienda Aurora sincronizada: ${totalSynced} descargada(s), ${totalUpToDate} ya al día` +
        (totalFailed ? `, ${totalFailed} con error` : "") + ".";
      LS.toast(summary + (errors.length ? " " + errors.slice(0, 2).join(" | ") : ""), totalFailed ? "warn" : "ok");
      await refreshStatus(true);
    } catch (e) {
      if (!(quietIfUnconfigured && /Configurá primero|no está configurada/i.test(e.message))) {
        LS.toast("No se pudo sincronizar Tienda Aurora: " + e.message, "error");
      }
    } finally {
      state.busy = false;
      setProgress("");
      renderAuth();
      renderList();
    }
  }

  function renderPool() {
    const chip = $("pool-chip");
    const listEl = $("pool-list");
    const noteEl = $("pool-legacy-note");
    if (!chip || !listEl) return;

    if (!state.poolLoaded) {
      chip.className = "ls-chip warn";
      chip.textContent = "verificando…";
      return;
    }

    const accounts = (state.pool && state.pool.accounts) || [];
    const active = state.pool.activeCount || 0;
    const total = state.pool.totalCount || accounts.length;
    chip.className = active > 0 ? "ls-chip ok" : "ls-chip bad";
    chip.textContent = active > 0
      ? `${active}/${total} activa${active === 1 ? "" : "s"}`
      : (total > 0 ? "En descanso / pausadas" : "Sin cuentas");

    if (noteEl) {
      if (state.pool.usingLegacyFallback) {
        noteEl.style.display = "";
        noteEl.textContent = "Actualmente se está usando la cuenta única legada de Tienda Aurora. Para mayor estabilidad con 40+ equipos, agregá 2–5 cuentas secundarias dedicadas al pool.";
      } else {
        noteEl.style.display = "none";
      }
    }

    if (!accounts.length) {
      listEl.innerHTML = '<p class="ls-hint">No hay cuentas configuradas en el pool todavía.</p>';
      return;
    }

    let html = '<div style="display:flex; flex-direction:column; gap:8px;">';
    for (const a of accounts) {
      let badge = '<span class="ls-chip ok">Activa</span>';
      if (!a.enabled) badge = '<span class="ls-chip">Pausada</span>';
      else if (a.cooldownActive) badge = '<span class="ls-chip warn">Cooldown</span>';
      else if (a.needsAttention) badge = '<span class="ls-chip bad">Requiere atención</span>';

      const metaParts = [];
      metaParts.push(`Slot: ${esc(a.slotId)}`);
      metaParts.push(`Usos: ${esc(a.useCount || 0)}`);
      if (a.lastUsedAt && LS.fecha) metaParts.push(`Último uso: ${esc(LS.fecha(a.lastUsedAt))}`);
      if (a.cooldownActive && a.cooldownUntil && LS.fecha) metaParts.push(`Reanuda: ${esc(LS.fecha(a.cooldownUntil))}`);
      if (a.lastError) metaParts.push(`Último error: ${esc(a.lastError)}`);

      html +=
        `<div style="display:flex; align-items:center; gap:10px; flex-wrap:wrap; background:var(--navy-dark); border:1px solid var(--navy-border); border-radius:10px; padding:10px 12px;">` +
        `<div style="min-width:200px; flex:1;">` +
        `<div><b>${esc(a.email || a.slotId)}</b> ${a.isLegacy ? '<span class="ls-chip">Legada</span>' : ""}</div>` +
        `<div class="ls-hint" style="margin:2px 0 0 0">${metaParts.join(" · ")}</div>` +
        `</div>` +
        badge +
        `<button type="button" class="ls-btn ls-btn-sm" data-pool-test="${esc(a.slotId)}">Probar</button>` +
        `<button type="button" class="ls-btn ls-btn-sm" data-pool-toggle="${esc(a.slotId)}" data-next-enabled="${a.enabled ? "0" : "1"}">${a.enabled ? "Pausar" : "Activar"}</button>` +
        (a.isLegacy ? "" : `<button type="button" class="ls-btn ls-btn-sm ls-btn-danger" data-pool-del="${esc(a.slotId)}">Quitar</button>`) +
        `</div>`;
    }
    html += "</div>";
    listEl.innerHTML = html;
  }

  async function refreshPool(silent) {
    if (!LS.auroraPoolStatus) return;
    try {
      const res = await LS.auroraPoolStatus();
      state.pool = {
        accounts: res.accounts || [],
        usingLegacyFallback: !!res.usingLegacyFallback,
        activeCount: res.activeCount || 0,
        totalCount: res.totalCount || 0,
      };
      state.poolLoaded = true;
      renderPool();
    } catch (e) {
      state.poolLoaded = true;
      renderPool();
      if (!silent) LS.toast("Pool Play: " + e.message, "warn");
    }
  }

  function updatePoolModeFields() {
    const mode = ($("pool-mode") && $("pool-mode").value) || "oauth";
    if ($("pool-field-oauth")) $("pool-field-oauth").style.display = mode === "oauth" ? "" : "none";
    if ($("pool-field-aas")) $("pool-field-aas").style.display = mode === "aas" ? "" : "none";
  }

  function wireUi() {
    if ($("secPlayPool")) {
      updatePoolModeFields();
      if ($("pool-mode")) $("pool-mode").addEventListener("change", updatePoolModeFields);
      if ($("pool-refresh")) $("pool-refresh").addEventListener("click", () => refreshPool(false));
      if ($("pool-add-btn")) {
        $("pool-add-btn").addEventListener("click", async function () {
          const mode = ($("pool-mode") && $("pool-mode").value) || "oauth";
          const email = ($("pool-email").value || "").trim();
          const payload = { email };
          if (mode === "oauth") payload.oauthToken = ($("pool-oauth").value || "").trim();
          else payload.aasToken = ($("pool-aas").value || "").trim();
          this.disabled = true;
          const msgEl = $("pool-add-msg");
          if (msgEl) msgEl.textContent = "Agregando cuenta…";
          try {
            const res = await LS.auroraPoolAddAccount(payload);
            state.pool = {
              accounts: res.accounts || [],
              usingLegacyFallback: !!res.usingLegacyFallback,
              activeCount: res.activeCount || 0,
              totalCount: res.totalCount || 0,
            };
            state.poolLoaded = true;
            if ($("pool-oauth")) $("pool-oauth").value = "";
            if ($("pool-aas")) $("pool-aas").value = "";
            if ($("pool-email")) $("pool-email").value = "";
            if (msgEl) msgEl.textContent = "Cuenta agregada.";
            renderPool();
            LS.toast("Cuenta agregada al pool de Google Play.", "ok");
          } catch (e) {
            if (msgEl) msgEl.textContent = "";
            LS.toast("No se pudo agregar: " + e.message, "error");
          } finally {
            this.disabled = false;
          }
        });
      }
      if ($("pool-list")) {
        $("pool-list").addEventListener("click", async (ev) => {
          const testBtn = ev.target.closest("[data-pool-test]");
          if (testBtn) {
            const slotId = testBtn.getAttribute("data-pool-test");
            testBtn.disabled = true;
            try {
              const res = await LS.auroraPoolTestAccount(slotId);
              state.pool = {
                accounts: res.accounts || [],
                usingLegacyFallback: !!res.usingLegacyFallback,
                activeCount: res.activeCount || 0,
                totalCount: res.totalCount || 0,
              };
              renderPool();
              const tr = res.testResult || {};
              LS.toast(tr.ok ? `Cuenta ${slotId} OK (${(tr.sample && tr.sample.title) || "Play"}).` : `Cuenta ${slotId} falló: ${tr.error || "error"}`, tr.ok ? "ok" : "error");
            } catch (e) {
              LS.toast("Error al probar cuenta: " + e.message, "error");
            } finally {
              testBtn.disabled = false;
            }
            return;
          }
          const togBtn = ev.target.closest("[data-pool-toggle]");
          if (togBtn) {
            const slotId = togBtn.getAttribute("data-pool-toggle");
            const nextEnabled = togBtn.getAttribute("data-next-enabled") === "1";
            togBtn.disabled = true;
            try {
              const res = await LS.auroraPoolToggleAccount(slotId, nextEnabled);
              state.pool = {
                accounts: res.accounts || [],
                usingLegacyFallback: !!res.usingLegacyFallback,
                activeCount: res.activeCount || 0,
                totalCount: res.totalCount || 0,
              };
              renderPool();
              LS.toast(`Cuenta ${slotId} ${nextEnabled ? "activada" : "pausada"}.`, "ok");
            } catch (e) {
              LS.toast("Error: " + e.message, "error");
            } finally {
              togBtn.disabled = false;
            }
            return;
          }
          const delBtn = ev.target.closest("[data-pool-del]");
          if (delBtn) {
            const slotId = delBtn.getAttribute("data-pool-del");
            if (!confirm(`¿Quitar la cuenta ${slotId} del pool?`)) return;
            delBtn.disabled = true;
            try {
              const res = await LS.auroraPoolRemoveAccount(slotId);
              state.pool = {
                accounts: res.accounts || [],
                usingLegacyFallback: !!res.usingLegacyFallback,
                activeCount: res.activeCount || 0,
                totalCount: res.totalCount || 0,
              };
              renderPool();
              LS.toast(`Cuenta ${slotId} quitada del pool.`, "ok");
            } catch (e) {
              LS.toast("Error: " + e.message, "error");
            } finally {
              delBtn.disabled = false;
            }
          }
        });
      }
    }
    if (!$("secAurora")) return;
    updateModeFields();

    const cfgDetails = $("au-config-details");
    if (cfgDetails) {
      cfgDetails.addEventListener("toggle", () => { cfgDetails.dataset.userToggled = "1"; });
    }
    if ($("au-mode")) $("au-mode").addEventListener("change", updateModeFields);
    if ($("au-refresh")) $("au-refresh").addEventListener("click", () => refreshStatus(false));
    if ($("au-sync-all")) $("au-sync-all").addEventListener("click", () => runBatchSync({ force: false }));
    if ($("au-sync-force")) {
      $("au-sync-force").addEventListener("click", () => {
        if (!confirm("¿Volver a descargar desde Google Play todas las apps del catálogo aunque ya coincida la versión?")) return;
        runBatchSync({ force: true });
      });
    }

    if ($("au-save-config")) {
      $("au-save-config").addEventListener("click", async function () {
        const mode = $("au-mode").value;
        const payload = { mode };
        if (mode === "oauth") {
          payload.email = ($("au-email").value || "").trim();
          payload.oauthToken = ($("au-oauth").value || "").trim();
        } else if (mode === "aas") {
          payload.email = ($("au-email").value || "").trim();
          payload.aasToken = ($("au-aas").value || "").trim();
        } else {
          payload.dispenserUrl = ($("au-dispenser").value || "").trim();
        }
        this.disabled = true;
        setProgress("Autenticando con Google Play y guardando credenciales en servidor…");
        try {
          const res = await LS.auroraSaveConfig(payload);
          state.auth = res.auth || { configured: true };
          state.loadedStatus = true;
          if ($("au-oauth")) $("au-oauth").value = "";
          if ($("au-aas")) $("au-aas").value = "";
          renderAuth();
          LS.toast("Conexión con Google Play guardada y verificada en el servidor.", "ok");
        } catch (e) {
          LS.toast("No se pudo conectar: " + e.message, "error");
        } finally {
          this.disabled = false;
          setProgress("");
        }
      });
    }

    if ($("au-test-config")) {
      $("au-test-config").addEventListener("click", async function () {
        this.disabled = true;
        setProgress("Probando inicio de sesión en Google Play…");
        try {
          const res = await LS.auroraTestAuth();
          const s = res.sample || {};
          LS.toast("Conexión OK (" + (s.packageName || "com.whatsapp") + " v" + (s.versionName || s.versionCode || "?") + ").", "ok");
        } catch (e) {
          LS.toast("Fallo de conexión: " + e.message, "error");
        } finally {
          this.disabled = false;
          setProgress("");
        }
      });
    }

    if ($("au-clear-config")) {
      $("au-clear-config").addEventListener("click", async function () {
        if (!confirm("¿Borrar las credenciales de Google Play guardadas en el servidor?")) return;
        this.disabled = true;
        try {
          await LS.auroraClearConfig();
          state.auth = { configured: false };
          state.loadedStatus = true;
          renderAuth();
          LS.toast("Configuración borrada.", "ok");
        } catch (e) {
          LS.toast("Error al borrar: " + e.message, "error");
        } finally {
          this.disabled = false;
        }
      });
    }

    if ($("au-list")) {
      $("au-list").addEventListener("click", async (ev) => {
        const btn = ev.target.closest("[data-au-sync]");
        if (!btn || state.busy) return;
        const pkg = btn.getAttribute("data-au-sync");
        if (!pkg) return;
        state.busy = true;
        renderAuth();
        renderList();
        setProgress("Descargando " + pkg + " desde Google Play al servidor…");
        try {
          const res = await LS.auroraSyncPackage(pkg, true);
          if (res.packageData) state.packages[pkgKey(pkg)] = res.packageData;
          if (res.result && res.result.ok) {
            LS.toast(pkg + " lista en Tienda Aurora (v" + (res.result.versionName || res.result.versionCode) + ").", "ok");
          } else {
            LS.toast("No se pudo sincronizar " + pkg + ": " + ((res.result && res.result.error) || "error"), "error");
          }
        } catch (e) {
          LS.toast("Error sincronizando " + pkg + ": " + e.message, "error");
        } finally {
          state.busy = false;
          setProgress("");
          renderAuth();
          renderList();
        }
      });
    }
  }

  window.TiendaAurora = {
    onPlayStoreSaved(savedAppsMap) {
      state.playApps = savedAppsMap || {};
      renderList();
      const missing = Object.entries(state.playApps)
        .filter(([k, e]) => {
          if (!e || typeof e !== "object") return false;
          if (String(e.status || "enabled").toLowerCase() === "blocked") return false;
          const cached = state.packages && state.packages[k];
          return !cached || cached.status !== "ready" || !cached.variants;
        })
        .map(([k, e]) => (typeof e.packageName === "string" && e.packageName) || k.replace(/_/g, "."));

      if (missing.length > 0) {
        runBatchSync({ packages: missing, force: false, quietIfUnconfigured: true });
      }
    },
  };

  if (window.LS && LS.requireAuth) {
    LS.requireAuth(() => {
      wireUi();
      LS.db.ref("globalSettings/playStore/apps").on("value", (snap) => {
        state.playApps = snap.val() || {};
        renderList();
      });
      LS.db.ref("auroraStore/packages").on("value", (snap) => {
        state.packages = snap.val() || {};
        renderList();
      });
      LS.db.ref("auroraStore/meta").on("value", (snap) => {
        state.meta = snap.val() || {};
        renderAuth();
      });
      refreshStatus(true);
      refreshPool(true);
    });
  }
})();
