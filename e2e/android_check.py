"""The Android app on an emulator against the local Worker (docs/ANDROID_AGENT.md, "Tests").

Needs a running emulator (adb), `wrangler dev` on port 8787 as for e2e.py, and the APK:

    agent/.venv/bin/python e2e/android_check.py android/app/build/outputs/apk/debug/app-debug.apk

Installs and configures the app with the setup script (android/scripts), exactly as on an
instrument, then checks: the device comes online, actions reach the simulated scope (which runs on
this computer; the emulator reaches it at 10.0.2.2), stop and start over ADB, and the agent comes
back by itself after a reboot of the emulator.
"""
import asyncio
import base64
import http.server
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import e2e  # noqa: E402

APK = sys.argv[1] if len(sys.argv) > 1 else os.path.join(e2e.ROOT, "android", "app", "build", "outputs", "apk", "debug", "app-debug.apk")
UPDATE_APK = sys.argv[2] if len(sys.argv) > 2 else ""  # the same app with versionCode 2 (CI builds it), for the update test
UPDATE_CODE, UPDATE_NAME = 2, "0.1.0-update"
SCRIPT = os.path.join(e2e.ROOT, "android", "scripts", "benchlink-android-setup.sh")
DEVICE = "android-scope"
CAM = "android-cam"  # the same app also runs a phone device (driver phone: the emulator's cameras and sensors)
SIM_PORT = 5599
HOST_FROM_EMULATOR = "10.0.2.2"  # the computer running the emulator, as seen from inside it

results: list[bool] = []


def check(name: str, ok: bool, detail: str = "") -> None:
    results.append(ok)
    print(f"[{'PASS' if ok else 'FAIL'}] {name}" + (f" - {detail}" if detail and not ok else ""), flush=True)


def adb(*args: str, timeout: float = 120) -> str:
    return subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout).stdout


def ui_dump() -> str:
    """The screen's UI hierarchy, freshly dumped: never an earlier dump's file (on Android 14 a dump can
    fail while the screen keeps changing, e.g. the Phone tab's live values); tried a few times."""
    last = ""
    for _ in range(4):
        adb("shell", "rm", "-f", "/sdcard/ui.xml")
        last = adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        ui = adb("shell", "cat", "/sdcard/ui.xml")
        if "<hierarchy" in ui:
            return ui
        time.sleep(1)
    print(f"note: uiautomator dump failed: {last.strip()[:200]}")
    return ""


def script(*args: str, timeout: float = 300) -> subprocess.CompletedProcess:
    """The setup script; one that hangs is a failed check (and exit code 124 for its caller), with where it
    stopped and what Android logged, instead of ending the whole run."""
    try:
        return subprocess.run(["sh", SCRIPT, *args], capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired as e:
        out = e.stdout.decode(errors="replace") if isinstance(e.stdout, bytes) else (e.stdout or "")
        err = e.stderr.decode(errors="replace") if isinstance(e.stderr, bytes) else (e.stderr or "")
        # a failed check of its own: a negative check (expects a non-zero exit) must not pass on a hang
        check(f"setup script {' '.join(args)} finishes within {timeout:.0f} s", False, f"its output so far:\n{out[-1500:]}\n{err[-1500:]}")
        print("logcat (package manager and benchlink):\n" + "\n".join(
            ln for ln in adb("logcat", "-d", "-t", "2000").splitlines() if "PackageManager" in ln or "benchlink" in ln or "Installer" in ln
        )[-4000:], flush=True)
        return subprocess.CompletedProcess(e.cmd, 124, out, err)


# the app's release for the self-update test (wrangler dev runs with ANDROID_RELEASE_URL=http://127.0.0.1:8791)
release_files: dict[str, bytes] = {}


class Release(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        data = release_files.get(self.path.lstrip("/"))
        self.send_response(200 if data is not None else 404)
        self.send_header("Content-Length", str(len(data or b"")))
        self.end_headers()
        self.wfile.write(data or b"")

    def log_message(self, *a):
        pass


threading.Thread(target=http.server.ThreadingHTTPServer(("127.0.0.1", 8791), Release).serve_forever, daemon=True).start()

gh = http.server.ThreadingHTTPServer(("127.0.0.1", 8790), e2e.FakeGitHub)
threading.Thread(target=gh.serve_forever, daemon=True).start()
b = e2e.Browser()
e2e.dashboard_login(b, "alice")
csrf = e2e.csrf_of(b)
api_h = {"Content-Type": "application/json", "X-CSRF-Token": csrf, "Origin": e2e.HUB}
e2e.delete_device(b, csrf, DEVICE)
key = e2e.add_device(b, csrf, DEVICE)
e2e.delete_device(b, csrf, CAM)
cam_key = e2e.add_device(b, csrf, CAM)

sim = subprocess.Popen([e2e.AGENT_PY, "-m", "benchlink_agent.sim.fake_rigol", "--host", "0.0.0.0", "--port", str(SIM_PORT)],
                       env=dict(os.environ, PYTHONPATH=os.path.join(e2e.ROOT, "agent")))

# the stand-in for the scope's web control (remote screen), on this computer as well
sys.path.insert(0, os.path.join(e2e.ROOT, "agent"))
from benchlink_agent.drivers.rigol_mho import arb_text  # noqa: E402
from benchlink_agent.sim.fake_webcontrol import FakeWebControl  # noqa: E402
from websockets.asyncio.client import connect  # noqa: E402

web_loop = asyncio.new_event_loop()
threading.Thread(target=web_loop.run_forever, daemon=True).start()
web = FakeWebControl()
WEB_PORT = asyncio.run_coroutine_threadsafe(web.start("0.0.0.0", 0), web_loop).result(10)


async def watch_screen() -> tuple[int, str, str]:
    """Opens the remote screen like the dashboard: screen bytes received, and the stand-in's colour
    before and after a tap."""
    cookie = "; ".join(f"{k}={v}" for k, v in next(iter(b.cookies.values())).items())
    url = e2e.HUB.replace("http", "ws") + f"/dashboard/api/device/{DEVICE}/screen?csrf={csrf}"
    async with connect(url, additional_headers={"Cookie": cookie, "Origin": e2e.HUB}, proxy=None) as w:
        n, before, t0 = 0, "", time.time()
        while time.time() - t0 < 8:
            try:
                m = await asyncio.wait_for(w.recv(), 0.5)
            except asyncio.TimeoutError:
                continue
            if isinstance(m, bytes):
                n += len(m)
                if not before and n > 2000:
                    before = web.colour
                    for ev in ("down", "up"):
                        await w.send(json.dumps({"type": "input", "event": ev, "x": 500, "y": 300}))
        return n, before, web.colour


def online() -> bool:
    st, _, body = b.request("GET", e2e.HUB + f"/dashboard/api/devices?id={DEVICE}")
    return st == 200 and bool(json.loads(body)[0].get("online"))


def wait_for(cond, seconds: float) -> bool:
    end = time.time() + seconds
    while time.time() < end:
        if cond():
            return True
        time.sleep(1)
    return False


def strings(value) -> list[str]:
    """Every string inside a decoded JSON value (answers compared as text, not as escaped JSON)."""
    if isinstance(value, str):
        return [value]
    if isinstance(value, dict):
        value = list(value.values())
    if isinstance(value, list):
        return [t for v in value for t in strings(v)]
    return []


def call(action: str, args: dict | None = None, timeout_ms: int | None = None, device: str = DEVICE, confirmed: bool = False) -> dict:
    req = {"device_id": device, "action": action, "args": args or {}, "confirmed": confirmed, **({"timeout_ms": timeout_ms} if timeout_ms else {})}
    st, _, body = b.request("POST", e2e.HUB + "/dashboard/api/call", json.dumps(req), api_h)
    return json.loads(body) if st == 200 else {"ok": False, "error": f"HTTP {st}: {body[:200]!r}"}


def screenshots() -> None:
    """A screenshot of each of the app's tabs, for people to look at (CI keeps them as the run's
    artifact). Last in the run: large transfers over ADB must not disturb the checks (adb reverse)."""
    shots = os.environ.get("BENCHLINK_SCREENSHOTS")
    if not shots:
        return
    os.makedirs(shots, exist_ok=True)
    adb("shell", "am", "start", "-n", "io.github.angeeinstein.benchlink/.app.MainActivity")
    time.sleep(3)
    level = adb("shell", "getprop", "ro.build.version.sdk").strip()
    for tab in ("This phone", "Instruments", "Activity", "Dashboard", "Settings"):
        node = next((n for n in re.findall(r"<node [^>]*>", ui_dump()) if f'content-desc="{tab}"' in n), None)
        if node is None:
            continue
        x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node).groups())
        adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
        time.sleep(2)
        png = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=30).stdout
        with open(os.path.join(shots, f"api{level}-{tab.lower().replace(' ', '-')}.png"), "wb") as f:
            f.write(png)


