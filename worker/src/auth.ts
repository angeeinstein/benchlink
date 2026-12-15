// Login: auth mode, allowlists, GitHub login, and the dashboard session.

import { AccessError, accessTokenFrom, normalizeTeamDomain, verifyAccessJwt } from "./access";
import type { Env, UserProps } from "./env";

export type AuthMode = "github" | "access";

export function authMode(env: Env): AuthMode {
  return (env.AUTH_MODE ?? "github").trim().toLowerCase() === "access" ? "access" : "github";
}

/** Returns a description of what is missing, or null when the configuration is complete. */
export function configProblem(env: Env): string | null {
  const missing: string[] = [];
  if (!env.COOKIE_ENCRYPTION_KEY) missing.push("COOKIE_ENCRYPTION_KEY");
  if (authMode(env) === "access") {
    if (!env.ACCESS_TEAM_DOMAIN) missing.push("ACCESS_TEAM_DOMAIN");
    if (!env.ACCESS_AUD) missing.push("ACCESS_AUD");
  } else {
    for (const k of ["GITHUB_CLIENT_ID", "GITHUB_CLIENT_SECRET", "ALLOWED_GITHUB_LOGINS", "MCP_RESOURCE"] as const) if (!env[k]) missing.push(k);
  }
  return missing.length ? `benchlink is not configured (${authMode(env)} mode): missing ${missing.join(", ")}. See docs/SETUP.md.` : null;
}

function csvSet(v: string | undefined): Set<string> {
  return new Set(
    (v || "")
      .split(",")
      .map((s) => s.trim().toLowerCase())
      .filter(Boolean),
  );
}

/** Is this user (GitHub login or Access email) allowed? */
export function isAllowedUser(env: Env, user: string | undefined | null): boolean {
  if (!user) return false;
  if (authMode(env) === "access") {
    const emails = csvSet(env.ALLOWED_EMAILS);
    return emails.size === 0 || emails.has(user.toLowerCase()); // empty: the Access policy decides
  }
  return isAllowed(env, user);
}

/** Access mode: the verified user of this request, or an error text. */
export async function accessUser(env: Env, request: Request): Promise<{ user: string } | { error: string }> {
  const token = accessTokenFrom(request);
  if (!token) return { error: "no Cloudflare Access token on the request (is the Access application in front of this hostname?)" };
  try {
    const id = await verifyAccessJwt(token, {
      teamDomain: normalizeTeamDomain(env.ACCESS_TEAM_DOMAIN ?? ""),
      audiences: (env.ACCESS_AUD ?? "").split(",").map((a) => a.trim()).filter(Boolean),
    });
    if (!isAllowedUser(env, id.email)) return { error: `${id.email} is not in ALLOWED_EMAILS` };
    return { user: id.email };
  } catch (e) {
    if (e instanceof AccessError) return { error: `Cloudflare Access token rejected: ${e.message}` };
    throw e;
  }
}

export function githubOAuthBase(env: Env): string {
  return (env.GITHUB_OAUTH_BASE || "https://github.com").replace(/\/$/, "");
}

export function githubApiBase(env: Env): string {
  return (env.GITHUB_API_BASE || "https://api.github.com").replace(/\/$/, "");
}

export function allowedLogins(env: Env): Set<string> {
  return csvSet(env.ALLOWED_GITHUB_LOGINS);
}

export function isAllowed(env: Env, login: string | undefined | null): boolean {
  return !!login && allowedLogins(env).has(login.toLowerCase());
}

export function githubAuthorizeUrl(env: Env, redirectUri: string, state: string): string {
  const u = new URL(githubOAuthBase(env) + "/login/oauth/authorize");
  u.searchParams.set("client_id", env.GITHUB_CLIENT_ID);
  u.searchParams.set("redirect_uri", redirectUri);
  u.searchParams.set("scope", "read:user");
  u.searchParams.set("state", state);
  u.searchParams.set("allow_signup", "false");
  return u.href;
}

