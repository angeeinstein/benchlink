"""The single-file agent (agent/dist/benchlink-agent.pyzw) with its window, against the local Worker.

Creates two devices in the dashboard, writes an agent.toml for them (a scope with the built-in
simulator and the simulated power supply), starts the .pyzw with a Python that has no packages
installed (-S: websockets must come from inside the file), lets the window start the agent and
checks that both devices are online. Needs Tk and a display (CI: xvfb-run).

    agent/.venv/bin/python e2e/single_file_check.py        (wrangler dev must be running)
"""

import html
import http.server
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import e2e  # noqa: E402

sys.path.insert(0, os.path.join(e2e.ROOT, "agent"))
from benchlink_agent import config  # noqa: E402

PYZW = os.path.join(e2e.ROOT, "agent", "dist", "benchlink-agent.pyzw")
PYTHON = os.environ.get("SINGLE_FILE_PYTHON", "/usr/bin/python3")


def main() -> int:
    gh = http.server.ThreadingHTTPServer(("127.0.0.1", 8790), e2e.FakeGitHub)
    threading.Thread(target=gh.serve_forever, daemon=True).start()
    b = e2e.Browser()
    page = e2e.dashboard_login(b, "alice")
    csrf = e2e.csrf_of(page)
    keys = {}
    for did in ("single-scope", "single-psu"):
        if f'data-device="{did}"' in page:
            e2e.dash_post(b, "/dashboard/devices/delete", csrf, device_id=did)
        p = e2e.dash_post(b, "/dashboard/devices/new", csrf, device_id=did)
        keys[did] = html.unescape(re.search(r'<div class="key">([^<]+)</div>', p).group(1))
    tmp = tempfile.mkdtemp(prefix="benchlink-single-")
    cfg = os.path.join(tmp, "agent.toml")
    config.save_data(cfg, {"hub": {"url": e2e.HUB.replace("http", "ws")}, "logging": {"file": "agent.log"}, "device": [
        {"id": "single-scope", "driver": "rigol_mho", "key": keys["single-scope"], "simulate": True},
        {"id": "single-psu", "driver": "sim_psu", "key": keys["single-psu"]},
    ]})
    env = dict(os.environ, NO_PROXY="localhost,127.0.0.1", XDG_CONFIG_HOME=os.path.join(tmp, "settings"))
    cmd = [PYTHON, "-S", PYZW, "gui", "-c", cfg, "--autostart", "--selftest", "15", "--expect-connected"]
    proc = subprocess.Popen(cmd, env=env, stderr=subprocess.PIPE, text=True)
    ok = True
    try:
        online = e2e.wait_for(lambda: {d["id"]: d["online"] for d in json.loads(b.request("GET", e2e.HUB + "/dashboard/api/devices")[2])
                                       if d["id"] in keys} == {k: True for k in keys}, 12)
        ok &= e2e.check("single file: both devices online through the window's agent", online is not None)
        st, _, body = b.request("POST", e2e.HUB + "/dashboard/api/call", json.dumps({"device_id": "single-scope", "action": "identify"}),
                                {"Content-Type": "application/json", "X-CSRF-Token": csrf, "Origin": e2e.HUB})
        ok &= e2e.check("single file: the built-in simulated scope answers", st == 200 and "MHO934" in body.decode(), body[:120].decode())
        err = proc.communicate(timeout=60)[1]
        ok &= e2e.check("single file: window self-test passed (no errors, all connected)", proc.returncode == 0, err[-500:])
        ok &= e2e.check("single file: log file written next to agent.toml", os.path.getsize(os.path.join(tmp, "agent.log")) > 0)
        time.sleep(1)
        devs = {d["id"]: d["online"] for d in json.loads(b.request("GET", e2e.HUB + "/dashboard/api/devices")[2]) if d["id"] in keys}
        ok &= e2e.check("single file: devices offline after the window closed", not any(devs.values()), str(devs))
        c = subprocess.run([PYTHON, "-S", PYZW, "conform", "--help"], capture_output=True, text=True, timeout=30)
        ok &= e2e.check("single file: the device test tool starts (conform --help)", c.returncode == 0 and "--skip" in c.stdout, c.stderr[-300:])
    finally:
        if proc.poll() is None:
            proc.kill()
        for did in keys:
            e2e.dash_post(b, "/dashboard/devices/delete", csrf, device_id=did)
    failed = [r for r in e2e.results if not r[1]]
    print(f"\n{len(e2e.results) - len(failed)}/{len(e2e.results)} checks passed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
