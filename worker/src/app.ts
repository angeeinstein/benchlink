// Default handler: OAuth consent + GitHub login for MCP clients, the dashboard, and the device
// WebSocket endpoint. Everything under /mcp is handled by the OAuth provider's apiHandler.

import { pairPage } from "./connect";
import { type Context, Hono } from "hono";
import {
  LOGIN_STATE_COOKIE,
  SESSION_COOKIE,
  type Session,
  authMode,
  cookie,
  createSession,
  getCookie,
  githubAuthorizeUrl,
  githubUser,
  isAllowed,
  readSession,
  sign,
  verify,
} from "./auth";
import { appUpdateFile } from "./appupdate";
import * as benches from "./benches";
import { consentPage, loginPage, messagePage } from "./dashboard";
import { safeNext } from "./nextpath";
import { telemetryCsvHeader } from "./csv";
import * as db from "./db";
import { emergencyStop, hub, listDeviceSummaries, listPanelDevices } from "./devices";
import type { Env } from "./env";
import { HISTORY_MAX_ENTRIES } from "./hub";
import { bearerKey, deviceIdFromName, freeDeviceId, INSTRUMENT_PATH, MAX_INSTRUMENTS, PAIR_CODE_RE, PAIR_CODE_TRIES, PAIR_MAX_OPEN, PAIR_PATH, PAIR_TTL_S, pairingState, pairLink, parseInstrumentRequest, parsePairRequest } from "./pairing";
import { CLOSE, DEVICE_ID_RE, type Access } from "./protocol";

const app = new Hono<{ Bindings: Env }>();

const CONSENT_REMEMBER_S = 30 * 24 * 3600;

function redirect(location: string, headers?: Headers): Response {
  const h = new Headers(headers);
  h.set("Location", location);
  return new Response(null, { status: 302, headers: h });
}

function html(body: string, status = 200, headers?: Headers): Response {
  const h = new Headers(headers);
  h.set("Content-Type", "text/html; charset=utf-8");
  h.set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: 'self'; media-src data: 'self'; connect-src 'self'; frame-ancestors 'none'");
  // No form-action: browsers apply it to the whole redirect chain after the consent form
  // (benchlink -> GitHub -> benchlink -> the MCP client, e.g. claude.ai), which would break login.
  h.set("X-Frame-Options", "DENY");
  // Not "no-referrer": with it, browsers send "Origin: null" on form posts, which the
  // same-origin check below refuses. "same-origin" still sends nothing to other sites.
  h.set("Referrer-Policy", "same-origin");
  return new Response(body, { status, headers: h });
}

// -- OAuth for MCP clients ----------------------------------------------------------------------

app.get("/authorize", async (c) => {
  const provider = c.env.OAUTH_PROVIDER;
  let authReq;
  try {
    authReq = await provider.parseAuthRequest(c.req.raw);
  } catch (e) {
    return html(messagePage("benchlink", `Invalid authorization request: ${(e as Error).message}`), 400);
  }
  const remembered = await provider.isConsentRemembered(c.req.raw, authReq, { secret: c.env.COOKIE_ENCRYPTION_KEY });
  if (remembered) {
    const up = await provider.beginUpstream(authReq);
    return redirect(githubAuthorizeUrl(c.env, new URL("/callback", c.req.url).href, up.state), up.headers);
  }
  const desc = await provider.describeConsent(authReq);
  const tx = await provider.beginConsent(authReq);
  return html(consentPage({ clientName: desc.clientName || desc.clientId, redirectHost: desc.redirectHost, handle: tx.handle }), 200, tx.headers);
});

app.post("/authorize", async (c) => {
  const provider = c.env.OAUTH_PROVIDER;
  const form = await c.req.raw.formData();
  const handle = String(form.get("handle") ?? "");
  try {
    if (form.get("decision") !== "approve") {
      const denied = await provider.denyConsent(c.req.raw, handle);
      return new Response(null, { status: 302, headers: denied.headers });
    }
    const approved = await provider.approveConsent(c.req.raw, handle, {
      remember: { secret: c.env.COOKIE_ENCRYPTION_KEY, maxAgeSeconds: CONSENT_REMEMBER_S },
    });
    const up = await provider.beginUpstream(approved.request, { headers: approved.headers });
    return redirect(githubAuthorizeUrl(c.env, new URL("/callback", c.req.url).href, up.state), up.headers);
  } catch (e) {
    return html(messagePage("benchlink", `Authorization failed: ${(e as Error).message}`), 400);
  }
});

app.get("/callback", async (c) => {
  const provider = c.env.OAUTH_PROVIDER;
  let resumed;
  try {
    resumed = await provider.finishUpstream(c.req.raw);
  } catch (e) {
    return html(messagePage("benchlink", `Login failed: ${(e as Error).message}`), 400);
  }
  const code = c.req.query("code");
  if (!code) return html(messagePage("benchlink", "GitHub did not return a code (login cancelled?)"), 400, resumed.headers);
  let user;
  try {
    user = await githubUser(c.env, code, new URL("/callback", c.req.url).href);
  } catch (e) {
    return html(messagePage("benchlink", (e as Error).message), 502, resumed.headers);
  }
  if (!isAllowed(c.env, user.login)) {
    console.log(`MCP login refused for GitHub user ${user.login}`);
    return html(messagePage("benchlink", `GitHub user ${user.login} is not allowed to use this benchlink.`), 403, resumed.headers);
  }
  // the AI agent's name (its OAuth client), so a device can say who used it (PROTOCOL.md 3.4)
  let client: string | null = null;
  try {
    client = (await provider.describeConsent(resumed.request)).clientName || null;
  } catch {
    client = null;
  }
  const { redirectTo } = await provider.completeAuthorization({
    request: resumed.request,
    userId: user.login,
    metadata: { label: user.login },
    scope: resumed.request.scope,
    props: { login: user.login, name: user.name, ...(client ? { client: client.slice(0, 100) } : {}) },
  });
  return redirect(redirectTo, resumed.headers);
});

// -- dashboard login ----------------------------------------------------------------------------