/** Exchange the code for a token and return the GitHub user. Throws on failure. */
export async function githubUser(env: Env, code: string, redirectUri: string): Promise<UserProps> {
  const tokenResp = await fetch(githubOAuthBase(env) + "/login/oauth/access_token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded", Accept: "application/json" },
    body: new URLSearchParams({
      client_id: env.GITHUB_CLIENT_ID,
      client_secret: env.GITHUB_CLIENT_SECRET,
      code,
      redirect_uri: redirectUri,
    }).toString(),
  });
  if (!tokenResp.ok) throw new Error(`GitHub token exchange failed: HTTP ${tokenResp.status}`);
  const tok = (await tokenResp.json()) as { access_token?: string; error?: string };
  if (!tok.access_token) throw new Error(`GitHub token exchange failed: ${tok.error ?? "no access_token"}`);
  const userResp = await fetch(githubApiBase(env) + "/user", {
    headers: { Authorization: `Bearer ${tok.access_token}`, Accept: "application/vnd.github+json", "User-Agent": "benchlink" },
  });
  if (!userResp.ok) throw new Error(`GitHub user lookup failed: HTTP ${userResp.status}`);
  const user = (await userResp.json()) as { login?: string; name?: string | null };
  if (!user.login) throw new Error("GitHub user lookup returned no login");
  // The GitHub token is not kept: benchlink only needs to know who the user is.
  return { login: user.login, name: user.name ?? null };
}

// -- signed cookies ---------------------------------------------------------------------------

const enc = new TextEncoder();

async function hmacKey(secret: string): Promise<CryptoKey> {
  return crypto.subtle.importKey("raw", enc.encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign", "verify"]);
}

function b64url(bytes: ArrayBuffer | Uint8Array): string {
  const b = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let s = "";
  for (const x of b) s += String.fromCharCode(x);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function fromB64url(s: string): Uint8Array {
  const pad = s.replace(/-/g, "+").replace(/_/g, "/") + "===".slice((s.length + 3) % 4);
  const bin = atob(pad);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

export async function sign(secret: string, payload: unknown): Promise<string> {
  const body = b64url(enc.encode(JSON.stringify(payload)));
  const sig = await crypto.subtle.sign("HMAC", await hmacKey(secret), enc.encode(body));
  return `${body}.${b64url(sig)}`;
}

export async function verify<T>(secret: string, token: string | undefined | null): Promise<T | null> {
  if (!token) return null;
  const [body, sig] = token.split(".");
  if (!body || !sig) return null;
  try {
    const ok = await crypto.subtle.verify("HMAC", await hmacKey(secret), fromB64url(sig), enc.encode(body));
    if (!ok) return null;
    return JSON.parse(new TextDecoder().decode(fromB64url(body))) as T;
  } catch {
    return null;
  }
}

export function getCookie(request: Request, name: string): string | null {
  const header = request.headers.get("Cookie") || "";
  for (const part of header.split(";")) {
    const [k, ...v] = part.trim().split("=");
    if (k === name) return v.join("=");
  }
  return null;
}

export function cookie(name: string, value: string, maxAge: number): string {
  return `${name}=${value}; Path=/; HttpOnly; Secure; SameSite=Lax; Max-Age=${maxAge}`;
}

export const SESSION_COOKIE = "__Host-benchlink_session";
export const LOGIN_STATE_COOKIE = "__Host-benchlink_login";
const SESSION_TTL_S = 12 * 3600;

export interface Session {
  login: string;
  exp: number;
  csrf: string;
}

export async function createSession(env: Env, login: string): Promise<string> {
  const csrf = b64url(crypto.getRandomValues(new Uint8Array(16)));
  const token = await sign(env.COOKIE_ENCRYPTION_KEY, { login, exp: Date.now() + SESSION_TTL_S * 1000, csrf } satisfies Session);
  return cookie(SESSION_COOKIE, token, SESSION_TTL_S);
}

export async function readSession(env: Env, request: Request): Promise<Session | null> {
  if (authMode(env) === "access") {
    // Access already logged the user in; the CSRF token is derived from the user and the key.
    const r = await accessUser(env, request);
    if (!("user" in r)) return null;
    const mac = await sign(env.COOKIE_ENCRYPTION_KEY, { csrf: r.user.toLowerCase() });
    return { login: r.user, exp: Date.now() + 3600_000, csrf: mac.split(".")[1].slice(0, 32) };
  }
  const s = await verify<Session>(env.COOKIE_ENCRYPTION_KEY, getCookie(request, SESSION_COOKIE));
  if (!s || s.exp < Date.now() || !isAllowed(env, s.login)) return null;
  return s;
}

export function escapeHtml(s: unknown): string {
  return String(s ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}
