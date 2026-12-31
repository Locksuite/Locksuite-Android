/**
 * Cloudflare Worker: locksuite-panel (https://panel.locksuite.download)
 *
 * Réplica completa del panel de administración, fichas de dispositivos (`celular.html`),
 * tienda (`tienda.html`), editor de dominios (`dominios.html`) e instalador web abierto
 * (`/installer/`) almacenados en R2 (`env.PANEL_BUCKET` -> bucket `locksuite-panel`),
 * con proxy transparente hacia las Cloud Functions de Firebase en `/api/*` y `/__/auth/*`.
 */

const API_UPSTREAMS = {
  "/api/sendCommand": "https://sendcommandv8-5i52mt6h3q-uc.a.run.app",
  "/api/checkPlayApps": "https://checkplayapps-5i52mt6h3q-uc.a.run.app",
  "/api/classicStoreApk": "https://classicstoreapk-5i52mt6h3q-uc.a.run.app",
  "/api/auroraStore": "https://aurorastore-5i52mt6h3q-uc.a.run.app",
  "/api/colectivosApi": "https://colectivosapi-5i52mt6h3q-uc.a.run.app",
  "/api/usageMetrics": "https://usagemetrics-5i52mt6h3q-uc.a.run.app",
};

const FIREBASE_AUTH_ORIGIN = "https://locksuite-nueva.firebaseapp.com";
const SAFE_KEY_RE = /^[A-Za-z0-9._/-]+$/;

const STATIC_SECURITY_HEADERS = {
  "X-Frame-Options": "DENY",
  "X-Content-Type-Options": "nosniff",
  "Referrer-Policy": "no-referrer",
  "Permissions-Policy": "geolocation=(), microphone=(), camera=()",
  "Strict-Transport-Security": "max-age=31536000; includeSubDomains",
  "Content-Security-Policy": "frame-ancestors 'none'; object-src 'none'; base-uri 'self'",
};

const CONTENT_TYPES = {
  ".html": "text/html; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".jpeg": "image/jpeg",
  ".mp4": "video/mp4",
  ".apk": "application/vnd.android.package-archive",
  ".apks": "application/vnd.android.package-archive",
  ".bat": "application/octet-stream",
  ".txt": "text/plain; charset=utf-8",
  ".md": "text/markdown; charset=utf-8",
};

function guessContentType(key, metaType) {
  if (metaType) return metaType;
  const lower = key.toLowerCase();
  const dot = lower.lastIndexOf(".");
  if (dot >= 0 && CONTENT_TYPES[lower.slice(dot)]) {
    return CONTENT_TYPES[lower.slice(dot)];
  }
  return "application/octet-stream";
}

function defaultCacheControl(key) {
  const lower = key.toLowerCase();
  if (lower === "version.json" || lower === "version-beta.json" || lower.endsWith(".apk") || lower.endsWith(".apks")) {
    return "no-cache, no-store, must-revalidate";
  }
  if (
    lower.endsWith(".html") ||
    lower === "firebase-config.js" ||
    lower === "version.txt" ||
    lower === "instalar_locksuite.bat" ||
    (lower.startsWith("installer/") && (lower.endsWith(".html") || lower.endsWith(".js") || lower.endsWith(".css") || lower.endsWith(".json"))) ||
    (lower.startsWith("presets/") && (lower.endsWith(".html") || lower.endsWith(".js") || lower.endsWith(".css") || lower.endsWith(".json")))
  ) {
    return "no-cache, must-revalidate";
  }
  return "public, max-age=300";
}