app.get("/login", async (c) => {
  const state = crypto.randomUUID();
  // the app page that was asked for, so the login leads back to it (nextpath.ts: app pages only)
  const next = safeNext(c.req.query("next"));
  const signed = await sign(c.env.COOKIE_ENCRYPTION_KEY, { state, exp: Date.now() + 600_000, ...(next ? { next } : {}) });
  const h = new Headers({ "Set-Cookie": cookie(LOGIN_STATE_COOKIE, signed, 600) });
  return redirect(githubAuthorizeUrl(c.env, new URL("/callback/dashboard", c.req.url).href, state), h);
});

app.get("/callback/dashboard", async (c) => {
  const saved = await verify<{ state: string; exp: number; next?: string }>(c.env.COOKIE_ENCRYPTION_KEY, getCookie(c.req.raw, LOGIN_STATE_COOKIE));
  const clear = new Headers({ "Set-Cookie": cookie(LOGIN_STATE_COOKIE, "", 0) });
  if (!saved || saved.exp < Date.now() || saved.state !== c.req.query("state")) {
    return html(loginPage("Login expired or invalid. Please try again."), 400, clear);
  }
  const code = c.req.query("code");
  if (!code) return html(loginPage("GitHub did not return a code."), 400, clear);
  let user;
  try {
    user = await githubUser(c.env, code, new URL("/callback/dashboard", c.req.url).href);
  } catch (e) {
    return html(loginPage((e as Error).message), 502, clear);
  }
  if (!isAllowed(c.env, user.login)) {
    return html(loginPage(`GitHub user ${user.login} is not allowed.`), 403, clear);
  }
  clear.append("Set-Cookie", await createSession(c.env, user.login));
  return redirect(safeNext(saved.next) ?? "/", clear);
});

app.post("/logout", async (c) => {
  if (authMode(c.env) === "access") return redirect("/cdn-cgi/access/logout");
  const h = new Headers({ "Set-Cookie": cookie(SESSION_COOKIE, "", 0) });
  return redirect("/", h);
});

// -- dashboard: the app (worker/app) at /app; the old page addresses lead into it ------------------

app.get("/", async (c) => {
  const s = await readSession(c.env, c.req.raw);
  if (!s && authMode(c.env) === "access") {
    return html(messagePage("benchlink", "Access denied: no valid Cloudflare Access login for this request (check the Access application and ALLOWED_EMAILS)."), 403);
  }
  if (!s) return html(loginPage());
  return redirect("/app/devices");
});

/** The address devices connect to (for the downloadable agent config). */
function hubUrl(requestUrl: string): string {
  const u = new URL(requestUrl);
  return `${u.protocol === "https:" ? "wss" : "ws"}://${u.host}`;
}

// bookmarks of the earlier server-rendered pages
app.get("/devices/:id", (c) => redirect("/app/devices/" + encodeURIComponent(c.req.param("id"))));
app.get("/benches", (c) => redirect("/app/benches"));
app.get("/benches/:id", (c) => redirect("/app/benches/" + encodeURIComponent(c.req.param("id")) + (c.req.query("edit") === "1" ? "?edit=1" : "")));
app.get("/activity", (c) => redirect("/app/activity" + new URL(c.req.url).search));

// -- the dashboard app (worker/app, built into public/app; docs/ROADMAP.md section 8 item 8) ---------

/** Session, same origin and CSRF header for JSON posts from the dashboard (pages and app). */
async function jsonPost(c: { env: Env; req: { raw: Request; header(n: string): string | undefined; url: string } }): Promise<Session | Response> {
  const s = await readSession(c.env, c.req.raw);
  if (!s) return noStoreJson({ ok: false, error: "not logged in" }, 401);
  const origin = c.req.header("Origin");
  if (origin && origin !== new URL(c.req.url).origin) return noStoreJson({ ok: false, error: "cross-origin request refused" }, 403);
  if (c.req.header("X-CSRF-Token") !== s.csrf) return noStoreJson({ ok: false, error: "invalid CSRF token, reload the page" }, 403);
  return s;
}

const APP_CSP = "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; media-src 'self' data:; connect-src 'self' blob:; manifest-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";

/** The app's files: the shell (index.html) for every page path, assets by name. Logged in only. */
// Icons and the web app manifest are public: the login page and the browser's tab need them.
const PUBLIC_APP_FILES = /^\/app\/(icon\.svg|icon-(192|512)\.png|icon-maskable-512\.png|apple-touch-icon\.png|manifest\.webmanifest)$/;

async function serveApp(c: { env: Env; req: { raw: Request; url: string } }): Promise<Response> {
  const publicFile = PUBLIC_APP_FILES.test(new URL(c.req.url).pathname);
  if (!publicFile && !(await readSession(c.env, c.req.raw))) {
    const u = new URL(c.req.url);
    const next = safeNext(u.pathname + u.search);
    return redirect(next ? "/login?next=" + encodeURIComponent(next) : "/login");
  }
  if (!c.env.ASSETS) return html(messagePage("benchlink", "The app is not built: run npm run build in worker/app (wrangler dev and deploy do it)."), 503);
  const url = new URL(c.req.url);
  const isAsset = url.pathname.startsWith("/app/assets/") || publicFile;
  // The shell is asked for as /app/ (its canonical URL): asking for /app/index.html would get a
  // redirect from the assets' HTML handling, and forwarding that would loop.
  const target = new URL(isAsset ? url.pathname : "/app/", url.origin);
  const r = await c.env.ASSETS.fetch(new Request(target, { headers: { Accept: isAsset ? "*/*" : "text/html" } }));
  if (r.status >= 300 && r.status < 400) {
    console.error(`serveApp: assets answered ${r.status} for ${target.pathname}`);
    return html(messagePage("benchlink", "The app could not be loaded (unexpected redirect)."), 502);
  }
  const h = new Headers(r.headers);
  h.set("Content-Security-Policy", APP_CSP);
  h.set("X-Content-Type-Options", "nosniff");
  h.set("Referrer-Policy", "same-origin");
  h.set("X-Frame-Options", "DENY");
  // hashed file names never change; the shell is always fetched fresh
  h.set("Cache-Control", !r.ok ? "no-store" : publicFile ? "public, max-age=86400" : isAsset ? "private, max-age=31536000, immutable" : "no-store");
  return new Response(r.body, { status: r.status, headers: h });
}
app.get("/app", (c) => serveApp(c));
// browsers ask for /favicon.ico on every page that names no icon
app.get("/favicon.ico", (c) => serveApp({ env: c.env, req: { raw: c.req.raw, url: new URL("/app/icon.svg", c.req.url).href } }));
app.get("/app/*", (c) => serveApp(c));

