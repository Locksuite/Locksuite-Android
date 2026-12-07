"use strict";

const assert = require("assert");
const path = require("path");
const usage = require(path.join(__dirname, "..", "admin-backend", "functions", "usage_limits.js"));
const auroraSync = require(path.join(__dirname, "..", "admin-backend", "functions", "aurora_sync.js"));

let passed = 0;
function test(name, fn) {
  return Promise.resolve()
    .then(fn)
    .then(() => {
      passed += 1;
    })
    .catch((err) => {
      console.error("FAIL:", name, err);
      process.exitCode = 1;
    });
}

(async () => {
  await test("classifyR2Action & classifyGcsMethod", () => {
    assert.strictEqual(usage.classifyR2Action("PutObject"), "A");
    assert.strictEqual(usage.classifyR2Action("ListObjects"), "A");
    assert.strictEqual(usage.classifyR2Action("GetObject"), "B");
    assert.strictEqual(usage.classifyR2Action("HeadObject"), "B");
    assert.strictEqual(usage.classifyR2Action("DeleteObject"), "free");

    assert.strictEqual(usage.classifyGcsMethod("WriteObject"), "A");
    assert.strictEqual(usage.classifyGcsMethod("ListObjects"), "A");
    assert.strictEqual(usage.classifyGcsMethod("ReadObject"), "B");
    assert.strictEqual(usage.classifyGcsMethod("GetObjectMetadata"), "B");
    assert.strictEqual(usage.classifyGcsMethod("DeleteObject"), "free");
  });

  await test("buildQuotaItem status & monthly projection", () => {
    const win = usage.getMonthWindow(Date.UTC(2026, 11, 10, 12, 0, 0)); // Dic 10, 31 días
    assert.strictEqual(win.daysInMonth, 31);
    assert.strictEqual(win.monthKey, "2026-12");

    const okItem = usage.buildQuotaItem(usage.FREE_LIMITS.rtdb_storage, 100 * 1024 * 1024, {}, win);
    assert.strictEqual(okItem.status, "ok");
    assert.ok(okItem.pct < 15);
    assert.ok(okItem.remaining > 0);

    // 9 GB in 9.5 days -> ~29.4 GB projected vs 10 GB limit => warn or over
    const warnPace = usage.buildQuotaItem(usage.FREE_LIMITS.rtdb_egress, 4 * 1024 ** 3, {}, win);
    assert.strictEqual(warnPace.status, "warn");
    assert.ok(warnPace.projectedPct > 100);

    const overItem = usage.buildQuotaItem(usage.FREE_LIMITS.hosting_storage, 15 * 1024 ** 3, {}, win);
    assert.strictEqual(overItem.status, "over");
    assert.strictEqual(overItem.remaining, 0);
  });

  await test("aggregateMonitoringSeries groups labels and daily points", () => {
    const series = [
      {
        resource: { labels: { service_name: "svcA" } },
        metric: { labels: {} },
        points: [
          { interval: { startTime: "2026-12-06T00:00:00Z", endTime: "2026-12-07T00:00:00Z" }, value: { int64Value: "100" } },
          { interval: { startTime: "2026-12-05T00:00:00Z", endTime: "2026-12-06T00:00:00Z" }, value: { int64Value: "50" } },
        ],
      },
      {
        resource: { labels: { service_name: "svcB" } },
        metric: { labels: {} },
        points: [
          { interval: { startTime: "2026-12-06T00:00:00Z", endTime: "2026-12-07T00:00:00Z" }, value: { doubleValue: 25.5 } },
        ],
      },
    ];
    const agg = usage.aggregateMonitoringSeries(series, { labelKey: "resource.service_name" });
    assert.strictEqual(agg.totalSum, 175.5);
    assert.strictEqual(agg.breakdown.svcA.sum, 150);
    assert.strictEqual(agg.breakdown.svcA.latest, 100);
    assert.strictEqual(agg.daily.length, 2);
    assert.deepStrictEqual(agg.daily[1], { date: "2026-12-06", value: 125.5 });
  });

  await test("analyzeRtdbSizes excludes secrets and ranks devices/fields", () => {
    const res = usage.analyzeRtdbSizes({
      serverSecrets: { cloudflare: { apiToken: "SECRET_SHOULD_NOT_APPEAR" } },
      deviceSecrets: { dev1: { secret: "NOPE" } },
      devices: {
        dev1: { info: { alias: "Camión 1", model: "CAT S22" }, apps: { a: "x".repeat(2000) } },
        dev2: { info: { model: "Qin F21" }, apps: { b: "y".repeat(200) } },
      },
      deviceDiag: { d1: { logs: "z".repeat(1200) } },
    });
    assert.strictEqual(res.deviceCount, 2);
    assert.ok(!res.nodes.some((n) => n.key === "serverSecrets" || n.key === "deviceSecrets"));
    assert.strictEqual(res.nodes[0].key, "devices");
    assert.strictEqual(res.topDevices[0].id, "dev1");
    assert.strictEqual(res.topDevices[0].label, "Camión 1");
    assert.strictEqual(res.deviceFields[0].field, "apps");
  });

  await test("analyzeGcsFiles breaks down aurora vs apks & top packages", () => {
    const gcs = usage.analyzeGcsFiles([
      { name: "aurora/com_didi/10.apk", metadata: { size: String(500 * 1024 * 1024) } },
      { name: "aurora/com_didi/10_split.apk", metadata: { size: String(300 * 1024 * 1024) } },
      { name: "aurora/com_waze/2.apk", metadata: { size: String(100 * 1024 * 1024) } },
      { name: "apks/custom.apk", metadata: { size: String(20 * 1024 * 1024) } },
    ]);
    assert.strictEqual(gcs.totalObjects, 4);
    assert.strictEqual(gcs.topPackages[0].packageKey, "com_didi");
    assert.strictEqual(gcs.topPackages[0].objects, 2);
    assert.strictEqual(gcs.topPackages[0].mb, 800);
  });

  await test("analyzeCloudflareAccount aggregates R2 and Workers metrics", () => {
    const win = usage.getMonthWindow(Date.UTC(2026, 11, 7, 15, 0, 0));
    const cf = usage.analyzeCloudflareAccount(
      {
        r2StorageAdaptiveGroups: [
          { dimensions: { bucketName: "locksuite-ota", date: "2026-12-06" }, max: { payloadSize: 1000, metadataSize: 10, objectCount: 5 } },
          { dimensions: { bucketName: "locksuite-ota", date: "2026-12-07" }, max: { payloadSize: 2000, metadataSize: 20, objectCount: 8 } },
        ],
        r2OperationsAdaptiveGroups: [
          { dimensions: { actionType: "PutObject", bucketName: "locksuite-ota", date: "2026-12-07" }, sum: { requests: 12, responseObjectSize: 0 } },
          { dimensions: { actionType: "GetObject", bucketName: "locksuite-ota", date: "2026-12-07" }, sum: { requests: 300, responseObjectSize: 5000000 } },
          { dimensions: { actionType: "DeleteObject", bucketName: "locksuite-ota", date: "2026-12-07" }, sum: { requests: 4, responseObjectSize: 0 } },
        ],
        workersInvocationsAdaptive: [
          { dimensions: { scriptName: "locksuite-panel", date: "2026-12-06" }, sum: { requests: 200, errors: 1, subrequests: 2 }, quantiles: { cpuTimeP50: 500, cpuTimeP99: 1500 } },
          { dimensions: { scriptName: "locksuite-panel", date: "2026-12-07" }, sum: { requests: 450, errors: 0, subrequests: 1 }, quantiles: { cpuTimeP50: 600, cpuTimeP99: 2400 } },
        ],
      },
      win
    );
    assert.strictEqual(cf.configured, true);
    assert.strictEqual(cf.r2StorageBytes, 2020);
    assert.strictEqual(cf.r2Objects, 8);
    assert.strictEqual(cf.r2OpsClassA, 12);
    assert.strictEqual(cf.r2OpsClassB, 300);
    assert.strictEqual(cf.r2OpsFree, 4);
    assert.strictEqual(cf.workersRequestsMtd, 650);
    assert.strictEqual(cf.workersRequestsToday, 450);
    assert.strictEqual(cf.workersCpuP99Ms, 2.4);
  });

  await test("collectUsageReport handles full flow, masking, partial errors and caching", async () => {
    usage.clearMemoryCache();
    const fakeStore = {
      "serverSecrets/cloudflare": { accountId: "1234567890abcdef1234567890abcdef", apiToken: "ULTRA_SECRET_CF_TOKEN_999" },
      devices: { d1: { info: { alias: "Unit 1" }, apps: { p: "abc" } } },
      auroraStore: { meta: { lastAutoSummary: { synced: 3, budgetHit: false } }, packages: { a_b: { status: "ready" } } },
    };
    const fakeDb = {
      ref(p) {
        return {
          async once() {
            return { val: () => (fakeStore[p] !== undefined ? fakeStore[p] : null) };
          },
          async set(v) {
            fakeStore[p] = v;
          },
        };
      },
    };
    const fakeFetch = async (url) => {
      if (url.includes("monitoring.googleapis.com")) {
        if (url.includes("firebasehosting.googleapis.com%2Fstorage")) {
          return {
            ok: true,
            status: 200,
            text: async () =>
              JSON.stringify({
                timeSeries: [
                  {
                    resource: { labels: {} },
                    metric: { labels: {} },
                    points: [{ interval: { startTime: "2026-12-07T00:00:00Z" }, value: { doubleValue: 15 * 1024 ** 3 } }],
                  },
                ],
              }),
          };
        }
        return { ok: true, status: 200, text: async () => JSON.stringify({ timeSeries: [] }) };
      }
      if (url.includes("firebasehosting.googleapis.com")) {
        return { ok: true, status: 200, text: async () => JSON.stringify({ versions: [{ status: "FINALIZED" }], releases: [] }) };
      }
      if (url.includes("cloudscheduler.googleapis.com")) {
        return { ok: true, status: 200, text: async () => JSON.stringify({ jobs: [{ name: "j1", schedule: "0 */12 * * *" }] }) };
      }
      if (url.includes("artifactregistry.googleapis.com")) {
        // Simulamos un error parcial en AR para verificar resiliencia
        return { ok: false, status: 403, statusText: "Forbidden", text: async () => JSON.stringify({ error: { message: "denied" } }) };
      }
      if (url.includes("cloudflare.com/client/v4/graphql")) {
        return {
          ok: true,
          status: 200,
          text: async () =>
            JSON.stringify({
              data: {
                viewer: {
                  accounts: [
                    {
                      r2StorageAdaptiveGroups: [],
                      r2OperationsAdaptiveGroups: [],
                      workersInvocationsAdaptive: [],
                    },
                  ],
                },
              },
            }),
        };
      }
      throw new Error("Unexpected URL: " + url);
    };

    const report = await usage.collectUsageReport({
      nowMs: Date.UTC(2026, 11, 7, 14, 0, 0),
      forceRefresh: true,
      db: fakeDb,
      auth: { listUsers: async () => ({ users: [{ providerData: [] }, { providerData: [{ providerId: "password" }] }] }) },
      bucket: { getFiles: async () => [[{ name: "aurora/pkg/1.apk", metadata: { size: "1048576" } }]] },
      accessTokenProvider: async () => "fake-gcp-token",
      fetchImpl: fakeFetch,
    });

    assert.strictEqual(report.cached, false);
    assert.strictEqual(report.cloudflareConfig.configured, true);
    assert.strictEqual(report.cloudflareConfig.accountIdMasked, "1234...cdef");
    assert.ok(!JSON.stringify(report).includes("ULTRA_SECRET_CF_TOKEN_999"), "Nunca debe filtrar apiToken en la respuesta");
    assert.ok(!JSON.stringify(report).includes("1234567890abcdef1234567890abcdef"), "No debe filtrar accountId completo");
    assert.ok(report.errors.some((e) => e.includes("artifactRegistry")), "Debe registrar error parcial sin abortar");

    const hostingQuota = report.quotas.find((q) => q.id === "hosting_storage");
    assert.strictEqual(hostingQuota.status, "over");
    assert.ok(report.recommendations.some((r) => r.target === "Firebase Hosting"));

    // Segunda llamada sin forceRefresh debe usar caché en memoria
    const cachedMem = await usage.collectUsageReport({ nowMs: Date.UTC(2026, 11, 7, 14, 1, 0), db: fakeDb });
    assert.strictEqual(cachedMem.cached, true);
    assert.strictEqual(cachedMem.cacheSource, "memory");

    // Limpiando caché en memoria debe recuperar caché desde RTDB
    usage.clearMemoryCache();
    const cachedRtdb = await usage.collectUsageReport({ nowMs: Date.UTC(2026, 11, 7, 14, 2, 0), db: fakeDb });
    assert.strictEqual(cachedRtdb.cached, true);
    assert.strictEqual(cachedRtdb.cacheSource, "rtdb");
  });

  await test("purgeExpiredObsoleteAuroraObjects elimina solo huérfanos > graceMs y conserva activos y grace", async () => {
    const now = Date.UTC(2026, 11, 7, 12, 0, 0);
    const daysAgo = (d) => new Date(now - d * 86400000).toISOString();
    const deleted = [];
    const fakeBucket = {
      async getFiles({ prefix }) {
        assert.strictEqual(prefix, "aurora/");
        return [[
          { name: "aurora/com_ok/2_arm64_v8a.apks", metadata: { size: "1000", updated: daysAgo(15) }, delete: async () => deleted.push("active") },
          { name: "aurora/com_ok/1_arm64_v8a.apks", metadata: { size: "5000", updated: daysAgo(3) }, delete: async () => deleted.push("grace") },
          { name: "aurora/com_ok/0_arm64_v8a.apks", metadata: { size: "9000", updated: daysAgo(9) }, delete: async () => deleted.push("expired_orphan") },
          { name: "aurora/custom/s1.apk", metadata: { size: "4000", updated: daysAgo(20) }, delete: async () => deleted.push("store_active") },
        ]];
      },
    };
    const fakeDb = {
      ref(p) {
        return {
          async once() {
            if (p === "auroraStore/packages") {
              return { val: () => ({ com_ok: { variants: { arm64_v8a: { apkUrl: "https://storage.googleapis.com/locksuite-nueva-store-apks/aurora/com_ok/2_arm64_v8a.apks" } } } }) };
            }
            if (p === "storeApps") {
              return { val: () => ({ app1: { storagePath: "aurora/custom/s1.apk" } }) };
            }
            return { val: () => null };
          },
        };
      },
    };
    const stats = await auroraSync.purgeExpiredObsoleteAuroraObjects({ db: fakeDb, bucket: fakeBucket, now });
    assert.deepStrictEqual(deleted, ["expired_orphan"]);
    assert.strictEqual(stats.deleted, 1);
    assert.strictEqual(stats.skippedGrace, 1);
    assert.strictEqual(stats.freedBytes, 9000);
  });

  if (!process.exitCode) console.log("OK (" + passed + " pruebas usage_limits)");
})();
