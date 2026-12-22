"""SCPI over a raw TCP socket.

`ResponseParser` is a pure, incremental parser for instrument answers: either a line terminated by
`\\n`, or an IEEE 488.2 block (`#<n><len><data>`, or `#0<data>\\n` indefinite). It is fed whatever
the socket returns, so it handles answers split over any number of TCP reads.

`ScpiClient` owns one TCP connection to one instrument and serializes commands with a lock, so
commands from different requests never interleave.
"""

from __future__ import annotations

import asyncio
import logging
import time
from dataclasses import dataclass

log = logging.getLogger(__name__)


class ScpiError(Exception):
    """Communication or protocol error with the instrument."""


class ScpiTimeout(ScpiError):
    pass


def _reason(exc: BaseException) -> str:
    """Readable reason for an exception; timeouts have no message of their own."""
    text = str(exc).strip()
    if text:
        return text
    if isinstance(exc, (asyncio.TimeoutError, TimeoutError)):
        return "timed out"
    return type(exc).__name__


@dataclass
class Block:
    """An IEEE 488.2 block answer."""

    data: bytes


class ResponseParser:
    """Incremental parser for one SCPI answer at a time.

    feed() returns the parsed answer (a `str` without the trailing newline, or a `Block`) once it is
    complete, otherwise None. Bytes after the answer stay in the buffer for the next answer, except
    the single `\\n` (or `\\r\\n`) terminating a block, which is dropped.
    """

    def __init__(self, max_block_bytes: int = 64 * 1024 * 1024, max_line_bytes: int = 16 * 1024 * 1024):
        self.buf = bytearray()
        self.max_block_bytes = max_block_bytes
        self.max_line_bytes = max_line_bytes
        self._drop_terminator = False

    def reset(self) -> None:
        self.buf.clear()
        self._drop_terminator = False

    def feed(self, data: bytes = b"") -> "str | Block | None":
        if data:
            self.buf += data
        if self._drop_terminator:
            if self.buf[:2] == b"\r\n":
                del self.buf[:2]
                self._drop_terminator = False
            elif self.buf[:1] == b"\n":
                del self.buf[:1]
                self._drop_terminator = False
            elif self.buf[:1] == b"\r" and len(self.buf) == 1:
                return None  # wait for the possible "\n"
            elif self.buf:
                self._drop_terminator = False
        if not self.buf:
            return None
        if self.buf[0:1] == b"#":
            return self._parse_block()
        return self._parse_line()

    def _parse_line(self) -> "str | None":
        idx = self.buf.find(b"\n")
        if idx < 0:
            if len(self.buf) > self.max_line_bytes:
                raise ScpiError(f"line answer longer than {self.max_line_bytes} bytes")
            return None
        line = bytes(self.buf[:idx])
        del self.buf[: idx + 1]
        if line.endswith(b"\r"):
            line = line[:-1]
        return line.decode("utf-8", errors="replace")

    def _parse_block(self) -> "Block | None":
        if len(self.buf) < 2:
            return None
        n_char = chr(self.buf[1])
        if not n_char.isdigit():
            raise ScpiError(f"invalid block header byte {self.buf[1:2]!r}")
        n = int(n_char)
        if n == 0:
            # Indefinite-length block: data until newline. Binary data could contain "\n";
            # instruments use this form only for short data, so that limitation is accepted.
            idx = self.buf.find(b"\n", 2)
            if idx < 0:
                return None
            data = bytes(self.buf[2:idx])
            del self.buf[: idx + 1]
            return Block(data)
        if len(self.buf) < 2 + n:
            return None
        digits = bytes(self.buf[2 : 2 + n])
        if not digits.isdigit():
            raise ScpiError(f"invalid block length {digits!r}")
        length = int(digits)
        if length > self.max_block_bytes:
            raise ScpiError(f"block of {length} bytes exceeds limit of {self.max_block_bytes}")
        start = 2 + n
        if len(self.buf) < start + length:
            return None
        data = bytes(self.buf[start : start + length])
        del self.buf[: start + length]
        # drop the terminating newline now if it is already here, otherwise on the next feed()
        if self.buf[:2] == b"\r\n":
            del self.buf[:2]
        elif self.buf[:1] == b"\n":
            del self.buf[:1]
        elif self.buf[:1] == b"\r" or not self.buf:
            self._drop_terminator = True
        return Block(data)