/** Everything the app's device page shows. */
app.get("/dashboard/api/device/:id", async (c) => {
  if (!(await readSession(c.env, c.req.raw))) return noStoreJson({ error: "not logged in" }, 401);
  const id = c.req.param("id");
  const row = DEVICE_ID_RE.test(id) ? await db.getDevice(c.env.DB, id) : null;
  if (!row) return noStoreJson({ error: `unknown device '${id}'` }, 404);
  const h = hub(c.env, id);
  const [st, events, audit, categories] = await Promise.all([h.status(id), h.events(20).catch(() => []), db.readAudit(c.env.DB, id, 10), h.categoryAccess()]);
  return noStoreJson({
    device: { id, label: row.label, online: st.online, last_seen: st.last_seen, connected_since: st.connected_since, read_only: !!row.read_only, agent_version: st.agent_version, gateway_id: row.gateway_id ?? null },
    manifest: st.manifest,
    category_access: categories,
    scpi_access: st.scpi_access,
    telemetry_latest: st.telemetry_latest,
    last_alert: st.last_alert,
    last_image_id: st.last_image_id,
    events,
    audit,
    keys: await db.listDeviceKeys(c.env.DB, id),
  });
});

// -- device management from the app: session, same origin and the CSRF header ----------------------

/** Adds a device and creates its first key: the key is in this answer only. */
app.post("/dashboard/api/devices", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  const body = (await c.req.json().catch(() => ({}))) as { device_id?: unknown; label?: unknown };
  const id = typeof body.device_id === "string" ? body.device_id.trim() : "";
  const label = typeof body.label === "string" ? body.label.trim().slice(0, 100) : "";
  if (!DEVICE_ID_RE.test(id)) return noStoreJson({ ok: false, error: "Invalid device id: use lowercase letters, digits, '-' and '_' (start with a letter or digit)." }, 400);
  if (await db.getDevice(c.env.DB, id)) return noStoreJson({ ok: false, error: `Device '${id}' already exists. Open it to create another key.` }, 409);
  await db.createDevice(c.env.DB, id, label, s.login);
  const k = await db.createKey(c.env.DB, id, s.login);
  return noStoreJson({ ok: true, device_id: id, label, key: k.key, hub_url: hubUrl(c.req.url) });
});

/** Another key for a device (the older ones keep working until revoked). */
app.post("/dashboard/api/device/:id/keys", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  const id = c.req.param("id");
  const row = DEVICE_ID_RE.test(id) ? await db.getDevice(c.env.DB, id) : null;
  if (!row) return noStoreJson({ ok: false, error: `unknown device '${id}'` }, 404);
  const k = await db.createKey(c.env.DB, id, s.login);
  return noStoreJson({ ok: true, device_id: id, label: row.label, key: k.key, hub_url: hubUrl(c.req.url) });
});

/** A new pairing link (docs/DEVICE_MODEL.md section 1): its secret is in this answer only. */
app.post("/dashboard/api/pairings", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  await db.purgePairings(c.env.DB);
  if ((await db.countOpenPairings(c.env.DB)) >= PAIR_MAX_OPEN) {
    return noStoreJson({ ok: false, error: `There are ${PAIR_MAX_OPEN} unused pairing links already: wait until one has expired (10 minutes), or cancel one.` }, 429);
  }
  const p = await db.createPairing(c.env.DB, s.login, PAIR_TTL_S);
  return noStoreJson({ ok: true, id: p.id, link: pairLink(new URL(c.req.url).origin, p.token), code: p.code, expires_at: p.expires_at, ttl_s: PAIR_TTL_S });
});

/** Whether a pairing link is still waiting, has paired a device (which one), expired or was cancelled. */
app.get("/dashboard/api/pairings/:id", async (c) => {
  if (!(await readSession(c.env, c.req.raw))) return noStoreJson({ error: "not logged in" }, 401);
  const row = await db.getPairing(c.env.DB, c.req.param("id").slice(0, 40));
  if (!row) return noStoreJson({ error: "unknown pairing" }, 404);
  return noStoreJson({ id: row.id, state: pairingState(row, row.now), device_id: row.device_id, expires_at: row.expires_at, now: row.now, code_ok: row.code_tries < PAIR_CODE_TRIES });
});

app.post("/dashboard/api/pairings/:id/cancel", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  return noStoreJson({ ok: await db.cancelPairing(c.env.DB, c.req.param("id").slice(0, 40)) });
});

/** Revokes a key; a device connected with it is disconnected at once. */
app.post("/dashboard/api/keys/:key/revoke", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  const keyId = c.req.param("key").slice(0, 100);
  const row = await db.revokeKey(c.env.DB, keyId);
  if (!row) return noStoreJson({ ok: false, error: "Key not found or already revoked." }, 404);
  const n = await hub(c.env, row.device_id).disconnect(keyId, CLOSE.REVOKED, "key revoked");
  return noStoreJson({ ok: true, device_id: row.device_id, disconnected: n > 0 });
});

app.post("/dashboard/api/device/:id/readonly", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  const id = c.req.param("id");
  if (!DEVICE_ID_RE.test(id) || !(await db.getDevice(c.env.DB, id))) return noStoreJson({ ok: false, error: `unknown device '${id}'` }, 404);
  const body = (await c.req.json().catch(() => ({}))) as { read_only?: unknown };
  if (typeof body.read_only !== "boolean") return noStoreJson({ ok: false, error: "give read_only: true or false" }, 400);
  await db.setReadOnly(c.env.DB, id, body.read_only);
  await hub(c.env, id).setReadOnly(body.read_only); // a remote screen open now follows it at once
  return noStoreJson({ ok: true, read_only: body.read_only });
});

/** A person's name for the device; "" shows its id again. The id stays: the device itself signs in with it. */
app.post("/dashboard/api/device/:id/label", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  const id = c.req.param("id");
  if (!DEVICE_ID_RE.test(id) || !(await db.getDevice(c.env.DB, id))) return noStoreJson({ ok: false, error: `unknown device '${id}'` }, 404);
  const body = (await c.req.json().catch(() => ({}))) as { label?: unknown };
  if (typeof body.label !== "string") return noStoreJson({ ok: false, error: "give label: a text" }, 400);
  const label = body.label.trim().slice(0, 100);
  await db.setLabel(c.env.DB, id, label);
  return noStoreJson({ ok: true, label });
});

