import { beforeAll, beforeEach, describe, expect, it } from "vitest";
import { AccessError, accessTokenFrom, clearAccessKeyCache, normalizeTeamDomain, verifyAccessJwt } from "../src/access";

const TEAM = "https://myteam.cloudflareaccess.com";
const AUD = "aud-tag-1234";

function b64url(data: Uint8Array | string): string {
  const bytes = typeof data === "string" ? new TextEncoder().encode(data) : data;
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

let keyPair: CryptoKeyPair;
let otherPair: CryptoKeyPair;
let jwks: { keys: JsonWebKey[] };
let fetches = 0;
const fetcher = async (url: string) => {
  fetches++;
  expect(url).toBe(`${TEAM}/cdn-cgi/access/certs`);
  return new Response(JSON.stringify(jwks));
};

async function makeKeyPair(): Promise<CryptoKeyPair> {
  return (await crypto.subtle.generateKey(
    { name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" },
    true,
    ["sign", "verify"],
  )) as CryptoKeyPair;
}

async function token(payload: Record<string, unknown>, opts: { kid?: string; key?: CryptoKey; alg?: string } = {}) {
  const header = b64url(JSON.stringify({ alg: opts.alg ?? "RS256", kid: opts.kid ?? "k1", typ: "JWT" }));
  const body = b64url(JSON.stringify(payload));
  const sig = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", opts.key ?? keyPair.privateKey, new TextEncoder().encode(`${header}.${body}`));
  return `${header}.${body}.${b64url(new Uint8Array(sig))}`;
}

const now = () => Math.floor(Date.now() / 1000);
const good = () => ({ iss: TEAM, aud: [AUD], email: "Me@Example.com", sub: "u1", exp: now() + 600, iat: now() });
const cfg = { teamDomain: TEAM, audiences: [AUD] };

beforeAll(async () => {
  keyPair = await makeKeyPair();
  otherPair = await makeKeyPair();
  const pub = (await crypto.subtle.exportKey("jwk", keyPair.publicKey)) as JsonWebKey;
  jwks = { keys: [{ ...pub, kid: "k1", alg: "RS256" } as unknown as JsonWebKey] };
});

beforeEach(() => {
  clearAccessKeyCache();
  fetches = 0;
});

describe("Access JWT verification", () => {
  it("accepts a valid token", async () => {
    const id = await verifyAccessJwt(await token(good()), cfg, fetcher);
    expect(id.email).toBe("Me@Example.com");
  });

  it("caches the keys", async () => {
    await verifyAccessJwt(await token(good()), cfg, fetcher);
    await verifyAccessJwt(await token(good()), cfg, fetcher);
    expect(fetches).toBe(1);
  });

  it("refetches keys for an unknown kid (rotation)", async () => {
    await verifyAccessJwt(await token(good()), cfg, fetcher);
    await expect(verifyAccessJwt(await token(good(), { kid: "k2" }), cfg, fetcher)).rejects.toThrow(/unknown key/);
    expect(fetches).toBe(2);
  });

  const cases: [string, () => Promise<string>, RegExp][] = [
    ["wrong signature", () => token(good(), { key: otherPair.privateKey }), /signature/],
    ["expired", () => token({ ...good(), exp: now() - 3600 }), /expired/],
    ["not yet valid", () => token({ ...good(), nbf: now() + 3600 }), /not yet/],
    ["wrong audience", () => token({ ...good(), aud: ["other-app"] }), /another Access application/],
    ["wrong issuer", () => token({ ...good(), iss: "https://evil.cloudflareaccess.com" }), /issuer/],
    ["service token (no email)", () => token({ ...good(), email: undefined, common_name: "svc" }), /email/],
    ["alg none", () => token(good(), { alg: "none" }), /algorithm/],
  ];
  for (const [name, make, re] of cases) {
    it(`rejects: ${name}`, async () => {
      await expect(verifyAccessJwt(await make(), cfg, fetcher)).rejects.toThrow(re);
    });
  }

  it("rejects garbage", async () => {
    await expect(verifyAccessJwt("abc", cfg, fetcher)).rejects.toBeInstanceOf(AccessError);
    await expect(verifyAccessJwt("a.b.c", cfg, fetcher)).rejects.toBeInstanceOf(AccessError);
  });

  it("accepts aud as a string and one of several configured audiences", async () => {
    const id = await verifyAccessJwt(await token({ ...good(), aud: AUD }), { teamDomain: TEAM, audiences: ["x", AUD] }, fetcher);
    expect(id.sub).toBe("u1");
  });
});

describe("helpers", () => {
  it("normalizes the team domain", () => {
    expect(normalizeTeamDomain("myteam.cloudflareaccess.com/")).toBe(TEAM);
    expect(normalizeTeamDomain(TEAM)).toBe(TEAM);
  });
  it("reads the token from header or cookie", () => {
    expect(accessTokenFrom(new Request("https://x/", { headers: { "Cf-Access-Jwt-Assertion": "h.t.s" } }))).toBe("h.t.s");
    expect(accessTokenFrom(new Request("https://x/", { headers: { Cookie: "a=1; CF_Authorization=c.t.s" } }))).toBe("c.t.s");
    expect(accessTokenFrom(new Request("https://x/"))).toBeNull();
  });
});
