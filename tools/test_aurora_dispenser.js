#!/usr/bin/env node
"use strict";
/**
 * Pruebas unitarias offline para admin-backend/functions/aurora_dispenser.js
 * y los helpers normalizeDeviceSpecs / buildCustomDeviceProfile de aurora_devices.js.
 */
const assert = require("assert");
const path = require("path");

const FN_DIR = path.join(__dirname, "..", "admin-backend", "functions");
const auroraDevices = require(path.join(FN_DIR, "aurora_devices.js"));
const dispenser = require(path.join(FN_DIR, "aurora_dispenser.js"));

function makeFakeDb(initial = {}) {
  const root = JSON.parse(JSON.stringify(initial));
  const segs = (p) => String(p || "").split("/").filter(Boolean);
  const getAt = (p) => segs(p).reduce((acc, s) => (acc && typeof acc === "object" && s in acc ? acc[s] : null), root);
  const setAt = (p, val) => {
    const parts = segs(p);
    let cur = root;
    for (let i = 0; i < parts.length - 1; i++) {
      if (!cur[parts[i]] || typeof cur[parts[i]] !== "object") cur[parts[i]] = {};
      cur = cur[parts[i]];
    }
    if (val === null || val === undefined) delete cur[parts[parts.length - 1]];
    else cur[parts[parts.length - 1]] = JSON.parse(JSON.stringify(val));
  };
  return {
    root,
    ref(p) {
      return {
        async once() {
          const v = getAt(p);
          return { exists: () => v !== null && v !== undefined, val: () => (v == null ? null : JSON.parse(JSON.stringify(v))) };
        },
        async set(v) { setAt(p, v); },
        async update(obj) {
          const cur = getAt(p) || {};
          for (const [k, v] of Object.entries(obj)) {
            if (k.includes("/")) setAt(p + "/" + k, v);
            else if (v === null || v === undefined) delete cur[k];
            else cur[k] = JSON.parse(JSON.stringify(v));
          }
          if (!Object.keys(obj).every((k) => k.includes("/"))) setAt(p, cur);
        },
        async remove() { setAt(p, null); },
        async transaction(fn) {
          const next = fn(getAt(p));
          if (next === undefined) return { committed: false };
          setAt(p, next);
          return { committed: true };
        },
      };
    },
  };
}

class FakeGPlayClient {
  constructor(opts) {
    this.opts = opts;
    this.gsfIdHex = null;
    this.consistencyToken = null;
    this.deviceConfigToken = null;
    this.dfeCookie = null;
    this.authToken = null;
    FakeGPlayClient.calls.push({ kind: "ctor", email: opts.email });
  }
  async login() {
    FakeGPlayClient.calls.push({ kind: "login", email: this.opts.email });
    if (FakeGPlayClient.failEmails.has(this.opts.email)) {
      throw new Error(FakeGPlayClient.failEmails.get(this.opts.email));
    }
    this.gsfIdHex = "gsf_" + this.opts.email.split("@")[0];
    this.consistencyToken = "cons_" + this.opts.email.split("@")[0];
    this.deviceConfigToken = "udc_" + this.opts.email.split("@")[0];
    this.dfeCookie = "cookie_" + this.opts.email.split("@")[0];
    this.authToken = "auth_" + this.opts.email.split("@")[0] + "_" + FakeGPlayClient.calls.length;
    return { gsfIdHex: this.gsfIdHex, deviceConfigToken: this.deviceConfigToken, dfeCookie: this.dfeCookie };
  }
  async requestAuthToken() {
    FakeGPlayClient.calls.push({ kind: "authOnly", email: this.opts.email });
    this.authToken = "auth_refreshed_" + this.opts.email.split("@")[0];
    return this.authToken;
  }
  async details(pkg) {
    return { packageName: pkg, title: "Waze", versionCode: 123, versionName: "5.0" };
  }
}
FakeGPlayClient.calls = [];
FakeGPlayClient.failEmails = new Map();

