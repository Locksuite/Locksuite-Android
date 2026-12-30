"use strict";

/**
 * Dispenser multi-cuenta y caché de sesiones Google Play FDFE para Camino A
 * (descarga directa desde los servidores de Google Play en cada celular).
 *
 * Nunca expone `aasToken` ni `email` al cliente Android.
 * Mantiene fallback automático a la cuenta única legada `serverSecrets/aurora`
 * cuando `serverSecrets/auroraPool` todavía está vacío.
 */
const crypto = require("crypto");
const auroraDevices = require("./aurora_devices");
const auroraGPlay = require("./aurora_gplay");

const POOL_PATH = "serverSecrets/auroraPool";
const LEGACY_PATH = "serverSecrets/aurora";
const LEGACY_STATS_PATH = "auroraStore/meta/legacyPoolStats";
const CHECKIN_CACHE_PATH = "serverSecrets/auroraCheckinCache";
const RATE_LIMIT_PATH = "serverSecrets/dispenserLimits";
// B.173: qué cuenta se le entregó por última vez a cada equipo, y qué equipos tuvieron problemas con
// cada cuenta en la última media hora. Ver noteDeviceTrouble().
const GRANTS_PATH = "serverSecrets/dispenserGrants";
const TROUBLE_PATH = "serverSecrets/dispenserTrouble";

const CHECKIN_TTL_MS = 24 * 3600 * 1000;
const AUTH_TOKEN_TTL_MS = 40 * 60 * 1000;
const AUTH_EXPIRY_SKEW_MS = 60 * 1000;
const DEVICE_WINDOW_MS = 3600 * 1000;
const DEVICE_MAX_PER_HOUR = 20;
const COOLDOWN_BASE_MS = 15 * 60 * 1000;
const COOLDOWN_AUTH_BASE_MS = 30 * 60 * 1000;
const COOLDOWN_MAX_MS = 6 * 3600 * 1000;
const MAX_ACCOUNTS_TO_TRY = 3;
const GRANT_TTL_MS = 2 * 3600 * 1000;
const TROUBLE_WINDOW_MS = 30 * 60 * 1000;
const TROUBLE_MIN_DEVICES = 2;

const SLOT_ID_RE = /^[a-zA-Z0-9_-]{1,64}$/;

// Caché en memoria por instancia Cloud Run: "${slotId}:${gsfId}" -> { authToken, expiresAt }
const authTokenCache = new Map();

function clearMemoryCache() {
  authTokenCache.clear();
}

function clearSlotMemoryCache(slotId) {
  const prefix = `${slotId}:`;
  for (const key of Array.from(authTokenCache.keys())) {
    if (key.startsWith(prefix)) authTokenCache.delete(key);
  }
}

function sanitizeSlotId(raw) {
  if (typeof raw !== "string") return "";
  const trimmed = raw.trim();
  return SLOT_ID_RE.test(trimmed) ? trimmed : "";
}

function computeSlotIdForEmail(email) {
  const norm = String(email || "").trim().toLowerCase();
  return "acct_" + crypto.createHash("sha256").update(norm, "utf8").digest("hex").slice(0, 8);
}

function isAuthErrorReason(reason, httpStatus = 0) {
  if (Number(httpStatus) === 401) return true;
  const txt = String(reason || "").toLowerCase();
  return (
    txt.includes("badauthentication") ||
    txt.includes("needsbrowser") ||
    txt.includes("invalid token") ||
    txt.includes("http 401") ||
    txt.includes("401")
  );
}

function computeCooldownMs(consecutiveErrors, reason = "", httpStatus = 0) {
  const n = Math.max(1, Math.floor(Number(consecutiveErrors || 1)));
  const base = isAuthErrorReason(reason, httpStatus) ? COOLDOWN_AUTH_BASE_MS : COOLDOWN_BASE_MS;
  return Math.min(COOLDOWN_MAX_MS, base * Math.pow(2, Math.min(6, n - 1)));
}

