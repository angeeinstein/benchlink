"""End-to-end test: Worker (wrangler dev) + benchlink-agent + simulated Rigol + fake GitHub.

Covers the acceptance list in BRIEF.md section 6 as far as possible without the real scope and
without claude.ai:

    cd worker && npx wrangler d1 migrations apply benchlink --local
    cd worker && npx wrangler dev           # with .dev.vars from e2e/dev.vars.e2e
    python e2e/e2e.py                       # from the repo root, with the agent's venv

The fake GitHub runs on 127.0.0.1:8790; .dev.vars must point GITHUB_OAUTH_BASE/GITHUB_API_BASE at it
and allow the logins 'alice' (and must not allow 'mallory').
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import html
import http.server
import json
import os
import re
import secrets
import signal
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "agent"))

from benchlink_agent.sim.fake_rigol import FakeRigol  # noqa: E402

HUB = os.environ.get("BENCHLINK_HUB", "http://localhost:8787")
FAKE_GH_PORT = int(os.environ.get("BENCHLINK_FAKE_GH_PORT", "8790"))
CLIENT_REDIRECT = "http://localhost:9999/cb"
AGENT_PY = os.environ.get("AGENT_PYTHON", os.path.join(ROOT, "agent", ".venv", "bin", "python"))

results: list[tuple[str, bool, str]] = []


def check(name: str, cond: bool, detail: str = "") -> bool:
    results.append((name, bool(cond), detail))
    print(f"[{'PASS' if cond else 'FAIL'}] {name}{(' - ' + detail) if detail else ''}", flush=True)
    return bool(cond)


# -- fake GitHub ---------------------------------------------------------------------------------
class FakeGitHub(http.server.BaseHTTPRequestHandler):
    next_login = "alice"

    def log_message(self, *a):
        pass

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        if u.path == "/login/oauth/authorize":
            redirect = q["redirect_uri"][0]
            code = "code-" + FakeGitHub.next_login
            loc = redirect + ("&" if "?" in redirect else "?") + urllib.parse.urlencode({"code": code, "state": q["state"][0]})
            self.send_response(302)
            self.send_header("Location", loc)
            self.end_headers()
        elif u.path == "/api/user":
            tok = self.headers.get("Authorization", "").split()[-1]
            login = tok.removeprefix("tok-")
            self._json({"login": login, "name": login.title()})
        else:
            self.send_response(404)
            self.end_headers()

    def do_POST(self):
        n = int(self.headers.get("Content-Length", 0))
        body = urllib.parse.parse_qs(self.rfile.read(n).decode())
        if self.path == "/login/oauth/access_token":
            assert body["client_id"][0] == "test-client-id"
            assert body["client_secret"][0] == "test-client-secret"
            self._json({"access_token": "tok-" + body["code"][0].removeprefix("code-"), "token_type": "bearer"})
        else:
            self.send_response(404)
            self.end_headers()

    def _json(self, obj):
        data = json.dumps(obj).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


# -- tiny browser ----------------------------------------------------------------------------------
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect)


class Browser:
    def __init__(self):
        self.cookies: dict[str, dict[str, str]] = {}

    def request(self, method, url, data=None, headers=None):
        host = urllib.parse.urlparse(url).netloc
        h = dict(headers or {})
        jar = self.cookies.get(host, {})
        if jar:
            h["Cookie"] = "; ".join(f"{k}={v}" for k, v in jar.items())
        body = None
        if isinstance(data, dict):
            body = urllib.parse.urlencode(data).encode()
            h.setdefault("Content-Type", "application/x-www-form-urlencoded")
        elif isinstance(data, (bytes, str)):
            body = data.encode() if isinstance(data, str) else data
        req = urllib.request.Request(url, data=body, method=method, headers=h)
        try:
            resp = OPENER.open(req, timeout=60)
        except urllib.error.HTTPError as e:
            resp = e
        for sc in resp.headers.get_all("Set-Cookie") or []:
            name, _, rest = sc.partition("=")
            value = rest.split(";", 1)[0]
            if "Max-Age=0" in sc or value == "":
                self.cookies.setdefault(host, {}).pop(name, None)
            else:
                self.cookies.setdefault(host, {})[name] = value
        return resp.status, resp.headers, resp.read()

    def follow(self, method, url, data=None, headers=None, stop_at=None, max_hops=10):
        for _ in range(max_hops):
            status, hdrs, body = self.request(method, url, data, headers)
            if status in (301, 302, 303, 307) and hdrs.get("Location"):
                url = urllib.parse.urljoin(url, hdrs["Location"])
                if stop_at and url.startswith(stop_at):
                    return status, url, body
                method, data, headers = "GET", None, None
                continue
            return status, url, body
        raise RuntimeError("too many redirects")


# -- dashboard helpers -----------------------------------------------------------------------------
def dashboard_login(b: Browser, login: str) -> str:
    FakeGitHub.next_login = login
    status, url, body = b.follow("GET", HUB + "/login")
    return body.decode()


def csrf_of(b: Browser) -> str:
    """The CSRF token of a logged-in dashboard session ("" when not logged in)."""
    st, _, body = b.request("GET", HUB + "/dashboard/api/me")
    return json.loads(body).get("csrf", "") if st == 200 else ""


def jpost(b: Browser, path: str, csrf: str, body: dict | None = None, headers: dict | None = None) -> tuple[int, dict]:
    """A JSON post of the dashboard app (session cookie, same origin, CSRF header)."""
    h = dict({"Content-Type": "application/json", "Origin": HUB, "X-CSRF-Token": csrf}, **(headers or {}))
    st, _, raw = b.request("POST", HUB + path, json.dumps(body or {}), h)
    try:
        return st, json.loads(raw)
    except ValueError:
        return st, {"raw": raw.decode(errors="replace")}


def add_device(b: Browser, csrf: str, device_id: str, label: str = "") -> str:
    """Adds a device in the dashboard and returns its first key."""
    st, r = jpost(b, "/dashboard/api/devices", csrf, {"device_id": device_id, "label": label})
    if st != 200:
        raise RuntimeError(f"adding {device_id}: {st} {r}")
    return r["key"]


def delete_device(b: Browser, csrf: str, device_id: str) -> int:
    return jpost(b, f"/dashboard/api/device/{device_id}/delete", csrf)[0]


def device_detail(b: Browser, device_id: str) -> dict:
    return json.loads(b.request("GET", f"{HUB}/dashboard/api/device/{device_id}")[2])


# -- MCP client ------------------------------------------------------------------------------------
class Mcp:
    def __init__(self, token: str):
        self.token = token
        self.n = 0

    def rpc(self, method, params=None):
        rid = secrets.randbelow(10**9)
        payload = {"jsonrpc": "2.0", "id": rid, "method": method, "params": params or {}}
        req = urllib.request.Request(
            HUB + "/mcp",
            data=json.dumps(payload).encode(),
            method="POST",
            headers={
                "Authorization": f"Bearer {self.token}",
                "Content-Type": "application/json",
                "Accept": "application/json, text/event-stream",
                "MCP-Protocol-Version": "2025-06-18",
            },
        )
        try:
            resp = OPENER.open(req, timeout=120)
        except urllib.error.HTTPError as e:
            return {"http_error": e.code, "body": e.read().decode(errors="replace")}
        raw = resp.read().decode()
        if "text/event-stream" in resp.headers.get("Content-Type", ""):
            for line in raw.splitlines():
                if line.startswith("data:"):
                    msg = json.loads(line[5:].strip())
                    if msg.get("id") == rid:
                        return msg
            raise RuntimeError(f"no response in SSE stream: {raw[:300]}")
        return json.loads(raw)

    def tool(self, name, **args):
        r = self.rpc("tools/call", {"name": name, "arguments": args})
        if "result" not in r:
            raise RuntimeError(f"tools/call {name} failed: {r}")
        return r["result"]


def text_of(result) -> str:
    return "\n".join(c.get("text", "") for c in result["content"] if c["type"] == "text")


def mcp_oauth(b: Browser, login: str) -> str | None:
    """Full OAuth 2.1 flow as an MCP client: register, PKCE authorize, consent, GitHub, token."""
    FakeGitHub.next_login = login
    status, hdrs, body = b.request("POST", HUB + "/register", json.dumps({
        "client_name": "e2e test client", "redirect_uris": [CLIENT_REDIRECT],
        "token_endpoint_auth_method": "none", "grant_types": ["authorization_code", "refresh_token"], "response_types": ["code"],
    }), {"Content-Type": "application/json"})
    client = json.loads(body)
    verifier = secrets.token_urlsafe(48)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    q = urllib.parse.urlencode({
        "response_type": "code", "client_id": client["client_id"], "redirect_uri": CLIENT_REDIRECT,
        "code_challenge": challenge, "code_challenge_method": "S256", "state": "xyz", "scope": "benchlink",
        "resource": HUB + "/mcp",
    })
    status, url, body = b.follow("GET", HUB + "/authorize?" + q, stop_at=CLIENT_REDIRECT)
    if not url.startswith(CLIENT_REDIRECT):
        page = body.decode()
        m = re.search(r'name="handle" value="([^"]+)"', page)
        if not m:
            print("consent page missing:", status, page[:300])
            return None
        status, url, body = b.follow("POST", HUB + "/authorize", {"handle": html.unescape(m.group(1)), "decision": "approve"}, stop_at=CLIENT_REDIRECT)
    if not url.startswith(CLIENT_REDIRECT):
        return None
    params = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)
    if "code" not in params:
        return None
    status, hdrs, body = b.request("POST", HUB + "/token", {
        "grant_type": "authorization_code", "code": params["code"][0], "redirect_uri": CLIENT_REDIRECT,
        "client_id": client["client_id"], "code_verifier": verifier, "resource": HUB + "/mcp",
    })
    tok = json.loads(body)
    return tok.get("access_token")


# -- agent process -----------------------------------------------------------------------------------
class AgentProc:
    def __init__(self, key: str, sim_port: int, device_id="mho934", extra_device=""):
        self.dir = tempfile.mkdtemp(prefix="benchlink-e2e-")
        self.cfg = os.path.join(self.dir, "agent.toml")
        ws = HUB.replace("http://", "ws://").replace("https://", "wss://")
        with open(self.cfg, "w") as f:
            f.write(f'[hub]\nurl = "{ws}"\n[logging]\nfile = "{self.dir}/agent.log"\nlevel = "INFO"\n'
                    f'[[device]]\nid = "{device_id}"\ndriver = "rigol_mho"\nkey = "{key}"\nhost = "127.0.0.1"\nport = {sim_port}\n' + extra_device)
        self.proc = None

    def start(self):
        env = dict(os.environ, PYTHONPATH=os.path.join(ROOT, "agent"), NO_PROXY="localhost,127.0.0.1")
        self.proc = subprocess.Popen([AGENT_PY, "-m", "benchlink_agent", "-c", self.cfg], env=env,
                                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def log(self) -> str:
        try:
            return open(os.path.join(self.dir, "agent.log")).read()
        except OSError:
            return ""

    def stop(self, sig=signal.SIGTERM):
        if self.proc and self.proc.poll() is None:
            self.proc.send_signal(sig)
            try:
                self.proc.wait(10)
            except subprocess.TimeoutExpired:
                self.proc.kill()


def wait_for(cond, timeout, interval=0.5):
    t0 = time.time()
    while time.time() - t0 < timeout:
        try:
            if cond():
                return time.time() - t0
        except Exception:
            pass
        time.sleep(interval)
    return None


def device(m: Mcp, did="mho934"):
    devs = json.loads(text_of(m.tool("list_devices")))
    return next((d for d in devs if d["id"] == did), None)


class PsuAgent(AgentProc):
    """Agent with a simulated power supply (driver sim_psu) and, with latch_key, a second one that lets
    AI agents release a STOP (psu-latch)."""

    def __init__(self, key: str, latch_key: str = "", charger_key: str = ""):
        super().__init__(key, 0)
        ws = HUB.replace("http://", "ws://").replace("https://", "wss://")
        with open(self.cfg, "w") as f:
            f.write(f'[hub]\nurl = "{ws}"\n[logging]\nfile = "{self.dir}/agent.log"\nlevel = "INFO"\n'
                    f'[[device]]\nid = "psu-sim"\ndriver = "sim_psu"\nkey = "{key}"\n'
                    f'[device.options]\nv_limit = 25\ni_limit = 5\nload_ohm = 10\nnoise = 0\ntelemetry_period_s = 0.5\n'
                    + (f'[[device]]\nid = "psu-latch"\ndriver = "sim_psu"\nkey = "{latch_key}"\n[device.options]\nstop_latch = true\n[[device]]\nid = "charger-sim"\ndriver = "sim_charger"\nkey = "{charger_key}"\n' if latch_key else ''))


def psu_check(admin: "Browser", csrf: str, mcp: "Mcp") -> None:
    key = add_device(admin, csrf, "psu-sim", "simulated supply")
    agent = PsuAgent(key, add_device(admin, csrf, "psu-latch", "supply with a latched STOP"), add_device(admin, csrf, "charger-sim"))
    agent.start()
    try:
        check("psu: simulated supply connects", wait_for(lambda: (device(mcp, "psu-sim") or {}).get("online"), 20) is not None, agent.log()[-500:])
        desc = json.loads(text_of(mcp.tool("describe_device", device_id="psu-sim")))
        acc = {a["name"]: a.get("access", "normal") for a in desc["actions"]}
        check("psu: describe_device shows access levels, traits and channels",
              acc.get("set_limits") == "explicit" and acc.get("reset_protection") == "dashboard" and acc.get("calibrate") == "none"
              and "power_output/1" in desc.get("traits", []) and any(c["name"] == "out1.v" and c.get("unit") == "V" for c in desc.get("telemetry_channels", [])),
              str(acc))

        call = lambda action, **kw: mcp.tool("call", device_id="psu-sim", action=action, **kw)  # noqa: E731
        # many actions: first a short list, the schemas on request
        full = mcp.tool("describe_device", device_id="charger-sim")
        short = json.loads(text_of(full))
        start = next(a for a in short["actions"] if a["name"] == "start_charge")
        check("describe: a device with many actions answers with names, descriptions and argument names",
              len(short["actions"]) > 20 and start.get("args") == "battery_id*, current_a, storage" and start.get("access") == "explicit" and start.get("check_action") == "check_charge"
              and not any("input_schema" in a for a in short["actions"]) and "actions: [" in short["notes"][0], str(start))
        some = json.loads(text_of(mcp.tool("describe_device", device_id="charger-sim", actions=["start_charge", "no_such"])))
        check("describe: ...and with the full schemas of those asked for",
              [a["name"] for a in some["actions"]] == ["start_charge"] and "battery_id" in some["actions"][0]["input_schema"]["properties"] and some["unknown_actions"] == ["no_such"] and "start_charge" in some["available"],
              str(some)[:300])
        sim = json.loads(text_of(mcp.tool("describe_device", device_id="psu-sim", actions=["set_link"])))["actions"]
        check("describe: actions for testing are only named, and described when asked for",
              "set_link" not in acc and any("everyday use: set_link." in n for n in desc["notes"]) and sim[0]["advanced"] is True and "answers" in sim[0]["input_schema"]["properties"],
              str(desc["notes"]))
        everything = text_of(mcp.tool("describe_device", device_id="charger-sim", actions=[a["name"] for a in short["actions"]]))
        check("describe: ...the first answer is much shorter", len(text_of(full)) < 0.6 * len(everything), f"{len(text_of(full))} instead of {len(everything)} characters")
        r = call("set_output", args={"voltage_v": 12, "current_a": 2, "enabled": True})
        out = json.loads(text_of(r))["outputs"][0] if not r.get("isError") else {}
        check("psu: Claude sets 12 V (normal)", out.get("v_meas") == 12 and out.get("mode") == "CV", text_of(r)[:200])
        r = call("set_output", args={"voltage_v": 30})
        check("psu: 30 V above the 25 V hard limit is refused by the device", r.get("isError") and "hard limit" in text_of(r), text_of(r)[:200])
        ev = json.loads(text_of(mcp.tool("get_events", device_id="psu-sim", level="warning")))
        check("psu: the refusal is a warning event (get_events)", ev and ev[0]["name"] == "setpoint_refused" and ev[0]["level"] == "warning", str(ev)[:200])

        r = call("set_limits", args={"v_max": 40})
        check("psu: set_limits (explicit) without confirm is refused by the hub", r.get("isError") and "confirm: true" in text_of(r), text_of(r)[:200])
        r = call("set_limits", args={"v_max": 40}, confirm=True)
        check("psu: set_limits with confirm: true works", not r.get("isError") and json.loads(text_of(r))["v_max"] == 40, text_of(r)[:200])
        audit = json.loads(text_of(mcp.tool("get_audit_log", device_id="psu-sim", limit=2)))
        check("psu: the audit log marks the confirmed call", audit[0]["tool"] == "call+confirm", str(audit[0]))
        r = call("reset_protection")
        check("psu: reset_protection (dashboard) is refused for Claude", r.get("isError") and "dashboard" in text_of(r), text_of(r)[:200])
        r = call("reset_protection", confirm=True)
        check("psu: ...even with confirm: true", r.get("isError") and "dashboard" in text_of(r))
        r = call("calibrate")
        check("psu: calibrate (none) is refused", r.get("isError") and "access: none" in text_of(r))
        r = call("emergency_stop", args={})
        check("psu: emergency_stop is never protected", not r.get("isError"), text_of(r)[:200])
        call("set_link", args={"answers": False})
        r = mcp.tool("emergency_stop", device_id="psu-sim")
        check("psu: a stop that the supply does not confirm is an error for AI agents", r.get("isError") and "not known" in text_of(r), text_of(r)[:200])
        _, body = jpost(admin, "/dashboard/api/estop", csrf, {"device_id": "psu-sim"})
        check("psu: ...and for the dashboard", "not known" in str(body) and "'ok': True" not in str(body.get("results", body)), str(body)[:300])
        call("set_link", args={"answers": True})

        api_h = {"Content-Type": "application/json", "X-CSRF-Token": csrf, "Origin": HUB}
        dash = lambda action, args=None, **kw: json.loads(admin.request("POST", HUB + "/dashboard/api/call", json.dumps({"device_id": "psu-sim", "action": action, "args": args or {}, **kw}), api_h)[2])  # noqa: E731
        check("psu: dashboard may run reset_protection", dash("reset_protection")["ok"])
        # a person in the dashboard has everything the device offers (DEVICE_MODEL.md section 4); the
        # dashboard page itself still asks before an action marked confirm
        check("psu: dashboard runs set_limits without the AI agents' confirmation", dash("set_limits", {"v_max": 25})["ok"])
        check("psu: calibrate refused in the dashboard as well", "access: none" in (dash("calibrate").get("error") or ""))

        # telemetry: 0.5 s sampling, batches every telemetry_interval_s (5 s)
        call("set_output", args={"voltage_v": 10, "current_a": 2, "enabled": True})
        def tele_ok():
            t = json.loads(text_of(mcp.tool("get_telemetry", device_id="psu-sim", minutes=1, channels=["out1.v", "out1.i"])))
            v = t["channels"]["out1.v"]
            return t if v["n"] >= 3 and v.get("unit") == "V" and t["latest"]["values"]["out1.v"] == 10 else None
        t = wait_for(tele_ok, 20)
        tele = tele_ok() if t is not None else {}
        check("psu: get_telemetry returns voltage samples with unit and latest values", t is not None, str(tele)[:300])
        if tele:
            check("psu: current follows the load (10 V / 10 ohm = 1 A)", tele["latest"]["values"]["out1.i"] == 1)
        r = json.loads(text_of(mcp.tool("get_telemetry", device_id="psu-sim", minutes=1, max_points=2)))
        check("psu: get_telemetry buckets min/max/mean above max_points", "v_min" in r["channels"]["out1.v"] and len(r["channels"]["out1.v"]["v_max"]) == 2, str(r)[:300])
        st, _, body = admin.request("GET", HUB + "/dashboard/api/telemetry/psu-sim?minutes=5")
        d1 = json.loads(body) if st == 200 else {}
        n_all = d1.get("channels", {}).get("out1.v", {}).get("n", 0)
        last_ms = __import__("datetime").datetime.fromisoformat(d1["latest"]["t"].replace("Z", "+00:00")).timestamp() * 1000 if d1.get("latest") else 0
        st, _, body = admin.request("GET", HUB + f"/dashboard/api/telemetry/psu-sim?minutes=5&since_ms={int(last_ms)}")
        n_new = json.loads(body).get("channels", {}).get("out1.v", {}).get("n", 0) if st == 200 else 99
        check("psu: dashboard telemetry API, incremental with since_ms", n_all >= 3 and n_new < n_all, f"{n_all} then {n_new}")
        st, hdrs, body = admin.request("GET", HUB + "/dashboard/api/telemetry/psu-sim/csv?minutes=5")
        lines = body.decode().splitlines() if st == 200 else []
        check("psu: telemetry as CSV: one row per sample, a column per channel, as a download",
              st == 200 and lines and lines[0].startswith("time,unix_ms,out1.v,out1.i") and len(lines) - 1 >= n_all
              and "attachment" in (hdrs.get("Content-Disposition") or ""), f"{st} {lines[:2]}")
        st, _, _ = Browser().request("GET", HUB + "/dashboard/api/telemetry/psu-sim/csv")
        check("psu: the CSV needs a login", st == 401, str(st))
        # read in pages of one stored row; longer than max_samples: the newest kept, the last line says so
        st, hdrs, body = admin.request("GET", HUB + "/dashboard/api/telemetry/psu-sim/csv?minutes=5&page_rows=1&max_samples=2")
        small = body.decode().splitlines() if st == 200 else []
        check("psu: a CSV over its limit keeps the newest samples and says what it left out",
              len(small) == 4 and small[0] == lines[0] and small[-1].startswith("# truncated: the oldest ") and hdrs.get("X-Benchlink-Truncated"),
              str(small)[:300])
        # skipped samples over several pages, and a window with no samples: the download still ends
        st, _, body = admin.request("GET", HUB + "/dashboard/api/telemetry/psu-sim/csv?minutes=5&page_rows=1&max_samples=1")
        one = body.decode().splitlines() if st == 200 else []
        check("psu: a CSV whose first pages are all left out still comes, with the newest sample", len(one) == 3 and one[-1].startswith("# truncated"), str(one)[:300])
        st, _, body = admin.request("GET", HUB + "/dashboard/api/telemetry/nosuch-x/csv")
        check("psu: an unknown device has no CSV", st == 404, str(st))
        st, _, body = admin.request("GET", HUB + "/dashboard/api/telemetry/mho934/csv?minutes=5")
        check("a device without telemetry gives a CSV with only its header (the download ends)", st == 200 and body.decode().splitlines() == ["time,unix_ms"], f"{st} {body[:200]!r}")
        st, _, body = admin.request("GET", HUB + "/dashboard/api/telemetry/psu-sim/csv?minutes=5&page_rows=1")
        paged = body.decode().splitlines() if st == 200 else []
        check("psu: the CSV read in pages of one stored row has every sample, in time order",
              len(paged) >= len(lines) and all(paged[i].split(",")[1] <= paged[i + 1].split(",")[1] for i in range(1, len(paged) - 1)), f"{len(paged)} vs {len(lines)}")

        # live values (PROTOCOL.md 3.12): while a page watches, the agent samples every 0.25 s and the
        # hub pushes each sample; without a session or with another Origin the socket is refused
        import websockets.sync.client as wsc
        live_url = HUB.replace("http", "ws") + f"/dashboard/api/device/psu-sim/live?csrf={csrf}"
        cookie = "; ".join(f"{k}={v}" for k, v in admin.cookies[urllib.parse.urlparse(HUB).netloc].items())

        def next_state(w, want, first=None, timeout: float = 6) -> dict | None:
            """The next state message that fits (or `first`, read already)."""
            if first is not None and want(first):
                return first
            end = time.time() + timeout
            while time.time() < end:
                try:
                    m = json.loads(w.recv(timeout=0.5))
                except TimeoutError:
                    continue
                if m.get("type") == "state" and want(m):
                    return m
            return None
        refused = []
        for hdrs in ({"Origin": HUB}, {"Cookie": cookie, "Origin": "https://evil.example"}):
            try:
                wsc.connect(live_url, additional_headers=hdrs, proxy=None).close()
                refused.append(False)
            except Exception:
                refused.append(True)
        check("live: the live socket needs a session and the dashboard's origin", all(refused), str(refused))
        with wsc.connect(live_url, additional_headers={"Cookie": cookie, "Origin": HUB}, proxy=None) as w:
            got, got_state, t0 = [], None, time.time()
            while time.time() - t0 < 6:
                try:
                    m = json.loads(w.recv(timeout=1))
                except TimeoutError:
                    continue
                if m.get("type") == "telemetry":
                    got.append((time.time() - t0, m))
                elif m.get("type") == "state" and got_state is None:
                    got_state = m
            late = [g for g in got if g[0] > 3]  # after the agent switched to the live rate
            check("live: a watching page gets the newest sample right away and then about 4 per second",
                  bool(got) and got[0][0] < 1.5 and len(late) >= 8 and "out1.v" in got[-1][1]["values"], f"{len(got)} samples, {len(late)} in the last 3 s")
            check("live: ...and the device's state when it opens", isinstance(state := next_state(w, lambda m: True, first=got_state), dict) and state["online"] is True and state["read_only"] is False and len(state["manifest_rev"]) == 8, str(state)[:200])
        time.sleep(1.5)
        # a page that shows no values (values=0): only the state, when it changes; the agent stays at its rate
        ons = agent.log().count("live values on")
        with wsc.connect(live_url + "&values=0", additional_headers={"Cookie": cookie, "Origin": HUB}, proxy=None) as w:
            first = next_state(w, lambda m: True)
            jpost(admin, "/dashboard/api/device/psu-sim/readonly", csrf, {"read_only": True})
            t0 = time.time()
            ro = next_state(w, lambda m: m["read_only"])
            took = time.time() - t0
            jpost(admin, "/dashboard/api/device/psu-sim/readonly", csrf, {"read_only": False})
            next_state(w, lambda m: not m["read_only"])
            check("live: a change reaches the page at once, without asking for it", bool(first) and bool(ro) and took < 1.5, f"{took:.2f} s")
            jpost(admin, "/dashboard/api/device/psu-sim/access", csrf, {"category": "*", "access": "explicit"})
            acc = next_state(w, lambda m: m["manifest_rev"] != first["manifest_rev"])
            jpost(admin, "/dashboard/api/device/psu-sim/access", csrf, {"category": "*", "access": None})
            back = next_state(w, lambda m: m["manifest_rev"] == first["manifest_rev"])
            check("live: the page learns that the device's actions changed (another choice for AI agents)", bool(acc) and bool(back))
            other = []
            t0 = time.time()
            while time.time() - t0 < 2:
                try:
                    other.append(json.loads(w.recv(timeout=0.5)).get("type"))
                except TimeoutError:
                    pass
            check("live: a page without values gets no samples and leaves the device at its rate", "telemetry" not in other and agent.log().count("live values on") == ons, str(other)[:200])
            w.send(json.dumps({"type": "watch", "values": True}))
            seen = [json.loads(w.recv(timeout=5)).get("type") for _ in range(3)]
            check("live: ...until it says that it shows them", "telemetry" in seen, str(seen))
        time.sleep(1.5)
        log = agent.log()
        check("live: the agent goes back to its normal rate when the page closes", "live values on" in log and "live values off" in log, log[-400:])

        # short circuit: alarm event, shown on the card
        call("set_load", args={"ohms": 0.1})
        t = wait_for(lambda: (device(mcp, "psu-sim") or {}).get("last_alert", {}) and device(mcp, "psu-sim")["last_alert"]["level"] == "alarm", 10)
        check("psu: short circuit trips the protection (alarm event)", t is not None, str((device(mcp, "psu-sim") or {}).get("last_alert"))[:200])
        r = call("set_output", args={"enabled": True})
        check("psu: output stays off until a person resets it", r.get("isError") and "reset_protection" in text_of(r), text_of(r)[:200])
        card = next((d for d in json.loads(admin.request("GET", HUB + "/dashboard/api/devices")[2]) if d["id"] == "psu-sim"), {})
        check("psu: the device list (home cards) has the alarm and live values",
              (card.get("last_alert") or {}).get("level") == "alarm" and "out1.v" in ((card.get("telemetry_latest") or {}).get("values") or {}), str(card)[:200])
        check("psu: a power supply has outputs, so its card gets a STOP", card.get("outputs") is True, str(card.get("outputs")))
        # set to No for AI agents: its values and events are withheld too, not only its actions
        jpost(admin, "/dashboard/api/device/psu-sim/access", csrf, {"category": "*", "access": "dashboard"})
        t, ev, listed = mcp.tool("get_telemetry", device_id="psu-sim", minutes=5), mcp.tool("get_events", device_id="psu-sim"), device(mcp, "psu-sim") or {}
        mine = next((d for d in json.loads(admin.request("GET", HUB + "/dashboard/api/devices")[2]) if d["id"] == "psu-sim"), {})
        check("psu: set to No, AI agents get no values, events or alerts of it; the dashboard still does",
              t.get("isError") and ev.get("isError") and listed.get("telemetry_latest") is None and listed.get("last_alert") is None and mine.get("telemetry_latest") and mine.get("last_alert"), f"{text_of(t)[:150]} {str(listed)[:200]}")
        jpost(admin, "/dashboard/api/device/psu-sim/access", csrf, {"category": "*", "access": None})
        t = mcp.tool("get_telemetry", device_id="psu-sim", minutes=5)
        check("psu: free again: the values are back", not t.get("isError") and "out1.v" in json.loads(text_of(t))["channels"], text_of(t)[:200])
        det = device_detail(admin, "psu-sim")
        acc = {a["name"]: a.get("access", "normal") for a in (det.get("manifest") or {}).get("actions", [])}
        check("psu: the device API (device page) has live values, traits and access levels",
              det.get("telemetry_latest") and "power_output/1" in det["manifest"].get("traits", []) and acc.get("set_limits") == "explicit" and acc.get("reset_protection") == "dashboard", str(acc)[:200])
        # a supply that lets AI agents release a STOP and reset a protection, each as an action of its own
        latch = lambda action, args=None, **kw: mcp.tool("call", device_id="psu-latch", action=action, args=args or {}, **kw)  # noqa: E731
        wait_for(lambda: (device(mcp, "psu-latch") or {}).get("online"), 20)
        latch("set_output", {"voltage_v": 5, "enabled": True})
        mcp.tool("emergency_stop", device_id="psu-latch")
        r = latch("set_output", {"enabled": True})
        check("psu: after a STOP the output stays off, and the error names the release", r.get("isError") and "release_stop" in text_of(r), text_of(r)[:200])
        # a long wait beside everything else (concurrent)
        waited: list = []
        waiter = threading.Thread(target=lambda: waited.append(call("wait_until_off", args={"timeout_s": 30}, timeout_ms=40000)))
        call("set_load", args={"ohms": 10})
        dash("reset_protection")
        call("set_output", args={"voltage_v": 5, "enabled": True})
        waiter.start()
        time.sleep(1)
        t0 = time.monotonic()
        r = call("set_output", args={"voltage_v": 6})
        took = time.monotonic() - t0
        check("psu: a long wait marked concurrent holds up no other action", not r.get("isError") and took < 5 and not waited, f"{took:.1f} s {text_of(r)[:150]}")
        call("set_output", args={"enabled": False})
        waiter.join(10)
        check("psu: ...and answers when the output goes off", bool(waited) and json.loads(text_of(waited[0])).get("off") is True, str(waited)[:200])
        r = latch("release_stop")
        check("psu: release_stop (explicit) needs confirm: true", r.get("isError") and "confirm: true" in text_of(r), text_of(r)[:200])
        r = latch("release_stop", confirm=True)
        check("psu: ...with it an AI agent releases the STOP, and the output is still off", not r.get("isError") and json.loads(text_of(r)).get("enabled") is False, text_of(r)[:200])
        # a file as a result: an AI agent gets its first lines and is told that there is more
        job = lambda action, args=None, **kw: mcp.tool("call", device_id="charger-sim", action=action, args=args or {}, **kw)  # noqa: E731
        job("start_recording", {"name": "e2e"})
        time.sleep(4)
        job("stop_recording")
        r = job("get_recording_csv", {"recording_id": "r1"})
        t = text_of(r)
        check("files: an AI agent gets name, size and first lines, and is told that it is only a part",
              t.startswith('File "e2e.csv" (text/csv, ') and "Only its beginning follows" in t and "t_s,voltage_v,current_a" in t and t.count("\n") < 40, t[:300])
        r = job("start_charge", {"battery_id": "b1"})
        check("charger: start_charge (explicit) needs confirm: true", r.get("isError") and "confirm: true" in text_of(r), text_of(r)[:200])
        # the setpoint's range follows the limit: a new manifest on the open connection
        spec = lambda: next(a for a in json.loads(text_of(mcp.tool("describe_device", device_id="psu-latch")))["actions"] if a["name"] == "set_output")  # noqa: E731
        since = lambda: json.loads(admin.request("GET", HUB + "/dashboard/api/device/psu-latch")[2])["device"]["connected_since"]  # noqa: E731
        jpost(admin, "/dashboard/api/device/psu-latch/access", csrf, {"category": "*", "access": "explicit"})
        before = since()
        latch("set_limits", {"v_max": 20}, confirm=True)
        shown = wait_for(lambda: spec()["input_schema"]["properties"]["voltage_v"]["maximum"] == 20, 5)
        got = spec()
        check("manifest: a changed range shows up without a new connection", shown is not None and since() == before, f"{got} {before} {since()}"[:300])
        check("manifest: ...and the owner's access choice is kept", got.get("access") == "explicit", str(got)[:200])
        latch("set_limits", {"v_max": 25}, confirm=True)
        jpost(admin, "/dashboard/api/device/psu-latch/access", csrf, {"category": "*", "access": None})
        latch("set_load", {"ohms": 0.1})
        latch("set_output", {"voltage_v": 5, "enabled": True})
        r = latch("reset_protection", confirm=True)
        check("psu: ...and resets a tripped protection, output off as well", not r.get("isError") and json.loads(text_of(r)).get("reset") is True and json.loads(text_of(r)).get("enabled") is False, text_of(r)[:200])
    finally:
        agent.stop()
        delete_device(admin, csrf, "psu-sim")
        delete_device(admin, csrf, "psu-latch")
        delete_device(admin, csrf, "charger-sim")


# -- main --------------------------------------------------------------------------------------------
class CameraAgent(AgentProc):
    """Agent with one simulated camera (driver camera, backend sim)."""

    def __init__(self, key: str):
        super().__init__(key, 0)
        ws = HUB.replace("http://", "ws://").replace("https://", "wss://")
        with open(self.cfg, "w") as f:
            f.write(f'[hub]\nurl = "{ws}"\n[logging]\nfile = "{self.dir}/agent.log"\nlevel = "INFO"\n'
                    f'[[device]]\nid = "cam-sim"\ndriver = "camera"\nkey = "{key}"\n[device.options]\nbackend = "sim"\n')


def instrument_check(admin: "Browser", csrf: str, mcp: "Mcp", gw: str, gw_key: str, gw2: str, gw2_key: str) -> None:
    """Instruments behind a gateway (docs/DEVICE_MODEL.md section 2): the paired device adds one with its own key."""
    dev = Browser()  # the gateway: no dashboard session
    def add(key: str, body: dict) -> tuple[int, dict]:
        st, _, b = dev.request("POST", HUB + "/device/connect/instrument", json.dumps(body), {"Content-Type": "application/json", "Authorization": "Bearer " + key})
        return st, (json.loads(b) if b.startswith(b"{") else {})
    def remove(key: str, iid: str) -> int:
        return dev.request("DELETE", HUB + "/device/connect/instrument/" + iid, None, {"Authorization": "Bearer " + key})[0]
    cards = lambda: {d["id"]: d for d in json.loads(admin.request("GET", HUB + "/dashboard/api/devices")[2])}  # noqa: E731
    check("instrument: without the gateway's key nothing is added", add("x" * 43, {"name": "rd6024"})[0] == 401 and add(gw_key, {})[0] == 400)
    st, r = add(gw_key, {"name": "E2E RD6024", "label": "Riden RD6024, Modbus RTU"})
    iid, ikey = r.get("device_id", ""), r.get("key", "")
    if not check("instrument: the gateway adds it, with its own id and key", st == 200 and iid == "e2e-rd6024" and len(ikey) == 43 and r.get("gateway_id") == gw, str(r)[:200]):
        return
    try:
        c = cards().get(iid) or {}
        check("instrument: the dashboard lists it with its gateway and label", c.get("gateway_id") == gw and c.get("label") == "Riden RD6024, Modbus RTU", str(c)[:200])
        listed = device(mcp, iid) or {}
        check("instrument: list_devices says which gateway it is behind", listed.get("gateway_id") == gw, str(listed)[:200])
        check("instrument: an instrument cannot add instruments", add(ikey, {"name": "nested"})[0] == 403)
        check("instrument: Activity records that the gateway added it", any(a["action"] == "add_instrument" and a["caller"] == f"device:{gw}"
              for a in json.loads(admin.request("GET", HUB + "/dashboard/api/activity?device=" + iid)[2]).get("audit", [])))
        check("instrument: only its own gateway removes it (403), a device that is gone is 404",
              remove(ikey, iid) == 403 and remove(gw_key, gw) == 403 and remove(gw2_key, iid) == 403 and remove(gw_key, "no-such-device") == 404)
        check("instrument: the gateway removes it", remove(gw_key, iid) == 200 and iid not in cards())
        # the phone paired again: the new identity takes over the instruments whose keys it holds
        st, r = add(gw_key, {"name": "E2E RD6024"})
        iid, ikey = r.get("device_id", ""), r.get("key", "")
        adopt = lambda key, body: dev.request("POST", HUB + "/device/connect/instrument/adopt", json.dumps(body), {"Content-Type": "application/json", "Authorization": "Bearer " + key})[0]  # noqa: E731
        check("instrument: a new gateway takes it over only with the instrument's key",
              adopt(gw2_key, {"key": "x" * 43}) == 400 and adopt(gw2_key, {"key": gw2_key}) == 400 and adopt(gw2_key, {"key": ikey}) == 200
              and (cards().get(iid) or {}).get("gateway_id") == gw2)
        delete_device(admin, csrf, gw)
        check("instrument: deleting the old gateway keeps what the new one took over", iid in cards() and gw not in cards())
        delete_device(admin, csrf, gw2)
        check("instrument: deleting the gateway deletes its instruments", st == 200 and iid not in cards() and gw2 not in cards(), str(r)[:200])
    finally:
        delete_device(admin, csrf, iid)


def pc_pairing_check(admin: "Browser", csrf: str, mcp: "Mcp") -> None:
    """The PC agent pairs with a link (benchlink-agent pair) and adds an instrument behind itself
    (benchlink-agent add); both connect, the instrument with the PC as its gateway (DEVICE_MODEL.md 6)."""
    _, r = jpost(admin, "/dashboard/api/pairings", csrf)
    link = r.get("link", "")
    d = tempfile.mkdtemp(prefix="benchlink-e2e-pc-")
    cfg = os.path.join(d, "agent.toml")
    env = dict(os.environ, PYTHONPATH=os.path.join(ROOT, "agent"), NO_PROXY="localhost,127.0.0.1", no_proxy="localhost,127.0.0.1")
    cli = lambda *a: subprocess.run([AGENT_PY, "-m", "benchlink_agent", "-c", cfg, *a], env=env, capture_output=True, text=True, timeout=60)  # noqa: E731
    pc, psu = "e2e-pc", "e2e-psu"
    try:
        out = cli("pair", link, "--name", "E2E PC")
        if not check("pc: benchlink-agent pair <link> makes this PC a device, no key shown", out.returncode == 0 and pc in out.stdout and "key" not in out.stdout.lower().replace("keys", ""),
                     (out.stdout + out.stderr)[-400:]):
            return
        out = cli("add", "E2E PSU", "--driver", "sim_psu", "--note", "a simulated supply behind the PC", "--set", "options.noise=0")
        check("pc: benchlink-agent add puts an instrument behind the PC", out.returncode == 0 and psu in out.stdout, (out.stdout + out.stderr)[-400:])
        with open(cfg, "a") as f:
            f.write(f'\n[logging]\nfile = "{d}/agent.log"\n')
        proc = subprocess.Popen([AGENT_PY, "-m", "benchlink_agent", "-c", cfg], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            both = wait_for(lambda: all((device(mcp, x) or {}).get("online") for x in (pc, psu)), 30)
            check("pc: the PC and its instrument come online", both is not None, open(os.path.join(d, "agent.log")).read()[-500:] if os.path.exists(os.path.join(d, "agent.log")) else "")
            card = device(mcp, psu) or {}
            check("pc: the instrument is behind the PC (gateway_id), the PC is a computer", card.get("gateway_id") == pc and (device(mcp, pc) or {}).get("kind") == "computer", str(card)[:300])
            info = json.loads(text_of(mcp.tool("call", device_id=pc, action="get_info")))
            check("pc: the PC tells which computer it is", bool(info.get("host")) and info.get("agent_version"), str(info)[:200])
        finally:
            proc.terminate()
            try:
                proc.wait(10)
            except subprocess.TimeoutExpired:
                proc.kill()
        out = cli("remove", psu)
        check("pc: benchlink-agent remove deletes the instrument in benchlink", out.returncode == 0 and device(mcp, psu) is None, (out.stdout + out.stderr)[-300:])
    finally:
        delete_device(admin, csrf, psu)
        delete_device(admin, csrf, pc)


def pairing_check(admin: "Browser", csrf: str, mcp: "Mcp") -> None:
    """Pairing (docs/DEVICE_MODEL.md section 1): a one-time link from the dashboard gives a device its id and key."""
    st, r = jpost(admin, "/dashboard/api/pairings", csrf)
    link = r.get("link", "")
    token = link.partition("#")[2]
    if not check("pairing: the dashboard makes a one-time link", st == 200 and "/device/connect/pair#" in link and len(token) == 22 and r.get("ttl_s") == 600, str(r)[:200]):
        return
    pid = r["id"]
    check("pairing: making a link needs the CSRF token", jpost(admin, "/dashboard/api/pairings", "wrong")[0] == 403)
    status = lambda i: json.loads(admin.request("GET", HUB + "/dashboard/api/pairings/" + i)[2])  # noqa: E731
    check("pairing: the dashboard sees it waiting", status(pid).get("state") == "waiting", str(status(pid)))
    stranger = Browser()  # a device: no dashboard session
    st, h, page = stranger.request("GET", HUB + "/device/connect/pair")
    check("pairing: the link's page needs no login and is not cached", st == 200 and b"Pair with benchlink" in page and "no-store" in (h.get("Cache-Control") or ""), str(st))
    pair = lambda body: stranger.request("POST", HUB + "/device/connect/pair", json.dumps(body), {"Content-Type": "application/json"})  # noqa: E731
    check("pairing: a malformed request is refused", pair({"token": "short"})[0] == 400 and pair({})[0] == 400)
    check("pairing: an unknown secret is refused", pair({"token": secrets.token_urlsafe(16)[:22], "name": "x"})[0] == 410)
    st, _, b = pair({"token": token, "name": "E2E Pair Phone", "label": "paired in e2e"})
    got = json.loads(b) if st == 200 else {}
    did, key = got.get("device_id", ""), got.get("key", "")
    if not check("pairing: the device gets its id from its name, and its key", st == 200 and did == "e2e-pair-phone" and len(key) == 43
                 and got.get("hub_url") == HUB.replace("http", "ws"), b[:200].decode(errors="replace")):
        return
    try:
        check("pairing: the link works only once", pair({"token": token, "name": "again"})[0] == 410)
        s2 = status(pid)
        check("pairing: the dashboard sees which device paired", s2.get("state") == "paired" and s2.get("device_id") == did, str(s2))
        card = next((d for d in json.loads(admin.request("GET", HUB + "/dashboard/api/devices")[2]) if d["id"] == did), None)
        check("pairing: the device is in the list, with its label", bool(card) and card["label"] == "paired in e2e", str(card)[:200])
        detail = admin.request("GET", HUB + "/dashboard/api/device/" + did)[2]
        check("pairing: the key is shown nowhere in the dashboard", key.encode() not in detail and len(json.loads(detail).get("keys", [])) == 1)
        act = json.loads(admin.request("GET", HUB + "/dashboard/api/activity?device=" + did)[2])
        check("pairing: Activity records who paired it", any(a["action"] == "pair" and a["caller"] == "dashboard:alice" for a in act.get("audit", [])), str(act.get("audit"))[:200])
        agent = PsuAgent(key)
        with open(agent.cfg) as f:
            cfg = f.read().replace('id = "psu-sim"', f'id = "{did}"')
        with open(agent.cfg, "w") as f:
            f.write(cfg)
        agent.start()
        try:
            check("pairing: the device connects with the key it got", wait_for(lambda: (device(mcp, did) or {}).get("online"), 20) is not None, agent.log()[-500:])
        finally:
            agent.stop()
        # the same name again: the next free id
        _, r2 = jpost(admin, "/dashboard/api/pairings", csrf)
        st, _, b = pair({"token": r2.get("link", "").partition("#")[2], "name": "E2E Pair Phone"})
        check("pairing: a taken name gets the next free id", st == 200 and json.loads(b).get("device_id") == did + "-2", b[:200].decode(errors="replace"))
        key2 = json.loads(b).get("key", "") if st == 200 else ""
        # cancelled: the device cannot use it any more
        _, r3 = jpost(admin, "/dashboard/api/pairings", csrf)
        st, c3 = jpost(admin, f"/dashboard/api/pairings/{r3['id']}/cancel", csrf)
        check("pairing: a cancelled link cannot be used", st == 200 and c3.get("ok") and status(r3["id"]).get("state") == "cancelled"
              and pair({"token": r3["link"].partition("#")[2], "name": "late"})[0] == 410)
        # the code for typing: once, as it is shown; not after ten tries, but the link still works then
        _, r4 = jpost(admin, "/dashboard/api/pairings", csrf)
        code = r4.get("code", "")
        st, _, b = pair({"token": f"{code[:4]} {code[4:]}", "name": "E2E Pair Phone"})
        did3 = json.loads(b).get("device_id", "") if st == 200 else ""
        check("pairing: the code of 8 digits works like the link", len(code) == 8 and code.isdigit() and did3 == did + "-3" and status(r4["id"]).get("state") == "paired", b[:200].decode(errors="replace"))
        check("pairing: ...once, together with its link", pair({"token": code, "name": "x"})[0] == 410 and pair({"token": r4["link"].partition("#")[2], "name": "x"})[0] == 410)
        if did3:
            delete_device(admin, csrf, did3)
        _, r5 = jpost(admin, "/dashboard/api/pairings", csrf)
        wrong = f"{(int(r5['code']) + 1) % 10**8:08d}"
        refused = [pair({"token": wrong, "name": "x"})[0] for _ in range(10)]
        check("pairing: a guessed code is refused, and after ten tries the right one too", refused == [410] * 10 and pair({"token": r5["code"], "name": "x"})[0] == 410 and status(r5["id"]).get("code_ok") is False, str(refused))
        st, _, b = pair({"token": r5["link"].partition("#")[2], "name": "E2E Pair Phone"})
        check("pairing: ...while the link still works", st == 200, b[:200].decode(errors="replace"))
        if st == 200:
            delete_device(admin, csrf, json.loads(b)["device_id"])
        # at most five unused links at once
        made = []
        for _ in range(6):
            st, rr = jpost(admin, "/dashboard/api/pairings", csrf)
            if st != 200:
                break
            made.append(rr["id"])
        check("pairing: at most five unused links at once", 1 <= len(made) <= 5 and st == 429, f"{len(made)} made, then HTTP {st}")
        for i in made:
            jpost(admin, f"/dashboard/api/pairings/{i}/cancel", csrf)
        instrument_check(admin, csrf, mcp, did, key, did + "-2", key2)
    finally:
        delete_device(admin, csrf, did)
        delete_device(admin, csrf, did + "-2")
        delete_device(admin, csrf, did + "-2")


def bench_check(admin: "Browser", csrf: str) -> None:
    """Benches: create, save a layout through the API (with its checks), rename, delete."""
    st, r = jpost(admin, "/dashboard/api/benches", csrf, {"name": "  e2e  bench "})
    bid = r.get("id")
    check("bench: a new bench is created (name cleaned up)", st == 200 and bid is not None, str(r))
    if not bid:
        return
    detail = lambda: json.loads(admin.request("GET", f"{HUB}/dashboard/api/benches/{bid}")[2])  # noqa: E731
    data = detail()
    scope = next((d for d in data["devices"] if d["id"] == "mho934"), {})
    check("bench: the bench knows every device with its actions", data["bench"]["name"] == "e2e bench" and any(a["name"] == "screenshot" for a in scope.get("actions", [])), str(data["bench"])[:200])
    api = lambda body, h=None: admin.request("POST", f"{HUB}/dashboard/api/benches/{bid}", json.dumps(body),  # noqa: E731
                                             dict({"Content-Type": "application/json", "Origin": HUB, "X-CSRF-Token": csrf}, **(h or {})))
    tiles = [{"id": "a1", "device": "mho934", "type": "picture", "key": "screenshot", "x": 1, "y": 1, "w": 6, "h": 12},
             {"id": "a2", "device": "mho934", "type": "action", "key": "run", "x": 7, "y": 1, "w": 3, "h": 4, "opts": {"style": "knob"}}]
    frames = [{"id": "f1", "label": "Scope", "x": 1, "y": 1, "w": 9, "h": 12}]
    st, _, b = api({"layout": {"tiles": tiles, "frames": frames}})
    check("bench: a layout is saved", st == 200 and json.loads(b)["ok"], b.decode()[:200])
    data = detail()
    check("bench: the saved layout comes back, with tile options and frames",
          data["layout"]["tiles"] == tiles and data["layout"]["frames"] == frames, json.dumps(data["layout"])[:200])
    st, _, b = api({"layout": {"tiles": [dict(tiles[0], x=10)]}})
    check("bench: a tile outside the 12 columns is refused", st == 400 and "12 columns" in json.loads(b)["error"], b.decode()[:200])
    st, _, b = api({"layout": {"tiles": tiles}}, {"X-CSRF-Token": "wrong"})
    check("bench: saving without the CSRF token is refused", st == 403)
    st, _, b = api({"layout": {"tiles": tiles}}, {"Origin": "https://evil.example"})
    check("bench: saving from another origin is refused", st == 403)
    st, _, b = Browser().request("POST", f"{HUB}/dashboard/api/benches/{bid}", json.dumps({"layout": {"tiles": []}}), {"Content-Type": "application/json"})
    check("bench: saving without a login is refused", st == 401)
    st, _, b = api({"name": " "})
    check("bench: an empty name is refused", st == 400)
    st, _, b = api({"name": "e2e bench renamed"})
    lst = json.loads(admin.request("GET", f"{HUB}/dashboard/api/benches")[2])
    check("bench: rename shows in the list with the number of panels and frames",
          st == 200 and any(x["id"] == bid and x["name"] == "e2e bench renamed" and x["panels"] == 2 and x["frames"] == 1 for x in lst), str(lst)[:200])
    st, _, b = admin.request("GET", f"{HUB}/dashboard/api/benches/doesNotExist1")
    check("bench: an unknown bench is a 404", st == 404)
    st, r = jpost(admin, f"/dashboard/api/benches/{bid}/delete", csrf)
    lst = json.loads(admin.request("GET", f"{HUB}/dashboard/api/benches")[2])
    check("bench: delete", st == 200 and not any(x["id"] == bid for x in lst))


def app_check(admin: "Browser", csrf: str) -> None:
    """The dashboard app under /app (worker/app) and the JSON API it uses."""
    st, hdrs, _ = Browser().request("GET", HUB + "/app/devices")
    # ... and back to the page that was asked for after it (nextpath.ts)
    check("app: without a login /app sends you to the login", st == 302 and hdrs.get("Location", "").endswith("/login?next=%2Fapp%2Fdevices"),
          f"{st} {hdrs.get('Location')}")
    st, hdrs, body = admin.request("GET", HUB + "/app/devices")
    page = body.decode()
    asset = re.search(r'src="(/app/assets/[^"]+\.js)"', page)
    check("app: the shell is served for every app path, with a strict CSP",
          st == 200 and asset is not None and "script-src 'self'" in hdrs.get("Content-Security-Policy", "") and hdrs.get("Cache-Control") == "no-store", str(st))
    if asset:
        st, hdrs, body = admin.request("GET", HUB + asset.group(1))
        check("app: its script is served with a long cache", st == 200 and "javascript" in hdrs.get("Content-Type", "") and "immutable" in hdrs.get("Cache-Control", "") and len(body) > 1000, str(st))
    me = json.loads(admin.request("GET", HUB + "/dashboard/api/me")[2])
    check("app: /dashboard/api/me gives the login and the CSRF token", me.get("login") == "alice" and me.get("csrf") == csrf, str(me)[:100])
    act = json.loads(admin.request("GET", HUB + "/dashboard/api/activity?device=mho934&limit=50")[2])
    check("app: the activity API filters by device", act["audit"] and all(a["device_id"] == "mho934" for a in act["audit"]), str(act)[:200])
    dash = json.loads(admin.request("GET", HUB + "/dashboard/api/activity?source=dashboard&limit=200")[2])["audit"]
    claude = json.loads(admin.request("GET", HUB + "/dashboard/api/activity?source=claude&limit=200")[2])["audit"]
    check("app: the activity API filters by who made the request (dashboard or Claude)",
          dash and claude and all(a["caller"].startswith("dashboard:") for a in dash) and not any(a["caller"].startswith("dashboard:") for a in claude),
          f"{len(dash)} {len(claude)}")
    post = lambda path, body, h=None: admin.request("POST", HUB + path, json.dumps(body), dict({"Content-Type": "application/json", "Origin": HUB, "X-CSRF-Token": csrf}, **(h or {})))  # noqa: E731
    st, _, b = post("/dashboard/api/benches", {"name": "app bench"})
    bid = json.loads(b).get("id")
    lst = json.loads(admin.request("GET", HUB + "/dashboard/api/benches")[2])
    check("app: a bench created through the API is listed", st == 200 and any(x["id"] == bid and x["name"] == "app bench" and x["panels"] == 0 for x in lst), b.decode()[:200])
    if bid:
        det = json.loads(admin.request("GET", f"{HUB}/dashboard/api/benches/{bid}")[2])
        check("app: the bench API gives the bench, its layout, the limits and every device's panel data",
              det["bench"]["name"] == "app bench" and det["layout"] == {"tiles": [], "frames": []} and det["limits"]["columns"] == 12
              and any(d["id"] == "mho934" and any(a["name"] == "screenshot" for a in d["actions"]) for d in det["devices"]) and "layout" not in det["bench"], str(det)[:200])
        st, _, b = post(f"/dashboard/api/benches/{bid}/delete", {}, {"X-CSRF-Token": "wrong"})
        st2, _, b2 = post(f"/dashboard/api/benches/{bid}/delete", {})
        st3, _, _ = admin.request("GET", f"{HUB}/dashboard/api/benches/{bid}")
        check("app: deleting a bench needs the CSRF token; then it is gone", st == 403 and st2 == 200 and st3 == 404, f"{st} {st2} {st3}")
    # device management through the app's API: add, keys, read-only, delete
    dev = "app-mgmt"
    post(f"/dashboard/api/device/{dev}/delete", {})  # left over from an interrupted run
    st, _, _ = post("/dashboard/api/devices", {"device_id": dev, "label": "via the app"}, {"X-CSRF-Token": "wrong"})
    st2, _, b2 = post("/dashboard/api/devices", {"device_id": dev, "label": "via the app"})
    added = json.loads(b2)
    st3, _, b3 = post("/dashboard/api/devices", {"device_id": dev})
    st4, _, _ = post("/dashboard/api/devices", {"device_id": "Bad Id"})
    check("app: adding a device needs the CSRF token, gives the key once, refuses a duplicate and a bad id",
          st == 403 and st2 == 200 and len(added.get("key", "")) > 20
          and added.get("hub_url", "").startswith("ws") and st3 == 409 and st4 == 400, f"{st} {st2} {st3} {st4} {b2[:80]}")
    det = json.loads(admin.request("GET", f"{HUB}/dashboard/api/device/{dev}")[2])
    k1 = [k for k in det["keys"] if not k["revoked_at"]]
    check("app: the device API lists its keys without the secret", len(k1) == 1 and "key" not in k1[0] and added["key"].startswith(k1[0]["key_prefix"]), str(det["keys"])[:200])
    st, _, b = post(f"/dashboard/api/device/{dev}/keys", {})
    k2 = json.loads(b)
    det = json.loads(admin.request("GET", f"{HUB}/dashboard/api/device/{dev}")[2])
    active = [k for k in det["keys"] if not k["revoked_at"]]
    check("app: a new key is added next to the old one", st == 200 and k2.get("key") and k2["key"] != added["key"] and len(active) == 2, str(active)[:200])
    old = next(k for k in active if added["key"].startswith(k["key_prefix"]))
    st, _, b = post(f"/dashboard/api/keys/{old['id']}/revoke", {})
    st2, _, _ = post(f"/dashboard/api/keys/{old['id']}/revoke", {})
    det = json.loads(admin.request("GET", f"{HUB}/dashboard/api/device/{dev}")[2])
    check("app: revoking a key works once", st == 200 and st2 == 404 and [k["id"] for k in det["keys"] if not k["revoked_at"]] == [k for k in [x["id"] for x in active] if k != old["id"]], f"{st} {st2}")
    st, _, body = post(f"/dashboard/api/device/{dev}/label", {"label": "  Bench supply  "})
    st2, _, _ = post(f"/dashboard/api/device/{dev}/label", {"label": 5})
    st3, _, _ = post("/dashboard/api/device/no-such-device/label", {"label": "x"})
    _, _, shown = admin.request("GET", f"{HUB}/dashboard/api/device/{dev}")
    check("app: a device can be renamed (its label)", st == 200 and st2 == 400 and st3 == 404 and json.loads(shown)["device"]["label"] == "Bench supply", f"{st} {st2} {st3} {body}")
    post(f"/dashboard/api/device/{dev}/label", {"label": ""})
    st, _, _ = post(f"/dashboard/api/device/{dev}/readonly", {"read_only": True})
    st2, _, _ = post(f"/dashboard/api/device/{dev}/readonly", {"read_only": "yes"})
    det = json.loads(admin.request("GET", f"{HUB}/dashboard/api/device/{dev}")[2])
    check("app: read-only can be switched (a boolean only)", st == 200 and st2 == 400 and det["device"]["read_only"] is True, f"{st} {st2}")
    st, _, _ = post(f"/dashboard/api/device/{dev}/delete", {}, {"X-CSRF-Token": "wrong"})
    st2, _, _ = post(f"/dashboard/api/device/{dev}/delete", {})
    st3, _, _ = admin.request("GET", f"{HUB}/dashboard/api/device/{dev}")
    check("app: deleting a device needs the CSRF token; then it is gone", st == 403 and st2 == 200 and st3 == 404, f"{st} {st2} {st3}")
    st, hdrs, b = Browser().request("GET", HUB + "/app/icon.svg")
    st2, hdrs2, _ = Browser().request("GET", HUB + "/favicon.ico")
    st3, _, man = Browser().request("GET", HUB + "/app/manifest.webmanifest")
    check("app: the icon, the favicon and the web app manifest are public",
          st == 200 and "svg" in hdrs.get("Content-Type", "") and st2 == 200 and "svg" in hdrs2.get("Content-Type", "") and st3 == 200 and json.loads(man)["start_url"] == "/app/devices", f"{st} {st2} {st3}")
    det = json.loads(admin.request("GET", HUB + "/dashboard/api/device/mho934")[2])
    check("app: the device API gives state, the effective manifest and recent requests",
          det["device"]["id"] == "mho934" and any(a["name"] == "screenshot" for a in det["manifest"]["actions"]) and isinstance(det["audit"], list), str(det)[:200])
    st, _, _ = admin.request("GET", HUB + "/dashboard/api/device/no-such-device")
    check("app: the device API answers 404 for an unknown device", st == 404)
    st, _, b = post("/dashboard/api/device/mho934/access", {"action": "screenshot", "access": "dashboard"})
    acc = lambda: next(a for a in json.loads(admin.request("GET", HUB + "/dashboard/api/device/mho934")[2])["manifest"]["actions"] if a["name"] == "screenshot")  # noqa: E731
    a1 = acc()
    st2, _, b2 = post("/dashboard/api/device/mho934/access", {"action": "screenshot", "access": None})
    a2 = acc()
    check("app: the access API sets an action's level and back to the device's own",
          st == 200 and a1.get("access") == "dashboard" and a1.get("access_default") == "normal" and st2 == 200 and a2.get("access", "normal") == "normal" and "access_default" not in a2, f"{b} {b2}")
    st, _, b = post("/dashboard/api/device/mho934/access", {"action": "screenshot", "access": "normal"}, {"X-CSRF-Token": "wrong"})
    st2, _, b2 = post("/dashboard/api/device/mho934/access", {"action": "emergency_stop", "access": "none"})
    check("app: the access API needs the CSRF token and keeps emergency_stop allowed", st == 403 and st2 == 400, f"{st} {st2} {b2[:100]}")
    st, _, b = post("/dashboard/api/estop", {"device_id": "no-such-device"})
    check("app: the stop API refuses an unknown device", st == 404)
    st, _, b = post("/dashboard/api/estop", {"device_id": "mho934"}, {"X-CSRF-Token": "wrong"})
    check("app: the stop API needs the CSRF token", st == 403)
    st, _, b = post("/dashboard/api/estop", {"device_id": "mho934"})
    res = json.loads(b)
    check("app: the stop API stops a device and reports per device", st == 200 and "mho934" in res.get("results", {}), b.decode()[:200])


def camera_check(admin: "Browser", csrf: str, mcp: "Mcp") -> None:
    """camera/1 and the picture mode: free for AI agents by default (DEVICE_MODEL.md section 4); ask first and off set in the dashboard."""
    key = add_device(admin, csrf, "cam-sim", "simulated camera")
    agent = CameraAgent(key)
    agent.start()
    try:
        check("camera: simulated camera connects", wait_for(lambda: (device(mcp, "cam-sim") or {}).get("online"), 20) is not None, agent.log()[-500:])
        desc = json.loads(text_of(mcp.tool("describe_device", device_id="cam-sim")))
        cap = next(a for a in desc["actions"] if a["name"] == "capture")
        check("camera: capture is free for AI agents by default (the device allows it)",
              "camera/1" in desc.get("traits", []) and cap.get("access", "normal") == "normal" and cap.get("access_min") == "normal"
              and any("This is a camera" in n for n in desc.get("notes", [])), json.dumps(cap)[:200])
        shoot = lambda **kw: mcp.tool("call", device_id="cam-sim", action="capture", **kw)  # noqa: E731
        has_image = lambda r: any(c.get("type") == "image" for c in r.get("content", []))  # noqa: E731
        r = shoot()
        check("camera: an AI agent takes a picture without confirm by default", not r.get("isError") and has_image(r), text_of(r)[:200])
        st, r = jpost(admin, "/dashboard/api/device/cam-sim/access", csrf, {"action": "capture", "access": "explicit"})
        cap = next(a for a in device_detail(admin, "cam-sim")["manifest"]["actions"] if a["name"] == "capture")
        check("camera: the dashboard sets ask first (kept as the owner's choice)", st == 200 and r.get("access") == "explicit" and cap.get("access") == "explicit", f"{st} {r} {cap}")
        r = shoot()
        check("camera: ask first: an AI agent without confirm is refused", r.get("isError") and "explicit" in text_of(r), text_of(r)[:200])
        r = shoot(confirm=True)
        check("camera: ask first: with confirm it gets a picture", not r.get("isError") and has_image(r), text_of(r)[:200])
        st, r = jpost(admin, "/dashboard/api/call", csrf, {"device_id": "cam-sim", "action": "capture", "args": {}})
        check("camera: a person in the dashboard takes pictures without a confirmation", st == 200 and r.get("ok"), str(r)[:200])
        jpost(admin, "/dashboard/api/device/cam-sim/access", csrf, {"action": "capture", "access": "normal"})
        # a picture waiting in the hub's queue when the camera is switched off is not taken
        res: dict = {}
        first = threading.Thread(target=lambda: res.__setitem__("busy", shoot(args={"delay_s": 3})))
        queued = threading.Thread(target=lambda: res.__setitem__("queued", shoot()))
        first.start()
        time.sleep(0.8)
        queued.start()
        time.sleep(0.8)
        jpost(admin, "/dashboard/api/device/cam-sim/access", csrf, {"action": "capture", "access": "none"})
        first.join(30)
        queued.join(30)
        check("camera: switched off while a picture waited in the queue: it is not taken",
              not res["busy"].get("isError") and res["queued"].get("isError") and "waited in the queue" in text_of(res["queued"]),
              text_of(res.get("queued", {}))[:200])
        jpost(admin, "/dashboard/api/device/cam-sim/access", csrf, {"action": "capture", "access": "none"})
        r = shoot(confirm=True)
        check("camera: off: nobody can take pictures", r.get("isError") and "cannot be run" in text_of(r), text_of(r)[:200])
        st, bad = jpost(admin, "/dashboard/api/device/cam-sim/access", csrf, {"action": "emergency_stop", "access": "none"})
        check("camera: emergency_stop cannot be restricted", st == 400 and "always allowed" in bad.get("error", ""), str(bad)[:300])
        st, back = jpost(admin, "/dashboard/api/device/cam-sim/access", csrf, {"action": "capture", "access": None})
        r = shoot()
        check("camera: back to the default (free), and the dashboard is told so", st == 200 and back.get("access") == "normal" and not r.get("isError") and has_image(r), f"{back} {text_of(r)[:200]}")
        audit = json.loads(text_of(mcp.tool("get_audit_log", device_id="cam-sim", limit=20)))
        sets = [a for a in audit if a["action"] == "set_access"]
        check("camera: mode changes are in the audit log", len(sets) >= 3 and any('"explicit"' in a["args"] for a in sets), json.dumps(sets)[:300])
    finally:
        agent.stop()
        delete_device(admin, csrf, "cam-sim")


class MicAgent(AgentProc):
    """Agent with one simulated microphone (driver sim_microphone)."""

    def __init__(self, key: str):
        super().__init__(key, 0)
        ws = HUB.replace("http://", "ws://").replace("https://", "wss://")
        with open(self.cfg, "w") as f:
            f.write(f'[hub]\nurl = "{ws}"\n[logging]\nfile = "{self.dir}/agent.log"\nlevel = "INFO"\n'
                    f'[[device]]\nid = "mic-sim"\ndriver = "sim_microphone"\nkey = "{key}"\n')


def microphone_check(admin: "Browser", csrf: str, mcp: "Mcp") -> None:
    """audio/1: recordings as audio content, free for AI agents by default like a camera picture, kept in the history."""
    key = add_device(admin, csrf, "mic-sim", "simulated microphone")
    agent = MicAgent(key)
    agent.start()
    try:
        check("microphone: simulated microphone connects", wait_for(lambda: (device(mcp, "mic-sim") or {}).get("online"), 20) is not None, agent.log()[-500:])
        card = next((d for d in json.loads(admin.request("GET", HUB + "/dashboard/api/devices")[2]) if d["id"] == "mic-sim"), {})
        check("microphone: switches nothing (outputs: false), so no STOP; Pause in the app is its off switch", card.get("outputs") is False, str(card.get("outputs")))
        desc = json.loads(text_of(mcp.tool("describe_device", device_id="mic-sim")))
        rec = next(a for a in desc["actions"] if a["name"] == "record_audio")
        check("microphone: record_audio is free by default (like a camera picture) and the note says so",
              rec.get("access", "normal") == "normal" and rec.get("access_min") == "normal" and any("This is a microphone" in n for n in desc.get("notes", [])), json.dumps(rec)[:200])
        r = mcp.tool("call", device_id="mic-sim", action="record_audio", args={"seconds": 2})
        audio = [c for c in r.get("content", []) if c.get("type") == "audio"]
        wav = base64.b64decode(audio[0]["data"]) if audio else b""
        check("microphone: an AI agent gets the WAV as MCP audio content (chunked through the hub) and the summary",
              not r.get("isError") and audio and audio[0].get("mimeType") == "audio/wav" and wav[:4] == b"RIFF" and len(wav) == 44 + 2 * 32000
              and '"tones"' in text_of(r), text_of(r)[:300])
        hist = json.loads(admin.request("GET", HUB + "/dashboard/api/history/mic-sim")[2])
        check("microphone: the recording is in the history as audio", bool(hist) and hist[0]["action"] == "record_audio" and hist[0]["kind"] == "audio", str(hist[:1])[:300])
        # access per category: the whole microphone at once (record_audio, get_info), within what each allows
        det = json.loads(admin.request("GET", HUB + "/dashboard/api/device/mic-sim")[2])
        cats = {a["name"]: a.get("category") for a in det["manifest"]["actions"]}
        check("permissions: the microphone's actions carry their category (not emergency_stop)",
              cats.get("record_audio") == "microphone" and cats.get("get_info") == "microphone" and cats.get("emergency_stop") is None, str(cats))
        st, r = jpost(admin, "/dashboard/api/device/mic-sim/access", csrf, {"category": "microphone", "access": "explicit"})
        r2 = mcp.tool("call", device_id="mic-sim", action="record_audio", args={"seconds": 0.5})
        det = json.loads(admin.request("GET", HUB + "/dashboard/api/device/mic-sim")[2])
        check("permissions: ask first for the microphone: an AI agent without confirm is refused; the hub keeps the setting",
              st == 200 and r.get("ok") and r2.get("isError") and "explicit" in text_of(r2) and det.get("category_access") == {"microphone": "explicit"}, f"{st} {r} {text_of(r2)[:120]}")
        st, r = jpost(admin, "/dashboard/api/device/mic-sim/access", csrf, {"category": "microphone", "access": "none"})
        r2 = mcp.tool("call", device_id="mic-sim", action="get_info")
        check("permissions: off for the microphone refuses all of it", st == 200 and r2.get("isError") and "cannot be run" in text_of(r2), text_of(r2)[:200])
        st, r = jpost(admin, "/dashboard/api/device/mic-sim/access", csrf, {"category": "microphone", "access": None})
        desc = json.loads(text_of(mcp.tool("describe_device", device_id="mic-sim")))
        levels = {a["name"]: a.get("access", "normal") for a in desc["actions"]}
        check("permissions: back to the default (free where the device allows it)", st == 200 and levels.get("record_audio") == "normal" and levels.get("get_info") == "normal", str(levels))
        st, r = jpost(admin, "/dashboard/api/device/mic-sim/access", csrf, {"category": "laser", "access": "normal"})
        check("permissions: an unknown category is refused", st == 400 and "unknown category" in r.get("error", ""), str(r))
        audit = json.loads(admin.request("GET", HUB + "/dashboard/api/activity?device=mic-sim")[2]).get("audit", [])
        check("permissions: a category change is in the audit log", any(a["action"] == "set_access" and '"category":"microphone"' in a["args"] for a in audit), str(audit[:2])[:300])
    finally:
        agent.stop()
        delete_device(admin, csrf, "mic-sim")


def main() -> int:
    gh = http.server.ThreadingHTTPServer(("127.0.0.1", FAKE_GH_PORT), FakeGitHub)
    threading.Thread(target=gh.serve_forever, daemon=True).start()

    loop = asyncio.new_event_loop()
    threading.Thread(target=loop.run_forever, daemon=True).start()
    sim = FakeRigol(fragment=True, seed=7)
    sim_port = asyncio.run_coroutine_threadsafe(sim.start(), loop).result()

    # Dashboard: login, device, key
    admin = Browser()
    page = dashboard_login(admin, "alice")
    csrf = csrf_of(admin)
    check("dashboard login with allowed GitHub user opens the app", bool(csrf) and '/app/assets/' in page, page[:200])
    known = {d["id"] for d in json.loads(admin.request("GET", HUB + "/dashboard/api/devices")[2])}
    for leftover in ("mho934", "esp32-test", "psu-sim", "cam-sim", "app-mgmt", "e2e-pair-phone", "e2e-pair-phone-2"):  # from an earlier run
        if leftover in known:
            delete_device(admin, csrf, leftover)
    check("dashboard refuses disallowed user", "not allowed" in dashboard_login(Browser(), "mallory"))
    st, r = jpost(admin, "/dashboard/api/devices", csrf, {"device_id": "mho934", "label": "bench scope"})
    if not check("add device shows the key once", st == 200 and len(r.get("key", "")) > 20, str(r)[:200]):
        return 1
    key = r["key"]
    seen = admin.request("GET", HUB + "/dashboard/api/device/mho934")[2] + admin.request("GET", HUB + "/dashboard/api/devices")[2]
    check("key is not shown again", key.encode() not in seen)
    check("csrf required", jpost(admin, "/dashboard/api/device/mho934/keys", "wrong")[0] == 403)

    # MCP OAuth
    user = Browser()
    token = mcp_oauth(user, "alice")
    if not check("MCP OAuth flow (register, PKCE, consent, GitHub) yields a token", bool(token)):
        return 1
    check("MCP OAuth refused for a disallowed GitHub user", mcp_oauth(Browser(), "mallory") is None)
    mcp = Mcp(token)
    init = mcp.rpc("initialize", {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "e2e", "version": "1"}})
    check("MCP initialize", init.get("result", {}).get("serverInfo", {}).get("name") == "benchlink", str(init)[:200])
    tools = {t["name"] for t in mcp.rpc("tools/list")["result"]["tools"]}
    check("tools/list has the fixed tool set", tools == {"list_devices", "describe_device", "call", "scpi", "emergency_stop", "get_audit_log", "get_telemetry", "get_events"}, str(tools))
    check("unauthenticated MCP request gets 401", Mcp("bogus").rpc("tools/list").get("http_error") == 401)

    # Agent
    agent = AgentProc(key, sim_port)
    agent.start()
    t = wait_for(lambda: (device(mcp) or {}).get("online"), 20)
    # 1
    check("1. list_devices shows mho934 online", t is not None, f"after {t:.1f} s" if t else agent.log()[-500:])
    desc = json.loads(text_of(mcp.tool("describe_device", device_id="mho934")))
    names = {a["name"] for a in desc["actions"]}
    check("1. describe_device shows the Rigol actions", {"screenshot", "get_settings", "get_waveform", "measure", "run", "stop", "single", "emergency_stop", "scpi"} <= names, str(sorted(names)))
    # 2
    r = mcp.tool("scpi", device_id="mho934", command="*IDN?")
    check("2. scpi *IDN? returns the identity", "MHO934" in text_of(r), text_of(r))
    # several commands at once, with the instrument's error queue read after each
    r = mcp.tool("scpi", device_id="mho934", commands=[":WAV:SOUR CHAN2", ":WAV:SOUR?", ":NO:SUCH:CMD 1", "*IDN?"])
    batch = json.loads(text_of(r))
    check("scpi commands: answers in order, the bad command shows the instrument's error, the rest is skipped",
          r.get("isError") and batch["results"][1]["answer"] == "CHAN2" and "Undefined header" in str(batch["results"][2].get("instrument_errors"))
          and batch["results"][3].get("skipped") and batch["failed"] == 1, json.dumps(batch)[:400])
    r = mcp.tool("scpi", device_id="mho934", command="*IDN?", commands=["*IDN?"])
    check("scpi: command and commands together are refused", r.get("isError"), text_of(r))
    # 3
    r = mcp.tool("call", device_id="mho934", action="screenshot")
    imgs = [c for c in r["content"] if c["type"] == "image"]
    check("3. screenshot returns a PNG image (chunked transfer)", bool(imgs) and base64.b64decode(imgs[0]["data"]) == sim.png and imgs[0]["mimeType"] == "image/png")
    # 4
    s = json.loads(text_of(mcp.tool("call", device_id="mho934", action="get_settings")))
    check("4. get_settings returns plausible values", s["channels"]["CHAN1"]["scale_v_div"] == 1 and s["trigger"]["status"] == "AUTO")
    w = json.loads(text_of(mcp.tool("call", device_id="mho934", action="get_waveform", args={"channel": "CHAN1", "output": "summary"})))["summary"]
    check("4. get_waveform summary: 3 Vpp, 1 kHz", abs(w["vpp_v"] - 3.0) < 0.1 and abs(w["frequency_hz"] - 1000) < 20, json.dumps(w))
    w2 = json.loads(text_of(mcp.tool("call", device_id="mho934", action="get_waveform", args={"channel": "CHAN2"})))["summary"]
    check("4. get_waveform DC level 1.25 V", abs(w2["mean_v"] - 1.25) < 0.01, str(w2["mean_v"]))
    sp = json.loads(text_of(mcp.tool("call", device_id="mho934", action="get_waveform", args={"channel": "CHAN3", "output": "spectrum"})))["spectrum"]
    check("4. get_waveform spectrum: 10 kHz, 2 Vpp", len(sp["peaks"]) == 1 and abs(sp["peaks"][0]["hz"] - 10000) < 30 and abs(sp["peaks"][0]["vpp_v"] - 2.0) < 0.05, json.dumps(sp["peaks"]))
    r = text_of(mcp.tool("call", device_id="mho934", action="get_waveform", args={"channel": "CHAN3", "output": "file"}))
    check("4. get_waveform file: an AI agent is told name and size, and that it sees only a part", "CHAN3_NORM.csv" in r and "time_s,volts" in r and len(r) < 6000, r[-400:])
    r = mcp.tool("call", device_id="mho934", action="get_waveform", args={"channel": "CHAN9"})
    check("invalid args rejected by the hub", r.get("isError") and "channel" in text_of(r), text_of(r)[:150])

    # 7 read-only
    jpost(admin, "/dashboard/api/device/mho934/readonly", csrf, {"read_only": True})
    r = mcp.tool("scpi", device_id="mho934", command=":RUN")
    check("7. read-only: scpi :RUN refused", r.get("isError") and "read-only" in text_of(r), text_of(r))
    r = mcp.tool("call", device_id="mho934", action="stop")
    check("7. read-only: mutating action refused", r.get("isError") and "read-only" in text_of(r))
    r = mcp.tool("scpi", device_id="mho934", command="*IDN?")
    check("7. read-only: scpi *IDN? still works", not r.get("isError") and "MHO934" in text_of(r))
    check("7. read-only: no :RUN reached the instrument", ":RUN" not in sim.commands)
    jpost(admin, "/dashboard/api/device/mho934/readonly", csrf, {"read_only": False})

    # the instrument's one choice for AI agents (DEVICE_MODEL.md section 4): its actions and its raw SCPI
    sim.commands.clear()
    st, r = jpost(admin, "/dashboard/api/device/mho934/access", csrf, {"category": "*", "access": "explicit"})
    q = mcp.tool("scpi", device_id="mho934", command="*IDN?")
    idn = mcp.tool("call", device_id="mho934", action="identify")
    w = mcp.tool("scpi", device_id="mho934", command=":RUN")
    many = mcp.tool("scpi", device_id="mho934", commands=["*IDN?", ":RUN"])
    run = mcp.tool("call", device_id="mho934", action="run")
    check("access: ask first for an instrument: reading (also SCPI queries) stays free, changing it needs confirm",
          st == 200 and not q.get("isError") and not idn.get("isError") and all(x.get("isError") and "confirm: true" in text_of(x) for x in (w, many, run)) and ":RUN" not in sim.commands,
          f"{st} {r} {text_of(w)[:200]} {text_of(run)[:200]}")
    w = mcp.tool("scpi", device_id="mho934", command=":RUN", confirm=True)
    check("access: ...with confirm the SCPI command goes through", not w.get("isError") and ":RUN" in sim.commands, text_of(w)[:200])
    desc = json.loads(text_of(mcp.tool("describe_device", device_id="mho934")))
    acts = {a["name"]: a.get("access", "normal") for a in desc["actions"]}
    check("access: describe_device tells AI agents, for raw SCPI too", acts["scpi"] == "explicit" and acts["run"] == "explicit" and acts["identify"] == "normal" and any("Raw SCPI: queries are free" in n for n in desc["notes"]), str(acts)[:300])
    st, r = jpost(admin, "/dashboard/api/device/mho934/access", csrf, {"category": "*", "access": "dashboard"})
    q = mcp.tool("scpi", device_id="mho934", command="*IDN?")
    idn = mcp.tool("call", device_id="mho934", action="identify")
    stop = mcp.tool("emergency_stop", device_id="mho934")
    st2, mine = jpost(admin, "/dashboard/api/call", csrf, {"device_id": "mho934", "action": "scpi", "args": {"command": "*IDN?"}})
    check("access: no: AI agents cannot use the instrument, only the emergency stop; a person in the dashboard can",
          st == 200 and q.get("isError") and idn.get("isError") and not stop.get("isError") and st2 == 200 and mine.get("ok"), f"{text_of(q)[:150]} {text_of(stop)[:150]} {str(mine)[:150]}")
    st, r = jpost(admin, "/dashboard/api/device/mho934/access", csrf, {"category": "*", "access": None})
    w = mcp.tool("scpi", device_id="mho934", command=":RUN")
    check("access: free again: everything works without confirm", st == 200 and not w.get("isError"), text_of(w)[:200])

    # 8 serial execution
    sim.latency_s = 1.0
    n_before = len(sim.commands)
    with ThreadPoolExecutor(2) as ex:
        t0 = time.time()
        futs = [ex.submit(mcp.tool, "scpi", device_id="mho934", command="*IDN?") for _ in range(2)]
        outs = [f.result() for f in futs]
        dt = time.time() - t0
    check("8. two parallel calls both succeed", all("MHO934" in text_of(o) for o in outs))
    check("8. ...and run one after the other", dt >= 1.9, f"{dt:.2f} s for two 1 s requests")
    sim.latency_s = 0

    # 9 emergency stop while a long request is queued
    sim.gen_out = {1: 1, 2: 1}
    sim.latency_s = 3.0
    with ThreadPoolExecutor(3) as ex:
        long1 = ex.submit(mcp.tool, "call", device_id="mho934", action="screenshot")
        time.sleep(0.3)
        long2 = ex.submit(mcp.tool, "call", device_id="mho934", action="identify")  # queued behind it
        time.sleep(0.3)
        t0 = time.time()
        r = mcp.tool("emergency_stop", device_id="all")
        dt = time.time() - t0
        estop_ok = not r.get("isError")
        outputs_off = sim.gen_out == {1: 0, 2: 0}
        sim.latency_s = 0
        long1.result(), long2.result()
    check("9. emergency_stop(all) succeeds while a long request is queued", estop_ok and outputs_off, text_of(r)[:200])
    check("9. ...without waiting for the queue", dt < 2.5, f"{dt:.2f} s")

    # read-only switched on while a mutating request waits in the queue
    sim.latency_s = 2.0
    with ThreadPoolExecutor(2) as ex:
        slow = ex.submit(mcp.tool, "call", device_id="mho934", action="identify")
        time.sleep(0.3)
        queued = ex.submit(mcp.tool, "call", device_id="mho934", action="run")  # waits behind it
        time.sleep(0.3)
        jpost(admin, "/dashboard/api/device/mho934/readonly", csrf, {"read_only": True})
        sim.latency_s = 0
        slow.result()
        r = queued.result()
    check("read-only also stops requests already waiting in the queue", r.get("isError") and "read-only" in text_of(r), text_of(r)[:120])
    jpost(admin, "/dashboard/api/device/mho934/readonly", csrf, {"read_only": False})

    # device page (manual use from the dashboard): the app's device API
    det = device_detail(admin, "mho934")
    check("device API has the actions, SCPI support and the last screenshot",
          any(a["name"] == "get_waveform" for a in det["manifest"]["actions"]) and det["manifest"].get("supports_scpi") and det.get("last_image_id") is not None, str(det)[:200])

    # measurement history: reading actions (MCP and dashboard), not raw SCPI, not mutating actions;
    # measure changes the scope's display (mutating) but declares history, so it is kept
    mcp.tool("call", device_id="mho934", action="measure", args={"item": "VPP"})
    st, _, body = admin.request("GET", HUB + "/dashboard/api/history/mho934")
    hist = json.loads(body) if st == 200 else []
    check("history lists the reading actions and measure", st == 200 and {"screenshot", "get_settings", "get_waveform", "measure"} <= {h["action"] for h in hist}, str([h["action"] for h in hist])[:200])
    check("history leaves out scpi and refused or mutating calls", not ({"scpi", "stop", "run", "emergency_stop"} & {h["action"] for h in hist}))
    shot = next(h for h in hist if h["action"] == "screenshot")
    st, hdrs, body = admin.request("GET", HUB + f"/dashboard/history/mho934/{shot['id']}/image")
    check("history image endpoint returns the PNG", st == 200 and body == sim.png and hdrs.get("Content-Type") == "image/png", str(st))
    st, _, body = Browser().request("GET", HUB + f"/dashboard/history/mho934/{shot['id']}/image")
    check("history image requires a login", st == 401)
    wf = next(h for h in hist if h["action"] == "get_waveform" and h["kind"] == "waveform")
    st, _, body = admin.request("GET", HUB + f"/dashboard/api/history/mho934/{wf['id']}")
    item = json.loads(body) if st == 200 else {}
    check("history entry has the full result", item.get("kind") == "waveform" and "summary" in item["content"][0]["data"], str(item)[:200])
    st, _, body = admin.request("GET", HUB + "/dashboard/api/devices")
    devs = json.loads(body) if st == 200 else []
    check("device list API for the home cards", any(d["id"] == "mho934" and d["online"] and d["last_image_id"] == shot["id"] for d in devs), str(devs)[:200])
    api_h = {"Content-Type": "application/json", "X-CSRF-Token": csrf, "Origin": HUB}
    st, _, body = admin.request("POST", HUB + "/dashboard/api/call", json.dumps({"device_id": "mho934", "action": "identify", "args": {}}), api_h)
    check("control API runs an action", st == 200 and "MHO934" in body.decode(), body[:120].decode())
    n_hist = len(json.loads(admin.request("GET", HUB + "/dashboard/api/history/mho934")[2]))
    st, _, body = admin.request("POST", HUB + "/dashboard/api/call", json.dumps({"device_id": "mho934", "action": "screenshot", "history": False}), api_h)
    hist = json.loads(admin.request("GET", HUB + "/dashboard/api/history/mho934")[2])
    check("auto-refresh screenshots (history: false) are not kept", st == 200 and json.loads(body)["ok"] and len(hist) == n_hist, f"{n_hist} -> {len(hist)}")
    # a whole record of a million points, as a real scope has it: through the hub in one file
    dash = lambda action, args=None: json.loads(admin.request("POST", HUB + "/dashboard/api/call", json.dumps({"device_id": "mho934", "action": action, "args": args or {}, "timeout_ms": 60000}), api_h)[2])  # noqa: E731
    sim.mdepth, sim.fragment = 1_000_000, False
    dash("stop")
    t0 = time.monotonic()
    r = dash("get_waveform", {"channel": "CHAN3", "mode": "RAW", "output": "file", "file_type": "npy"})
    f = next((c for c in r.get("content") or [] if c["type"] == "file"), None)
    data = base64.b64decode(f["data"]) if f else b""
    check("dashboard: a waveform of 1,000,000 points comes as a whole file", len(data) == 4_000_128 and data[:6] == b"\x93NUMPY" and f["name"] == "CHAN3_RAW.npy", f"{len(data)} bytes, {time.monotonic() - t0:.1f} s, {str(r)[:200]}")
    r = json.loads(text_of(mcp.tool("call", device_id="mho934", action="get_waveform", args={"channel": "CHAN3", "mode": "RAW", "output": "spectrum", "max_hz": 100000}, timeout_ms=60000)))
    check("spectrum of 1,000,000 points: 10 kHz, 2 Vpp", [round(p["hz"], -2) for p in r["spectrum"]["peaks"]] == [10000] and abs(r["spectrum"]["peaks"][0]["vpp_v"] - 2) < 0.02, f"{time.monotonic() - t0:.1f} s {str(r)[:300]}")
    sim.mdepth, sim.fragment = 10000, True
    dash("run")
    st, _, body = admin.request("POST", HUB + "/dashboard/api/call", json.dumps({"device_id": "mho934", "action": "screenshot"}), api_h)
    hist = json.loads(admin.request("GET", HUB + "/dashboard/api/history/mho934")[2])
    check("manual screenshots are kept", hist[0]["action"] == "screenshot" and hist[0]["caller"] == "dashboard:alice", str(hist[:1])[:200])
    st, _, body = admin.request("POST", HUB + "/dashboard/api/call", json.dumps({"device_id": "mho934", "action": "identify"}), dict(api_h, **{"X-CSRF-Token": "x"}))
    check("control API requires the CSRF token", st == 403)
    st, _, body = Browser().request("POST", HUB + "/dashboard/api/call", json.dumps({"device_id": "mho934", "action": "identify"}), api_h)
    check("control API requires a login", st == 401)
    audit = json.loads(text_of(mcp.tool("get_audit_log", device_id="mho934", limit=3)))
    check("manual calls are audited as dashboard:<login>", audit[0]["caller"] == "dashboard:alice", str(audit[0]))

    # 6 wrong key, key in hello, revoke
    import websockets.sync.client as wsc

    ws_url = HUB.replace("http", "ws") + "/device/connect"
    try:
        wsc.connect(ws_url, additional_headers={"Authorization": "Bearer " + "x" * 43}, proxy=None).close()
        rejected = False
    except Exception as exc:
        rejected = "401" in str(exc)
    check("6. wrong key is rejected (HTTP 401)", rejected)
    key2 = add_device(admin, csrf, "esp32-test")
    manifest = {"vendor": "x", "model": "y", "kind": "power_supply", "description": "", "supports_scpi": False,
                "actions": [{"name": "emergency_stop", "description": "", "input_schema": {"type": "object"}, "mutating": True}]}
    with wsc.connect(ws_url + "?device_id=esp32-test", proxy=None) as c:
        c.send(json.dumps({"type": "hello", "protocol": 1, "device_id": "esp32-test", "agent_version": "esp", "key": "wrong", "manifest": manifest}))
        m1 = json.loads(c.recv(timeout=5))
        check("6. wrong key in hello is rejected", m1.get("code") == "unauthorized", str(m1))
    with wsc.connect(ws_url + "?device_id=esp32-test", proxy=None) as c:
        c.send(json.dumps({"type": "hello", "protocol": 1, "device_id": "esp32-test", "agent_version": "esp", "key": key2, "manifest": manifest}))
        m1 = json.loads(c.recv(timeout=5))
        check("key in hello (ESP32 style) is accepted", m1.get("type") == "welcome", str(m1))
        c.send('{"type":"ping"}')
        check("exact ping gets the auto-response pong", c.recv(timeout=5) == '{"type":"pong"}')
        c.send('{"type":"brand_new"}')
        check("unknown message type answered with error", json.loads(c.recv(timeout=5)).get("code") == "unknown_type")
    # binary frames carry remote-screen data only; a device that offers no remote screen is closed for one
    with wsc.connect(ws_url + "?device_id=esp32-test", proxy=None) as c:
        c.send(json.dumps({"type": "hello", "protocol": 1, "device_id": "esp32-test", "agent_version": "esp", "key": key2, "manifest": manifest}))
        welcome = json.loads(c.recv(timeout=5))
        c.send(bytes([1, 0, 1]) + b"\x00\x00\x00\x01\x65")
        try:
            while True:
                c.recv(timeout=5)
        except Exception:
            pass
        check("a device without a remote screen is closed for a binary frame (4400); the hub offers the feature",
              c.close_code == 4400 and "remote_screen" in welcome.get("features", []), f"{c.close_code} {welcome.get('features')}")

    # a phone changes its network: the old connection only looks alive, and a new one replaces it while a
    # request is on its way. Reading actions go to the new connection; what changes something is not repeated
    m2 = dict(manifest, actions=manifest["actions"] + [
        {"name": "get_info", "description": "", "input_schema": {"type": "object"}, "mutating": False},
        {"name": "blocked", "description": "", "input_schema": {"type": "object"}, "mutating": False, "category": "camera"},
        {"name": "press", "description": "", "input_schema": {"type": "object"}, "mutating": True}])
    hello = json.dumps({"type": "hello", "protocol": 1, "device_id": "esp32-test", "agent_version": "esp", "key": key2, "manifest": m2})

    def request_of(c):
        while True:
            m = json.loads(c.recv(timeout=10))
            if m.get("type") == "request":
                return m

    for action in ("get_info", "blocked", "press"):
        with wsc.connect(ws_url + "?device_id=esp32-test", proxy=None) as c1:
            c1.send(hello)
            c1.recv(timeout=5)
            answer = {}
            t = threading.Thread(target=lambda a=action: answer.update(r=mcp.tool("call", device_id="esp32-test", action=a)))
            t.start()
            first = request_of(c1)
            if action == "blocked":  # the owner takes it away while the request is on its way
                jpost(admin, "/dashboard/api/device/esp32-test/access", csrf, {"action": "blocked", "access": "none"})
            with wsc.connect(ws_url + "?device_id=esp32-test", proxy=None) as c2:
                c2.send(hello)
                order = [json.loads(c2.recv(timeout=10))["type"]]
                if action == "get_info":
                    again = request_of(c2)
                    c2.send(json.dumps({"type": "response", "id": again["id"], "ok": True, "content": [{"type": "text", "text": "still here"}]}))
                    t.join(20)
                    check("a reading action on its way when the device reconnects is answered by the new connection (after its welcome)",
                          order == ["welcome"] and again["action"] == "get_info" and again["id"] != first["id"] and "still here" in text_of(answer["r"]), str(answer)[:300])
                elif action == "blocked":
                    t.join(20)
                    check("a reading action the owner blocked meanwhile is not sent to the new connection",
                          "was not sent again" in text_of(answer["r"]) and "cannot be run" in text_of(answer["r"]), str(answer)[:300])
                else:
                    t.join(20)
                    check("an action that changes something is not repeated: the error says that it may have run",
                          "may or may not have run" in text_of(answer["r"]), str(answer)[:300])

    # a file on the device (a session recording): pieces for the dashboard, never for AI agents, one audit entry
    # per download and none in the history; and a start with sound needs the microphone's choice too
    m3 = dict(manifest, actions=manifest["actions"] + [
        {"name": "record_audio", "description": "", "input_schema": {"type": "object"}, "mutating": False, "category": "microphone"},
        {"name": "session_start", "description": "", "mutating": True, "category": "sessions", "uses": {"audio": "microphone"},
         "input_schema": {"type": "object", "properties": {"audio": {"type": "boolean"}}}},
        {"name": "session_read", "description": "", "mutating": False, "access": "dashboard", "category": "sessions",
         "input_schema": {"type": "object", "properties": {"offset": {"type": "integer"}}}},
        {"name": "leak", "description": "", "input_schema": {"type": "object"}, "mutating": False}])
    blob = bytes(range(256)) * 600  # more than one frame: sent in chunks
    with wsc.connect(ws_url + "?device_id=esp32-test", proxy=None) as c:
        c.send(json.dumps({"type": "hello", "protocol": 1, "device_id": "esp32-test", "agent_version": "esp", "key": key2, "manifest": m3}))
        step = json.loads(c.recv(timeout=5))["chunk_bytes"]
        got = []

        def serve():
            try:
                while True:
                    m = json.loads(c.recv(timeout=20))
                    if m.get("type") != "request":
                        continue
                    got.append(m["action"])
                    if m["action"] in ("session_read", "leak"):
                        n = -(-len(blob) // step)
                        c.send(json.dumps({"type": "response", "id": m["id"], "ok": True, "chunks": n, "content": [{"type": "data", "mime_type": "text/html", "chunked": True}]}))
                        for i in range(n):
                            c.send(json.dumps({"type": "chunk", "id": m["id"], "seq": i, "data_b64": base64.b64encode(blob[i * step:(i + 1) * step]).decode()}))
                    else:
                        c.send(json.dumps({"type": "response", "id": m["id"], "ok": True, "content": [{"type": "text", "text": "started"}]}))
            except Exception:
                pass
        t = threading.Thread(target=serve, daemon=True)
        t.start()
        pieces = [jpost(admin, "/dashboard/api/call", csrf, {"device_id": "esp32-test", "action": "session_read", "args": {"offset": o}})[1] for o in (0, 100, 200)]
        item = pieces[0]["content"][0]
        check("a piece of a file reaches the dashboard whole, as plain data",
              base64.b64decode(item["data"]) == blob and item["mime_type"] == "application/octet-stream" and all(p["ok"] for p in pieces), str(pieces[0])[:200])
        r = mcp.tool("call", device_id="esp32-test", action="session_read")
        r2 = mcp.tool("call", device_id="esp32-test", action="leak")
        check("AI agents get no file: the action is the dashboard's, and file data is left out of any answer",
              r.get("isError") and "dashboard" in text_of(r) and "omitted" in text_of(r2) and len(json.dumps(r2)) < 2000, text_of(r)[:200] + json.dumps(r2)[:200])
        rows = json.loads(admin.request("GET", HUB + "/dashboard/api/activity?device=esp32-test&limit=50")[2])["audit"]
        hist = json.loads(admin.request("GET", HUB + "/dashboard/api/history/esp32-test")[2])
        check("a download is one entry in the activity and none in the history",
              len([a for a in rows if a["action"] == "session_read" and a["ok"]]) == 1 and not any(h["action"] in ("session_read", "leak") for h in hist), str(rows[:5])[:300])
        jpost(admin, "/dashboard/api/device/esp32-test/access", csrf, {"category": "microphone", "access": "dashboard"})
        quiet = mcp.tool("call", device_id="esp32-test", action="session_start", args={"audio": False})
        loud = mcp.tool("call", device_id="esp32-test", action="session_start", args={"audio": True})
        person = jpost(admin, "/dashboard/api/call", csrf, {"device_id": "esp32-test", "action": "session_start", "args": {"audio": True}})[1]
        check("a session with sound follows the microphone's choice for AI agents; a person may",
              not quiet.get("isError") and loud.get("isError") and person["ok"] and got.count("session_start") == 2, f"{text_of(quiet)} {text_of(loud)[:200]} {got}")
        jpost(admin, "/dashboard/api/device/esp32-test/access", csrf, {"category": "microphone", "access": None})

    # two different agents with one device key replace each other: the hub records a warning event
    with wsc.connect(ws_url + "?device_id=esp32-test", proxy=None) as c1:
        c1.send(json.dumps({"type": "hello", "protocol": 1, "device_id": "esp32-test", "agent_version": "agent-one", "key": key2, "manifest": manifest}))
        c1.recv(timeout=5)
        with wsc.connect(ws_url + "?device_id=esp32-test", proxy=None) as c2:
            c2.send(json.dumps({"type": "hello", "protocol": 1, "device_id": "esp32-test", "agent_version": "agent-two", "key": key2, "manifest": manifest}))
            c2.recv(timeout=5)
            ev = json.loads(text_of(mcp.tool("get_events", device_id="esp32-test", level="warning")))
            check("a second agent with the same key: warning event connection_replaced naming both agents",
                  any(e["name"] == "connection_replaced" and e["data"].get("previous_agent") == "agent-one" and e["data"].get("new_agent") == "agent-two" for e in ev), str(ev)[:300])

    kid = next(k["id"] for k in device_detail(admin, "mho934")["keys"] if not k["revoked_at"])
    st, r = jpost(admin, f"/dashboard/api/keys/{kid}/revoke", csrf)
    check("6. revoking the key disconnects the device", st == 200 and r.get("disconnected") is True, str(r))
    t = wait_for(lambda: not (device(mcp) or {}).get("online"), 5)
    check("6. ...device shown offline", t is not None)
    time.sleep(2)
    check("6. agent saw close code 4403", "4403" in agent.log())
    agent.stop()

    # 5 offline detection and reconnect, with a new key
    st, r = jpost(admin, "/dashboard/api/device/mho934/keys", csrf)
    key3 = r["key"]
    agent = AgentProc(key3, sim_port)
    agent.start()
    check("5. agent with new key connects", wait_for(lambda: (device(mcp) or {}).get("online"), 20) is not None)
    agent.stop(signal.SIGKILL)
    t = wait_for(lambda: not (device(mcp) or {}).get("online"), 75)
    check("5. killed agent -> offline within ~60 s", t is not None, f"{t:.1f} s" if t else "")
    agent.start()
    t = wait_for(lambda: (device(mcp) or {}).get("online"), 20)
    check("5. restarted agent reconnects by itself", t is not None)
    time.sleep(1)
    if os.environ.get("E2E_SLOW"):
        agent.proc.send_signal(signal.SIGSTOP)  # hangs: socket stays open, no pings
        t = wait_for(lambda: not (device(mcp) or {}).get("online"), 100, 2)
        check("5. hung agent (no pings) -> offline after ~60 s", t is not None and t > 30, f"{t:.1f} s" if t is not None else "")
        agent.proc.send_signal(signal.SIGCONT)
        t = wait_for(lambda: (device(mcp) or {}).get("online"), 90, 2)
        check("5. resumed agent reconnects", t is not None, f"{t:.1f} s" if t else agent.log()[-1500:])

    # clean shutdown sends no commands
    n = len(sim.commands)
    agent.stop(signal.SIGTERM)
    time.sleep(1)
    check("clean shutdown sends no commands to the instrument", len(sim.commands) == n)
    check("agent logged a clean stop", "stopped" in agent.log())

    # simulated power supply: access levels, hard limits, events, telemetry
    psu_check(admin, csrf, mcp)
    pairing_check(admin, csrf, mcp)
    pc_pairing_check(admin, csrf, mcp)
    camera_check(admin, csrf, mcp)
    microphone_check(admin, csrf, mcp)
    bench_check(admin, csrf)
    app_check(admin, csrf)

    # 10 audit log
    audit = json.loads(text_of(mcp.tool("get_audit_log", device_id="mho934", limit=100)))
    actions = {a["action"] for a in audit}
    check("10. audit log has the requests", {"scpi", "screenshot", "get_settings", "get_waveform", "emergency_stop"} <= actions, str(sorted(actions)))
    check("10. audit log records the caller and refusals", any(a["caller"] == "alice" and not a["ok"] and "read-only" in (a["error"] or "") for a in audit))
    act = json.loads(admin.request("GET", HUB + "/dashboard/api/activity?limit=500")[2])
    check("10. the activity API has the audit log", any(a["action"] == "get_waveform" for a in act["audit"]), str(act)[:200])
    act = json.loads(admin.request("GET", HUB + "/dashboard/api/activity?device=mho934&errors=1")[2])
    rows = act["audit"]
    check("10. activity filter: errors only", rows and all(not r["ok"] for r in rows) and any("read-only" in (r["error"] or "") for r in rows), f"{len(rows)} rows")
    delete_device(admin, csrf, "esp32-test")

    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
