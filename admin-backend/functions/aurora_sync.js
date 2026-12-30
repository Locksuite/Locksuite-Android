"use strict";

/**
 * Orquestador multi-fuente de sincronización de Tienda LockSuite:
 *   Prioridad de descarga: APKPure -> F-Droid -> Aptoide (validado) -> Aurora (Google Play FDFE)
 *
 *   - Inspecciona todo paquete descargado (.apk o .xapk/.apks) en apk_inspect_node.js:
 *     verifica packageName, versionCode real, ABIs reales (nunca etiqueta arm64-only como universal),
 *     re-empaqueta splits en .apks STORE limpio y extrae la huella SHA-256 del certificado firmante.
 *   - Invoca Aurora/Google Play SOLO cuando las fuentes 1-3 no cubren la app o falta alguna ABI (ej. 32-bit).
 *   - Sube artefactos a GCS (`locksuite-nueva-store-apks` bajo `aurora/<pkg_>/`) y actualiza `auroraStore/packages/<pkg_>`.
 *   - Recolecta catálogo activo + Android Auto + apps de usuario no bloqueadas ni críticas instaladas en la flota.
 */
const fs = require("fs");
const os = require("os");
const path = require("path");
const crypto = require("crypto");
const { DEVICE_PROFILES, compatProfileKeyForSdk } = require("./aurora_devices");
const { MAX_APK_DOWNLOAD_BYTES } = require("./aurora_gplay");
const { writeStoreZipToFile } = require("./aurora_zip");
const apkInspect = require("./apk_inspect_node");
const storeSources = require("./store_sources");

const STORE_APKS_BUCKET = "locksuite-nueva-store-apks";
const STORE_R2_PUBLIC_ORIGIN = "https://store.locksuite.download";
const PROFILE_ORDER = ["arm64_v8a", "armeabi_v7a"];
const PKG_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/;
const ANDROID_AUTO_PKG = "com.google.android.projection.gearhead";
const FLEET_COMPAT_SDK = 29;
const FLEET_COMPAT_FALLBACK_SDK = 30;
const GCS_OBSOLETE_GRACE_MS = 2 * 24 * 60 * 60 * 1000;
const DEMAND_CACHE_TTL_MS = 48 * 60 * 60 * 1000;
const AURORA_RECHECK_INTERVAL_MS = 72 * 60 * 60 * 1000;
const ERROR_BACKOFF_BASE_MS = 24 * 60 * 60 * 1000;
const ERROR_BACKOFF_MAX_MS = 7 * 24 * 60 * 60 * 1000;

/**
 * Apps preinstaladas / del sistema seguras para actualizar desde la tienda
 * (coincide con UnifiedStoreLogic.UPDATABLE_SYSTEM_ALLOWLIST en Android).
 * NUNCA incluir Google Play Services (com.google.android.gms) ni stubs ni críticas.
 */
const UPDATABLE_SYSTEM_ALLOWLIST = new Set([
  ANDROID_AUTO_PKG,
  "com.google.android.inputmethod.latin",
  "com.google.android.apps.messaging",
  "com.google.android.contacts",
  "com.google.android.dialer",
  "com.google.android.calendar",
  "com.google.android.deskclock",
  "com.google.android.calculator",
  "com.google.android.apps.translate",
  "com.google.android.apps.docs",
  "com.google.android.apps.tachyon",
  "com.google.android.apps.adm",
  "com.google.android.tts",
  "com.google.android.marvin.talkback",
]);

const ANDROID_AUTO_STUB_PACKAGES = new Set([
  "com.google.android.apps.maps",
  "com.google.android.googlequicksearchbox",
]);

const SYSTEM_EXCLUDE_PACKAGES = new Set([
  "com.google.android.webview",
  "com.android.webview",
]);

const pkgKey = (pkg) => String(pkg).replace(/\./g, "_");

function sanitizeSplitEntryName(splitName, usedNames) {
  const base = String(splitName || "split")
    .replace(/[^a-zA-Z0-9._-]/g, "_")
    .replace(/\.apk$/i, "")
    .replace(/^_+/, "") || "split";
  let candidate = `${base}.apk`;
  let i = 2;
  while (usedNames.has(candidate) || candidate === "base.apk") {
    candidate = `${base}_${i++}.apk`;
  }
  usedNames.add(candidate);
  return candidate;
}

function maskEmail(email) {
  const s = String(email || "").trim();
  const at = s.indexOf("@");
  if (at <= 1) return s ? "***" : "";
  return `${s.slice(0, 2)}***${s.slice(at)}`;
}

function maskSecretStatus(secret) {
  if (!secret || typeof secret !== "object") {
    return { configured: false, mode: null, emailMasked: "", hasAasToken: false, dispenserUrl: "", updatedAt: 0 };
  }
  return {
    configured: !!(
      (secret.mode === "dispenser" && secret.dispenserUrl) ||
      (secret.email && secret.aasToken)
    ),
    mode: secret.mode || null,
    emailMasked: secret.email ? maskEmail(secret.email) : "",
    hasAasToken: !!secret.aasToken,
    dispenserUrl: secret.mode === "dispenser" ? (secret.dispenserUrl || "") : "",
    updatedAt: secret.updatedAt || 0,
  };
}

async function createProfileClient(profile, secret, { fetchImpl = globalThis.fetch, gplayFactory = null } = {}) {
  const { GPlayClient, fetchFromDispenser } = require("./aurora_gplay");
  let client;
  if (gplayFactory) {
    client = await gplayFactory(profile, secret);
  } else if (secret.mode === "dispenser") {
    if (!secret.dispenserUrl) throw new Error("Falta dispenserUrl en serverSecrets/aurora.");
    const creds = await fetchFromDispenser({ dispenserUrl: secret.dispenserUrl, profile, fetchImpl });
    client = new GPlayClient({
      profile,
      email: creds.email,
      aasToken: creds.aasToken,
      authToken: creds.authToken,
      fetchImpl,
    });
    await client.login();
  } else {
    if (!secret.email || !secret.aasToken) {
      throw new Error("Faltan email y aasToken en serverSecrets/aurora.");
    }
    client = new GPlayClient({
      profile,
      email: secret.email,
      aasToken: secret.aasToken,
      fetchImpl,
    });
    await client.login();
  }
  return client;
}

async function createSessionsForSecret(secret, { fetchImpl = globalThis.fetch, gplayFactory = null } = {}) {
  if (!secret || typeof secret !== "object") {
    throw new Error("La conexión con Google Play para Tienda Aurora no está configurada.");
  }
  const sessions = {};
  for (const abiKey of PROFILE_ORDER) {
    const profile = DEVICE_PROFILES[abiKey];
    sessions[abiKey] = await createProfileClient(profile, secret, { fetchImpl, gplayFactory });
  }
  const lazyPromises = new Map();
  Object.defineProperty(sessions, "getProfileSession", {
    enumerable: false,
    configurable: true,
    value: async (profileKey) => {
      if (sessions[profileKey]) return sessions[profileKey];
      const profile = DEVICE_PROFILES[profileKey];
      if (!profile) return null;
      if (!lazyPromises.has(profileKey)) {
        lazyPromises.set(
          profileKey,
          createProfileClient(profile, secret, { fetchImpl, gplayFactory })
            .then((c) => {
              sessions[profileKey] = c;
              return c;
            })
            .catch((e) => {
              lazyPromises.delete(profileKey);
              throw e;
            })
        );
      }
      return lazyPromises.get(profileKey);
    },
  });
  return sessions;
}

async function resolveProfileClient(activeSessions, profileKey) {
  if (!activeSessions) return null;
  if (activeSessions[profileKey]) return activeSessions[profileKey];
  if (typeof activeSessions.getProfileSession === "function") {
    try {
      return await activeSessions.getProfileSession(profileKey);
    } catch (_) {
      return null;
    }
  }
  return null;
}

async function extractBaseApkMinSdk(basePath) {
  try {
    const dirInfo = await apkInspect.readZipDirectory(basePath);
    const manifestEntry = (dirInfo.entries || []).find((e) => e.name === "AndroidManifest.xml");
    if (!manifestEntry) return 0;
    const manifestBuf = await apkInspect.extractEntryBuffer(basePath, dirInfo, manifestEntry);
    const parsed = apkInspect.parseBinaryManifest(manifestBuf);
    const ms = Number((parsed && parsed.minSdk) || 0);
    return Number.isFinite(ms) && ms > 0 ? ms : 0;
  } catch (_) {
    return 0;
  }
}

async function fileSha256(filePath) {
  const hash = crypto.createHash("sha256");
  await new Promise((resolve, reject) => {
    const rs = fs.createReadStream(filePath);
    rs.on("data", (c) => hash.update(c));
    rs.on("end", resolve);
    rs.on("error", reject);
  });
  return hash.digest("hex");
}

