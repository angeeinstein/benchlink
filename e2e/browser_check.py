"""Run e2e/browser_check.js with the fake GitHub from e2e.py (GitHub login mode)."""
import html
import http.server
import json
import re
import os
import subprocess
import tempfile
import sys
import threading

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import e2e  # noqa: E402

gh = http.server.ThreadingHTTPServer(("127.0.0.1", 8790), e2e.FakeGitHub)
threading.Thread(target=gh.serve_forever, daemon=True).start()
DOWNLOAD = os.path.join(tempfile.mkdtemp(prefix="benchlink-dl-"), "download.toml")

# A simulated power supply for the checks that need a live device (toggles, alarms on the cards).
b = e2e.Browser()
page = e2e.dashboard_login(b, "alice")
csrf = e2e.csrf_of(page)
if 'data-device="psu-browser"' in page:
    e2e.dash_post(b, "/dashboard/devices/delete", csrf, device_id="psu-browser")
page = e2e.dash_post(b, "/dashboard/devices/new", csrf, device_id="psu-browser")
key = html.unescape(re.search(r'<div class="key">([^<]+)</div>', page).group(1))
agent = e2e.PsuAgent(key)
cfg = open(agent.cfg).read().replace('id = "psu-sim"', 'id = "psu-browser"')
with open(agent.cfg, "w") as f:
    f.write(cfg)
agent.start()
try:
    env = dict(os.environ, BENCHLINK_PSU_DEVICE="psu-browser", BENCHLINK_DOWNLOAD_PATH=DOWNLOAD)
    rc = subprocess.run(["node", os.path.join(os.path.dirname(os.path.abspath(__file__)), "browser_check.js")], env=env).returncode
finally:
    agent.stop()
    # devices the JS check created; normally it deletes its own, but not when it fails half-way
    for d in json.loads(b.request("GET", e2e.HUB + "/dashboard/api/devices")[2]):
        if d["id"].startswith("browser-"):
            e2e.dash_post(b, "/dashboard/devices/delete", csrf, device_id=d["id"])
    e2e.dash_post(b, "/dashboard/devices/delete", csrf, device_id="psu-browser")
# the downloaded agent config must be a valid agent.toml for the agent (tomllib + its checks)
sys.path.insert(0, os.path.join(e2e.ROOT, "agent"))
from benchlink_agent import config as agent_config  # noqa: E402

try:
    cfg = agent_config.load(DOWNLOAD)
    ok = cfg.hub_url.endswith("/device/connect") and cfg.devices[0].driver == "sim_psu" and len(cfg.devices[0].key) == 43
    detail = f"{cfg.hub_url} {cfg.devices[0].id} {cfg.devices[0].driver}"
except Exception as exc:  # noqa: BLE001
    ok, detail = False, str(exc)
print(f"[{'PASS' if ok else 'FAIL'}] agent: downloaded config loads as agent.toml - {detail}")
sys.exit(rc or (0 if ok else 1))
