// Default handler: OAuth consent + GitHub login for MCP clients, the dashboard, and the device
// WebSocket endpoint. Everything under /mcp is handled by the OAuth provider's apiHandler.

import { Hono } from "hono";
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
import { controlPage } from "./control";
import { consentPage, dashboardPage, loginPage, messagePage, type DashboardData } from "./dashboard";
import * as db from "./db";
import { emergencyStop, hub, listDeviceSummaries } from "./devices";
import type { Env } from "./env";
import { CLOSE, DEVICE_ID_RE } from "./protocol";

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
  h.set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data:; connect-src 'self'; frame-ancestors 'none'");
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
  const { redirectTo } = await provider.completeAuthorization({
    request: resumed.request,
    userId: user.login,
    metadata: { label: user.login },
    scope: resumed.request.scope,
    props: { login: user.login, name: user.name },
  });
  return redirect(redirectTo, resumed.headers);
});

// -- dashboard login ----------------------------------------------------------------------------

app.get("/login", async (c) => {
  const state = crypto.randomUUID();
  const signed = await sign(c.env.COOKIE_ENCRYPTION_KEY, { state, exp: Date.now() + 600_000 });
  const h = new Headers({ "Set-Cookie": cookie(LOGIN_STATE_COOKIE, signed, 600) });
  return redirect(githubAuthorizeUrl(c.env, new URL("/callback/dashboard", c.req.url).href, state), h);
});

app.get("/callback/dashboard", async (c) => {
  const saved = await verify<{ state: string; exp: number }>(c.env.COOKIE_ENCRYPTION_KEY, getCookie(c.req.raw, LOGIN_STATE_COOKIE));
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
  return redirect("/", clear);
});

app.post("/logout", async (c) => {
  if (authMode(c.env) === "access") return redirect("/cdn-cgi/access/logout");
  const h = new Headers({ "Set-Cookie": cookie(SESSION_COOKIE, "", 0) });
  return redirect("/", h);
});

// -- dashboard ----------------------------------------------------------------------------------

async function renderDashboard(env: Env, s: Session, flash?: DashboardData["flash"], status = 200): Promise<Response> {
  const [devices, keys, audit] = await Promise.all([listDeviceSummaries(env), db.listKeys(env.DB), db.readAudit(env.DB, undefined, 30)]);
  const events: DashboardData["events"] = {};
  await Promise.all(
    devices.map(async (d) => {
      const ev = await hub(env, d.id)
        .events(10)
        .catch(() => []);
      if (ev.length) events[d.id] = ev;
    }),
  );
  return html(dashboardPage({ login: s.login, csrf: s.csrf, devices, keys, audit, events, flash }), status);
}

app.get("/", async (c) => {
  const s = await readSession(c.env, c.req.raw);
  if (!s && authMode(c.env) === "access") {
    return html(messagePage("benchlink", "Access denied: no valid Cloudflare Access login for this request (check the Access application and ALLOWED_EMAILS)."), 403);
  }
  if (!s) return html(loginPage());
  return renderDashboard(c.env, s);
});

/** Session + CSRF + same-origin check for dashboard form posts. */
async function dashboardPost(c: { env: Env; req: { raw: Request } }): Promise<{ s: Session; form: FormData } | Response> {
  const s = await readSession(c.env, c.req.raw);
  if (!s) return redirect("/");
  const origin = c.req.raw.headers.get("Origin");
  if (origin && origin !== new URL(c.req.raw.url).origin) return html(messagePage("benchlink", "cross-origin request refused"), 403);
  const form = await c.req.raw.formData();
  if (form.get("csrf") !== s.csrf) return html(messagePage("benchlink", "invalid form token, reload the page"), 403);
  return { s, form };
}

app.post("/dashboard/devices/new", async (c) => {
  const r = await dashboardPost(c);
  if (r instanceof Response) return r;
  const id = String(r.form.get("device_id") ?? "").trim();
  const label = String(r.form.get("label") ?? "").trim().slice(0, 100);
  if (!DEVICE_ID_RE.test(id)) return renderDashboard(c.env, r.s, { kind: "error", text: "Invalid device id: use lowercase letters, digits, '-' and '_'." }, 400);
  if (await db.getDevice(c.env.DB, id)) return renderDashboard(c.env, r.s, { kind: "error", text: `Device '${id}' already exists. Use "New key" to create another key.` }, 409);
  await db.createDevice(c.env.DB, id, label, r.s.login);
  const k = await db.createKey(c.env.DB, id, r.s.login);
  return renderDashboard(c.env, r.s, { kind: "key", device_id: id, key: k.key });
});

