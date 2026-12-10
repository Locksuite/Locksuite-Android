"use strict";

/**
 * Colector de métricas de uso y límites gratuitos (Firebase Blaze, GCP y Cloudflare).
 *
 * Centraliza:
 *  - Cuotas gratuitas de referencia (Firebase Blaze, Cloud Run/Storage/Scheduler/Auth, Cloudflare R2/Workers).
 *  - Recolección en vivo desde Cloud Monitoring v3, Hosting v1beta1, Scheduler v1, Artifact Registry v1,
 *    Firebase Auth, RTDB (sin leer nodos de secretos), GCS (`bucket.getFiles`) y Cloudflare GraphQL.
 *  - Desglose de qué está consumiendo cada servicio y proyecciones a fin de mes.
 */

const PROJECT_ID_DEFAULT = "locksuite-nueva";
const REGION_DEFAULT = "us-central1";
const HOSTING_SITE_DEFAULT = "locksuite-nueva";
const RTDB_CACHE_PATH = "adminMeta/usageLimitsReport";
const CF_SECRET_PATH = "serverSecrets/cloudflare";
const CACHE_TTL_MS = 15 * 60 * 1000;

const KB = 1024;
const MB = 1024 * 1024;
const GB = 1024 * 1024 * 1024;
const DEC_GB = 1000 * 1000 * 1000;

// Topes gratuitos oficiales de referencia. En Blaze no cortan el servicio al llegar al 100%:
// habilitan facturación por uso excedente en la tarjeta vinculada.
const FREE_LIMITS = {
  rtdb_storage: {
    id: "rtdb_storage",
    group: "firebase",
    service: "Realtime Database",
    name: "Almacenamiento RTDB",
    unit: "bytes",
    limit: 1 * GB,
    limitLabel: "1 GB",
    period: "instant",
    behaviorOnExceed: "Cobra excedente en Blaze (~$5.00 USD / GB-mes); Spark corta en 1 GB.",
  },
  rtdb_egress: {
    id: "rtdb_egress",
    group: "firebase",
    service: "Realtime Database",
    name: "Descarga mensual RTDB (Egress)",
    unit: "bytes",
    limit: 10 * GB,
    limitLabel: "10 GB / mes",
    period: "month",
    behaviorOnExceed: "Cobra ~$1.00 USD por GB descargado por encima de 10 GB.",
  },
  rtdb_connections: {
    id: "rtdb_connections",
    group: "firebase",
    service: "Realtime Database",
    name: "Conexiones simultáneas",
    unit: "count",
    limit: 200000,
    limitLabel: "200,000 simultáneas",
    period: "instant",
    behaviorOnExceed: "Tope técnico en Blaze (200k por instancia; en Spark es 100).",
  },
  hosting_storage: {
    id: "hosting_storage",
    group: "firebase",
    service: "Firebase Hosting",
    name: "Almacenamiento Hosting (incl. versiones)",
    unit: "bytes",
    limit: 10 * GB,
    limitLabel: "10 GB",
    period: "instant",
    behaviorOnExceed: "Al pasar 10 GB cobra ~$0.026 USD / GB-mes por versiones retenidas.",
  },
  hosting_egress: {
    id: "hosting_egress",
    group: "firebase",
    service: "Firebase Hosting",
    name: "Transferencia mensual Hosting",
    unit: "bytes",
    limit: Math.round(10.8 * GB),
    limitLabel: "360 MB/día (~10.8 GB/mes)",
    period: "month",
    behaviorOnExceed: "Excedente ~$0.15 USD / GB; el dominio R2 no consume esta cuota.",
  },
  gcs_storage: {
    id: "gcs_storage",
    group: "firebase",
    service: "Cloud Storage",
    name: "Almacenamiento GCS (us-central1)",
    unit: "bytes",
    limit: 5 * GB,
    limitLabel: "5 GB (Always Free)",
    period: "instant",
    behaviorOnExceed: "Bucket estándar us-central1: cobra ~$0.020–$0.026 USD / GB-mes extra.",
  },
  gcs_ops_a: {
    id: "gcs_ops_a",
    group: "firebase",
    service: "Cloud Storage",
    name: "Operaciones Clase A (subidas/listados)",
    unit: "count",
    limit: 5000,
    limitLabel: "5,000 / mes",
    period: "month",
    behaviorOnExceed: "Cobra ~$0.05 USD por cada 10,000 operaciones extras.",
  },
  gcs_ops_b: {
    id: "gcs_ops_b",
    group: "firebase",
    service: "Cloud Storage",
    name: "Operaciones Clase B (lecturas/metadatos)",
    unit: "count",
    limit: 50000,
    limitLabel: "50,000 / mes",
    period: "month",
    behaviorOnExceed: "Cobra ~$0.004 USD por cada 10,000 operaciones extras.",
  },
  gcs_egress: {
    id: "gcs_egress",
    group: "firebase",
    service: "Cloud Storage",
    name: "Descarga mensual GCS (Egress NA)",
    unit: "bytes",
    limit: 100 * GB,
    limitLabel: "100 GB / mes",
    period: "month",
    behaviorOnExceed: "Tráfico saliente desde us-central1 hacia internet (~$0.12 USD / GB extra).",
  },
  functions_requests: {
    id: "functions_requests",
    group: "firebase",
    service: "Cloud Functions / Run",
    name: "Invocaciones mensuales",
    unit: "count",
    limit: 2000000,
    limitLabel: "2,000,000 / mes",
    period: "month",
    behaviorOnExceed: "Cobra ~$0.40 USD por cada millón adicional.",
  },
  functions_cpu: {
    id: "functions_cpu",
    group: "firebase",
    service: "Cloud Functions / Run",
    name: "Tiempo de CPU asignado",
    unit: "vcpu_s",
    limit: 180000,
    limitLabel: "180,000 vCPU-s / mes",
    period: "month",
    behaviorOnExceed: "Cobra ~$0.000024 USD / vCPU-segundo adicional.",
  },
  functions_memory: {
    id: "functions_memory",
    group: "firebase",
    service: "Cloud Functions / Run",
    name: "Memoria asignada",
    unit: "gib_s",
    limit: 360000,
    limitLabel: "360,000 GiB-s / mes",
    period: "month",
    behaviorOnExceed: "Cobra ~$0.0000025 USD / GiB-segundo adicional.",
  },
  functions_egress: {
    id: "functions_egress",
    group: "firebase",
    service: "Cloud Functions / Run",
    name: "Tráfico saliente de contenedores",
    unit: "bytes",
    limit: 1 * GB,
    limitLabel: "1 GB/mes Cloud Run (ref 5 GB)",
    period: "month",
    behaviorOnExceed:
      "Incluye subidas internas a GCS en us-central1 ($0 intra-región) y tráfico a internet (~$0.12/GB fuera de cuota).",
  },
  auth_users: {
    id: "auth_users",
    group: "firebase",
    service: "Firebase Auth",
    name: "Usuarios totales (límite 50k MAU)",
    unit: "count",
    limit: 50000,
    limitLabel: "50,000 MAU / mes",
    period: "instant",
    behaviorOnExceed: "Cuentas anónimas y admins: ~$0.0055/MAU si se supera 50,000.",
  },
  scheduler_jobs: {
    id: "scheduler_jobs",
    group: "firebase",
    service: "Cloud Scheduler",
    name: "Tareas Cron programadas",
    unit: "count",
    limit: 3,
    limitLabel: "3 jobs / cuenta facturación",
    period: "instant",
    behaviorOnExceed: "$0.10 USD por mes por cada job adicional al 3.º.",
  },
  artifact_registry: {
    id: "artifact_registry",
    group: "firebase",
    service: "Artifact Registry",
    name: "Repositorios de imágenes Functions",
    unit: "bytes",
    limit: Math.round(0.5 * GB),
    limitLabel: "0.5 GB (512 MB)",
    period: "instant",
    behaviorOnExceed: "$0.10 USD / GB-mes por encima de 0.5 GB.",
  },
  r2_storage: {
    id: "r2_storage",
    group: "other",
    service: "Cloudflare R2",
    name: "Almacenamiento R2 total",
    unit: "bytes",
    limit: 10 * DEC_GB,
    limitLabel: "10 GB / mes",
    period: "instant",
    behaviorOnExceed: "Después de 10 GB: $0.015 USD / GB-mes. Descarga (egress) siempre $0.",
  },
  r2_ops_a: {
    id: "r2_ops_a",
    group: "other",
    service: "Cloudflare R2",
    name: "Operaciones Clase A (subidas/listados)",
    unit: "count",
    limit: 1000000,
    limitLabel: "1,000,000 / mes",
    period: "month",
    behaviorOnExceed: "Después del millón gratis: $4.50 USD / millón.",
  },
  r2_ops_b: {
    id: "r2_ops_b",
    group: "other",
    service: "Cloudflare R2",
    name: "Operaciones Clase B (descargas/GET)",
    unit: "count",
    limit: 10000000,
    limitLabel: "10,000,000 / mes",
    period: "month",
    behaviorOnExceed: "Después de 10 millones: $0.36 USD / millón.",
  },
  workers_requests_today: {
    id: "workers_requests_today",
    group: "other",
    service: "Cloudflare Workers",
    name: "Peticiones hoy (UTC)",
    unit: "count",
    limit: 100000,
    limitLabel: "100,000 / día",
    period: "day",
    behaviorOnExceed: "En plan Workers Free el worker deja de responder (HTTP 429/1015) hasta las 00:00 UTC.",
  },
  workers_cpu_p99: {
    id: "workers_cpu_p99",
    group: "other",
    service: "Cloudflare Workers",
    name: "CPU p99 por petición",
    unit: "ms",
    limit: 10,
    limitLabel: "10 ms CPU / req",
    period: "instant",
    behaviorOnExceed: "Si una petición supera ~10 ms de CPU en plan Free puede abortar con error 1102.",
  },
};

