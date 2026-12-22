"""benchlink agent with a window (Tkinter, standard library only).

Everything agent.toml holds can be set here: hub URL, devices, keys, driver settings. The
configuration is saved as a normal agent.toml (by default in the user's settings folder), so the
command-line agent and the GUI can share it.

    python -m benchlink_agent gui [-c agent.toml]
    benchlink-agent.pyzw                       (single-file build: double-click on Windows)
"""

from __future__ import annotations

import asyncio
import json
import logging
import logging.handlers
import os
import queue
import sys
import threading
import time
import webbrowser
from pathlib import Path

import tkinter as tk
from tkinter import filedialog, messagebox, simpledialog, ttk
from tkinter import font as tkfont

from . import AGENT_VERSION, config, pairing
from . import main as agent_main
from .drivers import DRIVERS, ActionError, create_driver
from .protocol import DEVICE_ID_RE

log = logging.getLogger("benchlink.gui")

# -- where things are stored ---------------------------------------------------------------------


def settings_dir() -> Path:
    if sys.platform == "win32":
        base = Path(os.environ.get("APPDATA") or Path.home() / "AppData" / "Roaming")
    elif sys.platform == "darwin":
        base = Path.home() / "Library" / "Application Support"
    else:
        base = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config")
    return base / "benchlink"


def default_config_path() -> Path:
    return settings_dir() / "agent.toml"


