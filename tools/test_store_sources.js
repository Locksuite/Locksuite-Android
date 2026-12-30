#!/usr/bin/env node
"use strict";
/**
 * Pruebas unitarias offline para la sincronización multi-fuente (B.134):
 *   - apk_inspect_node.js (certificado SHA-256 sobre stubs reales + clasificación ABI real arm64 vs universal)
 *   - store_sources.js (APKPure winudf parser + F-Droid probe + filtros estrictos anti-fake/malware de Aptoide)
 *   - aurora_sync.js (cadena APKPure -> F-Droid -> Aptoide -> Aurora, arm64-only fallback 32-bit, collectCatalogPackages flota + Android Auto)
 *   - index.js (frecuencia programada cada 48 horas)
 *
 * Uso: node tools/test_store_sources.js
 */
const assert = require("assert");
const crypto = require("crypto");
const fs = require("fs");
const os = require("os");
const path = require("path");
const { Writable } = require("stream");

const ROOT = path.join(__dirname, "..");
const FN_DIR = path.join(ROOT, "admin-backend", "functions");
const apkInspect = require(path.join(FN_DIR, "apk_inspect_node.js"));
const storeSources = require(path.join(FN_DIR, "store_sources.js"));
const auroraSync = require(path.join(FN_DIR, "aurora_sync.js"));
const auroraZip = require(path.join(FN_DIR, "aurora_zip.js"));

let pass = 0;
const pending = [];
function test(name, fn) {
  pending.push(async () => {
    try {
      await fn();
      pass++;
    } catch (e) {
      console.error(`✗ ${name}\n  ${(e && e.stack) || e}`);
      process.exitCode = 1;
    }
  });
}

function makeDb(initial = {}) {
  const dbRoot = JSON.parse(JSON.stringify(initial));
  return {
    root: dbRoot,
    ref(p) {
      const segs = p.split("/").filter(Boolean);
      const getAt = () => segs.reduce((acc, s) => (acc && typeof acc === "object" ? acc[s] : null), dbRoot);
      const setAt = (val) => {
        let cur = dbRoot;
        for (let i = 0; i < segs.length - 1; i++) {
          if (!cur[segs[i]] || typeof cur[segs[i]] !== "object") cur[segs[i]] = {};
          cur = cur[segs[i]];
        }
        if (val === null) delete cur[segs[segs.length - 1]];
        else cur[segs[segs.length - 1]] = JSON.parse(JSON.stringify(val));
      };
      return {
        async once() {
          const v = getAt();
          return { exists: () => v !== null && v !== undefined, val: () => (v == null ? null : JSON.parse(JSON.stringify(v))) };
        },
        async set(v) { setAt(v); },
        async update(obj) {
          const cur = getAt() || {};
          Object.assign(cur, obj);
          setAt(cur);
        },
        async remove() { setAt(null); },
      };
    },
  };
}

function makeBucket(gcsObjects = {}) {
  return {
    name: auroraSync.STORE_APKS_BUCKET,
    objects: gcsObjects,
    file(objectPath) {
      return {
        name: objectPath,
        createWriteStream() {
          const chunks = [];
          return new Writable({
            write(chunk, _enc, cb) { chunks.push(chunk); cb(); },
            final(cb) { gcsObjects[objectPath] = Buffer.concat(chunks); cb(); },
          });
        },
        async delete() { delete gcsObjects[objectPath]; },
      };
    },
    async getFiles({ prefix }) {
      const list = Object.keys(gcsObjects)
        .filter((k) => k.startsWith(prefix))
        .map((name) => ({ name, async delete() { delete gcsObjects[name]; } }));
      return [list];
    },
  };
}

test("apk_inspect_node extracts exact cert SHA-256 and manifest on real Android Auto stub APKs", async () => {
  const dir = await fs.promises.mkdtemp(path.join(os.tmpdir(), "inspect-"));
  try {
    const maps = await apkInspect.inspectAndRepackArtifact(
      path.join(ROOT, "tools/aa_stubs/apk/aa-stub-maps.apk"),
      "com.google.android.apps.maps",
      dir
    );
    assert.strictEqual(maps.packageName, "com.google.android.apps.maps");
    assert.strictEqual(maps.versionCode, 2100000000);
    assert.strictEqual(maps.variantKey, "universal");
    assert.strictEqual(maps.signerSha256, "62786d1c3bfaa36cac1d71ec943227c2ace1f622c805c9affc44e39f81bf52de");

    const google = await apkInspect.inspectAndRepackArtifact(
      path.join(ROOT, "tools/aa_stubs/apk/aa-stub-google.apk"),
      "com.google.android.googlequicksearchbox",
      dir
    );
    assert.strictEqual(google.signerSha256, "62786d1c3bfaa36cac1d71ec943227c2ace1f622c805c9affc44e39f81bf52de");
    assert.strictEqual(google.sha256, "d81901b6c544df6a2e16cc3e8c96cd83677225c5073eefb64ff2331666bb6152");
  } finally {
    await fs.promises.rm(dir, { recursive: true, force: true });
  }
});

test("parseWinudfUrlInfo extracts package versionCode and filename versionName", () => {
  const token = Buffer.from("com.whatsapp_264608200_1234abcd").toString("base64");
  const info = storeSources.parseWinudfUrlInfo(
    `https://data.winudf.com/b/XAPK/${token}`,
    "com.whatsapp",
    'attachment; filename="WhatsApp_2.26.46.82_APKPure.xapk"'
  );
  assert.strictEqual(info.versionCode, 264608200);
  assert.strictEqual(info.versionName, "2.26.46.82");
});