const R2_CLASS_A_ACTIONS = new Set([
  "ListBuckets",
  "PutBucket",
  "ListObjects",
  "PutObject",
  "CopyObject",
  "CompleteMultipartUpload",
  "CreateMultipartUpload",
  "ListMultipartUploads",
  "UploadPart",
  "UploadPartCopy",
  "ListParts",
  "PutBucketEncryption",
  "PutBucketCors",
  "PutBucketLifecycle",
  "PutBucketCustomDomain",
]);

const R2_FREE_ACTIONS = new Set(["DeleteObject", "DeleteBucket", "AbortMultipartUpload"]);

const GCS_CLASS_A_METHODS = new Set([
  "ListObjects",
  "WriteObject",
  "InsertObject",
  "ComposeObject",
  "CopyObject",
  "RewriteObject",
  "CreateBucket",
  "ListBuckets",
  "PatchObject",
  "UpdateObject",
]);

const GCS_FREE_METHODS = new Set(["DeleteObject", "DeleteBucket"]);

function round(n, decimals = 2) {
  if (!Number.isFinite(n)) return 0;
  const f = 10 ** decimals;
  return Math.round(n * f) / f;
}

function classifyR2Action(actionType) {
  if (R2_FREE_ACTIONS.has(actionType)) return "free";
  if (R2_CLASS_A_ACTIONS.has(actionType)) return "A";
  return "B";
}

function classifyGcsMethod(method) {
  if (GCS_FREE_METHODS.has(method)) return "free";
  if (GCS_CLASS_A_METHODS.has(method)) return "A";
  return "B";
}

function getMonthWindow(nowMs = Date.now()) {
  const now = new Date(nowMs);
  const year = now.getUTCFullYear();
  const month = now.getUTCMonth();
  const monthStart = new Date(Date.UTC(year, month, 1, 0, 0, 0, 0));
  const nextMonthStart = new Date(Date.UTC(year, month + 1, 1, 0, 0, 0, 0));
  const daysInMonth = Math.round((nextMonthStart.getTime() - monthStart.getTime()) / 86400000);
  const rawDaysElapsed = (nowMs - monthStart.getTime()) / 86400000;
  // Al principio del día 1 usamos mínimo 1 día para evitar proyecciones absurdas x30 en la primera hora.
  const daysElapsed = Math.max(1, rawDaysElapsed);
  const daysRemaining = Math.max(0, daysInMonth - now.getUTCDate() + 1);
  return {
    nowIso: now.toISOString(),
    monthKey: `${year}-${String(month + 1).padStart(2, "0")}`,
    monthStartIso: monthStart.toISOString(),
    monthStartDate: monthStart.toISOString().slice(0, 10),
    todayDate: now.toISOString().slice(0, 10),
    daysInMonth,
    dayOfMonth: now.getUTCDate(),
    daysElapsed: round(daysElapsed, 2),
    daysRemaining,
  };
}

function buildQuotaItem(meta, used, extra = {}, windowInfo = getMonthWindow()) {
  const limit = Number(meta.limit || 0);
  const val = Number.isFinite(Number(used)) ? Math.max(0, Number(used)) : 0;
  const pct = limit > 0 ? (val / limit) * 100 : 0;
  const remaining = Math.max(0, limit - val);

  let projected = null;
  let projectedPct = null;
  if (meta.period === "month" && windowInfo.daysElapsed > 0) {
    projected = (val / windowInfo.daysElapsed) * windowInfo.daysInMonth;
    projectedPct = limit > 0 ? (projected / limit) * 100 : 0;
  }

  let status = "ok";
  if (pct >= 100) {
    status = "over";
  } else if (
    pct >= 75 ||
    (projectedPct != null && windowInfo.dayOfMonth >= 2 && projectedPct >= 95)
  ) {
    status = "warn";
  }

  return {
    id: meta.id,
    group: meta.group,
    service: meta.service,
    name: meta.name,
    unit: meta.unit,
    used: val,
    limit,
    limitLabel: meta.limitLabel,
    remaining,
    pct: round(pct, 1),
    projected: projected == null ? null : round(projected, 2),
    projectedPct: projectedPct == null ? null : round(projectedPct, 1),
    period: meta.period,
    status,
    behaviorOnExceed: meta.behaviorOnExceed,
    ...extra,
  };
}

function extractPointValue(point) {
  if (!point || !point.value) return 0;
  const v = point.value;
  if (v.doubleValue !== undefined) return Number(v.doubleValue) || 0;
  if (v.int64Value !== undefined) return Number(v.int64Value) || 0;
  return 0;
}

function dateKeyFromInterval(point) {
  const end = point && point.interval && (point.interval.endTime || point.interval.startTime);
  if (!end) return null;
  // Restamos 1 segundo al endTime para que un intervalo exacto [00:00Z..24:00Z] quede en su día real.
  const endMs = Date.parse(end);
  if (Number.isFinite(endMs)) {
    return new Date(endMs - 1000).toISOString().slice(0, 10);
  }
  return String(point.interval.startTime || end).slice(0, 10);
}

function aggregateMonitoringSeries(timeSeriesList, opts = {}) {
  const labelKey = opts.labelKey || null; // e.g. "resource.service_name" o "metric.method"
  const dailyMap = new Map(); // date -> total
  const byLabel = new Map(); // key -> { sum, latest, points: Map<date, val> }

  for (const ts of timeSeriesList || []) {
    const pts = Array.isArray(ts.points) ? ts.points : [];
    let label = "total";
    if (labelKey) {
      const [root, key] = labelKey.split(".");
      const bag = root === "resource" ? ts.resource?.labels : ts.metric?.labels;
      label = (bag && bag[key]) || "unknown";
    }
    let entry = byLabel.get(label);
    if (!entry) {
      entry = { sum: 0, latest: 0, latestTime: "", points: new Map() };
      byLabel.set(label, entry);
    }
    for (const p of pts) {
      const val = extractPointValue(p);
      entry.sum += val;
      const t = String(p.interval?.endTime || p.interval?.startTime || "");
      if (t >= entry.latestTime) {
        entry.latestTime = t;
        entry.latest = val;
      }
      const d = dateKeyFromInterval(p);
      if (d) {
        entry.points.set(d, (entry.points.get(d) || 0) + val);
        dailyMap.set(d, (dailyMap.get(d) || 0) + val);
      }
    }
  }

  const daily = Array.from(dailyMap.entries())
    .sort((a, b) => a[0].localeCompare(b[0]))
    .map(([date, value]) => ({ date, value }));

  const breakdown = {};
  for (const [k, v] of byLabel.entries()) {
    breakdown[k] = {
      sum: v.sum,
      latest: v.latest,
      daily: Array.from(v.points.entries())
        .sort((a, b) => a[0].localeCompare(b[0]))
        .map(([date, value]) => ({ date, value })),
    };
  }

  return {
    totalSum: daily.reduce((a, d) => a + d.value, 0) || Array.from(byLabel.values()).reduce((a, v) => a + v.sum, 0),
    latestTotal: Array.from(byLabel.values()).reduce((a, v) => a + v.latest, 0),
    daily,
    breakdown,
  };
}

function filterDailyByMonth(daily, monthKey) {
  return (daily || []).filter((d) => String(d.date).startsWith(monthKey));
}

function sumDaily(daily) {
  return (daily || []).reduce((acc, d) => acc + Number(d.value || 0), 0);
}

/**
 * Calcula cuánto pesa cada nodo raíz de RTDB (sin secretos) y qué campos pesan más por dispositivo.
 */
