"""Run e2e/browser_check.js with the fake GitHub from e2e.py (GitHub login mode)."""
import http.server
import json
import os
import subprocess
import tempfile
import sys
import threading

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import e2e  # noqa: E402

gh = http.server.ThreadingHTTPServer(("127.0.0.1", e2e.FAKE_GH_PORT), e2e.FakeGitHub)
threading.Thread(target=gh.serve_forever, daemon=True).start()

# A simulated power supply for the checks that need a live device (toggles, alarms on the cards).
b = e2e.Browser()
e2e.dashboard_login(b, "alice")
csrf = e2e.csrf_of(b)
e2e.delete_device(b, csrf, "psu-browser")  # left over from an earlier run (a 404 otherwise)
key = e2e.add_device(b, csrf, "psu-browser")
agent = e2e.PsuAgent(key)
cfg = open(agent.cfg).read().replace('id = "psu-sim"', 'id = "psu-browser"')
# simulated phone sensors in the same agent: the level panel
e2e.delete_device(b, csrf, "level-browser")
lkey = e2e.add_device(b, csrf, "level-browser")
cfg += f'\n[[device]]\nid = "level-browser"\ndriver = "sim_sensors"\nkey = "{lkey}"\n[device.options]\ntelemetry_period_s = 0.5\n'
# a simulated microphone in the same agent: the microphone card
e2e.delete_device(b, csrf, "mic-browser")
mkey = e2e.add_device(b, csrf, "mic-browser")
cfg += f'\n[[device]]\nid = "mic-browser"\ndriver = "sim_microphone"\nkey = "{mkey}"\n'
# a simulated phone in the same agent: camera, sensors and microphone as one device
e2e.delete_device(b, csrf, "phone-browser")
pkey = e2e.add_device(b, csrf, "phone-browser")
cfg += f'\n[[device]]\nid = "phone-browser"\ndriver = "sim_phone"\nkey = "{pkey}"\n[device.options.sensors]\ntelemetry_period_s = 0.5\n'
with open(agent.cfg, "w") as f:
    f.write(cfg)
agent.start()
# A simulated scope whose remote screen is switched on (the agent runs the stand-in web control).
e2e.delete_device(b, csrf, "scope-screen")
skey = e2e.add_device(b, csrf, "scope-screen")
scope = e2e.AgentProc(skey, 0, device_id="scope-screen")
cfg = open(scope.cfg).read().replace("port = 0\n", "port = 0\nsimulate = true\nremote_screen = true\n").replace("level = \"INFO\"", "level = \"DEBUG\"")
with open(scope.cfg, "w") as f:
    f.write(cfg)
scope.start()
# A stand-in for the Android app's dashboard-only app_update (the App update card).
e2e.delete_device(b, csrf, "app-update")
ukey = e2e.add_device(b, csrf, "app-update")
udir = tempfile.mkdtemp(prefix="benchlink-upd-")
with open(os.path.join(udir, "agent.toml"), "w") as f:
    f.write(f'[hub]\nurl = "{e2e.HUB.replace("http://", "ws://")}"\n[[device]]\nid = "app-update"\ndriver = "app_update_standin"\nkey = "{ukey}"\n')
updater = subprocess.Popen([e2e.AGENT_PY, os.path.join(os.path.dirname(os.path.abspath(__file__)), "update_standin.py"), os.path.join(udir, "agent.toml")],
                           env=dict(os.environ, NO_PROXY="localhost,127.0.0.1"), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
try:
    env = dict(os.environ, BENCHLINK_PSU_DEVICE="psu-browser", BENCHLINK_LEVEL_DEVICE="level-browser", BENCHLINK_MIC_DEVICE="mic-browser", BENCHLINK_PHONE_DEVICE="phone-browser", BENCHLINK_SCREEN_DEVICE="scope-screen", BENCHLINK_UPDATE_DEVICE="app-update")
    rc = subprocess.run(["node", os.path.join(os.path.dirname(os.path.abspath(__file__)), "browser_check.js")], env=env).returncode
finally:
    agent.stop()
    scope.stop()
    updater.terminate()
    e2e.delete_device(b, csrf, "scope-screen")
    # devices the JS check created; normally it deletes its own, but not when it fails half-way
    for d in json.loads(b.request("GET", e2e.HUB + "/dashboard/api/devices")[2]):
        if d["id"].startswith("browser-"):
            e2e.delete_device(b, csrf, d["id"])
    e2e.delete_device(b, csrf, "psu-browser")
    e2e.delete_device(b, csrf, "level-browser")
    e2e.delete_device(b, csrf, "mic-browser")
    e2e.delete_device(b, csrf, "app-update")
sys.exit(rc)