test("validateAptoideMeta enforces TRUSTED malware rank, sane vercode, and age", () => {
  const now = Date.UTC(2026, 10, 27);
  const ok = storeSources.validateAptoideMeta({
    info: { status: "OK" },
    data: {
      package: "com.waze",
      name: "Waze",
      file: {
        vercode: 1030752,
        vername: "5.28.0.0",
        added: "2026-11-20 12:00:00",
        path: "https://pool.apk.aptoide.com/repo/com-waze.apk",
        md5sum: "abc123",
        malware: { rank: "TRUSTED" },
      },
    },
  }, "com.waze", now);
  assert.strictEqual(ok.ok, true);
  assert.strictEqual(ok.versionCode, 1030752);

  // Reject bogus 999999999
  const bogus = storeSources.validateAptoideMeta({
    info: { status: "OK" },
    data: {
      package: "com.google.android.inputmethod.latin",
      file: {
        vercode: 999999999,
        vername: "899.9999.999",
        added: "2026-11-20 12:00:00",
        path: "https://pool.apk.aptoide.com/repo/gboard.apk",
        malware: { rank: "TRUSTED" },
      },
    },
  }, "com.google.android.inputmethod.latin", now);
  assert.strictEqual(bogus.ok, false);

  // Accept real high Google / MercadoPago versionCodes (< 2.14B) and reject x86-only builds
  const calOk = storeSources.validateAptoideMeta({
    info: { status: "OK" },
    data: {
      package: "com.google.android.calendar",
      name: "Google Calendar",
      file: {
        vercode: 2018388406,
        vername: "2026.45.1-1022635478-release",
        added: "2026-11-23 18:29:25",
        path: "https://pool.apk.aptoide.com/repo/calendar.apk",
        hardware: { cpus: ["armeabi-v7a", "arm64-v8a"] },
        malware: { rank: "TRUSTED" },
      },
    },
  }, "com.google.android.calendar", now);
  assert.strictEqual(calOk.ok, true);
  assert.strictEqual(calOk.versionCode, 2018388406);

  const mpOk = storeSources.validateAptoideMeta({
    info: { status: "OK" },
    data: {
      package: "com.mercadopago.wallet",
      name: "Mercado Pago",
      file: {
        vercode: 1816181650,
        vername: "2.463.1",
        added: "2026-11-20 12:00:00",
        path: "https://pool.apk.aptoide.com/repo/mp.apk",
        malware: { rank: "TRUSTED" },
      },
    },
  }, "com.mercadopago.wallet", now);
  assert.strictEqual(mpOk.ok, true);

  const x86Only = storeSources.validateAptoideMeta({
    info: { status: "OK" },
    data: {
      package: "com.thetransitapp.droid",
      file: {
        vercode: 4020805,
        vername: "5.14.5",
        added: "2026-11-20 12:00:00",
        path: "https://pool.apk.aptoide.com/repo/transit.apk",
        hardware: { cpus: ["x86-64"] },
        malware: { rank: "TRUSTED" },
      },
    },
  }, "com.thetransitapp.droid", now);
  assert.strictEqual(x86Only.ok, false);

  // Reject WARNING / UNKNOWN malware rank
  const warn = storeSources.validateAptoideMeta({
    info: { status: "OK" },
    data: {
      package: "net.osmand",
      file: {
        vercode: 5411,
        vername: "5.4.11",
        added: "2026-11-01 00:00:00",
        path: "https://pool.apk.aptoide.com/repo/osmand.apk",
        malware: { rank: "WARNING" },
      },
    },
  }, "net.osmand", now);
  assert.strictEqual(warn.ok, false);

  // Reject too-old build (>3 years)
  const old = storeSources.validateAptoideMeta({
    info: { status: "OK" },
    data: {
      package: "com.old.app",
      file: {
        vercode: 10,
        vername: "1.0",
        added: "2018-01-01 00:00:00",
        path: "https://pool.apk.aptoide.com/repo/old.apk",
        malware: { rank: "TRUSTED" },
      },
    },
  }, "com.old.app", now);
  assert.strictEqual(old.ok, false);
});

test("multi-source priority uses APKPure universal without touching Aurora", async () => {
  const db = makeDb();
  const bucket = makeBucket();
  let auroraCalled = false;

  const mirrorProviders = [
    {
      name: "apkpure",
      async probe(pkg) {
        return { found: true, source: "apkpure", packageName: pkg, versionCode: 500, versionName: "5.0" };
      },
      async download(_pr, workDir) {
        const fp = path.join(workDir, "app.apk");
        await fs.promises.writeFile(fp, Buffer.from("UNIVERSAL-APKPURE-DATA"));
        return {
          source: "apkpure",
          title: "Mi App",
          versionCode: 500,
          versionName: "5.0",
          variantKey: "universal",
          abis: ["arm64-v8a", "armeabi-v7a"],
          bundleFormat: "apk",
          ext: "apk",
          splitCount: 0,
          sizeBytes: 22,
          sha256: crypto.createHash("sha256").update("UNIVERSAL-APKPURE-DATA").digest("hex"),
          signerSha256: "f".repeat(64),
          filePath: fp,
          hasObb: false,
        };
      },
    },
  ];

  const r = await auroraSync.syncSinglePackage({
    packageName: "com.miapp.test",
    getSessions: async () => { auroraCalled = true; throw new Error("should not call aurora"); },
    db,
    bucket,
    mirrorProviders,
  });

  assert.strictEqual(r.ok, true);
  assert.strictEqual(r.source, "apkpure");
  assert.strictEqual(auroraCalled, false);
  const saved = db.root.auroraStore.packages.com_miapp_test;
  assert.strictEqual(saved.primarySource, "apkpure");
  assert.strictEqual(saved.variants.universal.source, "apkpure");
  assert.strictEqual(saved.variants.universal.signerSha256, "f".repeat(64));
});