function analyzeRtdbSizes(rootNodes = {}) {
  const nodes = [];
  let measuredBytes = 0;

  for (const [key, val] of Object.entries(rootNodes)) {
    if (key === "serverSecrets" || key === "deviceSecrets" || key === "adminMeta") continue;
    const json = JSON.stringify(val === undefined ? null : val);
    const bytes = Buffer.byteLength(json, "utf8");
    measuredBytes += bytes;
    nodes.push({
      key,
      bytes,
      kb: round(bytes / KB, 1),
      mb: round(bytes / MB, 3),
      items: val && typeof val === "object" && !Array.isArray(val) ? Object.keys(val).length : 1,
    });
  }
  nodes.sort((a, b) => b.bytes - a.bytes);

  const devicesObj = rootNodes.devices && typeof rootNodes.devices === "object" ? rootNodes.devices : {};
  const fieldTotals = {};
  const topDevices = [];

  for (const [devId, devVal] of Object.entries(devicesObj)) {
    if (!devVal || typeof devVal !== "object") continue;
    const devBytes = Buffer.byteLength(JSON.stringify(devVal), "utf8");
    const info = devVal.info && typeof devVal.info === "object" ? devVal.info : {};
    const label = String(info.alias || info.nombre || info.model || devId).slice(0, 40);
    const model = String(info.model || "").slice(0, 32);

    const perField = [];
    for (const [fKey, fVal] of Object.entries(devVal)) {
      // Nunca exponemos hashes ni nada sensible en resúmenes aunque devices ya no guarda secrets críticos.
      const fBytes = Buffer.byteLength(JSON.stringify(fVal === undefined ? null : fVal), "utf8");
      fieldTotals[fKey] = (fieldTotals[fKey] || 0) + fBytes;
      perField.push({ field: fKey, bytes: fBytes, kb: round(fBytes / KB, 1) });
    }
    perField.sort((a, b) => b.bytes - a.bytes);

    topDevices.push({
      id: devId,
      label,
      model,
      bytes: devBytes,
      kb: round(devBytes / KB, 1),
      topField: perField[0] ? `${perField[0].field} (${perField[0].kb} KB)` : "",
      fields: perField.slice(0, 4),
    });
  }

  topDevices.sort((a, b) => b.bytes - a.bytes);
  const deviceFields = Object.entries(fieldTotals)
    .map(([field, bytes]) => ({ field, bytes, kb: round(bytes / KB, 1) }))
    .sort((a, b) => b.bytes - a.bytes);

  return {
    measuredBytes,
    nodeCount: nodes.length,
    deviceCount: Object.keys(devicesObj).length,
    nodes,
    topDevices: topDevices.slice(0, 12),
    deviceFields: deviceFields.slice(0, 10),
  };
}

/**
 * Analiza objetos del bucket Cloud Storage (`aurora/`, `apks/`, otros).
 */
function analyzeGcsFiles(files = []) {
  const byPrefix = { aurora: { bytes: 0, objects: 0 }, apks: { bytes: 0, objects: 0 }, other: { bytes: 0, objects: 0 } };
  const byPkg = {};
  let totalBytes = 0;

  for (const f of files) {
    const name = String(f?.name || "");
    const size = Number(f?.metadata?.size ?? f?.size ?? 0) || 0;
    totalBytes += size;
    if (name.startsWith("aurora/")) {
      byPrefix.aurora.bytes += size;
      byPrefix.aurora.objects += 1;
      const pkgKey = name.split("/")[1] || "unknown";
      if (!byPkg[pkgKey]) byPkg[pkgKey] = { packageKey: pkgKey, bytes: 0, objects: 0 };
      byPkg[pkgKey].bytes += size;
      byPkg[pkgKey].objects += 1;
    } else if (name.startsWith("apks/")) {
      byPrefix.apks.bytes += size;
      byPrefix.apks.objects += 1;
    } else {
      byPrefix.other.bytes += size;
      byPrefix.other.objects += 1;
    }
  }

  const topPackages = Object.values(byPkg)
    .sort((a, b) => b.bytes - a.bytes)
    .slice(0, 12)
    .map((p) => ({
      packageKey: p.packageKey,
      packageNameGuess: p.packageKey.replace(/_/g, "."),
      bytes: p.bytes,
      mb: round(p.bytes / MB, 1),
      gb: round(p.bytes / GB, 3),
      objects: p.objects,
    }));

  return {
    totalBytes,
    totalObjects: files.length,
    prefixes: Object.entries(byPrefix).map(([prefix, info]) => ({
      prefix,
      bytes: info.bytes,
      gb: round(info.bytes / GB, 3),
      objects: info.objects,
    })),
    topPackages,
  };
}

/**
 * Resume las filas GraphQL de Cloudflare (R2 storage/ops y Workers invocations).
 */
function analyzeCloudflareAccount(accountData, windowInfo = getMonthWindow()) {
  if (!accountData || typeof accountData !== "object") {
    return {
      configured: false,
      r2StorageBytes: 0,
      r2Objects: 0,
      r2Buckets: [],
      r2OpsClassA: 0,
      r2OpsClassB: 0,
      r2OpsFree: 0,
      r2EgressBytes: 0,
      r2OpsDaily: [],
      workersRequestsMtd: 0,
      workersRequestsToday: 0,
      workersErrorsMtd: 0,
      workersCpuP50Ms: 0,
      workersCpuP99Ms: 0,
      workersByScript: [],
      workersDaily: [],
    };
  }

  // 1) R2 Storage: tomamos el dato más reciente por bucket
  const latestByBucket = new Map();
  for (const row of accountData.r2StorageAdaptiveGroups || []) {
    const b = row?.dimensions?.bucketName;
    const d = row?.dimensions?.date || "";
    if (!b) continue;
    const prev = latestByBucket.get(b);
    if (!prev || d >= prev.date) {
      const payload = Number(row?.max?.payloadSize || 0);
      const meta = Number(row?.max?.metadataSize || 0);
      const count = Number(row?.max?.objectCount || 0);
      latestByBucket.set(b, { bucketName: b, date: d, bytes: payload + meta, payloadSize: payload, metadataSize: meta, objectCount: count });
    }
  }
  const r2Buckets = Array.from(latestByBucket.values()).sort((a, b) => b.bytes - a.bytes);
  const r2StorageBytes = r2Buckets.reduce((acc, b) => acc + b.bytes, 0);
  const r2Objects = r2Buckets.reduce((acc, b) => acc + b.objectCount, 0);

  // 2) R2 Operations
  let r2OpsClassA = 0;
  let r2OpsClassB = 0;
  let r2OpsFree = 0;
  let r2EgressBytes = 0;
  const r2DailyMap = new Map();
  const r2BucketOpsMap = new Map();

  for (const row of accountData.r2OperationsAdaptiveGroups || []) {
    const action = row?.dimensions?.actionType || "";
    const bucket = row?.dimensions?.bucketName || "unknown";
    const date = row?.dimensions?.date || "";
    const reqs = Number(row?.sum?.requests || 0);
    const bytesOut = Number(row?.sum?.responseObjectSize || 0);
    const cls = classifyR2Action(action);

    r2EgressBytes += bytesOut;
    if (cls === "A") r2OpsClassA += reqs;
    else if (cls === "free") r2OpsFree += reqs;
    else r2OpsClassB += reqs;

    if (date) {
      const d = r2DailyMap.get(date) || { date, classA: 0, classB: 0, bytesOut: 0 };
      if (cls === "A") d.classA += reqs;
      else if (cls === "B") d.classB += reqs;
      d.bytesOut += bytesOut;
      r2DailyMap.set(date, d);
    }

    const bo = r2BucketOpsMap.get(bucket) || { bucketName: bucket, classA: 0, classB: 0, free: 0, bytesOut: 0 };
    if (cls === "A") bo.classA += reqs;
    else if (cls === "free") bo.free += reqs;
    else bo.classB += reqs;
    bo.bytesOut += bytesOut;
    r2BucketOpsMap.set(bucket, bo);
  }

  // 3) Workers invocations
  let workersRequestsMtd = 0;
  let workersRequestsToday = 0;
  let workersErrorsMtd = 0;
  let maxP99Us = 0;
  let maxP50Us = 0;
  const scriptMap = new Map();
  const workerDailyMap = new Map();

  for (const row of accountData.workersInvocationsAdaptive || []) {
    const script = row?.dimensions?.scriptName || "unknown";
    const date = row?.dimensions?.date || "";
    const reqs = Number(row?.sum?.requests || 0);
    const errs = Number(row?.sum?.errors || 0);
    const p50Us = Number(row?.quantiles?.cpuTimeP50 || 0);
    const p99Us = Number(row?.quantiles?.cpuTimeP99 || 0);

    workersRequestsMtd += reqs;
    workersErrorsMtd += errs;
    if (date === windowInfo.todayDate) workersRequestsToday += reqs;
    if (p50Us > maxP50Us) maxP50Us = p50Us;
    if (p99Us > maxP99Us) maxP99Us = p99Us;

    const sc = scriptMap.get(script) || {
      scriptName: script,
      requestsMtd: 0,
      requestsToday: 0,
      errorsMtd: 0,
      cpuP50Ms: 0,
      cpuP99Ms: 0,
    };
    sc.requestsMtd += reqs;
    if (date === windowInfo.todayDate) sc.requestsToday += reqs;
    sc.errorsMtd += errs;
    sc.cpuP50Ms = Math.max(sc.cpuP50Ms, round(p50Us / 1000, 2));
    sc.cpuP99Ms = Math.max(sc.cpuP99Ms, round(p99Us / 1000, 2));
    scriptMap.set(script, sc);

    if (date) {
      const wd = workerDailyMap.get(date) || { date, requests: 0, errors: 0 };
      wd.requests += reqs;
      wd.errors += errs;
      workerDailyMap.set(date, wd);
    }
  }

  return {
    configured: true,
    r2StorageBytes,
    r2Objects,
    r2Buckets: r2Buckets.map((b) => ({
      ...b,
      mb: round(b.bytes / MB, 1),
      ops: r2BucketOpsMap.get(b.bucketName) || { classA: 0, classB: 0, free: 0, bytesOut: 0 },
    })),
    r2OpsClassA,
    r2OpsClassB,
    r2OpsFree,
    r2EgressBytes,
    r2OpsDaily: Array.from(r2DailyMap.values()).sort((a, b) => a.date.localeCompare(b.date)),
    workersRequestsMtd,
    workersRequestsToday,
    workersErrorsMtd,
    workersCpuP50Ms: round(maxP50Us / 1000, 2),
    workersCpuP99Ms: round(maxP99Us / 1000, 2),
    workersByScript: Array.from(scriptMap.values()).sort((a, b) => b.requestsMtd - a.requestsMtd),
    workersDaily: Array.from(workerDailyMap.values()).sort((a, b) => a.date.localeCompare(b.date)),
  };
}