async function buildVariantArtifact(client, pkg, det, workDir, abiKey, profileKey = abiKey) {
  const delivery = await client.getDelivery(pkg, det.versionCode);
  const maxMb = Math.round(MAX_APK_DOWNLOAD_BYTES / (1024 * 1024));
  const totalEstimated =
    (delivery.downloadSize || 0) +
    delivery.splits.reduce((acc, s) => acc + (s.downloadSize || 0), 0);
  if (totalEstimated > MAX_APK_DOWNLOAD_BYTES) {
    throw new Error(`El tamaño total supera el máximo permitido de ${maxMb} MB (${Math.round(totalEstimated / (1024 * 1024))} MB).`);
  }

  const subDir = path.join(workDir, `aurora_${profileKey}`);
  await fs.promises.mkdir(subDir, { recursive: true });
  const basePath = path.join(subDir, "base.apk");
  const baseDl = await client.downloadToFile(delivery.downloadUrl, delivery.cookies, basePath, {
    expectedSha256: delivery.sha256Hex,
    expectedSha1: delivery.sha1Hex,
  });

  let signerSha256 = null;
  let signerSha256s = [];
  try {
    const sigRes = await apkInspect.extractApkSigners(basePath);
    signerSha256 = sigRes.signerSha256;
    signerSha256s = sigRes.signerSha256s || [];
  } catch (_) {}
  const minSdk = await extractBaseApkMinSdk(basePath);

  if (delivery.splits.length === 0) {
    return {
      abiKey,
      profileKey,
      source: "aurora",
      filePath: basePath,
      bundleFormat: "apk",
      ext: "apk",
      splitCount: 0,
      sizeBytes: baseDl.sizeBytes,
      sha256: baseDl.sha256,
      signerSha256,
      signerSha256s,
      minSdk,
      versionCode: delivery.versionCode,
      versionName: det.versionName || "",
      title: det.title || pkg,
      abis: DEVICE_PROFILES[abiKey].abis,
      hasObb: !!delivery.hasObb,
    };
  }

  const entries = [{ name: "base.apk", filePath: basePath }];
  const used = new Set(["base.apk"]);
  let idx = 0;
  for (const sp of delivery.splits) {
    idx += 1;
    const entryName = sanitizeSplitEntryName(sp.name, used);
    const spPath = path.join(subDir, `split_${idx}.apk`);
    await client.downloadToFile(sp.downloadUrl, delivery.cookies, spPath, {
      expectedSha256: sp.sha256Hex,
      expectedSha1: sp.sha1Hex,
    });
    entries.push({ name: entryName, filePath: spPath });
  }

  const apksPath = path.join(subDir, `${profileKey}.apks`);
  const packed = await writeStoreZipToFile(entries, apksPath);
  await Promise.all(entries.map((e) => fs.promises.unlink(e.filePath).catch(() => {})));
  if (packed.sizeBytes > MAX_APK_DOWNLOAD_BYTES) {
    throw new Error(`El paquete .apks generado supera ${maxMb} MB (${Math.round(packed.sizeBytes / (1024 * 1024))} MB).`);
  }

  return {
    abiKey,
    profileKey,
    source: "aurora",
    filePath: apksPath,
    bundleFormat: "apks",
    ext: "apks",
    splitCount: delivery.splits.length,
    sizeBytes: packed.sizeBytes,
    sha256: packed.sha256,
    signerSha256,
    signerSha256s,
    minSdk,
    versionCode: delivery.versionCode,
    versionName: det.versionName || "",
    title: det.title || pkg,
    abis: DEVICE_PROFILES[abiKey].abis,
    hasObb: !!delivery.hasObb,
  };
}

async function uploadToBucket(bucket, objectPath, localPath, ext) {
  const file = bucket.file(objectPath);
  const metadata = {
    contentType: ext === "apk" ? "application/vnd.android.package-archive" : "application/zip",
    cacheControl: "public, max-age=31536000, immutable",
  };
  await new Promise((resolve, reject) => {
    const rs = fs.createReadStream(localPath);
    const ws = file.createWriteStream({ resumable: true, metadata });
    rs.on("error", reject);
    ws.on("error", reject);
    ws.on("finish", resolve);
    rs.pipe(ws);
  });
  return `https://storage.googleapis.com/${bucket.name || STORE_APKS_BUCKET}/${objectPath}`;
}

async function deleteObsoleteObjects(bucket, prefix, keepPaths, { graceMs = GCS_OBSOLETE_GRACE_MS, now = Date.now() } = {}) {
  const stats = { checked: 0, deleted: 0, skippedGrace: 0, freedBytes: 0 };
  if (!bucket || typeof bucket.getFiles !== "function") return stats;
  try {
    const [files] = await bucket.getFiles({ prefix });
    for (const f of files || []) {
      stats.checked++;
      if (keepPaths.has(f.name)) continue;
      const meta = f && f.metadata;
      const ts = meta && (meta.updated || meta.timeCreated);
      const createdMs = ts ? Date.parse(ts) : NaN;
      if (Number.isFinite(createdMs) && graceMs > 0 && (now - createdMs) < graceMs) {
        stats.skippedGrace++;
        continue;
      }
      const sz = Number(meta && meta.size ? meta.size : 0) || 0;
      await f.delete({ ignoreNotFound: true });
      stats.deleted++;
      stats.freedBytes += sz;
    }
  } catch (_) {
    // best effort cleanup
  }
  return stats;
}

function hasValidVariantPayload(v) {
  return !!(
    v &&
    typeof v.sha256 === "string" &&
    v.sha256.length === 64 &&
    typeof v.apkUrl === "string" &&
    v.apkUrl.length > 0 &&
    Number(v.versionCode) > 0
  );
}

function isVariantSchemaComplete(v) {
  return hasValidVariantPayload(v) && typeof v.minSdk === "number";
}

function variantCoversAbi(v, abiGroup) {
  if (!v) return false;
  const targetAbi = abiGroup === "armeabi_v7a" ? "armeabi-v7a" : "arm64-v8a";
  const abis = Array.isArray(v.abis) ? v.abis : [];
  return abis.length === 0 || abis.includes(targetAbi);
}

function variantCoversSdk(v, targetSdk) {
  const sdk = Number(targetSdk || 0);
  if (sdk <= 0) return true;
  const ms = Number((v && v.minSdk) || 0);
  return ms <= 0 || ms <= sdk;
}

function getVariantSigners(v) {
  const out = new Set();
  if (!v || typeof v !== "object") return out;
  const single = typeof v.signerSha256 === "string" ? v.signerSha256.trim().toLowerCase() : "";
  if (/^[0-9a-f]{64}$/.test(single)) out.add(single);
  const arr = Array.isArray(v.signerSha256s) ? v.signerSha256s : (v.signerSha256s && typeof v.signerSha256s === "object" ? Object.values(v.signerSha256s) : []);
  for (const s of arr) {
    const h = typeof s === "string" ? s.trim().toLowerCase() : "";
    if (/^[0-9a-f]{64}$/.test(h)) out.add(h);
  }
  return out;
}

function signersCompatible(setA, setB) {
  if (!setA || !setB || setA.size === 0 || setB.size === 0) return true;
  for (const h of setA) {
    if (setB.has(h)) return true;
  }
  return false;
}

/** ¿Esta copia se baja de esa dirección (la principal o una de respaldo)? */
function variantUsesUrl(v, url) {
  if (!v || typeof v !== "object" || typeof url !== "string" || !url) return false;
  if (v.apkUrl === url) return true;
  const extra = Array.isArray(v.fallbackUrls)
    ? v.fallbackUrls
    : (v.fallbackUrls && typeof v.fallbackUrls === "object" ? Object.values(v.fallbackUrls) : []);
  return extra.includes(url);
}

function hasSignerMismatch(variants) {
  if (!variants || typeof variants !== "object") return false;
  const nonAuroraVariantSets = [];
  const auroraAllSet = new Set();
  const auroraLoSets = [];
  const auroraHiSets = [];
  for (const v of Object.values(variants)) {
    if (!hasValidVariantPayload(v)) continue;
    const sSet = getVariantSigners(v);
    if (sSet.size === 0) continue;
    if ((v.source || "").toLowerCase() === "aurora") {
      for (const h of sSet) auroraAllSet.add(h);
      if (Number(v.minSdk || 0) >= 32) auroraHiSets.push(sSet);
      else auroraLoSets.push(sSet);
    } else {
      nonAuroraVariantSets.push(sSet);
    }
  }
  for (let i = 1; i < nonAuroraVariantSets.length; i++) {
    if (!signersCompatible(nonAuroraVariantSets[0], nonAuroraVariantSets[i])) return true;
  }
  if (nonAuroraVariantSets.length > 0 && auroraAllSet.size > 0) {
    if (!signersCompatible(nonAuroraVariantSets[0], auroraAllSet)) return true;
  }
  // Dentro de Aurora mismo, no marcar rotación v3 entre variantes lo (<32) vs hi (>=32), solo conflictos dentro del mismo rango SDK
  for (let i = 1; i < auroraLoSets.length; i++) {
    if (!signersCompatible(auroraLoSets[0], auroraLoSets[i])) return true;
  }
  for (let i = 1; i < auroraHiSets.length; i++) {
    if (!signersCompatible(auroraHiSets[0], auroraHiSets[i])) return true;
  }
  return false;
}

function uniformExistingSigner(existing) {
  if (!existing || !existing.variants || hasSignerMismatch(existing.variants)) return null;
  for (const v of Object.values(existing.variants)) {
    if (!hasValidVariantPayload(v)) continue;
    const sig = typeof v.signerSha256 === "string" ? v.signerSha256.trim().toLowerCase() : "";
    if (sig.length === 64) return sig;
  }
  return null;
}

function existingSignerSet(existing) {
  const all = new Set();
  if (!existing || !existing.variants || hasSignerMismatch(existing.variants)) return all;
  for (const v of Object.values(existing.variants)) {
    if (!hasValidVariantPayload(v)) continue;
    for (const h of getVariantSigners(v)) all.add(h);
  }
  return all;
}

function findMatchingExistingVariant(existing, abiGroup, versionCode, requiredSigner = null, maxMinSdk = 0) {
  if (!existing || !existing.variants) return null;
  const reqSet = requiredSigner instanceof Set
    ? requiredSigner
    : typeof requiredSigner === "string" && /^[0-9a-f]{64}$/i.test(requiredSigner.trim())
      ? new Set([requiredSigner.trim().toLowerCase()])
      : new Set();
  const list = Object.values(existing.variants).filter(
    (v) =>
      isVariantSchemaComplete(v) &&
      variantCoversAbi(v, abiGroup) &&
      Number(v.versionCode) === Number(versionCode) &&
      (maxMinSdk <= 0 || Number(v.minSdk || 0) <= maxMinSdk) &&
      signersCompatible(getVariantSigners(v), reqSet)
  );
  if (!list.length) return null;
  list.sort((a, b) => Number(a.minSdk || 0) - Number(b.minSdk || 0));
  return list[0];
}

