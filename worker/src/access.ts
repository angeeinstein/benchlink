// Cloudflare Access mode: verify the JWT that Access puts on every request it lets through.
//
// In this mode Access does the login (browser login for the dashboard, "Managed OAuth" for MCP
// clients such as claude.ai) and the Worker only checks the signed assertion:
//   header  Cf-Access-Jwt-Assertion  (always set by Access on proxied requests)
//   cookie  CF_Authorization         (browser requests; used as fallback)
// The signature is checked against the team's public keys (<team domain>/cdn-cgi/access/certs),
// plus issuer, audience (the Access application's AUD tag) and expiry.

export interface AccessConfig {
  teamDomain: string; // e.g. https://myteam.cloudflareaccess.com
  audiences: string[]; // AUD tag(s) of the Access application(s)
}

export interface AccessIdentity {
  email: string;
  sub: string;
  exp: number;
}

export class AccessError extends Error {}

interface Jwk extends JsonWebKey {
  kid?: string;
}

type Fetcher = (url: string) => Promise<Response>;

const KEY_CACHE_MS = 10 * 60 * 1000;
const CLOCK_SKEW_S = 60;
const keyCache = new Map<string, { at: number; keys: Map<string, CryptoKey> }>();

export function normalizeTeamDomain(d: string): string {
  let s = d.trim().replace(/\/+$/, "");
  if (!/^https?:\/\//.test(s)) s = "https://" + s;
  return s;
}

function b64urlDecode(s: string): Uint8Array {
  const pad = s.replace(/-/g, "+").replace(/_/g, "/") + "===".slice((s.length + 3) % 4);
  const bin = atob(pad);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

function decodeJson(part: string): Record<string, unknown> {
  try {
    return JSON.parse(new TextDecoder().decode(b64urlDecode(part)));
  } catch {
    throw new AccessError("malformed token");
  }
}

async function loadKeys(teamDomain: string, fetcher: Fetcher, force = false): Promise<Map<string, CryptoKey>> {
  const cached = keyCache.get(teamDomain);
  if (cached && !force && Date.now() - cached.at < KEY_CACHE_MS) return cached.keys;
  const resp = await fetcher(`${teamDomain}/cdn-cgi/access/certs`);
  if (!resp.ok) throw new AccessError(`cannot load Access keys: HTTP ${resp.status}`);
  const body = (await resp.json()) as { keys?: Jwk[] };
  const keys = new Map<string, CryptoKey>();
  for (const jwk of body.keys ?? []) {
    if (jwk.kty !== "RSA" || !jwk.kid) continue;
    const key = await crypto.subtle.importKey("jwk", jwk, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["verify"]);
    keys.set(jwk.kid, key);
  }
  if (keys.size === 0) throw new AccessError("Access returned no signing keys");
  keyCache.set(teamDomain, { at: Date.now(), keys });
  return keys;
}

/** Verify an Access JWT. Throws AccessError with a reason when it is not acceptable. */
export async function verifyAccessJwt(token: string, cfg: AccessConfig, fetcher: Fetcher = (u) => fetch(u)): Promise<AccessIdentity> {
  const parts = token.split(".");
  if (parts.length !== 3) throw new AccessError("malformed token");
  const header = decodeJson(parts[0]);
  const payload = decodeJson(parts[1]);
  if (header.alg !== "RS256") throw new AccessError(`unexpected algorithm ${String(header.alg)}`);
  const kid = typeof header.kid === "string" ? header.kid : "";

  const team = normalizeTeamDomain(cfg.teamDomain);
  let keys = await loadKeys(team, fetcher);
  if (!keys.has(kid)) keys = await loadKeys(team, fetcher, true); // keys rotate
  const key = keys.get(kid);
  if (!key) throw new AccessError("token signed by an unknown key");
  const ok = await crypto.subtle.verify(
    "RSASSA-PKCS1-v1_5",
    key,
    b64urlDecode(parts[2]),
    new TextEncoder().encode(`${parts[0]}.${parts[1]}`),
  );
  if (!ok) throw new AccessError("invalid signature");

  const now = Math.floor(Date.now() / 1000);
  if (typeof payload.exp !== "number" || payload.exp + CLOCK_SKEW_S < now) throw new AccessError("token expired");
  if (typeof payload.nbf === "number" && payload.nbf - CLOCK_SKEW_S > now) throw new AccessError("token not yet valid");
  if (normalizeTeamDomain(String(payload.iss ?? "")) !== team) throw new AccessError("wrong issuer");
  const aud = Array.isArray(payload.aud) ? payload.aud : [payload.aud];
  if (!aud.some((a) => typeof a === "string" && cfg.audiences.includes(a))) throw new AccessError("token is for another Access application");
  const email = typeof payload.email === "string" ? payload.email : "";
  if (!email) throw new AccessError("token has no user email (service tokens are not accepted)");
  return { email, sub: String(payload.sub ?? ""), exp: payload.exp };
}

export function accessTokenFrom(request: Request): string | null {
  const h = request.headers.get("Cf-Access-Jwt-Assertion");
  if (h) return h.trim();
  const cookie = request.headers.get("Cookie") ?? "";
  const m = /(?:^|;\s*)CF_Authorization=([^;]+)/.exec(cookie);
  return m ? m[1] : null;
}

/** For tests: forget cached keys. */
export function clearAccessKeyCache(): void {
  keyCache.clear();
}