function truncateError(err) {
  const msg = err && err.message ? err.message : String(err || "Error desconocido");
  return msg.replace(/aas_et\/[^\s"']+/gi, "[redacted]").slice(0, 220);
}

async function loadPoolAccounts(db) {
  const [poolSnap, legacySnap, legacyStatsSnap] = await Promise.all([
    db.ref(POOL_PATH).once("value"),
    db.ref(LEGACY_PATH).once("value"),
    db.ref(LEGACY_STATS_PATH).once("value"),
  ]);

  const pool = poolSnap.val();
  const list = [];
  if (pool && typeof pool === "object") {
    for (const [rawKey, entry] of Object.entries(pool)) {
      if (!entry || typeof entry !== "object") continue;
      const slotId = sanitizeSlotId(rawKey);
      if (!slotId) continue;
      const aasToken = typeof entry.aasToken === "string" ? entry.aasToken.trim() : "";
      const email = typeof entry.email === "string" ? entry.email.trim() : "";
      if (!aasToken) continue;
      list.push({
        slotId,
        email,
        aasToken,
        enabled: entry.enabled !== false,
        useCount: Number(entry.useCount || 0) || 0,
        lastUsedAt: Number(entry.lastUsedAt || 0) || 0,
        consecutiveErrors: Number(entry.consecutiveErrors || 0) || 0,
        cooldownUntil: Number(entry.cooldownUntil || 0) || 0,
        lastError: entry.lastError || null,
        lastSuccessAt: Number(entry.lastSuccessAt || 0) || 0,
        addedAt: Number(entry.addedAt || 0) || 0,
        isLegacy: false,
      });
    }
  }

  if (list.length > 0) return list;

  // Fallback transparente a serverSecrets/aurora si aún no se cargó auroraPool.
  const legacy = legacySnap.val();
  if (
    legacy &&
    typeof legacy === "object" &&
    String(legacy.mode || "").toLowerCase() === "aas" &&
    typeof legacy.aasToken === "string" &&
    legacy.aasToken.trim() &&
    typeof legacy.email === "string" &&
    legacy.email.trim()
  ) {
    const stats = (legacyStatsSnap && legacyStatsSnap.val()) || {};
    list.push({
      slotId: "legacy",
      email: legacy.email.trim(),
      aasToken: legacy.aasToken.trim(),
      enabled: stats.enabled !== false,
      useCount: Number(stats.useCount || 0) || 0,
      lastUsedAt: Number(stats.lastUsedAt || 0) || 0,
      consecutiveErrors: Number(stats.consecutiveErrors || 0) || 0,
      cooldownUntil: Number(stats.cooldownUntil || 0) || 0,
      lastError: stats.lastError || null,
      lastSuccessAt: Number(stats.lastSuccessAt || 0) || 0,
      addedAt: Number(legacy.updatedAt || 0) || 0,
      isLegacy: true,
    });
  }
  return list;
}

function selectAccountCandidates(accounts, { now = Date.now(), excludeSlot = "" } = {}) {
  const ready = (accounts || []).filter(
    (a) => a && a.enabled !== false && a.aasToken && Number(a.cooldownUntil || 0) <= now
  );
  if (ready.length === 0) return [];
  const ex = sanitizeSlotId(excludeSlot);
  const preferred = ex ? ready.filter((a) => a.slotId !== ex) : ready;
  const target = preferred.length > 0 ? preferred : ready;
  return [...target].sort((a, b) => {
    const luDiff = Number(a.lastUsedAt || 0) - Number(b.lastUsedAt || 0);
    if (luDiff !== 0) return luDiff;
    const ucDiff = Number(a.useCount || 0) - Number(b.useCount || 0);
    if (ucDiff !== 0) return ucDiff;
    return String(a.slotId).localeCompare(String(b.slotId));
  });
}

function selectAccount(accounts, opts = {}) {
  const list = selectAccountCandidates(accounts, opts);
  return list.length > 0 ? list[0] : null;
}

async function reserveDeviceDispenserSlot(db, deviceId, now = Date.now()) {
  const ref = db.ref(`${RATE_LIMIT_PATH}/${deviceId}`);
  let allowed = true;
  let retryAfterSec = 0;

  await ref.transaction((cur) => {
    const list = Array.isArray(cur)
      ? cur
      : (cur && typeof cur === "object" ? Object.values(cur) : []);
    const recent = list
      .map(Number)
      .filter((t) => Number.isFinite(t) && t > 0 && now - t < DEVICE_WINDOW_MS)
      .sort((a, b) => a - b);
    if (recent.length >= DEVICE_MAX_PER_HOUR) {
      allowed = false;
      const oldest = recent[0];
      retryAfterSec = Math.max(1, Math.ceil((DEVICE_WINDOW_MS - (now - oldest)) / 1000));
      return recent;
    }
    allowed = true;
    retryAfterSec = 0;
    recent.push(now);
    return recent;
  });

  return { allowed, retryAfterSec };
}

function statsRefForSlot(db, slotId, isLegacy) {
  return isLegacy || slotId === "legacy"
    ? db.ref(LEGACY_STATS_PATH)
    : db.ref(`${POOL_PATH}/${slotId}`);
}

async function recordAccountSuccess(db, account, now) {
  const ref = statsRefForSlot(db, account.slotId, account.isLegacy);
  const update = {
    lastUsedAt: now,
    lastSuccessAt: now,
    useCount: (Number(account.useCount || 0) || 0) + 1,
    consecutiveErrors: 0,
    cooldownUntil: 0,
    lastError: null,
  };
  await ref.update(update).catch(() => {});
}

async function recordAccountFailure(db, slotId, isLegacy, reason, httpStatus, now) {
  const ref = statsRefForSlot(db, slotId, isLegacy);
  const snap = await ref.once("value");
  const cur = (snap && snap.val()) || {};
  const nextErrors = (Number(cur.consecutiveErrors || 0) || 0) + 1;
  const cooldownMs = computeCooldownMs(nextErrors, reason, httpStatus);
  const cooldownUntil = now + cooldownMs;
  const cleanReason = truncateError(reason);
  await ref.update({
    consecutiveErrors: nextErrors,
    cooldownUntil,
    lastError: cleanReason,
    lastErrorAt: now,
  }).catch(() => {});
  return { consecutiveErrors: nextErrors, cooldownUntil, cooldownMs };
}

/**
 * A ESTE equipo le fue mal con una cuenta, y el motivo no prueba que la cuenta esté mal.
 *
 * Hasta el 30/12/2026 (B.173) alcanzaba con UN aviso para dejar la cuenta en descanso entre 15 minutos y
 * 6 horas PARA TODA LA FLOTA: un solo celular con mala conexión, detrás de una red que Google rechaza, o
 * alguien haciéndose pasar por un equipo, dejaba a todos sin descarga directa. Ahora hace falta que les
 * pase a [TROUBLE_MIN_DEVICES] equipos distintos en media hora; mientras tanto el error queda anotado
 * para que se vea en el panel. Los rechazos de la credencial misma (BadAuthentication y parecidos) no
 * pasan por acá: esos sí hablan de la cuenta y la frenan en el acto.
 */
async function noteDeviceTrouble(db, slotId, isLegacy, deviceId, reason, httpStatus, now) {
  const ref = db.ref(`${TROUBLE_PATH}/${slotId}`);
  let devices = 1;
  await ref.transaction((cur) => {
    const recent = {};
    for (const [id, at] of Object.entries(cur && typeof cur === "object" ? cur : {})) {
      if (now - Number(at || 0) < TROUBLE_WINDOW_MS) recent[id] = Number(at);
    }
    recent[deviceId] = now;
    devices = Object.keys(recent).length;
    return recent;
  });
  if (devices >= TROUBLE_MIN_DEVICES) {
    await ref.remove().catch(() => {});
    await recordAccountFailure(db, slotId, isLegacy, reason, httpStatus, now);
    return { cooled: true, devices };
  }
  await statsRefForSlot(db, slotId, isLegacy)
    .update({ lastError: truncateError(reason), lastErrorAt: now })
    .catch(() => {});
  return { cooled: false, devices };
}

async function dispenseToken({
  db,
  deviceId,
  deviceSpecs = {},
  excludeSlot = "",
  forceRefresh = false,
  fetchImpl = globalThis.fetch,
  now = Date.now(),
  GPlayClientClass = auroraGPlay.GPlayClient,
}) {
  const rate = await reserveDeviceDispenserSlot(db, deviceId, now);
  if (!rate.allowed) {
    return {
      ok: false,
      status: 429,
      code: "RATE_LIMITED",
      error: "Demasiadas solicitudes de token desde este equipo. Reintentá en unos minutos.",
      retryAfterSec: rate.retryAfterSec,
    };
  }

  const profile = auroraDevices.buildCustomDeviceProfile(deviceSpecs || {});
  const userAgent = auroraDevices.buildUserAgent(profile);
  const locale = profile.acceptLanguage || "es-AR";

  const accounts = await loadPoolAccounts(db);
  if (accounts.length === 0) {
    return {
      ok: false,
      status: 503,
      code: "NO_ACCOUNTS",
      error: "No hay cuentas Google Play configuradas en el servidor.",
    };
  }

  const candidates = selectAccountCandidates(accounts, { now, excludeSlot });
  if (candidates.length === 0) {
    const enabled = accounts.filter((a) => a.enabled !== false && a.aasToken);
    if (enabled.length === 0) {
      return {
        ok: false,
        status: 503,
        code: "NO_ACCOUNTS",
        error: "Todas las cuentas Google Play del pool están pausadas.",
      };
    }
    const minUntil = enabled.reduce((mn, a) => Math.min(mn, Number(a.cooldownUntil || 0)), Infinity);
    const retryAfterSec = Number.isFinite(minUntil) && minUntil > now
      ? Math.max(1, Math.ceil((minUntil - now) / 1000))
      : 60;
    return {
      ok: false,
      status: 503,
      code: "ALL_COOLDOWN",
      error: "Las cuentas Google Play están descansando temporalmente. Reintentá en unos minutos.",
      retryAfterSec,
    };
  }

  let lastErr = null;
  for (const account of candidates.slice(0, MAX_ACCOUNTS_TO_TRY)) {
    const cacheRef = db.ref(`${CHECKIN_CACHE_PATH}/${account.slotId}/${profile.profileKey}`);
    try {
      const cacheSnap = await cacheRef.once("value");
      const cached = (cacheSnap && cacheSnap.val()) || null;
      const cacheValid = !!(
        !forceRefresh &&
        cached &&
        Number(cached.expiresAt || 0) > now &&
        typeof cached.gsfId === "string" &&
        cached.gsfId.length > 0 &&
        typeof cached.deviceConfigToken === "string" &&
        cached.deviceConfigToken.length > 0 &&
        typeof cached.userAgent === "string" &&
        cached.userAgent.length > 0
      );

      let gsfId = "";
      let consistencyToken = "";
      let deviceConfigToken = "";
      let dfeCookie = "";
      let effectiveUa = userAgent;
      let authToken = "";
      let expiresAt = 0;

      if (cacheValid) {
        gsfId = cached.gsfId;
        consistencyToken = typeof cached.consistencyToken === "string" ? cached.consistencyToken : "";
        deviceConfigToken = cached.deviceConfigToken;
        dfeCookie = typeof cached.dfeCookie === "string" ? cached.dfeCookie : "";
        effectiveUa = cached.userAgent;

        const memKey = `${account.slotId}:${gsfId}`;
        const memHit = authTokenCache.get(memKey);
        if (memHit && memHit.authToken && memHit.expiresAt > now + AUTH_EXPIRY_SKEW_MS) {
          authToken = memHit.authToken;
          expiresAt = memHit.expiresAt;
        } else {
          const client = new GPlayClientClass({
            profile,
            email: account.email,
            aasToken: account.aasToken,
            locale: profile.locale || "es_AR",
            fetchImpl,
          });
          client.gsfIdHex = gsfId;
          client.consistencyToken = consistencyToken || null;
          client.deviceConfigToken = deviceConfigToken;
          client.dfeCookie = dfeCookie || null;
          authToken = await client.requestAuthToken();
          expiresAt = now + AUTH_TOKEN_TTL_MS;
          authTokenCache.set(memKey, { authToken, expiresAt });
        }
      } else {
        const client = new GPlayClientClass({
          profile,
          email: account.email,
          aasToken: account.aasToken,
          locale: profile.locale || "es_AR",
          fetchImpl,
        });
        await client.login();
        gsfId = client.gsfIdHex || "";
        consistencyToken = client.consistencyToken || "";
        deviceConfigToken = client.deviceConfigToken || "";
        dfeCookie = client.dfeCookie || "";
        authToken = client.authToken || "";
        effectiveUa = userAgent;
        expiresAt = now + AUTH_TOKEN_TTL_MS;

        if (!gsfId || !authToken || !deviceConfigToken) {
          throw new Error("Google Play no devolvió los tokens requeridos tras login().");
        }
        await cacheRef.set({
          gsfId,
          consistencyToken,
          deviceConfigToken,
          dfeCookie,
          userAgent: effectiveUa,
          profileKey: profile.profileKey,
          createdAt: now,
          expiresAt: now + CHECKIN_TTL_MS,
        });
        authTokenCache.set(`${account.slotId}:${gsfId}`, { authToken, expiresAt });
      }

      await recordAccountSuccess(db, account, now);
      await db.ref(`${GRANTS_PATH}/${deviceId}`).set({ slot: account.slotId, at: now }).catch(() => {});
      return {
        ok: true,
        status: 200,
        authToken,
        gsfId,
        consistencyToken,
        deviceConfigToken,
        dfeCookie,
        userAgent: effectiveUa,
        locale,
        expiresAt,
        accountSlot: account.slotId,
      };
    } catch (err) {
      lastErr = err;
      clearSlotMemoryCache(account.slotId);
      const msg = truncateError(err);
      if (isAuthErrorReason(msg)) {
        await recordAccountFailure(db, account.slotId, account.isLegacy, msg, 0, now);
      } else {
        // Un corte de red del servidor, o un equipo con datos raros que Google no acepta: no es (todavía)
        // culpa de la cuenta. Se prueba con la siguiente.
        await noteDeviceTrouble(db, account.slotId, account.isLegacy, deviceId, msg, 0, now);
      }
    }
  }

  return {
    ok: false,
    status: 503,
    code: "DISPENSER_FAILED",
    error: truncateError(lastErr || "No se pudo obtener una sesión de Google Play."),
  };
}

async function reportDispenserFailure({
  db,
  deviceId,
  accountSlot,
  httpStatus = 0,
  reason = "",
  now = Date.now(),
}) {
  const slotId = sanitizeSlotId(accountSlot);
  if (!slotId) return { ok: false, status: 400, error: "accountSlot inválido." };
  // Solo se le cree a un equipo sobre la cuenta que se le entregó hace poco, y una vez por entrega. (Las
  // entregas ya tienen tope por hora, así que esto también limita los avisos sin gastarle ese cupo.)
  const grantRef = db.ref(`${GRANTS_PATH}/${deviceId}`);
  const grant = (await grantRef.once("value")).val();
  if (!grant || grant.slot !== slotId || now - Number(grant.at || 0) > GRANT_TTL_MS) {
    return { ok: true, ignored: true };
  }
  await grantRef.remove().catch(() => {});
  clearSlotMemoryCache(slotId);
  const isLegacy = slotId === "legacy";
  if (!isLegacy) {
    const snap = await db.ref(`${POOL_PATH}/${slotId}`).once("value");
    if (!snap.exists()) return { ok: true, ignored: true };
  }
  const code = Number(httpStatus) || 0;
  const fullReason = code > 0 ? `HTTP ${code}: ${reason || "rechazado por Google Play"}` : (reason || "error reportado");
  // Lo que cuenta un celular nunca frena la cuenta por sí solo, ni siquiera un 401: si la credencial está
  // mal de verdad, el servidor lo comprueba solo al pedir el próximo token.
  const out = await noteDeviceTrouble(db, slotId, isLegacy, deviceId, fullReason, code, now);
  return { ok: true, cooled: out.cooled };
}

async function hasConfiguredAccount(db) {
  const accounts = await loadPoolAccounts(db);
  return accounts.some((a) => a.enabled !== false && !!a.aasToken);
}

async function pruneExpiredCheckinCache(db, now = Date.now()) {
  const snap = await db.ref(CHECKIN_CACHE_PATH).once("value");
  const root = snap.val();
  if (!root || typeof root !== "object") return { deleted: 0 };
  const cutoff = now - 24 * 3600 * 1000;
  const updates = {};
  let deleted = 0;
  for (const [slotId, byProfile] of Object.entries(root)) {
    if (!byProfile || typeof byProfile !== "object") continue;
    for (const [pk, entry] of Object.entries(byProfile)) {
      if (!entry || Number(entry.expiresAt || 0) < cutoff) {
        updates[`${slotId}/${pk}`] = null;
        deleted++;
      }
    }
  }
  if (deleted > 0) {
    await db.ref(CHECKIN_CACHE_PATH).update(updates).catch(() => {});
  }
  return { deleted };
}

/** Limpieza semanal de las anotaciones por equipo (topes, entregas y problemas) que ya vencieron. */
async function pruneDispenserBookkeeping(db, now = Date.now()) {
  const old = (at) => now - Number(at || 0) > 24 * 3600 * 1000;
  const [limits, grants, trouble] = await Promise.all(
    [RATE_LIMIT_PATH, GRANTS_PATH, TROUBLE_PATH].map(async (p) => (await db.ref(p).once("value")).val() || {})
  );
  let deleted = 0;
  const drop = async (p, keys) => {
    if (keys.length === 0) return;
    deleted += keys.length;
    await db.ref(p).update(Object.fromEntries(keys.map((k) => [k, null]))).catch(() => {});
  };
  await drop(RATE_LIMIT_PATH, Object.keys(limits).filter((id) => Object.values(limits[id] || {}).every(old)));
  await drop(GRANTS_PATH, Object.keys(grants).filter((id) => old(grants[id] && grants[id].at)));
  await drop(TROUBLE_PATH, Object.keys(trouble).filter((id) => Object.values(trouble[id] || {}).every(old)));
  return { deleted };
}

async function getPoolStatus(db, now = Date.now()) {
  const accounts = await loadPoolAccounts(db);
  const safe = accounts.map((a) => {
    const cooldownActive = Number(a.cooldownUntil || 0) > now;
    const needsAttention = !!(
      a.consecutiveErrors >= 2 ||
      (a.lastError && isAuthErrorReason(a.lastError))
    );
    return {
      slotId: a.slotId,
      email: a.email,
      enabled: a.enabled !== false,
      hasAasToken: true,
      useCount: a.useCount,
      lastUsedAt: a.lastUsedAt || null,
      lastSuccessAt: a.lastSuccessAt || null,
      consecutiveErrors: a.consecutiveErrors,
      cooldownUntil: cooldownActive ? a.cooldownUntil : 0,
      cooldownActive,
      lastError: a.lastError || null,
      isLegacy: !!a.isLegacy,
      needsAttention,
    };
  });
  return {
    accounts: safe,
    usingLegacyFallback: safe.length === 1 && safe[0].isLegacy,
    activeCount: safe.filter((a) => a.enabled && !a.cooldownActive).length,
    totalCount: safe.length,
  };
}

async function addPoolAccount({
  db,
  email,
  aasToken = "",
  oauthToken = "",
  adminUid = "",
  fetchImpl = globalThis.fetch,
  now = Date.now(),
}) {
  const cleanEmail = String(email || "").trim().toLowerCase();
  if (!cleanEmail || !cleanEmail.includes("@") || cleanEmail.length > 160) {
    throw { status: 400, message: "Ingresá un correo Gmail válido." };
  }
  let finalAas = String(aasToken || "").trim();
  const cleanOauth = String(oauthToken || "").trim();
  if (!finalAas && cleanOauth) {
    finalAas = await auroraGPlay.exchangeOAuthForAas({
      email: cleanEmail,
      oauthToken: cleanOauth,
      fetchImpl,
    });
  }
  if (!finalAas) {
    throw { status: 400, message: "Ingresá un token OAuth2 o un token AAS." };
  }
  const slotId = computeSlotIdForEmail(cleanEmail);
  await db.ref(`${POOL_PATH}/${slotId}`).set({
    email: cleanEmail,
    aasToken: finalAas,
    enabled: true,
    useCount: 0,
    lastUsedAt: 0,
    consecutiveErrors: 0,
    cooldownUntil: 0,
    lastError: null,
    addedAt: now,
    addedBy: String(adminUid || ""),
  });
  clearSlotMemoryCache(slotId);
  return { slotId, email: cleanEmail };
}

async function removePoolAccount(db, slotId) {
  const clean = sanitizeSlotId(slotId);
  if (!clean || clean === "legacy") {
    throw { status: 400, message: "slotId inválido (la cuenta legada se gestiona en la conexión principal)." };
  }
  clearSlotMemoryCache(clean);
  await Promise.all([
    db.ref(`${POOL_PATH}/${clean}`).remove(),
    db.ref(`${CHECKIN_CACHE_PATH}/${clean}`).remove(),
  ]);
  return { removed: clean };
}

async function togglePoolAccount(db, slotId, enabled) {
  const clean = sanitizeSlotId(slotId);
  if (!clean) throw { status: 400, message: "slotId inválido." };
  const isEnabled = Boolean(enabled);
  if (clean === "legacy") {
    const upd = { enabled: isEnabled };
    if (isEnabled) {
      upd.cooldownUntil = 0;
      upd.consecutiveErrors = 0;
      upd.lastError = null;
    }
    await db.ref(LEGACY_STATS_PATH).update(upd);
    return { slotId: clean, enabled: isEnabled };
  }
  const ref = db.ref(`${POOL_PATH}/${clean}`);
  const snap = await ref.once("value");
  if (!snap.exists()) throw { status: 404, message: "Cuenta no encontrada en el pool." };
  const upd = { enabled: isEnabled };
  if (isEnabled) {
    upd.cooldownUntil = 0;
    upd.consecutiveErrors = 0;
    upd.lastError = null;
  }
  await ref.update(upd);
  if (!isEnabled) clearSlotMemoryCache(clean);
  return { slotId: clean, enabled: isEnabled };
}

async function testPoolAccount({
  db,
  slotId,
  fetchImpl = globalThis.fetch,
  now = Date.now(),
  GPlayClientClass = auroraGPlay.GPlayClient,
}) {
  const clean = sanitizeSlotId(slotId);
  if (!clean) throw { status: 400, message: "slotId inválido." };
  const accounts = await loadPoolAccounts(db);
  const account = accounts.find((a) => a.slotId === clean);
  if (!account) throw { status: 404, message: "Cuenta no encontrada en el pool." };

  const profile = auroraDevices.DEVICE_PROFILES.arm64_v8a;
  const client = new GPlayClientClass({
    profile,
    email: account.email,
    aasToken: account.aasToken,
    locale: "es_AR",
    fetchImpl,
  });
  try {
    await client.login();
    const det = await client.details("com.waze");
    await recordAccountSuccess(db, account, now);
    return {
      ok: true,
      slotId: clean,
      email: account.email,
      sample: {
        packageName: det.packageName,
        title: det.title,
        versionCode: det.versionCode,
        versionName: det.versionName,
      },
    };
  } catch (err) {
    const msg = truncateError(err);
    await recordAccountFailure(db, clean, account.isLegacy, msg, 0, now);
    return { ok: false, slotId: clean, email: account.email, error: msg };
  }
}

module.exports = {
  POOL_PATH,
  LEGACY_PATH,
  LEGACY_STATS_PATH,
  CHECKIN_CACHE_PATH,
  RATE_LIMIT_PATH,
  GRANTS_PATH,
  TROUBLE_PATH,
  TROUBLE_MIN_DEVICES,
  pruneDispenserBookkeeping,
  CHECKIN_TTL_MS,
  AUTH_TOKEN_TTL_MS,
  DEVICE_MAX_PER_HOUR,
  clearMemoryCache,
  clearSlotMemoryCache,
  sanitizeSlotId,
  computeSlotIdForEmail,
  computeCooldownMs,
  loadPoolAccounts,
  selectAccountCandidates,
  selectAccount,
  reserveDeviceDispenserSlot,
  dispenseToken,
  reportDispenserFailure,
  hasConfiguredAccount,
  pruneExpiredCheckinCache,
  getPoolStatus,
  addPoolAccount,
  removePoolAccount,
  togglePoolAccount,
  testPoolAccount,
};