function isExistingVariantUpToDate(existingNode, abiKey, remoteVc) {
  if (!existingNode || !existingNode.variants) return false;
  const v = existingNode.variants[abiKey] || existingNode.variants.universal;
  return !!(isVariantSchemaComplete(v) && Number(v.versionCode) >= Number(remoteVc));
}

function lowestPositiveMinSdk(items) {
  let lowest = Infinity;
  let hasAny = false;
  for (const item of items) {
    if (!item) continue;
    hasAny = true;
    const ms = Number(item.minSdk || 0);
    if (ms <= 0) return 0; // desconocido/compatible
    if (ms < lowest) lowest = ms;
  }
  return hasAny && Number.isFinite(lowest) ? lowest : 0;
}

function maxPositiveMinSdk(variants, abiGroup) {
  let maxMs = 0;
  for (const v of Object.values(variants || {})) {
    if (!hasValidVariantPayload(v) || !variantCoversAbi(v, abiGroup)) continue;
    maxMs = Math.max(maxMs, Number(v.minSdk || 0));
  }
  return maxMs;
}

function hasCompleteAbiCoverage(variants, abiGroup, minVc = 0, targetSdk = 0) {
  for (const v of Object.values(variants || {})) {
    if (!isVariantSchemaComplete(v)) continue;
    if (!variantCoversAbi(v, abiGroup)) continue;
    if (!variantCoversSdk(v, targetSdk)) continue;
    if (minVc > 0 && Number(v.versionCode) < minVc) continue;
    return true;
  }
  return false;
}

function wrapReusedVariant(v, abiKey) {
  return {
    ...v,
    abiKey,
    _reusedVariant: v,
    minSdk: typeof v.minSdk === "number" ? v.minSdk : 0,
    bundleFormat: v.bundleFormat || (v.ext === "apk" ? "apk" : "apks"),
    ext: v.ext || (v.bundleFormat === "apk" ? "apk" : "apks"),
  };
}

function dedupeAbiCandidates(items) {
  const byVcAndSig = new Map();
  for (const item of items) {
    if (!item || !item.versionCode) continue;
    const vc = Number(item.versionCode);
    const sig = typeof item.signerSha256 === "string" ? item.signerSha256.trim().toLowerCase() : "";
    const dedupeKey = `${vc}:${sig}`;
    const prev = byVcAndSig.get(dedupeKey);
    if (!prev) {
      byVcAndSig.set(dedupeKey, item);
      continue;
    }
    const prevMs = Number(prev.minSdk || 0);
    const curMs = Number(item.minSdk || 0);
    const curLower =
      (curMs > 0 && prevMs > 0 && curMs < prevMs) ||
      (curMs === prevMs && !prev._reusedVariant && item._reusedVariant);
    if (curLower) {
      byVcAndSig.set(dedupeKey, item);
    }
  }
  const list = Array.from(byVcAndSig.values()).sort((a, b) => Number(b.versionCode) - Number(a.versionCode));
  return list.filter((cand) => {
    const cVc = Number(cand.versionCode || 0);
    const cMs = Number(cand.minSdk || 0);
    const cSig = typeof cand.signerSha256 === "string" ? cand.signerSha256.trim().toLowerCase() : "";
    // Eliminar variantes dominadas (solo si no tienen distinta firma rotada v3)
    return !list.some((better) => {
      if (better === cand) return false;
      const bVc = Number(better.versionCode || 0);
      const bMs = Number(better.minSdk || 0);
      const bSig = typeof better.signerSha256 === "string" ? better.signerSha256.trim().toLowerCase() : "";
      if (cSig && bSig && cSig !== bSig) return false;
      return bVc > cVc && (bMs === 0 || (cMs > 0 && bMs <= cMs));
    });
  });
}

function pickLegacyVariantCandidate(items) {
  if (!items || items.length === 0) return null;
  const compat29 = items.filter((x) => {
    const ms = Number(x.minSdk || 0);
    return ms <= 0 || ms <= FLEET_COMPAT_SDK;
  });
  if (compat29.length > 0) {
    return compat29.sort((a, b) => Number(b.versionCode) - Number(a.versionCode))[0];
  }
  const compat30 = items.filter((x) => {
    const ms = Number(x.minSdk || 0);
    return ms <= 0 || ms <= FLEET_COMPAT_FALLBACK_SDK;
  });
  if (compat30.length > 0) {
    return compat30.sort((a, b) => Number(b.versionCode) - Number(a.versionCode))[0];
  }
  return [...items].sort((a, b) => {
    const am = Number(a.minSdk || 0) || 99;
    const bm = Number(b.minSdk || 0) || 99;
    if (am !== bm) return am - bm;
    return Number(b.versionCode) - Number(a.versionCode);
  })[0];
}

function withStoreFallbackUrls(objectPath, existingFallbacks = null) {
  const out = [];
  const seen = new Set();
  const push = (u) => {
    const clean = typeof u === "string" ? u.trim() : "";
    if (!clean || seen.has(clean)) return;
    seen.add(clean);
    out.push(clean);
  };
  if (typeof objectPath === "string" && objectPath.startsWith("aurora/")) {
    push(`${STORE_R2_PUBLIC_ORIGIN}/${objectPath}`);
  }
  const existing = Array.isArray(existingFallbacks)
    ? existingFallbacks
    : (existingFallbacks && typeof existingFallbacks === "object" ? Object.values(existingFallbacks) : []);
  for (const u of existing) push(u);
  return out;
}

function shouldRetainDemandEntry(entry, now = Date.now()) {
  if (!entry || typeof entry !== "object") return false;
  const ts = Number(entry.demandSyncedAt || 0);
  return Number.isFinite(ts) && ts > 0 && now - ts < DEMAND_CACHE_TTL_MS;
}

async function materializeVariant(bucket, pkgKeyStr, variantKey, item, fallbackAbis) {
  if (item._reusedVariant) {
    const rv = item._reusedVariant;
    const sp = storagePathFromVariant(rv, pkgKeyStr, variantKey);
    const sigArr = Array.from(getVariantSigners(rv));
    const fbUrls = withStoreFallbackUrls(sp, rv.fallbackUrls);
    const out = {
      ...rv,
      storagePath: sp,
      minSdk: typeof item.minSdk === "number" ? item.minSdk : (typeof rv.minSdk === "number" ? rv.minSdk : 0),
      ...(fbUrls.length > 0 ? { fallbackUrls: fbUrls } : {}),
      ...(sigArr.length > 0 ? { signerSha256s: sigArr } : {}),
    };
    return { variant: out, keepPath: sp };
  }
  const ext = item.ext || (item.bundleFormat === "apk" ? "apk" : "apks");
  const objectPath = `aurora/${pkgKeyStr}/${item.versionCode}_${variantKey}.${ext}`;
  const apkUrl = await uploadToBucket(bucket, objectPath, item.filePath, ext);
  const sigArr = Array.from(getVariantSigners(item));
  const fbUrls = withStoreFallbackUrls(objectPath);
  const out = {
    apkUrl,
    ...(fbUrls.length > 0 ? { fallbackUrls: fbUrls } : {}),
    storagePath: objectPath,
    sha256: item.sha256,
    sizeBytes: item.sizeBytes,
    versionCode: item.versionCode,
    versionName: item.versionName || "",
    splitCount: item.splitCount || 0,
    bundleFormat: item.bundleFormat || (ext === "apk" ? "apk" : "apks"),
    abis: item.abis && item.abis.length ? item.abis : fallbackAbis,
    minSdk: typeof item.minSdk === "number" ? item.minSdk : 0,
    source: item.source || "aurora",
    ...(item.signerSha256 ? { signerSha256: item.signerSha256 } : {}),
    ...(sigArr.length > 0 ? { signerSha256s: sigArr } : {}),
  };
  return { variant: out, keepPath: objectPath };
}

function storagePathFromVariant(v, key, variantKey) {
  if (v && typeof v.storagePath === "string" && v.storagePath) return v.storagePath;
  if (v && typeof v.apkUrl === "string") {
    const idx = v.apkUrl.indexOf(`aurora/${key}/`);
    if (idx >= 0) return v.apkUrl.slice(idx);
  }
  const ext = (v && v.bundleFormat) === "apk" ? "apk" : "apks";
  return `aurora/${key}/${v.versionCode}_${variantKey}.${ext}`;
}

/**
 * Sincroniza un paquete usando prioridad multi-fuente:
 *   APKPure -> F-Droid -> Aptoide -> Aurora (Play FDFE).
 */
