const SHA256_RE = /^[a-f0-9]{64}$/;
const DRIVE_ID_RE = /^[A-Za-z0-9_-]{10,128}$/;
const RANGE_RE = /^bytes=\d*-\d*$/;

let cachedToken = "";
let tokenExpiresAt = 0;
let cachedManifest = null;
let manifestExpiresAt = 0;

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
    },
  });
}

function sanitizeFilename(name) {
  const clean = String(name || "download.bin")
    .split("/").pop()
    .split("\\").pop()
    .replace(/[^A-Za-z0-9._ -]/g, "_")
    .replace(/^[. ]+|[. ]+$/g, "")
    .slice(0, 180);
  return clean || "download.bin";
}

async function getManifest(env) {
  const now = Date.now();
  if (cachedManifest && now < manifestExpiresAt) return cachedManifest;
  const url = env.MANIFEST_URL || "https://raw.githubusercontent.com/QinFrance/KosherHub/main/frontend/src/jsMain/resources/dl-manifest.json";
  const ttlMs = Math.max(30, Number(env.MANIFEST_TTL_SECONDS || 120)) * 1000;
  const resp = await fetch(url, {
    headers: { "User-Agent": "JHub-DL-Proxy/1.0" },
    cf: { cacheTtl: Math.floor(ttlMs / 1000), cacheEverything: true },
  });
  if (!resp.ok) {
    if (cachedManifest) return cachedManifest;
    throw new Error(`Manifest fetch returned HTTP ${resp.status}`);
  }
  const data = await resp.json();
  cachedManifest = data && typeof data.entries === "object" ? data : { entries: {} };
  manifestExpiresAt = now + ttlMs;
  return cachedManifest;
}

async function getAccessToken(env) {
  const now = Date.now();
  if (cachedToken && now < tokenExpiresAt - 60_000) return cachedToken;
  const body = new URLSearchParams({
    client_id: env.GDRIVE_CLIENT_ID || "",
    client_secret: env.GDRIVE_CLIENT_SECRET || "",
    refresh_token: env.GDRIVE_REFRESH_TOKEN || "",
    grant_type: "refresh_token",
  });
  const resp = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: body.toString(),
  });
  if (!resp.ok) throw new Error(`OAuth refresh returned HTTP ${resp.status}`);
  const data = await resp.json();
  if (!data.access_token) throw new Error("OAuth response missing access_token");
  cachedToken = data.access_token;
  tokenExpiresAt = now + Number(data.expires_in || 3500) * 1000;
  return cachedToken;
}

export default {
  async fetch(request, env) {
    if (request.method !== "GET" && request.method !== "HEAD") {
      return json({ error: "Method not allowed" }, 405);
    }

    const url = new URL(request.url);
    const path = url.pathname.replace(/\/+$/, "");

    if (path === "/dl" || path === "/dl/health") {
      const configured = Boolean(env.GDRIVE_CLIENT_ID && env.GDRIVE_CLIENT_SECRET && env.GDRIVE_REFRESH_TOKEN);
      let entryCount = 0;
      try {
        const manifest = await getManifest(env);
        entryCount = Object.keys(manifest.entries || {}).length;
      } catch (_) {}
      return json({ status: "ok", service: "jhub-dl-proxy", configured, entries: entryCount });
    }

    if (!path.startsWith("/dl/")) {
      return json({ error: "Not found" }, 404);
    }

    const key = path.slice("/dl/".length).toLowerCase();
    if (!SHA256_RE.test(key)) {
      return json({ error: "Invalid SHA-256 download key" }, 400);
    }

    let manifest;
    try {
      manifest = await getManifest(env);
    } catch (err) {
      return json({ error: "Download manifest unavailable" }, 502);
    }

    const entry = manifest.entries && manifest.entries[key];
    if (!entry || !DRIVE_ID_RE.test(entry.driveFileId || "")) {
      return json({ error: "File not found in verified manifest" }, 404);
    }

    if (!env.GDRIVE_CLIENT_ID || !env.GDRIVE_CLIENT_SECRET || !env.GDRIVE_REFRESH_TOKEN) {
      return json({ error: "Google Drive storage secrets not configured yet" }, 503);
    }

    let token;
    try {
      token = await getAccessToken(env);
    } catch (err) {
      return json({ error: "Upstream storage auth failed" }, 502);
    }

    const upstreamHeaders = { Authorization: `Bearer ${token}` };
    const range = request.headers.get("Range");
    if (range && RANGE_RE.test(range.trim())) {
      upstreamHeaders["Range"] = range.trim();
    }

    const driveUrl = `https://www.googleapis.com/drive/v3/files/${entry.driveFileId}?alt=media`;
    const upstream = await fetch(driveUrl, {
      method: request.method,
      headers: upstreamHeaders,
    });

    if (upstream.status !== 200 && upstream.status !== 206) {
      return json({ error: `Upstream storage returned HTTP ${upstream.status}` }, 502);
    }

    const headers = new Headers();
    headers.set("Content-Type", entry.contentType || "application/octet-stream");
    headers.set("Content-Disposition", `attachment; filename="${sanitizeFilename(entry.fileName)}"`);
    headers.set("Accept-Ranges", "bytes");
    headers.set("Cache-Control", "public, max-age=31536000, immutable");
    headers.set("X-Content-Type-Options", "nosniff");
    const cl = upstream.headers.get("Content-Length");
    if (cl) headers.set("Content-Length", cl);
    const cr = upstream.headers.get("Content-Range");
    if (cr) headers.set("Content-Range", cr);

    return new Response(request.method === "HEAD" ? null : upstream.body, {
      status: upstream.status,
      headers,
    });
  },
};
