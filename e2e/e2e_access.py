"""End-to-end test of AUTH_MODE=access: a fake Cloudflare Access signs JWTs, the Worker verifies them.

    cd worker && npx wrangler dev --port 8787 --var AUTH_MODE:access \
        --var ACCESS_TEAM_DOMAIN:http://127.0.0.1:8790 --var ACCESS_AUD:test-aud \
        --var ALLOWED_EMAILS:alice@example.com
    python e2e/e2e_access.py

Real Access puts the JWT into the Cf-Access-Jwt-Assertion header after the login; this test sets
that header itself. The RSA signing is plain Python (no extra packages).
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import http.server
import json
import os
import random
import sys
import threading
import time
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import e2e  # noqa: E402
from e2e import HUB, AgentProc, Browser, Mcp, check, results, text_of, wait_for  # noqa: E402

TEAM = "http://127.0.0.1:8790"
AUD = "test-aud"


# -- minimal RSA (RS256) -----------------------------------------------------------------------------
def _is_probable_prime(n: int, rng: random.Random) -> bool:
    if n < 2:
        return False
    for p in (2, 3, 5, 7, 11, 13, 17, 19, 23, 29):
        if n % p == 0:
            return n == p
    d, r = n - 1, 0
    while d % 2 == 0:
        d //= 2
        r += 1
    for _ in range(32):
        x = pow(rng.randrange(2, n - 2), d, n)
        if x in (1, n - 1):
            continue
        for _ in range(r - 1):
            x = pow(x, 2, n)
            if x == n - 1:
                break
        else:
            return False
    return True


def _prime(bits: int, rng: random.Random) -> int:
    while True:
        c = rng.getrandbits(bits) | (1 << (bits - 1)) | 1
        if _is_probable_prime(c, rng):
            return c


class RsaKey:
    def __init__(self, kid: str, seed: int):
        rng = random.Random(seed)
        e = 65537
        while True:
            p, q = _prime(1024, rng), _prime(1024, rng)
            phi = (p - 1) * (q - 1)
            if p != q and phi % e:
                break
        self.n, self.e, self.d, self.kid = p * q, e, pow(e, -1, phi), kid

    def jwk(self) -> dict:
        def b(i: int) -> str:
            return base64.urlsafe_b64encode(i.to_bytes((i.bit_length() + 7) // 8, "big")).rstrip(b"=").decode()

        return {"kty": "RSA", "kid": self.kid, "alg": "RS256", "use": "sig", "n": b(self.n), "e": b(self.e)}

    def sign(self, msg: bytes) -> bytes:
        digest_info = bytes.fromhex("3031300d060960864801650304020105000420") + hashlib.sha256(msg).digest()
        k = (self.n.bit_length() + 7) // 8
        em = b"\x00\x01" + b"\xff" * (k - len(digest_info) - 3) + b"\x00" + digest_info
        return pow(int.from_bytes(em, "big"), self.d, self.n).to_bytes(k, "big")


def b64u(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def jwt(key: RsaKey, **claims) -> str:
    now = int(time.time())
    payload = {"iss": TEAM, "aud": [AUD], "sub": "u-1", "iat": now, "exp": now + 600, **claims}
    payload = {k: v for k, v in payload.items() if v is not None}
    h = b64u(json.dumps({"alg": "RS256", "kid": key.kid, "typ": "JWT"}).encode())
    p = b64u(json.dumps(payload).encode())
    return f"{h}.{p}.{b64u(key.sign(f'{h}.{p}'.encode()))}"


KEY = RsaKey("k1", 1)
OTHER = RsaKey("k1", 2)  # same kid, different key: signature must fail


class FakeAccess(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        if self.path == "/cdn-cgi/access/certs":
            data = json.dumps({"keys": [KEY.jwk()]}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        else:
            self.send_response(404)
            self.end_headers()


class AccessMcp(Mcp):
    """MCP client that sends the Access JWT the way Cloudflare Access forwards it."""

    def __init__(self, token: str):
        super().__init__("")
        self.jwt = token

    def rpc(self, method, params=None):
        import urllib.error
        import urllib.request

        payload = {"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}}
        req = urllib.request.Request(HUB + "/mcp", data=json.dumps(payload).encode(), method="POST", headers={
            "Cf-Access-Jwt-Assertion": self.jwt, "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream", "MCP-Protocol-Version": "2025-06-18",
        })
        try:
            resp = e2e.OPENER.open(req, timeout=60)
        except urllib.error.HTTPError as err:
            return {"http_error": err.code, "body": err.read().decode(errors="replace")}
        raw = resp.read().decode()
        for line in raw.splitlines():
            if line.startswith("data:"):
                return json.loads(line[5:])
        return json.loads(raw)


def main() -> int:
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 8790), FakeAccess)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    loop = asyncio.new_event_loop()
    threading.Thread(target=loop.run_forever, daemon=True).start()
    from benchlink_agent.sim.fake_rigol import FakeRigol

    sim = FakeRigol(seed=3)
    sim_port = asyncio.run_coroutine_threadsafe(sim.start(), loop).result()

    alice = jwt(KEY, email="alice@example.com")
    hdr = {"Cf-Access-Jwt-Assertion": alice, "Origin": HUB}

    # MCP
    r = AccessMcp(alice).rpc("tools/list")
    tools = {t["name"] for t in r.get("result", {}).get("tools", [])}
    check("MCP with a valid Access JWT works", tools == {"list_devices", "describe_device", "call", "scpi", "emergency_stop", "get_audit_log", "get_telemetry", "get_events"}, str(r)[:200])
    bad = {
        "no token": "",
        "wrong signature": jwt(OTHER, email="alice@example.com"),
        "expired": jwt(KEY, email="alice@example.com", exp=int(time.time()) - 3600),
        "other application (aud)": jwt(KEY, email="alice@example.com", aud=["other-aud"]),
        "other team (iss)": jwt(KEY, email="alice@example.com", iss="https://evil.cloudflareaccess.com"),
        "service token (no email)": jwt(KEY, email=None, common_name="svc"),
        "email not in ALLOWED_EMAILS": jwt(KEY, email="mallory@example.com"),
    }
    for name, tok in bad.items():
        r = AccessMcp(tok).rpc("tools/list")
        check(f"MCP refused: {name}", r.get("http_error") == 401, str(r)[:160])
    b = Browser()
    st, _, body = b.request("GET", HUB + "/mcp", headers={"Cf-Access-Jwt-Assertion": jwt(KEY, email="ALICE@example.com")})
    check("email match is case-insensitive", st != 401, str(st))

    # OAuth endpoints are Access's job in this mode
    for path in ("/authorize", "/register", "/token", "/.well-known/oauth-authorization-server", "/callback"):
        st, _, _ = b.request("GET", HUB + path, headers={"Cf-Access-Jwt-Assertion": alice})
        check(f"{path} not served by the Worker", st == 404, str(st))

    # Dashboard
    st, h, body = b.request("GET", HUB + "/", headers={"Cf-Access-Jwt-Assertion": alice})
    check("dashboard with Access JWT opens the app", st == 302 and h.get("Location") == "/app/devices", str(st))
    st, _, body = b.request("GET", HUB + "/app/devices", headers={"Cf-Access-Jwt-Assertion": alice})
    check("the app is served with the Access JWT", st == 200 and "/app/assets/" in body.decode())
    st, _, body = b.request("GET", HUB + "/", headers={"Cf-Access-Jwt-Assertion": bad["wrong signature"]})
    check("dashboard refuses a bad JWT", st == 403)
    st, _, body = b.request("GET", HUB + "/", headers={"Cookie": f"CF_Authorization={alice}"})
    check("dashboard also accepts the CF_Authorization cookie", st == 302)
    me = json.loads(b.request("GET", HUB + "/dashboard/api/me", headers={"Cf-Access-Jwt-Assertion": alice})[2])
    csrf = me.get("csrf", "")
    check("the app's session API names the Access user", me.get("login") == "alice@example.com" and me.get("auth_mode") == "access", str(me))
    jh = dict(hdr, **{"Content-Type": "application/json", "X-CSRF-Token": csrf})
    b.request("POST", HUB + "/dashboard/api/device/mho934/delete", "{}", jh)  # left over from an earlier run
    st, _, body = b.request("POST", HUB + "/dashboard/api/devices", json.dumps({"device_id": "mho934"}), jh)
    new_key = json.loads(body).get("key", "") if st == 200 else ""
    check("dashboard: add device and get key", len(new_key) > 20, body[:200].decode())
    st, _, body = b.request("POST", HUB + "/dashboard/api/device/mho934/keys", "{}", dict(jh, **{"X-CSRF-Token": "wrong"}))
    check("dashboard: CSRF still required", st == 403)
    st, h, _ = b.request("POST", HUB + "/logout", {"csrf": csrf}, hdr)
    check("logout goes to the Access logout", st == 302 and h.get("Location") == "/cdn-cgi/access/logout")

    # Device: no Access JWT, own key
    agent = AgentProc(new_key, sim_port)
    agent.start()
    mcp = AccessMcp(alice)
    t = wait_for(lambda: any(d["id"] == "mho934" and d["online"] for d in json.loads(text_of(mcp.tool("list_devices")))), 20)
    check("device connects without Access (own key)", t is not None, agent.log()[-400:] if t is None else "")
    r = mcp.tool("scpi", device_id="mho934", command="*IDN?")
    check("scpi *IDN? through Access mode", "MHO934" in text_of(r))
    audit = json.loads(text_of(mcp.tool("get_audit_log", device_id="mho934", limit=5)))
    check("audit log records the Access email", audit and audit[0]["caller"] == "alice@example.com", str(audit[:1]))
    agent.stop()

    failed = [x for x in results if not x[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
