"""Driver base class: actions, manifest and dispatch."""

from __future__ import annotations

import asyncio
import dataclasses
import inspect
import logging
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

from .. import protocol

EMPTY_SCHEMA = {"type": "object", "properties": {}, "additionalProperties": False}


@dataclass
class ActionSpec:
    name: str
    description: str
    input_schema: dict = field(default_factory=lambda: dict(EMPTY_SCHEMA))
    mutating: bool = False
    method: str = ""
    access: str = "normal"
    confirm: bool = False
    ui: dict | None = None
    access_min: str | None = None
    history: bool = False
    #: It may run beside another action (a long wait): the hub sends it at once (PROTOCOL.md section 3.4).
    concurrent: bool = False
    #: A reading action that the dashboard runs first with the same arguments; its text is in the question.
    check_action: str | None = None
    #: What the action uses (camera, microphone, sensors, location): the owner sets access per category.
    category: str | None = None
    #: For testing or service, not everyday use: listed by name only for AI agents, folded in the dashboard.
    advanced: bool = False

    def manifest_entry(self) -> dict:
        entry = {
            "name": self.name,
            "description": self.description,
            "input_schema": self.input_schema,
            "mutating": self.mutating,
        }
        # Optional fields only when set, so manifests of existing drivers stay as they were.
        if self.access != "normal":
            entry["access"] = self.access
        if self.access_min:
            entry["access_min"] = self.access_min
        if self.confirm:
            entry["confirm"] = True
        if self.history:
            entry["history"] = True
        if self.concurrent:
            entry["concurrent"] = True
        if self.check_action:
            entry["check_action"] = self.check_action
        if self.advanced:
            entry["advanced"] = True
        if self.category:
            entry["category"] = self.category
        if self.ui:
            entry["ui"] = self.ui
        return entry


ACCESS_LEVELS = ("normal", "explicit", "dashboard", "none")


def action(
    name: str,
    description: str,
    input_schema: dict | None = None,
    mutating: bool = False,
    access: str = "normal",
    confirm: bool = False,
    ui: dict | None = None,
    access_min: str | None = None,
    history: bool = False,
    category: str | None = None,
    concurrent: bool = False,
    check_action: str | None = None,
    advanced: bool = False,
):
    """Decorator marking a driver method as a manifest action.

    The method receives the validated args as keyword arguments and returns a list of content
    items (see protocol.text / json_content / image), a single item, a str, or a dict.

    access (enforced by the hub, PROTOCOL.md section 3.1): "normal", "explicit" (Claude must pass
    confirm: true, which it may only do when the user asked for exactly this), "dashboard" (only a
    person in the dashboard) or "none" (listed only). confirm: the dashboard asks before running it.
    ui: optional dashboard hints, e.g. {"group": "Output", "widget": "slider", "unit": "V"}.
    access_min: the loosest level the owner may choose in the dashboard (e.g. a camera's capture:
    access "explicit", access_min "normal" for its free mode).
    category: what the action uses ("camera", "microphone", "sensors", "location"); without it, the
    driver's own `category`. The owner sets access per category in the dashboard.
    check_action: the name of a reading action with the same arguments. The dashboard runs it first and
    shows its text in the question; when it fails, the action is not offered.
    advanced: for testing or service, not everyday use: AI agents get only its name at first, and the
    dashboard keeps it folded.
    concurrent: it may run beside another action, e.g. one that waits for minutes. Its method must
    not use an instrument connection in the middle of what another action does there.
    """
    if access not in ACCESS_LEVELS:
        raise ValueError(f"action {name}: access must be one of {ACCESS_LEVELS}")
    if access_min is not None and (access_min not in ACCESS_LEVELS or ACCESS_LEVELS.index(access_min) >= ACCESS_LEVELS.index(access)):
        raise ValueError(f"action {name}: access_min must be a level looser than access")

    def deco(fn: Callable[..., Awaitable[Any]]):
        fn._benchlink_action = ActionSpec(
            name=name,
            description=description,
            input_schema=input_schema or dict(EMPTY_SCHEMA),
            mutating=mutating,
            method=fn.__name__,
            access=access,
            confirm=confirm,
            ui=ui,
            access_min=access_min,
            history=history,
            category=category,
            concurrent=concurrent,
            check_action=check_action,
            advanced=advanced,
        )
        return fn

    return deco


