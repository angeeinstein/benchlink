r"""The setup scripts against a pretend scope, a pretend adb and a pretend release.

    python android/scripts/test_setup.py            (sh; PowerShell 7 if pwsh is there; on Windows 5.1 and the .cmd)

Nothing leaves this computer: the copies tested here have the release's address, the ports and the network
to search replaced.
"""
import http.server
import json
import os
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import unittest
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
WINDOWS = os.name == "nt"
RELEASE = "https://github.com/angeeinstein/benchlink/releases/download/android-latest"
IDN = b"RIGOL TECHNOLOGIES,MHO934,HDO9X00000000,00.01.00\n"
TOKEN = "a" * 22

FAKE_ADB = r'''
import json, os, sys
a = sys.argv[1:]
END = "\r\n" if os.name == "nt" else "\r\r\n"  # with Windows' own \r: what some versions of adb give
f = json.load(open(os.environ["FAKE_ADB"]))
with open(f["log"], "a") as log:
    log.write(" ".join(a) + "\n")
if a[:1] == ["-s"]:
    a = a[2:]
line = " ".join(a)
if a[0] == "get-state":
    with open(f["log"]) as log:
        if log.read().count("get-state") <= f["refuse"]:
            sys.exit("error: device unauthorized.")
    print("device")
elif a[0] == "devices": print("List of devices attached\n" + "".join(s + "\t" + ("" if "\t" in s else "device") + "\n" for s in f["usb"]))
elif a[0] == "connect": print("connected to " + a[1])
elif a[0] == "install": sys.exit(0 if os.path.getsize(a[-1]) else 1)
elif a[0] == "forward" and a[1] != "--remove": print(f["scpi"])
elif "ro.product.model" in line: print("rk3399_rigol", end=END)
elif "version.sdk" in line: print("25", end=END)
elif "version.release" in line: print("7.1.2", end=END)
elif "am broadcast" in line: print('Broadcast completed: result=-1, data="ok"')
'''


class Scope:
    """Answers *IDN? and, as an instrument does, keeps the connection open."""

    def __init__(self) -> None:
        self.idn = IDN
        self.open: list[socket.socket] = []
        self.scpi = socket.create_server(("127.0.0.1", 0))
        self.adb = socket.create_server(("127.0.0.1", 0))
        threading.Thread(target=self.serve, daemon=True).start()

    def serve(self) -> None:
        while True:
            c, _ = self.scpi.accept()
            self.open.append(c)
            threading.Thread(target=self.answer, args=(c,), daemon=True).start()

    def answer(self, c: socket.socket) -> None:
        try:
            if b"*IDN?" in c.recv(100) and self.idn:
                c.sendall(self.idn)
        except OSError:
            pass


class Release(http.server.BaseHTTPRequestHandler):
    """The release's files and benchlink's pairing."""
    files: dict[str, bytes] = {}
    names: list[str] = []

    def send(self, body: bytes, code: int = 200, kind: str = "application/octet-stream") -> None:
        self.send_response(code)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:
        body = self.files.get(self.path.rsplit("/", 1)[1])
        self.send(body or b"", 200 if body else 404)

    def do_POST(self) -> None:
        self.names.append(json.loads(self.rfile.read(int(self.headers["Content-Length"])))["name"])
        self.send(json.dumps({"ok": True, "device_id": "x", "key": "k" * 40, "hub_url": "wss://h/x"}, separators=(",", ":")).encode(), kind="application/json")

    def log_message(self, *a: object) -> None:
        pass