def split_commands(command: str) -> list[str]:
    """Split a SCPI command line at ';' outside of quoted strings."""
    parts, cur, quote = [], [], None
    for ch in command:
        if quote:
            cur.append(ch)
            if ch == quote:
                quote = None
        elif ch in ("'", '"'):
            quote = ch
            cur.append(ch)
        elif ch == ";":
            parts.append("".join(cur))
            cur = []
        else:
            cur.append(ch)
    parts.append("".join(cur))
    return [p.strip() for p in parts]


def _open_quote(command: str) -> bool:
    """True if a quoted string in the command is never closed."""
    quote = None
    for ch in command:
        if quote:
            if ch == quote:
                quote = None
        elif ch in ("'", '"'):
            quote = ch
    return quote is not None


def is_query(command: str) -> bool:
    """True if every part of the command is a query (header ends with '?').

    Same rule as the hub's read-only check, see docs/PROTOCOL.md section 4.
    """
    command = command.rstrip("\n")
    if not command.strip() or any(ord(c) < 32 and c != "\t" for c in command):
        return False
    if _open_quote(command):  # hides what follows it: an instrument may read ";:RUN" there as a command
        return False
    parts = split_commands(command)
    if any(not p for p in parts):
        return False
    return all(p.split(None, 1)[0].endswith("?") for p in parts)


def expects_answer(command: str) -> bool:
    """True if the instrument will send an answer: at least one part is a query."""
    return any(p.split(None, 1)[0].endswith("?") for p in split_commands(command) if p)


def validate_command(command: str) -> str:
    command = command.rstrip("\r\n")
    if not command.strip():
        raise ValueError("empty SCPI command")
    if any(ord(c) < 32 and c != "\t" for c in command):
        raise ValueError("SCPI command contains control characters")
    if len(command) > 4096:
        raise ValueError("SCPI command too long")
    return command