/** Dismisses the device's current alert (and older ones); the events stay in Activity. */
app.post("/dashboard/api/device/:id/alerts/ack", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  const id = c.req.param("id");
  if (!DEVICE_ID_RE.test(id) || !(await db.getDevice(c.env.DB, id))) return noStoreJson({ ok: false, error: `unknown device '${id}'` }, 404);
  await hub(c.env, id).acknowledgeAlerts();
  await db.writeAudit(c.env.DB, { caller: `dashboard:${s.login}`, tool: "dashboard", device_id: id, action: "acknowledge_alerts", args: "{}", ok: true, error: null, duration_ms: 0 });
  return noStoreJson({ ok: true });
});

/** Deletes a device, its keys and its measurement history (the audit log is kept). */
app.post("/dashboard/api/device/:id/delete", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  const id = c.req.param("id");
  if (!DEVICE_ID_RE.test(id) || !(await db.getDevice(c.env.DB, id))) return noStoreJson({ ok: false, error: `unknown device '${id}'` }, 404);
  // its instruments (docs/DEVICE_MODEL.md section 2) go with it: they are reached only through it
  for (const child of await db.listInstruments(c.env.DB, id)) {
    await hub(c.env, child).reset();
    await db.deleteDevice(c.env.DB, child);
  }
  await hub(c.env, id).reset();
  await db.deleteDevice(c.env.DB, id);
  return noStoreJson({ ok: true });
});

/** Who may run an action (the owner's override, within what the device allows); null: the device's level. */
app.post("/dashboard/api/device/:id/access", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  const id = c.req.param("id");
  if (!DEVICE_ID_RE.test(id) || !(await db.getDevice(c.env.DB, id))) return noStoreJson({ ok: false, error: `unknown device '${id}'` }, 404);
  const body = (await c.req.json().catch(() => ({}))) as { action?: unknown; category?: unknown; access?: unknown };
  const action = typeof body.action === "string" ? body.action : "";
  const category = typeof body.category === "string" ? body.category : "";
  const access = body.access === null ? null : typeof body.access === "string" ? (body.access as Access) : undefined;
  if (!action === !category || access === undefined) return noStoreJson({ ok: false, error: "give action or category, and access (or null for the device's own level)" }, 400);
  const r = category
    ? await hub(c.env, id).setCategoryAccess(id, category, access, `dashboard:${s.login}`)
    : await hub(c.env, id).setAccess(id, action, access, `dashboard:${s.login}`);
  return noStoreJson(r, r.ok ? 200 : 400);
});

app.get("/dashboard/api/me", async (c) => {
  const s = await readSession(c.env, c.req.raw);
  if (!s) return noStoreJson({ error: "not logged in" }, 401);
  return noStoreJson({ login: s.login, csrf: s.csrf, auth_mode: authMode(c.env) });
});

app.get("/dashboard/api/activity", async (c) => {
  if (!(await readSession(c.env, c.req.raw))) return noStoreJson({ error: "not logged in" }, 401);
  const { audit, events } = await activityData(c.env, (k) => c.req.query(k));
  return noStoreJson({ audit, events });
});

app.get("/dashboard/api/benches", async (c) => {
  if (!(await readSession(c.env, c.req.raw))) return noStoreJson({ error: "not logged in" }, 401);
  const list = await benches.listBenches(c.env.DB);
  return noStoreJson(
    list.map((b) => {
      const lay = benches.parseLayout(b.layout);
      return { id: b.id, name: b.name, panels: lay.tiles.length, frames: lay.frames.length, updated_at: b.updated_at, updated_by: b.updated_by };
    }),
  );
});

/** One bench for the app: name, layout, the limits, and every device with what its panels need. */
app.get("/dashboard/api/benches/:id", async (c) => {
  if (!(await readSession(c.env, c.req.raw))) return noStoreJson({ error: "not logged in" }, 401);
  const id = c.req.param("id");
  const bench = benches.BENCH_ID_RE.test(id) ? await benches.getBench(c.env.DB, id).catch(() => null) : null;
  if (!bench) return noStoreJson({ error: "unknown bench" }, 404);
  const { layout: raw, ...meta } = bench;
  return noStoreJson({
    bench: meta,
    layout: benches.parseLayout(raw),
    devices: await listPanelDevices(c.env),
    limits: { columns: benches.GRID_COLUMNS, max_tiles: benches.MAX_TILES, max_tile_rows: benches.MAX_TILE_ROWS, max_rows: benches.MAX_ROWS, max_frames: benches.MAX_FRAMES },
  });
});

app.post("/dashboard/api/benches/:id/delete", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  const id = c.req.param("id");
  if (!benches.BENCH_ID_RE.test(id) || !(await benches.getBench(c.env.DB, id))) return noStoreJson({ ok: false, error: "unknown bench" }, 404);
  await benches.deleteBench(c.env.DB, id);
  return noStoreJson({ ok: true });
});

app.post("/dashboard/api/benches", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  const body = await c.req.json().catch(() => ({}) as { name?: unknown });
  const name = benches.cleanName((body as { name?: unknown }).name);
  if (!name) return noStoreJson({ ok: false, error: "give the bench a name" }, 400);
  return noStoreJson({ ok: true, id: await benches.createBench(c.env.DB, name, s.login) });
});

/** Emergency stop of one device or of all ("all"), from the app. */
app.post("/dashboard/api/estop", async (c) => {
  const s = await jsonPost(c);
  if (s instanceof Response) return s;
  const body = await c.req.json().catch(() => ({}) as { device_id?: unknown });
  const target = typeof (body as { device_id?: unknown }).device_id === "string" ? (body as { device_id: string }).device_id : "";
  if (target !== "all" && !(DEVICE_ID_RE.test(target) && (await db.getDevice(c.env.DB, target)))) return noStoreJson({ ok: false, error: `unknown device '${target}'` }, 404);
  const results = await emergencyStop(c.env, target, `dashboard:${s.login}`, "dashboard");
  return noStoreJson({ ok: Object.values(results).every((r) => r.ok), results });
});

