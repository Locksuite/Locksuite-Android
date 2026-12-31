'use strict';

const assert = require('assert');
const crypto = require('crypto');
const Catalog = require('../admin-backend/public/presets/js/locksuite-catalog.js');
const Codec = require('../admin-backend/public/presets/js/locksuite-preset-codec.js');

async function main() {
  let passed = 0;
  function test(name, fn) {
    fn();
    passed++;
    console.log(`  PASS: ${name}`);
  }
  async function testAsync(name, fn) {
    await fn();
    passed++;
    console.log(`  PASS: ${name}`);
  }

  console.log('Testing LockSuite Preset Codec...');

  test('canonicalizeJson sorts keys and escapes </ like Android JSONObject.quote', () => {
    const out = Codec.canonicalizeJson({ b: 1, a: '</script>', c: [true, { y: 2, x: 1 }] });
    assert.strictEqual(out, '{"a":"<\\/script>","b":1,"c":[true,{"x":1,"y":2}]}');
  });

  test('HMAC-SHA256 matches Node crypto.createHmac with LockSuite key', () => {
    const sample = { masterProfileId: 'trabajo', playStoreMode: 'trabajo', label: 'A</B>' };
    const canonical = Codec.canonicalizeJson(sample);
    const expected = crypto.createHmac('sha256', 'LockSuiteMDM_Preset_HMAC_SecretKey_2026').update(canonical).digest('hex');
    assert.strictEqual(Codec.signPresetData(sample), expected);
  });

  test('Catalog contains all 9 Argentina apps and protects NEVER_OFFERED', () => {
    const ar = Catalog.CATALOG.filter(a => a.category === 'argentina').map(a => a.packageName);
    assert.strictEqual(ar.length, 9);
    ['com.beatmobile.ak', 'ar.vaad.catalogo.app', 'com.didiglobal.passenger', 'com.mercadopago.wallet',
      'ar.com.bancar.uala', 'ar.com.personalpay', 'com.brubank', 'com.mosync.app_Banco_Galicia', 'ar.com.santander.rio.mbanking'
    ].forEach(pkg => assert.ok(ar.includes(pkg), `Missing Argentina app: ${pkg}`));
    assert.ok(Catalog.isNeverOffered('com.ejemplo.locksuite'));
    assert.ok(Catalog.isNeverOffered('com.android.vending'));
    assert.strictEqual(Catalog.MAX_EXTRAS, 100);
  });

  test('validatePin rejects trivial, short, long, and non-digit PINs', () => {
    assert.strictEqual(Codec.validatePin('1234').valid, false);
    assert.strictEqual(Codec.validatePin('4321').valid, false);
    assert.strictEqual(Codec.validatePin('1111').valid, false);
    assert.strictEqual(Codec.validatePin('1212').valid, false);
    assert.strictEqual(Codec.validatePin('12a4').valid, false);
    assert.strictEqual(Codec.validatePin('123').valid, false);
    assert.strictEqual(Codec.validatePin('1234567890123').valid, false);
    assert.strictEqual(Codec.validatePin('2947').valid, true);
    assert.strictEqual(Codec.validatePin('740295').valid, true);
  });

  await testAsync('hashAdminPin emits exact PinManager dual-hash format (SHA-256 + pbkdf2:sha256:120000:<b64>)', async () => {
    const bundle = await Codec.hashAdminPin('2947');
    assert.ok(Codec.isValidPrehashedSha256(bundle.pinHash, bundle.pinSalt));
    assert.ok(Codec.isValidPrehashedPbkdf2(bundle.pinLocalHash, bundle.pinLocalSalt));
    assert.ok(bundle.pinLocalHash.startsWith('pbkdf2:sha256:120000:'));

    const shaSalt = Buffer.from(bundle.pinSalt, 'base64');
    const shaCheck = crypto.createHash('sha256').update(shaSalt).update(Buffer.from('2947', 'utf8')).digest('base64');
    assert.strictEqual(bundle.pinHash, shaCheck);

    const localSalt = Buffer.from(bundle.pinLocalSalt, 'base64');
    const pbkdfCheck = crypto.pbkdf2Sync(Buffer.from('2947', 'utf8'), localSalt, 120000, 32, 'sha256').toString('base64');
    assert.strictEqual(bundle.pinLocalHash, `pbkdf2:sha256:120000:${pbkdfCheck}`);
  });

  await testAsync('buildPresetFromState -> verifyPresetObject -> parsePresetIntoState roundtrip', async () => {
    const st = Codec.createDefaultState('trabajo');
    st.presetName = 'Prueba </script> Argentina';
    st.stealthModeEnabled = true;
    st.watermarkEnabled = true;
    st.watermarkSize = 'large';
    st.storeApps['com.brubank'] = true;
    st.storeApps['com.waze'] = false;
    st.customApps.push({ packageName: 'org.example.custom', label: 'Custom', access: 'noweb' });
    st.customApps.push({ packageName: 'com.ejemplo.locksuite', label: 'Forbidden', access: 'full' });
    st.dnsRules = { 'google.com': 'ALLOW', 'bad.example.org': 'FORCE_BLOCK' };
    st.adminPin = await Codec.hashAdminPin('8391');

    const built = Codec.buildPresetFromState(st, 1700000000000);
    const verified = Codec.verifyPresetObject(built);
    assert.strictEqual(verified.valid, true);
    assert.strictEqual(verified.summary.hasPin, true);
    assert.strictEqual(verified.summary.stealthMode, true);
    assert.strictEqual(verified.summary.dnsCount, 2);
    assert.strictEqual(built.data.dnsRules['google.com'], 'ALLOW');
    assert.strictEqual(built.data.dnsRules['bad.example.org'], 'FORCE_BLOCK');
    assert.ok(built.data.playStoreExtras.some(e => e.packageName === 'org.example.custom' && e.access === 'noweb'));
    assert.ok(!built.data.playStoreExtras.some(e => e.packageName === 'com.ejemplo.locksuite'));
    assert.ok(built.data.playStoreExtras.some(e => e.packageName === 'com.waze' && e.status === 'blocked'));

    // Tamper fails verification
    const tampered = JSON.parse(JSON.stringify(built));
    tampered.data.playStoreMode = 'lite';
    assert.strictEqual(Codec.verifyPresetObject(tampered).valid, false);

    // Parse back
    const parsed = Codec.parsePresetIntoState(built);
    assert.strictEqual(parsed.ok, true);
    assert.strictEqual(parsed.state.watermarkSize, 'large');
    assert.strictEqual(parsed.state.stealthModeEnabled, true);
    assert.strictEqual(parsed.state.dnsRules['google.com'], 'ALLOW');
    assert.strictEqual(parsed.state.storeApps['com.waze'], false);
    assert.ok(parsed.state.customApps.some(a => a.packageName === 'org.example.custom'));
  });

  test('buildPresetFromState omits dnsRules and playStoreExtras when empty', () => {
    const st = Codec.createDefaultState('trabajo');
    const built = Codec.buildPresetFromState(st, 1700000000000);
    assert.strictEqual(built.data.dnsRules, undefined);
    assert.strictEqual(built.data.playStoreExtras, undefined);
  });

  console.log(`\nAll ${passed} preset codec tests passed!`);
}

main().catch(err => {
  console.error('TEST FAILED:', err);
  process.exit(1);
});
