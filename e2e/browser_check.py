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
# a simulated relay box in the same agent: controls on a bench built from what a device declares
e2e.delete_device(b, csrf, "relay-browser")
rkey = e2e.add_device(b, csrf, "relay-browser")
cfg += f'\n[[device]]\nid = "relay-browser"\ndriver = "sim_relay"\nkey = "{rkey}"\n'
# a simulated charger: the job panels (charge, programs, recordings)
e2e.delete_device(b, csrf, "jobs-browser")
jkey = e2e.add_device(b, csrf, "jobs-browser")
cfg += f'\n[[device]]\nid = "jobs-browser"\ndriver = "sim_charger"\nkey = "{jkey}"\n[device.options]\nnoise = 0\ncharge_s = 8\nstep_s = 0.3\n'
# a second simulated supply, with the optional parts of the panel: locked, Release STOP, OVP and OCP
e2e.delete_device(b, csrf, "latch-browser")
latkey = e2e.add_device(b, csrf, "latch-browser")
cfg += f'\n[[device]]\nid = "latch-browser"\ndriver = "sim_psu"\nkey = "{latkey}"\n[device.options]\nstop_latch = true\nnoise = 0\nlocal_url = "http://192.0.2.10:8080/ui"\n'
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
# A stand-in for a phone's session recordings (the Sessions card).
e2e.delete_device(b, csrf, "session-browser")
sesskey = e2e.add_device(b, csrf, "session-browser")
recorder = subprocess.Popen([e2e.AGENT_PY, os.path.join(os.path.dirname(os.path.abspath(__file__)), "session_standin.py"), e2e.HUB.replace("http://", "ws://"), "session-browser", sesskey],
                            env=dict(os.environ, NO_PROXY="localhost,127.0.0.1"), stdout=subprocess.DEVNULL)
try:
    parts = {"PSU": "psu-browser", "LEVEL": "level-browser", "MIC": "mic-browser", "PHONE": "phone-browser", "SCREEN": "scope-screen", "UPDATE": "app-update", "RELAY": "relay-browser", "SESSION": "session-browser", "LATCH": "latch-browser", "JOBS": "jobs-browser"}
    # BENCHLINK_PARTS="PSU" or "LEVEL,MIC,...": only these parts, e.g. to run two halves side by side, each
    # on a hub of its own (default: all)
    only = [x for x in os.environ.get("BENCHLINK_PARTS", "").split(",") if x]
    if unknown := set(only) - set(parts):
        sys.exit(f"BENCHLINK_PARTS: unknown {sorted(unknown)}, known {sorted(parts)}")
    env = dict(os.environ, **{f"BENCHLINK_{k}_DEVICE": v for k, v in parts.items() if not only or k in only})
    rc = subprocess.run(["node", os.path.join(os.path.dirname(os.path.abspath(__file__)), "browser_check.js")], env=env).returncode
finally:
    agent.stop()
    scope.stop()
    updater.terminate()
    recorder.terminate()
    e2e.delete_device(b, csrf, "scope-screen")
    # devices the JS check created; normally it deletes its own, but not when it fails half-way
    for d in json.loads(b.request("GET", e2e.HUB + "/dashboard/api/devices")[2]):
        if d["id"].startswith("browser-"):
            e2e.delete_device(b, csrf, d["id"])
    e2e.delete_device(b, csrf, "psu-browser")
    e2e.delete_device(b, csrf, "latch-browser")
    e2e.delete_device(b, csrf, "jobs-browser")
    e2e.delete_device(b, csrf, "level-browser")
    e2e.delete_device(b, csrf, "mic-browser")
    e2e.delete_device(b, csrf, "phone-browser")
    e2e.delete_device(b, csrf, "relay-browser")
    e2e.delete_device(b, csrf, "app-update")
    e2e.delete_device(b, csrf, "session-browser")
sys.exit(rc)