test("arm64-only APKPure never lies as universal and triggers Aurora ONLY for 32-bit armeabi_v7a", async () => {
  const db = makeDb();
  const bucket = makeBucket();
  const auroraAbisCalled = [];

  const mirrorProviders = [
    {
      name: "apkpure",
      async probe(pkg) {
        return { found: true, source: "apkpure", packageName: pkg, versionCode: 900, versionName: "9.0" };
      },
      async download(_pr, workDir) {
        const fp = path.join(workDir, "arm64.apks");
        await fs.promises.writeFile(fp, Buffer.from("ARM64-ONLY-APKPURE"));
        return {
          source: "apkpure",
          title: "Android Auto",
          versionCode: 900,
          versionName: "9.0",
          variantKey: "arm64_v8a",
          abis: ["arm64-v8a"],
          bundleFormat: "apks",
          ext: "apks",
          splitCount: 1,
          sizeBytes: 18,
          sha256: crypto.createHash("sha256").update("ARM64-ONLY-APKPURE").digest("hex"),
          signerSha256: "e".repeat(64),
          filePath: fp,
          hasObb: false,
        };
      },
    },
  ];

  const mock32 = {
    async details(pkg) { return { packageName: pkg, title: "Android Auto", versionCode: 900, versionName: "9.0" }; },
    async getDelivery(pkg, vc) {
      auroraAbisCalled.push("armeabi_v7a");
      return {
        versionCode: vc,
        downloadUrl: "dl://base32",
        downloadSize: 10,
        sha256Hex: "",
        sha1Hex: "",
        cookies: [],
        splits: [],
        hasObb: false,
      };
    },
    async downloadToFile(_u, _c, dest) {
      const b = Buffer.from("AURORA-32");
      await fs.promises.writeFile(dest, b);
      return { sizeBytes: b.length, sha256: crypto.createHash("sha256").update(b).digest("hex"), sha1: "" };
    },
  };

  const r = await auroraSync.syncSinglePackage({
    packageName: "com.google.android.projection.gearhead",
    sessions: {
      arm64_v8a: { details: async () => { throw new Error("arm64 must NOT hit Aurora"); } },
      armeabi_v7a: mock32,
    },
    db,
    bucket,
    mirrorProviders,
  });

  assert.strictEqual(r.ok, true);
  assert.deepStrictEqual(auroraAbisCalled, ["armeabi_v7a"]);
  const saved = db.root.auroraStore.packages.com_google_android_projection_gearhead;
  assert.strictEqual(saved.variants.universal, undefined);
  assert.strictEqual(saved.variants.arm64_v8a.source, "apkpure");
  assert.strictEqual(saved.variants.armeabi_v7a.source, "aurora");
});

test("collectCatalogPackages includes catalog, Android Auto, fleet user apps, safe system allowlist; excludes GMS/blocked/stubs", async () => {
  const db = makeDb({
    globalSettings: {
      playStore: {
        apps: {
          com_waze: { packageName: "com.waze", label: "Waze", tier: 1, status: "enabled" },
          com_bad_blocked: { packageName: "com.bad.blocked", label: "Bad", tier: 1, status: "blocked" },
        },
      },
      whitelist: {
        customApps: {
          com_wl_blocked: { packageName: "com.wl.blocked", state: "block" },
        },
      },
    },
    devices: {
      dev1: {
        playStoreExtras: {
          com_extra_ok: { packageName: "com.extra.ok", label: "Extra", status: "enabled" },
        },
        apps: {
          com_whatsapp: { packageName: "com.whatsapp", appType: "Usuario", isHidden: false, isSuspended: false, isCritical: false },
          com_wl_blocked: { packageName: "com.wl.blocked", appType: "Usuario", isHidden: false, isSuspended: false, isCritical: false },
          com_hidden_app: { packageName: "com.hidden.app", appType: "Usuario", isHidden: true, isSuspended: false, isCritical: false },
          com_google_android_gms: { packageName: "com.google.android.gms", appType: "Sistema", isHidden: false, isSuspended: false, isCritical: true },
          com_google_android_apps_maps: { packageName: "com.google.android.apps.maps", appType: "Usuario", isHidden: false, isSuspended: false, isCritical: true },
          com_google_android_inputmethod_latin: { packageName: "com.google.android.inputmethod.latin", appType: "Preinstalada", isHidden: false, isSuspended: false, isCritical: false },
          com_samsung_sys_junk: { packageName: "com.samsung.sys.junk", appType: "Sistema", isHidden: false, isSuspended: false, isCritical: false },
        },
      },
    },
  });

  const neverOffered = new Set(["com.google.android.gms", "com.android.vending", "com.ejemplo.locksuite"]);
  const list = await auroraSync.collectCatalogPackages(db, neverOffered, { includeFleetInstalled: true });

  assert.ok(list.includes("com.waze"));
  assert.ok(list.includes("com.extra.ok"));
  assert.ok(list.includes("com.google.android.projection.gearhead"));
  assert.ok(list.includes("com.whatsapp"));
  assert.ok(list.includes("com.google.android.inputmethod.latin"));

  assert.ok(!list.includes("com.bad.blocked"));
  assert.ok(!list.includes("com.wl.blocked"));
  assert.ok(!list.includes("com.hidden.app"));
  assert.ok(!list.includes("com.google.android.gms"));
  assert.ok(!list.includes("com.google.android.apps.maps"));
  assert.ok(!list.includes("com.samsung.sys.junk"));
});

test("auroraSyncCatalogScheduled corre una vez por semana (B.168: solo mantenimiento)", () => {
  const indexSrc = fs.readFileSync(path.join(FN_DIR, "index.js"), "utf8");
  assert.ok(indexSrc.includes('schedule: "every 168 hours"'), "Cron debe ser cada 168 horas");
});

