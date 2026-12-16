"""Run e2e/browser_check.js with the fake GitHub from e2e.py (GitHub login mode)."""
import html
import http.server
import json
import re
import os
import subprocess
import sys
import threading

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import e2e  # noqa: E402

gh = http.server.ThreadingHTTPServer(("127.0.0.1", 8790), e2e.FakeGitHub)
threading.Thread(target=gh.serve_forever, daemon=True).start()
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
    online = e2e.wait_for(lambda: '"id":"psu-browser"' in b.request("GET", e2e.HUB + "/dashboard/api/devices")[2].decode().replace(" ", "")
                          and any(d["id"] == "psu-browser" and d["online"] for d in json.loads(b.request("GET", e2e.HUB + "/dashboard/api/devices")[2])), 20)
    env = dict(os.environ, BENCHLINK_PSU_DEVICE="psu-browser" if online is not None else "")
    rc = subprocess.run(["node", os.path.join(os.path.dirname(os.path.abspath(__file__)), "browser_check.js")], env=env).returncode
finally:
    agent.stop()
    e2e.dash_post(b, "/dashboard/devices/delete", csrf, device_id="psu-browser")
sys.exit(rc)