class ActionError(Exception):
    """An error that is reported to the caller as the response's `error` text."""


class Driver:
    """Base class. Subclasses set the manifest fields and define actions with @action."""

    vendor = "generic"
    model = "generic"
    kind = "generic"
    description = ""
    supports_scpi = False
    #: The category of this driver's actions (camera, microphone, sensors, ...), unless an action names its own.
    category: str | None = None
    #: Shared conventions this driver follows, e.g. ["power_output/1", "telemetry/1"] (ROADMAP.md).
    traits: list[str] = []
    #: Whether the device can switch something (an output, a light, a relay): only then the dashboard
    #: shows its STOP (docs/DEVICE_MODEL.md section 5); False is sent as "outputs": false.
    outputs: bool = True
    #: The device's own page in its network, shown as a link in the dashboard (http or https only).
    local_url: str | None = None
    #: Telemetry channels, e.g. [{"name": "out1.v", "unit": "V", "label": "Voltage"}]. A driver that
    #: declares channels implements read_telemetry().
    telemetry_channels: list[dict] = []
    #: Seconds between telemetry samples (option telemetry_period_s overrides it).
    telemetry_period_s: float = 1.0
    #: (width, height) of the screen a driver can relay from the instrument's web control
    #: (remote_screen.py); None: it cannot. Used only if the device sets remote_screen = true.
    remote_screen_size: tuple[int, int] | None = None
    #: Ports where the instrument's web control may listen, tried in this order until one serves the
    #: screen; local_web_control_ports: the order when the agent runs on the instrument itself
    #: (host 127.0.0.1), where the port can differ from the one the LAN sees.
    web_control_ports: tuple[int, ...] = (80,)
    local_web_control_ports: tuple[int, ...] | None = None
    MAX_PENDING_EVENTS = 100

    def __init__(self, device_id: str, config: dict):
        self.device_id = device_id
        self.config = config
        self.options: dict = dict(config.get("options", {}))
        self.log = logging.getLogger(f"benchlink.{device_id}")
        if config.get("description"):
            self.description = config["description"]
        if "telemetry_period_s" in self.options:
            self.telemetry_period_s = max(0.1, float(self.options["telemetry_period_s"]))
        self._events: list[dict] = []
        self._event_signal: asyncio.Event | None = None
        self._manifest_signal: asyncio.Event | None = None
        #: ws:// addresses where the instrument's web control may be, tried in order (the remote
        #: screen relay keeps the first that serves the screen); set if the owner switched it on
        self.remote_screen_urls: list[str] = []
        self.remote_screen_url: str | None = None  # the first (preferred) of them
        if config.get("remote_screen"):
            if self.remote_screen_size is None:
                self.log.warning("remote_screen = true is ignored: driver %s has no remote screen", type(self).__name__)
            else:
                host = config.get("host", "")
                local = host in ("127.0.0.1", "localhost", "::1")
                if config.get("remote_screen_url"):
                    urls = [str(config["remote_screen_url"])]  # given: only this one
                else:
                    ports = self.local_web_control_ports if local and self.local_web_control_ports else self.web_control_ports
                    name = "127.0.0.1" if local else host
                    urls = [f"ws://{name}" + ("" if p == 80 else f":{p}") for p in ports]
                for url in urls:
                    if not url.startswith(("ws://", "wss://")) or not url.split("://", 1)[1]:
                        raise ValueError(f"remote_screen_url must be ws://host[:port], not {url!r}")
                self.remote_screen_urls = urls
                self.remote_screen_url = urls[0]

    # -- events and telemetry -------------------------------------------------------------
    def emit_event(self, name: str, data: Any = None, level: str = "info", clears: list[str] | None = None) -> None:
        """Queue an event for the hub (sent as soon as connected; the oldest are dropped when
        more than MAX_PENDING_EVENTS wait). level: "info", "warning" or "alarm". clears: names of
        earlier events this one resolves, so the dashboard no longer shows them as the device's alert."""
        self._events.append(protocol.event(name, data, level, clears))
        del self._events[: -self.MAX_PENDING_EVENTS]
        if self._event_signal is not None:
            self._event_signal.set()
        self.log.log(logging.WARNING if level != "info" else logging.INFO, "event %s (%s): %s", name, level, data)

    def take_events(self) -> list[dict]:
        events, self._events = self._events, []
        return events

    def requeue_events(self, events: list[dict]) -> None:
        self._events[:0] = events
        del self._events[: -self.MAX_PENDING_EVENTS]
        if self._event_signal is not None:
            self._event_signal.set()

    def event_signal(self) -> asyncio.Event:
        if self._event_signal is None:
            self._event_signal = asyncio.Event()
            if self._events:
                self._event_signal.set()
        return self._event_signal

    def manifest_changed(self) -> None:
        """Something in manifest() is different now (a range, a limit): the hub gets it without a reconnect."""
        self.manifest_signal().set()

    def manifest_signal(self) -> asyncio.Event:
        if self._manifest_signal is None:
            self._manifest_signal = asyncio.Event()
        return self._manifest_signal

    async def read_telemetry(self) -> dict | None:
        """Current values of the telemetry channels ({name: number|bool|None}), or None to skip."""
        return None

    @staticmethod
    def now() -> float:
        return time.time()

    # -- actions ----------------------------------------------------------------------------
    @classmethod
    def action_specs(cls) -> dict[str, ActionSpec]:
        specs: dict[str, ActionSpec] = {}
        for klass in reversed(cls.__mro__):
            for attr, val in vars(klass).items():
                spec = getattr(val, "_benchlink_action", None)
                if spec is not None:
                    specs[spec.name] = spec
        return specs

    def action_enabled(self, name: str) -> bool:
        """False for an opt-in action the device's config has not switched on: it is neither in
        the manifest nor callable."""
        return True

    def manifest(self) -> dict:
        specs = {k: v for k, v in self.action_specs().items() if self.action_enabled(k)}
        if "emergency_stop" not in specs:
            raise TypeError(f"driver {type(self).__name__} must implement emergency_stop")
        manifest = {
            "vendor": self.vendor,
            "model": self.model,
            "kind": self.kind,
            "description": self.description,
            "supports_scpi": self.supports_scpi,
            "actions": [self._with_category(s).manifest_entry() for s in specs.values() if s.name != "scpi"],
        }
        if self.traits:
            manifest["traits"] = list(self.traits)
        if self.local_url:
            manifest["local_url"] = self.local_url
        if not self.outputs:
            manifest["outputs"] = False
        if self.telemetry_channels:
            manifest["telemetry"] = [dict(c) for c in self.telemetry_channels]
        if self.remote_screen_url and self.remote_screen_size:
            w, h = self.remote_screen_size
            manifest["remote_screen"] = {"codec": "h264", "width": w, "height": h}
        return manifest

    def _with_category(self, spec: ActionSpec) -> ActionSpec:
        """The spec with the driver's category, unless it names its own (never emergency_stop)."""
        if spec.category or not self.category or spec.name == "emergency_stop":
            return spec
        return dataclasses.replace(spec, category=self.category)

    async def handle(self, action_name: str, args: Any) -> list[dict]:
        specs = self.action_specs()
        spec = specs.get(action_name)
        if spec is None or not self.action_enabled(action_name):
            raise ActionError(f"unknown action '{action_name}'")
        try:
            kwargs = protocol.validate_args(args, spec.input_schema)
        except ValueError as exc:
            raise ActionError(str(exc)) from None
        method = getattr(self, spec.method)
        result = method(**kwargs)
        if inspect.isawaitable(result):
            result = await result
        return normalize_content(result)

    # -- lifecycle --------------------------------------------------------------------------
    async def start(self) -> None:
        """Called once before the first connection."""

    async def close(self) -> None:
        """Release resources. Must not send commands to the instrument."""


def normalize_content(result: Any) -> list[dict]:
    if result is None:
        return [protocol.text("OK")]
    if isinstance(result, str):
        return [protocol.text(result)]
    if isinstance(result, dict) and result.get("type") in ("text", "json", "image", "audio", "file"):
        return [result]
    if isinstance(result, list) and all(isinstance(i, dict) and "type" in i for i in result):
        return result
    return [protocol.json_content(result)]