let pass = 0;
const tests = [];
function test(name, fn) {
  tests.push(async () => {
    dispenser.clearMemoryCache();
    FakeGPlayClient.calls = [];
    FakeGPlayClient.failEmails = new Map();
    try {
      await fn();
      pass++;
    } catch (e) {
      console.error(`✗ ${name}\n  ${(e && e.stack) || e}`);
      process.exitCode = 1;
    }
  });
}

test("normalizeDeviceSpecs quantizes DPI, clamps SDK, maps iw->he and bounds profileKey", () => {
  const s = auroraDevices.normalizeDeviceSpecs({
    abis: ["armeabi-v7a", "armeabi", "evil-abi"],
    sdkInt: 29,
    densityDpi: 310,
    locale: "iw-IL",
    screenWidth: 480,
    screenHeight: 640,
  });
  assert.strictEqual(s.abiKey, "armeabi_v7a");
  assert.deepStrictEqual(s.nativePlatform, ["armeabi-v7a", "armeabi"]);
  assert.strictEqual(s.sdk, 29);
  assert.strictEqual(s.dpiBucket, 320);
  assert.strictEqual(s.lang, "he");
  assert.strictEqual(s.acceptLanguage, "he-IL");
  assert.strictEqual(s.profileKey, "armeabi_v7a_sdk29_dpi320_he");

  const prof = auroraDevices.buildCustomDeviceProfile({ sdkInt: 99, densityDpi: 900, locale: "fr-FR" });
  assert.strictEqual(prof.sdkVersion, 36);
  assert.strictEqual(prof.deviceConfiguration.screenDensity, 640);
  assert.strictEqual(prof.acceptLanguage, "es-AR");
});

test("legacy fallback loads serverSecrets/aurora when auroraPool is empty and never exposes aasToken", async () => {
  const db = makeFakeDb({
    serverSecrets: {
      aurora: { mode: "aas", email: "burner@gmail.com", aasToken: "aas_et/SUPER_SECRET", updatedAt: 100 },
    },
  });
  const res = await dispenser.dispenseToken({
    db,
    deviceId: "dev1",
    deviceSpecs: { abis: ["arm64-v8a"], sdkInt: 34, densityDpi: 450, locale: "es-AR" },
    now: 1_000_000,
    GPlayClientClass: FakeGPlayClient,
  });
  assert.strictEqual(res.ok, true);
  assert.strictEqual(res.accountSlot, "legacy");
  assert.strictEqual(res.gsfId, "gsf_burner");
  assert.strictEqual(res.consistencyToken, "cons_burner");
  assert.ok(res.userAgent.includes("Android-Finsky/"));
  assert.strictEqual(JSON.stringify(res).includes("SUPER_SECRET"), false);
  assert.strictEqual(JSON.stringify(res).includes("burner@gmail.com"), false);
});

test("24h checkin cache + 40m authToken memory cache avoids extra Google calls", async () => {
  const db = makeFakeDb({
    serverSecrets: {
      auroraPool: {
        a1: { email: "one@gmail.com", aasToken: "aas_et/1", enabled: true, useCount: 0, lastUsedAt: 0 },
      },
    },
  });
  const t0 = 1_000_000;
  const r1 = await dispenser.dispenseToken({ db, deviceId: "dev1", deviceSpecs: { sdkInt: 34 }, now: t0, GPlayClientClass: FakeGPlayClient });
  assert.strictEqual(r1.ok, true);
  assert.strictEqual(FakeGPlayClient.calls.filter((c) => c.kind === "login").length, 1);

  // Second request within 40 min reuses memory authToken (0 calls to Google)
  const r2 = await dispenser.dispenseToken({ db, deviceId: "dev2", deviceSpecs: { sdkInt: 34 }, now: t0 + 10 * 60_000, GPlayClientClass: FakeGPlayClient });
  assert.strictEqual(r2.ok, true);
  assert.strictEqual(r2.authToken, r1.authToken);
  assert.strictEqual(FakeGPlayClient.calls.filter((c) => c.kind === "login").length, 1);
  assert.strictEqual(FakeGPlayClient.calls.filter((c) => c.kind === "authOnly").length, 0);

  // Third request after 50 min reuses checkin cache and calls only requestAuthToken()
  const r3 = await dispenser.dispenseToken({ db, deviceId: "dev3", deviceSpecs: { sdkInt: 34 }, now: t0 + 50 * 60_000, GPlayClientClass: FakeGPlayClient });
  assert.strictEqual(r3.ok, true);
  assert.strictEqual(FakeGPlayClient.calls.filter((c) => c.kind === "login").length, 1);
  assert.strictEqual(FakeGPlayClient.calls.filter((c) => c.kind === "authOnly").length, 1);
});