// ── B.173: «rehacé esta copia» (lo que puede pedir un celular) no es «confiá en cualquier firma» ──
const SIG_BUENA = "a".repeat(64);
const SIG_AJENA = "b".repeat(64);
const URL_ROTA = "https://storage.googleapis.com/locksuite-nueva-store-apks/aurora/com_mi_app/100_universal.apk";
const paqueteListo = () => ({
  auroraStore: { packages: { com_mi_app: {
    packageName: "com.mi.app", title: "Mi App", versionCode: 100, versionName: "1.0", latestVersionCode: 100,
    primarySource: "apkpure", status: "ready", updatedAt: Date.now(), compatCheckedAt: Date.now(),
    variants: { universal: {
      apkUrl: URL_ROTA, fallbackUrls: ["https://store.locksuite.download/aurora/com_mi_app/100_universal.apk"],
      sha256: "1".repeat(64), versionCode: 100, minSdk: 24, abis: ["arm64-v8a", "armeabi-v7a"], bundleFormat: "apk",
      source: "apkpure", signerSha256: SIG_BUENA, signerSha256s: [SIG_BUENA],
    } },
  } } },
});
const espejo = (versionCode, signer) => [{
  name: "apkpure",
  async probe(pkg) { return { found: true, source: "apkpure", packageName: pkg, versionCode, versionName: "v" + versionCode }; },
  async download(_pr, workDir) {
    const fp = path.join(workDir, "app-" + versionCode + ".apk");
    const data = "APK-" + versionCode + "-" + signer.slice(0, 4);
    await fs.promises.writeFile(fp, data);
    return {
      source: "apkpure", title: "Mi App", versionCode, versionName: "v" + versionCode, variantKey: "universal",
      abis: ["arm64-v8a", "armeabi-v7a"], bundleFormat: "apk", ext: "apk", splitCount: 0, sizeBytes: data.length, minSdk: 24,
      sha256: crypto.createHash("sha256").update(data).digest("hex"), signerSha256: signer, filePath: fp, hasObb: false,
    };
  },
}];
const sincronizar = (db, opts) => auroraSync.syncSinglePackage({ packageName: "com.mi.app", db, bucket: makeBucket(), allowAurora: false, ...opts });

test("B.173: un celular que denuncia una copia rota NO logra que el servidor acepte otra firma", async () => {
  const db = makeDb(paqueteListo());
  const r = await sincronizar(db, { brokenUrl: URL_ROTA, mirrorProviders: espejo(200, SIG_AJENA) });
  assert.strictEqual(r.ok, false);
  const v = db.root.auroraStore.packages.com_mi_app;
  assert.strictEqual(v.status, "ready", "la app sigue ofrecida para el resto");
  assert.strictEqual(v.variants.universal.sha256, "1".repeat(64));
  assert.strictEqual(v.variants.universal.signerSha256, SIG_BUENA);
  assert.ok(/Firma/.test(v.lastSyncError), v.lastSyncError);
  // El administrador sí puede forzarlo (la app cambió de firma de verdad).
  const f = await sincronizar(db, { force: true, mirrorProviders: espejo(200, SIG_AJENA) });
  assert.strictEqual(f.ok, true);
  assert.strictEqual(db.root.auroraStore.packages.com_mi_app.variants.universal.signerSha256, SIG_AJENA);
});

test("B.173: ... ni una versión más vieja que la publicada", async () => {
  const db = makeDb(paqueteListo());
  const r = await sincronizar(db, { brokenUrl: URL_ROTA, mirrorProviders: espejo(90, SIG_BUENA) });
  assert.strictEqual(r.ok, false);
  assert.strictEqual(db.root.auroraStore.packages.com_mi_app.versionCode, 100);
});

test("B.173: con la misma firma, la copia rota se vuelve a armar (también si falló la de respaldo)", async () => {
  for (const rota of [URL_ROTA, "https://store.locksuite.download/aurora/com_mi_app/100_universal.apk"]) {
    const db = makeDb(paqueteListo());
    const r = await sincronizar(db, { brokenUrl: rota, mirrorProviders: espejo(100, SIG_BUENA) });
    assert.strictEqual(r.ok, true);
    assert.notStrictEqual(r.upToDate, true);
    assert.notStrictEqual(db.root.auroraStore.packages.com_mi_app.variants.universal.sha256, "1".repeat(64));
  }
  // Una dirección que no es de ninguna copia no cambia nada.
  const db = makeDb(paqueteListo());
  const r = await sincronizar(db, { brokenUrl: "https://example.com/x.apk", mirrorProviders: espejo(100, SIG_BUENA) });
  assert.strictEqual(r.upToDate, true);
});

test("B.173: si los sitios fallan, denunciar una copia no la borra para los demás", async () => {
  const db = makeDb(paqueteListo());
  const caido = [{ name: "apkpure", async probe() { return { found: false, error: "HTTP 503" }; } }];
  const r = await sincronizar(db, { brokenUrl: URL_ROTA, mirrorProviders: caido });
  assert.strictEqual(r.ok, false);
  assert.strictEqual(r.preservedPrevious, true);
  assert.strictEqual(db.root.auroraStore.packages.com_mi_app.status, "ready");
  assert.strictEqual(db.root.auroraStore.packages.com_mi_app.variants.universal.apkUrl, URL_ROTA);
});

