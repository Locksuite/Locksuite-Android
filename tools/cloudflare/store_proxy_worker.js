/**
 * Cloudflare Worker: locksuite-store-proxy (https://store.locksuite.download)
 *
 * Sirve apks/apks de Aurora y de la Tienda Clásica sin depender de un único origen:
 *  1) Busca primero en Cloudflare R2 (`env.STORE_BUCKET`, bucket `locksuite-store`) con
 *     soporte completo de `Range` / `If-Range` / `ETag` para reanudación en celulares.
 *  2) Si el archivo todavía no fue espejado en R2, hace proxy streaming transparente
 *     hacia Google Cloud Storage (`locksuite-nueva-store-apks`) para `/aurora/...` o hacia
 *     `ota.locksuite.download` / GitHub Releases para `/classic/...`.
 */

const GCS_ORIGIN = "https://storage.googleapis.com/locksuite-nueva-store-apks/";
const OTA_CLASSIC_ORIGIN = "https://ota.locksuite.download/classic/";
const GITHUB_CLASSIC_ORIGIN =
  "https://github.com/Locksuite/Locksuite-Android/releases/download/store-apks-v1/";

const SAFE_KEY_RE = /^[A-Za-z0-9._/-]+$/;
const FORWARD_REQ_HEADERS = ["range", "if-range", "if-none-match", "if-modified-since"];
const FORWARD_RESP_HEADERS = [
  "content-type",
  "content-length",
  "content-range",
  "accept-ranges",
  "etag",
  "last-modified",
  "cache-control",
];

function guessContentType(key, metaType) {
  if (metaType) return metaType;
  const lower = key.toLowerCase();
  if (lower.endsWith(".apk") || lower.endsWith(".apks")) {
    return "application/vnd.android.package-archive";
  }
  return "application/octet-stream";
}

function buildR2Headers(key, obj) {
  const headers = new Headers();
  if (typeof obj.writeHttpMetadata === "function") {
    obj.writeHttpMetadata(headers);
  }
  headers.set("Content-Type", guessContentType(key, headers.get("Content-Type")));
  if (obj.httpEtag) headers.set("ETag", obj.httpEtag);
  headers.set("Accept-Ranges", "bytes");
  if (!headers.has("Cache-Control")) {
    headers.set("Cache-Control", "public, max-age=3600");
  }
  headers.set("X-LockSuite-Origin", "r2-store");
  return headers;
}

function matchesIfRange(ifRange, etag) {
  if (!ifRange || !etag) return true;
  const norm = (s) => s.trim().replace(/^W\//i, "");
  return norm(ifRange) === norm(etag);
}

async function tryServeFromR2(env, key, request) {
  if (!env || !env.STORE_BUCKET) return null;

  if (request.method === "HEAD") {
    const head = await env.STORE_BUCKET.head(key);
    if (!head) return null;
    const headers = buildR2Headers(key, head);
    headers.set("Content-Length", String(head.size));
    return new Response(null, { status: 200, headers });
  }

  const rangeHeader = request.headers.get("range");
  const ifRangeHeader = request.headers.get("if-range");
  let useRange = Boolean(rangeHeader);
  if (useRange && ifRangeHeader) {
    const head = await env.STORE_BUCKET.head(key);
    if (!head) return null;
    useRange = matchesIfRange(ifRangeHeader, head.httpEtag);
  }

  const obj = await env.STORE_BUCKET.get(
    key,
    useRange ? { range: request.headers } : undefined
  );
  if (!obj) return null;

  const headers = buildR2Headers(key, obj);
  if (
    useRange &&
    obj.range &&
    typeof obj.range.offset === "number" &&
    typeof obj.range.length === "number"
  ) {
    const start = obj.range.offset;
    const end = start + obj.range.length - 1;
    headers.set("Content-Range", `bytes ${start}-${end}/${obj.size}`);
    headers.set("Content-Length", String(obj.range.length));
    return new Response(obj.body, { status: 206, headers });
  }

  headers.set("Content-Length", String(obj.size));
  return new Response(obj.body, { status: 200, headers });
}

function upstreamCandidatesForKey(key) {
  if (key.startsWith("aurora/")) {
    return [GCS_ORIGIN + key];
  }
  if (key.startsWith("classic/")) {
    const fileName = key.slice("classic/".length);
    return [OTA_CLASSIC_ORIGIN + fileName, GITHUB_CLASSIC_ORIGIN + fileName];
  }
  return [];
}

async function tryProxyUpstream(key, request) {
  const candidates = upstreamCandidatesForKey(key);
  if (candidates.length === 0) return null;

  const fwdHeaders = new Headers();
  for (const name of FORWARD_REQ_HEADERS) {
    const val = request.headers.get(name);
    if (val) fwdHeaders.set(name, val);
  }
  fwdHeaders.set("User-Agent", "LockSuite-Store-Proxy/1.0");

  for (const url of candidates) {
    try {
      const upstream = await fetch(url, {
        method: request.method,
        headers: fwdHeaders,
        redirect: "follow",
      });
      if (!upstream.ok && upstream.status !== 206 && upstream.status !== 304) {
        try {
          await upstream.body?.cancel();
        } catch (_) {}
        continue;
      }

      const headers = new Headers();
      for (const name of FORWARD_RESP_HEADERS) {
        const val = upstream.headers.get(name);
        if (val) headers.set(name, val);
      }
      headers.set("Content-Type", guessContentType(key, headers.get("Content-Type")));
      if (!headers.has("Accept-Ranges")) {
        headers.set("Accept-Ranges", "bytes");
      }
      headers.set("X-LockSuite-Origin", new URL(url).host);

      return new Response(request.method === "HEAD" ? null : upstream.body, {
        status: upstream.status,
        headers,
      });
    } catch (_) {
      // Prueba el siguiente espejo si este origen falló temporalmente.
    }
  }
  return null;
}

export default {
  async fetch(request, env) {
    if (request.method !== "GET" && request.method !== "HEAD") {
      return new Response("Method Not Allowed", {
        status: 405,
        headers: { Allow: "GET, HEAD" },
      });
    }

    const url = new URL(request.url);
    let pathname;
    try {
      pathname = decodeURIComponent(url.pathname);
    } catch (_) {
      return new Response("Bad Request", { status: 400 });
    }

    const key = pathname.replace(/^\/+/, "");
    if (key === "" || key === "health") {
      return Response.json(
        { ok: true, service: "locksuite-store-proxy", r2Bound: Boolean(env?.STORE_BUCKET) },
        { status: 200, headers: { "Cache-Control": "no-store" } }
      );
    }

    if (
      key.includes("..") ||
      !SAFE_KEY_RE.test(key) ||
      (!key.startsWith("aurora/") && !key.startsWith("classic/"))
    ) {
      return new Response("Not Found", { status: 404 });
    }

    const fromR2 = await tryServeFromR2(env, key, request);
    if (fromR2) return fromR2;

    const fromUpstream = await tryProxyUpstream(key, request);
    if (fromUpstream) return fromUpstream;

    return new Response("Not Found", { status: 404 });
  },
};