def load_gui_settings() -> dict:
    try:
        return json.loads((settings_dir() / "gui.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def save_gui_settings(s: dict) -> None:
    try:
        settings_dir().mkdir(parents=True, exist_ok=True)
        (settings_dir() / "gui.json").write_text(json.dumps(s, indent=1), encoding="utf-8")
    except OSError:
        pass


# -- what the device form shows per driver -------------------------------------------------------
# (key, label, type, default). Top-level fields of [[device]] and fields of [device.options].

SIMULATE = ("simulate", "Use the built-in simulated scope", "bool", False)
REMOTE_SCREEN = ("remote_screen", "Remote screen in the dashboard", "bool", False)
HOST = ("host", "Instrument IP address", "str", "")
PORT = ("port", "SCPI port", "int", 5555)
TIMEOUT = ("timeout_s", "Timeout (s)", "float", 5.0)

DRIVER_FORMS: dict[str, dict] = {
    "rigol_mho": {
        "title": "Rigol MHO900 oscilloscope",
        "fields": [SIMULATE, HOST, PORT, TIMEOUT, REMOTE_SCREEN],
        "options": [("channels", "Channels", "int", 4)],
    },
    "scpi_raw": {
        "title": "Any SCPI instrument (raw socket)",
        "fields": [SIMULATE, HOST, PORT, TIMEOUT, ("vendor", "Vendor", "str", ""), ("model", "Model", "str", ""), ("kind", "Kind", "str", "")],
        "options": [],
    },
    "sim_psu": {
        "title": "Simulated power supply (nothing real connected)",
        "fields": [],
        "options": [
            ("v_limit", "Voltage limit (V)", "float", 25.0),
            ("i_limit", "Current limit (A)", "float", 5.0),
            ("load_ohm", "Simulated load (Ω)", "float", 10.0),
            ("telemetry_period_s", "Telemetry every (s)", "float", 1.0),
        ],
    },
    "camera": {
        "title": "Camera (webcam, Raspberry Pi camera, …)",
        "fields": [],
        "options": [
            ("backend", "Backend: auto, ffmpeg, rpicam, command, sim", "str", "auto"),
            ("device", "Camera (see: benchlink-agent cameras)", "str", ""),
            ("width", "Width (px)", "int", 1280),
            ("height", "Height (px)", "int", 720),
            ("quality", "JPEG quality (1-100)", "int", 80),
            ("warmup_s", "Warm-up before a picture (s)", "float", 1.0),
        ],
    },
}
KEY_SOURCES = (("key", "Key"), ("key_env", "Environment variable"), ("key_file", "Key file"))
TEST_ACTIONS = {"rigol_mho": "identify", "scpi_raw": "identify", "sim_psu": "get_status", "camera": "capture"}  # read-only


def device_target(dev: dict) -> str:
    if dev.get("driver") == "sim_psu":
        return "simulated"
    if dev.get("driver") == "camera":
        o = dev.get("options") if isinstance(dev.get("options"), dict) else {}
        return f"camera {o.get('device') or o.get('backend', 'auto')}"
    if dev.get("simulate"):
        return "built-in simulator"
    return f"{dev.get('host', '?')}:{dev.get('port', 5555)}"


def validate_data(data: dict, base: Path) -> config.Config:
    """config.from_dict plus the checks the drivers would otherwise fail on at start."""
    return agent_main.validate(config.from_dict(data, base))


# -- the agent in a background thread ------------------------------------------------------------


class AgentRunner:
    """Runs main.run_agent in its own thread and event loop; stop() is thread-safe."""

    def __init__(self, on_exit):
        self.on_exit = on_exit
        self.links: list = []
        self.thread: threading.Thread | None = None
        self.loop: asyncio.AbstractEventLoop | None = None
        self.stop_event: asyncio.Event | None = None
        self.error: str | None = None

    @property
    def running(self) -> bool:
        return self.thread is not None and self.thread.is_alive()

    def start(self, cfg: config.Config) -> None:
        self.links, self.error = [], None
        self.thread = threading.Thread(target=self._run, args=(cfg,), name="benchlink-agent", daemon=True)
        self.thread.start()

    def _run(self, cfg: config.Config) -> None:
        async def go():
            self.loop = asyncio.get_running_loop()
            self.stop_event = asyncio.Event()
            await agent_main.run_agent(cfg, stop=self.stop_event, on_links=self.links.extend)

        try:
            asyncio.run(go())
        except Exception as exc:  # shown in the window
            log.exception("agent stopped with an error")
            self.error = f"{type(exc).__name__}: {exc}"
        finally:
            self.loop = self.stop_event = None
            self.on_exit()

    def stop(self) -> None:
        loop, ev = self.loop, self.stop_event
        if loop and ev:
            loop.call_soon_threadsafe(ev.set)

    def statuses(self) -> dict[str, str]:
        return {link.dev.id: link.status for link in list(self.links)}


class QueueHandler(logging.Handler):
    def __init__(self, q: queue.Queue):
        super().__init__()
        self.q = q

    def emit(self, record):
        try:
            self.q.put_nowait(self.format(record))
        except Exception:
            pass


# -- the window ----------------------------------------------------------------------------------


class AgentApp:
    def __init__(self, root: tk.Tk, config_path: Path):
        self.root = root
        self.config_path = config_path
        self.settings = load_gui_settings()
        self.dirty = False
        self.change_gen = 0  # bumped by every edit; compared with run_gen to offer a restart
        self.run_gen = 0
        self.restart_pending = False
        # set when a stop was requested, cleared once the agent thread's exit was handled: in
        # between, runner.running may already be False, but nothing may be started
        self.stopping = False
        self.closing = False  # the window is shutting down: never start an agent again
        self.loading = False  # while a file is loaded, variable changes are not edits
        # form fields whose text is not a valid value: (field name -> message); the stored value
        # is the last valid one, so Save and Start refuse while any are left
        self.invalid: dict[str, str] = {}
        self.hints: dict[str, ttk.Label] = {}
        self.current: int | None = None  # index of the device in the form
        self.form_vars: dict[str, tk.Variable] = {}
        self.log_q: queue.Queue = queue.Queue()
        self.runner = AgentRunner(on_exit=lambda: self.log_q.put_nowait(None))
        #: devices whose Add to benchlink request runs now (id of their dict)
        self.adding: set[int] = set()
        self.log_handler = QueueHandler(self.log_q)
        self.log_handler.setFormatter(logging.Formatter("%(asctime)s %(levelname)-7s %(name)s: %(message)s", "%H:%M:%S"))
        self.file_handler: logging.Handler | None = None
        logging.getLogger().addHandler(self.log_handler)
        logging.getLogger().setLevel(logging.INFO)
        logging.getLogger("websockets").setLevel(logging.WARNING)
        self.errors: list[str] = []

        root.title(f"benchlink agent – {AGENT_VERSION}")
        # sizes in pixels follow the display scaling (Windows 125 %, 150 %, ...)
        self.scale = max(1.0, root.winfo_fpixels("1i") / 96.0)
        sw, sh = root.winfo_screenwidth(), root.winfo_screenheight()
        root.minsize(min(self.px(940), sw - 40), min(self.px(620), sh - 80))
        root.geometry(f"{min(self.px(1180), sw - 40)}x{min(self.px(800), sh - 80)}")
        root.protocol("WM_DELETE_WINDOW", self.on_close)
        root.report_callback_exception = self.on_tk_error
        self.data = self.load_or_default(config_path)
        self.build()
        self.refresh_tree()
        if self.data["device"]:
            self.select(0)
        self._poll_id = self.root.after(200, self.poll)

    def px(self, n: float) -> int:
        return int(round(n * self.scale))

    def dispose(self) -> None:
        """Stop the timer and detach from logging (before the window is destroyed)."""
        try:
            self.root.after_cancel(self._poll_id)
        except tk.TclError:
            pass
        logging.getLogger().removeHandler(self.log_handler)
        if self.file_handler:
            logging.getLogger().removeHandler(self.file_handler)
            self.file_handler.close()

    # -- data ---------------------------------------------------------------------------------
    def load_or_default(self, path: Path) -> dict:
        if path.exists():
            try:
                data = config.load_data(path)
            except config.ConfigError as exc:
                messagebox.showerror("benchlink agent", f"Cannot read {path}:\n{exc}")
                data = {}
        else:
            data = {}
        data.setdefault("hub", {}).setdefault("url", "wss://")
        data.setdefault("logging", {}).setdefault("level", "INFO")
        data["logging"].setdefault("file", "benchlink-agent.log")
        devs = data.get("device")
        data["device"] = [dict(d) for d in devs] if isinstance(devs, list) else []
        return data

    def mark_dirty(self, *_):
        self.dirty = True
        self.change_gen += 1
        self.update_title()

    def update_title(self):
        """Config file line, Save button and the hint next to it: is anything unsaved, does the
        running agent still use older settings?"""
        self.path_label.config(text=str(self.config_path))
        self.save_btn.config(text="Save *" if self.dirty else "Save")
        running = self.runner.running
        if self.dirty:
            text = "Unsaved changes – click Save" + (", then Restart to apply them" if running else " (Start also saves)")
        elif running and self.change_gen != self.run_gen:
            text = "Saved – click Restart to apply the changes"
        else:
            text = ""
        self.change_label.config(text=text)
        if running and (self.dirty or self.change_gen != self.run_gen):
            self.restart_btn.pack(side="left", padx=(0, 4), after=self.save_btn)
        else:
            self.restart_btn.pack_forget()

    # -- layout -------------------------------------------------------------------------------
    def build(self):
        pad = {"padx": 6, "pady": 3}
        root = self.root
        root.columnconfigure(0, weight=1)
        root.rowconfigure(1, weight=4)  # devices and settings get most of the height
        root.rowconfigure(4, weight=1)

        top = ttk.LabelFrame(root, text="Hub")
        top.grid(row=0, column=0, sticky="we", padx=8, pady=(8, 4))
        ttk.Label(top, text="URL").grid(row=0, column=0, sticky="w", **pad)
        self.url_var = tk.StringVar(value=self.data["hub"].get("url", ""))
        self.url_var.trace_add("write", self.on_hub_change)
        ttk.Entry(top, textvariable=self.url_var).grid(row=0, column=1, sticky="we", **pad)
        ttk.Button(top, text="Open dashboard", command=self.open_dashboard).grid(row=0, column=2, **pad)
        # pairing (docs/DEVICE_MODEL.md section 1): this PC gets its id and key from a link, no key by hand
        ttk.Button(top, text="Pair…", command=self.pair_dialog).grid(row=1, column=0, sticky="w", **pad)
        ttk.Label(top, text="Log level").grid(row=0, column=3, sticky="e", **pad)
        self.level_var = tk.StringVar(value=str(self.data["logging"].get("level", "INFO")).upper())
        self.level_var.trace_add("write", self.on_hub_change)
        ttk.Combobox(top, textvariable=self.level_var, values=["DEBUG", "INFO", "WARNING", "ERROR"], width=9, state="readonly").grid(row=0, column=4, **pad)
        self.hello_var = tk.BooleanVar(value=bool(self.data["hub"].get("key_in_hello", False)))
        self.hello_var.trace_add("write", self.on_hub_change)
        ttk.Checkbutton(top, text="Send the key in hello (only for clients that cannot set headers)", variable=self.hello_var).grid(
            row=1, column=1, columnspan=4, sticky="w", **pad)
        top.columnconfigure(1, weight=1)

        # devices (takes the spare width) | settings (never narrower than form_w)
        mid = ttk.Frame(root)
        mid.grid(row=1, column=0, sticky="nsew", padx=8, pady=4)
        mid.rowconfigure(0, weight=1)
        self.form_w = self.px(470)
        mid.columnconfigure(0, weight=3)
        mid.columnconfigure(1, weight=2, minsize=self.form_w)

        left = ttk.LabelFrame(mid, text="Devices")
        left.grid(row=0, column=0, sticky="nsew", padx=(0, 8))
        left.rowconfigure(0, weight=1)
        left.columnconfigure(0, weight=1)
        # row height from the font, not a fixed pixel value (it would overlap at 125 % / 150 %)
        line = tkfont.nametofont("TkDefaultFont").metrics("linespace")
        ttk.Style(root).configure("Treeview", rowheight=int(line * 1.4))
        self.tree = ttk.Treeview(left, columns=("id", "driver", "target", "status"), show="headings", selectmode="browse", height=6)
        # all columns share the width (status gets the most), so a narrow window hides none
        for col, title, w in (("id", "Device", 100), ("driver", "Driver", 70), ("target", "Instrument", 120), ("status", "Status", 170)):
            self.tree.heading(col, text=title, anchor="w")
            self.tree.column(col, width=self.px(w), minwidth=self.px(40), stretch=True, anchor="w")
        self.tree.tag_configure("connected", foreground="#1f7a3a")
        self.tree.tag_configure("offline", foreground="#b42318")
        self.tree.tag_configure("disabled", foreground="#8a8a85")
        self.tree.bind("<<TreeviewSelect>>", self.on_tree_select)
        self.tree.grid(row=0, column=0, sticky="nsew", padx=6, pady=6)
        # first run: say where devices come from (placed over the empty list)
        self.empty_hint = ttk.Label(left, wraplength=self.px(330), justify="left", foreground="#6b6b66",
                                    text="No devices yet. Pair this PC: in the benchlink dashboard, Devices → + Add device → "
                                         "Phone, tablet, scope or PC, copy the link, then click Pair… here. Then add its instruments "
                                         "(Add device, then Add to benchlink).")
        bar = ttk.Frame(left)
        bar.grid(row=1, column=0, sticky="we", padx=6, pady=(0, 6))
        ttk.Button(bar, text="Add device", command=self.add_device).pack(side="left")
        ttk.Button(bar, text="Import device file…", command=self.import_device_file).pack(side="left", padx=(4, 0))
        ttk.Button(bar, text="Remove", command=self.remove_device).pack(side="left", padx=4)
        ttk.Button(bar, text="Test instrument", command=self.test_instrument).pack(side="right")

        # settings: scrollable, so a low window never cuts fields off
        right = ttk.LabelFrame(mid, text="Device settings")
        right.grid(row=0, column=1, sticky="nsew")
        right.rowconfigure(0, weight=1)
        right.columnconfigure(0, weight=1)
        bg = ttk.Style(root).lookup("TFrame", "background") or None
        self.form_canvas = tk.Canvas(right, highlightthickness=0, borderwidth=0, width=self.form_w - self.px(30), background=bg)
        fsb = self.form_scrollbar = ttk.Scrollbar(right, orient="vertical", command=self.form_canvas.yview)
        self.form_canvas.configure(yscrollcommand=fsb.set)
        self.form_canvas.grid(row=0, column=0, sticky="nsew", padx=(4, 0), pady=4)
        fsb.grid(row=0, column=1, sticky="ns", pady=4)
        self.form = ttk.Frame(self.form_canvas)
        self.form_window = self.form_canvas.create_window(0, 0, window=self.form, anchor="nw")
        self.form.bind("<Configure>", lambda e: self.update_form_scroll())
        self.form_canvas.bind("<Configure>", self.on_form_resize)
        for w in (self.form_canvas, self.form):
            w.bind("<Enter>", lambda e: self.root.bind_all("<MouseWheel>", self.on_wheel))
            w.bind("<Leave>", lambda e: self.root.unbind_all("<MouseWheel>"))
        self.wrap_labels: list[ttk.Label] = []

        bottom = ttk.Frame(root)
        bottom.grid(row=2, column=0, sticky="we", padx=8, pady=4)
        self.start_btn = ttk.Button(bottom, text="▶ Start agent", command=self.toggle_agent)
        self.start_btn.pack(side="left", padx=(0, 4))
        self.save_btn = ttk.Button(bottom, text="Save", command=self.save)
        self.save_btn.pack(side="left", padx=(0, 4))
        self.restart_btn = ttk.Button(bottom, text="↻ Restart", command=self.restart_agent)
        self.state_label = ttk.Label(bottom, text="Agent stopped")
        self.state_label.pack(side="left", padx=(8, 0))
        self.change_label = ttk.Label(bottom, text="", foreground="#b35c00")
        self.change_label.pack(side="left", padx=(12, 0))
        self.autostart_var = tk.BooleanVar(value=bool(self.settings.get("autostart", False)))
        self.autostart_var.trace_add("write", lambda *_: self.store_setting("autostart", self.autostart_var.get()))
        ttk.Checkbutton(bottom, text="Start the agent when this window opens", variable=self.autostart_var).pack(side="right")

        files = ttk.Frame(root)
        files.grid(row=3, column=0, sticky="we", padx=8)
        files.columnconfigure(1, weight=1)
        ttk.Label(files, text="Config file:").grid(row=0, column=0, sticky="w")
        self.path_label = ttk.Label(files, text="", foreground="#6b6b66")
        self.path_label.grid(row=0, column=1, sticky="w", padx=4)
        ttk.Button(files, text="Open…", command=self.open_file).grid(row=0, column=2, padx=4)
        ttk.Button(files, text="Save as…", command=self.save_as).grid(row=0, column=3)

        logf = ttk.LabelFrame(root, text="Log")
        logf.grid(row=4, column=0, sticky="nsew", padx=8, pady=(4, 8))
        logf.rowconfigure(0, weight=1)
        logf.columnconfigure(0, weight=1)
        self.log_text = tk.Text(logf, height=4, wrap="none", state="disabled", font=("Consolas", 9) if sys.platform == "win32" else ("monospace", 9))
        sb = ttk.Scrollbar(logf, command=self.log_text.yview)
        self.log_text.configure(yscrollcommand=sb.set)
        self.log_text.grid(row=0, column=0, sticky="nsew", padx=(6, 0), pady=6)
        sb.grid(row=0, column=1, sticky="ns", pady=6)
        self.update_title()

    def on_form_resize(self, event):
        # the form is as wide as its scroll area; long hints wrap to that width
        self.form_canvas.itemconfigure(self.form_window, width=event.width)
        self.update_wraps(event.width)
        self.update_form_scroll()

    def update_form_scroll(self):
        self.form_canvas.configure(scrollregion=self.form_canvas.bbox("all"))
        # the scrollbar only when the settings are taller than the space for them
        if self.form.winfo_reqheight() > self.form_canvas.winfo_height() + 2:
            self.form_scrollbar.grid()
        else:
            self.form_scrollbar.grid_remove()
            self.form_canvas.yview_moveto(0)

    def update_wraps(self, width: int | None = None):
        width = width or self.form_canvas.winfo_width()
        label_w = self.form.grid_bbox(0, 0)[2] if self.form.winfo_children() else 0
        wrap = max(self.px(120), width - label_w - self.px(24))
        for lbl in self.wrap_labels:
            if lbl.winfo_exists():
                lbl.configure(wraplength=wrap)

    def on_wheel(self, event):
        if self.form.winfo_height() > self.form_canvas.winfo_height():
            self.form_canvas.yview_scroll(int(-event.delta / 120) or (-1 if event.delta > 0 else 1), "units")

    # -- device list --------------------------------------------------------------------------
    def refresh_tree(self):
        statuses = self.runner.statuses() if self.runner.running else {}
        sel = self.tree.selection()
        self.tree.delete(*self.tree.get_children())
        for i, d in enumerate(self.data["device"]):
            if d.get("enabled", True) is False:
                status, tag = "disabled", "disabled"
            else:
                status = statuses.get(d.get("id"), "running" if self.runner.running else "–")
                tag = "connected" if status == "connected" else "offline" if status.startswith("offline") else ""
            self.tree.insert("", "end", iid=str(i), values=(d.get("id", ""), d.get("driver", ""), device_target(d), status), tags=(tag,) if tag else ())
        if sel and self.tree.exists(sel[0]):
            self.tree.selection_set(sel[0])
        if self.data["device"]:
            self.empty_hint.place_forget()
        else:
            self.empty_hint.place(in_=self.tree, x=self.px(12), y=self.px(36))

    def update_statuses(self):
        statuses = self.runner.statuses() if self.runner.running else {}
        for i, d in enumerate(self.data["device"]):
            iid = str(i)
            if not self.tree.exists(iid) or d.get("enabled", True) is False:
                continue
            status = statuses.get(d.get("id"), "running" if self.runner.running else "–")
            tag = "connected" if status == "connected" else "offline" if status.startswith("offline") else ""
            self.tree.set(iid, "status", status)
            self.tree.item(iid, tags=(tag,) if tag else ())

    def on_tree_select(self, _=None):
        sel = self.tree.selection()
        if sel and int(sel[0]) != self.current:
            self.show_form(int(sel[0]))

    def select(self, i: int):
        self.tree.selection_set(str(i))
        self.show_form(i)

    def add_device(self):
        ids = {d.get("id") for d in self.data["device"]}
        n = 1
        while f"device{n}" in ids:
            n += 1
        self.data["device"].append({"id": f"device{n}", "driver": "rigol_mho", "key": "", "simulate": True})
        self.mark_dirty()
        self.refresh_tree()
        self.select(len(self.data["device"]) - 1)

    def remove_device(self):
        if self.current is None:
            return
        d = self.data["device"][self.current]
        me = pairing.computer_of(self.data)
        behind = me is not None and me is not d and any(d.get(k) for k, _ in KEY_SOURCES)
        if not messagebox.askyesno("Remove device", f"Remove '{d.get('id')}'?\n" + (
                "It is deleted in benchlink too (with its history)." if behind else "(The device stays in the dashboard.)")):
            return
        if not behind:
            self.drop_device(d)
            return
        try:
            hub, gw_key = config.hub_url(self.url_var.get()), config._resolve_key(me, self.config_path.parent)
        except config.ConfigError as exc:
            self.alert("Remove device", f"Not removed: {exc}")
            return
        did = str(d.get("id"))

        def done(res):  # the request runs off the window's thread (it may wait for the network)
            if isinstance(res, Exception):
                self.alert("Remove device", f"Not removed: {res}")
                return
            if not res:
                self.info("Remove device", f"'{did}' was added in the dashboard: delete it there (Devices, {did}, Manage).")
            self.drop_device(d)
        self.in_background(lambda: pairing.remove_instrument(hub, gw_key, did), done)

    def drop_device(self, d: dict) -> None:
        """Removes [d] from this configuration (if it is still in it)."""
        idx = next((i for i, x in enumerate(self.data["device"]) if x is d), None)
        if idx is None:
            return
        del self.data["device"][idx]
        self.current = None
        self.mark_dirty()
        self.refresh_tree()
        if self.data["device"]:
            self.select(0)
        else:
            self.clear_form()

    # -- device form --------------------------------------------------------------------------
    def clear_form(self):
        for w in self.form.winfo_children():
            w.destroy()
        self.form_vars = {}
        self.hints = {}
        self.wrap_labels = []
        self.invalid = {}  # the rebuilt form shows the stored (valid) values again

    # The form has two columns: labels, and the inputs (which take all the width). Hints and
    # descriptions go below their input, never next to it, so they cannot widen the inputs.
    def _label(self, text, row):
        ttk.Label(self.form, text=text).grid(row=row, column=0, sticky="nw", padx=(2, 8), pady=4)

    def _note(self, text, row, color="#6b6b66") -> ttk.Label:
        lbl = ttk.Label(self.form, text=text, foreground=color, justify="left")
        lbl.grid(row=row, column=1, sticky="w", pady=(0, 4))
        self.wrap_labels.append(lbl)
        return lbl

    def show_form(self, i: int):
        self.current = i
        self.clear_form()
        d = self.data["device"][i]
        f = self.form
        f.columnconfigure(1, weight=1)
        row = 0

        def bind(var, setter):
            var.trace_add("write", lambda *_: (setter(), self.mark_dirty(), self.refresh_row()))
            return var

        self._label("Device id", row)
        idv = bind(tk.StringVar(value=d.get("id", "")), lambda: self.set_field("id", self.form_vars["id"].get().strip()))
        self.form_vars["id"] = idv
        ttk.Entry(f, textvariable=idv).grid(row=row, column=1, sticky="we", pady=4)
        row += 1
        self.id_hint = self._note("", row, "#b42318")
        self.id_hint.grid_remove()  # shown by check_id() only when there is a problem
        row += 1

        en = bind(tk.BooleanVar(value=d.get("enabled", True) is not False), lambda: (
            self.set_field("enabled", None if self.form_vars["enabled"].get() else False), self.root.after_idle(self.refresh_tree)))
        self.form_vars["enabled"] = en
        ttk.Checkbutton(f, text="Enabled (connect this device)", variable=en).grid(row=row, column=1, sticky="w", pady=(0, 4))
        row += 1

        self._label("Driver", row)
        drv = tk.StringVar(value=d.get("driver", "rigol_mho"))
        self.form_vars["driver"] = drv
        cb = ttk.Combobox(f, textvariable=drv, values=sorted(DRIVERS), state="readonly")
        cb.grid(row=row, column=1, sticky="we", pady=4)
        cb.bind("<<ComboboxSelected>>", lambda _: self.change_driver(drv.get()))
        row += 1
        self._note(DRIVER_FORMS.get(drv.get(), {}).get("title", ""), row)
        row += 1

        # key: exactly one of key / key_env / key_file
        src = next((k for k, _ in KEY_SOURCES if d.get(k)), "key")
        self._label("Key from", row)
        srcv = tk.StringVar(value=src)
        self.form_vars["key_source"] = srcv
        names = dict(KEY_SOURCES)
        srcname = tk.StringVar(value=names[src])
        kcb = ttk.Combobox(f, textvariable=srcname, values=[n for _, n in KEY_SOURCES], state="readonly")
        kcb.grid(row=row, column=1, sticky="we", pady=4)
        kcb.bind("<<ComboboxSelected>>", lambda _: (srcv.set(next(k for k, n in KEY_SOURCES if n == srcname.get())), self.change_key_source()))
        row += 1
        self._label("Key" if src == "key" else "Variable name" if src == "key_env" else "Key file", row)
        kv = bind(tk.StringVar(value=str(d.get(src, ""))), self.store_key)
        self.form_vars["key_value"] = kv
        kf = ttk.Frame(f)
        kf.grid(row=row, column=1, sticky="we", pady=4)
        kf.columnconfigure(0, weight=1)
        self.key_entry = ttk.Entry(kf, textvariable=kv, show="•" if src == "key" else "")
        self.key_entry.grid(row=0, column=0, sticky="we")
        if src == "key":
            showv = tk.BooleanVar(value=False)
            ttk.Checkbutton(kf, text="show", variable=showv, command=lambda: self.key_entry.config(show="" if showv.get() else "•")).grid(row=0, column=1, padx=(6, 0))
        elif src == "key_file":
            ttk.Button(kf, text="Choose…", command=self.choose_key_file).grid(row=0, column=1, padx=(6, 0))
        row += 1
        self._note({
            "key": "Paste the key from the dashboard (Add device, or New key on the device page). Click Save to store it in the config file.",
            "key_env": "Name of an environment variable that holds the key. A double-clicked program only sees variables set in Windows, not in a PowerShell window.",
            "key_file": "A text file that contains only the key (path relative to the config file).",
        }[src], row)
        row += 1

        self._label("Description", row)
        dv = bind(tk.StringVar(value=d.get("description", "")), lambda: self.set_field("description", self.form_vars["description"].get() or None))
        self.form_vars["description"] = dv
        ttk.Entry(f, textvariable=dv).grid(row=row, column=1, sticky="we", pady=4)
        row += 1
        self._note("Optional, shown to AI agents.", row)
        row += 1
        me = pairing.computer_of(self.data)
        if me is not None and me is not d and not any(d.get(k) for k, _ in KEY_SOURCES):
            # an instrument behind this PC: benchlink gives it its own id and key (DEVICE_MODEL.md section 2)
            ttk.Button(f, text="Add to benchlink", command=self.add_to_benchlink).grid(row=row, column=1, sticky="w", pady=4)
            row += 1
            self._note("Creates it in benchlink, behind this PC, with its own key (the id comes from the Device id above).", row)
            row += 1

        spec = DRIVER_FORMS.get(d.get("driver", ""), {"fields": [], "options": []})
        ttk.Separator(f).grid(row=row, column=0, columnspan=2, sticky="we", pady=6)
        row += 1
        for key, text, typ, default in spec["fields"]:
            if d.get("simulate") and key in ("host", "port", "timeout_s"):
                continue  # the built-in simulator brings its own address
            row = self.field_row(f, row, key, text, typ, default, d, None)
        opts = d.get("options", {}) if isinstance(d.get("options"), dict) else {}
        for key, text, typ, default in spec["options"]:
            row = self.field_row(f, row, key, text, typ, default, opts, "options")

        # options the form does not know, as TOML (e.g. emergency_stop_commands)
        known = {k for k, *_ in spec["options"]}
        extra = {k: v for k, v in opts.items() if k not in known}
        self._label("More options", row)
        self._note('Other driver options as TOML, e.g.\nemergency_stop_commands = [":SOUR1:OUTP OFF"]', row)
        row += 1
        self.extra_text = tk.Text(f, height=3, width=20, font=("Consolas", 9) if sys.platform == "win32" else ("monospace", 9))
        self.extra_initial = config.dumps({"x": extra}).split("[x]\n", 1)[1].strip() if extra else ""
        self.extra_text.insert("1.0", self.extra_initial)
        self.extra_text.edit_modified(False)
        self.extra_text.grid(row=row, column=0, columnspan=2, sticky="we", pady=4)
        self.extra_text.bind("<<Modified>>", self.on_extra_modified)
        row += 1
        self.extra_hint = self._note("", row, "#b42318")
        self.check_id()
        self.form_canvas.yview_moveto(0)
        self.root.after_idle(self.update_wraps)

    def field_row(self, f, row, key, text, typ, default, target: dict, section: str | None) -> int:
        name = f"{section or ''}.{key}"
        if typ == "bool":
            v = tk.BooleanVar(value=bool(target.get(key, default)))
            ttk.Checkbutton(f, text=text, variable=v).grid(row=row, column=0, columnspan=2, sticky="w", pady=4)
            if key == "simulate":
                row += 1
                self._note("Starts a simulated Rigol MHO934 inside this agent: no instrument and no address needed.", row)
            elif key == "remote_screen":
                row += 1
                self._note("Relays the scope's own screen (its web control) to the benchlink dashboard, where you can operate it by tapping. Only the dashboard can open it, never Claude.", row)
        else:
            self._label(text, row)
            v = tk.StringVar(value="" if target.get(key) is None else str(target.get(key)))
            fr = ttk.Frame(f)
            fr.grid(row=row, column=1, sticky="we", pady=4)
            fr.columnconfigure(0, weight=1)
            ttk.Entry(fr, textvariable=v).grid(row=0, column=0, sticky="we")
            # fixed width, so every input in the form has the same width
            hint = ttk.Label(fr, text=f"default {default}" if default not in ("", None) else "", foreground="#6b6b66", width=14)
            hint.grid(row=0, column=1, sticky="w", padx=(6, 0))
            hint.default_text = hint.cget("text")
            self.hints[name] = hint
        self.form_vars[name] = v
        v.trace_add("write", lambda *_: (self.store_typed(key, typ, v, section, name), self.mark_dirty(), self.refresh_row()))
        if key == "simulate":
            # rebuild later, not inside the variable's own callback
            v.trace_add("write", lambda *_: self.root.after_idle(lambda: self.show_form(self.current)))
        return row + 1

    def device(self) -> dict:
        return self.data["device"][self.current]

    def set_field(self, key, value):
        d = self.device()
        if value is None:
            d.pop(key, None)
        else:
            d[key] = value
        if key == "id":
            self.check_id()

    def check_id(self):
        did = self.device().get("id", "")
        dup = sum(1 for d in self.data["device"] if d.get("id") == did) > 1
        msg = "" if DEVICE_ID_RE.match(did) and not dup else "This id is already used by another device." if dup else "Use lowercase letters, digits, - and _ (as in the dashboard)."
        self.id_hint.config(text=msg)
        if msg:
            self.id_hint.grid()
        else:
            self.id_hint.grid_remove()

    def store_typed(self, key, typ, var, section, name=""):
        d = self.device()
        target = d.setdefault("options", {}) if section else d
        raw = var.get()
        if typ == "bool":
            if raw:
                target[key] = True
            else:
                target.pop(key, None)
        elif str(raw).strip() == "":
            target.pop(key, None)
        else:
            try:
                target[key] = int(raw) if typ == "int" else float(raw) if typ == "float" else str(raw).strip()
            except ValueError:
                # keep the last valid value while typing, but remember that the form differs
                self.set_invalid(name, "a whole number" if typ == "int" else "a number")
                return
        self.set_invalid(name, None)
        if section and not target:
            d.pop("options", None)

    def set_invalid(self, name: str, expected: str | None) -> None:
        hint = self.hints.get(name)
        if expected:
            self.invalid[name] = expected
            if hint:
                hint.config(text="not a number" if "number" in expected else f"must be {expected}", foreground="#b42318")
        else:
            self.invalid.pop(name, None)
            if hint:
                hint.config(text=hint.default_text, foreground="#6b6b66")

    def form_problem(self) -> str | None:
        if not self.invalid or self.current is None:
            return None
        did = self.data["device"][self.current].get("id", "?")
        fields = ", ".join(n.split(".", 1)[1] for n in self.invalid)
        return f"Device '{did}': {fields} must be {' / '.join(sorted(set(self.invalid.values())))}. Fix the field(s) first."

    # dialogs, replaced in tests
    def alert(self, title: str, message: str) -> None:
        messagebox.showerror(title, message)

    def info(self, title: str, message: str) -> None:
        messagebox.showinfo(title, message)

    def ask(self, title: str, message: str) -> bool:
        return messagebox.askyesno(title, message)

    # -- import a device file downloaded from the dashboard ----------------------------------
    def import_device_file(self):
        p = filedialog.askopenfilename(title="Import device file (from the dashboard)", initialdir=str(Path.home() / "Downloads"),
                                       filetypes=[("benchlink device file", "*.toml"), ("All files", "*.*")])
        if not p:
            return
        try:
            summary = self.import_devices(config.load_data(p))
        except (OSError, config.ConfigError) as exc:
            self.alert("Import device file", f"Cannot import {p}:\n{exc}")
            return
        log.info("imported %s: %s", p, summary)
        no_host = [str(d.get("id")) for d in self.data["device"] if d.get("driver") in agent_main.SIMULATED_DRIVERS and not d.get("simulate") and not str(d.get("host") or "").strip()]
        nxt = (f"Enter the instrument's IP address for {', '.join(no_host)} (Instrument IP address), then click Start agent." if no_host
               else "Click Start agent to connect (it also saves).")
        self.info("Import device file", f"{summary}.\n\n{nxt} The downloaded file holds the key: you can delete it now.")

    def import_devices(self, data: dict) -> str:
        """Merge the devices of a downloaded file into this configuration: new ids are added,
        for known ids only the key is replaced (the other settings stay). The hub URL is taken
        when this window has none, or after asking when it differs."""
        devs = data.get("device")
        if not isinstance(devs, list) or not devs:
            raise config.ConfigError("the file has no [[device]] section")
        url = str((data.get("hub") or {}).get("url") or "").strip()
        cur = self.url_var.get().strip()
        if url and url != cur and (cur in ("", "wss://", "ws://") or self.ask("Hub URL", f"The file is for {url}\nbut this window uses {cur}.\n\nUse the file's hub URL?")):
            self.url_var.set(url)
        done, last = [], None
        for nd in devs:
            did = str(nd.get("id", ""))
            if not DEVICE_ID_RE.match(did) or not nd.get("driver"):
                raise config.ConfigError(f"invalid device entry {did!r} (id and driver are required)")
            idx = next((i for i, d in enumerate(self.data["device"]) if d.get("id") == did), None)
            if idx is None:
                self.data["device"].append({k: v for k, v in nd.items() if v not in ("", None)})
                last = len(self.data["device"]) - 1
                done.append(f"'{did}' added")
            else:
                d = self.data["device"][idx]
                for k, _ in KEY_SOURCES:
                    d.pop(k, None)
                for k, _ in KEY_SOURCES:
                    if nd.get(k):
                        d[k] = nd[k]
                if nd.get("description") and not d.get("description"):
                    d["description"] = nd["description"]
                last = idx
                done.append(f"'{did}': new key (other settings kept)")
        self.mark_dirty()
        self.refresh_tree()
        self.select(last)
        return "; ".join(done)

    # -- pairing and instruments behind this PC (docs/DEVICE_MODEL.md sections 1 and 2) -------------
    def in_background(self, work, done) -> None:
        """Runs work() (network) off the window's thread, then done(result or exception) on it:
        the result comes back through a queue the window's own thread reads (Tk is not thread-safe)."""
        results: queue.Queue = queue.Queue()

        def run():
            try:
                res = work()
            except Exception as exc:  # shown by done()
                res = exc
            results.put(res)

        def check():
            try:
                res = results.get_nowait()
            except queue.Empty:
                self.root.after(100, check)
                return
            done(res)
        threading.Thread(target=run, daemon=True).start()
        self.root.after(100, check)

    def pair_dialog(self):
        link = simpledialog.askstring("Pair with benchlink", "The pairing link from the dashboard\n(Devices, + Add device, Phone, tablet, scope or PC):", parent=self.root)
        if not link:
            return
        try:
            hub, pair_url, token = pairing.parse_link(link)
        except pairing.PairingError as exc:
            self.alert("Pair", str(exc))
            return
        name = simpledialog.askstring("Pair with benchlink", "This PC's name in benchlink:", initialvalue=pairing.default_name(), parent=self.root)
        if not name:
            return
        if self.dirty and not self.save():
            return
        # the file it pairs: the one open now, also if another is opened while the request runs
        path = self.config_path
        self.state_label.config(text="Pairing…")

        def done(res):
            self.state_label.config(text="Agent running" if self.runner.running else "Agent stopped")
            if isinstance(res, Exception):
                self.alert("Pair", f"Not paired: {res}")
                return
            did, key, label = res
            # the configuration as it is now (edits made while the request ran are kept): this window's
            # if that file is still open, else the file as it is on disk
            try:
                if self.config_path == path:
                    current = self.clean_data()
                else:
                    current = config.load_data(path) if path.exists() else None
                new, kept, replaced = pairing.plan(current, hub, did, key, label)
                if replaced and path.exists():
                    config.save_data(path.with_name(path.name + ".bak"), current)
                config.save_data(path, new)
            except (OSError, config.ConfigError) as exc:
                self.alert("Pair", f"Paired as {did}, but {path} could not be written: {exc}")
                return
            if self.config_path == path:
                self.load_path(path)
            msg = f"This PC is {did} in benchlink ({path})." + (f"\n\nThe file for {replaced} is kept as {path.name}.bak." if replaced else "")
            msg += "\n\nAdd its instruments with Add device, then Add to benchlink; then Start agent."
            if not kept:
                self.info("Pair", msg)
                return

            def adopt():  # the same benchlink: its instruments move to the new identity
                problems = []
                for dev in kept:
                    try:
                        pairing.adopt_instrument(hub, key, config._resolve_key(dev, path.parent))
                    except (pairing.PairingError, config.ConfigError) as exc:
                        problems.append(f"{dev.get('id')}: {exc}")
                return problems

            def adopted(problems):
                extra = ("\n\nNot taken over (still behind the old identity):\n" + "\n".join(problems)) if isinstance(problems, list) and problems else \
                    (f"\n\nTaking over the instruments failed: {problems}" if isinstance(problems, Exception) else "")
                self.info("Pair", msg + extra)
            self.in_background(adopt, adopted)

        self.in_background(lambda: pairing.pair(pair_url, token, name.strip(), ""), done)

    def undo_add(self, hub: str, gw_key: str, device_id: str) -> None:
        """Deletes an instrument just added in benchlink again, off the window's thread (it may wait for the network)."""
        def run():
            try:
                pairing.remove_instrument(hub, gw_key, device_id)
            except pairing.PairingError as exc:
                log.warning("%s: could not delete it in benchlink again (%s): delete it in the dashboard", device_id, exc)
        threading.Thread(target=run, daemon=True).start()

    def add_to_benchlink(self):
        if self.current is None:
            return
        d = self.data["device"][self.current]
        me = pairing.computer_of(self.data)
        if me is None:
            return
        problem = self.form_problem()
        if problem:
            self.alert("Add to benchlink", problem)
            return
        try:
            hub = config.hub_url(self.url_var.get())
            gw_key = config._resolve_key(me, self.config_path.parent)
        except config.ConfigError as exc:
            self.alert("Add to benchlink", str(exc))
            return
        index, name, note = self.current, str(d.get("id") or d.get("driver")), str(d.get("description") or "")
        # one request per device at a time (a double click): a second one would orphan an instrument
        if id(d) in self.adding:
            return
        self.adding.add(id(d))

        def done(res):
            self.adding.discard(id(d))
            if isinstance(res, Exception):
                self.alert("Add to benchlink", f"Not added: {res}")
                return
            did, key, _ = res
            try:
                same_hub = config.hub_url(self.url_var.get()) == hub
            except config.ConfigError:
                same_hub = False
            # the list, the device or the hub changed meanwhile: the new instrument is not kept
            if not same_hub or index >= len(self.data["device"]) or self.data["device"][index] is not d or any(d.get(k) for k, _ in KEY_SOURCES):
                self.undo_add(hub, gw_key, did)  # the list changed meanwhile: not kept
                return
            d["id"], d["key"] = did, key
            if not self.save():
                self.undo_add(hub, gw_key, did)  # not in the file: not in benchlink either
                d.pop("key", None)
                return
            self.refresh_tree()
            self.select(index)
            self.info("Add to benchlink", f"{did} is in benchlink, behind this PC. Restart the agent to connect it.")
        self.in_background(lambda: pairing.add_instrument(hub, gw_key, name, note), done)

    def store_key(self):
        d = self.device()
        src = self.form_vars["key_source"].get()
        for k, _ in KEY_SOURCES:
            d.pop(k, None)
        d[src] = self.form_vars["key_value"].get().strip()

    def change_key_source(self):
        self.store_key()
        self.mark_dirty()
        self.show_form(self.current)

    def choose_key_file(self):
        p = filedialog.askopenfilename(title="Key file", initialdir=str(self.config_path.parent))
        if p:
            self.form_vars["key_value"].set(p)

    def change_driver(self, driver: str):
        d = self.device()
        if d.get("driver") == driver:
            return
        d["driver"] = driver
        if driver not in agent_main.SIMULATED_DRIVERS:
            d.pop("simulate", None)
        d.pop("options", None)  # options belong to the old driver
        self.mark_dirty()
        self.refresh_row()
        self.show_form(self.current)

    def on_extra_modified(self, _=None):
        if not self.extra_text.edit_modified():
            return
        self.extra_text.edit_modified(False)
        text = self.extra_text.get("1.0", "end").strip()
        if text == self.extra_initial:
            return
        self.extra_initial = text
        try:
            extra = config.tomllib.loads(text) if text else {}
        except config.tomllib.TOMLDecodeError as exc:
            # the stored options stay the old ones: Save and Start refuse until this is fixed
            self.extra_hint.config(text=f"not valid TOML: {exc}")
            self.invalid[".more options"] = "valid TOML"
            self.mark_dirty()
            return
        self.extra_hint.config(text="")
        self.invalid.pop(".more options", None)
        d = self.device()
        spec = DRIVER_FORMS.get(d.get("driver", ""), {"options": []})
        known = {k for k, *_ in spec["options"]}
        opts = {k: v for k, v in d.get("options", {}).items() if k in known}
        opts.update(extra)
        if opts:
            d["options"] = opts
        else:
            d.pop("options", None)
        self.mark_dirty()

    def refresh_row(self):
        if self.current is None or not self.tree.exists(str(self.current)):
            return
        d = self.device()
        self.tree.set(str(self.current), "id", d.get("id", ""))
        self.tree.set(str(self.current), "driver", d.get("driver", ""))
        self.tree.set(str(self.current), "target", device_target(d))

    def on_hub_change(self, *_):
        if self.loading:
            return
        self.data["hub"]["url"] = self.url_var.get().strip()
        if self.hello_var.get():
            self.data["hub"]["key_in_hello"] = True
        else:
            self.data["hub"].pop("key_in_hello", None)
        self.data["logging"]["level"] = self.level_var.get()
        self.mark_dirty()

    # -- files --------------------------------------------------------------------------------
    def save(self) -> bool:
        problem = self.form_problem()
        if problem:
            self.alert("Save", problem)
            return False
        try:
            config.save_data(self.config_path, self.clean_data())
        except (OSError, config.ConfigError) as exc:
            self.alert("Save", f"Cannot save {self.config_path}:\n{exc}")
            return False
        self.dirty = False
        self.store_setting("config_path", str(self.config_path))
        self.update_title()
        log.info("saved %s", self.config_path)
        return True

    def clean_data(self) -> dict:
        data = {"hub": dict(self.data["hub"]), "logging": dict(self.data["logging"]), "device": []}
        for d in self.data["device"]:
            d = {k: v for k, v in d.items() if v not in ("", None) or k in ("key",)}
            data["device"].append(d)
        return data

    def save_as(self):
        p = filedialog.asksaveasfilename(title="Save configuration", defaultextension=".toml", initialfile="agent.toml",
                                         initialdir=str(self.config_path.parent), filetypes=[("TOML", "*.toml"), ("All files", "*.*")])
        if p:
            self.config_path = Path(p)
            self.save()

    def open_file(self):
        if self.dirty and not messagebox.askyesno("Open", "Discard unsaved changes?"):
            return
        p = filedialog.askopenfilename(title="Open agent.toml", initialdir=str(self.config_path.parent), filetypes=[("TOML", "*.toml"), ("All files", "*.*")])
        if p:
            self.load_path(Path(p))

    def load_path(self, path: Path) -> None:
        self.config_path = path
        self.data = self.load_or_default(self.config_path)
        # Setting the variables fires on_hub_change; it must not copy the old window's values
        # into the file that was just loaded.
        self.loading = True
        try:
            self.url_var.set(self.data["hub"].get("url", ""))
            self.level_var.set(str(self.data["logging"].get("level", "INFO")).upper())
            self.hello_var.set(bool(self.data["hub"].get("key_in_hello", False)))
        finally:
            self.loading = False
        self.dirty = False
        self.change_gen += 1  # a running agent still uses the previous file: offer a restart
        self.store_setting("config_path", str(self.config_path))
        self.current = None
        self.clear_form()
        self.refresh_tree()
        if self.data["device"]:
            self.select(0)
        self.update_title()

    def store_setting(self, key, value):
        self.settings[key] = value
        save_gui_settings(self.settings)

    def open_dashboard(self):
        url = self.url_var.get().strip().replace("wss://", "https://", 1).replace("ws://", "http://", 1)
        url = url.split("/device/connect")[0]
        if url.startswith("http"):
            webbrowser.open(url)

    # -- running ------------------------------------------------------------------------------
    def toggle_agent(self):
        if self.stopping:
            return
        if self.runner.running:
            self.request_stop("Stopping…")
            return
        self.start_agent()

    def request_stop(self, text: str) -> None:
        self.stopping = True
        self.runner.stop()
        self.state_label.config(text=text)
        self.start_btn.config(state="disabled")
        self.restart_btn.config(state="disabled")

    def start_agent(self) -> bool:
        if self.closing or self.stopping or self.runner.running:
            return False  # never two agents at once (they would fight over the same devices)
        problem = self.form_problem()
        if problem:
            self.alert("Cannot start", problem)
            return False
        if self.dirty and not self.save():
            return False
        try:
            cfg = validate_data(self.clean_data(), self.config_path.parent)
        except config.ConfigError as exc:
            self.alert("Cannot start", str(exc))
            return False
        root = logging.getLogger()
        root.setLevel(getattr(logging, cfg.log_level, logging.INFO))
        if self.file_handler:
            root.removeHandler(self.file_handler)
            self.file_handler = None
        if cfg.log_file:
            p = Path(cfg.log_file)
            if not p.is_absolute():
                p = self.config_path.parent / p
            try:
                self.file_handler = logging.handlers.RotatingFileHandler(p, maxBytes=2_000_000, backupCount=3, encoding="utf-8")
                self.file_handler.setFormatter(logging.Formatter("%(asctime)s %(levelname)-7s %(name)s: %(message)s"))
                root.addHandler(self.file_handler)
            except OSError as exc:
                log.warning("no log file: %s", exc)
        self.runner.start(cfg)
        self.run_gen = self.change_gen  # the agent runs with exactly what is saved now
        self.start_btn.config(text="■ Stop agent")
        self.state_label.config(text=f"Agent running with {len(cfg.devices)} device(s)")
        self.update_title()
        self.refresh_tree()
        return True

    def restart_agent(self):
        """Stop, then start again with the saved settings (agent_exited does the start). The new
        settings are checked first: if they cannot start, the running agent is left alone."""
        if self.stopping or self.restart_pending:
            return
        if self.form_problem():
            self.alert("Cannot restart", self.form_problem())
            return
        try:
            validate_data(self.clean_data(), self.config_path.parent)
        except config.ConfigError as exc:
            self.alert("Cannot restart", f"{exc}\n\nThe agent keeps running with the previous settings.")
            return
        if self.dirty and not self.save():
            return
        if self.runner.running:
            self.restart_pending = True
            self.request_stop("Restarting…")
        else:
            self.start_agent()

    def agent_exited(self):
        self.stopping = False
        self.restart_btn.config(state="normal")
        self.start_btn.config(text="▶ Start agent", state="normal")
        self.state_label.config(text="Agent stopped" + (f" – error: {self.runner.error}" if self.runner.error else ""))
        if self.runner.error:
            self.errors.append(self.runner.error)
        self.refresh_tree()
        self.update_title()
        if self.restart_pending and not self.closing:
            self.restart_pending = False
            self.start_agent()

    def test_instrument(self):
        if self.current is None:
            return
        d = dict(self.device())
        action = TEST_ACTIONS.get(d.get("driver", ""))
        if not action:
            messagebox.showinfo("Test instrument", "No read-only test action is known for this driver.")
            return
        # the test does not use the hub, so the key does not matter (it may not exist yet)
        for k in ("key_env", "key_file"):
            d.pop(k, None)
        d["key"] = "-"
        try:
            cfg = validate_data({"hub": {"url": "ws://localhost"}, "device": [d]}, self.config_path.parent)
        except config.ConfigError as exc:
            self.alert("Test instrument", str(exc))
            return
        log.info("%s: testing the instrument with '%s' (read-only, without the hub)…", d.get("id"), action)

        def run():
            async def go():
                sims = await agent_main.start_simulators(cfg)
                dev = cfg.devices[0]
                drv = create_driver(dev.driver, dev.id, dev.raw)
                try:
                    return await asyncio.wait_for(drv.handle(action, {}), 15)
                finally:
                    await drv.close()
                    for s in sims:
                        await s.stop()

            try:
                content = asyncio.run(go())
                text = " ".join(c.get("text") or json.dumps(c.get("data"))[:300] for c in content if c["type"] in ("text", "json"))
                log.info("%s: instrument answered: %s", d.get("id"), text)
            except (ActionError, OSError, asyncio.TimeoutError) as exc:
                log.error("%s: test failed: %s", d.get("id"), exc or type(exc).__name__)
            except Exception as exc:
                log.exception("%s: test failed: %s", d.get("id"), exc)

        threading.Thread(target=run, daemon=True).start()

    # -- loop ---------------------------------------------------------------------------------
    def poll(self):
        lines = []
        try:
            while True:
                item = self.log_q.get_nowait()
                if item is None:
                    self.agent_exited()
                else:
                    lines.append(item)
        except queue.Empty:
            pass
        if lines:
            self.log_text.configure(state="normal")
            self.log_text.insert("end", "\n".join(lines) + "\n")
            n = int(self.log_text.index("end-1c").split(".")[0])
            if n > 2000:
                self.log_text.delete("1.0", f"{n - 2000}.0")
            self.log_text.configure(state="disabled")
            self.log_text.see("end")
        if self.runner.running:
            self.update_statuses()
        self._poll_id = self.root.after(300, self.poll)

    def on_tk_error(self, exc_type, exc, tb):
        log.error("window error", exc_info=(exc_type, exc, tb))
        self.errors.append(f"{exc_type.__name__}: {exc}")

    def on_close(self):
        if self.dirty:
            ans = messagebox.askyesnocancel("benchlink agent", "Save your changes before closing?")
            if ans is None:
                return
            if ans and not self.save():
                return
        self.closing = True
        self.restart_pending = False
        if self.runner.running:
            self.request_stop("Stopping…")
            self.wait_and_quit(time.monotonic() + 10)
        else:
            self.dispose()
            self.root.destroy()

    def wait_and_quit(self, deadline: float):
        if self.runner.running and time.monotonic() < deadline:
            self.root.after(100, lambda: self.wait_and_quit(deadline))
        else:
            self.dispose()
            self.root.destroy()


def _windows_dpi_aware() -> None:
    if sys.platform == "win32":
        try:
            import ctypes

            ctypes.windll.shcore.SetProcessDpiAwareness(1)
        except Exception:
            pass


def run_gui(config_path: str | None = None, autostart: bool | None = None, selftest_s: float | None = None, expect_connected: bool = False) -> int:
    """Open the window. selftest_s: close after that many seconds and return 0 if nothing failed
    (with expect_connected: only if every enabled device connected); used by CI."""
    _windows_dpi_aware()
    settings = load_gui_settings()
    path = Path(config_path or settings.get("config_path") or default_config_path()).expanduser()
    root = tk.Tk()
    try:
        ttk.Style(root).theme_use("vista" if sys.platform == "win32" else "clam")
    except tk.TclError:
        pass
    app = AgentApp(root, path)
    start = settings.get("autostart", False) if autostart is None else autostart
    if start and app.data["device"]:
        root.after(300, app.start_agent)
    result = {"code": 0}
    if selftest_s:
        def finish():
            if app.errors:
                result["code"] = 1
            if expect_connected:
                st = app.runner.statuses()
                enabled = [d["id"] for d in app.data["device"] if d.get("enabled", True) is not False]
                if not enabled or any(st.get(i) != "connected" for i in enabled):
                    if sys.stderr:  # None under pythonw
                        print(f"selftest: not all devices connected: {st}", file=sys.stderr)
                    result["code"] = 1
            if sys.stderr:
                print(f"selftest: errors={app.errors}", file=sys.stderr)
            app.dirty = False
            app.on_close()

        root.after(int(selftest_s * 1000), finish)
    root.mainloop()
    return result["code"]
