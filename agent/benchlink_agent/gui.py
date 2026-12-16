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
from tkinter import filedialog, messagebox, ttk

from . import AGENT_VERSION, config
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

SIMULATE = ("simulate", "Built-in simulated scope (nothing real connected)", "bool", False)
HOST = ("host", "Instrument IP address", "str", "")
PORT = ("port", "SCPI port", "int", 5555)
TIMEOUT = ("timeout_s", "Timeout (s)", "float", 5.0)

DRIVER_FORMS: dict[str, dict] = {
    "rigol_mho": {
        "title": "Rigol MHO900 oscilloscope",
        "fields": [SIMULATE, HOST, PORT, TIMEOUT],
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
}
KEY_SOURCES = (("key", "Key"), ("key_env", "Environment variable"), ("key_file", "Key file"))
TEST_ACTIONS = {"rigol_mho": "identify", "scpi_raw": "identify", "sim_psu": "get_status"}  # read-only


def device_target(dev: dict) -> str:
    if dev.get("driver") == "sim_psu":
        return "simulated"
    if dev.get("simulate"):
        return "built-in simulator"
    return f"{dev.get('host', '?')}:{dev.get('port', 5555)}"


def validate_data(data: dict, base: Path) -> config.Config:
    """config.from_dict plus the checks the drivers would otherwise fail on at start."""
    cfg = config.from_dict(data, base)
    for d in cfg.devices:
        if d.driver not in DRIVERS:
            raise config.ConfigError(f"device '{d.id}': unknown driver '{d.driver}'")
        if d.driver in agent_main.SIMULATED_DRIVERS and not d.raw.get("simulate") and not d.raw.get("host"):
            raise config.ConfigError(f"device '{d.id}': set the instrument's IP address or tick the built-in simulator")
    return cfg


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
        self.loading = False  # while a file is loaded, variable changes are not edits
        # form fields whose text is not a valid value: (field name -> message); the stored value
        # is the last valid one, so Save and Start refuse while any are left
        self.invalid: dict[str, str] = {}
        self.hints: dict[str, ttk.Label] = {}
        self.current: int | None = None  # index of the device in the form
        self.form_vars: dict[str, tk.Variable] = {}
        self.log_q: queue.Queue = queue.Queue()
        self.runner = AgentRunner(on_exit=lambda: self.log_q.put_nowait(None))
        self.log_handler = QueueHandler(self.log_q)
        self.log_handler.setFormatter(logging.Formatter("%(asctime)s %(levelname)-7s %(name)s: %(message)s", "%H:%M:%S"))
        self.file_handler: logging.Handler | None = None
        logging.getLogger().addHandler(self.log_handler)
        logging.getLogger().setLevel(logging.INFO)
        logging.getLogger("websockets").setLevel(logging.WARNING)
        self.errors: list[str] = []

        root.title(f"benchlink agent – {AGENT_VERSION}")
        root.minsize(900, 600)
        root.protocol("WM_DELETE_WINDOW", self.on_close)
        root.report_callback_exception = self.on_tk_error
        self.data = self.load_or_default(config_path)
        self.build()
        self.refresh_tree()
        if self.data["device"]:
            self.select(0)
        self._poll_id = self.root.after(200, self.poll)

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
        self.update_title()

    def update_title(self):
        self.path_label.config(text=str(self.config_path) + ("  (unsaved changes)" if self.dirty else ""))
        if self.runner.running and self.dirty:
            self.state_label.config(text="Agent running – save and restart to apply your changes")

    # -- layout -------------------------------------------------------------------------------
    def build(self):
        pad = {"padx": 6, "pady": 3}
        top = ttk.LabelFrame(self.root, text="Hub")
        top.pack(fill="x", padx=8, pady=(8, 4))
        ttk.Label(top, text="URL").grid(row=0, column=0, sticky="w", **pad)
        self.url_var = tk.StringVar(value=self.data["hub"].get("url", ""))
        self.url_var.trace_add("write", self.on_hub_change)
        ttk.Entry(top, textvariable=self.url_var, width=60).grid(row=0, column=1, sticky="we", **pad)
        ttk.Button(top, text="Open dashboard", command=self.open_dashboard).grid(row=0, column=2, **pad)
        ttk.Label(top, text="Log level").grid(row=0, column=3, sticky="e", **pad)
        self.level_var = tk.StringVar(value=str(self.data["logging"].get("level", "INFO")).upper())
        self.level_var.trace_add("write", self.on_hub_change)
        ttk.Combobox(top, textvariable=self.level_var, values=["DEBUG", "INFO", "WARNING", "ERROR"], width=9, state="readonly").grid(row=0, column=4, **pad)
        self.hello_var = tk.BooleanVar(value=bool(self.data["hub"].get("key_in_hello", False)))
        self.hello_var.trace_add("write", self.on_hub_change)
        ttk.Checkbutton(top, text="Send the key in hello (only for clients that cannot set headers)", variable=self.hello_var).grid(row=1, column=1, columnspan=3, sticky="w", **pad)
        top.columnconfigure(1, weight=1)

        mid = ttk.PanedWindow(self.root, orient="horizontal")
        mid.pack(fill="both", expand=True, padx=8, pady=4)

        left = ttk.LabelFrame(mid, text="Devices")
        self.tree = ttk.Treeview(left, columns=("id", "driver", "target", "status"), show="headings", selectmode="browse", height=8)
        for col, title, w in (("id", "Device", 120), ("driver", "Driver", 80), ("target", "Instrument", 140), ("status", "Status", 260)):
            self.tree.heading(col, text=title)
            self.tree.column(col, width=w, stretch=col == "status")
        self.tree.tag_configure("connected", foreground="#1f7a3a")
        self.tree.tag_configure("offline", foreground="#b42318")
        self.tree.tag_configure("disabled", foreground="#8a8a85")
        self.tree.bind("<<TreeviewSelect>>", self.on_tree_select)
        self.tree.pack(fill="both", expand=True, padx=6, pady=6)
        bar = ttk.Frame(left)
        bar.pack(fill="x", padx=6, pady=(0, 6))
        ttk.Button(bar, text="Add device", command=self.add_device).pack(side="left")
        ttk.Button(bar, text="Remove", command=self.remove_device).pack(side="left", padx=4)
        ttk.Button(bar, text="Test instrument", command=self.test_instrument).pack(side="right")
        mid.add(left, weight=1)

        self.form = ttk.LabelFrame(mid, text="Device settings")
        mid.add(self.form, weight=1)

        bottom = ttk.Frame(self.root)
        bottom.pack(fill="x", padx=8, pady=4)
        self.start_btn = ttk.Button(bottom, text="▶ Start agent", command=self.toggle_agent)
        self.start_btn.pack(side="left")
        ttk.Button(bottom, text="Save", command=self.save).pack(side="left", padx=4)
        self.state_label = ttk.Label(bottom, text="Agent stopped")
        self.state_label.pack(side="left", padx=10)
        self.autostart_var = tk.BooleanVar(value=bool(self.settings.get("autostart", False)))
        self.autostart_var.trace_add("write", lambda *_: self.store_setting("autostart", self.autostart_var.get()))
        ttk.Checkbutton(bottom, text="Start the agent when this window opens", variable=self.autostart_var).pack(side="right")

        files = ttk.Frame(self.root)
        files.pack(fill="x", padx=8)
        ttk.Label(files, text="Config file:").pack(side="left")
        self.path_label = ttk.Label(files, text="", foreground="#6b6b66")
        self.path_label.pack(side="left", padx=4)
        ttk.Button(files, text="Save as…", command=self.save_as).pack(side="right")
        ttk.Button(files, text="Open…", command=self.open_file).pack(side="right", padx=4)

        logf = ttk.LabelFrame(self.root, text="Log")
        logf.pack(fill="both", expand=True, padx=8, pady=(4, 8))
        self.log_text = tk.Text(logf, height=10, wrap="none", state="disabled", font=("Consolas", 9) if sys.platform == "win32" else ("monospace", 9))
        sb = ttk.Scrollbar(logf, command=self.log_text.yview)
        self.log_text.configure(yscrollcommand=sb.set)
        sb.pack(side="right", fill="y")
        self.log_text.pack(fill="both", expand=True, padx=(6, 0), pady=6)
        self.update_title()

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
        if not messagebox.askyesno("Remove device", f"Remove '{d.get('id')}' from this configuration?\n(The device stays in the dashboard.)"):
            return
        del self.data["device"][self.current]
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
        self.invalid = {}  # the rebuilt form shows the stored (valid) values again

    def show_form(self, i: int):
        self.current = i
        self.clear_form()
        d = self.data["device"][i]
        f = self.form
        pad = {"padx": 6, "pady": 3}
        row = 0

        def label(text, r, **kw):
            ttk.Label(f, text=text).grid(row=r, column=0, sticky="w", **pad, **kw)

        def bind(var, setter):
            var.trace_add("write", lambda *_: (setter(), self.mark_dirty(), self.refresh_row()))
            return var

        label("Device id", row)
        idv = bind(tk.StringVar(value=d.get("id", "")), lambda: self.set_field("id", self.form_vars["id"].get().strip()))
        self.form_vars["id"] = idv
        ttk.Entry(f, textvariable=idv, width=28).grid(row=row, column=1, sticky="we", **pad)
        self.id_hint = ttk.Label(f, text="", foreground="#b42318")
        self.id_hint.grid(row=row, column=2, sticky="w")
        row += 1

        en = bind(tk.BooleanVar(value=d.get("enabled", True) is not False), lambda: (
            self.set_field("enabled", None if self.form_vars["enabled"].get() else False), self.root.after_idle(self.refresh_tree)))
        self.form_vars["enabled"] = en
        ttk.Checkbutton(f, text="Enabled (connect this device)", variable=en).grid(row=row, column=1, sticky="w", **pad)
        row += 1

        label("Driver", row)
        drv = tk.StringVar(value=d.get("driver", "rigol_mho"))
        self.form_vars["driver"] = drv
        cb = ttk.Combobox(f, textvariable=drv, values=sorted(DRIVERS), state="readonly", width=26)
        cb.grid(row=row, column=1, sticky="we", **pad)
        cb.bind("<<ComboboxSelected>>", lambda _: self.change_driver(drv.get()))
        ttk.Label(f, text=DRIVER_FORMS.get(drv.get(), {}).get("title", ""), foreground="#6b6b66").grid(row=row, column=2, sticky="w")
        row += 1

        # key: exactly one of key / key_env / key_file
        src = next((k for k, _ in KEY_SOURCES if d.get(k)), "key")
        label("Key from", row)
        srcv = tk.StringVar(value=src)
        self.form_vars["key_source"] = srcv
        kf = ttk.Frame(f)
        kf.grid(row=row, column=1, columnspan=2, sticky="w", **pad)
        for k, text in KEY_SOURCES:
            ttk.Radiobutton(kf, text=text, value=k, variable=srcv, command=self.change_key_source).pack(side="left", padx=(0, 8))
        row += 1
        label("Key" if src == "key" else "Variable name" if src == "key_env" else "File", row)
        kv = bind(tk.StringVar(value=str(d.get(src, ""))), self.store_key)
        self.form_vars["key_value"] = kv
        self.key_entry = ttk.Entry(f, textvariable=kv, width=28, show="•" if src == "key" else "")
        self.key_entry.grid(row=row, column=1, sticky="we", **pad)
        if src == "key":
            showv = tk.BooleanVar(value=False)
            ttk.Checkbutton(f, text="show", variable=showv, command=lambda: self.key_entry.config(show="" if showv.get() else "•")).grid(row=row, column=2, sticky="w")
        elif src == "key_file":
            ttk.Button(f, text="Choose…", command=self.choose_key_file).grid(row=row, column=2, sticky="w")
        row += 1
        ttk.Label(f, text="The key comes from the dashboard (Add device / New key). It is stored in the config file.", foreground="#6b6b66", wraplength=380).grid(
            row=row, column=1, columnspan=2, sticky="w", padx=6)
        row += 1

        label("Description", row)
        dv = bind(tk.StringVar(value=d.get("description", "")), lambda: self.set_field("description", self.form_vars["description"].get() or None))
        self.form_vars["description"] = dv
        ttk.Entry(f, textvariable=dv, width=28).grid(row=row, column=1, columnspan=2, sticky="we", **pad)
        row += 1

        spec = DRIVER_FORMS.get(d.get("driver", ""), {"fields": [], "options": []})
        ttk.Separator(f).grid(row=row, column=0, columnspan=3, sticky="we", pady=6)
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
        label("More options", row, )
        ttk.Label(f, text="TOML, e.g.  emergency_stop_commands = [\":SOUR1:OUTP OFF\"]", foreground="#6b6b66").grid(row=row, column=1, columnspan=2, sticky="w", padx=6)
        row += 1
        self.extra_text = tk.Text(f, height=3, width=48, font=("Consolas", 9) if sys.platform == "win32" else ("monospace", 9))
        self.extra_initial = config.dumps({"x": extra}).split("[x]\n", 1)[1].strip() if extra else ""
        self.extra_text.insert("1.0", self.extra_initial)
        self.extra_text.edit_modified(False)
        self.extra_text.grid(row=row, column=0, columnspan=3, sticky="we", **pad)
        self.extra_text.bind("<<Modified>>", self.on_extra_modified)
        self.extra_hint = ttk.Label(f, text="", foreground="#b42318")
        self.extra_hint.grid(row=row + 1, column=0, columnspan=3, sticky="w", padx=6)
        f.columnconfigure(1, weight=1)
        self.check_id()

    def field_row(self, f, row, key, text, typ, default, target: dict, section: str | None) -> int:
        pad = {"padx": 6, "pady": 3}
        name = f"{section or ''}.{key}"
        if typ == "bool":
            v = tk.BooleanVar(value=bool(target.get(key, default)))
            ttk.Checkbutton(f, text=text, variable=v).grid(row=row, column=1, columnspan=2, sticky="w", **pad)
        else:
            ttk.Label(f, text=text).grid(row=row, column=0, sticky="w", **pad)
            v = tk.StringVar(value="" if target.get(key) is None else str(target.get(key)))
            e = ttk.Entry(f, textvariable=v, width=28)
            e.grid(row=row, column=1, sticky="we", **pad)
            hint = ttk.Label(f, text=f"default {default}" if default not in ("", None) else "", foreground="#6b6b66")
            hint.grid(row=row, column=2, sticky="w")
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
        msg = "" if DEVICE_ID_RE.match(did) and not dup else "already used" if dup else "lowercase letters, digits, - and _"
        self.id_hint.config(text=msg)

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
                hint.config(text=f"must be {expected}", foreground="#b42318")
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

    def alert(self, title: str, message: str) -> None:
        messagebox.showerror(title, message)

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
        if self.runner.running:
            self.runner.stop()
            self.state_label.config(text="Stopping…")
            self.start_btn.config(state="disabled")
            return
        self.start_agent()

    def start_agent(self) -> bool:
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
        self.start_btn.config(text="■ Stop agent")
        self.state_label.config(text=f"Agent running with {len(cfg.devices)} device(s)")
        self.refresh_tree()
        return True

    def agent_exited(self):
        self.start_btn.config(text="▶ Start agent", state="normal")
        self.state_label.config(text="Agent stopped" + (f" – error: {self.runner.error}" if self.runner.error else ""))
        if self.runner.error:
            self.errors.append(self.runner.error)
        self.refresh_tree()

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
        if self.runner.running:
            self.runner.stop()
            self.state_label.config(text="Stopping…")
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