async function syncSinglePackage({
  packageName,
  sessions = null,
  getSessions = null,
  db,
  bucket,
  force = false,
  targetSdk = 0,
  now = Date.now(),
  mirrorProviders = storeSources.DEFAULT_MIRRORS,
  fetchImpl = globalThis.fetch,
  allowAurora = true,
  onAuroraUsed = null,
  markDemand = false,
  // B.173: dirección de una copia que un celular no pudo bajar o verificar. Esa copia se vuelve a
  // armar, pero NO es `force`: se siguen exigiendo la firma ya conocida y una versión igual o más nueva.
  // (`force` saltea las dos cosas y queda solo para el administrador.)
  brokenUrl = "",
}) {
  const key = pkgKey(packageName);
  const pkgRef = db.ref(`auroraStore/packages/${key}`);
  const existingSnap = await pkgRef.once("value");
  const stored = existingSnap.exists() ? existingSnap.val() : null;
  let existing = stored;
  if (
    existing &&
    existing.status === "ready" &&
    existing.primarySource === "custom" &&
    Object.values(existing.variants || {}).some(hasValidVariantPayload)
  ) {
    return {
      packageName,
      ok: true,
      upToDate: true,
      source: "custom",
      versionCode: existing.versionCode,
      versionName: existing.versionName,
      variants: Object.keys(existing.variants || {}),
    };
  }
  // Las firmas de referencia salen de TODO lo guardado, incluida la copia rota.
  const existingSigner = uniformExistingSigner(stored);
  const existingSigners = existingSignerSet(stored);
  const existingSignerConflict = hasSignerMismatch(stored && stored.variants);
  const brokenVariants = brokenUrl
    ? Object.values((stored && stored.variants) || {}).filter((v) => variantUsesUrl(v, brokenUrl))
    : [];
  if (brokenVariants.length > 0) {
    existing = {
      ...stored,
      variants: Object.fromEntries(
        Object.entries(stored.variants).filter(([, v]) => !variantUsesUrl(v, brokenUrl))
      ),
    };
  }
  const existingVc = existing && existing.status === "ready" ? Number(existing.versionCode || 0) : 0;
  const isLegacyPrimaryAurora = !!(existing && existing.status === "ready" && existing.primarySource === "aurora");
  const requestedSdk = Number(targetSdk || 0) > 0 ? Math.min(40, Math.max(21, Math.floor(Number(targetSdk)))) : 0;

  const mirrors = Array.isArray(mirrorProviders) ? mirrorProviders : [];
  const errorsBySource = {};
  const foundProbes = [];

  for (let i = 0; i < mirrors.length; i++) {
    const prov = mirrors[i];
    try {
      const pr = await prov.probe(packageName, fetchImpl, now);
      if (pr && pr.found) {
        foundProbes.push({ priority: i, provider: prov, probe: pr });
      } else if (pr && pr.error) {
        errorsBySource[prov.name] = pr.error;
      }
    } catch (e) {
      errorsBySource[prov.name] = e && e.message ? e.message : String(e);
    }
  }

  // Ordenar candidatos espejo: mayor versionCode primero; empate (o vc=0 sin cabecera) por prioridad
  foundProbes.sort((a, b) => {
    const av = Number(a.probe.versionCode || 0);
    const bv = Number(b.probe.versionCode || 0);
    if (av > 0 && bv > 0 && av !== bv) return bv - av;
    return a.priority - b.priority;
  });

  const knownMirrorVc = foundProbes.reduce((mx, x) => Math.max(mx, Number(x.probe.versionCode || 0)), 0);
  const knownMirrorVn = (foundProbes.find((x) => Number(x.probe.versionCode || 0) === knownMirrorVc) || {}).probe?.versionName || "";

  const covers64Now = !!(existing && hasCompleteAbiCoverage(existing.variants, "arm64_v8a", 0, 0));
  const covers32Now = !!(existing && hasCompleteAbiCoverage(existing.variants, "armeabi_v7a", 0, 0));
  const coversFleetNow = !!(existing &&
    hasCompleteAbiCoverage(existing.variants, "arm64_v8a", 0, FLEET_COMPAT_SDK) &&
    hasCompleteAbiCoverage(existing.variants, "armeabi_v7a", 0, FLEET_COMPAT_SDK));
  const coversRequestedNow =
    requestedSdk <= 0 ||
    !!(existing &&
      hasCompleteAbiCoverage(existing.variants, "arm64_v8a", 0, requestedSdk) &&
      hasCompleteAbiCoverage(existing.variants, "armeabi_v7a", 0, requestedSdk));
  const compatSettledNow = coversFleetNow || Number((existing && existing.compatCheckedAt) || 0) > 0;
  const latestOkNow = Number((existing && existing.latestVersionCode) || 0) <= existingVc;
  const fullCoverageNow = !!(existing && existing.status === "ready" && existingVc > 0 && !existingSignerConflict &&
    covers64Now && covers32Now && compatSettledNow && coversRequestedNow && latestOkNow);

  if (!force && fullCoverageNow) {
    const mirrorMatchesExisting =
      (knownMirrorVc > 0 && knownMirrorVc <= existingVc) ||
      (knownMirrorVc === 0 && knownMirrorVn && existing.versionName && knownMirrorVn === existing.versionName);

    // Si ya viene de un espejo y el espejo está al día, no bajar nada.
    if (!isLegacyPrimaryAurora && mirrors.length > 0 && mirrorMatchesExisting) {
      if (markDemand) {
        await pkgRef.update({ demandSyncedAt: now });
      }
      return {
        packageName,
        ok: true,
        upToDate: true,
        source: existing.primarySource || (existing.variants.universal && existing.variants.universal.source) || "mirror",
        versionCode: existing.versionCode,
        versionName: existing.versionName,
      };
    }

    // Si está en Aurora: si un espejo tiene >= existingVc NO salimos acá (para migrar fuera de Aurora!).
    // Solo salimos en cooldown (72h o sin cuota Aurora) cuando ningún espejo iguala/supera a Aurora.
    const mirrorCanReplaceAurora = knownMirrorVc > 0 && knownMirrorVc >= existingVc;
    const withinAuroraCooldown = now - Number(existing.updatedAt || 0) < AURORA_RECHECK_INTERVAL_MS;
    if (isLegacyPrimaryAurora && mirrors.length > 0 && !mirrorCanReplaceAurora && (!allowAurora || withinAuroraCooldown)) {
      if (markDemand) {
        await pkgRef.update({ demandSyncedAt: now });
      }
      return {
        packageName,
        ok: true,
        upToDate: true,
        source: "aurora",
        versionCode: existing.versionCode,
        versionName: existing.versionName,
      };
    }
  }

  const workDir = await fs.promises.mkdtemp(path.join(os.tmpdir(), "store-sync-"));
  try {
    const built = {};       // universal | arm64_v8a | armeabi_v7a
    const compatMirrorBuilt = []; // variantes extra de mirrors por ABI/SDK (sin pisar built[abiKey])
    const reused = {};      // variante existente en GCS reutilizable
    let highestMirrorBuiltVc = 0;

    for (const cand of foundProbes) {
      const prVc = Number(cand.probe.versionCode || 0);
      if (highestMirrorBuiltVc > 0 && prVc > 0 && prVc < highestMirrorBuiltVc) continue;
      if (!force && existingVc > 0 && prVc > 0 && prVc < existingVc) continue;
      // Si el paquete es de Aurora y estamos migrando a espejo con el mismo vc, permitimos prVc === existingVc

      const provName = cand.provider.name;
      try {
        const dl = await cand.provider.download(cand.probe, workDir, fetchImpl);
        if (!dl || !dl.sha256 || !dl.versionCode) {
          errorsBySource[provName] = "Artefacto descargado sin metadatos completos.";
          continue;
        }
        if (!force && existingVc > 0 && dl.versionCode < existingVc) {
          errorsBySource[provName] = `Versión ${dl.versionCode} anterior a la cacheada (${existingVc}).`;
          await fs.promises.unlink(dl.filePath).catch(() => {});
          continue;
        }
        const dlSigners = getVariantSigners(dl);
        if (!force && existingSigners.size > 0 && dlSigners.size > 0 && !signersCompatible(dlSigners, existingSigners)) {
          errorsBySource[provName] = `Firma (${(dl.signerSha256 || "").slice(0, 8)}) distinta a la oficial cacheada (${(existingSigner || "").slice(0, 8)}).`;
          await fs.promises.unlink(dl.filePath).catch(() => {});
          continue;
        }
        if (dl.variantKey === "universal") {
          built.universal = dl;
          highestMirrorBuiltVc = Math.max(highestMirrorBuiltVc, dl.versionCode);
          break;
        }
        if (!built[dl.variantKey]) {
          built[dl.variantKey] = dl;
          highestMirrorBuiltVc = Math.max(highestMirrorBuiltVc, dl.versionCode);
        } else {
          await fs.promises.unlink(dl.filePath).catch(() => {});
        }
        if (built.arm64_v8a && built.armeabi_v7a) break;
      } catch (e) {
        errorsBySource[provName] = e && e.message ? e.message : String(e);
      }
    }

    // Intentar completar ABI o compat SDK (<=29/<=30) desde mirrors que aceptan filtro por ABI/SDK (APKPure tapi) ANTES de tocar Aurora.
    if (!built.universal) {
      const mirrorExtraQueries = [];
      for (const abiKey of PROFILE_ORDER) {
        const targetAbiStr = DEVICE_PROFILES[abiKey].abis[0];
        if (!built[abiKey]) {
          mirrorExtraQueries.push({ abiKey, abi: targetAbiStr, maxSdk: 0 });
        }
        const curMs = Number((built[abiKey] && built[abiKey].minSdk) || 0);
        const needSdkTarget = curMs > FLEET_COMPAT_SDK ? FLEET_COMPAT_SDK : (requestedSdk > 0 && curMs > requestedSdk ? requestedSdk : 0);
        if (!built[abiKey] || needSdkTarget > 0) {
          mirrorExtraQueries.push({ abiKey, abi: targetAbiStr, maxSdk: needSdkTarget || FLEET_COMPAT_FALLBACK_SDK });
        }
      }
      for (const q of mirrorExtraQueries) {
        if (q.maxSdk > 0 && built[q.abiKey] && (Number(built[q.abiKey].minSdk || 0) === 0 || Number(built[q.abiKey].minSdk || 0) <= q.maxSdk)) {
          continue;
        }
        for (const prov of mirrors) {
          if (!prov.supportsAbiQuery) continue;
          try {
            const pr = await prov.probe(packageName, fetchImpl, { abi: q.abi, maxSdk: q.maxSdk });
            if (!pr || !pr.found) continue;
            const prVc = Number(pr.versionCode || 0);
            if (q.maxSdk === 0 && !force && existingVc > 0 && prVc > 0 && prVc < existingVc) continue;
            const alreadyCur = built[q.abiKey];
            if (alreadyCur && Number(alreadyCur.versionCode) === prVc && Number(alreadyCur.minSdk || 0) <= q.maxSdk) continue;
            const dl = await prov.download(pr, workDir, fetchImpl);
            if (!dl || !dl.sha256 || !dl.versionCode) continue;
            if (!variantCoversAbi(dl, q.abiKey) || (q.maxSdk > 0 && Number(dl.minSdk || 0) > q.maxSdk)) {
              await fs.promises.unlink(dl.filePath).catch(() => {});
              continue;
            }
            const dlSigners = getVariantSigners(dl);
            if (!force && existingSigners.size > 0 && dlSigners.size > 0 && !signersCompatible(dlSigners, existingSigners)) {
              await fs.promises.unlink(dl.filePath).catch(() => {});
              continue;
            }
            if (dl.variantKey === "universal") {
              if (!built.universal) built.universal = dl;
              else compatMirrorBuilt.push({ abiKey: q.abiKey, artifact: dl });
            } else if (!built[q.abiKey]) {
              built[q.abiKey] = dl;
            } else {
              compatMirrorBuilt.push({ abiKey: q.abiKey, artifact: dl });
            }
            highestMirrorBuiltVc = Math.max(highestMirrorBuiltVc, dl.versionCode);
          } catch (_) {}
        }
      }
    }

    // Reutilizar variante existente de exactamente la misma versión y firma compatible cuando un espejo cubrió parte.
    if (!built.universal && highestMirrorBuiltVc > 0) {
      for (const abiKey of PROFILE_ORDER) {
        if (built[abiKey]) continue;
        const other = built.arm64_v8a || built.armeabi_v7a;
        const reqSigners = other ? getVariantSigners(other) : existingSigners;
        const prevV = findMatchingExistingVariant(existing, abiKey, highestMirrorBuiltVc, reqSigners, 0);
        if (prevV) {
          reused[abiKey] = prevV;
        }
      }
    }

    const missingAbis = built.universal
      ? []
      : PROFILE_ORDER.filter((abi) => !built[abi] && !reused[abi]);

    const mirrorMinSdkNeedsCompat = !!(
      (built.universal && Number(built.universal.minSdk || 0) > FLEET_COMPAT_SDK) ||
      (requestedSdk > 0 && built.universal && Number(built.universal.minSdk || 0) > requestedSdk) ||
      PROFILE_ORDER.some((abi) => {
        const x = built[abi] || reused[abi];
        if (!x) return false;
        const hasLowerCompat = compatMirrorBuilt.some((c) => c.abiKey === abi && Number(c.artifact.minSdk || 0) <= FLEET_COMPAT_SDK);
        if (hasLowerCompat) return false;
        const ms = Number(x.minSdk || 0);
        return ms > FLEET_COMPAT_SDK || (requestedSdk > 0 && ms > requestedSdk);
      })
    );

    const auroraCooldownHold =
      !force &&
      isLegacyPrimaryAurora &&
      fullCoverageNow &&
      (now - Number(existing.updatedAt || 0) < AURORA_RECHECK_INTERVAL_MS);

    const needAuroraDetails =
      allowAurora &&
      (mirrors.length === 0 ||
        missingAbis.length > 0 ||
        mirrorMinSdkNeedsCompat ||
        (isLegacyPrimaryAurora && !built.universal && Object.keys(built).length === 0 && !auroraCooldownHold));

    let activeSessions = sessions;
    if (needAuroraDetails && !activeSessions && typeof getSessions === "function") {
      try {
        activeSessions = await getSessions();
      } catch (e) {
        errorsBySource.aurora = e && e.message ? e.message : String(e);
      }
    }

    const detailsByAbi = {};
    if (needAuroraDetails && activeSessions) {
      if (typeof onAuroraUsed === "function") onAuroraUsed(packageName);
      const targetAbis =
        mirrors.length === 0 || (isLegacyPrimaryAurora && !built.universal && Object.keys(built).length === 0)
          ? PROFILE_ORDER
          : missingAbis;
      for (const abiKey of targetAbis) {
        const client = await resolveProfileClient(activeSessions, abiKey);
        if (!client) continue;
        try {
          detailsByAbi[abiKey] = await client.details(packageName);
        } catch (e) {
          errorsBySource.aurora = e && e.message ? e.message : String(e);
        }
      }

      // Modo clásico up-to-date cuando mirrors=[] o app Aurora y ya está todo al día (incluyendo compat SDK + esquema minSdk).
      if (!force && existing && existing.status === "ready" && !existingSignerConflict && Object.keys(built).length === 0) {
        const detAbis = Object.keys(detailsByAbi);
        const allPrimaryCached =
          detAbis.length > 0 &&
          detAbis.every((abi) => {
            const detVc = Number(detailsByAbi[abi].versionCode || 0);
            const mv = findMatchingExistingVariant(existing, abi, detVc, existingSigners, 0);
            const fleetOk = hasCompleteAbiCoverage(existing.variants, abi, 0, FLEET_COMPAT_SDK) || Number(existing.compatCheckedAt || 0) > 0;
            const reqOk = requestedSdk <= 0 || hasCompleteAbiCoverage(existing.variants, abi, 0, requestedSdk);
            return !!mv && fleetOk && reqOk;
          });
        if (allPrimaryCached) {
          return {
            packageName,
            ok: true,
            upToDate: true,
            source: existing.primarySource || "aurora",
            versionCode: existing.versionCode,
            versionName: existing.versionName,
          };
        }
      }

      for (const abiKey of Object.keys(detailsByAbi)) {
        if (built[abiKey] && built[abiKey].source !== "aurora") continue;
        const det = detailsByAbi[abiKey];
        if (!force && existing && existing.status === "ready" && !existingSignerConflict) {
          const mv = findMatchingExistingVariant(existing, abiKey, det.versionCode, existingSigners, 0);
          if (mv && abiKey !== "universal") {
            reused[abiKey] = mv;
            continue;
          }
        }
        try {
          const client = await resolveProfileClient(activeSessions, abiKey);
          if (client) {
            built[abiKey] = await buildVariantArtifact(client, packageName, det, workDir, abiKey, abiKey);
          }
        } catch (e) {
          errorsBySource.aurora = e && e.message ? e.message : String(e);
        }
      }

      // Validación cruzada anti-envenenamiento: compara firmas por intersección de sets (rotación v3/v3.1) y bloquea Aptoide desactualizado.
      const auroraBuiltList = Object.values(built).filter((b) => b && b.source === "aurora");
      const auroraDetMaxVc = Object.values(detailsByAbi).reduce((mx, d) => Math.max(mx, Number(d.versionCode || 0)), 0);
      const auroraSignersSet = new Set();
      for (const b of auroraBuiltList) {
        for (const h of getVariantSigners(b)) auroraSignersSet.add(h);
      }

      if (auroraDetMaxVc > 0 || auroraSignersSet.size > 0) {
        if (built.universal && built.universal.source !== "aurora") {
          const uSigSet = getVariantSigners(built.universal);
          const uStale = auroraDetMaxVc > 0 && Number(built.universal.versionCode || 0) < auroraDetMaxVc;
          const uSigBad = auroraSignersSet.size > 0 && uSigSet.size > 0 && !signersCompatible(uSigSet, auroraSignersSet);
          if (uStale || uSigBad) {
            await fs.promises.unlink(built.universal.filePath).catch(() => {});
            delete built.universal;
          }
        }
        for (const abiKey of PROFILE_ORDER) {
          const curBuilt = built[abiKey];
          if (curBuilt && curBuilt.source !== "aurora") {
            const cSigSet = getVariantSigners(curBuilt);
            const cStale = auroraDetMaxVc > 0 && Number(curBuilt.versionCode || 0) < auroraDetMaxVc;
            const cSigBad = auroraSignersSet.size > 0 && cSigSet.size > 0 && !signersCompatible(cSigSet, auroraSignersSet);
            if (cStale || cSigBad) {
              errorsBySource[curBuilt.source || "mirror"] = cSigBad
                ? "Firma de espejo no coincide con Google Play."
                : `Espejo desactualizado (${curBuilt.versionCode} < ${auroraDetMaxVc}).`;
              await fs.promises.unlink(curBuilt.filePath).catch(() => {});
              delete built[abiKey];
            }
          }
          const curReused = reused[abiKey];
          if (curReused && curReused.source !== "aurora") {
            const rSigSet = getVariantSigners(curReused);
            const rStale = auroraDetMaxVc > 0 && Number(curReused.versionCode || 0) < auroraDetMaxVc;
            const rSigBad = auroraSignersSet.size > 0 && rSigSet.size > 0 && !signersCompatible(rSigSet, auroraSignersSet);
            if (rStale || rSigBad) {
              delete reused[abiKey];
            }
          }
        }

        // Re-descargar desde Aurora cualquier ABI primaria cuyo espejo haya sido descartado arriba.
        if (!built.universal) {
          for (const abiKey of PROFILE_ORDER) {
            if (built[abiKey] || reused[abiKey]) continue;
            const client = await resolveProfileClient(activeSessions, abiKey);
            if (!client) continue;
            try {
              const det = detailsByAbi[abiKey] || (await client.details(packageName));
              detailsByAbi[abiKey] = det;
              if (!force && existing && existing.status === "ready" && !existingSignerConflict) {
                const mv = findMatchingExistingVariant(existing, abiKey, det.versionCode, auroraSignersSet.size > 0 ? auroraSignersSet : existingSigners, 0);
                if (mv) {
                  reused[abiKey] = mv;
                  continue;
                }
              }
              built[abiKey] = await buildVariantArtifact(client, packageName, det, workDir, abiKey, abiKey);
            } catch (e) {
              errorsBySource.aurora = e && e.message ? e.message : String(e);
            }
          }
        }
      }
    }

    // Armar pool de artefactos por ABI para sumar variantes compat multi-SDK si hace falta.
    const abiPool = { arm64_v8a: [], armeabi_v7a: [] };
    if (built.universal) {
      abiPool.arm64_v8a.push({ ...built.universal, abiKey: "arm64_v8a", _fromUniversal: true });
      abiPool.armeabi_v7a.push({ ...built.universal, abiKey: "armeabi_v7a", _fromUniversal: true });
    } else {
      for (const abiKey of PROFILE_ORDER) {
        if (built[abiKey]) {
          abiPool[abiKey].push(built[abiKey]);
        } else if (reused[abiKey]) {
          abiPool[abiKey].push(wrapReusedVariant(reused[abiKey], abiKey));
        }
      }
    }
    for (const extra of compatMirrorBuilt) {
      if (abiPool[extra.abiKey]) {
        abiPool[extra.abiKey].push(extra.artifact);
      }
    }

    // Determinar set confiable de firmas y preservar compat legacy <= 28 existente cuando coincida firma.
    const primarySignersSet = new Set();
    for (const x of [...abiPool.arm64_v8a, ...abiPool.armeabi_v7a]) {
      for (const h of getVariantSigners(x)) primarySignersSet.add(h);
    }
    if (primarySignersSet.size === 0 && !existingSignerConflict) {
      for (const h of existingSigners) primarySignersSet.add(h);
    }
    const primarySigner = Array.from(primarySignersSet)[0] || null;

    if (!force && existing && existing.variants && !existingSignerConflict) {
      for (const abiKey of PROFILE_ORDER) {
        for (const v of Object.values(existing.variants)) {
          if (!isVariantSchemaComplete(v) || !variantCoversAbi(v, abiKey)) continue;
          const ms = Number(v.minSdk || 0);
          if (ms > 0 && ms < FLEET_COMPAT_SDK) {
            const vSigners = getVariantSigners(v);
            if (signersCompatible(vSigners, primarySignersSet)) {
              abiPool[abiKey].push(wrapReusedVariant(v, abiKey));
            }
          }
        }
      }
    }

    // Resolver variantes de compatibilidad multi-SDK (ej. minSdk=32 en Play SDK34 -> buscar en SDK29/SDK30/SDK28/SDK24).
    let compatChecked = !allowAurora;
    let compatHadError = false;
    const compatQueueByAbi = { arm64_v8a: [], armeabi_v7a: [] };
    for (const abiKey of PROFILE_ORDER) {
      const pool = abiPool[abiKey];
      const curMinSdk = lowestPositiveMinSdk(pool);
      const wantTargets = [];
      if (pool.length === 0) {
        wantTargets.push(requestedSdk > 0 ? requestedSdk : FLEET_COMPAT_SDK);
      } else {
        if (curMinSdk > FLEET_COMPAT_SDK) {
          wantTargets.push(FLEET_COMPAT_SDK);
        }
        if (requestedSdk > 0 && (curMinSdk === 0 ? false : curMinSdk > requestedSdk) && requestedSdk < FLEET_COMPAT_SDK) {
          wantTargets.push(requestedSdk);
        } else if (requestedSdk === FLEET_COMPAT_FALLBACK_SDK && curMinSdk > FLEET_COMPAT_FALLBACK_SDK) {
          wantTargets.push(FLEET_COMPAT_FALLBACK_SDK);
        }
      }
      compatQueueByAbi[abiKey] = Array.from(new Set(wantTargets));
    }

    const needsAnyCompat = allowAurora && PROFILE_ORDER.some((abi) => compatQueueByAbi[abi].length > 0);
    if (needsAnyCompat) {
      if (!activeSessions && typeof getSessions === "function") {
        try {
          activeSessions = await getSessions();
        } catch (e) {
          errorsBySource.aurora = e && e.message ? e.message : String(e);
        }
      }
      if (activeSessions) {
        if (typeof onAuroraUsed === "function") onAuroraUsed(packageName);
        for (const abiKey of PROFILE_ORDER) {
          const targets = compatQueueByAbi[abiKey];
          for (const target of targets) {
            const candidateProfiles = [compatProfileKeyForSdk(abiKey, target)];
            if (target === FLEET_COMPAT_SDK) {
              candidateProfiles.push(compatProfileKeyForSdk(abiKey, FLEET_COMPAT_FALLBACK_SDK));
            }
            for (const compatProfileKey of candidateProfiles) {
              const client = await resolveProfileClient(activeSessions, compatProfileKey);
              if (!client) continue;
              try {
                const cDet = await client.details(packageName);
                detailsByAbi[compatProfileKey] = cDet;
                if (!force && existing && existing.status === "ready" && !existingSignerConflict) {
                  const reusedCompat = findMatchingExistingVariant(
                    existing,
                    abiKey,
                    cDet.versionCode,
                    primarySignersSet,
                    target === FLEET_COMPAT_SDK ? FLEET_COMPAT_FALLBACK_SDK : target
                  );
                  if (reusedCompat && Number(reusedCompat.minSdk || 0) <= target) {
                    abiPool[abiKey].push(wrapReusedVariant(reusedCompat, abiKey));
                    compatChecked = true;
                    break;
                  }
                }
                const cArtifact = await buildVariantArtifact(client, packageName, cDet, workDir, abiKey, compatProfileKey);
                const cSigners = getVariantSigners(cArtifact);
                if (primarySignersSet.size > 0 && cSigners.size > 0 && !signersCompatible(cSigners, primarySignersSet) && cArtifact.source !== "aurora") {
                  await fs.promises.unlink(cArtifact.filePath).catch(() => {});
                  continue;
                }
                abiPool[abiKey].push(cArtifact);
                compatChecked = true;
                if (cArtifact.minSdk <= 0 || cArtifact.minSdk <= target) {
                  break;
                }
              } catch (e) {
                compatHadError = true;
                errorsBySource.auroraCompat = e && e.message ? e.message : String(e);
              }
            }
          }
        }
      }
    }

    // Si se pudo rehacer una arquitectura pero no la de la copia denunciada, esa copia se conserva: que
    // UN celular no la haya podido bajar no es motivo para sacársela a los demás.
    if (abiPool.arm64_v8a.length + abiPool.armeabi_v7a.length > 0) {
      for (const v of brokenVariants) {
        if (!isVariantSchemaComplete(v)) continue;
        for (const abiKey of PROFILE_ORDER) {
          if (abiPool[abiKey].length === 0 && variantCoversAbi(v, abiKey)) {
            abiPool[abiKey].push(wrapReusedVariant(v, abiKey));
          }
        }
      }
    }

    const auroraMaxVc = Object.values(detailsByAbi).reduce((mx, d) => Math.max(mx, Number(d.versionCode || 0)), 0);
    const auroraVn = (Object.values(detailsByAbi).find((d) => Number(d.versionCode || 0) === auroraMaxVc) || {}).versionName || "";
    const latestKnownVc = Math.max(knownMirrorVc, auroraMaxVc, existingVc);
    const latestKnownVn = auroraMaxVc >= knownMirrorVc && auroraVn ? auroraVn : (knownMirrorVn || (existing && existing.versionName) || "");

    const cleanPool64 = dedupeAbiCandidates(abiPool.arm64_v8a);
    const cleanPool32 = dedupeAbiCandidates(abiPool.armeabi_v7a);
    if (cleanPool64.length === 0 && cleanPool32.length === 0) {
      const nextFailCount = Number((existing && existing.failCount) || 0) + 1;
      const errMsg =
        errorsBySource.apkpure ||
        errorsBySource.aptoide ||
        errorsBySource.fdroid ||
        errorsBySource.aurora ||
        errorsBySource.auroraCompat ||
        "No se pudo descargar el APK desde ningún servidor.";
      if (stored && stored.variants && Object.keys(stored.variants).length > 0) {
        const upd = { lastSyncError: errMsg, lastSyncAttemptAt: now, failCount: nextFailCount, lastFailedAt: now };
        if (markDemand) upd.demandSyncedAt = now;
        if (latestKnownVc > 0) {
          upd.latestVersionCode = latestKnownVc;
          if (latestKnownVn) upd.latestVersionName = latestKnownVn;
        }
        await pkgRef.update(upd);
      } else if (latestKnownVc > 0) {
        // Sin binario en servidor pero sabemos versión nueva -> permitir aviso y fallback a Google Play
        await pkgRef.set({
          packageName,
          title: (Object.values(detailsByAbi)[0] && Object.values(detailsByAbi)[0].title) || (existing && existing.title) || packageName,
          versionCode: latestKnownVc,
          latestVersionCode: latestKnownVc,
          versionName: latestKnownVn,
          latestVersionName: latestKnownVn,
          status: "play_fallback",
          error: errMsg,
          updatedAt: now,
          failCount: nextFailCount,
          lastFailedAt: now,
        });
      } else {
        await pkgRef.set({
          packageName,
          title: (existing && existing.title) || packageName,
          status: "error",
          error: errMsg,
          updatedAt: now,
          failCount: nextFailCount,
          lastFailedAt: now,
        });
      }
      return {
        packageName,
        ok: false,
        error: errMsg,
        errorsBySource,
        latestVersionCode: latestKnownVc,
        preservedPrevious: !!(stored && stored.variants),
      };
    }

    const variants = {};
    const keepPaths = new Set();

    const leg64 = pickLegacyVariantCandidate(cleanPool64);
    const leg32 = pickLegacyVariantCandidate(cleanPool32);

    const universalOnlySame =
      (built.universal && cleanPool64.length === 1 && cleanPool32.length === 1) ||
      (cleanPool64.length === 1 &&
        cleanPool32.length === 1 &&
        cleanPool64[0].sha256 === cleanPool32[0].sha256 &&
        cleanPool64[0].versionCode === cleanPool32[0].versionCode);

    if (universalOnlySame && cleanPool64[0]) {
      const u = cleanPool64[0];
      const mat = await materializeVariant(bucket, key, "universal", u, ["arm64-v8a", "armeabi-v7a"]);
      const collapsedAbis = new Set(built.universal && Array.isArray(built.universal.abis) && built.universal.abis.length ? built.universal.abis : ["arm64-v8a", "armeabi-v7a"]);
      if (!built.universal) {
        for (const x of [...cleanPool64, ...cleanPool32]) {
          for (const a of x.abis || []) collapsedAbis.add(a);
        }
        collapsedAbis.add("arm64-v8a");
        collapsedAbis.add("armeabi-v7a");
      }
      mat.variant.abis = Array.from(collapsedAbis);
      variants.universal = mat.variant;
      keepPaths.add(mat.keepPath);
    } else {
      const legacyCanCollapse = !!(
        leg64 &&
        leg32 &&
        leg64.sha256 === leg32.sha256 &&
        leg64.versionCode === leg32.versionCode
      );
      if (legacyCanCollapse) {
        const mat = await materializeVariant(bucket, key, "universal", leg64, ["arm64-v8a", "armeabi-v7a"]);
        mat.variant.abis = ["arm64-v8a", "armeabi-v7a"];
        variants.universal = mat.variant;
        keepPaths.add(mat.keepPath);
      }

      const poolByAbi = { arm64_v8a: cleanPool64, armeabi_v7a: cleanPool32 };
      for (const abiKey of PROFILE_ORDER) {
        const leg = abiKey === "arm64_v8a" ? leg64 : leg32;
        for (const item of poolByAbi[abiKey]) {
          const isLeg = leg && item === leg;
          if (isLeg && legacyCanCollapse) continue;
          let varKey = isLeg
            ? abiKey
            : `${abiKey}_sdk${Number(item.minSdk || 0) > 0 ? Number(item.minSdk) : "compat"}`;
          if (variants[varKey]) {
            varKey = `${varKey}_vc${item.versionCode}`;
          }
          const mat = await materializeVariant(bucket, key, varKey, item, DEVICE_PROFILES[abiKey].abis);
          variants[varKey] = mat.variant;
          keepPaths.add(mat.keepPath);
        }
      }
    }

    const variantValues = Object.values(variants);
    const highestBuiltVariant = [...variantValues].sort((a, b) => Number(b.versionCode || 0) - Number(a.versionCode || 0))[0];
    const primaryVariant = variants.universal || variants.arm64_v8a || variants.armeabi_v7a || highestBuiltVariant;
    const primarySource = (primaryVariant && primaryVariant.source) || "aurora";
    const resolvedTitle =
      (built.universal && built.universal.title) ||
      (built.arm64_v8a && built.arm64_v8a.title) ||
      (built.armeabi_v7a && built.armeabi_v7a.title) ||
      ([...cleanPool64, ...cleanPool32].find((x) => x && x.title)?.title) ||
      (foundProbes[0] && foundProbes[0].probe.title) ||
      (existing && existing.title) ||
      packageName;

    const topVc = highestBuiltVariant ? Number(highestBuiltVariant.versionCode) : primaryVariant.versionCode;
    const topVn = (highestBuiltVariant && highestBuiltVariant.versionName) || primaryVariant.versionName || "";

    const demandTs = markDemand
      ? now
      : (shouldRetainDemandEntry(existing, now) ? Number(existing.demandSyncedAt) : 0);

    const node = {
      packageName,
      title: resolvedTitle,
      versionCode: topVc,
      versionName: topVn,
      latestVersionCode: Math.max(latestKnownVc, topVc),
      latestVersionName: latestKnownVn || topVn,
      primarySource,
      status: "ready",
      updatedAt: now,
      ...(demandTs > 0 ? { demandSyncedAt: demandTs } : {}),
      ...(!compatHadError && (compatChecked || !needsAnyCompat) ? { compatCheckedAt: now } : {}),
      hasObb: [...cleanPool64, ...cleanPool32].some((b) => !!b.hasObb),
      variants,
    };
    await pkgRef.set(node);
    await deleteObsoleteObjects(bucket, `aurora/${key}/`, keepPaths, { now });
    return {
      packageName,
      ok: true,
      upToDate: false,
      source: primarySource,
      versionCode: node.versionCode,
      versionName: node.versionName,
      variants: Object.keys(variants),
    };
  } finally {
    await fs.promises.rm(workDir, { recursive: true, force: true }).catch(() => {});
  }
}