def network() -> None:
    """Waits until the emulator reaches this computer. The Android 14 emulator (its network is a virtual
    Wi-Fi) once came up without one: every connection failed at once, for the whole run. Its Wi-Fi is then
    switched off and on once; the state it was in is printed. Only that: the checks below decide."""
    if int(adb("shell", "getprop", "ro.build.version.sdk").strip() or 0) < 29:
        return
    port = urllib.parse.urlsplit(e2e.HUB).port or 80
    last = ""

    def reached() -> bool:
        nonlocal last
        last = adb("shell", f"timeout 5 nc -w 2 {HOST_FROM_EMULATOR} {port} </dev/null 2>&1; echo rc=$?").strip()
        return "rc=" in last and not last.endswith("rc=1")  # 1: refused or no way there; 124: connected, and nothing more came

    if wait_for(reached, 40):
        return
    print(f"note: the emulator does not reach {HOST_FROM_EMULATOR}:{port} ({last}); its Wi-Fi is switched off and on")
    print(adb("shell", "ip addr show wlan0; ip route show table all | grep -v local; cmd wifi status")[-2500:])
    adb("shell", "svc", "wifi", "disable")
    time.sleep(3)
    adb("shell", "svc", "wifi", "enable")
    print("note: the network is there now" if wait_for(reached, 60) else f"note: still no network ({last})", flush=True)