/**
 * Construye recomendaciones concretas basadas en los datos medidos.
 */
function buildRecommendations(report) {
  const recs = [];
  const hosting = report.quotas.find((q) => q.id === "hosting_storage");
  if (hosting && hosting.status === "over") {
    recs.push({
      severity: "over",
      target: "Firebase Hosting",
      title: `Hosting supera el tope gratuito (${hosting.pct}%) por versiones retenidas`,
      detail: `Tienes ${round(hosting.used / GB, 2)} GB usados frente a ${hosting.limitLabel}. Cada deploy conserva ~229 MB de APKs estáticos (wallpapers.apk 149 MiB, FoxMessages.apk 60 MiB) en versiones anteriores (${report.breakdown.hosting.versionsTotal || "?"} versiones listadas).`,
      actionTip:
        "Borra versiones históricas antiguas de Firebase Hosting (en Consola > Hosting > historial de versiones o vía API) y/o sirve APKs pesados solo desde R2 (ota.locksuite.download).",
    });
  }

  const gcs = report.quotas.find((q) => q.id === "gcs_storage");
  if (gcs && gcs.status === "over") {
    const topPkg = report.breakdown.gcs.topPackages?.[0];
    recs.push({
      severity: "over",
      target: "Cloud Storage",
      title: `Cloud Storage (store-apks) está en ${round(gcs.used / GB, 2)} GB vs ${gcs.limitLabel}`,
      detail: `Hay ${report.breakdown.gcs.totalObjects} objetos en el bucket${topPkg ? `; el paquete más pesado es ${topPkg.packageNameGuess} (${topPkg.gb} GB en ${topPkg.objects} archivos)` : ""}. Superar 5 GB genera cargo mensual por almacenamiento.`,
      actionTip:
        "Evalúa migrar el caché de la Tienda Play (`aurora/`) a Cloudflare R2 o limpiar variantes/paquetes sin uso para bajar por debajo de 5 GB.",
    });
  }

  const fnEgress = report.quotas.find((q) => q.id === "functions_egress");
  if (fnEgress && fnEgress.used > 0.5 * GB) {
    const topFn = report.breakdown.functions.services?.[0];
    recs.push({
      severity: fnEgress.status === "over" ? "warn" : "ok",
      target: "Cloud Functions / Run",
      title: `Tráfico saliente de contenedores: ${round(fnEgress.used / GB, 2)} GB acumulados en el mes`,
      detail: `${topFn ? `${topFn.service} genera el mayor volumen (${round(topFn.egressBytes / GB, 2)} GB y ${round(topFn.cpuVcpuSec, 0)} vCPU-s). ` : ""}Parte de este tráfico corresponde a subidas internas hacia GCS en us-central1 (sin costo de red intra-región) y otra parte a descargas externas desde Aurora/Play.`,
      actionTip:
        "Monitorea la frecuencia de auroraSyncCatalogScheduled (cada 12 h) y evita sincronizar variantes ABIs que no use ningún dispositivo.",
    });
  }

  const rtdbEgress = report.quotas.find((q) => q.id === "rtdb_egress");
  if (rtdbEgress && (rtdbEgress.status !== "ok" || (rtdbEgress.projectedPct || 0) >= 50)) {
    const devMB = round((report.breakdown.rtdb.nodes.find((n) => n.key === "devices")?.bytes || 0) / MB, 2);
    recs.push({
      severity: rtdbEgress.status === "over" ? "over" : "warn",
      target: "Realtime Database",
      title: `Descarga RTDB al ritmo de ${round((rtdbEgress.projected || 0) / GB, 2)} GB/mes (${rtdbEgress.projectedPct || 0}% de 10 GB)`,
      detail: `El nodo /devices pesa ${devMB} MB y se descarga completo cada vez que abres o recargas el panel web, además de las lecturas periódicas de despertarEquiposSilenciosos (cada 15 min).`,
      actionTip:
        "Dejar el panel abierto recargando menos veces y reducir campos grandes en /devices/apps o /deviceDiag mantiene el consumo debajo de 10 GB/mes.",
    });
  }

  const r2St = report.quotas.find((q) => q.id === "r2_storage");
  if (r2St && r2St.status !== "ok") {
    recs.push({
      severity: r2St.status,
      target: "Cloudflare R2",
      title: `Almacenamiento R2 al ${r2St.pct}% (${round(r2St.used / DEC_GB, 2)} / 10 GB)`,
      detail: "Recorta backups antiguos en locksuite-backups si te acercas al tope gratuito de 10 GB.",
      actionTip: "Revisa la retención en tools/backup_locksuite.py.",
    });
  }

  const sched = report.quotas.find((q) => q.id === "scheduler_jobs");
  if (sched && sched.used >= sched.limit) {
    recs.push({
      severity: sched.used > sched.limit ? "over" : "warn",
      target: "Cloud Scheduler",
      title: `Cloud Scheduler usando ${sched.used} de ${sched.limit} jobs gratuitos`,
      detail: "Si creás un 4.º cron programado en GCP cobrará $0.10 USD/mes.",
      actionTip: "Agrupá tareas periódicas en los cron existentes si necesitás nuevas rutinas.",
    });
  }

  return recs;
}

async function getCloudPlatformAccessToken({ adminApp, authFallback } = {}) {
  // 1) Intentamos google-auth-library con scope cloud-platform (necesario en Cloud Run y local)
  if (!authFallback) {
    try {
      const { GoogleAuth } = require("google-auth-library");
      const auth = new GoogleAuth({ scopes: ["https://www.googleapis.com/auth/cloud-platform"] });
      const client = await auth.getClient();
      const res = await client.getAccessToken();
      if (res && res.token) return res.token;
    } catch (_) {
      // Continuamos al fallback de firebase-admin si no está google-auth-library o falla
    }
  }
  const cred = adminApp && adminApp.options && adminApp.options.credential;
  if (cred && typeof cred.getAccessToken === "function") {
    const tok = await cred.getAccessToken();
    if (tok && tok.access_token) return tok.access_token;
  }
  throw new Error("No se pudo obtener token OAuth2 para consultar métricas de Google Cloud.");
}