async function deletePackageArtifacts({ packageName, db, bucket }) {
  const key = pkgKey(packageName);
  await db.ref(`auroraStore/packages/${key}`).remove();
  await deleteObsoleteObjects(bucket, `aurora/${key}/`, new Set());
}

/**
 * Barrido global sobre `aurora/`: elimina artefactos huérfanos ya vencidos (pasados `graceMs`)
 * que no estén referenciados en ninguna variante activa de `auroraStore/packages` ni `storeApps`.
 */
async function purgeExpiredObsoleteAuroraObjects({ db, bucket, graceMs = GCS_OBSOLETE_GRACE_MS, now = Date.now() } = {}) {
  if (!db || !bucket) return { checked: 0, deleted: 0, skippedGrace: 0, freedBytes: 0 };
  try {
    const [pkgSnap, storeSnap] = await Promise.all([
      db.ref("auroraStore/packages").once("value"),
      db.ref("storeApps").once("value"),
    ]);
    const pkgs = pkgSnap.val();
    if (!pkgs || typeof pkgs !== "object") {
      return { checked: 0, deleted: 0, skippedGrace: 0, freedBytes: 0 };
    }
    const keepPaths = new Set();
    for (const [key, pkgObj] of Object.entries(pkgs)) {
      if (!pkgObj || !pkgObj.variants || typeof pkgObj.variants !== "object") continue;
      for (const [vKey, v] of Object.entries(pkgObj.variants)) {
        if (!v || typeof v !== "object") continue;
        const sp = storagePathFromVariant(v, key, vKey);
        if (sp) keepPaths.add(sp);
      }
    }
    const storeApps = storeSnap.val() || {};
    for (const app of Object.values(storeApps)) {
      if (!app || typeof app !== "object") continue;
      if (typeof app.storagePath === "string" && app.storagePath) keepPaths.add(app.storagePath);
      if (typeof app.apkUrl === "string") {
        const idx = app.apkUrl.indexOf("aurora/");
        if (idx >= 0) keepPaths.add(app.apkUrl.slice(idx));
      }
    }
    return await deleteObsoleteObjects(bucket, "aurora/", keepPaths, { graceMs, now });
  } catch (_) {
    return { checked: 0, deleted: 0, skippedGrace: 0, freedBytes: 0 };
  }
}

