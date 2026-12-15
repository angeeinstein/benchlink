"""Driver base class: actions, manifest and dispatch."""

from __future__ import annotations

import inspect
import logging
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

    def manifest_entry(self) -> dict:
        return {
            "name": self.name,
            "description": self.description,
            "input_schema": self.input_schema,
            "mutating": self.mutating,
        }


def action(name: str, description: str, input_schema: dict | None = None, mutating: bool = False):
    """Decorator marking a driver method as a manifest action.

    The method receives the validated args as keyword arguments and returns a list of content
    items (see protocol.text / json_content / image), a single item, a str, or a dict.
    """

    def deco(fn: Callable[..., Awaitable[Any]]):
        fn._benchlink_action = ActionSpec(
            name=name,
            description=description,
            input_schema=input_schema or dict(EMPTY_SCHEMA),
            mutating=mutating,
            method=fn.__name__,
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

    def __init__(self, device_id: str, config: dict):
        self.device_id = device_id
        self.config = config
        self.options: dict = dict(config.get("options", {}))
        self.log = logging.getLogger(f"benchlink.{device_id}")
        if config.get("description"):
            self.description = config["description"]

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

    def manifest(self) -> dict:
        specs = self.action_specs()
        if "emergency_stop" not in specs:
            raise TypeError(f"driver {type(self).__name__} must implement emergency_stop")
        return {
            "vendor": self.vendor,
            "model": self.model,
            "kind": self.kind,
            "description": self.description,
            "supports_scpi": self.supports_scpi,
            "actions": [s.manifest_entry() for s in specs.values() if s.name != "scpi"],
        }

    async def handle(self, action_name: str, args: Any) -> list[dict]:
        specs = self.action_specs()
        spec = specs.get(action_name)
        if spec is None:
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
    if isinstance(result, dict) and result.get("type") in ("text", "json", "image"):
        return [result]
    if isinstance(result, list) and all(isinstance(i, dict) and "type" in i for i in result):
        return result
    return [protocol.json_content(result)]