async function queryMonitoringSeries(fetchImpl, token, projectId, spec) {
  const url = new URL(`https://monitoring.googleapis.com/v3/projects/${encodeURIComponent(projectId)}/timeSeries`);
  url.searchParams.set("filter", spec.filter);
  url.searchParams.set("interval.startTime", spec.startTime);
  url.searchParams.set("interval.endTime", spec.endTime);
  if (spec.alignmentPeriod) url.searchParams.set("aggregation.alignmentPeriod", spec.alignmentPeriod);
  if (spec.perSeriesAligner) url.searchParams.set("aggregation.perSeriesAligner", spec.perSeriesAligner);
  if (spec.crossSeriesReducer) url.searchParams.set("aggregation.crossSeriesReducer", spec.crossSeriesReducer);
  for (const g of spec.groupByFields || []) {
    url.searchParams.append("aggregation.groupByFields", g);
  }

  const allSeries = [];
  let pageToken = "";
  let pages = 0;
  do {
    if (pageToken) url.searchParams.set("pageToken", pageToken);
    const data = await fetchJsonWithTimeout(fetchImpl, url.toString(), {
      headers: { Authorization: `Bearer ${token}` },
      timeoutMs: 12000,
    });
    if (Array.isArray(data.timeSeries)) allSeries.push(...data.timeSeries);
    pageToken = data.nextPageToken || "";
    pages += 1;
  } while (pageToken && pages < 5);

  return allSeries;
}

async function fetchJsonWithTimeout(fetchImpl, url, options = {}) {
  const maxRetries = options.retries ?? 1;
  let lastErr;
  for (let attempt = 0; attempt <= maxRetries; attempt++) {
    try {
      const resp = await fetchImpl(url, {
        ...options,
        signal: AbortSignal.timeout(options.timeoutMs || 10000),
      });
      let json = {};
      if (typeof resp.text === "function") {
        const text = await resp.text();
        try {
          json = text ? JSON.parse(text) : {};
        } catch (_) {
          json = { raw: text };
        }
      } else if (typeof resp.json === "function") {
        json = (await resp.json()) || {};
      }
      if (!resp.ok) {
        const err = new Error(`HTTP ${resp.status} (${url}): ${json?.error?.message || resp.statusText}`);
        err.status = resp.status;
        throw err;
      }
      return json;
    } catch (e) {
      lastErr = e;
      const transient = !e.status || e.status >= 500 || e.status === 429;
      if (attempt < maxRetries && transient) {
        await new Promise((r) => setTimeout(r, 250));
        continue;
      }
      throw e;
    }
  }
  throw lastErr;
}

async function fetchHostingStats(fetchImpl, token, siteId) {
  const versions = [];
  let pageToken = "";
  let truncated = false;

  const releasesPromise = fetchJsonWithTimeout(
    fetchImpl,
    `https://firebasehosting.googleapis.com/v1beta1/sites/${encodeURIComponent(siteId)}/releases?pageSize=1`,
    { headers: { Authorization: `Bearer ${token}` }, timeoutMs: 7000 }
  ).catch(() => null);

  for (let i = 0; i < 2; i++) {
    const u = new URL(`https://firebasehosting.googleapis.com/v1beta1/sites/${encodeURIComponent(siteId)}/versions`);
    u.searchParams.set("pageSize", "100");
    if (pageToken) u.searchParams.set("pageToken", pageToken);
    const j = await fetchJsonWithTimeout(fetchImpl, u.toString(), {
      headers: { Authorization: `Bearer ${token}` },
      timeoutMs: 7000,
    });
    if (Array.isArray(j.versions)) versions.push(...j.versions);
    if (!j.nextPageToken) break;
    pageToken = j.nextPageToken;
    if (i === 1) truncated = true;
  }

  const byStatus = {};
  let activeVersionsCount = 0;
  let activeVersionBytes = 0;
  for (const v of versions) {
    const st = v.status || "UNKNOWN";
    byStatus[st] = (byStatus[st] || 0) + 1;
    if (st !== "DELETED") {
      activeVersionsCount += 1;
      activeVersionBytes += Number(v.versionBytes || 0) || 0;
    }
  }

  let latestReleaseTime = null;
  let latestVersionFileCount = null;
  const rel = await releasesPromise;
  const first = rel && Array.isArray(rel.releases) ? rel.releases[0] : null;
  if (first) {
    latestReleaseTime = first.releaseTime || null;
    latestVersionFileCount = Number(first.version?.fileCount || 0) || null;
  }

  return {
    versionsCounted: activeVersionsCount,
    versionsListedTotal: versions.length,
    versionsTruncated: truncated,
    activeVersionBytes,
    byStatus,
    latestReleaseTime,
    latestVersionFileCount,
  };
}

async function fetchSchedulerJobs(fetchImpl, token, projectId, region) {
  const u = `https://cloudscheduler.googleapis.com/v1/projects/${encodeURIComponent(projectId)}/locations/${encodeURIComponent(region)}/jobs`;
  const j = await fetchJsonWithTimeout(fetchImpl, u, {
    headers: { Authorization: `Bearer ${token}` },
  });
  const jobs = Array.isArray(j.jobs) ? j.jobs : [];
  return jobs.map((job) => ({
    name: String(job.name || "").split("/").pop(),
    schedule: job.schedule || "",
    state: job.state || "",
    timeZone: job.timeZone || "",
    lastAttemptTime: job.status?.lastAttemptTime || job.lastAttemptTime || null,
  }));
}

async function fetchArtifactRegistryStats(fetchImpl, token, projectId, region) {
  const u = `https://artifactregistry.googleapis.com/v1/projects/${encodeURIComponent(projectId)}/locations/${encodeURIComponent(region)}/repositories`;
  const j = await fetchJsonWithTimeout(fetchImpl, u, {
    headers: { Authorization: `Bearer ${token}` },
  });
  const repos = Array.isArray(j.repositories) ? j.repositories : [];
  let totalBytes = 0;
  const list = repos.map((r) => {
    const bytes = Number(r.sizeBytes || 0) || 0;
    totalBytes += bytes;
    return {
      name: String(r.name || "").split("/").pop(),
      format: r.format || "",
      sizeBytes: bytes,
      mb: round(bytes / MB, 1),
    };
  });
  return { totalBytes, repositories: list };
}

async function fetchAuthUserSummary(auth) {
  let total = 0;
  let anonymous = 0;
  let named = 0;
  let pageToken = undefined;
  let pages = 0;
  do {
    const res = await auth.listUsers(1000, pageToken);
    for (const u of res.users || []) {
      total += 1;
      if (Array.isArray(u.providerData) && u.providerData.length > 0) named += 1;
      else anonymous += 1;
    }
    pageToken = res.pageToken;
    pages += 1;
  } while (pageToken && pages < 10);
  return { total, anonymous, named };
}

async function fetchCloudflareAnalytics(fetchImpl, cfSecret, windowInfo) {
  const accountId = String(cfSecret?.accountId || "").trim();
  const apiToken = String(cfSecret?.apiToken || "").trim();
  if (!accountId || !apiToken) return null;

  const query = `query($acc: String!, $d0: Date!, $d1: Date!, $t0: Time!, $t1: Time!) {
    viewer {
      accounts(filter: {accountTag: $acc}) {
        workersInvocationsAdaptive(limit: 500, filter: {datetime_geq: $t0, datetime_leq: $t1}) {
          sum { requests errors subrequests }
          quantiles { cpuTimeP50 cpuTimeP99 }
          dimensions { scriptName date }
        }
        r2OperationsAdaptiveGroups(limit: 500, filter: {datetime_geq: $t0, datetime_leq: $t1}) {
          sum { requests responseObjectSize }
          dimensions { actionType bucketName date }
        }
        r2StorageAdaptiveGroups(limit: 150, filter: {date_geq: $d0, date_leq: $d1}) {
          max { payloadSize metadataSize objectCount }
          dimensions { bucketName date }
        }
      }
    }
  }`;

  const data = await fetchJsonWithTimeout(fetchImpl, "https://api.cloudflare.com/client/v4/graphql", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${apiToken}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({
      query,
      variables: {
        acc: accountId,
        d0: windowInfo.monthStartDate,
        d1: windowInfo.todayDate,
        t0: `${windowInfo.monthStartDate}T00:00:00Z`,
        t1: windowInfo.nowIso,
      },
    }),
    timeoutMs: 12000,
  });

  if (Array.isArray(data.errors) && data.errors.length > 0) {
    throw new Error(`Cloudflare GraphQL: ${data.errors[0]?.message || "Error de consulta"}`);
  }
  const acc = data?.data?.viewer?.accounts?.[0];
  if (!acc) throw new Error("La cuenta Cloudflare indicada no devolvió resultados (revisa Account ID y permisos Analytics Read).");
  return acc;
}

