(function () {
  "use strict";

  const API_URL = "/api/usageMetrics";
  let lastReport = null;
  let isLoading = false;
  let activeFilter = "all"; // all | firebase | other | attention
  let activeSpendTab = "rtdb"; // rtdb | functions | gcs_hosting | cloudflare

  function escHtml(s) {
    return String(s ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function formatBytes(bytes, forceDecGb) {
    const n = Number(bytes || 0);
    if (!Number.isFinite(n) || n <= 0) return "0 B";
    const base = forceDecGb ? 1000 : 1024;
    if (n < base) return `${Math.round(n)} B`;
    if (n < base * base) return `${(n / base).toFixed(1)} KB`;
    if (n < base ** 3) return `${(n / (base * base)).toFixed(1)} MB`;
    return `${(n / base ** 3).toFixed(2)} GB`;
  }

  function formatValue(value, unit, quotaId) {
    const n = Number(value || 0);
    if (unit === "bytes") {
      return formatBytes(n, quotaId === "r2_storage");
    }
    if (unit === "vcpu_s") {
      return `${Math.round(n).toLocaleString("es-AR")} vCPU-s`;
    }
    if (unit === "gib_s") {
      return `${Math.round(n).toLocaleString("es-AR")} GiB-s`;
    }
    if (unit === "ms") {
      return `${Number(n).toFixed(2)} ms`;
    }
    return Math.round(n).toLocaleString("es-AR");
  }

  function formatRelativeTime(ms) {
    if (!ms) return "recién";
    const diffSec = Math.max(0, Math.floor((Date.now() - Number(ms)) / 1000));
    if (diffSec < 60) return `hace ${diffSec} s`;
    const mins = Math.floor(diffSec / 60);
    if (mins < 60) return `hace ${mins} min`;
    const hrs = Math.floor(mins / 60);
    if (hrs < 24) return `hace ${hrs} h`;
    return new Date(Number(ms)).toLocaleString("es-AR");
  }

  function statusMeta(status) {
    if (status === "over") return { label: "Excede tope gratis", cls: "is-over", icon: "🔴" };
    if (status === "warn") return { label: "Cerca / Ritmo alto", cls: "is-warn", icon: "🟡" };
    return { label: "Dentro del límite", cls: "is-ok", icon: "🟢" };
  }

  async function callUsageApi(payload) {
    const user = window.firebase && firebase.auth && firebase.auth().currentUser;
    if (!user) throw new Error("Sesión no iniciada en Firebase.");
    const token = await user.getIdToken();
    const res = await fetch(API_URL, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify(payload || {}),
    });
    const text = await res.text();
    let json = {};
    try {
      json = text ? JSON.parse(text) : {};
    } catch (_) {
      json = { error: text || res.statusText };
    }
    if (!res.ok || json.success === false) {
      throw new Error(json.error || `HTTP ${res.status}`);
    }
    return json;
  }

  /**
   * Genera un gráfico de barras diario SVG limpio y auto-contenido (sin librerías externas).
   */
  function renderDailyBarChart(series, opts) {
    const points = Array.isArray(series) ? series.slice(-14) : [];
    const title = opts.title || "";
    const subtitle = opts.subtitle || "";
    const unitFn = opts.unitFn || ((v) => String(v));
    const guideValue = Number(opts.guideValue || 0);
    const guideLabel = opts.guideLabel || "";
    const barColor = opts.color || "var(--md-sys-color-primary)";

    if (points.length === 0) {
      return `
        <div class="usage-chart-card">
          <div class="usage-chart-head">
            <div>
              <h4>${escHtml(title)}</h4>
              ${subtitle ? `<p>${escHtml(subtitle)}</p>` : ""}
            </div>
          </div>
          <div class="usage-empty-note">Sin datos diarios suficientes en este período.</div>
        </div>`;
    }

    const w = 420;
    const h = 155;
    const padL = 8;
    const padR = 8;
    const padT = 18;
    const padB = 24;
    const innerW = w - padL - padR;
    const innerH = h - padT - padB;

    const maxSeries = points.reduce((m, p) => Math.max(m, Number(p.value || 0)), 0);
    const maxY = Math.max(maxSeries, guideValue > 0 ? guideValue * 1.15 : 0, 1);
    const totalSum = points.reduce((acc, p) => acc + Number(p.value || 0), 0);

    const step = innerW / points.length;
    const barW = Math.max(8, Math.min(26, step * 0.66));

    const barsSvg = points
      .map((pt, idx) => {
        const val = Number(pt.value || 0);
        const bh = Math.max(val > 0 ? 3 : 0, (val / maxY) * innerH);
        const x = padL + idx * step + (step - barW) / 2;
        const y = padT + innerH - bh;
        const dayStr = String(pt.date || "").slice(8, 10) || String(idx + 1);
        const overGuide = guideValue > 0 && val > guideValue;
        const fill = overGuide ? "var(--md-sys-color-warning)" : barColor;
        const tooltip = `${pt.date}: ${unitFn(val)}`;
        return `
          <g>
            <title>${escHtml(tooltip)}</title>
            <rect x="${x.toFixed(1)}" y="${y.toFixed(1)}" width="${barW.toFixed(1)}" height="${bh.toFixed(1)}" rx="3" fill="${fill}" opacity="0.92"></rect>
            <text x="${(x + barW / 2).toFixed(1)}" y="${h - 6}" text-anchor="middle" class="usage-svg-axis">${escHtml(dayStr)}</text>
          </g>`;
      })
      .join("");

    let guideSvg = "";
    if (guideValue > 0 && guideValue <= maxY) {
      const gy = padT + innerH - (guideValue / maxY) * innerH;
      guideSvg = `
        <line x1="${padL}" y1="${gy.toFixed(1)}" x2="${w - padR}" y2="${gy.toFixed(1)}" stroke="var(--md-sys-color-error)" stroke-width="1.2" stroke-dasharray="4 3" opacity="0.85"></line>
        <text x="${w - padR - 2}" y="${Math.max(11, gy - 4).toFixed(1)}" text-anchor="end" class="usage-svg-guide">${escHtml(guideLabel)}</text>`;
    }

    return `
      <div class="usage-chart-card">
        <div class="usage-chart-head">
          <div>
            <h4>${escHtml(title)}</h4>
            ${subtitle ? `<p>${escHtml(subtitle)}</p>` : ""}
          </div>
          <span class="usage-chart-total">Total período: <strong>${escHtml(unitFn(totalSum))}</strong></span>
        </div>
        <svg class="usage-svg" viewBox="0 0 ${w} ${h}" role="img" aria-label="${escHtml(title)}">
          <line x1="${padL}" y1="${padT + innerH}" x2="${w - padR}" y2="${padT + innerH}" stroke="var(--md-sys-color-outline-variant)" stroke-width="1"></line>
          ${barsSvg}
          ${guideSvg}
        </svg>
      </div>`;
  }

  /**
   * Barra apilada + ranking para mostrar rápidamente qué elementos consumen un recurso.
   */
  function renderStackedProportionBar(items, formatTotalFn) {
    const list = (items || []).filter((x) => Number(x.value || 0) > 0);
    const total = list.reduce((a, x) => a + Number(x.value || 0), 0);
    if (!total || list.length === 0) {
      return '<div class="usage-empty-note">Sin elementos medidos.</div>';
    }
    const palette = [
      "var(--md-sys-color-primary)",
      "var(--md-sys-color-tertiary)",
      "var(--md-sys-color-success)",
      "var(--md-sys-color-warning)",
      "var(--md-sys-color-error)",
      "var(--md-sys-color-secondary)",
    ];
    const top = list.slice(0, 5);
    const restVal = list.slice(5).reduce((a, x) => a + Number(x.value || 0), 0);
    if (restVal > 0) top.push({ label: "Otros", value: restVal });

    const segments = top
      .map((item, idx) => {
        const pct = (item.value / total) * 100;
        const color = palette[idx % palette.length];
        return `<div class="usage-stack-seg" style="width:${pct.toFixed(2)}%; background:${color}" title="${escHtml(item.label)}: ${escHtml(formatTotalFn(item.value))} (${pct.toFixed(1)}%)"></div>`;
      })
      .join("");

    const legend = top
      .map((item, idx) => {
        const pct = (item.value / total) * 100;
        const color = palette[idx % palette.length];
        return `
          <div class="usage-stack-legend-item">
            <span class="usage-dot" style="background:${color}"></span>
            <span class="usage-legend-label">${escHtml(item.label)}</span>
            <span class="usage-legend-val">${escHtml(formatTotalFn(item.value))} (${pct.toFixed(1)}%)</span>
          </div>`;
      })
      .join("");

    return `
      <div class="usage-stack-wrap">
        <div class="usage-stack-bar">${segments}</div>
        <div class="usage-stack-legend">${legend}</div>
      </div>`;
  }

  function renderQuotaCard(q) {
    const st = statusMeta(q.status);
    const visualPct = Math.min(100, Math.max(0, Number(q.pct || 0)));
    const usedText = formatValue(q.used, q.unit, q.id);
    const remainingText = q.pct >= 100 ? `Excedido +${(q.pct - 100).toFixed(1)}%` : `${formatValue(q.remaining, q.unit, q.id)} (${Math.max(0, 100 - q.pct).toFixed(1)}%)`;

    let projectionLine = "";
    if (q.period === "month" && q.projected != null) {
      projectionLine = `<div class="usage-quota-meta">Ritmo a fin de mes: <strong>${escHtml(formatValue(q.projected, q.unit, q.id))}</strong> (${q.projectedPct}% del límite)</div>`;
    } else if (q.id === "rtdb_connections" && q.latest != null) {
      projectionLine = `<div class="usage-quota-meta">Última muestra: <strong>${escHtml(String(q.latest))}</strong> simultáneas (pico 24 h: ${escHtml(String(q.used))})</div>`;
    } else if (q.id === "workers_cpu_p99" && q.p50Ms != null) {
      projectionLine = `<div class="usage-quota-meta">Mediana p50: <strong>${escHtml(String(q.p50Ms))} ms</strong> · p99: <strong>${escHtml(String(q.used))} ms</strong></div>`;
    }

    return `
      <div class="usage-quota-card ${st.cls}">
        <div class="usage-quota-top">
          <div>
            <div class="usage-quota-service">${escHtml(q.service)}</div>
            <div class="usage-quota-name">${escHtml(q.name)}</div>
          </div>
          <span class="usage-pill ${st.cls}">${st.icon} ${escHtml(q.pct)}%</span>
        </div>

        <div class="usage-meter-track" role="progressbar" aria-valuenow="${Math.round(q.pct)}" aria-valuemin="0" aria-valuemax="100">
          <div class="usage-meter-fill ${st.cls}" style="width:${visualPct.toFixed(1)}%"></div>
        </div>

        <div class="usage-quota-nums">
          <span>Usado: <strong>${escHtml(usedText)}</strong> / ${escHtml(q.limitLabel)}</span>
          <span class="usage-quota-rem">Restante: <strong>${escHtml(remainingText)}</strong></span>
        </div>
        ${projectionLine}
        <div class="usage-quota-hint">${escHtml(q.behaviorOnExceed || "")}</div>
      </div>`;
  }

  function renderSpendBreakdown(report) {
    const b = report.breakdown || {};

    if (activeSpendTab === "rtdb") {
      const rtdb = b.rtdb || {};
      const nodes = rtdb.nodes || [];
      const fields = rtdb.deviceFields || [];
      const topDevs = rtdb.topDevices || [];
      const hits = rtdb.hitsMtd || [];

      return `
        <div class="usage-spend-grid">
          <div class="usage-subcard">
            <h4>📂 ¿Qué pesa dentro de Realtime Database?</h4>
            <p class="usage-muted">Distribución por nodo raíz (${formatBytes(rtdb.measuredBytes)} medidos sin secretos):</p>
            ${renderStackedProportionBar(
              nodes.map((n) => ({ label: `/${n.key}`, value: n.bytes })),
              (v) => formatBytes(v)
            )}
            <div class="usage-mini-list">
              ${nodes
                .map(
                  (n) => `
                <div class="usage-mini-row">
                  <span><code>/${escHtml(n.key)}</code> (${n.items} items)</span>
                  <strong>${formatBytes(n.bytes)}</strong>
                </div>`
                )
                .join("")}
            </div>
          </div>

          <div class="usage-subcard">
            <h4>📱 ¿Qué gasta dentro de /devices? (${rtdb.deviceCount || 0} equipos)</h4>
            <p class="usage-muted">Cada vez que abrís el panel o corre un cron, estos campos suman descarga:</p>
            ${renderStackedProportionBar(
              fields.map((f) => ({ label: f.field, value: f.bytes })),
              (v) => formatBytes(v)
            )}
            <div class="usage-mini-list" style="margin-top:12px;">
              <div class="usage-mini-title">Top equipos más pesados en RTDB</div>
              ${topDevs
                .slice(0, 8)
                .map(
                  (d) => `
                <div class="usage-mini-row">
                  <span><strong>${escHtml(d.label)}</strong> <small class="usage-muted">(${escHtml(d.topField)})</small></span>
                  <strong>${escHtml(String(d.kb))} KB</strong>
                </div>`
                )
                .join("")}
            </div>
            ${
              hits.length
                ? `<div class="usage-mini-list" style="margin-top:12px;">
                    <div class="usage-mini-title">Operaciones RTDB este mes (Total: ${Number(rtdb.hitsTotalMtd || 0).toLocaleString("es-AR")})</div>
                    ${hits.slice(0, 6).map((h) => `<div class="usage-mini-row"><span>${escHtml(h.type)}</span><strong>${Number(h.count).toLocaleString("es-AR")}</strong></div>`).join("")}
                  </div>`
                : ""
            }
          </div>
        </div>`;
    }

    if (activeSpendTab === "functions") {
      const fn = b.functions || {};
      const svcs = fn.services || [];
      const jobs = fn.schedulerJobs || [];
      const ar = fn.artifactRegistry || {};
      const maxEgress = Math.max(1, ...svcs.map((s) => s.egressBytes || 0));

      return `
        <div class="usage-spend-grid">
          <div class="usage-subcard" style="grid-column: 1 / -1;">
            <h4>⚡ Consumo por Cloud Function / Cloud Run este mes</h4>
            <p class="usage-muted">El tráfico saliente incluye cargas de APKs hacia Cloud Storage en <code>us-central1</code> (sin costo intra-región) y descargas externas.</p>
            ${renderStackedProportionBar(
              svcs.map((s) => ({ label: s.service, value: s.egressBytes })),
              (v) => formatBytes(v)
            )}
            <div class="usage-table-wrap">
              <table class="usage-table">
                <thead>
                  <tr>
                    <th>Función / Servicio</th>
                    <th>Tráfico saliente</th>
                    <th>Invocaciones</th>
                    <th>CPU (vCPU-s)</th>
                    <th>Memoria (GiB-s)</th>
                  </tr>
                </thead>
                <tbody>
                  ${svcs
                    .map(
                      (s) => `
                    <tr>
                      <td>
                        <code>${escHtml(s.service)}</code>
                        <div class="usage-inline-bar"><span style="width:${Math.max(2, (s.egressBytes / maxEgress) * 100).toFixed(1)}%"></span></div>
                      </td>
                      <td><strong>${escHtml(formatBytes(s.egressBytes))}</strong></td>
                      <td>${Number(s.requestsMtd || 0).toLocaleString("es-AR")}</td>
                      <td>${Number(s.cpuVcpuSec || 0).toLocaleString("es-AR")}</td>
                      <td>${Number(s.memGibSec || 0).toLocaleString("es-AR")}</td>
                    </tr>`
                    )
                    .join("")}
                </tbody>
              </table>
            </div>
          </div>

          <div class="usage-subcard">
            <h4>⏰ Cloud Scheduler (${jobs.length} / 3 jobs gratuitos)</h4>
            <div class="usage-mini-list">
              ${
                jobs.length
                  ? jobs
                      .map(
                        (j) => `
                    <div class="usage-mini-row">
                      <span><strong>${escHtml(j.name)}</strong> <small class="usage-muted">(${escHtml(j.schedule)} · ${escHtml(j.state)})</small></span>
                      <span class="usage-muted">${j.lastAttemptTime ? escHtml(new Date(j.lastAttemptTime).toLocaleString("es-AR")) : "-"}</span>
                    </div>`
                      )
                      .join("")
                  : '<div class="usage-empty-note">No se detectaron jobs.</div>'
              }
            </div>
          </div>

          <div class="usage-subcard">
            <h4>📦 Artifact Registry (us-central1)</h4>
            <p class="usage-muted">Peso reportado de repositorios de contenedores: <strong>${escHtml(formatBytes(ar.totalBytes || 0))}</strong> / 512 MB gratis.</p>
            <div class="usage-mini-list">
              ${
                (ar.repositories || []).length
                  ? ar.repositories
                      .map(
                        (r) => `
                    <div class="usage-mini-row">
                      <span><code>${escHtml(r.name)}</code> (${escHtml(r.format)})</span>
                      <strong>${escHtml(formatBytes(r.sizeBytes))}</strong>
                    </div>`
                      )
                      .join("")
                  : '<div class="usage-empty-note">Sin repositorios medidos.</div>'
              }
            </div>
          </div>
        </div>`;
    }

    if (activeSpendTab === "gcs_hosting") {
      const gcs = b.gcs || {};
      const host = b.hosting || {};
      const pkgs = gcs.topPackages || [];
      const prefixes = gcs.prefixes || [];
      const bucketsMon = gcs.bucketsMonitoring || [];

      return `
        <div class="usage-spend-grid">
          <div class="usage-subcard">
            <h4>🗄️ Cloud Storage — Top paquetes en <code>aurora/</code></h4>
            <p class="usage-muted">${gcs.totalObjects || 0} objetos totales (${formatBytes(gcs.totalBytes || 0)}) en <code>locksuite-nueva-store-apks</code>.</p>
            ${renderStackedProportionBar(
              prefixes.map((p) => ({ label: p.prefix + "/", value: p.bytes })),
              (v) => formatBytes(v)
            )}
            <div class="usage-mini-list" style="margin-top:10px;">
              ${pkgs
                .slice(0, 10)
                .map(
                  (p) => `
                <div class="usage-mini-row">
                  <span><code>${escHtml(p.packageNameGuess)}</code> <small class="usage-muted">(${p.objects} arch.)</small></span>
                  <strong>${escHtml(formatBytes(p.bytes))}</strong>
                </div>`
                )
                .join("")}
            </div>
          </div>

          <div class="usage-subcard">
            <h4>🌐 Firebase Hosting & Buckets GCP</h4>
            <p class="usage-muted">Almacenamiento Hosting actual: <strong>${escHtml(formatBytes(host.storageBytes || 0))}</strong> (límite gratis: 10 GB).</p>
            <div class="usage-mini-list">
              <div class="usage-mini-row">
                <span>Versiones listadas en Hosting</span>
                <strong>${host.versionsCounted != null ? escHtml(`${host.versionsCounted}${host.versionsTruncated ? "+" : ""}`) : "N/D"}</strong>
              </div>
              <div class="usage-mini-row">
                <span>Último deploy Hosting</span>
                <strong>${host.latestReleaseTime ? escHtml(new Date(host.latestReleaseTime).toLocaleString("es-AR")) : "N/D"}</strong>
              </div>
              <div class="usage-mini-row">
                <span>Archivos en versión activa</span>
                <strong>${host.latestVersionFileCount ?? "N/D"} archivos (~229 MB incl. APKs)</strong>
              </div>
              ${(host.domains || [])
                .map(
                  (d) => `
                <div class="usage-mini-row">
                  <span>Egress mes (${escHtml(d.domain)})</span>
                  <strong>${escHtml(formatBytes(d.bytesMtd))}</strong>
                </div>`
                )
                .join("")}
              <div class="usage-mini-title" style="margin-top:10px;">Todos los buckets GCP (Monitoring)</div>
              ${bucketsMon
                .map(
                  (bk) => `
                <div class="usage-mini-row">
                  <span><code>${escHtml(bk.bucketName)}</code></span>
                  <strong>${escHtml(formatBytes(bk.bytes))}</strong>
                </div>`
                )
                .join("")}
            </div>
          </div>
        </div>`;
    }

    // cloudflare + aurora/device tab
    const cf = b.cloudflare || {};
    const au = b.auroraAndDeviceLimits || {};
    const sum = au.lastAutoSummary || {};
    const sources = sum.sourcesUsed || {};

    return `
      <div class="usage-spend-grid">
        <div class="usage-subcard">
          <h4>☁️ Cloudflare R2 & Workers (<code>locksuite.download</code>)</h4>
          ${
            cf.configured
              ? `
            <p class="usage-muted">Egress ahorrado en R2 este mes: <strong style="color:var(--md-sys-color-success);">${escHtml(formatBytes(cf.r2EgressBytes || 0))} a \$0 USD</strong>.</p>
            ${renderStackedProportionBar(
              (cf.r2Buckets || []).map((bk) => ({ label: bk.bucketName, value: bk.bytes })),
              (v) => formatBytes(v, true)
            )}
            <div class="usage-mini-list" style="margin-top:10px;">
              <div class="usage-mini-title">Buckets R2</div>
              ${(cf.r2Buckets || [])
                .map(
                  (bk) => `
                <div class="usage-mini-row">
                  <span><code>${escHtml(bk.bucketName)}</code> (${bk.objectCount} objs)</span>
                  <strong>${escHtml(formatBytes(bk.bytes, true))}</strong>
                </div>`
                )
                .join("")}
              <div class="usage-mini-title" style="margin-top:10px;">Workers este mes</div>
              ${(cf.workersByScript || [])
                .map(
                  (w) => `
                <div class="usage-mini-row">
                  <span><code>${escHtml(w.scriptName)}</code> (hoy: ${w.requestsToday} · p99: ${w.cpuP99Ms} ms)</span>
                  <strong>${Number(w.requestsMtd || 0).toLocaleString("es-AR")} reqs</strong>
                </div>`
                )
                .join("")}
            </div>`
              : `<div class="usage-empty-note">Aún no hay token Analytics:Read de Cloudflare guardado en <code>serverSecrets/cloudflare</code>. Configúralo abajo para ver R2 y Workers en vivo.</div>`
          }
        </div>

        <div class="usage-subcard">
          <h4>🛍️ Límites de Tienda Play (Aurora FDFE) & Rate Limits</h4>
          <p class="usage-muted">Cuotas internas para evitar bloqueos por tasa en Google Play / Aurora y abuso de dispositivos.</p>
          <div class="usage-mini-list">
            <div class="usage-mini-row">
              <span>Paquetes en catálogo Tienda</span>
              <strong>${Number(au.catalogPackagesCount || 0)}</strong>
            </div>
            <div class="usage-mini-row">
              <span>Última sincronización automática</span>
              <strong>${au.lastAutoSyncAt ? escHtml(new Date(au.lastAutoSyncAt).toLocaleString("es-AR")) : "Sin datos"}</strong>
            </div>
            <div class="usage-mini-row">
              <span>Presupuesto Aurora por corrida cron</span>
              <strong>${escHtml(String(sum.auroraUsedCount ?? 0))} / ${au.cronAuroraMaxPerRun || 10} ${sum.budgetHit ? "(⚠️ Tope alcanzado)" : "(OK)"}</strong>
            </div>
            <div class="usage-mini-row">
              <span>Resultado última corrida</span>
              <strong>${sum.synced ?? 0} sync · ${sum.upToDate ?? 0} al día · ${sum.failed ?? 0} fallos</strong>
            </div>
            <div class="usage-mini-row">
              <span>Fuentes usadas última corrida</span>
              <strong>${escHtml(Object.entries(sources).map(([k, v]) => `${k}:${v}`).join(", ") || "N/D")}</strong>
            </div>
            <div class="usage-mini-row">
              <span>Límite deviceSyncMissing / searchAurora</span>
              <strong>${au.deviceSyncMaxPerHour || 6}/h y ${au.deviceSearchMaxPerHour || 15}/h (${au.activeDeviceSyncBuckets || 0} activos)</strong>
            </div>
          </div>
        </div>
      </div>`;
  }

  function renderCloudflareConfigBox(report) {
    const cfg = report.cloudflareConfig || {};
    const statusText = cfg.configured
      ? `Configurado (Cuenta ${cfg.accountIdMasked || "****"})`
      : "No configurado";

    return `
      <details class="usage-cf-config" ${cfg.configured ? "" : "open"}>
        <summary>🔑 Token de lectura Cloudflare (R2 y Workers) — <strong>${escHtml(statusText)}</strong></summary>
        <div class="usage-cf-form">
          <p class="usage-muted" style="margin:0 0 8px 0;">
            Se guarda cifrado/aislado en <code>serverSecrets/cloudflare</code> (solo lectura desde Cloud Functions) con permiso <strong>Account Analytics:Read</strong>. Nunca se expone al navegador.
          </p>
          <div class="usage-cf-inputs">
            <input id="usage-cf-account-id" type="text" placeholder="Cloudflare Account ID (hex 32 caracteres)" autocomplete="off" />
            <input id="usage-cf-api-token" type="password" placeholder="API Token (Account Analytics Read)" autocomplete="new-password" />
            <button id="usage-cf-save-btn" type="button" class="action-btn">Guardar y probar</button>
            ${cfg.configured ? '<button id="usage-cf-clear-btn" type="button" class="action-btn danger">Quitar token</button>' : ""}
          </div>
          <div id="usage-cf-msg" class="usage-muted" style="margin-top:6px;"></div>
        </div>
      </details>`;
  }

  function renderReport(container, report) {
    lastReport = report;
    const w = report.window || {};
    const c = report.overallCounts || { over: 0, warn: 0, ok: 0 };
    const quotas = report.quotas || [];

    const filteredQuotas = quotas.filter((q) => {
      if (activeFilter === "firebase") return q.group === "firebase";
      if (activeFilter === "other") return q.group === "other";
      if (activeFilter === "attention") return q.status === "over" || q.status === "warn";
      return true;
    });

    const firebaseQuotas = filteredQuotas.filter((q) => q.group === "firebase");
    const otherQuotas = filteredQuotas.filter((q) => q.group === "other");
    const recs = report.recommendations || [];
    const trends = report.trends || {};

    const avgDailyRtdbBudget = (10 * 1024 ** 3) / (w.daysInMonth || 30);

    const html = `
      <div class="usage-dashboard">
        <div class="usage-hero">
          <div class="usage-hero-left">
            <h2>📊 Límites y Consumo — Firebase Blaze & Cloudflare</h2>
            <p class="usage-muted">
              Proyecto <code>${escHtml(report.projectId)}</code> · Plan <strong>${escHtml(report.plan)}</strong> · Día <strong>${w.dayOfMonth || "?"} de ${w.daysInMonth || "?"}</strong> (${escHtml(w.monthKey || "")}).
              En Blaze no se corta el servicio al llegar al 100%, pero <strong>empieza a facturar excedentes automáticamente</strong>. En Cloudflare Workers Free el límite diario sí corta hasta las 00:00 UTC.
            </p>
          </div>
          <div class="usage-hero-actions">
            <span class="usage-fresh-badge">${report.cached ? "Caché (" + formatRelativeTime(report.generatedAt) + ")" : "En vivo (" + formatRelativeTime(report.generatedAt) + ")"}</span>
            <button id="usage-refresh-btn" type="button" class="action-btn">🔄 Actualizar ahora</button>
          </div>
        </div>

        <div class="usage-kpi-strip">
          <div class="usage-kpi-card is-over">
            <div class="usage-kpi-num">${c.over}</div>
            <div class="usage-kpi-label">Superan tope gratis (ya cobran)</div>
          </div>
          <div class="usage-kpi-card is-warn">
            <div class="usage-kpi-num">${c.warn}</div>
            <div class="usage-kpi-label">Cerca del límite o ritmo alto</div>
          </div>
          <div class="usage-kpi-card is-ok">
            <div class="usage-kpi-num">${c.ok}</div>
            <div class="usage-kpi-label">Dentro de la cuota gratis</div>
          </div>
          <div class="usage-kpi-card">
            <div class="usage-kpi-num">${w.daysRemaining ?? "-"} d</div>
            <div class="usage-kpi-label">Faltan para reiniciar el mes</div>
          </div>
        </div>

        ${
          recs.length
            ? `<div class="usage-recs-box">
                <h3>🚨 Qué te está gastando límites y qué vigilar</h3>
                <div class="usage-recs-list">
                  ${recs
                    .map(
                      (r) => `
                    <div class="usage-rec-item is-${escHtml(r.severity)}">
                      <div class="usage-rec-title">
                        <span>${r.severity === "over" ? "🔴" : r.severity === "warn" ? "🟡" : "ℹ️"} <strong>${escHtml(r.target)}</strong> — ${escHtml(r.title)}</span>
                      </div>
                      <p>${escHtml(r.detail)}</p>
                      ${r.actionTip ? `<div class="usage-rec-tip">💡 ${escHtml(r.actionTip)}</div>` : ""}
                    </div>`
                    )
                    .join("")}
                </div>
              </div>`
            : ""
        }

        <div class="usage-charts-row">
          ${renderDailyBarChart(trends.rtdbEgressDaily, {
            title: "Descarga diaria RTDB (últimos 14 días)",
            subtitle: `Línea roja = promedio diario sostenible (~${formatBytes(avgDailyRtdbBudget)}/día para no pasar 10 GB)`,
            unitFn: (v) => formatBytes(v),
            guideValue: avgDailyRtdbBudget,
            guideLabel: `Tope ~${formatBytes(avgDailyRtdbBudget)}/d`,
            color: "var(--md-sys-color-primary)",
          })}
          ${renderDailyBarChart(trends.runEgressDaily, {
            title: "Tráfico saliente Cloud Functions/Run (14 días)",
            subtitle: "Incluye subidas internas a Cloud Storage (us-central1) y descargas de Aurora",
            unitFn: (v) => formatBytes(v),
            color: "var(--md-sys-color-tertiary)",
          })}
          ${
            report.cloudflareConfig?.configured
              ? renderDailyBarChart(trends.workersRequestsDaily, {
                  title: "Peticiones diarias Cloudflare Workers",
                  subtitle: "Límite diario gratis: 100,000 reqs/día (corte duro en plan Free)",
                  unitFn: (v) => `${Math.round(v).toLocaleString("es-AR")} req`,
                  guideValue: 100000,
                  guideLabel: "100k/día",
                  color: "var(--md-sys-color-success)",
                })
              : renderDailyBarChart(trends.runRequestsDaily, {
                  title: "Invocaciones diarias Cloud Functions/Run",
                  subtitle: "Incluye crons cada 15 min y API del panel / dispositivos",
                  unitFn: (v) => `${Math.round(v).toLocaleString("es-AR")} req`,
                  color: "var(--md-sys-color-success)",
                })
          }
        </div>

        <div class="usage-filter-bar">
          <span class="usage-filter-title">Cuotas medidas:</span>
          <button type="button" class="usage-chip ${activeFilter === "all" ? "active" : ""}" data-usage-filter="all">Todas (${quotas.length})</button>
          <button type="button" class="usage-chip ${activeFilter === "attention" ? "active" : ""}" data-usage-filter="attention">En alerta / excedidas (${c.over + c.warn})</button>
          <button type="button" class="usage-chip ${activeFilter === "firebase" ? "active" : ""}" data-usage-filter="firebase">Firebase & GCP</button>
          <button type="button" class="usage-chip ${activeFilter === "other" ? "active" : ""}" data-usage-filter="other">Cloudflare R2 & Workers</button>
        </div>

        ${
          firebaseQuotas.length
            ? `<div class="usage-section">
                <h3>🔥 Límites de Firebase Blaze y Google Cloud</h3>
                <div class="usage-quota-grid">
                  ${firebaseQuotas.map(renderQuotaCard).join("")}
                </div>
              </div>`
            : ""
        }

        ${
          otherQuotas.length
            ? `<div class="usage-section">
                <h3>☁️ Otros límites (Cloudflare R2 & Workers)</h3>
                <div class="usage-quota-grid">
                  ${otherQuotas.map(renderQuotaCard).join("")}
                </div>
              </div>`
            : activeFilter === "other" && !report.cloudflareConfig?.configured
            ? `<div class="usage-section"><div class="usage-empty-note">Configura tu token de lectura de Cloudflare abajo para visualizar R2 y Workers.</div></div>`
            : ""
        }

        <div class="usage-section">
          <div class="usage-spend-header">
            <h3>🔍 ¿Qué está consumiendo los límites? (Desglose detallado)</h3>
            <div class="usage-spend-tabs">
              <button type="button" class="usage-chip ${activeSpendTab === "rtdb" ? "active" : ""}" data-spend-tab="rtdb">RTDB (${rtdbTotalLabel(report)})</button>
              <button type="button" class="usage-chip ${activeSpendTab === "functions" ? "active" : ""}" data-spend-tab="functions">Functions & Cron</button>
              <button type="button" class="usage-chip ${activeSpendTab === "gcs_hosting" ? "active" : ""}" data-spend-tab="gcs_hosting">Storage & Hosting</button>
              <button type="button" class="usage-chip ${activeSpendTab === "cloudflare" ? "active" : ""}" data-spend-tab="cloudflare">Cloudflare & Tienda Play</button>
            </div>
          </div>
          <div id="usage-spend-body">
            ${renderSpendBreakdown(report)}
          </div>
        </div>

        ${renderCloudflareConfigBox(report)}

        ${
          report.errors && report.errors.length
            ? `<details class="usage-errors-box">
                <summary>⚠️ Avisos parciales de recolección (${report.errors.length})</summary>
                <ul>${report.errors.map((e) => `<li><code>${escHtml(e)}</code></li>`).join("")}</ul>
              </details>`
            : ""
        }
      </div>
    `;

    container.innerHTML = html;
    bindEvents(container);
  }

  function rtdbTotalLabel(report) {
    const q = (report.quotas || []).find((x) => x.id === "rtdb_storage");
    return q ? formatBytes(q.used) : "";
  }

  function bindEvents(container) {
    const refreshBtn = container.querySelector("#usage-refresh-btn");
    if (refreshBtn) {
      refreshBtn.addEventListener("click", () => loadAndRender(true));
    }

    container.querySelectorAll("[data-usage-filter]").forEach((btn) => {
      btn.addEventListener("click", () => {
        activeFilter = btn.getAttribute("data-usage-filter") || "all";
        if (lastReport) renderReport(container, lastReport);
      });
    });

    container.querySelectorAll("[data-spend-tab]").forEach((btn) => {
      btn.addEventListener("click", () => {
        activeSpendTab = btn.getAttribute("data-spend-tab") || "rtdb";
        if (lastReport) renderReport(container, lastReport);
      });
    });

    const saveBtn = container.querySelector("#usage-cf-save-btn");
    if (saveBtn) {
      saveBtn.addEventListener("click", async () => {
        const acc = (container.querySelector("#usage-cf-account-id")?.value || "").trim();
        const tok = (container.querySelector("#usage-cf-api-token")?.value || "").trim();
        const msg = container.querySelector("#usage-cf-msg");
        if (!acc || !tok) {
          if (msg) msg.textContent = "Completa Account ID y API Token.";
          return;
        }
        saveBtn.disabled = true;
        if (msg) msg.textContent = "Verificando credenciales con Cloudflare GraphQL...";
        try {
          await callUsageApi({ action: "saveCloudflareConfig", accountId: acc, apiToken: tok });
          if (msg) msg.textContent = "✅ Token verificado y guardado. Recargando métricas...";
          await loadAndRender(true);
        } catch (e) {
          if (msg) msg.textContent = "❌ " + e.message;
        } finally {
          saveBtn.disabled = false;
        }
      });
    }

    const clearBtn = container.querySelector("#usage-cf-clear-btn");
    if (clearBtn) {
      clearBtn.addEventListener("click", async () => {
        clearBtn.disabled = true;
        try {
          await callUsageApi({ action: "clearCloudflareConfig" });
          await loadAndRender(true);
        } catch (e) {
          const msg = container.querySelector("#usage-cf-msg");
          if (msg) msg.textContent = "❌ " + e.message;
        } finally {
          clearBtn.disabled = false;
        }
      });
    }
  }

  async function loadAndRender(forceRefresh) {
    const container = document.getElementById("usage-container");
    if (!container || isLoading) return;
    isLoading = true;

    const refreshBtn = container.querySelector("#usage-refresh-btn");
    if (refreshBtn) {
      refreshBtn.disabled = true;
      refreshBtn.textContent = "Consultando...";
    } else if (!lastReport) {
      container.innerHTML = `<div class="usage-loading">Consultando métricas de Firebase Blaze, Cloud Monitoring, Storage y Cloudflare...</div>`;
    }

    try {
      const data = await callUsageApi({ action: "getReport", forceRefresh: Boolean(forceRefresh) });
      renderReport(container, data.report);
    } catch (e) {
      container.innerHTML = `
        <div class="usage-error-box">
          <h3>❌ No se pudieron cargar los límites</h3>
          <p>${escHtml(e.message)}</p>
          <button id="usage-retry-btn" type="button" class="action-btn">Reintentar</button>
        </div>`;
      const retryBtn = container.querySelector("#usage-retry-btn");
      if (retryBtn) retryBtn.addEventListener("click", () => loadAndRender(true));
    } finally {
      isLoading = false;
    }
  }

  window.LSUsageLimits = {
    onOpen: function () {
      if (lastReport) {
        const container = document.getElementById("usage-container");
        if (container) renderReport(container, lastReport);
        return;
      }
      loadAndRender(false);
    },
    refresh: function () {
      return loadAndRender(true);
    },
  };
})();