const NON_STORE_USER_PREFIXES = [
  "android.",
  "com.android.",
  "com.sec.android.",
  "com.samsung.android.",
  "com.mediatek.",
  "com.qualcomm.",
  "com.qti.",
  "com.unisoc.",
  "com.sprd.",
  "com.miui.",
  "com.xiaomi.",
  "org.lineageos.",
  "com.topjohnwu.magisk",
  "ax.nd.",
  "com.ejemplo.",
  "com.kosherbooki.",
  "com.lockfox.",
  "com.kosherview",
  "com.tripleu.",
  "com.cybercat.",
  "com.dl.guard.lock",
  "com.facelock.guard",
  "com.waze.PLUS",
];

function isNonStoreFleetJunk(pkg) {
  if (UPDATABLE_SYSTEM_ALLOWLIST.has(pkg) || pkg === ANDROID_AUTO_PKG) return false;
  return NON_STORE_USER_PREFIXES.some((prefix) =>
    prefix.endsWith(".") ? pkg.startsWith(prefix) : pkg === prefix || pkg.startsWith(prefix + ".")
  );
}

/**
 * Recolecta todos los paquetes activos que el servidor sincroniza cada 12h:
 *   1. Apps activas (no bloqueadas) en globalSettings/playStore/apps
 *   2. Apps extras (no bloqueadas) en devices/<id>/playStoreExtras
 *   3. Android Auto (com.google.android.projection.gearhead) salvo que esté bloqueado
 *   4. Apps de usuario no bloqueadas ni críticas (y allowlist de sistema actualizables) instaladas en la flota
 */