async function verifyCloudflareToken(fetchImpl, accountId, apiToken) {
  const query = `query($acc: String!) {
    viewer {
      accounts(filter: {accountTag: $acc}) {
        accountTag
      }
    }
  }`;
  const data = await fetchJsonWithTimeout(fetchImpl, "https://api.cloudflare.com/client/v4/graphql", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${apiToken}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ query, variables: { acc: accountId } }),
    timeoutMs: 10000,
  });
  if (Array.isArray(data.errors) && data.errors.length > 0) {
    throw new Error(data.errors[0]?.message || "Token inválido para GraphQL");
  }
  const acc = data?.data?.viewer?.accounts?.[0];
  if (!acc) throw new Error("Account ID no encontrado o sin permiso Analytics:Read.");
  return true;
}

function maskAccountId(accountId) {
  const s = String(accountId || "").trim();
  if (!s) return "";
  if (s.length <= 8) return s.slice(0, 2) + "***";
  return `${s.slice(0, 4)}...${s.slice(-4)}`;
}

async function readNonSecretRtdbNodes(db) {
  // Evitamos leer nodos sensibles (`serverSecrets`, `deviceSecrets`, `adminMeta`) por privacidad.
  // Leemos primero las claves raíz o nodos conocidos en paralelo.
  const knownKeys = [
    "devices",
    "deviceApps",
    "deviceDiag",
    "auroraStore",
    "commandLog",
    "globalSettings",
    "storeApps",
    "groups",
    "presets",
    "deviceSyncLimits",
    "appRequests",
  ];
  const entries = await Promise.all(
    knownKeys.map(async (k) => {
      try {
        const snap = await db.ref(k).once("value");
        return [k, snap.val()];
      } catch (_) {
        return [k, null];
      }
    })
  );
  const out = {};
  for (const [k, v] of entries) {
    if (v !== null && v !== undefined) out[k] = v;
  }
  return out;
}

let memoryCache = {
  expiresAt: 0,
  report: null,
};

function clearMemoryCache() {
  memoryCache = { expiresAt: 0, report: null };
}

/**
 * Recolecta el reporte completo de uso y límites.
 */