class Base:
    kind = ""        # sh or ps1
    program: list[str] = []
    SERIAL, NAME, APK = "-s", "-n", "-a"
    SCREEN, UPLOAD = "--remote-screen", "--arb-upload"

    @classmethod
    def setUpClass(cls) -> None:
        cls.scope = Scope()
        cls.web = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Release)
        threading.Thread(target=cls.web.serve_forever, daemon=True).start()
        cls.url = f"http://127.0.0.1:{cls.web.server_port}"
        cls.link = f"{cls.url}/device/connect/pair#{TOKEN}"

    @classmethod
    def tearDownClass(cls) -> None:
        cls.web.shutdown()

    def setUp(self) -> None:
        self.dir = tempfile.mkdtemp(prefix="benchlink setup ")  # with a space, as in many Windows paths
        self.addCleanup(shutil.rmtree, self.dir, True)
        self.scope.idn = IDN
        self.adb_port = self.scope.adb.getsockname()[1]
        self.usb: list[str] = []
        self.refuse = 0  # so many get-state fail, as until someone taps Allow on the scope
        self.bin = os.path.join(self.dir, "bin")
        os.mkdir(self.bin)
        self.fake_adb(self.bin)
        self.file = os.path.join(self.dir, "benchlink-android-setup." + self.kind)
        Release.names.clear()
        Release.files = {"benchlink-agent.apk": b"PK"}
        self.write_copy(ask=False)

    def fake_adb(self, folder: str) -> None:
        py = os.path.join(self.dir, "fake_adb.py")
        with open(py, "w") as f:
            f.write(FAKE_ADB)
        path = os.path.join(folder, "adb.cmd" if WINDOWS else "adb")
        with open(path, "w") as f:
            f.write(f'@"{sys.executable}" "{py}" %*\n' if WINDOWS else f'#!/bin/sh\nexec "{sys.executable}" "{py}" "$@"\n')
        os.chmod(path, 0o755)

    def write_copy(self, ask: bool, pairs: tuple = ()) -> None:
        """The script with this test's addresses; ask: as if started in a terminal (standard input is a pipe here)."""
        with open(os.path.join(HERE, os.path.basename(self.file))) as f:
            text = f.read()
        for a, b in self.replaced(ask) + pairs:
            self.assertEqual(text.count(a), 1, a)
            text = text.replace(a, b)
        self.text = text.encode()
        Release.files[os.path.basename(self.file)] = self.text
        with open(self.file, "wb") as f:
            f.write(self.text)
        os.chmod(self.file, os.stat(self.file).st_mode | stat.S_IXUSR)

    def env(self, path: "str | None" = None) -> dict:
        self.log = os.path.join(self.dir, "adb.log")
        open(self.log, "w").close()
        state = os.path.join(self.dir, "adb.json")
        with open(state, "w") as f:
            json.dump({"log": self.log, "usb": self.usb, "refuse": self.refuse, "scpi": self.scope.scpi.getsockname()[1]}, f)
        e = {k: v for k, v in os.environ.items() if "proxy" not in k.lower()}
        home = os.path.join(self.dir, "home")
        os.makedirs(home, exist_ok=True)
        e.update(PATH=self.bin + os.pathsep + e["PATH"] if path is None else path, FAKE_ADB=state, HOME=home, XDG_DATA_HOME=home,
                 TEMP=self.dir, TMPDIR=self.dir, LOCALAPPDATA=home, USERPROFILE=home, DOTNET_SYSTEM_GLOBALIZATION_INVARIANT="1")
        return e

    def run_it(self, *args: str, answers: "list[str] | None" = None, command: "list[str] | None" = None, path: "str | None" = None):
        p = subprocess.run(command or [*self.program, self.file, *args], env=self.env(path), text=True, timeout=100,
                           input="".join(a + "\n" for a in answers or []), stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        self.out = p.stdout
        with open(self.log) as f:
            self.adb = f.read().splitlines()
        return p.returncode

    def config(self) -> str:
        import base64
        line = next(x for x in self.adb if "--es config" in x)
        return base64.b64decode(line.split("--es config ")[1].split()[0]).decode()

    def paired(self, name: str = "MHO934", screen: bool = False, upload: bool = False, serial: "str | None" = None) -> None:
        self.assertEqual(Release.names, [name], self.out)
        c = self.config()
        self.assertEqual(("remote_screen = true" in c, "arb_upload = true" in c), (screen, upload), c)
        serial = serial or f"127.0.0.1:{self.adb_port}"
        self.assertTrue(any(x.startswith(f"-s {serial} install ") for x in self.adb), self.adb)

    # --- with everything given: no questions, as before
    def test_all_given(self) -> None:
        self.write_copy(ask=True)
        self.assertEqual(self.run_it(self.SERIAL, "127.0.0.1", self.SCREEN, self.UPLOAD, self.link), 0, self.out)
        self.paired(screen=True, upload=True)
        self.assertIn(f"connect 127.0.0.1:{self.adb_port}", self.adb)
        self.assertNotIn("?", self.out.replace("*IDN?", ""))
        for note in ("not the current one", "did not say which model"):
            self.assertNotIn(note, self.out)

    def test_not_in_a_terminal_asks_nothing(self) -> None:
        self.assertEqual(self.run_it(self.link), 0, self.out)
        self.assertEqual(Release.names, ["MHO934"])
        self.assertNotIn("devices", self.adb)

    def test_name(self) -> None:
        for idn, given, name, note in ((b"", None, "rk3399_rigol", True), (b"CNXN something else\n", None, "rk3399_rigol", True), (b"", "Lab scope", "Lab scope", False)):
            self.scope.idn = idn
            Release.names.clear()
            self.assertEqual(self.run_it(self.SERIAL, "USB1", *([self.NAME, given] if given else []), self.link), 0, self.out)
            self.paired(name, serial="USB1")
            self.assertEqual("did not say which model" in self.out, note, self.out)

    def test_outdated(self) -> None:
        own = os.path.basename(self.file)
        apk = os.path.join(self.dir, "local.apk")
        with open(apk, "w") as f:
            f.write("PK")
        for there, args, said in ((self.text + b"# newer\n", (), True), (self.text.replace(b"\n", b"\r\n"), (), False), (b"", (), False),
                                  (b"<html>Please log in</html>", (), False), (self.text + b"# newer\n", (self.APK, apk), False)):
            Release.files[own] = there
            self.assertEqual(self.run_it(self.SERIAL, "USB1", *args), 0, self.out)
            self.assertEqual("not the current one" in self.out, said, (there[-20:], self.out))

    def test_bad_link(self) -> None:
        self.assertEqual(self.run_it(self.SERIAL, "USB1", self.link[:-1]), 2, self.out)
        self.assertEqual(self.adb, [])

    # --- without an address: it searches and asks
    def test_double_click(self) -> None:
        self.write_copy(ask=True)
        self.assertEqual(self.run_it(answers=["nonsense", f'"{self.link}"', "", "y", "n"]), 0, self.out)
        self.paired(screen=True)
        self.assertIn("not a whole pairing link", self.out)
        self.assertIn("1) RIGOL MHO934 at 127.0.0.1", self.out)

    def test_link_given_only_the_rest_is_asked(self) -> None:
        self.write_copy(ask=True)
        self.assertEqual(self.run_it(self.SCREEN, self.link, answers=["y", ""]), 0, self.out)
        self.paired(screen=True)

    def test_only_the_app(self) -> None:
        self.write_copy(ask=True)
        self.assertEqual(self.run_it(answers=["", ""]), 0, self.out)
        self.assertEqual(Release.names, [])
        self.assertFalse(any("--es config" in x for x in self.adb))
        self.assertTrue(any(" install " in x for x in self.adb))

    def test_several(self) -> None:
        self.write_copy(ask=True)
        self.usb = ["USB1", "192.0.2.7:5555"]
        self.assertEqual(self.run_it(self.link, answers=["7", "yes", "1", "", ""]), 0, self.out)
        self.paired(serial="USB1")
        self.assertIn("1) RIGOL MHO934 at the USB port", self.out)
        self.assertIn("2) RIGOL MHO934 at 127.0.0.1", self.out)

    def test_not_this_one(self) -> None:
        self.write_copy(ask=True)
        self.assertEqual(self.run_it(self.link, answers=["n", "192.0.2.9", "", ""]), 0, self.out)
        self.paired(serial=f"192.0.2.9:{self.adb_port}")

    def test_untried_model_is_not_the_default(self) -> None:
        self.write_copy(ask=True)
        self.scope.idn = IDN.replace(b"MHO934", b"DHO924S")
        self.assertEqual(self.run_it(self.link, answers=["", ""]), 1, self.out)
        self.assertIn("DHO924S at 127.0.0.1 (benchlink was not tried on this model)", self.out)
        self.assertFalse(any(" install " in x for x in self.adb))

    def test_nothing_found(self) -> None:
        self.write_copy(ask=True)
        for idn in (b"", b"KEYSIGHT,34465A,MY1,1.0\n"):
            self.scope.idn = idn
            self.assertEqual(self.run_it(self.link, answers=[""]), 1, self.out)
            self.assertIn("No scope found", self.out)

    def test_adb_switched_off(self) -> None:
        self.adb_port = 1  # nobody listens there
        self.write_copy(ask=True)
        self.assertEqual(self.run_it(self.link, answers=[""]), 1, self.out)
        self.assertIn("MHO934 at 127.0.0.1: its ADB is switched off", self.out)

    def test_other_rigol_without_adb(self) -> None:
        self.adb_port = 1
        self.write_copy(ask=True)
        self.scope.idn = IDN.replace(b"MHO934", b"DP832")
        self.assertEqual(self.run_it(self.link, answers=[""]), 1, self.out)
        self.assertNotIn("DP832", self.out)

    def test_waits_until_allowed(self) -> None:
        self.refuse = 2
        self.assertEqual(self.run_it(self.SERIAL, "192.0.2.10", self.link), 0, self.out)
        self.paired(serial=f"192.0.2.10:{self.adb_port}")
        self.assertEqual(sum("get-state" in x for x in self.adb), 3)

    def test_usb_not_allowed_yet(self) -> None:
        self.write_copy(ask=True)
        self.usb = ["USB1\tunauthorized"]
        self.assertEqual(self.run_it(self.link, answers=["", "", "", ""]), 0, self.out)
        self.assertIn("allow it on its screen", self.out)
        self.paired()

    def test_host_name(self) -> None:
        self.usb = ["adb-1._adb-tls-connect._tcp"]
        for given, serial in (("scope.example", f"scope.example:{self.adb_port}"), ("adb-1._adb-tls-connect._tcp",) * 2, ("192.0.2.10:5555",) * 2):
            Release.names.clear()
            self.assertEqual(self.run_it(self.SERIAL, given, self.link), 0, self.out)
            self.paired(serial=serial)
        self.write_copy(ask=True)
        self.usb = []
        Release.names.clear()
        self.assertEqual(self.run_it(self.link, answers=["n", "scope", "", ""]), 0, self.out)
        self.paired(serial=f"scope:{self.adb_port}")

    def test_download_cut_off(self) -> None:
        whole = self.text
        for part in (0.5, 0.8, 0.97):
            cut = whole[:whole.index(b"\n", int(len(whole) * part)) + 1]
            with open(self.file, "wb") as f:
                f.write(cut)
            self.assertNotEqual(self.run_it(self.SERIAL, "USB1", self.link), 0, self.out)
            self.assertEqual((self.adb, Release.names), ([], []), part)

    def test_answers_end(self) -> None:
        self.write_copy(ask=True)
        self.assertEqual(self.run_it(self.link), 1, self.out)
        self.assertFalse(any(" install " in x for x in self.adb))

    def test_dashboard_command(self) -> None:
        """The line the dashboard shows: fetches the script from the release and starts it."""
        self.write_copy(ask=True)
        os.remove(self.file)
        self.usb = ["USB1"]
        with open(os.path.join(HERE, "..", "..", "worker", "app", "src", "setupcommand.ts")) as f:
            self.assertIn(self.line(RELEASE, "${link}"), f.read().replace('\\"', '"').replace("${RELEASE}", RELEASE))
        self.assertEqual(self.run_it(command=self.as_typed(self.line(self.url, self.link)), answers=["1", "y", "y"]), 0, self.out)
        self.paired(screen=True, upload=True, serial="USB1")
        self.assertNotIn("not the current one", self.out)


@unittest.skipIf(WINDOWS, "sh")
class Sh(Base, unittest.TestCase):
    kind, program = "sh", ["sh"]

    def replaced(self, ask: bool) -> tuple:
        return ((RELEASE, self.url), ("SCPI_PORT=5555 ", f"SCPI_PORT={self.scope.scpi.getsockname()[1]} "), ("ADB_PORT=55555 ", f"ADB_PORT={self.adb_port} "),
                ("  own_addresses | awk", "  echo 127.0.0.1; return; own_addresses | awk"), ("\nsleep 8\n", "\n"),
                ("if [ -t 0 ] &&", "if true &&" if ask else "if false &&"))

    def line(self, url: str, link: str) -> str:
        return f'sh -c "$(curl -fsSL {url}/benchlink-android-setup.sh || wget -qO- {url}/benchlink-android-setup.sh)" setup "{link}"'

    def as_typed(self, line: str) -> list:
        return ["sh", "-c", line]

    def test_in_a_terminal(self) -> None:
        """Whether it asks at all is found out from the terminal."""
        import pty
        self.write_copy(ask=True, pairs=(("if true &&", "if [ -t 0 ] &&"),))
        master, slave = pty.openpty()
        p = subprocess.Popen(["sh", self.file, self.link], env=self.env(), stdin=slave, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        os.close(slave)
        os.write(master, b"\n\n\n")
        self.out = p.communicate(timeout=60)[0]
        os.close(master)
        self.assertIn("Use this one? [Y/n]", self.out)
        self.assertEqual(p.returncode, 0, self.out)

    def test_ctrl_c_leaves_nothing(self) -> None:
        import signal
        import time
        self.write_copy(ask=True)
        q = subprocess.Popen(["sh", self.file], env=self.env(), stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(50):
            if any(x.startswith("benchlink-setup.") for x in os.listdir(self.dir)):
                break
            time.sleep(0.1)
        time.sleep(0.5)
        q.send_signal(signal.SIGINT)
        q.stdin.close()
        q.wait(10)
        self.assertEqual([x for x in os.listdir(self.dir) if x.startswith("benchlink-setup.")], [])

    def test_without_nc(self) -> None:
        self.write_copy(ask=True, pairs=(('command -v nc >/dev/null 2>&1 || { echo', 'false || { echo'),))
        self.assertEqual(self.run_it(self.link, answers=[""]), 1, self.out)
        self.assertIn("the network cannot be searched", self.out)

    def test_neighbours(self) -> None:
        with open(os.path.join(HERE, "benchlink-android-setup.sh")) as f:
            text = f.read()
        functions = text[text.index("own_addresses() {"):text.index("# The Rigol scopes at the USB port")]
        for name, output, want in (
            ("ip", "2: eth0    inet 192.168.1.20/24 brd 192.168.1.255 scope global eth0\n3: docker0    inet 172.17.0.1/16 scope global docker0\n4: wg0    inet 10.9.0.2/24 scope global wg0", (253, "192.168.1.1")),
            ("ip", "2: eth0    inet 10.1.2.70/26 scope global eth0", (61, "10.1.2.100")),  # 65 to 126, without its own
            ("ip", "2: eth0    inet 172.20.4.5/16 scope global eth0", (253, "172.20.4.1")),
            ("ip", "2: eth0    inet 203.0.113.5/24 scope global eth0", (0, "")),
            ("ip", "2: cscotun0    inet 10.50.3.7/24 scope global cscotun0\n3: nordlynx    inet 10.5.0.2/16 scope global nordlynx", (0, "")),
            ("ip", "2: work0    inet 10.50.3.7 peer 10.50.3.1/32 scope global work0", (0, "")),
            ("ifconfig", "lo0: flags=8049\n\tinet 127.0.0.1 netmask 0xff000000\nen0: flags=8863\n\tether 00:00\n\tinet 192.168.7.9 netmask 0xffffff00 broadcast 192.168.7.255\nutun3: flags=8051\n\tinet 10.8.0.2 --> 10.8.0.1 netmask 0xffffffff", (253, "192.168.7.1")),
            ("ifconfig", "en0: flags=8863\n\tinet 10.0.0.130 netmask 0xffffffc0 broadcast 10.0.0.191", (61, "10.0.0.129")),
        ):
            fake = 'command() { [ "$2" = ' + name + " ]; }\n" + name + "() { cat <<'X'\n" + output + "\nX\n}\n"
            got = subprocess.run(["sh", "-c", fake + functions + "\nneighbours"], capture_output=True, text=True).stdout.split()
            self.assertEqual(len(got), want[0], (output, got[:3]))
            self.assertTrue(not want[1] or want[1] in got, got[:3])

    def test_fetches_adb(self) -> None:
        if os.uname().sysname == "Linux" and os.uname().machine != "x86_64" or not shutil.which("unzip"):
            self.skipTest("Google has no adb for it")
        self.write_copy(ask=True, pairs=(("https://dl.google.com/android/repository", self.url),))
        tools = os.path.join(self.dir, "platform-tools")
        os.mkdir(tools)
        self.fake_adb(tools)
        z = os.path.join(self.dir, "z.zip")
        with zipfile.ZipFile(z, "w") as f:
            f.write(os.path.join(tools, "adb"), "platform-tools/adb")
        with open(z, "rb") as f:
            Release.files["platform-tools-latest-" + ("darwin" if sys.platform == "darwin" else "linux") + ".zip"] = f.read()
        no_adb = os.pathsep.join(p for p in os.environ["PATH"].split(os.pathsep) if not os.path.exists(os.path.join(p, "adb")))
        if not shutil.which("sh", path=no_adb) or not shutil.which("nc", path=no_adb):
            self.skipTest("this computer's adb is in the folder of its other programs")
        for n in range(2):  # the second time it is there
            Release.names.clear()
            self.assertEqual(self.run_it(self.link, answers=["", "", "", ""][n:], path=no_adb), 0, self.out)
            self.paired()
            self.assertEqual("Download it from Google" in self.out, n == 0, self.out)
        self.assertEqual(self.run_it(self.SERIAL, "USB1", path=no_adb), 0)


class PowerShell:
    kind = "ps1"
    SERIAL, NAME, APK = "-Serial", "-Name", "-Apk"
    SCREEN, UPLOAD = "-RemoteScreen", "-ArbUpload"

    def replaced(self, ask: bool) -> tuple:
        return ((RELEASE, self.url), ("$ScpiPort = 5555 ", f"$ScpiPort = {self.scope.scpi.getsockname()[1]} "), ("$AdbPort = 55555 ", f"$AdbPort = {self.adb_port} "),
                ("function Get-Neighbours {\n", 'function Get-Neighbours {\n    return "127.0.0.1"\n'), ("Start-Sleep -Seconds 8\n", ""),
                ("$Interactive = [Environment]::UserInteractive -and -not [Console]::IsInputRedirected", "$Interactive = $" + str(ask).lower()))

    def line(self, url: str, link: str) -> str:
        return f"powershell -ExecutionPolicy Bypass -Command \"& ([scriptblock]::Create((irm {url}/benchlink-android-setup.ps1))) '{link}'\""

    def as_typed(self, line: str) -> list:
        return [self.program[0], *line.replace('"', "").split(" ", 4)[1:]] if not WINDOWS else line

    def test_neighbours(self) -> None:
        """This computer's own networks: only counted here, nothing is sent."""
        with open(os.path.join(HERE, "benchlink-android-setup.ps1")) as f:
            text = f.read()
        function = text[text.index("function Get-Neighbours {"):text.index("# Those of the addresses where")]
        out = subprocess.run([*self.program[:-1], "-Command", function + "\nGet-Neighbours"], capture_output=True, text=True, env=self.env()).stdout.split()
        nets = {x.rsplit(".", 1)[0] for x in out}
        self.assertLessEqual(len(out), 254 * len(nets))
        self.assertTrue(all(x.startswith(("10.", "192.168.", "172.")) for x in out), out[:3])

    def test_fetches_adb(self) -> None:
        self.write_copy(ask=True, pairs=(("https://dl.google.com/android/repository", self.url),))
        z = os.path.join(self.dir, "z.zip")
        with zipfile.ZipFile(z, "w") as f:  # any program: what comes after is tested with the pretend adb
            f.write(os.path.join(os.environ["SystemRoot"], "System32", "where.exe") if WINDOWS else os.path.join(self.bin, "adb"), "platform-tools/adb.exe")
        with open(z, "rb") as f:
            Release.files["platform-tools-latest-windows.zip"] = f.read()
        os.remove(os.path.join(self.bin, "adb.cmd" if WINDOWS else "adb"))
        self.run_it(self.link, answers=["", "", ""])
        there = os.path.join(self.dir, "home", "benchlink", "platform-tools", "adb.exe")
        self.assertTrue(os.path.isfile(there), self.out)
        self.assertIn("Using adb: ", self.out)
        self.assertNotIn("That did not work", self.out)
        self.assertEqual([x for x in os.listdir(self.dir) if x.startswith("platform-tools-")], [])

    def test_no_adb_and_no_questions(self) -> None:
        os.remove(os.path.join(self.bin, "adb.cmd" if WINDOWS else "adb"))
        self.assertEqual(self.run_it(self.SERIAL, "USB1", self.link), 2, self.out)
        self.assertIn("was not found", self.out)


@unittest.skipUnless(shutil.which(os.environ.get("PWSH", "pwsh")), "PowerShell 7")
class PowerShell7(PowerShell, Base, unittest.TestCase):
    program = [os.environ.get("PWSH", "pwsh"), "-NoProfile", "-File"]

    if WINDOWS:
        test_dashboard_command = None  # its line starts Windows PowerShell


@unittest.skipUnless(WINDOWS, "Windows PowerShell 5.1")
class PowerShell5(PowerShell, Base, unittest.TestCase):
    program = ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File"]

    def cmd(self, with_script: bool) -> None:
        with open(os.path.join(HERE, "benchlink-android-setup.cmd")) as f:
            text = f.read()
        self.assertEqual(text.count(RELEASE), 1)
        folder = os.path.join(self.dir, "only the cmd")
        os.mkdir(folder)
        self.start = os.path.join(folder, "benchlink-android-setup.cmd")
        with open(self.start, "w", newline="") as f:
            f.write(text.replace(RELEASE, self.url))
        if with_script:
            shutil.copy(self.file, folder)

    def test_cmd(self) -> None:
        for with_script in (True, False):
            self.write_copy(ask=True)
            self.cmd(with_script)
            Release.names.clear()
            self.assertEqual(self.run_it(command=[self.start, self.SERIAL, "127.0.0.1", self.SCREEN, self.link]), 0, self.out)
            self.paired(screen=True)
            Release.names.clear()
            self.assertEqual(self.run_it(command=[self.start], answers=[self.link, "", "", "y", ""]), 0, self.out)
            self.paired(upload=True)
            self.assertEqual("Getting the current" in self.out, not with_script)
            shutil.rmtree(os.path.dirname(self.start))

    def test_cmd_offline(self) -> None:
        self.cmd(False)
        Release.files.clear()
        self.assertEqual(self.run_it(command=[self.start], answers=[""]), 1, self.out)
        self.assertIn("Could not get the setup script", self.out)


if __name__ == "__main__":
    unittest.main()