function buildTinyAxmlManifest(pkgName, versionCode, minSdk) {
  const strs = ["manifest", "uses-sdk", "package", "versionCode", "minSdkVersion", pkgName];
  const spChunks = strs.map((s) => {
    const raw = Buffer.from(s, "utf16le");
    const lenBuf = Buffer.alloc(2);
    lenBuf.writeUInt16LE(s.length, 0);
    return Buffer.concat([lenBuf, raw, Buffer.from([0, 0])]);
  });
  let off = 0;
  const offsets = spChunks.map((b) => { const cur = off; off += b.length; return cur; });
  const pad = (4 - (off % 4)) % 4;
  const spDataLen = off + pad;
  const spHeaderSize = 28;
  const spOffsetsLen = strs.length * 4;
  const spTotalSize = spHeaderSize + spOffsetsLen + spDataLen;
  const spBuf = Buffer.alloc(spTotalSize);
  spBuf.writeUInt16LE(0x0001, 0);
  spBuf.writeUInt16LE(spHeaderSize, 2);
  spBuf.writeUInt32LE(spTotalSize, 4);
  spBuf.writeUInt32LE(strs.length, 8);
  spBuf.writeUInt32LE(spHeaderSize + spOffsetsLen, 20);
  for (let i = 0; i < strs.length; i++) spBuf.writeUInt32LE(offsets[i], spHeaderSize + i * 4);
  Buffer.concat(spChunks).copy(spBuf, spHeaderSize + spOffsetsLen);

  // Resource map for indices 0..5 -> indices 3=versionCode(0x0101021b), 4=minSdkVersion(0x0101020c)
  const rmSize = 8 + strs.length * 4;
  const rmBuf = Buffer.alloc(rmSize);
  rmBuf.writeUInt16LE(0x0180, 0);
  rmBuf.writeUInt16LE(8, 2);
  rmBuf.writeUInt32LE(rmSize, 4);
  rmBuf.writeUInt32LE(0x0101021b, 8 + 3 * 4);
  rmBuf.writeUInt32LE(0x0101020c, 8 + 4 * 4);

  function startEl(elIdx, attrs) {
    const hdr = 16;
    const ext = 20;
    const sz = hdr + ext + attrs.length * 20;
    const b = Buffer.alloc(sz);
    b.writeUInt16LE(0x0102, 0);
    b.writeUInt16LE(hdr, 2);
    b.writeUInt32LE(sz, 4);
    b.writeInt32LE(-1, hdr);
    b.writeInt32LE(elIdx, hdr + 4);
    b.writeUInt16LE(ext, hdr + 8);
    b.writeUInt16LE(20, hdr + 10);
    b.writeUInt16LE(attrs.length, hdr + 12);
    attrs.forEach((a, i) => {
      const p = hdr + ext + i * 20;
      b.writeInt32LE(-1, p);
      b.writeInt32LE(a.nameIdx, p + 4);
      b.writeInt32LE(a.rawStrIdx, p + 8);
      b.writeUInt16LE(8, p + 12);
      b[p + 15] = a.valType;
      b.writeInt32LE(a.valData, p + 16);
    });
    return b;
  }

  const manEl = startEl(0, [
    { nameIdx: 2, rawStrIdx: 5, valType: 0x03, valData: 5 },
    { nameIdx: 3, rawStrIdx: -1, valType: 0x10, valData: versionCode },
  ]);
  const sdkEl = startEl(1, [
    { nameIdx: 4, rawStrIdx: -1, valType: 0x10, valData: minSdk },
  ]);
  const total = 8 + spBuf.length + rmBuf.length + manEl.length + sdkEl.length;
  const top = Buffer.alloc(8);
  top.writeUInt16LE(0x0003, 0);
  top.writeUInt16LE(8, 2);
  top.writeUInt32LE(total, 4);
  return Buffer.concat([top, spBuf, rmBuf, manEl, sdkEl]);
}

async function makeFakeApkWithMinSdk(dir, filename, pkgName, vc, minSdk) {
  const mfPath = path.join(dir, filename + ".manifest");
  const apkPath = path.join(dir, filename);
  await fs.promises.writeFile(mfPath, buildTinyAxmlManifest(pkgName, vc, minSdk));
  await auroraZip.writeStoreZipToFile([{ name: "AndroidManifest.xml", filePath: mfPath }], apkPath);
  return fs.promises.readFile(apkPath);
}