app.post("/dashboard/keys/new", async (c) => {
  const r = await dashboardPost(c);
  if (r instanceof Response) return r;
  const id = String(r.form.get("device_id") ?? "");
  if (!(await db.getDevice(c.env.DB, id))) return renderDashboard(c.env, r.s, { kind: "error", text: `Unknown device '${id}'.` }, 404);
  const k = await db.createKey(c.env.DB, id, r.s.login);
  return renderDashboard(c.env, r.s, { kind: "key", device_id: id, key: k.key });
});

app.post("/dashboard/keys/revoke", async (c) => {
  const r = await dashboardPost(c);
  if (r instanceof Response) return r;
  const keyId = String(r.form.get("key_id") ?? "");
  const row = await db.revokeKey(c.env.DB, keyId);
  if (!row) return renderDashboard(c.env, r.s, { kind: "error", text: "Key not found or already revoked." }, 404);
  const n = await hub(c.env, row.device_id).disconnect(keyId, CLOSE.REVOKED, "key revoked");
  return renderDashboard(c.env, r.s, { kind: "info", text: `Key revoked for ${row.device_id}${n ? "; the device was disconnected" : ""}.` });
});

app.post("/dashboard/devices/readonly", async (c) => {
  const r = await dashboardPost(c);
  if (r instanceof Response) return r;
  const id = String(r.form.get("device_id") ?? "");
  const ro = r.form.get("read_only") === "1";
  await db.setReadOnly(c.env.DB, id, ro);
  return renderDashboard(c.env, r.s, { kind: "info", text: `${id} is now ${ro ? "read-only" : "read/write"}.` });
});

app.post("/dashboard/devices/delete", async (c) => {
  const r = await dashboardPost(c);
  if (r instanceof Response) return r;
  const id = String(r.form.get("device_id") ?? "");
  if (!(await db.getDevice(c.env.DB, id))) return renderDashboard(c.env, r.s, { kind: "error", text: `Unknown device '${id}'.` }, 404);
  await hub(c.env, id).reset();
  await db.deleteDevice(c.env.DB, id);
  return renderDashboard(c.env, r.s, { kind: "info", text: `Device ${id} and its keys were deleted.` });
});

app.post("/dashboard/estop", async (c) => {
  const r = await dashboardPost(c);
  if (r instanceof Response) return r;
  const target = String(r.form.get("device_id") ?? "");
  if (target !== "all" && !(await db.getDevice(c.env.DB, target))) {
    return renderDashboard(c.env, r.s, { kind: "error", text: `Unknown device '${target}'.` }, 404);
  }
  const results = await emergencyStop(c.env, target, `dashboard:${r.s.login}`, "dashboard");
  const lines = Object.entries(results).map(([id, res]) => `${id}: ${res.ok ? "stopped" : `FAILED (${res.error})`}`);
  const allOk = Object.values(results).every((x) => x.ok);
  return renderDashboard(c.env, r.s, { kind: allOk ? "info" : "error", text: `Emergency stop: ${lines.join("; ") || "no devices"}` }, allOk ? 200 : 502);
});

// -- manual control -----------------------------------------------------------------------------

app.get("/devices/:id", async (c) => {
  const s = await readSession(c.env, c.req.raw);
  if (!s) return redirect("/");
  const id = c.req.param("id");
  const row = DEVICE_ID_RE.test(id) ? await db.getDevice(c.env.DB, id) : null;
  if (!row) return html(messagePage("benchlink", `Unknown device '${id}'.`), 404);
  const st = await hub(c.env, id).status(id);
  return html(
    controlPage({
      login: s.login,
      csrf: s.csrf,
      device: { id, label: row.label, online: st.online, last_seen: st.last_seen, read_only: !!row.read_only, agent_version: st.agent_version },
      manifest: st.manifest,
    }),
  );
});

/** JSON API for the control page: same queue, read-only rules and audit log as the MCP tools. */
app.post("/dashboard/api/call", async (c) => {
  const s = await readSession(c.env, c.req.raw);
  if (!s) return c.json({ ok: false, error: "not logged in", content: [], duration_ms: 0 }, 401);
  const origin = c.req.header("Origin");
  if (origin && origin !== new URL(c.req.url).origin) return c.json({ ok: false, error: "cross-origin request refused", content: [], duration_ms: 0 }, 403);
  if (c.req.header("X-CSRF-Token") !== s.csrf) return c.json({ ok: false, error: "invalid CSRF token, reload the page", content: [], duration_ms: 0 }, 403);
  let body: { device_id?: unknown; action?: unknown; args?: unknown; timeout_ms?: unknown };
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
  return c.json(await hub(c.env, id).call({ deviceId: id, action, args, timeoutMs, caller, tool: "dashboard" }));
});

// -- devices ------------------------------------------------------------------------------------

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

app.get("/healthz", (c) => c.text("ok"));

app.notFound((c) => c.text("not found", 404));

export { app };