/** Saves a bench's name and/or layout (JSON from the bench page; same checks as /dashboard/api/call). */
app.post("/dashboard/api/benches/:id", async (c) => {
  const s = await readSession(c.env, c.req.raw);
  if (!s) return noStoreJson({ ok: false, error: "not logged in" }, 401);
  const origin = c.req.header("Origin");
  if (origin && origin !== new URL(c.req.url).origin) return noStoreJson({ ok: false, error: "cross-origin request refused" }, 403);
  if (c.req.header("X-CSRF-Token") !== s.csrf) return noStoreJson({ ok: false, error: "invalid CSRF token, reload the page" }, 403);
  const id = c.req.param("id");
  if (!benches.BENCH_ID_RE.test(id)) return noStoreJson({ ok: false, error: "unknown bench" }, 404);
  const text = await c.req.text();
  if (text.length > 64 * 1024) return noStoreJson({ ok: false, error: "too large" }, 413);
  let body: { name?: unknown; layout?: unknown };
  try {
    body = JSON.parse(text);
  } catch {
    return noStoreJson({ ok: false, error: "body must be JSON" }, 400);
  }
  let name: string | null = null;
  if (body.name !== undefined) {
    name = benches.cleanName(body.name);
    if (!name) return noStoreJson({ ok: false, error: "the name must not be empty" }, 400);
  }
  let lay: benches.BenchLayout | null = null;
  if (body.layout !== undefined) {
    const v = benches.validateLayout(body.layout);
    if (typeof v === "string") return noStoreJson({ ok: false, error: v }, 400);
    lay = v;
  }
  if (!(await benches.saveBench(c.env.DB, id, name, lay, s.login))) return noStoreJson({ ok: false, error: "unknown bench" }, 404);
  return noStoreJson({ ok: true });
});

// -- manual control -----------------------------------------------------------------------------

/** The audit log and the newest device events, filtered (the Activity page and its JSON API). */
async function activityData(env: Env, q: (k: string) => string | undefined) {
  const device = q("device") ?? "";
  const filters = {
    device: DEVICE_ID_RE.test(device) ? device : "",
    caller: (q("caller") ?? "").slice(0, 100),
    errors: q("errors") === "1",
    limit: [50, 100, 200, 500].includes(Number(q("limit"))) ? Number(q("limit")) : 100,
  };
  const devices = await db.listDevices(env.DB);
  const source = q("source") === "claude" || q("source") === "dashboard" ? (q("source") as "claude" | "dashboard") : undefined;
  const audit = await db.queryAudit(env.DB, { deviceId: filters.device || undefined, caller: filters.caller || undefined, errorsOnly: filters.errors, limit: filters.limit, source });
  const ids = filters.device ? [filters.device] : devices.map((d) => d.id);
  const events = (
    await Promise.all(
      ids.map(async (id) =>
        (
          await hub(env, id)
            .events(50)
            .catch(() => [])
        ).map((ev) => ({ device_id: id, ...ev })),
      ),
    )
  )
    .flat()
    .sort((a, b) => b.ts.localeCompare(a.ts))
    .slice(0, 50);
  return { devices, audit, events, filters };
}

// -- JSON and image endpoints for the dashboard pages (session required) ------------------------

function noStoreJson(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), { status, headers: { "Content-Type": "application/json", "Cache-Control": "no-store" } });
}

/** Device id from the URL if it names an existing device. */
async function knownDevice(env: Env, id: string): Promise<boolean> {
  return DEVICE_ID_RE.test(id) && !!(await db.getDevice(env.DB, id));
}

app.get("/dashboard/api/devices", async (c) => {
  if (!(await readSession(c.env, c.req.raw))) return noStoreJson({ error: "not logged in" }, 401);
  // ?id=<device>: only that device (the device page refreshes its state and alert with it)
  const id = c.req.query("id");
  return noStoreJson(await listDeviceSummaries(c.env, id && DEVICE_ID_RE.test(id) ? id : undefined));
});

app.get("/dashboard/api/history/:device", async (c) => {
  if (!(await readSession(c.env, c.req.raw))) return noStoreJson({ error: "not logged in" }, 401);
  const id = c.req.param("device");
  if (!(await knownDevice(c.env, id))) return noStoreJson({ error: "unknown device" }, 404);
  return noStoreJson(await hub(c.env, id).history(HISTORY_MAX_ENTRIES));
});

app.get("/dashboard/api/history/:device/:hid{[0-9]+}", async (c) => {
  if (!(await readSession(c.env, c.req.raw))) return noStoreJson({ error: "not logged in" }, 401);
  const id = c.req.param("device");
  if (!(await knownDevice(c.env, id))) return noStoreJson({ error: "unknown device" }, 404);
  const item = await hub(c.env, id).historyItem(Number(c.req.param("hid")));
  return item ? noStoreJson(item) : noStoreJson({ error: "not found" }, 404);
});

// Telemetry for the device page: ?minutes=15 (window ending now) or ?since_ms=<Unix ms> for the
// samples after the last one the page has (live updates read only the newest rows).
app.get("/dashboard/api/telemetry/:device", async (c) => {
  if (!(await readSession(c.env, c.req.raw))) return noStoreJson({ error: "not logged in" }, 401);
  const id = c.req.param("device");
  if (!(await knownDevice(c.env, id))) return noStoreJson({ error: "unknown device" }, 404);
  const toMs = Date.now();
  const sinceMs = Number(c.req.query("since_ms"));
  const minutes = Math.min(Math.max(Number(c.req.query("minutes")) || 15, 1), 24 * 60);
  const fromMs = Number.isFinite(sinceMs) && sinceMs > 0 ? Math.max(sinceMs + 1, toMs - minutes * 60_000) : toMs - minutes * 60_000;
  const maxPoints = Math.min(Math.max(Number(c.req.query("max_points")) || 1000, 2), 5000);
  return noStoreJson(await hub(c.env, id).telemetry({ fromMs, toMs, maxPoints }));
});

