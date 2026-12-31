/* =========================================================================
   LockSuite Preset Codec & Crypto (UMD: window.LockSuitePresetCodec / module.exports)
   Exact parity with:
     - PolicyManager.kt (canonicalizeJson escaping "</" as "<\/" + HMAC-SHA256)
     - PinManager.kt (dual hash: SHA-256(salt||pin) + "pbkdf2:sha256:120000:<b64>")
     - PresetProvisioningReceiver.kt (playStoreExtras + stealthModeEnabled + adminPin)
   Zero external dependencies — works on HTTPS, file://, and Node.js.
   ========================================================================= */
(function (root, factory) {
  if (typeof module === "object" && module.exports) {
    var cat = require("./locksuite-catalog.js");
    module.exports = factory(cat);
  } else {
    root.LockSuitePresetCodec = factory(root.LockSuiteCatalog);
  }
})(typeof self !== "undefined" ? self : this, function (Catalog) {
  "use strict";

  var PRESET_HMAC_KEY = "LockSuiteMDM_Preset_HMAC_SecretKey_2026";
  var PBKDF2_PREFIX = "pbkdf2:";
  var PBKDF2_ITERATIONS = 120000;
  var PBKDF2_KEY_LEN = 32;
  var SALT_LEN = 16;
  var HANDOFF_KEY = "locksuite_pending_install_preset";

  var PACKAGE_REGEX = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/;
  var DOMAIN_REGEX = /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+$/;
  var VALID_DNS_RULES = { ALLOW: true, FORCE_ALLOW: true, BLOCK: true, FORCE_BLOCK: true };
  var B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

  function utf8ToBytes(str) {
    var s = String(str);
    if (typeof TextEncoder !== "undefined") return new TextEncoder().encode(s);
    var out = [];
    for (var i = 0; i < s.length; i++) {
      var c = s.charCodeAt(i);
      if (c < 0x80) out.push(c);
      else if (c < 0x800) out.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f));
      else if (c >= 0xd800 && c <= 0xdbff && i + 1 < s.length) {
        var c2 = s.charCodeAt(++i);
        var cp = 0x10000 + (((c & 0x3ff) << 10) | (c2 & 0x3ff));
        out.push(0xf0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3f), 0x80 | ((cp >> 6) & 0x3f), 0x80 | (cp & 0x3f));
      } else {
        out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f));
      }
    }
    return new Uint8Array(out);
  }

  function bytesToHex(bytes) {
    var hex = "";
    for (var i = 0; i < bytes.length; i++) {
      var b = bytes[i] & 0xff;
      hex += (b < 16 ? "0" : "") + b.toString(16);
    }
    return hex;
  }

  function bytesToBase64(bytes) {
    var out = "";
    var i = 0;
    while (i < bytes.length) {
      var b0 = bytes[i++];
      var has1 = i < bytes.length;
      var b1 = has1 ? bytes[i++] : 0;
      var has2 = i < bytes.length;
      var b2 = has2 ? bytes[i++] : 0;
      out += B64_CHARS[b0 >> 2];
      out += B64_CHARS[((b0 & 3) << 4) | (b1 >> 4)];
      out += has1 ? B64_CHARS[((b1 & 15) << 2) | (b2 >> 6)] : "=";
      out += has2 ? B64_CHARS[b2 & 63] : "=";
    }
    return out;
  }

  function base64ToBytes(b64) {
    var clean = String(b64 || "").replace(/[\r\n\s]+/g, "");
    if (!clean || clean.length % 4 !== 0 || !/^[A-Za-z0-9+/]*={0,2}$/.test(clean)) return null;
    var out = [];
    for (var i = 0; i < clean.length; i += 4) {
      var c0 = B64_CHARS.indexOf(clean[i]);
      var c1 = B64_CHARS.indexOf(clean[i + 1]);
      var c2 = clean[i + 2] === "=" ? -1 : B64_CHARS.indexOf(clean[i + 2]);
      var c3 = clean[i + 3] === "=" ? -1 : B64_CHARS.indexOf(clean[i + 3]);
      if (c0 < 0 || c1 < 0) return null;
      out.push((c0 << 2) | (c1 >> 4));
      if (c2 >= 0) out.push(((c1 & 15) << 4) | (c2 >> 2));
      if (c3 >= 0) out.push(((c2 & 3) << 6) | c3);
    }
    return new Uint8Array(out);
  }

  function utf8ToBase64(str) {
    return bytesToBase64(utf8ToBytes(str));
  }

  function randomBytes(len) {
    var out = new Uint8Array(len);
    if (typeof crypto !== "undefined" && typeof crypto.getRandomValues === "function") {
      crypto.getRandomValues(out);
      return out;
    }
    if (typeof require === "function") {
      var buf = require("crypto").randomBytes(len);
      out.set(buf);
      return out;
    }
    for (var i = 0; i < len; i++) out[i] = Math.floor(Math.random() * 256);
    return out;
  }

  /* Pure-JS SHA-256 (FIPS 180-4) */
  var SHA256_K = new Uint32Array([
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
  ]);

  function sha256Bytes(msg) {
    var bytes = msg instanceof Uint8Array ? msg : utf8ToBytes(msg);
    var len = bytes.length;
    var bitLenHi = Math.floor((len * 8) / 0x100000000);
    var bitLenLo = (len * 8) >>> 0;
    var totalLen = Math.ceil((len + 9) / 64) * 64;
    var padded = new Uint8Array(totalLen);
    padded.set(bytes);
    padded[len] = 0x80;
    var view = new DataView(padded.buffer);
    view.setUint32(totalLen - 8, bitLenHi, false);
    view.setUint32(totalLen - 4, bitLenLo, false);

    var h0 = 0x6a09e667, h1 = 0xbb67ae85, h2 = 0x3c6ef372, h3 = 0xa54ff53a;
    var h4 = 0x510e527f, h5 = 0x9b05688c, h6 = 0x1f83d9ab, h7 = 0x5be0cd19;
    var w = new Uint32Array(64);

    for (var offset = 0; offset < totalLen; offset += 64) {
      for (var i = 0; i < 16; i++) w[i] = view.getUint32(offset + i * 4, false);
      for (var i2 = 16; i2 < 64; i2++) {
        var x = w[i2 - 15];
        var s0 = ((x >>> 7) | (x << 25)) ^ ((x >>> 18) | (x << 14)) ^ (x >>> 3);
        var y = w[i2 - 2];
        var s1 = ((y >>> 17) | (y << 15)) ^ ((y >>> 19) | (y << 13)) ^ (y >>> 10);
        w[i2] = (w[i2 - 16] + s0 + w[i2 - 7] + s1) >>> 0;
      }
      var a = h0, b = h1, c = h2, d = h3, e = h4, f = h5, g = h6, h = h7;
      for (var j = 0; j < 64; j++) {
        var S1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
        var ch = (e & f) ^ ((~e) & g);
        var t1 = (h + S1 + ch + SHA256_K[j] + w[j]) >>> 0;
        var S0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
        var maj = (a & b) ^ (a & c) ^ (b & c);
        var t2 = (S0 + maj) >>> 0;
        h = g; g = f; f = e; e = (d + t1) >>> 0;
        d = c; c = b; b = a; a = (t1 + t2) >>> 0;
      }
      h0 = (h0 + a) >>> 0; h1 = (h1 + b) >>> 0; h2 = (h2 + c) >>> 0; h3 = (h3 + d) >>> 0;
      h4 = (h4 + e) >>> 0; h5 = (h5 + f) >>> 0; h6 = (h6 + g) >>> 0; h7 = (h7 + h) >>> 0;
    }

    var out = new Uint8Array(32);
    var dv = new DataView(out.buffer);
    dv.setUint32(0, h0, false); dv.setUint32(4, h1, false);
    dv.setUint32(8, h2, false); dv.setUint32(12, h3, false);
    dv.setUint32(16, h4, false); dv.setUint32(20, h5, false);
    dv.setUint32(24, h6, false); dv.setUint32(28, h7, false);
    return out;
  }

  function sha256Hex(msg) { return bytesToHex(sha256Bytes(msg)); }

  function hmacSha256Bytes(keyInput, msgInput) {
    var keyBytes = keyInput instanceof Uint8Array ? keyInput : utf8ToBytes(keyInput);
    var msgBytes = msgInput instanceof Uint8Array ? msgInput : utf8ToBytes(msgInput);
    if (keyBytes.length > 64) keyBytes = sha256Bytes(keyBytes);
    var ipad = new Uint8Array(64 + msgBytes.length);
    var opad = new Uint8Array(64 + 32);
    for (var i = 0; i < 64; i++) {
      var k = i < keyBytes.length ? keyBytes[i] : 0;
      ipad[i] = k ^ 0x36;
      opad[i] = k ^ 0x5c;
    }
    ipad.set(msgBytes, 64);
    opad.set(sha256Bytes(ipad), 64);
    return sha256Bytes(opad);
  }

  function hmacSha256Hex(keyInput, msgInput) {
    return bytesToHex(hmacSha256Bytes(keyInput, msgInput));
  }

  function pbkdf2Sha256Pure(passwordBytes, saltBytes, iterations, keyLen) {
    var blocks = Math.ceil(keyLen / 32);
    var out = new Uint8Array(blocks * 32);
    for (var b = 1; b <= blocks; b++) {
      var saltBlock = new Uint8Array(saltBytes.length + 4);
      saltBlock.set(saltBytes);
      saltBlock[saltBytes.length] = (b >>> 24) & 0xff;
      saltBlock[saltBytes.length + 1] = (b >>> 16) & 0xff;
      saltBlock[saltBytes.length + 2] = (b >>> 8) & 0xff;
      saltBlock[saltBytes.length + 3] = b & 0xff;
      var u = hmacSha256Bytes(passwordBytes, saltBlock);
      var t = new Uint8Array(u);
      for (var iter = 1; iter < iterations; iter++) {
        u = hmacSha256Bytes(passwordBytes, u);
        for (var j = 0; j < 32; j++) t[j] ^= u[j];
      }
      out.set(t, (b - 1) * 32);
    }
    return out.subarray(0, keyLen);
  }

  /* Canonical JSON matching PolicyManager.canonicalizeJson() */
  function quoteJsonString(s) {
    return JSON.stringify(String(s)).replace(/<\//g, "<\\/");
  }

  function canonicalizeJson(value) {
    if (value === null || value === undefined) return "null";
    if (Array.isArray(value)) return "[" + value.map(canonicalizeJson).join(",") + "]";
    var t = typeof value;
    if (t === "object") {
      var keys = Object.keys(value).filter(function (k) { return value[k] !== undefined; }).sort();
      return "{" + keys.map(function (k) {
        return quoteJsonString(k) + ":" + canonicalizeJson(value[k]);
      }).join(",") + "}";
    }
    if (t === "string") return quoteJsonString(value);
    return JSON.stringify(value);
  }

  function signPresetData(dataObj) {
    return hmacSha256Hex(PRESET_HMAC_KEY, canonicalizeJson(dataObj));
  }

  /* PIN Validation (matches PinManager.isTrivialPin + SetupPinActivity rules) */
  function isTrivialPin(pin) {
    if (!pin || pin.length === 0) return true;
    var allSame = true;
    for (var i = 1; i < pin.length; i++) {
      if (pin[i] !== pin[0]) { allSame = false; break; }
    }
    if (allSame) return true;

    var asc = true;
    for (var a = 0; a < pin.length - 1; a++) {
      if (pin.charCodeAt(a + 1) - pin.charCodeAt(a) !== 1) { asc = false; break; }
    }
    if (asc) return true;

    var desc = true;
    for (var d = 0; d < pin.length - 1; d++) {
      if (pin.charCodeAt(d) - pin.charCodeAt(d + 1) !== 1) { desc = false; break; }
    }
    if (desc) return true;

    if (pin.length >= 4 && pin.length % 2 === 0) {
      var pair = pin.slice(0, 2);
      var repeated = "";
      while (repeated.length < pin.length) repeated += pair;
      if (repeated === pin) return true;
    }

    var common = ["0000", "1234", "4321", "1111", "2580", "1212", "1357", "9876", "0123", "123456", "654321"];
    if (common.indexOf(pin) >= 0) return true;
    return false;
  }

  function validatePin(pin) {
    var s = String(pin || "").trim();
    if (!s) return { valid: false, reason: "empty" };
    if (!/^\d{4,12}$/.test(s)) return { valid: false, reason: "digits_4_to_12" };
    if (isTrivialPin(s)) return { valid: false, reason: "trivial" };
    return { valid: true, reason: "ok" };
  }

  function isValidPrehashedSha256(hashB64, saltB64) {
    var h = String(hashB64 || "").trim();
    var s = String(saltB64 || "").trim();
    if (!h || !s || h.indexOf(PBKDF2_PREFIX) === 0) return false;
    var sb = base64ToBytes(s);
    var hb = base64ToBytes(h);
    return Boolean(sb && sb.length >= 8 && hb && hb.length === 32);
  }

  function isValidPrehashedPbkdf2(storedHash, saltB64) {
    var h = String(storedHash || "").trim();
    var s = String(saltB64 || "").trim();
    if (h.indexOf(PBKDF2_PREFIX) !== 0 || !s) return false;
    var sb = base64ToBytes(s);
    if (!sb || sb.length < 8) return false;
    var parts = h.slice(PBKDF2_PREFIX.length).split(":");
    if (parts.length !== 3) return false;
    var expectedLen = parts[0] === "sha256" ? 32 : (parts[0] === "sha1" ? 20 : 0);
    if (!expectedLen) return false;
    var iters = Number(parts[1]);
    if (!Number.isInteger(iters) || iters < 10000 || iters > 2000000) return false;
    var hb = base64ToBytes(parts[2]);
    return Boolean(hb && hb.length === expectedLen);
  }

  function isValidAdminPinBundle(pinObj) {
    if (!pinObj || typeof pinObj !== "object") return false;
    var hasSha = isValidPrehashedSha256(pinObj.pinHash, pinObj.pinSalt);
    var hasPbkdf2 = isValidPrehashedPbkdf2(pinObj.pinLocalHash, pinObj.pinLocalSalt);
    return hasSha || hasPbkdf2;
  }

  /**
   * Produces LockSuite's exact dual-hash adminPin bundle (PinManager.kt):
   *   pinHash      = Base64(SHA-256(pinSalt || UTF-8(pin)))
   *   pinSalt      = Base64(16 random bytes)
   *   pinLocalHash = "pbkdf2:sha256:120000:" + Base64(PBKDF2-HMAC-SHA256(pin, pinLocalSalt, 120000, 32))
   *   pinLocalSalt = Base64(16 random bytes)
   */
  async function hashAdminPin(pin) {
    var check = validatePin(pin);
    if (!check.valid) throw new Error("Invalid PIN: " + check.reason);
    var pinStr = String(pin).trim();
    var pinBytes = utf8ToBytes(pinStr);

    var shaSalt = randomBytes(SALT_LEN);
    var combined = new Uint8Array(shaSalt.length + pinBytes.length);
    combined.set(shaSalt, 0);
    combined.set(pinBytes, shaSalt.length);
    var shaDigest = sha256Bytes(combined);

    var localSalt = randomBytes(SALT_LEN);
    var derived = null;
    if (typeof crypto !== "undefined" && crypto.subtle && typeof crypto.subtle.importKey === "function") {
      try {
        var key = await crypto.subtle.importKey("raw", pinBytes, "PBKDF2", false, ["deriveBits"]);
        var bits = await crypto.subtle.deriveBits(
          { name: "PBKDF2", salt: localSalt, iterations: PBKDF2_ITERATIONS, hash: "SHA-256" },
          key,
          PBKDF2_KEY_LEN * 8
        );
        derived = new Uint8Array(bits);
      } catch (_) {
        derived = null;
      }
    }
    if (!derived && typeof require === "function") {
      try {
        var buf = require("crypto").pbkdf2Sync(Buffer.from(pinBytes), Buffer.from(localSalt), PBKDF2_ITERATIONS, PBKDF2_KEY_LEN, "sha256");
        derived = new Uint8Array(buf);
      } catch (_) {
        derived = null;
      }
    }
    if (!derived) {
      derived = pbkdf2Sha256Pure(pinBytes, localSalt, PBKDF2_ITERATIONS, PBKDF2_KEY_LEN);
    }

    return {
      pinHash: bytesToBase64(shaDigest),
      pinSalt: bytesToBase64(shaSalt),
      pinLocalHash: PBKDF2_PREFIX + "sha256:" + PBKDF2_ITERATIONS + ":" + bytesToBase64(derived),
      pinLocalSalt: bytesToBase64(localSalt)
    };
  }

  function extractPackageFromInput(raw) {
    var s = String(raw || "").trim();
    if (!s) return "";
    var m = s.match(/[?&]id=([a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)+)/);
    if (m) return m[1];
    return PACKAGE_REGEX.test(s) ? s : "";
  }

  function cleanDomainInput(raw) {
    var s = String(raw || "").trim().toLowerCase();
    s = s.replace(/^https?:\/\//, "").split(/[/?#:]/)[0].replace(/^\.+|\.+$/g, "");
    if (!s || s.indexOf("*") >= 0 || !DOMAIN_REGEX.test(s)) return "";
    return s;
  }

  function createDefaultState(profileId) {
    var pid = Catalog.canonicalProfileId(profileId);
    var profile = Catalog.PROFILES_BY_ID[pid];
    var storeApps = {};
    var appAccess = {};
    Catalog.CATALOG.forEach(function (item) {
      storeApps[item.packageName] = Catalog.isAppInModeDefault(item, profile.storeMode);
      appAccess[item.packageName] = item.access || "full";
    });
    return {
      presetName: profile.es,
      masterProfileId: pid,
      storeMode: profile.storeMode,
      iabFinderMode: profile.iabMode || "standard",
      restrictions: Object.assign({}, profile.restrictions),
      switches: Object.assign({}, profile.switches),
      stealthModeEnabled: false,
      watermarkEnabled: Boolean(profile.switches.watermarkEnabled),
      watermarkStyle: "CIRCLE",
      watermarkPosition: "BOTTOM_END",
      watermarkSize: "medium",
      watermarkOpacity: 70,
      storeApps: storeApps,
      appAccess: appAccess,
      customApps: [],
      dnsRules: {},
      adminPin: null
    };
  }

  function buildPlayStoreExtrasFromState(state) {
    var mode = Catalog.canonicalStoreMode(state.storeMode);
    var extras = [];
    var seen = {};
    Catalog.CATALOG.forEach(function (item) {
      if (extras.length >= Catalog.MAX_EXTRAS) return;
      if (Catalog.isNeverOffered(item.packageName)) return;
      var inDefault = Catalog.isAppInModeDefault(item, mode);
      var enabled = Boolean(state.storeApps[item.packageName]);
      var access = state.appAccess[item.packageName] === "noweb" ? "noweb" : "full";
      var accessChanged = access !== (item.access || "full");
      if (enabled !== inDefault || (enabled && accessChanged)) {
        seen[item.packageName] = true;
        extras.push({
          packageName: item.packageName,
          label: String(item.label || item.packageName).slice(0, Catalog.MAX_LABEL_CHARS),
          access: access,
          status: enabled ? "enabled" : "blocked"
        });
      }
    });
    (state.customApps || []).forEach(function (app) {
      if (extras.length >= Catalog.MAX_EXTRAS) return;
      var pkg = String(app && app.packageName || "").trim();
      if (!PACKAGE_REGEX.test(pkg) || Catalog.isNeverOffered(pkg) || seen[pkg]) return;
      seen[pkg] = true;
      extras.push({
        packageName: pkg,
        label: String(app.label || pkg).trim().slice(0, Catalog.MAX_LABEL_CHARS) || pkg,
        access: app.access === "noweb" ? "noweb" : "full",
        status: "enabled"
      });
    });
    return extras;
  }

  function buildPresetFromState(state, createdAtMs) {
    var mode = Catalog.canonicalStoreMode(state.storeMode);
    var data = {
      masterProfileId: Catalog.canonicalProfileId(state.masterProfileId),
      restrictions: Object.assign({}, state.restrictions),
      playStoreMode: mode,
      iabFinderMode: state.iabFinderMode === "strict" ? "strict" : "standard",
      stealthModeEnabled: Boolean(state.stealthModeEnabled),
      watermarkEnabled: Boolean(state.watermarkEnabled),
      watermarkStyle: state.watermarkStyle || "CIRCLE",
      watermarkPosition: state.watermarkPosition || "BOTTOM_END",
      watermarkSize: (state.watermarkSize === "small" || state.watermarkSize === "large") ? state.watermarkSize : "medium",
      watermarkOpacity: Math.max(15, Math.min(100, Number(state.watermarkOpacity) || 70))
    };

    Object.keys(state.switches || {}).forEach(function (k) {
      if (k === "watermarkEnabled") return;
      data[k] = Boolean(state.switches[k]);
    });

    var extras = buildPlayStoreExtrasFromState(state);
    if (extras.length > 0) data.playStoreExtras = extras;

    var cleanDns = {};
    var hasDns = false;
    Object.keys(state.dnsRules || {}).sort().forEach(function (rawDomain) {
      var d = cleanDomainInput(rawDomain);
      var rule = String(state.dnsRules[rawDomain] || "").toUpperCase();
      if (d && VALID_DNS_RULES[rule]) {
        cleanDns[d] = rule;
        hasDns = true;
      }
    });
    if (hasDns) data.dnsRules = cleanDns;

    if (state.adminPin && isValidAdminPinBundle(state.adminPin)) {
      var pinOut = {};
      if (isValidPrehashedSha256(state.adminPin.pinHash, state.adminPin.pinSalt)) {
        pinOut.pinHash = state.adminPin.pinHash.trim();
        pinOut.pinSalt = state.adminPin.pinSalt.trim();
      }
      if (isValidPrehashedPbkdf2(state.adminPin.pinLocalHash, state.adminPin.pinLocalSalt)) {
        pinOut.pinLocalHash = state.adminPin.pinLocalHash.trim();
        pinOut.pinLocalSalt = state.adminPin.pinLocalSalt.trim();
      }
      data.adminPin = pinOut;
    }

    var presetName = String(state.presetName || "Preset LockSuite").trim().slice(0, 80) || "Preset LockSuite";
    return {
      presetName: presetName,
      createdAt: typeof createdAtMs === "number" ? createdAtMs : Date.now(),
      version: 1,
      data: data,
      signature: signPresetData(data)
    };
  }

  function verifyPresetObject(rootObj) {
    if (!rootObj || typeof rootObj !== "object" || !rootObj.data || typeof rootObj.data !== "object") {
      return { valid: false, reason: "missing_data" };
    }
    var sig = String(rootObj.signature || "").trim().toLowerCase();
    if (!/^[a-f0-9]{64}$/.test(sig)) return { valid: false, reason: "missing_signature" };
    var expected = signPresetData(rootObj.data);
    if (sig !== expected) return { valid: false, reason: "signature_mismatch" };
    var d = rootObj.data;
    return {
      valid: true,
      summary: {
        presetName: String(rootObj.presetName || "Preset LockSuite"),
        masterProfileId: String(d.masterProfileId || "trabajo"),
        storeMode: String(d.playStoreMode || "cerrada"),
        extrasCount: Array.isArray(d.playStoreExtras) ? d.playStoreExtras.length : 0,
        dnsCount: d.dnsRules && typeof d.dnsRules === "object" ? Object.keys(d.dnsRules).length : 0,
        hasPin: isValidAdminPinBundle(d.adminPin),
        stealthMode: Boolean(d.stealthModeEnabled)
      }
    };
  }

  function parsePresetIntoState(rootObj) {
    var check = verifyPresetObject(rootObj);
    if (!check.valid) return { ok: false, reason: check.reason };
    var d = rootObj.data;
    var state = createDefaultState(d.masterProfileId);
    state.presetName = String(rootObj.presetName || state.presetName).trim().slice(0, 80);
    if (d.playStoreMode) state.storeMode = Catalog.canonicalStoreMode(d.playStoreMode);
    if (d.iabFinderMode === "strict" || d.iabFinderMode === "standard") state.iabFinderMode = d.iabFinderMode;
    if (typeof d.stealthModeEnabled === "boolean") state.stealthModeEnabled = d.stealthModeEnabled;
    if (typeof d.watermarkEnabled === "boolean") state.watermarkEnabled = d.watermarkEnabled;
    if (d.watermarkStyle) state.watermarkStyle = d.watermarkStyle;
    if (d.watermarkPosition) state.watermarkPosition = d.watermarkPosition;
    if (d.watermarkSize === "small" || d.watermarkSize === "medium" || d.watermarkSize === "large") state.watermarkSize = d.watermarkSize;
    if (typeof d.watermarkOpacity === "number") state.watermarkOpacity = Math.max(15, Math.min(100, d.watermarkOpacity));
    if (d.restrictions && typeof d.restrictions === "object") {
      Object.keys(d.restrictions).forEach(function (k) {
        state.restrictions[k] = Boolean(d.restrictions[k]);
      });
    }
    Object.keys(state.switches).forEach(function (k) {
      if (typeof d[k] === "boolean") state.switches[k] = d[k];
    });
    Catalog.CATALOG.forEach(function (item) {
      state.storeApps[item.packageName] = Catalog.isAppInModeDefault(item, state.storeMode);
      state.appAccess[item.packageName] = item.access || "full";
    });
    state.customApps = [];
    if (Array.isArray(d.playStoreExtras)) {
      d.playStoreExtras.forEach(function (ex) {
        if (!ex || !ex.packageName) return;
        var pkg = String(ex.packageName).trim();
        if (Catalog.isNeverOffered(pkg)) return;
        var access = ex.access === "noweb" ? "noweb" : "full";
        var enabled = ex.status !== "blocked";
        if (Catalog.CATALOG_BY_PKG[pkg]) {
          state.storeApps[pkg] = enabled;
          state.appAccess[pkg] = access;
        } else if (enabled && PACKAGE_REGEX.test(pkg)) {
          state.customApps.push({ packageName: pkg, label: String(ex.label || pkg).slice(0, Catalog.MAX_LABEL_CHARS), access: access });
        }
      });
    }
    state.dnsRules = {};
    if (d.dnsRules && typeof d.dnsRules === "object") {
      Object.keys(d.dnsRules).forEach(function (dom) {
        var c = cleanDomainInput(dom);
        var r = String(d.dnsRules[dom] || "").toUpperCase();
        if (c && VALID_DNS_RULES[r]) state.dnsRules[c] = r;
      });
    }
    state.adminPin = isValidAdminPinBundle(d.adminPin) ? Object.assign({}, d.adminPin) : null;
    return { ok: true, state: state, summary: check.summary };
  }

  function saveHandoffPreset(presetObjOrJson, meta) {
    var jsonStr = typeof presetObjOrJson === "string" ? presetObjOrJson : JSON.stringify(presetObjOrJson, null, 2);
    var payload = JSON.stringify({ json: jsonStr, meta: meta || {}, savedAt: Date.now() });
    try { localStorage.setItem(HANDOFF_KEY, payload); return true; } catch (_) {}
    try { sessionStorage.setItem(HANDOFF_KEY, payload); return true; } catch (_) {}
    return false;
  }

  function loadHandoffPreset() {
    var raw = null;
    try { raw = localStorage.getItem(HANDOFF_KEY); } catch (_) {}
    if (!raw) { try { raw = sessionStorage.getItem(HANDOFF_KEY); } catch (_) {} }
    if (!raw) return null;
    try {
      var parsed = JSON.parse(raw);
      if (!parsed || typeof parsed.json !== "string") return null;
      var obj = JSON.parse(parsed.json);
      var check = verifyPresetObject(obj);
      if (!check.valid) return null;
      return { json: parsed.json, obj: obj, summary: check.summary, savedAt: parsed.savedAt || 0 };
    } catch (_) {
      return null;
    }
  }

  function clearHandoffPreset() {
    try { localStorage.removeItem(HANDOFF_KEY); } catch (_) {}
    try { sessionStorage.removeItem(HANDOFF_KEY); } catch (_) {}
  }

  return {
    PRESET_HMAC_KEY: PRESET_HMAC_KEY,
    PBKDF2_PREFIX: PBKDF2_PREFIX,
    PBKDF2_ITERATIONS: PBKDF2_ITERATIONS,
    HANDOFF_KEY: HANDOFF_KEY,
    utf8ToBytes: utf8ToBytes,
    utf8ToBase64: utf8ToBase64,
    bytesToHex: bytesToHex,
    bytesToBase64: bytesToBase64,
    base64ToBytes: base64ToBytes,
    sha256Bytes: sha256Bytes,
    sha256Hex: sha256Hex,
    hmacSha256Hex: hmacSha256Hex,
    pbkdf2Sha256Pure: pbkdf2Sha256Pure,
    canonicalizeJson: canonicalizeJson,
    signPresetData: signPresetData,
    isTrivialPin: isTrivialPin,
    validatePin: validatePin,
    isValidPrehashedSha256: isValidPrehashedSha256,
    isValidPrehashedPbkdf2: isValidPrehashedPbkdf2,
    isValidAdminPinBundle: isValidAdminPinBundle,
    hashAdminPin: hashAdminPin,
    extractPackageFromInput: extractPackageFromInput,
    cleanDomainInput: cleanDomainInput,
    createDefaultState: createDefaultState,
    buildPresetFromState: buildPresetFromState,
    verifyPresetObject: verifyPresetObject,
    parsePresetIntoState: parsePresetIntoState,
    saveHandoffPreset: saveHandoffPreset,
    loadHandoffPreset: loadHandoffPreset,
    clearHandoffPreset: clearHandoffPreset
  };
});
