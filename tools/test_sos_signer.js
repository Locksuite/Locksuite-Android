"use strict";
/**
 * Prueba de punta a punta del firmador SOS (admin-backend/support/sos-signer.html), con el código REAL
 * de la página: arma un desafío igual que el celular (SosRelease.kt), lo pega en todas las formas en que
 * puede llegar y verifica la firma con la clave pública, como hace el celular.
 *
 * Por qué existe (30/12/2026, B.173): el celular muestra el código para dictar en grupos separados por
 * guiones y el firmador lo tomaba por otro formato. O sea: dictado por teléfono, el rescate no andaba nunca.
 *
 * Uso: node tools/test_sos_signer.js
 */
const fs = require("fs");
const vm = require("vm");
const path = require("path");
const crypto = require("crypto");

const html = fs.readFileSync(path.join(__dirname, "..", "admin-backend", "support", "sos-signer.html"), "utf8");
const elements = {};
const el = (id) => elements[id] || (elements[id] = {
  id, value: "", textContent: "", className: "", style: {},
  getContext: () => ({ fillRect() {}, set fillStyle(_) {} }),
});
const sandbox = {
  document: {
    getElementById: el,
    documentElement: { setAttribute() {}, getAttribute: () => "es" },
    createElement: () => ({ style: {}, select() {} }),
    body: { appendChild() {}, removeChild() {} },
  },
  navigator: { language: "es" },
  localStorage: { getItem: () => null, setItem() {} },
  crypto: crypto.webcrypto,
  TextEncoder, btoa, atob, console, setTimeout,
  // Los mismos tipos en los dos lados: la librería de firma los compara con instanceof.
  Uint8Array, Uint32Array, Float64Array, DataView,
};
sandbox.window = sandbox;
sandbox.self = sandbox;
vm.createContext(sandbox);
for (const m of html.matchAll(/<script>([\s\S]*?)<\/script>/g)) vm.runInContext(m[1], sandbox);

/** Igual que SosRelease.crockford32 en el celular. */
function crockford32(data) {
  const alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
  let buffer = 0, bits = 0, out = "";
  for (const b of data) {
    buffer = (buffer << 8) | b;
    bits += 8;
    while (bits >= 5) { bits -= 5; out += alphabet[(buffer >>> bits) & 31]; }
    buffer &= (1 << bits) - 1;
  }
  return bits > 0 ? out + alphabet[(buffer << (5 - bits)) & 31] : out;
}

/** Igual que SosRelease.buildChallengeBytes: versión | equipo(8) | azar(16) | segundos(4) | minutos(2). */
function challenge() {
  const c = Buffer.alloc(31);
  c[0] = 1;
  crypto.randomBytes(24).copy(c, 1);
  c.writeUInt32BE(Math.floor(Date.now() / 1000), 25);
  c.writeUInt16BE(1440, 29);
  return c;
}

const seed = crypto.randomBytes(32);
const { publicKey } = vm.runInContext("nacl", sandbox).sign.keyPair.fromSeed(new Uint8Array(seed));
const spki = Buffer.concat([Buffer.from("302a300506032b6570032100", "hex"), Buffer.from(publicKey)]);
const phoneKey = crypto.createPublicKey({ key: spki, format: "der", type: "spki" });

function signWith(text) {
  el("priv").value = seed.toString("base64");
  el("challenge").value = text;
  el("resptext").textContent = "";
  el("respwrap").style.display = "none";
  vm.runInContext("sign()", sandbox);
  return { response: el("resptext").textContent, status: el("parsed").textContent, className: el("parsed").className };
}

function phoneAccepts(response, c) {
  if (!response.startsWith("LSOS1R:")) return false;
  const bytes = Buffer.from(response.slice(7), "base64url");
  return bytes.length === 65 && bytes[0] === 1 &&
    crypto.verify(null, Buffer.concat([Buffer.from("LOCKSUITE-SOS-v1"), c]), phoneKey, bytes.subarray(1));
}

let failures = 0;
function check(name, ok, detail) {
  console.log((ok ? "OK    " : "FALLA ") + name + (ok || !detail ? "" : " -> " + detail));
  if (!ok) failures++;
}

const c = challenge();
const url = c.toString("base64url");
const groups = crockford32(c).match(/.{1,5}/g);
const forms = {
  "texto LSOS1C del celular": "LSOS1C:" + url,
  "texto LSOS1C sin el prefijo": url,
  "código dictado, con guiones como lo muestra el celular": groups.join("-"),
  "código dictado, con espacios": groups.join(" "),
  "código dictado, todo junto": groups.join(""),
  "código dictado, en minúsculas": groups.join("-").toLowerCase(),
  "código dictado, con O por 0 y con I o L por 1": groups.join("-").replace(/0/g, "O").replace(/1/, "I").replace(/1/g, "l"),
};
for (const [name, text] of Object.entries(forms)) {
  const r = signWith(text);
  check(name, phoneAccepts(r.response, c), r.status);
}

const short = signWith(groups.join("-").slice(0, -1));
check("si falta una letra lo dice con el número", short.response === "" && /50/.test(short.status) && /49/.test(short.status), short.status);
const again = signWith(forms["texto LSOS1C del celular"]);
check("después de un error, el renglón deja de estar en rojo", again.className !== "bad", again.className);

console.log(failures ? failures + " FALLAS" : "TODO VERDE");
process.exit(failures ? 1 : 0);