async function collectCatalogPackages(
  db,
  neverOffered = new Set(),
  { includeFleetInstalled = false, maxFleetExtras = 120 } = {}
) {
  const catalogPkgs = new Set();
  const blockedPkgs = new Set();

  const [globalSnap, devicesSnap, wlCustomSnap] = await Promise.all([
    db.ref("globalSettings/playStore/apps").once("value"),
    db.ref("devices").once("value"),
    db.ref("globalSettings/whitelist/customApps").once("value"),
  ]);

  const globalApps = globalSnap.val() || {};
  for (const [k, entry] of Object.entries(globalApps)) {
    if (!entry || typeof entry !== "object") continue;
    const pkg = typeof entry.packageName === "string" && entry.packageName.trim() ? entry.packageName.trim() : k.replace(/_/g, ".");
    const status = String(entry.status || "enabled").trim().toLowerCase();
    if (status === "blocked") {
      blockedPkgs.add(pkg);
      continue;
    }
    if (PKG_RE.test(pkg) && !neverOffered.has(pkg)) catalogPkgs.add(pkg);
  }

  // Paquetes prohibidos globalmente en lista blanca nunca se pre-sincronizan para la flota como extras
  const wlCustom = wlCustomSnap.val() || {};
  const wlGloballyBlocked = new Set();
  for (const [k, entry] of Object.entries(wlCustom)) {
    if (entry && entry.state === "block") {
      wlGloballyBlocked.add(entry.packageName || k.replace(/_/g, "."));
    }
  }

  const devices = devicesSnap.val() || {};
  const fleetCounts = new Map();

  for (const dev of Object.values(devices)) {
    if (!dev || typeof dev !== "object") continue;

    const extras = dev.playStoreExtras;
    if (extras && typeof extras === "object") {
      for (const [k, entry] of Object.entries(extras)) {
        if (!entry || typeof entry !== "object") continue;
        const pkg = typeof entry.packageName === "string" && entry.packageName.trim() ? entry.packageName.trim() : k.replace(/_/g, ".");
        const status = String(entry.status || "enabled").trim().toLowerCase();
        if (status === "blocked") continue;
        if (PKG_RE.test(pkg) && !neverOffered.has(pkg)) catalogPkgs.add(pkg);
      }
    }

    if (includeFleetInstalled && dev.apps && typeof dev.apps === "object") {
      const seenInDev = new Set();
      for (const [k, app] of Object.entries(dev.apps)) {
        if (!app || typeof app !== "object") continue;
        const pkg = typeof app.packageName === "string" && app.packageName.trim()
          ? app.packageName.trim()
          : k.replace(/_/g, ".");
        if (!PKG_RE.test(pkg) || seenInDev.has(pkg)) continue;
        seenInDev.add(pkg);

        if (neverOffered.has(pkg) || ANDROID_AUTO_STUB_PACKAGES.has(pkg) || SYSTEM_EXCLUDE_PACKAGES.has(pkg)) continue;
        if (pkg.startsWith("com.google.android.trichromelibrary")) continue;
        if (blockedPkgs.has(pkg) || wlGloballyBlocked.has(pkg)) continue;
        if (app.isHidden || app.isSuspended || app.isCritical) continue;

        const isUserApp = app.appType === "Usuario";
        const isAllowedSys = UPDATABLE_SYSTEM_ALLOWLIST.has(pkg);
        if (!isUserApp && !isAllowedSys) continue;
        if (!catalogPkgs.has(pkg) && isNonStoreFleetJunk(pkg)) continue;

        fleetCounts.set(pkg, (fleetCounts.get(pkg) || 0) + 1);
      }
    }
  }

  // Android Auto disponible universalmente salvo bloqueo explícito global
  if (!neverOffered.has(ANDROID_AUTO_PKG) && !blockedPkgs.has(ANDROID_AUTO_PKG) && !wlGloballyBlocked.has(ANDROID_AUTO_PKG)) {
    catalogPkgs.add(ANDROID_AUTO_PKG);
  }

  const primarySorted = Array.from(catalogPkgs).sort();
  if (!includeFleetInstalled || fleetCounts.size === 0) {
    return primarySorted;
  }

  const fleetExtras = Array.from(fleetCounts.entries())
    .filter(([pkg]) => !catalogPkgs.has(pkg))
    .sort((a, b) => (b[1] - a[1]) || a[0].localeCompare(b[0]))
    .slice(0, Math.max(0, maxFleetExtras))
    .map(([pkg]) => pkg);

  return primarySorted.concat(fleetExtras);
}