// Every telemetry sample of the last ?minutes (default 60, at most 24 h) as a CSV file.
const CSV_MAX_SAMPLES = 1_000_000;
app.get("/dashboard/api/telemetry/:device/csv", async (c) => {
  if (!(await readSession(c.env, c.req.raw))) return c.text("not logged in", 401);
  const id = c.req.param("device");
  if (!(await knownDevice(c.env, id))) return c.text("unknown device", 404);
  const toMs = Date.now();
  const minutes = Math.min(Math.max(Number(c.req.query("minutes")) || 60, 1), 24 * 60);
  const fromMs = toMs - minutes * 60_000;
  const h = hub(c.env, id);
  // Streamed in pages: the Durable Object never holds the whole file (a day of live values can be
  // hundreds of thousands of samples). Longer than CSV_MAX_SAMPLES: the newest are kept, and the file
  // says so in its last line.
  // ?max_samples (at most CSV_MAX_SAMPLES) and ?page_rows (stored rows per page) set smaller limits
  const max = Math.min(Math.max(Math.floor(Number(c.req.query("max_samples"))) || CSV_MAX_SAMPLES, 1), CSV_MAX_SAMPLES);
  const rows = Math.min(Math.max(Math.floor(Number(c.req.query("page_rows"))) || 50, 1), 500);
  const info = await h.telemetryCsvInfo({ fromMs, toMs });
  const left = Math.max(0, info.samples - max);
  const enc = new TextEncoder();
  let afterK = 0, skip = left, started = false;
  const body = new ReadableStream<Uint8Array>({
    // every pull enqueues something or closes: a pull that returns with nothing is not called again
    async pull(ctrl) {
      if (!started) {
        started = true;
        ctrl.enqueue(enc.encode(telemetryCsvHeader(info.channels)));
        return;
      }
      for (;;) {
        const page = await h.telemetryCsvPage({ fromMs, toMs, channels: info.channels, afterK, skip, rows });
        skip = page.skip;
        if (page.csv) ctrl.enqueue(enc.encode(page.csv));
        if (page.nextK === null) {
          if (left > 0) ctrl.enqueue(enc.encode(`# truncated: the oldest ${left} of ${info.samples} samples are left out (at most ${max} per file; choose a shorter window)\r\n`));
          ctrl.close();
          return;
        }
        afterK = page.nextK;
        if (page.csv) return; // pages without rows (all skipped, or none in the window): on to the next at once
      }
    },
  });
  const stamp = new Date(toMs).toISOString().slice(0, 16).replace(/[-:]/g, "").replace("T", "-");
  return new Response(body, {
    headers: {
      "Content-Type": "text/csv; charset=utf-8",
      "Content-Disposition": `attachment; filename="${id}-telemetry-${stamp}.csv"`,
      "Cache-Control": "no-store",
      ...(left > 0 ? { "X-Benchlink-Truncated": String(left) } : {}),
    },
  });
});

// Only raster formats: an SVG from a device could carry script.
const IMAGE_TYPES = new Set(["image/png", "image/jpeg", "image/gif", "image/webp", "image/bmp"]);

app.get("/dashboard/history/:device/:hid{[0-9]+}/image", async (c) => {
  if (!(await readSession(c.env, c.req.raw))) return c.text("not logged in", 401);
  const id = c.req.param("device");
  if (!(await knownDevice(c.env, id))) return c.text("unknown device", 404);
  const img = await hub(c.env, id).historyImage(Number(c.req.param("hid")));
  if (!img) return c.text("not found", 404);
  const bin = Uint8Array.from(atob(img.data), (ch) => ch.charCodeAt(0));
  return new Response(bin, {
    headers: {
      "Content-Type": IMAGE_TYPES.has(img.mime_type) ? img.mime_type : "application/octet-stream",
      "Cache-Control": "private, max-age=300",
      "X-Content-Type-Options": "nosniff",
      "Content-Security-Policy": "default-src 'none'; sandbox",
    },
  });
});

/** JSON API for the control page: same queue, read-only rules and audit log as the MCP tools. */
app.post("/dashboard/api/call", async (c) => {
  const s = await readSession(c.env, c.req.raw);
  if (!s) return c.json({ ok: false, error: "not logged in", content: [], duration_ms: 0 }, 401);
  const origin = c.req.header("Origin");
  if (origin && origin !== new URL(c.req.url).origin) return c.json({ ok: false, error: "cross-origin request refused", content: [], duration_ms: 0 }, 403);
  if (c.req.header("X-CSRF-Token") !== s.csrf) return c.json({ ok: false, error: "invalid CSRF token, reload the page", content: [], duration_ms: 0 }, 403);
  let body: { device_id?: unknown; action?: unknown; args?: unknown; timeout_ms?: unknown; history?: unknown; confirmed?: unknown };
  try {
    body = await c.req.json();
  } catch {
    return c.json({ ok: false, error: "body must be JSON", content: [], duration_ms: 0 }, 400);
  }
  const id = typeof body.device_id === "string" ? body.device_id : "";
  const action = typeof body.action === "string" ? body.action : "";
  if (!DEVICE_ID_RE.test(id) || !(await db.getDevice(c.env.DB, id))) return c.json({ ok: false, error: `unknown device '${id}'`, content: [], duration_ms: 0 }, 404);
  if (!action) return c.json({ ok: false, error: "action is required", content: [], duration_ms: 0 }, 400);
  const caller = `dashboard:${s.login}`;
  if (action === "emergency_stop") return c.json((await emergencyStop(c.env, id, caller, "dashboard"))[id]);
  const args = body.args && typeof body.args === "object" && !Array.isArray(body.args) ? (body.args as Record<string, unknown>) : {};
  const timeoutMs = typeof body.timeout_ms === "number" ? body.timeout_ms : undefined;
    // history: false for auto-refreshed screenshots, which should not fill the measurement history
  const noHistory = body.history === false;
  return c.json(await hub(c.env, id).call({ deviceId: id, action, args, timeoutMs, caller, tool: "dashboard", source: "dashboard", confirmed: body.confirmed === true, noHistory }));
});

// -- devices ------------------------------------------------------------------------------------

/** A device's remote screen (PROTOCOL.md section 3.11) for the dashboard only (MCP has no way to it):
 *  a logged-in session, the same origin (browsers send Origin on WebSocket upgrades) and the CSRF
 *  token as a query parameter (a browser WebSocket cannot carry headers). */
app.get("/dashboard/api/device/:id/screen", (c) => dashboardSocket(c.req.raw, c.env, c.req.param("id"), c.req.query("csrf"), "X-Benchlink-Viewer"));

/** A device, live (PROTOCOL.md section 3.12): its state when it changes and, unless values=0, each new
 *  telemetry sample, pushed to the page while it is open. Same checks as the remote screen. */
app.get("/dashboard/api/device/:id/live", (c) => dashboardSocket(c.req.raw, c.env, c.req.param("id"), c.req.query("csrf"), "X-Benchlink-Live"));