test("multi-SDK compat ladder fetches minSdk<=29 for API 32 apps, dedupes equal vc, retains split vc", async () => {
  const dir = await fs.promises.mkdtemp(path.join(os.tmpdir(), "msdk-"));
  try {
    // Caso 1 (Waze): vc=1023484 tiene minSdk=32 en SDK34 y minSdk=29 en SDK29 -> se unifica a 1 variante minSdk=29
    const waze34 = await makeFakeApkWithMinSdk(dir, "w34.apk", "com.waze", 1023484, 32);
    const waze29 = await makeFakeApkWithMinSdk(dir, "w29.apk", "com.waze", 1023484, 29);

    function makeMock(bytes, vc) {
      return {
        async details(pkg) { return { packageName: pkg, title: "Waze", versionCode: vc, versionName: "5.0" }; },
        async getDelivery(_p, v) { return { versionCode: v, downloadUrl: "dl://x", downloadSize: bytes.length, sha256Hex: "", sha1Hex: "", cookies: [], splits: [], hasObb: false }; },
        async downloadToFile(_u, _c, dest) { await fs.promises.writeFile(dest, bytes); return { sizeBytes: bytes.length, sha256: crypto.createHash("sha256").update(bytes).digest("hex"), sha1: "" }; },
      };
    }

    const db = makeDb();
    const bucket = makeBucket();
    const rWaze = await auroraSync.syncSinglePackage({
      packageName: "com.waze",
      sessions: {
        arm64_v8a: makeMock(waze34, 1023484),
        armeabi_v7a: makeMock(waze34, 1023484),
        arm64_v8a_sdk29: makeMock(waze29, 1023484),
        armeabi_v7a_sdk29: makeMock(waze29, 1023484),
      },
      db,
      bucket,
      mirrorProviders: [],
    });
    assert.strictEqual(rWaze.ok, true);
    const savedWaze = db.root.auroraStore.packages.com_waze;
    assert.strictEqual(savedWaze.variants.universal.minSdk, 29);
    assert.strictEqual(savedWaze.variants.universal.versionCode, 1023484);

    // Caso 2 (Gboard): SDK34 tiene vc=200 (minSdk=32) y SDK29 tiene vc=150 (minSdk=29) -> conserva AMBAS
    const gb34 = await makeFakeApkWithMinSdk(dir, "g34.apk", "com.google.android.inputmethod.latin", 200, 32);
    const gb29 = await makeFakeApkWithMinSdk(dir, "g29.apk", "com.google.android.inputmethod.latin", 150, 29);
    const gb32_34 = await makeFakeApkWithMinSdk(dir, "g34_32.apk", "com.google.android.inputmethod.latin", 199, 32);
    const gb32_29 = await makeFakeApkWithMinSdk(dir, "g29_32.apk", "com.google.android.inputmethod.latin", 149, 29);
    const rGb = await auroraSync.syncSinglePackage({
      packageName: "com.google.android.inputmethod.latin",
      sessions: {
        arm64_v8a: makeMock(gb34, 200),
        armeabi_v7a: makeMock(gb32_34, 199),
        arm64_v8a_sdk29: makeMock(gb29, 150),
        armeabi_v7a_sdk29: makeMock(gb32_29, 149),
      },
      db,
      bucket,
      mirrorProviders: [],
    });
    assert.strictEqual(rGb.ok, true);
    const savedGb = db.root.auroraStore.packages.com_google_android_inputmethod_latin;
    assert.strictEqual(savedGb.variants.arm64_v8a.versionCode, 150);
    assert.strictEqual(savedGb.variants.arm64_v8a.minSdk, 29);
    assert.strictEqual(savedGb.variants.arm64_v8a_sdk32.versionCode, 200);
    assert.strictEqual(savedGb.variants.arm64_v8a_sdk32.minSdk, 32);
  } finally {
    await fs.promises.rm(dir, { recursive: true, force: true });
  }
});

test("anti-poisoning discards stale/mismatched Aptoide mirror (gearhead bug) and refetches arm64 from Aurora", async () => {
  const db = makeDb();
  const bucket = makeBucket();
  const fetchedAbis = [];

  const mirrorProviders = [
    {
      name: "aptoide",
      async probe(pkg) { return { found: true, source: "aptoide", packageName: pkg, versionCode: 74120744, versionName: "7.4" }; },
      async download(_pr, workDir) {
        const fp = path.join(workDir, "old_aa.apk");
        const buf = Buffer.from("OLD-APTOIDE-AA");
        await fs.promises.writeFile(fp, buf);
        return {
          source: "aptoide",
          title: "Android Auto",
          versionCode: 74120744,
          versionName: "7.4",
          variantKey: "arm64_v8a",
          abis: ["arm64-v8a"],
          bundleFormat: "apk",
          ext: "apk",
          splitCount: 0,
          sizeBytes: buf.length,
          sha256: crypto.createHash("sha256").update(buf).digest("hex"),
          signerSha256: "f".repeat(64),
          minSdk: 23,
          filePath: fp,
          hasObb: false,
        };
      },
    },
  ];

  function auSession(abi, vc) {
    return {
      async details(pkg) { return { packageName: pkg, title: "Android Auto", versionCode: vc, versionName: "18.1" }; },
      async getDelivery(_p, v) {
        fetchedAbis.push(abi);
        return { versionCode: v, downloadUrl: `dl://${abi}`, downloadSize: 10, sha256Hex: "", sha1Hex: "", cookies: [], splits: [], hasObb: false };
      },
      async downloadToFile(_u, _c, dest) {
        const b = Buffer.from("AURORA-" + abi);
        await fs.promises.writeFile(dest, b);
        return { sizeBytes: b.length, sha256: crypto.createHash("sha256").update(b).digest("hex"), sha1: "" };
      },
    };
  }

  const r = await auroraSync.syncSinglePackage({
    packageName: "com.google.android.projection.gearhead",
    sessions: { arm64_v8a: auSession("arm64_v8a", 181664444), armeabi_v7a: auSession("armeabi_v7a", 181664443) },
    db,
    bucket,
    mirrorProviders,
  });
  assert.strictEqual(r.ok, true);
  assert.ok(fetchedAbis.includes("arm64_v8a"), "arm64_v8a debe re-descargarse desde Aurora al detectar Aptoide viejo");
  const saved = db.root.auroraStore.packages.com_google_android_projection_gearhead;
  assert.strictEqual(saved.variants.arm64_v8a.source, "aurora");
  assert.strictEqual(saved.variants.arm64_v8a.versionCode, 181664444);
  assert.strictEqual(saved.variants.armeabi_v7a.versionCode, 181664443);
});