test("LRU rotation, excludeSlot, circuit breaker cooldown, and failover to healthy account", async () => {
  const db = makeFakeDb({
    serverSecrets: {
      auroraPool: {
        a1: { email: "bad@gmail.com", aasToken: "aas_et/1", enabled: true, useCount: 1, lastUsedAt: 10 },
        a2: { email: "good@gmail.com", aasToken: "aas_et/2", enabled: true, useCount: 2, lastUsedAt: 20 },
      },
    },
  });
  FakeGPlayClient.failEmails.set("bad@gmail.com", "BadAuthentication");

  const r1 = await dispenser.dispenseToken({ db, deviceId: "dev1", now: 5_000_000, GPlayClientClass: FakeGPlayClient });
  assert.strictEqual(r1.ok, true);
  assert.strictEqual(r1.accountSlot, "a2");
  assert.ok(db.root.serverSecrets.auroraPool.a1.cooldownUntil > 5_000_000);
  assert.strictEqual(db.root.serverSecrets.auroraPool.a1.consecutiveErrors, 1);

  // Pool status never exposes aasToken
  const st = await dispenser.getPoolStatus(db, 5_000_000);
  assert.strictEqual(st.activeCount, 1);
  assert.strictEqual(JSON.stringify(st).includes("aas_et/"), false);
});

test("per-device rate limit enforces 20/h", async () => {
  const db = makeFakeDb({
    serverSecrets: {
      auroraPool: { a1: { email: "one@gmail.com", aasToken: "aas_et/1", enabled: true } },
    },
  });
  for (let i = 0; i < dispenser.DEVICE_MAX_PER_HOUR; i++) {
    const r = await dispenser.dispenseToken({ db, deviceId: "devRate", now: 10_000_000 + i * 1000, GPlayClientClass: FakeGPlayClient });
    assert.strictEqual(r.ok, true);
  }
  const blocked = await dispenser.dispenseToken({ db, deviceId: "devRate", now: 10_030_000, GPlayClientClass: FakeGPlayClient });
  assert.strictEqual(blocked.ok, false);
  assert.strictEqual(blocked.status, 429);
  assert.ok(blocked.retryAfterSec > 0);
});

// ── B.173: un solo celular no puede dejar a toda la flota sin descargas ──
const poolDb = () => makeFakeDb({
  serverSecrets: { auroraPool: { a1: { email: "one@gmail.com", aasToken: "aas_et/1", enabled: true } } },
});
const ask = (db, deviceId, now, extra = {}) => dispenser.dispenseToken({ db, deviceId, now, GPlayClientClass: FakeGPlayClient, ...extra });

test("B.173: el aviso de UN equipo no frena la cuenta; el de dos equipos distintos, sí", async () => {
  const db = poolDb();
  const t0 = 50_000_000;
  const acct = () => db.root.serverSecrets.auroraPool.a1;
  const report = (deviceId, now) => dispenser.reportDispenserFailure({ db, deviceId, accountSlot: "a1", httpStatus: 429, reason: "FDFE 429", now });

  await ask(db, "devA", t0);
  const r1 = await report("devA", t0 + 1000);
  assert.deepStrictEqual(r1, { ok: true, cooled: false });
  assert.ok(!(acct().cooldownUntil > 0), "un solo equipo no puede dejar la cuenta en descanso");
  assert.ok(/HTTP 429/.test(acct().lastError), "el error queda anotado para el panel");
  assert.strictEqual((await ask(db, "devB", t0 + 2000)).ok, true, "los demás siguen descargando");

  // El mismo equipo insistiendo sigue contando como uno.
  for (let i = 0; i < 5; i++) { await ask(db, "devA", t0 + 3000 + i * 10); await report("devA", t0 + 3005 + i * 10); }
  assert.ok(!(acct().cooldownUntil > 0));

  await ask(db, "devB", t0 + 5000);
  assert.strictEqual((await report("devB", t0 + 6000)).cooled, true);
  assert.ok(acct().cooldownUntil > t0 + 6000);
  assert.strictEqual((await ask(db, "devC", t0 + 7000)).code, "ALL_COOLDOWN");
});