async function dashboardSocket(req: Request, env: Env, id: string, csrf: string | undefined, header: "X-Benchlink-Viewer" | "X-Benchlink-Live"): Promise<Response> {
  if (req.headers.get("Upgrade")?.toLowerCase() !== "websocket") return new Response("WebSocket upgrade required", { status: 426 });
  const s = await readSession(env, req);
  if (!s) return new Response("not logged in", { status: 401 });
  if (req.headers.get("Origin") !== new URL(req.url).origin) return new Response("cross-origin request refused", { status: 403 });
  if (csrf !== s.csrf) return new Response("invalid CSRF token, reload the page", { status: 403 });
  if (!DEVICE_ID_RE.test(id) || !(await db.getDevice(env.DB, id))) return new Response("unknown device", { status: 404 });
  // Only these headers reach the Durable Object; nothing the browser sent is trusted there.
  const inner = new Request(new URL(header === "X-Benchlink-Live" ? "/live" : "/viewer", req.url), { headers: { Upgrade: "websocket", "X-Benchlink-Device": id, [header]: s.login, "X-Benchlink-Live-Values": new URL(req.url).searchParams.get("values") === "0" ? "0" : "1" } });
  return hub(env, id).fetch(inner);
}

app.get("/device/connect", async (c) => {
  const req = c.req.raw;
  if (req.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
    return new Response("benchlink device endpoint: WebSocket upgrade required (see docs/PROTOCOL.md)", { status: 426 });
  }
  const queryId = c.req.query("device_id") ?? "";
  if (queryId && !DEVICE_ID_RE.test(queryId)) return new Response("invalid device_id", { status: 400 });
  const auth = req.headers.get("Authorization") ?? "";
  let deviceId: string;
  let keyId = "";
  if (auth) {
    const m = /^Bearer\s+(\S+)$/i.exec(auth);
    const found = m ? await db.lookupKey(c.env.DB, m[1]) : null;
    if (!found || (queryId && queryId !== found.device_id)) return new Response("unauthorized", { status: 401 });
    deviceId = found.device_id;
    keyId = found.id;
  } else {
    // Key will arrive in the hello message; the URL must name the device so we can route it.
    if (!queryId) return new Response("send the key as 'Authorization: Bearer <key>' or add ?device_id=<id> and put the key into hello", { status: 401 });
    if (!(await db.getDevice(c.env.DB, queryId))) return new Response("unauthorized", { status: 401 });
    deviceId = queryId;
  }
  // Only these headers reach the Durable Object; nothing the client sent is trusted there.
  const inner = new Request(new URL("/connect", req.url), {
    headers: { Upgrade: "websocket", "X-Benchlink-Device": deviceId, "X-Benchlink-Key-Id": keyId },
  });
  return hub(c.env, deviceId).fetch(inner);
});

// App updates for devices (src/appupdate.ts): under /device/connect, which Access lets devices
// reach (docs/SETUP.md), and only with a device's active key.
app.get("/device/connect/app-update/:file", async (c) => {
  const m = /^Bearer\s+(\S+)$/i.exec(c.req.header("Authorization") ?? "");
  if (!m || !(await db.lookupKey(c.env.DB, m[1]))) return new Response("unauthorized", { status: 401 });
  return appUpdateFile(c.req.param("file"), c.env.ANDROID_RELEASE_URL);
});