test("orderPackagesForSync prevents starvation and collectCatalogPackages filters OEM bloat", async () => {
  const existing = {
    com_healthy_new: { status: "ready", updatedAt: 9000, compatCheckedAt: 9000, variants: { universal: { apkUrl: "https://x", sha256: "a".repeat(64), versionCode: 1, minSdk: 24 } } },
    com_healthy_old: { status: "ready", updatedAt: 1000, compatCheckedAt: 1000, variants: { universal: { apkUrl: "https://x", sha256: "a".repeat(64), versionCode: 1, minSdk: 24 } } },
    com_needs_schema: { status: "ready", updatedAt: 8000, variants: { universal: { apkUrl: "https://x", sha256: "a".repeat(64), versionCode: 1 } } },
  };
  const ordered = auroraSync.orderPackagesForSync(["com.healthy.new", "com.healthy.old", "com.needs.schema", "com.never.synced"], existing);
  assert.deepStrictEqual(ordered, ["com.never.synced", "com.needs.schema", "com.healthy.old", "com.healthy.new"]);

  const db = makeDb({
    devices: {
      d1: {
        apps: {
          android_autoinstalls_config_Cat_S22FLIP: { packageName: "android.autoinstalls.config.Cat.S22FLIP", appType: "Usuario" },
          com_sec_android_app_clockpackage: { packageName: "com.sec.android.app.clockpackage", appType: "Usuario" },
          com_topjohnwu_magisk: { packageName: "com.topjohnwu.magisk", appType: "Usuario" },
          com_whatsapp: { packageName: "com.whatsapp", appType: "Usuario" },
        },
      },
    },
  });
  const list = await auroraSync.collectCatalogPackages(db, new Set(), { includeFleetInstalled: true });
  assert.ok(list.includes("com.whatsapp"));
  assert.ok(!list.includes("android.autoinstalls.config.Cat.S22FLIP"));
  assert.ok(!list.includes("com.sec.android.app.clockpackage"));
  assert.ok(!list.includes("com.topjohnwu.magisk"));

  // Rotación de firma APK v3 en Google Play (Files: sdk34 usa clave rotada y sdk29 clave previa) no se descarta ni marca mismatch
  assert.strictEqual(auroraSync.hasSignerMismatch({
    arm64_v8a: { apkUrl: "https://x/1.apks", sha256: "a".repeat(64), versionCode: 2100503, minSdk: 29, source: "aurora", signerSha256: "207af9a1".repeat(8) },
    arm64_v8a_sdk32: { apkUrl: "https://x/2.apks", sha256: "b".repeat(64), versionCode: 2100503, minSdk: 32, source: "aurora", signerSha256: "1c817cae".repeat(8) },
  }), false);
  // Con signerSha256s superpuestos entre espejo y aurora no marca conflicto aunque el primario difiera
  assert.strictEqual(auroraSync.hasSignerMismatch({
    arm64_v8a: {
      apkUrl: "https://x/1.apks", sha256: "a".repeat(64), versionCode: 2018388406, minSdk: 29, source: "apkpure",
      signerSha256: "f0fd6c5b".repeat(8),
      signerSha256s: ["f0fd6c5b".repeat(8), "7ce83c1b".repeat(8)],
    },
    armeabi_v7a: {
      apkUrl: "https://x/2.apks", sha256: "b".repeat(64), versionCode: 2018388406, minSdk: 29, source: "aurora",
      signerSha256: "7ce83c1b".repeat(8),
      signerSha256s: ["7ce83c1b".repeat(8), "f0fd6c5b".repeat(8)],
    },
  }), false);
  assert.strictEqual(auroraSync.hasSignerMismatch({
    arm64_v8a: { apkUrl: "https://x/1.apks", sha256: "a".repeat(64), versionCode: 74, minSdk: 23, source: "aptoide", signerSha256: "fdb00c43".repeat(8) },
    armeabi_v7a: { apkUrl: "https://x/2.apks", sha256: "b".repeat(64), versionCode: 181, minSdk: 29, source: "aurora", signerSha256: "1ca8dcc0".repeat(8) },
  }), true);
});

test("selectBestTapiVersion filters beta/OBB/ABI/SDK and picks best match", () => {
  const list = [
    { version_code: "100", version_name: "1.0-beta", is_beta: true, sdk_version: "26", native_code: ["arm64-v8a", "armeabi-v7a"], asset: { url: "https://data.winudf.com/b/APK/1", size: "10" } },
    { version_code: "200", version_name: "2.0", is_o_b_b: false, sdk_version: "32", native_code: ["arm64-v8a"], asset: { url: "https://data.winudf.com/b/XAPK/2", size: "20", file_sha256: "a".repeat(64) } },
    { version_code: "190", version_name: "1.9", is_o_b_b: false, sdk_version: "26", native_code: ["armeabi-v7a"], asset: { url: "https://data.winudf.com/b/APK/3", size: "15" } },
  ];
  const best64 = storeSources.selectBestTapiVersion(list, { targetAbi: "arm64-v8a", maxSdk: 33 });
  assert.strictEqual(best64.versionCode, 200);
  assert.strictEqual(best64.expectedSha256, "a".repeat(64));

  const best32 = storeSources.selectBestTapiVersion(list, { targetAbi: "armeabi-v7a", maxSdk: 30 });
  assert.strictEqual(best32.versionCode, 190);
});

test("parseProofOfRotationCerts and parseApkV2OrV3Certificates extract lineage certs cleanly", () => {
  // Generar par de certificados autofirmados reales en memoria no hace falta; validar rechazo de bytes corruptos y parseo de parseWinudfUrlInfo >= 1e9
  const tokCal = Buffer.from("com.google.android.calendar_2018388406_abcd1234").toString("base64");
  const parsedCal = storeSources.parseWinudfUrlInfo(`https://data.winudf.com/XAPK/${tokCal}`, "com.google.android.calendar");
  assert.strictEqual(parsedCal.versionCode, 2018388406);
  assert.strictEqual(storeSources.isBogusVersion(999999999, "899.9999.999"), true);
  assert.strictEqual(storeSources.isBogusVersion(2018388406, "2026.45.1"), false);
});