try:
    cfg = os.path.join(tempfile.mkdtemp(prefix="benchlink-android-"), "agent.toml")
    hub_ws = e2e.HUB.replace("http://", "ws://").replace("localhost", HOST_FROM_EMULATOR).replace("127.0.0.1", HOST_FROM_EMULATOR)
    # The app talks to "its" scope at 127.0.0.1 as on the MHO900: adb reverse forwards that port to the
    # simulated scope on this computer. upload_arb needs it (the app writes only for its own scope).
    def config(extra: str = "") -> str:
        return (f'[hub]\nurl = "{hub_ws}"\n\n[[device]]\nid = "{DEVICE}"\ndriver = "rigol_mho"\nkey = "{key}"\n'
                f'host = "127.0.0.1"\nport = {SIM_PORT}\narb_upload = true\n'
                f'remote_screen = true\nremote_screen_url = "ws://{HOST_FROM_EMULATOR}:{WEB_PORT}"\n' + extra +
                f'\n[[device]]\nid = "{CAM}"\ndriver = "phone"\nkey = "{cam_key}"\n[device.options]\nfeatures = ["camera", "sensors"]\n'
                f'[device.options.camera]\nwidth = 640\nheight = 480\nwarmup_s = 0.5\n')

    def reverse() -> None:
        adb("reverse", f"tcp:{SIM_PORT}", f"tcp:{SIM_PORT}")

    # a writable /data/UserData as on the MHO900 (whose firmware lets apps write there): root, and
    # SELinux permissive on this test emulator only
    print("root:", adb("root").strip())
    adb("wait-for-device", timeout=120)
    time.sleep(2)
    print(adb("shell", "mkdir -p /data/UserData && chmod 777 /data/UserData && (setenforce 0 || true) && ls -ld /data/UserData").strip())
    network()
    reverse()
    with open(cfg, "w") as f:
        f.write(config())

    print("Android", adb("shell", "getprop", "ro.build.version.release").strip(), "API", adb("shell", "getprop", "ro.build.version.sdk").strip())
    r = script("-a", APK, cfg)
    print(r.stdout[-1500:], r.stderr[-1500:])
    check("setup script installs the app and hands over the configuration", r.returncode == 0 and "ok: saved, 2 device(s): android-scope, android-cam" in r.stdout, r.stdout[-300:] + r.stderr[-300:])
    check("the device comes online in the dashboard", wait_for(online, 60))

    res = call("identify")
    check("identify reaches the scope through the app", res.get("ok") is True and "RIGOL" in json.dumps(res), json.dumps(res)[:300])
    res = call("screenshot")
    check("a screenshot (a large answer, sent in chunks) comes through the app",
          res.get("ok") is True and any(c.get("type") == "image" for c in res.get("content", [])), json.dumps(res)[:300])
    res = call("get_waveform", {"channel": "CHAN1"})
    summary = next((c["data"].get("summary", {}) for c in res.get("content", []) if c.get("type") == "json"), {})
    check("get_waveform: the 1 kHz square wave of the simulated scope", res.get("ok") is True and abs((summary.get("frequency_hz") or 0) - 1000) < 20, json.dumps(res)[:400])
    res = call("emergency_stop")
    check("emergency stop through the app", res.get("ok") is True and "SOURce1:OUTPut:STATe OFF" in json.dumps(res), json.dumps(res)[:300])

    # the phone device in the same app (driver phone: camera and sensors as one device): the emulator's
    # cameras through Android's camera API, its sensors through the sensor API
    check("the phone device comes online too (one app, several devices)", wait_for(lambda: call("get_info", device=CAM).get("ok") is True, 60))
    phone = next((c["data"] for c in call("get_info", device=CAM).get("content", []) if c.get("type") == "json"), {})
    # the measurements come with the camera and sensors (docs/MEASURE.md)
    check("phone: get_info has a section per feature", phone.get("features") == ["camera", "sensors", "measure", "sessions", "series"] and "measure" in phone, json.dumps(phone)[:300])
    hw = next((c["data"] for c in call("get_hardware", device=CAM).get("content", []) if c.get("type") == "json"), {})
    back = hw.get("camera", {}).get("back", {})
    check("phone: get_hardware tells what the camera and the sensors can do", "level" in back and "high_speed_video" in back and hw.get("sensors", {}).get("accel", {}).get("max_rate_hz", 0) > 0,
          json.dumps(hw)[:600])
    fastest = phone.get("sensors", {}).get("max_rate_hz")
    check("sensors: the fastest rate is the phone's own", fastest == max(hw["sensors"][k].get("max_rate_hz", 0) for k in ("accel", "gyro") if k in hw["sensors"]), f"{fastest} {json.dumps(hw.get('sensors'))[:300]}")
    res = call("record", {"seconds": 1, "rate_hz": fastest}, device=CAM)
    check("sensors: a recording at that rate works", res.get("ok") is True, json.dumps(res)[:300])
    # a session: the emulator's sensors into files on the phone, read back in part and as a whole file
    def data_of(r: dict) -> dict:
        return next((c["data"] for c in r.get("content", []) if c.get("type") == "json"), {})

    res = call("session_start", {"name": "emulator", "rate_hz": 50}, device=CAM)
    started = data_of(res)
    time.sleep(3)
    call("session_mark", {"text": "here"}, device=CAM)
    done = data_of(call("session_stop", device=CAM))
    accel = next((f for f in done.get("files", []) if f["name"] == "acceleration.csv"), {})
    check("sessions: a recording with the phone's sensors, a mark and its files", started.get("state") == "recording" and done.get("ended_by") == "stopped"
          and [m["text"] for m in done.get("marks", [])] == ["here"] and accel.get("bytes", 0) > 500 and not done.get("problems"), json.dumps(res)[:300] + json.dumps(done)[:600])
    part = data_of(call("session_sensors", {"sensor": "acceleration", "from_s": 1, "to_s": 2}, device=CAM))
    check("sessions: a time range of it", 10 <= part.get("samples", 0) <= 70, json.dumps(part)[:300])
    res = call("session_read", {"session": done.get("session", ""), "file": "acceleration.csv"}, device=CAM)
    raw = base64.b64decode(next((c["data"] for c in res.get("content", []) if c.get("type") == "data"), ""))
    check("sessions: the whole file for the download", raw.startswith(b"t_s,x_m_s2") and len(raw) == accel.get("bytes"), json.dumps(res)[:200])
    info = phone.get("camera", {})
    names = [c.get("id") for c in info.get("cameras", [])]
    check("camera: get_info lists the phone's cameras by where they face", "back" in names and info.get("backend") == "android", json.dumps(info)[:300])
    res = call("capture", device=CAM, confirmed=True)
    check("camera: without the permission it says how to allow it", res.get("ok") is False and "pm grant" in json.dumps(res), json.dumps(res)[:300])
    adb("shell", "pm", "grant", "io.github.angeeinstein.benchlink", "android.permission.CAMERA")
    if int(adb("shell", "getprop", "ro.build.version.sdk").strip() or "0") >= 33:
        # Android 13+: the app asks once for notifications when it opens; allowed here as the owner would,
        # so the dialog does not cover the app's own screens in the checks below
        adb("shell", "pm", "grant", "io.github.angeeinstein.benchlink", "android.permission.POST_NOTIFICATIONS")
    if int(adb("shell", "getprop", "ro.build.version.sdk").strip() or "0") >= 30:
        # Android 11+: a service started in the background (the setup script) may use the camera only
        # once the app was on the screen; the app then starts it again as a camera service, as on a
        # phone where the owner opens the app after allowing the camera
        adb("shell", "input", "keyevent", "224")
        adb("shell", "input", "keyevent", "82")
        adb("shell", "am", "start", "-n", "io.github.angeeinstein.benchlink/.app.MainActivity")
        time.sleep(5)
        check("Android 11+: the app opened once, the service runs again with the camera",
              wait_for(online, 60) and wait_for(lambda: call("get_info", device=CAM).get("ok") is True, 60))
        adb("shell", "input", "keyevent", "3")  # home: the checks run with the app in the background
    # Stop in the app's notification (somebody in the room): what emergency_stop leaves running ends too
    call("session_start", {"name": "stopped at the phone"}, device=CAM)
    offered = wait_for(lambda: '"Stop"' in adb("shell", "dumpsys", "notification", "--noredact"), 20)
    adb("shell", "am", "startservice", "-n", "io.github.angeeinstein.benchlink/.app.AgentService", "-a", "io.github.angeeinstein.benchlink.STOP_RECORDING")
    ended = wait_for(lambda: data_of(call("session_info", device=CAM)).get("ended_by") == "stopped on the phone", 15)
    check("the notification offers Stop while something records, and it ends the session", offered and ended,
          f"offered {offered}, ended {ended}: {json.dumps(call('session_info', device=CAM))[:400]}")

    def emulator_camera_crashed(label: str) -> bool:
        """True (once the camera service is back) if the emulator's own camera driver crashed: the Android 6
        image's media server dies now and then in goldfish_dma_write, also without the app. A check that
        failed then is run once more; the crash stays in the log above."""
        if "goldfish_dma_write" not in adb("logcat", "-d", "-t", "3000"):
            return False
        print(f"note: the emulator's camera driver crashed during '{label}' (goldfish_dma_write in its media server); once more")
        adb("logcat", "-c")
        time.sleep(10)
        return True

    def jpeg_ok(res: dict, max_w: int, max_h: int) -> bool:
        meta = next((c["data"] for c in res.get("content", []) if c.get("type") == "json"), {})
        w, h = meta.get("width") or 0, meta.get("height") or 0
        # upright: a camera mounted at 90° (as on the Android 14 emulator) gives the size turned
        fits = (0 < w <= max_w and 0 < h <= max_h) or (0 < w <= max_h and 0 < h <= max_w)
        return res.get("ok") is True and any(c.get("type") == "image" and c.get("mime_type") == "image/jpeg" for c in res.get("content", [])) and fits

    def size_of(res: dict) -> str:
        meta = next((c["data"] for c in res.get("content", []) if c.get("type") == "json"), {})
        return f"{meta.get('width')}x{meta.get('height')} "

    res = call("capture", device=CAM, confirmed=True, timeout_ms=60_000)
    if not jpeg_ok(res, 640, 480) and emulator_camera_crashed("capture"):
        res = call("capture", device=CAM, confirmed=True, timeout_ms=60_000)

    def cam_log() -> str:
        """Android's camera log lines, for a failed camera check (the error codes behind the message)."""
        all_lines = adb("logcat", "-d", "-t", "3000").splitlines()
        crash = [ln for ln in all_lines if " F DEBUG " in ln or "Fatal signal" in ln][:16]  # a crash of the camera driver
        lines = [ln for ln in all_lines if "amera" in ln or "benchlink" in ln and "picture" in ln]
        return "\n    " + "\n    ".join(crash + lines[-30:])

    shot_ok = jpeg_ok(res, 640, 480)
    check("camera: capture gives a JPEG within the asked size", shot_ok, size_of(res) + json.dumps(res)[:300] + ("" if shot_ok else cam_log()))
    for other in [n for n in names if n != "back"][:1]:
        res = call("capture", {"camera": other, "width": 320, "height": 240}, device=CAM, confirmed=True, timeout_ms=60_000)
        def other_ok_of(res: dict) -> bool:
            return res.get("ok") is True and any(c.get("type") == "image" for c in res.get("content", []))
        if not other_ok_of(res) and emulator_camera_crashed(f"capture {other}"):
            res = call("capture", {"camera": other, "width": 320, "height": 240}, device=CAM, confirmed=True, timeout_ms=60_000)
        other_ok = other_ok_of(res)
        check(f"camera: the {other} camera too", other_ok, json.dumps(res)[:300] + ("" if other_ok else cam_log()))

    # watching a display: part of the picture, a short series, and waiting for a change (the phone's
    # camera only; the emulator's camera shows a moving scene or a still one: either answer is fine)
    res = call("capture", {"crop": {"x": 0.25, "y": 0.25, "w": 0.5, "h": 0.5}, "width": 320, "height": 240, "exposure_ev": -1}, device=CAM, confirmed=True, timeout_ms=60_000)
    if not jpeg_ok(res, 320, 320) and emulator_camera_crashed("capture crop"):
        res = call("capture", {"crop": {"x": 0.25, "y": 0.25, "w": 0.5, "h": 0.5}, "width": 320, "height": 240, "exposure_ev": -1}, device=CAM, confirmed=True, timeout_ms=60_000)
    check("camera: capture with crop gives the part, no larger than asked", jpeg_ok(res, 320, 320), json.dumps(res)[:300] + ("" if jpeg_ok(res, 320, 320) else cam_log()))
    res = call("capture", {"count": 2, "interval_s": 0, "width": 320, "height": 240}, device=CAM, confirmed=True, timeout_ms=90_000)
    if res.get("ok") is not True and emulator_camera_crashed("capture count"):
        res = call("capture", {"count": 2, "interval_s": 0, "width": 320, "height": 240}, device=CAM, confirmed=True, timeout_ms=90_000)
    series = [c for c in res.get("content", []) if c.get("type") == "image"]
    check("camera: capture with count gives that many pictures in one answer", res.get("ok") is True and len(series) == 2, json.dumps(res)[:300])
    res = call("wait_for_change", {"timeout_s": 4, "crop": {"x": 0.0, "y": 0.0, "w": 1.0, "h": 0.5}, "width": 320, "height": 240}, device=CAM, confirmed=True, timeout_ms=60_000)
    if res.get("ok") is not True and emulator_camera_crashed("wait_for_change"):
        res = call("wait_for_change", {"timeout_s": 4, "crop": {"x": 0.0, "y": 0.0, "w": 1.0, "h": 0.5}, "width": 320, "height": 240}, device=CAM, confirmed=True, timeout_ms=60_000)
    meta = next((c["data"] for c in res.get("content", []) if c.get("type") == "json"), {})
    check("camera: wait_for_change answers with changed (true or false) and a picture", res.get("ok") is True and isinstance(meta.get("changed"), bool)
          and any(c.get("type") == "image" for c in res.get("content", [])), json.dumps(res)[:300] + ("" if res.get("ok") else cam_log()))
    # by hand, as far as each emulator's camera says it goes: the camera itself reports how it exposed
    back = next((c for c in info.get("cameras", []) if c.get("id") == "back"), {})
    _, _, body = b.request("GET", e2e.HUB + f"/dashboard/api/device/{CAM}")
    offered = next(a for a in json.loads(body)["manifest"]["actions"] if a["name"] == "capture")["input_schema"]["properties"]
    if "exposure_ms" in back:
        (ms0, ms1), (iso0, iso1) = back["exposure_ms"], back["iso"]
        want = {"exposure_ms": min(max(8.0, ms0), ms1), "iso": min(max(200, iso0), iso1)}
        def by_hand(args: dict) -> dict:
            res = call("capture", {"width": 320, "height": 240, **args}, device=CAM, confirmed=True, timeout_ms=60_000)
            if res.get("ok") is not True and emulator_camera_crashed("capture by hand"):
                res = call("capture", {"width": 320, "height": 240, **args}, device=CAM, confirmed=True, timeout_ms=60_000)
            return res
        # an automatic picture says how it was exposed as well
        res = by_hand({})
        m = data_of(res)
        check("camera: an automatic picture says how it was exposed", jpeg_ok(res, 320, 320) and m.get("exposure_ms", 0) > 0 and m.get("iso", 0) > 0, json.dumps(m) + str(res.get("error")) + ("" if res.get("ok") else cam_log()))
        res = by_hand(want)
        m = data_of(res)
        check("camera: by hand it exposes as asked (exposure_ms, iso)", jpeg_ok(res, 320, 320) and abs(m.get("exposure_ms", 0) - want["exposure_ms"]) < 0.1 * want["exposure_ms"] and m.get("iso") == want["iso"],
              json.dumps([want, m]) + str(res.get("error")))
        res = by_hand({"exposure_ms": want["exposure_ms"]})
        m = data_of(res)
        check("camera: a picture exposed as asked has no warning", "warning" not in m, json.dumps(m))
        check("camera: with only the exposure time given the ISO follows", jpeg_ok(res, 320, 320) and iso0 <= m.get("iso", -1) <= iso1 and abs(m.get("exposure_ms", 0) - want["exposure_ms"]) < 0.1 * want["exposure_ms"],
              json.dumps(m) + str(res.get("error")))
    else:
        res = call("capture", {"exposure_ms": 10}, device=CAM, confirmed=True, timeout_ms=60_000)
        check("camera: a camera without exposure by hand offers and takes none", "exposure_ms" not in offered and res.get("ok") is False, json.dumps(back)[:300] + json.dumps(res)[-200:])
    if back.get("white_balance"):
        res = call("capture", {"white_balance": back["white_balance"][0], "width": 320, "height": 240}, device=CAM, confirmed=True, timeout_ms=60_000)
        check("camera: a fixed white balance", jpeg_ok(res, 320, 320), json.dumps(res)[-300:])

    # the flicker of a light: on cameras with exposure by hand. The emulated scene has no lamp, so this checks
    # that the frames come and are worked through, not what is found; a camera that does not tell its row time
    # says how to calibrate it, and a scene without the light does not calibrate it
    actions = [a["name"] for a in json.loads(body)["manifest"]["actions"]]
    lenses = data_of(call("get_hardware", device=CAM, timeout_ms=60_000)).get("camera", {})
    tells = [n for n, c in lenses.items() if c.get("rolling_shutter_time") and c.get("manual_exposure")]
    if "measure_flicker" in actions:
        res = call("measure_flicker", device=CAM, confirmed=True, timeout_ms=60_000)
        m = data_of(res)
        told = res.get("ok") is True and m.get("flicker") in (True, False) and m.get("row_time_us", 0) > 0 and m.get("range_hz", [0, 0])[1] > 1000
        untold = not tells and "known_hz" in str(res.get("error"))
        check("camera: measure_flicker looks at the light, or says how to calibrate the camera", told or untold, json.dumps(res)[:700] + cam_log())
        if untold:
            res = call("measure_flicker", {"known_hz": 1000}, device=CAM, confirmed=True, timeout_ms=60_000)
            check("camera: without the light of known frequency nothing is calibrated", res.get("ok") is False and "not calibrated" in str(res.get("error")), json.dumps(res)[:500])
    else:
        check("camera: no measure_flicker where no camera has exposure by hand", not any(c.get("manual_exposure") for c in lenses.values()), json.dumps(lenses)[:500])

    # a picture series (docs/SERIES.md): the app's camera again and again, its contact sheet, a single picture;
    # then one that watches for changes, with a picture for somebody else in between
    def has_jpeg(res: dict) -> bool:
        return res.get("ok") is True and any(c.get("type") == "image" and c.get("mime_type") == "image/jpeg" for c in res.get("content", []))

    def take_series() -> tuple[bool, str]:
        res = call("series_start", {"name": "emulator", "every_s": 2, "width": 320, "height": 240}, device=CAM, confirmed=True, timeout_ms=60_000)
        if not has_jpeg(res):
            return False, "start: " + json.dumps(res)[-300:]
        time.sleep(9)
        sheet = call("series_sheet", {"columns": 2}, device=CAM, confirmed=True, timeout_ms=60_000)
        m = data_of(sheet)
        one = call("series_picture", {"n": 2}, device=CAM, confirmed=True)
        done = data_of(call("series_stop", device=CAM, timeout_ms=60_000))
        ok = jpeg_ok(sheet, 1600, 3200) and m.get("columns") == 2 and len(m.get("shown", [])) >= 2 and jpeg_ok(one, 320, 320) and done.get("ended_by") == "stopped" and not done.get("problems")
        return ok, json.dumps([m, done])[:900] + size_of(sheet) + size_of(one)

    def watch_series() -> tuple[bool, str]:
        res = call("series_start", {"on_change": True, "width": 320, "height": 240, "crop": {"x": 0.25, "y": 0.25, "w": 0.5, "h": 0.5}}, device=CAM, confirmed=True, timeout_ms=60_000)
        if not has_jpeg(res):
            return False, "start: " + json.dumps(res)[-300:]
        # how it looks when the watching begins: a picture made of a camera frame
        began = wait_for(lambda: data_of(call("series_info", device=CAM)).get("pictures", 0) >= 2, 30)
        shot = call("capture", {"width": 320, "height": 240}, device=CAM, confirmed=True, timeout_ms=60_000)
        time.sleep(3)
        done = data_of(call("series_stop", device=CAM, timeout_ms=60_000))
        last = call("series_picture", device=CAM, confirmed=True)
        return began and jpeg_ok(shot, 320, 320) and jpeg_ok(last, 320, 320) and done.get("ended_by") == "stopped" and not done.get("problems"), json.dumps(shot)[:200] + json.dumps(done)[:700] + size_of(last)

    def film_clip() -> tuple[bool, str]:
        res = call("clip_record", {"seconds": 1, "name": "clip"}, device=CAM, confirmed=True, timeout_ms=90_000)
        m = data_of(res)
        if not has_jpeg(res) or m.get("pictures", 0) < 5:
            return False, "film: " + json.dumps(res)[-700:]
        n = m["pictures"]
        sheet = call("series_sheet", {"from_n": 2, "to_n": 4, "crop": {"x": 0, "y": 0, "w": 0.5, "h": 0.5}}, device=CAM, confirmed=True, timeout_ms=60_000)
        last = call("series_picture", {"n": n}, device=CAM, confirmed=True, timeout_ms=60_000)
        ok = 0.5 < m["duration_s"] < 1.5 and len(m["shown"]) == min(12, n) and has_jpeg(sheet) and [p["n"] for p in data_of(sheet)["shown"]] == [2, 3, 4] and jpeg_ok(last, 1920, 1920)
        return ok, json.dumps([m, data_of(sheet), data_of(last)])[:1200] + size_of(last) + str(sheet.get("error")) + str(last.get("error"))

    def expose_long() -> tuple[bool, str]:
        asked = data_of(call("long_exposure", {"seconds": 600}, device=CAM, confirmed=True, timeout_ms=60_000))
        if asked.get("started") is not False or asked.get("would_take") != "10 min":
            return False, "asked back: " + json.dumps(asked)
        res = call("long_exposure", {"seconds": 5, "width": 640, "height": 480, "name": "light"}, device=CAM, confirmed=True, timeout_ms=60_000)
        if not has_jpeg(res) or "until" not in data_of(res):
            return False, "start: " + json.dumps(res)[-500:]
        wait_for(lambda: data_of(call("series_info", device=CAM)).get("state") == "done", 60)
        m = data_of(call("series_info", device=CAM))
        last = call("series_picture", device=CAM, confirmed=True)
        long = m.get("long", {})
        return m.get("ended_by") == "complete" and long.get("frames", 0) >= 2 and 0 < long.get("light_s", 0) <= 6 and jpeg_ok(last, 640, 640), json.dumps(m)[:900] + size_of(last) + str(last.get("error"))

    films = "clip_record" in actions
    exposes = "long_exposure" in actions
    check("long exposure: offered where a camera has exposure by hand", exposes == any(c.get("manual_exposure") for c in lenses.values()), json.dumps(lenses)[:600])
    check("clips: offered where a camera has video sizes", films, json.dumps(lenses)[:600])
    for label, fn in ((("clips: a short video, read frame by frame", film_clip),) if films else ()) + ((("long exposure: light of many frames in one picture", expose_long),) if exposes else ()) + (("series: pictures by themselves, read as a contact sheet and one by one", take_series),
                      ("series: watching for changes, with the camera free for others in between", watch_series)):
        good, said = fn()
        if not good:
            call("series_stop", device=CAM, timeout_ms=60_000)
        if not good and emulator_camera_crashed(label):
            good, said = fn()
        check(label, good, said + ("" if good else cam_log()))

    # the app's own Test picture button, tapped as on a phone (it crashed the app on every tap: the
    # app had no main-thread dispatcher for its coroutines)
    adb("shell", "svc", "power", "stayon", "true")
    adb("shell", "input", "keyevent", "224")
    adb("shell", "input", "keyevent", "82")
    adb("shell", "am", "start", "-n", "io.github.angeeinstein.benchlink/.app.MainActivity")
    app_ui = [""]

    def ui_has(pattern: str, tap: bool = False, unless: str | None = None) -> bool:
        """True once a node matching pattern is on the screen (tapped if asked); else scrolls the app down a
        bit, unless a node matching `unless` is on the screen (waiting for it to change)."""
        app_ui[0] = ui_dump()
        for node in re.findall(r"<node [^>]*>", app_ui[0]):
            if re.search(pattern, node, re.IGNORECASE):
                if tap:
                    x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node).groups())
                    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                return True
        if not (unless and re.search(unless, app_ui[0], re.IGNORECASE)):
            adb("shell", "input", "swipe", "150", "400", "150", "250", "300")  # the page scrolls: a small phone screen
        return False

    # the app's tabs (a bar at the bottom on a phone): the camera's test picture is in the Phone tab
    tabs = wait_for(lambda: all(re.search(f'content-desc="{t}"', app_ui[0]) for t in ("This phone", "Instruments", "Activity", "Dashboard", "Settings"))
                    or not ui_has(r'content-desc="Settings"'), 30)
    check("app: the tabs This phone, Instruments, Activity and Dashboard are there, Settings behind the gear", tabs,
          " | ".join(re.findall(r'(?:text|content-desc)="([^"]+)"', app_ui[0]))[:600])
    wait_for(lambda: ui_has(r'content-desc="This phone"', tap=True), 30)

    def on_phone_tab(pattern: str) -> bool:
        """True once [pattern] shows; else the Phone tab is tapped again (on Android 14 the app showed the
        dashboard after the first tap: it may still have been loading, or the app opened on it again)."""
        if ui_has(pattern):
            return True
        ui_has(r'content-desc="This phone"', tap=True)
        time.sleep(1)
        return False

    check("app: This phone has a tile per sensor, with its switch (the emulator's accelerometer: Tilt and motion)",
          wait_for(lambda: on_phone_tab(r'text="Tilt and motion"'), 45), " | ".join(re.findall(r'text="([^"]+)"', app_ui[0]))[:600])
    # a switch tapped: the Phone tab is built again where it was scrolled to (not back at the top)
    def dump() -> None:
        app_ui[0] = ui_dump()

    def tilt_row() -> tuple[int, int, int] | None:
        """The y of the "Tilt and motion" tile's title and the centre of its switch, if on the screen."""
        nodes = re.findall(r"<node [^>]*>", app_ui[0])
        t = next((n for n in nodes if 'text="Tilt and motion"' in n), None)
        sw = next((n for n in nodes if 'class="android.widget.Switch"' in n and 'content-desc="Tilt and motion"' in n), None)
        if t is None or sw is None:
            return None
        y1 = int(re.search(r'bounds="\[\d+,(\d+)\]', t).group(1))
        a1, b1, a2, b2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', sw).groups())
        return y1, (b1 + b2) // 2, (a1 + a2) // 2
    if 'text="Camera"' in app_ui[0]:  # still at the top: scrolled a bit, so that a jump back would show
        adb("shell", "input", "swipe", "150", "400", "150", "250", "300")
        dump()
        if tilt_row() is None:
            adb("shell", "input", "swipe", "150", "250", "150", "400", "300")
            dump()
    kept = []
    for _ in range(2):  # off and on again: what it shares stays as it was
        before = tilt_row()
        if before is None:
            break
        adb("shell", "input", "tap", str(before[2]), str(before[1]))
        time.sleep(4)  # built again at once, and again after the agent restarted
        dump()
        after = tilt_row()
        kept.append(after is not None and abs(after[0] - before[0]) < 60)
    check("app: a tile's switch keeps the page where it was scrolled to", kept == [True, True],
          f"{kept} " + " | ".join(re.findall(r'text="([^"]+)"', app_ui[0]))[:400])
    adb("shell", "input", "swipe", "150", "250", "150", "1200", "200")  # back to the top of This phone
    opened = wait_for(lambda: ui_has(r'text="Camera"', tap=True) and wait_for(lambda: ui_has(r'text="Test picture"'), 10), 60)
    tapped = opened and wait_for(lambda: ui_has(r'text="Test picture"', tap=True), 60)
    check("app: the Camera tile opens its page, with a Test picture button", tapped,
          " | ".join(re.findall(r'text="([^"]+)"', app_ui[0]))[:600])
    shown = wait_for(lambda: ui_has(r"as the dashboard gets it", unless=r"taking a picture|no picture:"), 60)
    if not shown and emulator_camera_crashed("Test picture") and wait_for(lambda: ui_has(r'text="Test picture"', tap=True), 30):
        shown = wait_for(lambda: ui_has(r"as the dashboard gets it", unless=r"taking a picture|no picture:"), 60)
    check("app: Test picture shows the picture the dashboard would get (and the app keeps running)",
          shown and adb("shell", "pidof io.github.angeeinstein.benchlink").strip() != "",
          " | ".join(re.findall(r'text="([^"]+)"', app_ui[0]))[:600])
    adb("shell", "input", "keyevent", "3")  # home: the rest runs with the app in the background, as on the scope

    res = call("capture", device=CAM, timeout_ms=60_000)
    if not res.get("ok") and emulator_camera_crashed("capture"):
        res = call("capture", device=CAM, timeout_ms=60_000)
    check("camera: a person in the dashboard takes a picture without a confirmation (DEVICE_MODEL.md section 4)", res.get("ok") is True, json.dumps(res)[:300])
    orient: dict = {}

    def tilted() -> bool:
        orient.update(call("get_orientation", device=CAM))
        return orient.get("ok") is True
    check("phone: the same device reads the emulator's sensors (tilt)", wait_for(tilted, 30), json.dumps(orient)[:300])

    # measurements on the phone (docs/MEASURE.md): the sensors at full rate, computed on the phone
    res = call("measure", {"pipeline": {"steps": [{"id": "g", "formula": "hypot(acc.x, acc.y, acc.z)"}, {"id": "s", "type": "stats", "input": "g"}],
                                        "duration_s": 2, "rate_hz": 50}}, device=CAM, timeout_ms=60_000)
    rep = next((c["data"] for c in res.get("content", []) if c.get("type") == "json"), {})
    samples = rep.get("inputs", {}).get("acc", {}).get("samples", 0)
    mean_g = (rep.get("steps", {}).get("s") or {}).get("mean") or 0
    # the emulators' virtual accelerometer of a phone lying still reports only now and then (constant
    # values: Android 6 gave 18 in 2 s), a real phone 50 a second or more
    check("measure: the phone measures its accelerometer for 2 s and computes on the spot (about 9.8 m/s²)",
          res.get("ok") is True and rep.get("state") == "done" and samples >= 5 and 8 < mean_g < 12, json.dumps(res)[:400])
    # a camera area in the background: start, status while it runs, the result
    def cam_measure() -> dict:
        return call("measure_start", {"preset": "led_blink", "params": {"seconds": 3}, "camera": {"crop": {"x": 0.4, "y": 0.4, "w": 0.2, "h": 0.2}}}, device=CAM, timeout_ms=30_000)
    res = cam_measure()
    check("measure_start: a camera measurement starts in the background", res.get("ok") is True, json.dumps(res)[:300])
    time.sleep(2)
    st = call("measure_status", device=CAM)
    st_data = next((c["data"] for c in st.get("content", []) if c.get("type") == "json"), {})
    check("measure_status: answers while it runs", st.get("ok") is True and st_data.get("state") in ("running", "done"), json.dumps(st)[:300])
    res = call("measure_result", {"wait_s": 20}, device=CAM, timeout_ms=60_000)
    rep = next((c["data"] for c in res.get("content", []) if c.get("type") == "json"), {})
    if rep.get("error") and emulator_camera_crashed("measure camera"):
        cam_measure()
        res = call("measure_result", {"wait_s": 20}, device=CAM, timeout_ms=60_000)
        rep = next((c["data"] for c in res.get("content", []) if c.get("type") == "json"), {})
    frames = rep.get("inputs", {}).get("cam", {}).get("samples", 0)
    check("measure_result: the camera area's brightness frame by frame (more than 10 frames in 3 s)",
          rep.get("state") == "done" and not rep.get("error") and frames > 10 and "cam.bright" in rep.get("curves", {}),
          json.dumps(res)[:400] + ("" if frames > 10 else cam_log()))

    n, before, after = asyncio.run(watch_screen())
    check("remote screen: the app relays the web control's screen", n > 2000, f"{n} bytes")
    check("remote screen: a tap reaches the web control through the app", before != "" and after != before, f"{before} -> {after}")

    # raw SCPI with generator setpoints: the path that crashed the app on Android 7.1 (named regex groups)
    for cmd in (":SOURce1:VOLTage:AMPLitude 1", ":SOUR1:FREQ 2000", ":SOUR1:VOLT:OFFS 0.5", ":SOUR1:VOLT:HIGH 2", ":SOUR1:VOLT:LOW -1",
                ":SOUR1:FUNC SIN;VOLT 1.5"):
        res = call("scpi", {"command": cmd})
        check(f"scpi {cmd}: answered, with the generator read-back", res.get("ok") is True and "generator_readback" in json.dumps(res), json.dumps(res)[:300])
    check("the app is still running after the generator setpoints (no crash)", adb("shell", "pidof io.github.angeeinstein.benchlink").strip() != "")

    # upload_arb on the emulator's /data/UserData, then load it like on the scope (acceptance test of
    # the MHO934 field test: a 100-value triangle, then an XY figure from two files)
    tri = [1 - 2 * abs(i / 50 - 1) for i in range(100)]  # -1 .. 1 .. -0.96
    res = call("upload_arb", {"name": "e2e-tri", "values": tri})
    out = next((c["data"] for c in res.get("content", []) if c.get("type") == "json"), {})
    path = "/data/UserData/benchlink_e2e-tri.csv"
    check("upload_arb writes a .csv through the app", res.get("ok") is True and out.get("file") == path
          and (out.get("original_points"), out.get("written_points"), out.get("mode")) == (100, 16384, "0644"), json.dumps(res)[:300])
    check("...readable by the scope's own app (0644)", adb("shell", f"ls -l {path}").startswith("-rw-r--r--"), adb("shell", f"ls -l {path}").strip())
    check("...with the same 16384 numbers as the PC agent writes", adb("shell", f"cat {path}").replace("\r", "") == arb_text(tri))
    res = call("upload_arb", {"name": "e2e-tri", "values": [1, 2]})
    check("...and never overwrites it", res.get("ok") is False and "never overwritten" in json.dumps(res), json.dumps(res)[:300])
    res = call("upload_arb", {"name": "e2e-y", "values": [0, 1, 0, -1]})
    check("a second file for an XY figure", res.get("ok") is True, json.dumps(res)[:300])
    res = call("scpi", {"command": ':SOURce1:LOAD:ARBitrary "C:/benchlink_e2e-tri.csv"'})
    check("a quoted load path (ignored by the scope) is refused", res.get("ok") is False and "quoted" in json.dumps(res), json.dumps(res)[:300])
    t0 = time.monotonic()
    r1 = call("scpi", {"command": out.get("load_with", "").replace("<n>", "1")})
    r2 = call("scpi", {"command": ":SOURce2:LOAD:ARBitrary C:/benchlink_e2e-y.csv"})
    took = time.monotonic() - t0
    funcs = [strings(call("scpi", {"command": f":SOURce{n}:FUNCtion?"})) for n in (1, 2)]
    check("both loads reach the scope, the second 1.5 s after the first (the scope drops closer ones)",
          r1.get("ok") is True and r2.get("ok") is True and took >= 1.5 and all(any(t.strip() == "ARB" for t in f) for f in funcs),
          f"{took:.2f} s {funcs}")

    # generator limits from the config: refused before anything is sent
    limited = cfg + ".limits"
    with open(limited, "w") as f:
        f.write(config("[device.options]\ngenerator_max_vpp = 5\ngenerator_max_frequency_hz = 1000000\n"))
    r = script("-a", APK, limited)
    check("a config with generator limits is accepted", r.returncode == 0, r.stdout[-300:])
    wait_for(lambda: call("identify").get("ok") is True, 60)
    for cmd in (":SOURce1:VOLTage:AMPLitude 6", ":SOUR1:FREQ 2MHz", ":SOUR1:VOLT:HIGH 2", ":SOUR1:FUNC SIN;VOLT 10"):
        res = call("scpi", {"command": cmd})
        check(f"limits: {cmd} refused", res.get("ok") is False and "refused" in json.dumps(res), json.dumps(res)[:300])
    res = call("scpi", {"command": ":SOUR1:VOLT:AMPL 2"})
    check("limits: a value within them goes through", res.get("ok") is True, json.dumps(res)[:300])
    crashes = adb("logcat", "-d", "-b", "crash")
    check("no crash of the app in the whole run so far", "io.github.angeeinstein.benchlink" not in crashes, crashes[-800:])

    # an older connect link (a key in the link, benchlink://connect): the app no longer connects with
    # it and says to pair instead (docs/DEVICE_MODEL.md section 1)
    adb("shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", "'benchlink://connect?hub=ws%3A%2F%2Fx&id=old-connect-link&key=k'")
    time.sleep(3)
    check("an older connect link connects nothing (the app runs on as before)", "old-connect-link" not in script("status").stdout.split("--- log ---")[0]
          and call("get_info", device=CAM).get("ok") is True)

    # the Activity tab: what benchlink did on this phone, and who asked (here the dashboard: get_info just now)
    listed = wait_for(lambda: ui_has(r'content-desc="Activity"', tap=True) and wait_for(lambda: ui_has(r'text="get_info'), 10), 60)
    check("activity: the Activity tab lists the requests and who sent them (the dashboard)",
          listed and re.search(r'text="Dashboard \(', app_ui[0]) is not None, " | ".join(re.findall(r'text="([^"]+)"', app_ui[0]))[:600])

    # removing one device in the app's Settings (after asking): it goes offline, the others run on
    def cam_online() -> bool:
        st, _, body = b.request("GET", e2e.HUB + f"/dashboard/api/devices?id={CAM}")
        return st == 200 and bool(json.loads(body)) and bool(json.loads(body)[0].get("online"))
    wait_for(lambda: ui_has(r'content-desc="Settings"', tap=True), 20)  # the gear in the top bar
    # Settings lists the devices; each opens its own page, which has Remove
    opened = wait_for(lambda: ui_has(f'content-desc="{CAM}"', tap=True) and wait_for(lambda: ui_has(f'content-desc="Remove {CAM}"'), 30), 60)
    check("remove: Settings lists the devices, each opens its page", opened,
          "described: " + " | ".join(re.findall(r'content-desc="([^"]+)"', app_ui[0])) + " · texts: " + " | ".join(re.findall(r'text="([^"]+)"', app_ui[0]))[:500])
    asked = wait_for(lambda: ui_has(f'content-desc="Remove {CAM}"', tap=True) and
                     wait_for(lambda: ui_has(f"Remove {CAM}\\?", unless=f"Remove {CAM}"), 10), 30)
    check("remove: the device's page has Remove, and it asks first", asked,
          " | ".join(re.findall(r'text="([^"]+)"', app_ui[0]))[:600])
    wait_for(lambda: ui_has(r'text="Remove"', tap=True, unless=f"Remove {CAM}"), 20)
    check("remove: the removed device goes offline", wait_for(lambda: not cam_online(), 60))
    check("remove: the other device runs on (the scope)", wait_for(lambda: call("identify").get("ok") is True, 60))
    status = script("status").stdout.split("--- log ---")[0]  # the devices it runs (the log still names it)
    check("remove: it is gone from the app's configuration", CAM not in status and DEVICE in status, status[:500])
    adb("shell", "input", "keyevent", "3")

    st, _, body = b.request("GET", e2e.HUB + f"/dashboard/api/device/{DEVICE}")
    version = (json.loads(body).get("device") or {}).get("agent_version") if st == 200 else None
    check("the app reports its version (benchlink-android/<versionName>)", bool(version) and version.startswith("benchlink-android/") and version != "benchlink-android/0.1.0", str(version))

    status = script("status").stdout
    check("status over ADB shows the connection", "running" in status and "connected" in status, status[:500])

    empty = cfg + ".empty"
    open(empty, "w").close()
    bad = script("-a", APK, empty)  # an empty file is no configuration: refused before anything is installed
    check("an empty configuration file is refused before the update; the app runs on", bad.returncode == 2 and "Installing" not in bad.stdout and online(), (bad.stdout + bad.stderr)[-300:])
    broken = cfg + ".broken"
    with open(broken, "w") as g:
        g.write("[hub\nurl = ")
    bad = script("-a", APK, broken)  # the app refuses it and starts itself again after the update
    check("a broken configuration is refused; after the update the app runs on with the old one", bad.returncode != 0 and "Installing" in bad.stdout and wait_for(online, 20), (bad.stdout + bad.stderr)[-300:])

    nodriver = cfg + ".nodriver"
    with open(cfg) as f, open(nodriver, "w") as g:
        g.write(f.read().replace('driver = "rigol_mho"', 'driver = "no_such_driver"'))
    bad = script("-a", APK, nodriver)
    check("a configuration the app cannot run (unknown driver) is refused too; the old one keeps running",
          bad.returncode != 0 and "no_such_driver" in bad.stdout + bad.stderr and wait_for(online, 20), bad.stdout[-300:])

    script("stop")
    check("stop over ADB takes the device offline", wait_for(lambda: not online(), 30))
    script("start")
    check("start over ADB brings it back", wait_for(online, 60))

    # after a reboot the agent starts by itself (boot receiver)
    adb("reboot")
    time.sleep(5)
    adb("wait-for-device", timeout=300)
    wait_for(lambda: adb("shell", "getprop", "sys.boot_completed").strip() == "1", 300)
    reverse()  # adb's port forwarding does not survive the reboot
    # the hub may still show the old connection for a moment: wait for an answer from the new one
    check("after a reboot the agent comes back by itself and works", wait_for(lambda: call("identify").get("ok") is True, 180),
          json.dumps(call("identify"))[:300])

    # self-update from the dashboard (action app_update, dashboard only): a newer release through the hub,
    # Android's installer on the screen, a tap on Install, and the app back by itself with the new version
    if UPDATE_APK:
        import hashlib

        with open(UPDATE_APK, "rb") as f:
            apk = f.read()
        def release(sha: str) -> None:
            release_files["benchlink-agent.apk"] = apk
            release_files["benchlink-agent.json"] = json.dumps({"version_code": UPDATE_CODE, "version_name": UPDATE_NAME, "sha256": sha, "size": len(apk)}).encode()

        def data(res: dict) -> dict:
            return next((c["data"] for c in res.get("content", []) if c.get("type") == "json"), {})

        release(hashlib.sha256(apk).hexdigest())
        res = call("app_update_check")
        v = data(res)
        check("app_update: a newer release is offered", res.get("ok") is True and v.get("newer") is True
              and v.get("latest", {}).get("version_code") == UPDATE_CODE, json.dumps(res)[:300])
        api = int(adb("shell", "getprop", "ro.build.version.sdk").strip() or "0")

        def allow_installs(on: bool) -> None:
            """Unknown sources: the global switch up to Android 7, the app's own permission from Android 8."""
            adb("shell", "settings", "put", "secure", "install_non_market_apps", "1" if on else "0")
            if api >= 26:
                adb("shell", "appops", "set", "io.github.angeeinstein.benchlink", "REQUEST_INSTALL_PACKAGES", "allow" if on else "deny")

        allow_installs(False)
        res = call("app_update", timeout_ms=180_000)
        check("app_update: with unknown sources blocked it says so (nothing downloaded, nothing on the screen)",
              res.get("ok") is False and "unknown sources" in json.dumps(res), json.dumps(res)[:300])
        allow_installs(True)  # as on the MHO934
        release("0" * 64)
        res = call("app_update", timeout_ms=180_000)
        check("app_update: a damaged download (SHA-256) is refused", res.get("ok") is False and "SHA-256" in json.dumps(res), json.dumps(res)[:300])
        release(hashlib.sha256(apk).hexdigest())

        # the app's own Settings: it checks by itself, and Download puts the checked APK into Downloads
        def in_settings() -> bool:
            adb("shell", "input", "keyevent", "224")
            adb("shell", "am", "start", "-n", "io.github.angeeinstein.benchlink/.app.MainActivity")
            time.sleep(2)
            wait_for(lambda: ui_has(r'content-desc="Settings"', tap=True), 20)
            return wait_for(lambda: ui_has(r'content-desc="Download the update"'), 60)
        found = in_settings()
        check("app: Settings says that a newer version is available", found and f"version {UPDATE_NAME} is available" in app_ui[0],
              " | ".join(re.findall(r'text="([^"]+)"', app_ui[0]))[:600])
        if 23 <= api <= 28:  # the storage permission of these versions (asked for by the app; its dialog is Android's own)
            for p in ("READ", "WRITE"):  # writing works only with both; the dialog grants them together
                adb("shell", "pm", "grant", "io.github.angeeinstein.benchlink", f"android.permission.{p}_EXTERNAL_STORAGE")
        wait_for(lambda: ui_has(r'content-desc="Download the update"', tap=True), 30)
        saved = wait_for(lambda: ui_has(r'content-desc="Open Downloads"', unless="downloading|saved|not saved"), 90)
        name = f"/sdcard/Download/benchlink-{UPDATE_NAME}.apk"
        size = adb("shell", f"wc -c < '{name}'").strip()
        check("app: Download saves the release's APK in Downloads, whole", saved and size == str(len(apk)),
              f"{size!r} of {len(apk)}; " + " | ".join(re.findall(r'text="([^"]+)"', app_ui[0]))[:600])
        adb("shell", "rm", "-f", name)
        adb("shell", "input", "keyevent", "3")
        adb("shell", "svc", "power", "stayon", "true")  # keep the screen on: the installer shows there
        adb("shell", "input", "keyevent", "224")
        adb("shell", "input", "keyevent", "82")
        res = call("app_update", timeout_ms=180_000)
        check("app_update: download checked, Android's installer opens", res.get("ok") is True and "Install" in json.dumps(res), json.dumps(res)[:400])

        last_ui = [""]

        def tap_install() -> bool:
            """Taps Install (or Next) in Android's installer, as the owner would; True once it is gone."""
            adb("shell", "input", "keyevent", "224")  # the screen may have gone dark and locked again
            adb("shell", "input", "keyevent", "82")
            ui = ui_dump()
            last_ui[0] = ui
            for node in re.findall(r"<node [^>]*>", ui):
                # Android 6 and 7: the installer's own button; newer ones: a dialog's (Install, Update)
                ok = ('packageinstaller:id/ok_button"' in node
                      or (re.search(r'resource-id="[\w.]*:id/button1"', node) is not None and "packageinstaller" in ui))
                if ok and 'enabled="true"' in node:
                    x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node).groups())
                    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                    time.sleep(2)
                    return False
            return "<hierarchy" in ui and "packageinstaller" not in ui

        t0 = time.time()
        if api >= 29:
            # Android 10+: an app in the background may not open the installer; its notification does
            def tap_notification() -> bool:
                adb("shell", "cmd", "statusbar", "expand-notifications")
                time.sleep(1)
                ui = ui_dump()
                node = next((n for n in re.findall(r"<node [^>]*>", ui) if 'text="benchlink update ready"' in n), None)
                if node is None:
                    return False
                x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node).groups())
                adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                return True
            check("Android 10+: the notification \"benchlink update ready\" is there and opens the installer", wait_for(tap_notification, 30))
        shown = wait_for(lambda: "packageinstaller" in adb("shell", "dumpsys", "activity", "activities"), 30)
        check("the installer asks on the instrument's screen", shown, adb("shell", "dumpsys", "activity", "activities")[-600:])
        wait_for(tap_install, 60)

        def new_version() -> bool:
            st, _, body = b.request("GET", e2e.HUB + f"/dashboard/api/device/{DEVICE}")
            dev = (json.loads(body).get("device") or {}) if st == 200 else {}
            return dev.get("online") is True and dev.get("agent_version") == f"benchlink-android/{UPDATE_NAME}"

        back = wait_for(new_version, 120)
        screen = " ".join(sorted(set(re.findall(r'(?:text|resource-id)="([^"]+)"', last_ui[0]))))[:600]
        check("after Install the app restarts by itself with the new version (MY_PACKAGE_REPLACED, not the 15-min watchdog)",
              back, f"{time.time() - t0:.0f} s; last screen: {screen or last_ui[0][:300]}")
        jobs = adb("shell", "dumpsys", "jobscheduler")
        # the component is written short or in full depending on the Android version
        ours = [ln.strip() for ln in jobs.splitlines() if "WatchdogJob" in ln and "io.github.angeeinstein.benchlink" in ln]
        check("the watchdog job survives the update", bool(ours), " | ".join(ours)[:400] or " | ".join(ln.strip() for ln in jobs.splitlines() if "benchlink" in ln)[:600] or jobs[:600])
        res = call("app_update_check")
        v = data(res)
        check("app_update afterwards: up to date", res.get("ok") is True and v.get("newer") is False
              and v.get("installed", {}).get("version_code") == UPDATE_CODE, json.dumps(res)[:300])
        res = call("app_update")
        check("...and nothing older or equal is installed", res.get("ok") is False and "no newer version" in json.dumps(res), json.dumps(res)[:300])
        check("identify works after the update", call("identify").get("ok") is True)
    # the phone device again (removed above), so that pairing replaces an earlier phone device
    # the APK installed now (after the update test the newer one): the same version again, no download
    r = script("-a", UPDATE_APK or APK, cfg)
    check("the configuration with the phone device is handed over again", r.returncode == 0 and wait_for(lambda: call("get_info", device=CAM).get("ok") is True, 90),
          r.stdout[-300:] + r.stderr[-300:])

    # scanning the dashboard's QR code in the app: the emulator's camera shows no code, so this checks that
    # the scanner opens from Settings and looks at camera pictures (reading codes: core's QrCodeTest)
    def scans() -> bool:
        adb("logcat", "-c")
        adb("shell", "input", "keyevent", "224")
        adb("shell", "am", "start", "-n", "io.github.angeeinstein.benchlink/.app.MainActivity")
        time.sleep(2)
        wait_for(lambda: ui_has(r'content-desc="Settings"', tap=True), 20)
        if not wait_for(lambda: ui_has(r'content-desc="Scan a pairing code"', tap=True), 40):
            return False
        return wait_for(lambda: "scanning for a pairing code" in adb("logcat", "-d", "-t", "3000"), 30) and wait_for(
            lambda: ui_has("Point the camera at the QR code", unless="Cancel"), 15)
    scanning = scans()
    if not scanning and emulator_camera_crashed("scan"):
        adb("shell", "input", "keyevent", "4")
        scanning = scans()
    check("scan: Settings opens the scanner, which looks at the camera's pictures", scanning,
          " | ".join(re.findall(r'text="([^"]+)"', app_ui[0]))[:400] + "\n" + "\n".join(ln for ln in adb("logcat", "-d", "-t", "3000").splitlines() if "benchlink.scan" in ln)[-1500:])
    if os.environ.get("BENCHLINK_SCREENSHOTS"):
        os.makedirs(os.environ["BENCHLINK_SCREENSHOTS"], exist_ok=True)
        with open(os.path.join(os.environ["BENCHLINK_SCREENSHOTS"], f"api{adb('shell', 'getprop', 'ro.build.version.sdk').strip()}-scan.png"), "wb") as f:
            f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=30).stdout)
    adb("shell", "input", "keyevent", "4")  # back: the camera closes
    check("scan: the camera is free again afterwards", wait_for(lambda: call("capture", device=CAM, confirmed=True, timeout_ms=60_000).get("ok") is True, 90))

    # pairing in the app (docs/DEVICE_MODEL.md section 1): a one-time link from the dashboard, as its QR
    # code's page hands it over; the app asks with this phone's name, pairs, and becomes that phone device
    st, pr = e2e.jpost(b, "/dashboard/api/pairings", csrf)
    token = pr.get("link", "").partition("#")[2]
    q = urllib.parse.urlencode({"hub": hub_ws, "t": token})
    adb("shell", "input", "keyevent", "224")
    adb("shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", f"'benchlink://pair?{q}'")
    asked = wait_for(lambda: ui_has(r"Pair with benchlink", unless="Pair with benchlink"), 30)
    check("pair: the app asks first, naming the benchlink, with a name for this phone", st == 200 and asked and HOST_FROM_EMULATOR in app_ui[0]
          and any('class="android.widget.EditText"' in n and re.search(r' text="[^"]+"', n) for n in re.findall(r"<node [^>]*>", app_ui[0])),
          " | ".join(re.findall(r'text="([^"]+)"', app_ui[0]))[:600])
    # the screen turns while the question is open: it is asked again, not lost
    adb("shell", "settings", "put", "system", "accelerometer_rotation", "0")
    adb("shell", "settings", "put", "system", "user_rotation", "1")
    time.sleep(3)
    kept = wait_for(lambda: ui_has(r"Pair with benchlink", unless="Pair with benchlink"), 15)
    adb("shell", "settings", "put", "system", "user_rotation", "0")
    time.sleep(3)
    check("pair: the question stays when the screen turns", kept, " | ".join(re.findall(r'text="([^"]+)"', app_ui[0]))[:600])
    wait_for(lambda: ui_has(r'text="Pair"', tap=True, unless="Pair with benchlink"), 30)

    def paired_id() -> str | None:
        stt, _, body = b.request("GET", e2e.HUB + f"/dashboard/api/pairings/{pr.get('id')}")
        d = json.loads(body) if stt == 200 else {}
        return d.get("device_id") if d.get("state") == "paired" else None

    pid = [None]
    check("pair: benchlink has the new device", wait_for(lambda: bool(pid.__setitem__(0, paired_id()) or pid[0]), 60), str(pid[0]))
    if pid[0]:
        check("pair: the paired phone comes online and answers", wait_for(lambda: call("get_info", device=pid[0]).get("ok") is True, 90),
              json.dumps(call("get_info", device=pid[0]))[:300])
        status = script("status").stdout.split("--- log ---")[0]
        check("pair: it replaced the app's earlier phone device; the scope stays", pid[0] in status and CAM not in status and DEVICE in status, status[:500])
        check("pair: the scope keeps working", wait_for(lambda: call("identify").get("ok") is True, 60))

    # pairing the scope from a PC: the setup script pairs with the link and hands the result to the app
    st, pr2 = e2e.jpost(b, "/dashboard/api/pairings", csrf)
    # the link is the dashboard's own (localhost here): benchlink's answer names that address, which the
    # emulator reaches only through adb reverse (a real scope reaches benchlink's public address)
    hub_port = urllib.parse.urlparse(e2e.HUB).port or 80
    adb("reverse", f"tcp:{hub_port}", f"tcp:{hub_port}")
    # the APK installed now (the self-update's newer one, when that ran): the release on GitHub is signed differently
    r = script("-a", UPDATE_APK or APK, "-n", "E2E Scope", "--arb-upload", pr2.get("link", ""))
    check("setup script: pairs the scope with a link from the dashboard", r.returncode == 0 and "Paired: the scope is e2e-scope" in r.stdout,
          (r.stdout + r.stderr)[-500:])
    key_leak = any(len(w) >= 40 and re.fullmatch(r"[A-Za-z0-9_-]+", w) for w in re.findall(r"\S+", r.stdout + r.stderr))
    check("setup script: the key is not printed", not key_leak)

    def scope_paired() -> dict:
        stt, _, body = b.request("GET", e2e.HUB + "/dashboard/api/device/e2e-scope")
        return json.loads(body) if stt == 200 else {}

    check("setup script: the paired scope comes online, with what the script switched on (upload_arb)",
          wait_for(lambda: scope_paired().get("device", {}).get("online") is True
                   and any(a.get("name") == "upload_arb" for a in (scope_paired().get("manifest") or {}).get("actions", [])), 90),
          json.dumps(scope_paired().get("device"))[:300])
    r = script("https://example.invalid/device/connect/pair#tooshort")
    check("setup script: an incomplete pairing link is refused", r.returncode != 0 and "incomplete" in r.stderr, (r.stdout + r.stderr)[-300:])
    for extra in (pid[0], "e2e-scope"):
        if extra:
            e2e.delete_device(b, csrf, extra)

    try:
        screenshots()
    except Exception as e:  # noqa: BLE001 - pictures for people, not a check
        print("screenshots:", e)

finally:
    sim.terminate()
    print(adb("logcat", "-d", "-s", "benchlink:*")[-4000:])
    e2e.delete_device(b, csrf, DEVICE)
    e2e.delete_device(b, csrf, CAM)

failed = results.count(False)
print(f"\n{len(results) - failed}/{len(results)} Android checks passed")
sys.exit(1 if failed or not results else 0)