function shouldSkipErrorBackoff(entry, now = Date.now()) {
  if (!entry || entry.status === "ready") return false;
  if (entry.variants && Object.values(entry.variants).some(hasValidVariantPayload)) return false;
  const failCount = Math.max(1, Number(entry.failCount || 1));
  const lastFailed = Number(entry.lastFailedAt || entry.updatedAt || 0);
  if (lastFailed <= 0 || now < lastFailed) return false;
  const waitMs = Math.min(ERROR_BACKOFF_MAX_MS, ERROR_BACKOFF_BASE_MS * Math.pow(2, Math.min(6, failCount - 1)));
  return now - lastFailed < waitMs;
}

function packageSyncPriority(pkg, existingMap, index = 0) {
  const entry = existingMap && existingMap[pkgKey(pkg)];
  if (!entry) {
    return { tier: 0, ts: index };
  }
  if (entry.status !== "ready" || !entry.variants || !Object.values(entry.variants).some(hasValidVariantPayload)) {
    const attemptAt = Number((entry && (entry.lastFailedAt || entry.lastSyncAttemptAt || entry.updatedAt)) || 0);
    return { tier: 3, ts: attemptAt };
  }
  const vals = Object.values(entry.variants).filter(hasValidVariantPayload);
  const schemaIncomplete = vals.some((v) => typeof v.minSdk !== "number");
  const signerConflict = hasSignerMismatch(entry.variants);
  const needsFleetCompat =
    !entry.compatCheckedAt &&
    !hasCompleteAbiCoverage(entry.variants, "arm64_v8a", 0, FLEET_COMPAT_SDK) &&
    !hasCompleteAbiCoverage(entry.variants, "armeabi_v7a", 0, FLEET_COMPAT_SDK);
  if (schemaIncomplete || signerConflict || needsFleetCompat) {
    return { tier: 1, ts: Number(entry.updatedAt || 0) };
  }
  // Dar prioridad a apps en Aurora para migrarlas a espejos gratuitos cuanto antes
  if (entry.primarySource === "aurora") {
    return { tier: 2, ts: Number(entry.updatedAt || 0) };
  }
  return { tier: 4, ts: Number(entry.updatedAt || 0) };
}

/**
 * Ordena paquetes anti-inanición: primero nunca sincronizados, luego reparación multi-SDK/firma,
 * luego migración Aurora -> espejos, luego reintentos de fallos previos, y finalmente espejos sanos.
 */
function orderPackagesForSync(pkgs, existingMap = {}) {
  return (pkgs || [])
    .map((pkg, idx) => ({ pkg, idx, p: packageSyncPriority(pkg, existingMap, idx) }))
    .sort((a, b) => {
      if (a.p.tier !== b.p.tier) return a.p.tier - b.p.tier;
      if (a.p.ts !== b.p.ts) return a.p.ts - b.p.ts;
      return a.idx - b.idx;
    })
    .map((x) => x.pkg);
}

/**
 * Rellena `signerSha256s` inspeccionando directamente los archivos ya guardados en GCS
 * (sin llamadas externas ni gasto de cuota de Aurora).
 */
async function backfillVariantSigners({ db, bucket, limit = 50, onlyMissing = true } = {}) {
  const snap = await db.ref("auroraStore/packages").once("value");
  const all = snap.val() || {};
  const tmpRoot = await fs.promises.mkdtemp(path.join(os.tmpdir(), "sig-backfill-"));
  const updated = [];
  const errors = [];
  let scanned = 0;

  try {
    for (const [key, pkgObj] of Object.entries(all)) {
      if (!pkgObj || !pkgObj.variants || typeof pkgObj.variants !== "object") continue;
      const pkgUpdates = {};
      for (const [vKey, v] of Object.entries(pkgObj.variants)) {
        if (!hasValidVariantPayload(v)) continue;
        if (onlyMissing && Array.isArray(v.signerSha256s) && v.signerSha256s.length > 0) continue;
        const sp = storagePathFromVariant(v, key, vKey);
        if (!sp) continue;
        const localFile = path.join(tmpRoot, `${key}_${vKey}.${v.bundleFormat === "apk" ? "apk" : "apks"}`);
        try {
          await bucket.file(sp).download({ destination: localFile });
          const inspected = await apkInspect.inspectAndRepackArtifact(
            localFile,
            pkgObj.packageName || key.replace(/_/g, "."),
            tmpRoot
          );
          if (inspected.filePath && inspected.filePath !== localFile) {
            await fs.promises.unlink(inspected.filePath).catch(() => {});
          }
          const sigs = Array.isArray(inspected.signerSha256s) && inspected.signerSha256s.length > 0
            ? inspected.signerSha256s
            : (inspected.signerSha256 ? [inspected.signerSha256] : []);
          if (sigs.length > 0) {
            pkgUpdates[`variants/${vKey}/signerSha256s`] = sigs;
            if (!v.signerSha256 && inspected.signerSha256) {
              pkgUpdates[`variants/${vKey}/signerSha256`] = inspected.signerSha256;
            }
          }
        } catch (e) {
          errors.push({ key, vKey, error: e && e.message ? e.message : String(e) });
        } finally {
          await fs.promises.unlink(localFile).catch(() => {});
        }
      }
      if (Object.keys(pkgUpdates).length > 0) {
        await db.ref(`auroraStore/packages/${key}`).update(pkgUpdates);
        updated.push(key);
        scanned++;
        if (limit > 0 && scanned >= limit) break;
      }
    }
  } finally {
    await fs.promises.rm(tmpRoot, { recursive: true, force: true }).catch(() => {});
  }
  return { updatedCount: updated.length, updated, errors };
}

module.exports = {
  STORE_APKS_BUCKET,
  PROFILE_ORDER,
  ANDROID_AUTO_PKG,
  UPDATABLE_SYSTEM_ALLOWLIST,
  ANDROID_AUTO_STUB_PACKAGES,
  SYSTEM_EXCLUDE_PACKAGES,
  FLEET_COMPAT_SDK,
  GCS_OBSOLETE_GRACE_MS,
  DEMAND_CACHE_TTL_MS,
  AURORA_RECHECK_INTERVAL_MS,
  ERROR_BACKOFF_BASE_MS,
  ERROR_BACKOFF_MAX_MS,
  pkgKey,
  sanitizeSplitEntryName,
  maskEmail,
  maskSecretStatus,
  createSessionsForSecret,
  fileSha256,
  getVariantSigners,
  signersCompatible,
  hasSignerMismatch,
  shouldSkipErrorBackoff,
  shouldRetainDemandEntry,
  syncSinglePackage,
  deletePackageArtifacts,
  purgeExpiredObsoleteAuroraObjects,
  isNonStoreFleetJunk,
  variantUsesUrl,
  collectCatalogPackages,
  orderPackagesForSync,
  backfillVariantSigners,
};
