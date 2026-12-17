"""Generic SCPI instrument over a raw TCP socket."""

from __future__ import annotations

import base64

from .. import protocol
from ..scpi import Block, ScpiClient, ScpiError, ScpiTimeout, one_shot
from .base import ActionError, Driver, action

BLOCK_INLINE_LIMIT = 256 * 1024


def printable_text(data: bytes) -> str | None:
    """The block as text if it is text (UTF-8, printable characters and line breaks), else None."""
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        return None
    if all(c.isprintable() or c in "\r\n\t" for c in text):
        return text
    return None


def answer_to_content(answer) -> list[dict]:
    """Map a SCPI answer to protocol content as described in docs/PROTOCOL.md section 4."""
    if answer is None:
        return [protocol.text("OK")]
    if isinstance(answer, Block):
        data = answer.data
        mime = protocol.sniff_image_mime(data)
        if mime in ("image/png", "image/jpeg"):
            return [protocol.image(data, mime)]
        text = printable_text(data) if len(data) <= BLOCK_INLINE_LIMIT else None
        if text is not None:
            return [protocol.text(text)]  # e.g. a decoded bus table
        if len(data) > BLOCK_INLINE_LIMIT:
            return [protocol.json_content({
                "block_bytes": len(data),
                "head_base64": base64.b64encode(data[:64]).decode(),
                "note": f"binary block larger than {BLOCK_INLINE_LIMIT // 1024} KiB: only its first 64 bytes are shown. "
                        "For waveform data use the get_waveform action, which converts and summarises it.",
            })]
        return [protocol.json_content({"block_bytes": len(data), "base64": base64.b64encode(data).decode()})]
    return [protocol.text(answer)]


class ScpiRawDriver(Driver):
    vendor = "generic"
    model = "SCPI instrument"
    kind = "generic"
    description = "Generic SCPI instrument on a raw TCP socket."
    supports_scpi = True

    def __init__(self, device_id: str, config: dict):
        super().__init__(device_id, config)
        self.host = config["host"]
        self.port = int(config.get("port", 5555))
        self.timeout_s = float(config.get("timeout_s", 5.0))
        for k in ("vendor", "model", "kind"):
            if config.get(k):
                setattr(self, k, config[k])
        self.scpi_client = ScpiClient(self.host, self.port, timeout_s=self.timeout_s)
        self.emergency_stop_commands: list[str] = list(self.options.get("emergency_stop_commands", []))

    async def close(self) -> None:
        await self.scpi_client.close()

    @action(
        "scpi",
        "Send a raw SCPI command; queries return the answer.",
        {
            "type": "object",
            "properties": {
                "command": {"type": "string", "maxLength": 4096},
                "timeout_ms": {"type": "integer", "minimum": 100, "maximum": 600000},
            },
            "required": ["command"],
            "additionalProperties": False,
        },
        mutating=True,
    )
    async def scpi(self, command: str, timeout_ms: int | None = None):
        try:
            ans = await self.scpi_client.execute(command, timeout_ms / 1000 if timeout_ms else None)
        except ValueError as exc:
            raise ActionError(str(exc)) from None
        except ScpiTimeout as exc:
            # Instruments often do not answer an unknown query at all; their error queue says why.
            raise ActionError(f"SCPI error: {exc}{await self._error_queue_note()}") from None
        except ScpiError as exc:
            raise ActionError(f"SCPI error: {exc}") from None
        return answer_to_content(ans)

    async def _error_queue_note(self) -> str:
        try:
            err = (await self.scpi_client.query_text(":SYSTem:ERRor?", 2.0)).strip()
        except ScpiError:
            return ""
        if not err or err.startswith(("0,", "+0,")):
            return ""
        return f"; the instrument reports: {err}"

    @action("identify", "Return the instrument identity (*IDN?).")
    async def identify(self):
        try:
            return await self.scpi_client.query_text("*IDN?")
        except ScpiError as exc:
            raise ActionError(f"SCPI error: {exc}") from None

    @action(
        "emergency_stop",
        "Put the instrument into its safe state (configured command list). Bypasses the queue.",
        mutating=True,
    )
    async def emergency_stop(self):
        cmds = self.emergency_stop_commands
        if not cmds:
            return "No emergency stop commands are configured for this device; nothing was sent."
        return await self._run_emergency_commands(cmds)

    async def _run_emergency_commands(self, cmds: list[str]):
        # Separate connection: never wait behind a long transfer on the main connection.
        try:
            await one_shot(self.host, self.port, cmds, timeout_s=min(self.timeout_s, 3.0))
        except ScpiError as exc:
            raise ActionError(f"emergency stop failed: {exc} (commands: {cmds})") from None
        return protocol.json_content({"sent": cmds})