test("B.173: avisos inventados se ignoran (cuenta que no se le entregó, repetidos o viejos)", async () => {
  const db = poolDb();
  const t0 = 60_000_000;
  const acct = () => db.root.serverSecrets.auroraPool.a1;
  // Equipos que nunca pidieron nada:
  for (const id of ["x1", "x2", "x3"]) {
    assert.strictEqual((await dispenser.reportDispenserFailure({ db, deviceId: id, accountSlot: "a1", httpStatus: 401, now: t0 })).ignored, true);
  }
  assert.strictEqual(acct().cooldownUntil, undefined);
  // Una entrega sirve para un solo aviso, y no para otra cuenta ni después de vencida.
  await ask(db, "devA", t0);
  assert.strictEqual((await dispenser.reportDispenserFailure({ db, deviceId: "devA", accountSlot: "otra", httpStatus: 429, now: t0 + 1 })).ignored, true);
  assert.strictEqual((await dispenser.reportDispenserFailure({ db, deviceId: "devA", accountSlot: "a1", httpStatus: 429, now: t0 + 2 })).cooled, false);
  assert.strictEqual((await dispenser.reportDispenserFailure({ db, deviceId: "devA", accountSlot: "a1", httpStatus: 429, now: t0 + 3 })).ignored, true);
  await ask(db, "devB", t0);
  assert.strictEqual((await dispenser.reportDispenserFailure({ db, deviceId: "devB", accountSlot: "a1", httpStatus: 429, now: t0 + 3 * 3600_000 })).ignored, true);
});

test("B.173: un corte de red del servidor no castiga la cuenta; una credencial rechazada, sí", async () => {
  const db = poolDb();
  const acct = () => db.root.serverSecrets.auroraPool.a1;
  FakeGPlayClient.failEmails.set("one@gmail.com", "fetch failed: ETIMEDOUT");
  const r1 = await ask(db, "devA", 70_000_000);
  assert.strictEqual(r1.code, "DISPENSER_FAILED");
  assert.ok(!(acct().cooldownUntil > 0));
  FakeGPlayClient.failEmails.clear();
  assert.strictEqual((await ask(db, "devA", 70_001_000)).ok, true, "al volver la red, vuelve a andar en el acto");

  FakeGPlayClient.failEmails.set("one@gmail.com", "Autenticación Play rechazada: BadAuthentication");
  await ask(db, "devA", 70_002_000, { forceRefresh: true });
  assert.ok(acct().cooldownUntil > 70_002_000);
});

test("B.173: avisar una falla no le gasta el cupo de descargas al equipo, y lo vencido se limpia", async () => {
  const db = poolDb();
  let t = 80_000_000;
  for (let i = 0; i < dispenser.DEVICE_MAX_PER_HOUR; i++) {
    assert.strictEqual((await ask(db, "devA", ++t)).ok, true, "pedido " + i);
    await dispenser.reportDispenserFailure({ db, deviceId: "devA", accountSlot: "a1", httpStatus: 403, now: ++t });
  }
  await ask(db, "devB", t + 25 * 3600_000);
  const out = await dispenser.pruneDispenserBookkeeping(db, t + 25 * 3600_000 + 1);
  assert.ok(out.deleted >= 2);
  assert.deepStrictEqual(Object.keys(db.root.serverSecrets.dispenserLimits), ["devB"]);
  assert.deepStrictEqual(Object.keys(db.root.serverSecrets.dispenserGrants), ["devB"]);
});

(async () => {
  for (const fn of tests) await fn();
  if (!process.exitCode) console.log(`OK (${pass} pruebas)`);
})();