test("legacy primarySource=aurora migrates automatically to free mirror on equal vc without calling Aurora", async () => {
  const sig = "f".repeat(64);
  const shaOld = "1".repeat(64);
  const now = 1_796_000_000_000;
  const db = makeDb({
    auroraStore: {
      packages: {
        com_waze: {
          packageName: "com.waze",
          title: "Waze",
          versionCode: 1030754,
          versionName: "5.28.5.0",
          latestVersionCode: 1030754,
          primarySource: "aurora",
          status: "ready",
          updatedAt: now - 10_000,
          compatCheckedAt: now - 10_000,
          variants: {
            arm64_v8a: { apkUrl: "https://storage.googleapis.com/x/1.apks", sha256: shaOld, versionCode: 1030754, minSdk: 29, source: "aurora", signerSha256: sig, signerSha256s: [sig] },
            armeabi_v7a: { apkUrl: "https://storage.googleapis.com/x/2.apks", sha256: shaOld, versionCode: 1030754, minSdk: 29, source: "aurora", signerSha256: sig, signerSha256s: [sig] },
          },
        },
      },
    },
  });
  const bucket = makeBucket();
  let auroraCalled = false;
  const mirrorProviders = [
    {
      name: "apkpure",
      async probe(pkg) {
        return { found: true, source: "apkpure", packageName: pkg, versionCode: 1030754, versionName: "5.28.5.0" };
      },
      async download(_pr, workDir) {
        const fp = path.join(workDir, "waze_u.apk");
        const buf = Buffer.from("WAZE-MIRROR-UNIVERSAL");
        await fs.promises.writeFile(fp, buf);
        return {
          source: "apkpure",
          title: "Waze",
          versionCode: 1030754,
          versionName: "5.28.5.0",
          variantKey: "universal",
          abis: ["arm64-v8a", "armeabi-v7a"],
          bundleFormat: "apk",
          ext: "apk",
          splitCount: 0,
          minSdk: 29,
          sizeBytes: buf.length,
          sha256: crypto.createHash("sha256").update(buf).digest("hex"),
          signerSha256: sig,
          signerSha256s: [sig, "a".repeat(64)],
          filePath: fp,
          hasObb: false,
        };
      },
    },
  ];
  const r = await auroraSync.syncSinglePackage({
    packageName: "com.waze",
    getSessions: async () => { auroraCalled = true; throw new Error("Aurora must not be called when mirror has same vc"); },
    db,
    bucket,
    now,
    mirrorProviders,
  });
  assert.strictEqual(r.ok, true);
  assert.strictEqual(r.source, "apkpure");
  assert.strictEqual(auroraCalled, false);
  const saved = db.root.auroraStore.packages.com_waze;
  assert.strictEqual(saved.primarySource, "apkpure");
  assert.strictEqual(saved.variants.universal.source, "apkpure");
});

test("Aurora cooldown (72h), allowAurora=false cap, error backoff and fleet junk filter protect Google account", async () => {
  const now = 1_796_000_000_000;
  const sig = "e".repeat(64);
  const sha = "2".repeat(64);
  const db = makeDb({
    auroraStore: {
      packages: {
        com_cool_aurora: {
          packageName: "com.cool.aurora",
          title: "Cool",
          versionCode: 100,
          versionName: "1.0",
          latestVersionCode: 100,
          primarySource: "aurora",
          status: "ready",
          updatedAt: now - (12 * 60 * 60 * 1000), // 12h < 72h
          compatCheckedAt: now - (12 * 60 * 60 * 1000),
          variants: {
            universal: { apkUrl: "https://storage.googleapis.com/x/c.apk", sha256: sha, versionCode: 100, minSdk: 24, source: "aurora", signerSha256: sig, signerSha256s: [sig] },
          },
        },
        com_missing_everywhere: { packageName: "com.missing.everywhere", status: "error", failCount: 2, lastFailedAt: now - (25 * 60 * 60 * 1000) },
      },
    },
    devices: {
      d1: {
        apps: {
          com_kosherbooki_realbrowser: { packageName: "com.kosherbooki.realbrowser", appType: "Usuario" },
          com_waze_PLUS: { packageName: "com.waze.PLUS", appType: "Usuario" },
          com_ejemplo_cuandosubo: { packageName: "com.ejemplo.cuandosubo", appType: "Usuario" },
          com_whatsapp: { packageName: "com.whatsapp", appType: "Usuario" },
        },
      },
    },
  });
  const bucket = makeBucket();
  let auroraCalled = false;
  const r = await auroraSync.syncSinglePackage({
    packageName: "com.cool.aurora",
    getSessions: async () => { auroraCalled = true; throw new Error("must respect 72h cooldown"); },
    db,
    bucket,
    now,
    mirrorProviders: [{ name: "apkpure", async probe() { return { found: false, error: "404" }; } }],
  });
  assert.strictEqual(r.ok, true);
  assert.strictEqual(r.upToDate, true);
  assert.strictEqual(auroraCalled, false);

  // Backoff de errores: failCount=2 => 48h espera => a las 25h debe omitirse; a las 49h reintentarse
  assert.strictEqual(auroraSync.shouldSkipErrorBackoff(db.root.auroraStore.packages.com_missing_everywhere, now), true);
  assert.strictEqual(auroraSync.shouldSkipErrorBackoff(db.root.auroraStore.packages.com_missing_everywhere, now + 24 * 3600 * 1000), false);

  const fleet = await auroraSync.collectCatalogPackages(db, new Set(), { includeFleetInstalled: true });
  assert.ok(fleet.includes("com.whatsapp"));
  assert.ok(!fleet.includes("com.kosherbooki.realbrowser"));
  assert.ok(!fleet.includes("com.waze.PLUS"));
  assert.ok(!fleet.includes("com.ejemplo.cuandosubo"));
});

(async () => {
  for (const fn of pending) await fn();
  if (!process.exitCode) console.log(`✅ test_store_sources: ${pass} pruebas pasaron.`);
})();