async function collectUsageReport(opts = {}) {
  const nowMs = typeof opts.nowMs === "number" ? opts.nowMs : Date.now();
  const forceRefresh = Boolean(opts.forceRefresh);
  const db = opts.db;
  const auth = opts.auth;
  const bucket = opts.bucket;
  const adminApp = opts.adminApp;
  const fetchImpl = opts.fetchImpl || global.fetch;
  const projectId = opts.projectId || PROJECT_ID_DEFAULT;
  const region = opts.region || REGION_DEFAULT;
  const hostingSiteId = opts.hostingSiteId || HOSTING_SITE_DEFAULT;

  if (!forceRefresh && memoryCache.report && memoryCache.expiresAt > nowMs) {
    return { ...memoryCache.report, cached: true, cacheSource: "memory" };
  }

  // Intentamos leer caché persistido en RTDB antes de re-escanear GCP + RTDB completo.
  if (!forceRefresh && db) {
    try {
      const cacheSnap = await db.ref(RTDB_CACHE_PATH).once("value");
      const cached = cacheSnap.val();
      if (
        cached &&
        cached.generatedAt &&
        nowMs - Number(cached.generatedAt) < CACHE_TTL_MS &&
        cached.report
      ) {
        memoryCache = {
          expiresAt: Number(cached.generatedAt) + CACHE_TTL_MS,
          report: cached.report,
        };
        return { ...cached.report, cached: true, cacheSource: "rtdb" };
      }
    } catch (_) {}
  }

  const windowInfo = getMonthWindow(nowMs);
  const start14dIso = new Date(nowMs - 14 * 86400000).toISOString();
  const start48hIso = new Date(nowMs - 48 * 3600000).toISOString();
  const start24hIso = new Date(nowMs - 24 * 3600000).toISOString();

  const errors = [];
  const token = opts.accessTokenProvider
    ? await opts.accessTokenProvider()
    : await getCloudPlatformAccessToken({ adminApp });

  // Leemos secreto de Cloudflare de forma separada y sin exponer el token en la respuesta.
  let cfSecret = opts.cfConfig || null;
  if (!cfSecret && db) {
    try {
      const secSnap = await db.ref(CF_SECRET_PATH).once("value");
      cfSecret = secSnap.val();
    } catch (_) {}
  }

  const monSpecs = {
    rtdb_storage: {
      filter: 'metric.type="firebasedatabase.googleapis.com/storage/total_bytes"',
      startTime: start48hIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "3600s",
      perSeriesAligner: "ALIGN_MEAN",
      crossSeriesReducer: "REDUCE_NONE",
    },
    rtdb_sent: {
      filter: 'metric.type="firebasedatabase.googleapis.com/network/sent_bytes_count"',
      startTime: windowInfo.monthStartIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_SUM",
      crossSeriesReducer: "REDUCE_SUM",
    },
    rtdb_sent_14d: {
      filter: 'metric.type="firebasedatabase.googleapis.com/network/sent_bytes_count"',
      startTime: start14dIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_SUM",
      crossSeriesReducer: "REDUCE_SUM",
    },
    rtdb_conns: {
      filter: 'metric.type="firebasedatabase.googleapis.com/network/active_connections"',
      startTime: start24hIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "3600s",
      perSeriesAligner: "ALIGN_MAX",
      crossSeriesReducer: "REDUCE_MAX",
    },
    rtdb_hits: {
      filter: 'metric.type="firebasedatabase.googleapis.com/network/api_hits_count"',
      startTime: windowInfo.monthStartIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_SUM",
      crossSeriesReducer: "REDUCE_SUM",
      groupByFields: ["metric.labels.type"],
    },
    hosting_storage: {
      filter: 'metric.type="firebasehosting.googleapis.com/storage/total_bytes"',
      startTime: start48hIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "3600s",
      perSeriesAligner: "ALIGN_MEAN",
      crossSeriesReducer: "REDUCE_NONE",
    },
    hosting_egress: {
      filter: 'metric.type="firebasehosting.googleapis.com/network/sent_bytes_count"',
      startTime: windowInfo.monthStartIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_SUM",
      crossSeriesReducer: "REDUCE_SUM",
      groupByFields: ["resource.labels.domain_name"],
    },
    run_requests: {
      filter: 'metric.type="run.googleapis.com/request_count"',
      startTime: windowInfo.monthStartIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_SUM",
      crossSeriesReducer: "REDUCE_SUM",
      groupByFields: ["resource.labels.service_name"],
    },
    run_requests_14d: {
      filter: 'metric.type="run.googleapis.com/request_count"',
      startTime: start14dIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_SUM",
      crossSeriesReducer: "REDUCE_SUM",
    },
    run_egress: {
      filter: 'metric.type="run.googleapis.com/container/network/sent_bytes_count"',
      startTime: windowInfo.monthStartIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_SUM",
      crossSeriesReducer: "REDUCE_SUM",
      groupByFields: ["resource.labels.service_name"],
    },
    run_egress_14d: {
      filter: 'metric.type="run.googleapis.com/container/network/sent_bytes_count"',
      startTime: start14dIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_SUM",
      crossSeriesReducer: "REDUCE_SUM",
    },
    run_cpu: {
      filter: 'metric.type="run.googleapis.com/container/cpu/allocation_time"',
      startTime: windowInfo.monthStartIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_SUM",
      crossSeriesReducer: "REDUCE_SUM",
      groupByFields: ["resource.labels.service_name"],
    },
    run_mem: {
      filter: 'metric.type="run.googleapis.com/container/memory/allocation_time"',
      startTime: windowInfo.monthStartIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_SUM",
      crossSeriesReducer: "REDUCE_SUM",
      groupByFields: ["resource.labels.service_name"],
    },
    gcs_storage: {
      filter: 'metric.type="storage.googleapis.com/storage/total_bytes"',
      startTime: start48hIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_MEAN",
      crossSeriesReducer: "REDUCE_NONE",
      groupByFields: ["resource.labels.bucket_name"],
    },
    gcs_egress: {
      filter: 'metric.type="storage.googleapis.com/network/sent_bytes_count"',
      startTime: windowInfo.monthStartIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_SUM",
      crossSeriesReducer: "REDUCE_SUM",
      groupByFields: ["resource.labels.bucket_name"],
    },
    gcs_ops: {
      filter: 'metric.type="storage.googleapis.com/api/request_count"',
      startTime: windowInfo.monthStartIso,
      endTime: windowInfo.nowIso,
      alignmentPeriod: "86400s",
      perSeriesAligner: "ALIGN_SUM",
      crossSeriesReducer: "REDUCE_SUM",
      groupByFields: ["resource.labels.bucket_name", "metric.labels.method"],
    },
  };

  const monKeys = Object.keys(monSpecs);
  const [
    monResults,
    hostingRes,
    schedulerRes,
    arRes,
    authRes,
    rtdbRes,
    gcsFilesRes,
    cfRes,
  ] = await Promise.all([
    Promise.allSettled(monKeys.map((k) => queryMonitoringSeries(fetchImpl, token, projectId, monSpecs[k]))),
    fetchHostingStats(fetchImpl, token, hostingSiteId).catch((e) => ({ error: e.message })),
    fetchSchedulerJobs(fetchImpl, token, projectId, region).catch((e) => ({ error: e.message })),
    fetchArtifactRegistryStats(fetchImpl, token, projectId, region).catch((e) => ({ error: e.message })),
    auth ? fetchAuthUserSummary(auth).catch((e) => ({ error: e.message })) : Promise.resolve({ total: 0, anonymous: 0, named: 0 }),
    db ? readNonSecretRtdbNodes(db).catch((e) => ({ error: e.message })) : Promise.resolve({}),
    bucket ? bucket.getFiles().then(([files]) => files).catch((e) => ({ error: e.message })) : Promise.resolve([]),
    cfSecret?.accountId && cfSecret?.apiToken
      ? fetchCloudflareAnalytics(fetchImpl, cfSecret, windowInfo).catch((e) => ({ error: e.message }))
      : Promise.resolve(null),
  ]);

  const mon = {};
  monKeys.forEach((k, idx) => {
    const r = monResults[idx];
    if (r.status === "fulfilled") mon[k] = r.value;
    else {
      mon[k] = [];
      errors.push(`${k}: ${r.reason?.message || r.reason}`);
    }
  });

  if (hostingRes?.error) errors.push(`hostingApi: ${hostingRes.error}`);
  if (schedulerRes?.error) errors.push(`schedulerApi: ${schedulerRes.error}`);
  if (arRes?.error) errors.push(`artifactRegistry: ${arRes.error}`);
  if (authRes?.error) errors.push(`firebaseAuth: ${authRes.error}`);
  if (rtdbRes?.error) errors.push(`rtdbNodes: ${rtdbRes.error}`);
  if (gcsFilesRes?.error) errors.push(`gcsBucket: ${gcsFilesRes.error}`);
  if (cfRes?.error) errors.push(`cloudflare: ${cfRes.error}`);

  // --- Agregaciones GCP Monitoring ---
  const rtdbStorageAgg = aggregateMonitoringSeries(mon.rtdb_storage);
  const rtdbSentAgg = aggregateMonitoringSeries(mon.rtdb_sent);
  const rtdbSent14dAgg = aggregateMonitoringSeries(mon.rtdb_sent_14d);
  const rtdbConnsAgg = aggregateMonitoringSeries(mon.rtdb_conns);
  const rtdbHitsAgg = aggregateMonitoringSeries(mon.rtdb_hits, { labelKey: "metric.type" });

  const rtdbSentMtd = rtdbSentAgg.totalSum;

  const hostingStorageAgg = aggregateMonitoringSeries(mon.hosting_storage);
  const hostingEgressAgg = aggregateMonitoringSeries(mon.hosting_egress, { labelKey: "resource.domain_name" });
  const hostingEgressMtd = hostingEgressAgg.totalSum;

  const runReqAgg = aggregateMonitoringSeries(mon.run_requests, { labelKey: "resource.service_name" });
  const runReq14dAgg = aggregateMonitoringSeries(mon.run_requests_14d);
  const runEgressAgg = aggregateMonitoringSeries(mon.run_egress, { labelKey: "resource.service_name" });
  const runEgress14dAgg = aggregateMonitoringSeries(mon.run_egress_14d);
  const runCpuAgg = aggregateMonitoringSeries(mon.run_cpu, { labelKey: "resource.service_name" });
  const runMemAgg = aggregateMonitoringSeries(mon.run_mem, { labelKey: "resource.service_name" });

  const runServicesSet = new Set([
    ...Object.keys(runReqAgg.breakdown),
    ...Object.keys(runEgressAgg.breakdown),
    ...Object.keys(runCpuAgg.breakdown),
    ...Object.keys(runMemAgg.breakdown),
  ]);
  const functionsBreakdown = Array.from(runServicesSet)
    .map((svc) => {
      const reqsMtd = runReqAgg.breakdown[svc]?.sum || 0;
      const egressMtd = runEgressAgg.breakdown[svc]?.sum || 0;
      const cpuMtd = runCpuAgg.breakdown[svc]?.sum || 0;
      const memMtd = runMemAgg.breakdown[svc]?.sum || 0;
      return {
        service: svc,
        requestsMtd: Math.round(reqsMtd),
        egressBytes: Math.round(egressMtd),
        egressMb: round(egressMtd / MB, 2),
        cpuVcpuSec: round(cpuMtd, 1),
        memGibSec: round(memMtd, 1),
      };
    })
    .sort((a, b) => b.egressBytes - a.egressBytes || b.cpuVcpuSec - a.cpuVcpuSec);

  const fnReqsMtdTotal = functionsBreakdown.reduce((a, s) => a + s.requestsMtd, 0);
  const fnEgressMtdTotal = functionsBreakdown.reduce((a, s) => a + s.egressBytes, 0);
  const fnCpuMtdTotal = functionsBreakdown.reduce((a, s) => a + s.cpuVcpuSec, 0);
  const fnMemMtdTotal = functionsBreakdown.reduce((a, s) => a + s.memGibSec, 0);

  const gcsStorageAgg = aggregateMonitoringSeries(mon.gcs_storage, { labelKey: "resource.bucket_name" });
  const gcsEgressAgg = aggregateMonitoringSeries(mon.gcs_egress, { labelKey: "resource.bucket_name" });
  const gcsOpsAgg = aggregateMonitoringSeries(mon.gcs_ops, { labelKey: "metric.method" });

  // Always Free de GCS aplica al billing account en regiones US (us-central1): sumamos todos los buckets en us-central1.
  const gcsStorageByBucket = Object.entries(gcsStorageAgg.breakdown)
    .map(([b, v]) => ({ bucketName: b, bytes: Math.round(v.latest), gb: round(v.latest / GB, 3) }))
    .sort((a, b) => b.bytes - a.bytes);
  const gcsStorageMonTotal = gcsStorageByBucket.reduce((a, b) => a + b.bytes, 0);

  const gcsEgressMtd = gcsEgressAgg.totalSum;

  let gcsOpsA = 0;
  let gcsOpsB = 0;
  let gcsOpsFree = 0;
  const gcsOpsMethods = [];
  for (const [method, info] of Object.entries(gcsOpsAgg.breakdown)) {
    const count = Math.round(info.sum || 0);
    const cls = classifyGcsMethod(method);
    if (cls === "A") gcsOpsA += count;
    else if (cls === "free") gcsOpsFree += count;
    else gcsOpsB += count;
    gcsOpsMethods.push({ method, class: cls, count });
  }
  gcsOpsMethods.sort((a, b) => b.count - a.count);

  const gcsFilesAnalysis = Array.isArray(gcsFilesRes) ? analyzeGcsFiles(gcsFilesRes) : analyzeGcsFiles([]);
  const liveBucketName = (bucket && bucket.name) || "locksuite-nueva-store-apks";
  let gcsEffectiveStorageBytes = gcsStorageMonTotal;
  if (Array.isArray(gcsFilesRes) && bucket) {
    const otherBucketsBytes = gcsStorageByBucket
      .filter((b) => b.bucketName !== liveBucketName)
      .reduce((a, b) => a + b.bytes, 0);
    gcsEffectiveStorageBytes = gcsFilesAnalysis.totalBytes + otherBucketsBytes;
    const idx = gcsStorageByBucket.findIndex((b) => b.bucketName === liveBucketName);
    const liveEntry = { bucketName: liveBucketName, bytes: gcsFilesAnalysis.totalBytes, gb: round(gcsFilesAnalysis.totalBytes / GB, 3) };
    if (idx >= 0) gcsStorageByBucket[idx] = liveEntry;
    else if (gcsFilesAnalysis.totalBytes > 0) gcsStorageByBucket.unshift(liveEntry);
    gcsStorageByBucket.sort((a, b) => b.bytes - a.bytes);
  }

  const effectiveHostingStorageBytes =
    hostingRes && !hostingRes.error && Number(hostingRes.activeVersionBytes || 0) > 0
      ? Number(hostingRes.activeVersionBytes)
      : hostingStorageAgg.latestTotal;

  const rtdbNodesObj = rtdbRes && !rtdbRes.error ? rtdbRes : {};
  const rtdbAnalysis = analyzeRtdbSizes(rtdbNodesObj);

  // Max conexiones en últimas 24h
  let rtdbMaxConns24h = 0;
  let rtdbLatestConns = 0;
  for (const ts of mon.rtdb_conns || []) {
    for (const p of ts.points || []) {
      const v = extractPointValue(p);
      if (v > rtdbMaxConns24h) rtdbMaxConns24h = v;
    }
    if (ts.points && ts.points[0]) rtdbLatestConns = extractPointValue(ts.points[0]);
  }

  const schedulerJobs = Array.isArray(schedulerRes) ? schedulerRes : [];
  const arBytes = arRes && !arRes.error ? arRes.totalBytes : 0;
  const cfAnalysis = analyzeCloudflareAccount(cfRes && !cfRes.error ? cfRes : null, windowInfo);

  // --- Cuotas consolidadas ---
  const quotas = [
    buildQuotaItem(FREE_LIMITS.rtdb_storage, rtdbStorageAgg.latestTotal || rtdbAnalysis.measuredBytes, {}, windowInfo),
    buildQuotaItem(FREE_LIMITS.rtdb_egress, rtdbSentMtd, { dailySeries: rtdbSent14dAgg.daily }, windowInfo),
    buildQuotaItem(FREE_LIMITS.rtdb_connections, Math.round(rtdbMaxConns24h), { latest: Math.round(rtdbLatestConns) }, windowInfo),
    buildQuotaItem(FREE_LIMITS.hosting_storage, effectiveHostingStorageBytes, {}, windowInfo),
    buildQuotaItem(FREE_LIMITS.hosting_egress, hostingEgressMtd, { dailySeries: hostingEgressAgg.daily }, windowInfo),
    buildQuotaItem(FREE_LIMITS.gcs_storage, gcsEffectiveStorageBytes, {}, windowInfo),
    buildQuotaItem(FREE_LIMITS.gcs_ops_a, gcsOpsA, {}, windowInfo),
    buildQuotaItem(FREE_LIMITS.gcs_ops_b, gcsOpsB, {}, windowInfo),
    buildQuotaItem(FREE_LIMITS.gcs_egress, gcsEgressMtd, { dailySeries: gcsEgressAgg.daily }, windowInfo),
    buildQuotaItem(FREE_LIMITS.functions_requests, fnReqsMtdTotal, { dailySeries: runReq14dAgg.daily }, windowInfo),
    buildQuotaItem(FREE_LIMITS.functions_cpu, fnCpuMtdTotal, {}, windowInfo),
    buildQuotaItem(FREE_LIMITS.functions_memory, fnMemMtdTotal, {}, windowInfo),
    buildQuotaItem(FREE_LIMITS.functions_egress, fnEgressMtdTotal, { dailySeries: runEgress14dAgg.daily }, windowInfo),
    buildQuotaItem(FREE_LIMITS.auth_users, authRes && !authRes.error ? authRes.total : 0, {}, windowInfo),
    buildQuotaItem(FREE_LIMITS.scheduler_jobs, schedulerJobs.length, {}, windowInfo),
    buildQuotaItem(FREE_LIMITS.artifact_registry, arBytes, {}, windowInfo),
  ];

  if (cfAnalysis.configured) {
    quotas.push(
      buildQuotaItem(FREE_LIMITS.r2_storage, cfAnalysis.r2StorageBytes, {}, windowInfo),
      buildQuotaItem(FREE_LIMITS.r2_ops_a, cfAnalysis.r2OpsClassA, {}, windowInfo),
      buildQuotaItem(FREE_LIMITS.r2_ops_b, cfAnalysis.r2OpsClassB, {}, windowInfo),
      buildQuotaItem(
        FREE_LIMITS.workers_requests_today,
        cfAnalysis.workersRequestsToday,
        { dailySeries: cfAnalysis.workersDaily },
        windowInfo
      ),
      buildQuotaItem(
        FREE_LIMITS.workers_cpu_p99,
        cfAnalysis.workersCpuP99Ms,
        { p50Ms: cfAnalysis.workersCpuP50Ms },
        windowInfo
      )
    );
  }

  // Estado interno Aurora & límites por dispositivo
  const auroraMeta = rtdbNodesObj.auroraStore?.meta || {};
  const deviceSyncLimits = rtdbNodesObj.deviceSyncLimits || {};
  const auroraAppsCount = Object.keys(rtdbNodesObj.auroraStore?.packages || {}).length;
  const activeSyncBuckets = Object.keys(deviceSyncLimits).length;

  const rtdbHitsMtd = Object.entries(rtdbHitsAgg.breakdown)
    .map(([type, v]) => ({ type, count: Math.round(v.sum || 0) }))
    .sort((a, b) => b.count - a.count);

  const overallCounts = {
    over: quotas.filter((q) => q.status === "over").length,
    warn: quotas.filter((q) => q.status === "warn").length,
    ok: quotas.filter((q) => q.status === "ok").length,
  };

  const report = {
    generatedAt: nowMs,
    generatedIso: windowInfo.nowIso,
    plan: "Blaze (Pay-as-you-go)",
    projectId,
    region,
    window: windowInfo,
    cached: false,
    cacheTtlMinutes: Math.round(CACHE_TTL_MS / 60000),
    overallCounts,
    quotas,
    trends: {
      rtdbEgressDaily: rtdbSent14dAgg.daily,
      runEgressDaily: runEgress14dAgg.daily,
      runRequestsDaily: runReq14dAgg.daily,
      hostingEgressDaily: hostingEgressAgg.daily,
      workersRequestsDaily: cfAnalysis.workersDaily,
      r2OpsDaily: cfAnalysis.r2OpsDaily,
    },
    breakdown: {
      rtdb: {
        ...rtdbAnalysis,
        hitsMtd: rtdbHitsMtd,
        hitsTotalMtd: rtdbHitsMtd.reduce((a, x) => a + x.count, 0),
        maxConnections24h: Math.round(rtdbMaxConns24h),
        latestConnections: Math.round(rtdbLatestConns),
      },
      functions: {
        services: functionsBreakdown,
        schedulerJobs,
        artifactRegistry: arRes && !arRes.error ? arRes : { totalBytes: 0, repositories: [] },
      },
      gcs: {
        ...gcsFilesAnalysis,
        bucketsMonitoring: gcsStorageByBucket,
        opsMethods: gcsOpsMethods,
        opsFree: gcsOpsFree,
      },
      hosting: {
        storageBytes: Math.round(effectiveHostingStorageBytes || 0),
        monitoringStorageBytes: Math.round(hostingStorageAgg.latestTotal || 0),
        egressBytesMtd: Math.round(hostingEgressMtd),
        domains: Object.entries(hostingEgressAgg.breakdown).map(([domain, v]) => ({
          domain,
          bytesMtd: Math.round(v.sum || 0),
        })),
        versionsCounted: hostingRes && !hostingRes.error ? hostingRes.versionsCounted : null,
        versionsTruncated: Boolean(hostingRes && hostingRes.versionsTruncated),
        versionsByStatus: hostingRes && !hostingRes.error ? hostingRes.byStatus : {},
        latestReleaseTime: hostingRes && !hostingRes.error ? hostingRes.latestReleaseTime : null,
        latestVersionFileCount: hostingRes && !hostingRes.error ? hostingRes.latestVersionFileCount : null,
      },
      auth: authRes && !authRes.error ? authRes : { total: 0, anonymous: 0, named: 0 },
      cloudflare: cfAnalysis,
      auroraAndDeviceLimits: {
        catalogPackagesCount: auroraAppsCount,
        lastAutoSyncAt: auroraMeta.lastAutoSyncAt || null,
        lastAutoSummary: auroraMeta.lastAutoSummary || null,
        cronAuroraMaxPerRun: 10,
        deviceSyncMaxPerHour: 6,
        deviceSearchMaxPerHour: 15,
        activeDeviceSyncBuckets: activeSyncBuckets,
      },
    },
    cloudflareConfig: {
      configured: Boolean(cfSecret?.accountId && cfSecret?.apiToken),
      accountIdMasked: maskAccountId(cfSecret?.accountId),
      source: opts.cfConfig ? "injected" : cfSecret?.accountId ? "rtdb_secret" : "none",
    },
    errors,
  };

  report.recommendations = buildRecommendations(report);

  memoryCache = {
    expiresAt: nowMs + CACHE_TTL_MS,
    report,
  };

  if (db) {
    try {
      await db.ref(RTDB_CACHE_PATH).set({
        generatedAt: nowMs,
        report,
      });
    } catch (_) {}
  }

  return report;
}

module.exports = {
  FREE_LIMITS,
  CACHE_TTL_MS,
  RTDB_CACHE_PATH,
  CF_SECRET_PATH,
  classifyR2Action,
  classifyGcsMethod,
  getMonthWindow,
  buildQuotaItem,
  aggregateMonitoringSeries,
  analyzeRtdbSizes,
  analyzeGcsFiles,
  analyzeCloudflareAccount,
  buildRecommendations,
  verifyCloudflareToken,
  maskAccountId,
  collectUsageReport,
  clearMemoryCache,
};