/** A pairing link's page (the secret after '#' is never sent here): hands the link to the benchlink app. */
app.get(PAIR_PATH, (c) => {
  const base = c.env.ANDROID_RELEASE_URL ?? "";
  const r = html(pairPage(/^https?:\/\//.test(base) ? base.replace(/\/+$/, "") + "/benchlink-agent.apk" : "https://github.com/angeeinstein/benchlink/releases/tag/android-latest"));
  r.headers.set("Referrer-Policy", "no-referrer");
  r.headers.set("Cache-Control", "no-store");
  return r;
});

/** A device pairs (docs/PROTOCOL.md section 2.1): the link's secret, once, for a new device id and key. */
app.post(PAIR_PATH, async (c) => {
  const text = await c.req.text();
  if (text.length > 4096) return noStoreJson({ ok: false, error: "request too large" }, 413);
  let body: unknown;
  try {
    body = JSON.parse(text);
  } catch {
    body = null;
  }
  const req = parsePairRequest(body);
  if ("error" in req) return noStoreJson({ ok: false, error: req.error }, 400);
  const byCode = PAIR_CODE_RE.test(req.token);
  const claimed = byCode ? await db.claimPairingByCode(c.env.DB, req.token) : await db.claimPairing(c.env.DB, req.token);
  if (!claimed && byCode) {
    return noStoreJson({ ok: false, error: "This code is wrong, used already or expired. Check it, or make a new one in the benchlink dashboard (Devices, + Add device). After several wrong tries only the link or a new code works." }, 410);
  }
  if (!claimed) {
    return noStoreJson({ ok: false, error: "This pairing link is unknown, used already or expired: make a new one in the benchlink dashboard (Devices, + Add device)." }, 410);
  }
  const base = deviceIdFromName(req.name || req.label || "device");
  let deviceId = "";
  for (let attempt = 0; attempt < 5 && !deviceId; attempt++) {
    const id = freeDeviceId(base, new Set((await db.listDevices(c.env.DB)).map((d) => d.id)));
    try {
      await db.createDevice(c.env.DB, id, req.label, claimed.created_by);
      deviceId = id;
    } catch {
      // another device took this id between the two steps: try the next one
    }
  }
  if (!deviceId) {
    await db.failPairing(c.env.DB, claimed.id);
    return noStoreJson({ ok: false, error: "could not create the device, try again with a new pairing link" }, 500);
  }
  let key: { key: string };
  try {
    key = await db.createKey(c.env.DB, deviceId, claimed.created_by);
    await db.setPairingDevice(c.env.DB, claimed.id, deviceId);
  } catch (e) {
    console.error(`pairing ${claimed.id}: ${String(e)}`);
    await db.deleteDevice(c.env.DB, deviceId).catch(() => {});
    await db.failPairing(c.env.DB, claimed.id).catch(() => {});
    return noStoreJson({ ok: false, error: "could not create the device, try again with a new pairing link" }, 500);
  }
  await db.writeAudit(c.env.DB, {
    caller: `dashboard:${claimed.created_by}`, tool: "dashboard", device_id: deviceId, action: "pair",
    args: JSON.stringify({ name: req.name, label: req.label }), ok: true, error: null, duration_ms: 0,
  });
  return noStoreJson({ ok: true, device_id: deviceId, label: req.label, key: key.key, hub_url: hubUrl(c.req.url) });
});

/** The gateway that sends this request (its own device key), or an error response. */
async function gatewayOf(c: Context<{ Bindings: Env }>): Promise<db.DeviceRow | Response> {
  const key = bearerKey(c.req.header("Authorization"));
  const found = key ? await db.lookupKey(c.env.DB, key) : null;
  const gw = found ? await db.getDevice(c.env.DB, found.device_id) : null;
  if (!gw) return noStoreJson({ ok: false, error: "send this device's own key: Authorization: Bearer <key>" }, 401);
  if (gw.gateway_id) return noStoreJson({ ok: false, error: "an instrument cannot add instruments of its own" }, 403);
  return gw;
}

/**
 * A gateway (the benchlink app, a PC agent) adds an instrument it reaches as its own device
 * (docs/PROTOCOL.md section 2.2): a new device id and key, with the gateway as its gateway.
 */
app.post(INSTRUMENT_PATH, async (c) => {
  const text = await c.req.text();
  if (text.length > 4096) return noStoreJson({ ok: false, error: "request too large" }, 413);
  const gw = await gatewayOf(c);
  if (gw instanceof Response) return gw;
  let body: unknown;
  try {
    body = JSON.parse(text);
  } catch {
    body = null;
  }
  const req = parseInstrumentRequest(body);
  if ("error" in req) return noStoreJson({ ok: false, error: req.error }, 400);
  if ((await db.listInstruments(c.env.DB, gw.id)).length >= MAX_INSTRUMENTS) {
    return noStoreJson({ ok: false, error: `${gw.id} has ${MAX_INSTRUMENTS} instruments already: remove one first` }, 409);
  }
  const base = deviceIdFromName(req.name || req.label);
  let deviceId = "";
  for (let attempt = 0; attempt < 5 && !deviceId; attempt++) {
    const id = freeDeviceId(base, new Set((await db.listDevices(c.env.DB)).map((d) => d.id)));
    try {
      await db.createDevice(c.env.DB, id, req.label, `device:${gw.id}`, gw.id);
      deviceId = id;
    } catch {
      // another device took this id between the two steps: try the next one
    }
  }
  if (!deviceId) return noStoreJson({ ok: false, error: "could not create the instrument, try again" }, 500);
  let key: { key: string };
  try {
    key = await db.createKey(c.env.DB, deviceId, `device:${gw.id}`);
  } catch (e) {
    console.error(`instrument of ${gw.id}: ${String(e)}`);
    await db.deleteDevice(c.env.DB, deviceId).catch(() => {});
    return noStoreJson({ ok: false, error: "could not create the instrument, try again" }, 500);
  }
  await db.writeAudit(c.env.DB, {
    caller: `device:${gw.id}`, tool: "device", device_id: deviceId, action: "add_instrument",
    args: JSON.stringify({ name: req.name, label: req.label }), ok: true, error: null, duration_ms: 0,
  });
  return noStoreJson({ ok: true, device_id: deviceId, label: req.label, key: key.key, gateway_id: gw.id });
});

/**
 * A gateway takes over an instrument whose key it holds (the phone paired again: the instruments it
 * runs move to its new identity, before the old one is deleted with what is still behind it).
 */
app.post(INSTRUMENT_PATH + "/adopt", async (c) => {
  const text = await c.req.text();
  if (text.length > 4096) return noStoreJson({ ok: false, error: "request too large" }, 413);
  const gw = await gatewayOf(c);
  if (gw instanceof Response) return gw;
  let body: { key?: unknown } = {};
  try {
    body = JSON.parse(text) as { key?: unknown };
  } catch {
    body = {};
  }
  const found = typeof body.key === "string" ? await db.lookupKey(c.env.DB, body.key) : null;
  const dev = found ? await db.getDevice(c.env.DB, found.device_id) : null;
  if (!dev) return noStoreJson({ ok: false, error: "key: the instrument's own device key" }, 400);
  if (dev.id === gw.id) return noStoreJson({ ok: false, error: "a gateway cannot be its own instrument" }, 400);
  if ((await db.listInstruments(c.env.DB, dev.id)).length) return noStoreJson({ ok: false, error: `${dev.id} has instruments of its own` }, 409);
  if (dev.gateway_id !== gw.id) {
    if ((await db.listInstruments(c.env.DB, gw.id)).length >= MAX_INSTRUMENTS) {
      return noStoreJson({ ok: false, error: `${gw.id} has ${MAX_INSTRUMENTS} instruments already: remove one first` }, 409);
    }
    await db.setGateway(c.env.DB, dev.id, gw.id);
    await db.writeAudit(c.env.DB, {
      caller: `device:${gw.id}`, tool: "device", device_id: dev.id, action: "adopt_instrument",
      args: JSON.stringify({ from: dev.gateway_id }), ok: true, error: null, duration_ms: 0,
    });
  }
  return noStoreJson({ ok: true, device_id: dev.id, gateway_id: gw.id });
});

/** A gateway removes one of its instruments: the device, its keys and its history go. */
app.delete(INSTRUMENT_PATH + "/:id", async (c) => {
  const gw = await gatewayOf(c);
  if (gw instanceof Response) return gw;
  const id = c.req.param("id") ?? "";
  const dev = DEVICE_ID_RE.test(id) ? await db.getDevice(c.env.DB, id) : null;
  // gone already (404) is not the same as someone else's device (403): only the first is "removed"
  if (!dev) return noStoreJson({ ok: false, error: `there is no device ${id} (deleted already?)` }, 404);
  if (dev.gateway_id !== gw.id) return noStoreJson({ ok: false, error: `${id} is not an instrument of ${gw.id}: delete it in the dashboard` }, 403);
  await hub(c.env, id).reset();
  await db.deleteDevice(c.env.DB, id);
  await db.writeAudit(c.env.DB, { caller: `device:${gw.id}`, tool: "device", device_id: id, action: "remove_instrument", args: "{}", ok: true, error: null, duration_ms: 0 });
  return noStoreJson({ ok: true });
});

app.get("/healthz", (c) => c.text("ok"));

app.notFound((c) => c.text("not found", 404));

export { app };