class ScpiClient:
    """One instrument, one TCP connection, one command at a time."""

    def __init__(
        self,
        host: str,
        port: int = 5555,
        timeout_s: float = 5.0,
        connect_timeout_s: float = 3.0,
        max_block_bytes: int = 64 * 1024 * 1024,
    ):
        self.host = host
        self.port = port
        self.timeout_s = timeout_s
        self.connect_timeout_s = connect_timeout_s
        self.max_block_bytes = max_block_bytes
        self.lock = asyncio.Lock()
        self._reader: asyncio.StreamReader | None = None
        self._writer: asyncio.StreamWriter | None = None
        self._parser = ResponseParser(max_block_bytes=max_block_bytes)

    # -- connection -------------------------------------------------------------------------
    async def _ensure_connected(self) -> None:
        if self._writer is not None and not self._writer.is_closing():
            return
        try:
            self._reader, self._writer = await asyncio.wait_for(
                asyncio.open_connection(self.host, self.port), self.connect_timeout_s
            )
        except (OSError, asyncio.TimeoutError) as exc:
            self._reader = self._writer = None
            raise ScpiError(f"cannot reach the instrument at {self.host}:{self.port} ({_reason(exc)}): is it switched on, "
                            "on this network, and is the address right?") from None
        self._parser.reset()
        log.debug("connected to %s:%s", self.host, self.port)

    async def close(self) -> None:
        """Close the socket without sending anything to the instrument."""
        w, self._writer, self._reader = self._writer, None, None
        self._parser.reset()
        if w is not None:
            w.close()
            try:
                await asyncio.wait_for(w.wait_closed(), 1.0)
            except Exception:
                pass

    async def _discard_stale(self) -> None:
        """Drop late answers from earlier commands (e.g. after a timeout) before a new command."""
        assert self._reader is not None
        stale = len(self._parser.buf)
        self._parser.reset()
        while True:
            try:
                data = await asyncio.wait_for(self._reader.read(65536), 0.001)
            except asyncio.TimeoutError:
                break
            if not data:
                await self.close()
                raise ScpiError("instrument closed the connection")
            stale += len(data)
        if stale:
            log.warning("discarded %d stale bytes from %s", stale, self.host)

    # -- commands ---------------------------------------------------------------------------
    async def write(self, command: str) -> None:
        async with self.lock:
            await self._write_unlocked(command)

    async def _write_unlocked(self, command: str) -> None:
        command = validate_command(command)
        await self._ensure_connected()
        await self._discard_stale()
        assert self._writer is not None
        try:
            self._writer.write(command.encode("utf-8") + b"\n")
            await asyncio.wait_for(self._writer.drain(), self.timeout_s)
        except (OSError, asyncio.TimeoutError) as exc:
            await self.close()
            raise ScpiError(f"write failed: {_reason(exc)}") from None

    async def _read_unlocked(self, timeout_s: float) -> "str | Block":
        assert self._reader is not None
        deadline = time.monotonic() + timeout_s
        answer = self._parser.feed()
        while answer is None:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                await self.close()
                raise ScpiTimeout(f"no complete answer within {timeout_s:.1f} s")
            try:
                data = await asyncio.wait_for(self._reader.read(262144), remaining)
            except asyncio.TimeoutError:
                continue
            except OSError as exc:
                await self.close()
                raise ScpiError(f"read failed: {_reason(exc)}") from None
            if not data:
                await self.close()
                raise ScpiError("instrument closed the connection")
            try:
                answer = self._parser.feed(data)
            except ScpiError:
                await self.close()
                raise
        return answer

    async def query(self, command: str, timeout_s: float | None = None) -> "str | Block":
        """Send a query and return its answer (str or Block)."""
        async with self.lock:
            return await self._query_unlocked(command, timeout_s)

    async def _query_unlocked(self, command: str, timeout_s: float | None = None) -> "str | Block":
        try:
            await self._write_unlocked(command)
            return await self._read_unlocked(timeout_s or self.timeout_s)
        except asyncio.CancelledError:
            # The answer may still be arriving: drop the connection so it cannot be mistaken
            # for the answer to the next command.
            self._abort()
            raise

    def _abort(self) -> None:
        w, self._writer, self._reader = self._writer, None, None
        self._parser.reset()
        if w is not None:
            w.close()

    async def query_text(self, command: str, timeout_s: float | None = None) -> str:
        ans = await self.query(command, timeout_s)
        if isinstance(ans, Block):
            raise ScpiError(f"expected a text answer to {command!r}, got a {len(ans.data)} byte block")
        return ans.strip()

    async def query_block(self, command: str, timeout_s: float | None = None) -> bytes:
        ans = await self.query(command, timeout_s)
        if not isinstance(ans, Block):
            raise ScpiError(f"expected a block answer to {command!r}, got text {ans[:80]!r}")
        return ans.data

    async def execute(self, command: str, timeout_s: float | None = None) -> "str | Block | None":
        """Send any command; read an answer only if the command contains a query."""
        command = validate_command(command)
        async with self.lock:
            if expects_answer(command):
                return await self._query_unlocked(command, timeout_s)
            await self._write_unlocked(command)
            return None



class LockedSession:
    """Run several commands while holding the instrument lock (no interleaving in between)."""

    def __init__(self, client: ScpiClient):
        self.c = client

    async def __aenter__(self) -> "LockedSession":
        await self.c.lock.acquire()
        return self

    async def __aexit__(self, *exc) -> None:
        self.c.lock.release()

    async def write(self, command: str) -> None:
        await self.c._write_unlocked(command)

    async def query(self, command: str, timeout_s: float | None = None) -> "str | Block":
        return await self.c._query_unlocked(command, timeout_s)

    async def query_text(self, command: str, timeout_s: float | None = None) -> str:
        ans = await self.query(command, timeout_s)
        if isinstance(ans, Block):
            raise ScpiError(f"expected a text answer to {command!r}, got a {len(ans.data)} byte block")
        return ans.strip()

    async def query_block(self, command: str, timeout_s: float | None = None) -> bytes:
        ans = await self.query(command, timeout_s)
        if not isinstance(ans, Block):
            raise ScpiError(f"expected a block answer to {command!r}, got text {ans[:80]!r}")
        return ans.data


def locked(client: ScpiClient) -> LockedSession:
    return LockedSession(client)


async def one_shot(host: str, port: int, commands: list[str], timeout_s: float = 3.0) -> list[str]:
    """Open a separate short-lived connection, send commands, close.

    Used for emergency stop so it never waits behind a long transfer on the main connection.
    Queries in `commands` are answered and returned; other commands return "".
    """
    client = ScpiClient(host, port, timeout_s=timeout_s, connect_timeout_s=timeout_s)
    out = []
    try:
        for cmd in commands:
            ans = await client.execute(cmd)
            out.append(ans if isinstance(ans, str) else "")
    finally:
        await client.close()
    return out