function matchesIfRange(ifRange, etag) {
  if (!ifRange || !etag) return true;
  const norm = (s) => s.trim().replace(/^W\//i, "");
  return norm(ifRange) === norm(etag);
}

function matchesIfNoneMatch(ifNoneMatch, etag) {
  if (!ifNoneMatch || !etag) return false;
  if (ifNoneMatch.trim() === "*") return true;
  const norm = (s) => s.trim().replace(/^W\//i, "");
  const target = norm(etag);
  return ifNoneMatch.split(",").some((part) => norm(part) === target);
}

async function proxyRequest(targetUrl, request, originalHost) {
  const headers = new Headers(request.headers);
  headers.delete("host");
  if (originalHost) headers.set("X-Forwarded-Host", originalHost);

  const init = {
    method: request.method,
    headers,
    redirect: "manual",
  };
  if (request.method !== "GET" && request.method !== "HEAD") {
    init.body = request.body;
  }
  const upstream = await fetch(targetUrl, init);
  return new Response(request.method === "HEAD" ? null : upstream.body, {
    status: upstream.status,
    headers: new Headers(upstream.headers),
  });
}

function buildStaticHeaders(key, obj) {
  const headers = new Headers();
  if (typeof obj.writeHttpMetadata === "function") {
    obj.writeHttpMetadata(headers);
  }
  headers.set("Content-Type", guessContentType(key, headers.get("Content-Type")));
  if (obj.httpEtag) headers.set("ETag", obj.httpEtag);
  headers.set("Accept-Ranges", "bytes");
  headers.set("Cache-Control", headers.get("Cache-Control") || defaultCacheControl(key));
  for (const [name, value] of Object.entries(STATIC_SECURITY_HEADERS)) {
    headers.set(name, value);
  }
  headers.set("X-LockSuite-Origin", "r2-panel");
  return headers;
}

async function serveStaticFromR2(env, key, request) {
  if (!env || !env.PANEL_BUCKET) {
    return new Response("PANEL_BUCKET binding missing", { status: 500 });
  }

  if (request.method === "HEAD") {
    const head = await env.PANEL_BUCKET.head(key);
    if (!head) return new Response("Not Found", { status: 404 });
    const headers = buildStaticHeaders(key, head);
    headers.set("Content-Length", String(head.size));
    return new Response(null, { status: 200, headers });
  }

  const ifNoneMatch = request.headers.get("if-none-match");
  const rangeHeader = request.headers.get("range");
  const ifRangeHeader = request.headers.get("if-range");

  if (ifNoneMatch) {
    const head = await env.PANEL_BUCKET.head(key);
    if (!head) return new Response("Not Found", { status: 404 });
    if (matchesIfNoneMatch(ifNoneMatch, head.httpEtag)) {
      return new Response(null, { status: 304, headers: buildStaticHeaders(key, head) });
    }
  }

  let useRange = Boolean(rangeHeader);
  if (useRange && ifRangeHeader) {
    const head = await env.PANEL_BUCKET.head(key);
    if (!head) return new Response("Not Found", { status: 404 });
    useRange = matchesIfRange(ifRangeHeader, head.httpEtag);
  }

  const obj = await env.PANEL_BUCKET.get(
    key,
    useRange ? { range: request.headers } : undefined
  );
  if (!obj) return new Response("Not Found", { status: 404 });

  const headers = buildStaticHeaders(key, obj);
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

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const apiTarget = API_UPSTREAMS[url.pathname];
    if (apiTarget) {
      return proxyRequest(apiTarget + url.search, request, url.host);
    }
    if (url.pathname.startsWith("/__/auth/") || url.pathname.startsWith("/__/firebase/")) {
      return proxyRequest(FIREBASE_AUTH_ORIGIN + url.pathname + url.search, request, url.host);
    }

    if (request.method !== "GET" && request.method !== "HEAD") {
      return new Response("Method Not Allowed", {
        status: 405,
        headers: { Allow: "GET, HEAD" },
      });
    }

    let pathname;
    try {
      pathname = decodeURIComponent(url.pathname);
    } catch (_) {
      return new Response("Bad Request", { status: 400 });
    }

    if (pathname === "/installer") {
      return Response.redirect(`${url.origin}/installer/${url.search}`, 301);
    }
    if (pathname === "/presets") {
      return Response.redirect(`${url.origin}/presets/${url.search}`, 301);
    }

    let key;
    if (pathname === "/") {
      key = "index.html";
    } else if (pathname === "/installer/") {
      key = "installer/index.html";
    } else if (pathname === "/presets/") {
      key = "presets/index.html";
    } else {
      key = pathname.replace(/^\/+/, "");
    }

    if (!key || key.includes("..") || !SAFE_KEY_RE.test(key)) {
      return new Response("Bad Request", { status: 400 });
    }
    if (key.split("/").some((seg) => seg.startsWith("."))) {
      return new Response("Not Found", { status: 404 });
    }

    return serveStaticFromR2(env, key, request);
  },
};
