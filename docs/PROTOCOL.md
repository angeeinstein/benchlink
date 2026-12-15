# benchlink protocol v1

This document is the contract between the benchlink hub (the Cloudflare Worker) and a device. A
"device" is anything that connects to the hub: the Python `benchlink-agent` speaking for one
instrument, an agent running on the instrument itself, or firmware on a microcontroller.

The protocol is deliberately small: JSON text frames over one WebSocket, no binary frames, short
messages, and nothing a small C implementation on an ESP32 cannot do.

Keywords: **must**, **should** and **may** have their usual meaning.

---

## 1. Transport

| Item | Value |
|---|---|
| Endpoint | `wss://<hub-host>/device/connect` (`ws://` only for local development); add `?device_id=<id>` when the key is sent in `hello` |
| Frames | WebSocket **text** frames, each containing exactly one UTF-8 JSON object |
| Binary frames | not used; the hub closes the connection with `4400` if it receives one |
| Max frame size, device → hub | 256 KiB (the hub closes with `4413` on larger frames) |
| Max frame size, hub → device | 64 KiB (requests are small) |
| Connections per device | one; a new authenticated connection for the same device replaces the old one |

Every message has a string field `type`. Field names are `snake_case`.

### Versioning rules

- The `hello` message carries `protocol: 1`. The hub rejects other versions with
  `error` code `protocol_version` and closes with `4400`.
- **Unknown fields are ignored** by both sides. New optional fields can be added without a new
  protocol version.
- **Unknown message types are answered with an `error`** (code `unknown_type`), and the
  connection stays open.

---

## 2. Authentication

Every device has a **device key**: 32 random bytes, encoded as base64url without padding
(43 characters). It is created in the hub dashboard, shown once, and stored by the hub only as a
SHA-256 hash. A key is bound to exactly one `device_id` and can be revoked at any time.

The device presents its key in one of two ways:

1. **HTTP header** on the WebSocket upgrade request (preferred):
   `Authorization: Bearer <key>`
2. **In the `hello` message** as field `key`, for clients that cannot set headers on the upgrade
   request (for example some ESP32 WebSocket libraries). The URL must then name the device, so
   the hub can route the connection before the key arrives:
   `wss://<hub-host>/device/connect?device_id=<device_id>`.

If both are present, the header wins. A wrong key in the header is rejected before the upgrade
with HTTP `401`. A key in `hello` is checked when the `hello` arrives:

- unknown or revoked key, or a key that belongs to a different `device_id` than the one in `hello`
  → `error` code `unauthorized`, close `4401`.
- valid key → `welcome`.

The device must send `hello` within **10 seconds** of the WebSocket opening, otherwise the hub
closes with `4408`. Before `welcome` the device must not send anything other than `hello`.

When a key is revoked in the dashboard, the hub closes an open connection immediately with `4403`.

---

## 3. Messages

### 3.1 `hello` (device → hub)

```json
{
  "type": "hello",
  "protocol": 1,
  "device_id": "mho934",
  "agent_version": "benchlink-agent/0.1.0",
  "key": "optional, see section 2",
  "manifest": { ... }
}
```

`device_id`: 1–64 characters, `[a-z0-9][a-z0-9_-]*`. It must match the id the key was created for.

#### Manifest

```json
{
  "vendor": "RIGOL",
  "model": "MHO934",
  "kind": "oscilloscope",
  "description": "4-channel 12-bit oscilloscope on the bench",
  "supports_scpi": true,
  "actions": [
    {
      "name": "screenshot",
      "description": "Capture the current screen as PNG.",
      "input_schema": { "type": "object", "properties": {}, "additionalProperties": false },
      "mutating": false
    }
  ]
}
```

| Field | Type | Notes |
|---|---|---|
| `vendor`, `model` | string | free text |
| `kind` | string | e.g. `oscilloscope`, `power_supply`, `can_tool`, `generic` |
| `description` | string | shown to the model; keep it short |
| `supports_scpi` | bool | if true, the reserved action `scpi` is available (section 4) |
| `actions` | array | the device's actions |
| `actions[].name` | string | `[a-z][a-z0-9_]*`, max 64 characters, unique |
| `actions[].description` | string | shown to the model |
| `actions[].input_schema` | object | JSON Schema (draft 2020-12 subset) for `args`; `{"type":"object"}` if none |
| `actions[].mutating` | bool | true if the action changes the instrument state; refused when the device is read-only |

The whole manifest must be at most **64 KiB** when serialized. The hub stores the latest manifest it
received; a reconnect with a different manifest replaces it.

Every device **must** implement the action `emergency_stop` and list it in `actions` with
`mutating: true`. It must be safe to call at any time and must bring the device into its safe
state (for an oscilloscope: generator outputs off; for a power supply: output off). If there is
nothing to do, it returns `ok: true` with a text saying so.

### 3.2 `welcome` (hub → device)

```json
{
  "type": "welcome",
  "protocol": 1,
  "device_id": "mho934",
  "server_time": "2026-12-15T10:00:00.000Z",
  "ping_interval_s": 20,
  "offline_after_s": 60,
  "max_frame_bytes": 262144,
  "chunk_bytes": 49152
}
```

The device should use `ping_interval_s` and `chunk_bytes` from `welcome` instead of hard-coded
values when present.

### 3.3 `error` (both directions)

```json
{ "type": "error", "code": "unauthorized", "message": "unknown or revoked key", "id": "optional" }
```

`id` is set when the error refers to a specific request or response. Codes used by the hub:

| Code | Meaning | Followed by close? |
|---|---|---|
| `unauthorized` | missing, wrong or revoked key, or `device_id` mismatch | yes, `4401` |
| `protocol_version` | unsupported `protocol` in `hello` | yes, `4400` |
| `bad_message` | not valid JSON, not an object, or missing required fields | no (yes before `welcome`) |
| `unknown_type` | unknown `type` | no |
| `unknown_request` | `response`/`chunk` for an id that is not pending (e.g. timed out) | no |
| `too_large` | frame, manifest or reassembled payload too big | depends |

A device answers a hub message it cannot understand with `error` code `bad_message` or
`unknown_type`.

### 3.4 `request` (hub → device)

```json
{
  "type": "request",
  "id": "r-6f1c2a9e",
  "action": "get_waveform",
  "args": { "channel": "CHAN1", "output": "summary" },
  "timeout_ms": 30000
}
```

- `id`: opaque string, max 64 characters, unique per connection. The response must echo it.
- `args`: an object, validated by the hub against the action's `input_schema` (basic checks:
  type, required, enum). The device should still validate.
- `timeout_ms`: how long the hub waits for the complete response. After that the hub answers the
  caller with a timeout, sends `cancel` (section 3.7) and ignores late responses for this id.

The hub sends **one request at a time** per device (FIFO queue). The only exception is
`emergency_stop`, which is sent immediately, even while another request is outstanding. A device
must therefore be able to receive an `emergency_stop` request while it is still working on another
request, and should execute it without waiting for that request to finish (for SCPI instruments:
over a separate connection to the instrument).

### 3.5 `response` (device → hub)

```json
{
  "type": "response",
  "id": "r-6f1c2a9e",
  "ok": true,
  "content": [
    { "type": "text", "text": "Vpp = 3.28 V" },
    { "type": "json", "data": { "vpp": 3.28, "unit": "V" } },
    { "type": "image", "mime_type": "image/png", "data": "<base64>" }
  ]
}
```

Failure:

```json
{ "type": "response", "id": "r-6f1c2a9e", "ok": false, "error": "SCPI timeout after 5000 ms", "content": [] }
```

Content items:

| `type` | Fields | Notes |
|---|---|---|
| `text` | `text` | plain text |
| `json` | `data` | any JSON value; returned to the model as compact JSON text |
| `image` | `mime_type`, `data` | `data` is standard base64 (with padding); `image/png` or `image/jpeg` |

`error` is a short human-readable string. `content` may be empty or omitted on failure.

Devices should keep results small: summarize or decimate data rather than returning thousands of
raw samples. The hub caps the size of a response that it hands to the model.

### 3.6 `chunk` (device → hub): large payloads

A response that does not fit into one frame is split. Exactly **one** content item of the response
is sent in chunks; it is marked with `"chunked": true` and has no `data`/`text` field. The response
announces the number of chunks in `chunks`:

```json
{
  "type": "response", "id": "r-6f1c2a9e", "ok": true, "chunks": 3,
  "content": [ { "type": "image", "mime_type": "image/png", "chunked": true } ]
}
{ "type": "chunk", "id": "r-6f1c2a9e", "seq": 0, "data_b64": "<base64 of bytes 0..49151>" }
{ "type": "chunk", "id": "r-6f1c2a9e", "seq": 1, "data_b64": "<base64 of bytes 49152..98303>" }
{ "type": "chunk", "id": "r-6f1c2a9e", "seq": 2, "data_b64": "<base64 of the rest>" }
```

Rules:

- The `response` comes first, then chunks with `seq` 0, 1, …, `chunks - 1`, in order, with no
  other frames for the same `id` in between. Frames for other ids (e.g. the `emergency_stop`
  response) may be interleaved.
- `data_b64` is standard base64 of **raw bytes**. Each chunk carries at most `chunk_bytes` raw
  bytes (from `welcome`, default **49152 bytes = 48 KiB**, i.e. 64 KiB of base64 text per frame).
  Every chunk except the last must be exactly `chunk_bytes` long.
- The hub concatenates the raw bytes and puts them into the marked item: for `image` as base64
  `data`; for `text` decoded as UTF-8 into `text`; for `json` decoded as UTF-8 and parsed into
  `data`.
- Maximum reassembled size: **16 MiB**. Larger → the hub fails the request with `too_large`.
- The `timeout_ms` of the request covers the whole transfer.

Why 48 KiB: Cloudflare accepts incoming WebSocket messages of up to 32 MiB, so the hub is not the
limit. The chunk size is chosen for small devices: a 64 KiB text frame plus JSON overhead fits
comfortably into the RAM of an ESP32, and the overhead per frame stays below 0.2 %.

### 3.7 `cancel` (hub → device)

```json
{ "type": "cancel", "id": "r-6f1c2a9e", "reason": "timeout" }
```

Sent when the hub gives up on a request (timeout, or the caller went away). The device should stop
working on it if it can; it may still send a response, which the hub ignores. Devices that cannot
cancel may ignore this message.

### 3.8 `ping` / `pong` (both directions)

The device sends a ping every `ping_interval_s` seconds (default 20):

```json
{"type":"ping"}
```

Send it **byte for byte exactly like this** (no spaces, no extra fields). The hub answers it with
exactly `{"type":"pong"}` without waking up (Cloudflare WebSocket hibernation auto-response), which
keeps the hub cheap. Pings with extra fields are also answered with a `pong`, but cost more.

The hub may also send `{"type":"ping"}`; the device must answer with `{"type":"pong"}`.

Liveness:

- **Hub:** a device is shown offline when nothing (no message and no ping) has arrived for
  `offline_after_s` (60 s). The hub then closes the connection with `4408`.
- **Device:** if nothing (no `pong` and no other message) has arrived for 60 s, the device should
  assume the connection is dead, close it and reconnect.

### 3.9 `event` (device → hub, unsolicited)

```json
{ "type": "event", "name": "overcurrent", "data": { "channel": 1, "current_a": 5.2 } }
```

`name`: string, max 64 characters. `data`: any JSON value, max 8 KiB serialized. In protocol v1 the
hub stores the last 100 events per device and shows them in the dashboard; no other action is
taken. Later versions may turn events into logs or alarms.

---

## 4. The reserved action `scpi`

If the manifest has `supports_scpi: true`, the hub accepts requests with `action: "scpi"`:

```json
{ "type": "request", "id": "r-1", "action": "scpi", "args": { "command": "*IDN?" }, "timeout_ms": 5000 }
```

The device sends `command` to the instrument (adding the line terminator) and, if the command is a
query (see below), reads the answer. The response:

- line answer → `text` item with the answer, trailing `\n` removed;
- IEEE 488.2 definite-length block (`#<n><len><bytes>`) → if the bytes are a PNG or JPEG, an
  `image` item; otherwise a `json` item `{ "block_bytes": <len>, "base64": "..." }` (if the block
  is larger than 256 KiB, only `block_bytes` and the first 64 bytes as `head_base64`);
- non-query command → `text` item `"OK"` (devices may append the result of `:SYSTem:ERRor?`).

Devices do not have to list `scpi` in `actions`; the hub adds it to the description it shows.

### Query detection and read-only devices

A device can be marked **read-only** in the hub. The hub then refuses:

- every action with `mutating: true`, **except** `emergency_stop`;
- `scpi` commands that are not queries.

A command is a query when **every** part (split at `;`) is a query. A part is a query when its
header – the text before the first whitespace – ends with `?`. This covers common queries like
`*IDN?`, `*OPC?`, `*ESR?` and normal ones like `:MEASure:ITEM? VPP,CHANnel1` or `:WAV:DATA?`.
Empty commands and commands containing control characters (other than a trailing newline) are
refused.

---

## 5. Close codes

| Code | Sent by | Meaning | Device should |
|---|---|---|---|
| `1000` | either | normal close (e.g. agent shutdown) | – |
| `4400` | hub | protocol violation (binary frame, bad hello, version) | fix and reconnect with backoff |
| `4401` | hub | unauthorized | **not** retry quickly; use the maximum backoff (60 s) |
| `4403` | hub | key revoked | stop, or retry with maximum backoff |
| `4408` | hub | no hello in time / no traffic for `offline_after_s` | reconnect |
| `4409` | hub | replaced by a newer connection with the same key | **not** reconnect automatically for 60 s (avoids two agents fighting) |
| `4413` | hub | frame too large | reconnect; fix the sender |

---

## 6. Reconnecting

After a connection is lost, the device reconnects with exponential backoff and jitter:

```
delay = min(60, 1 * 2^attempt) seconds, then multiplied by a random factor in [0.5, 1.0]
```

`attempt` starts at 0 and resets to 0 once a `welcome` has been received **and** the connection
stayed up for at least 30 seconds. For close codes `4401`, `4403` and `4409` the device waits the
maximum delay (60 s) before trying again.

---

## 7. Sequence example

```
device                                  hub
  | --- WebSocket upgrade (Bearer key) --> |
  | --- hello {manifest} ----------------> |
  | <-- welcome -------------------------- |
  | --- {"type":"ping"} -----------------> |   every 20 s
  | <-- {"type":"pong"} ------------------ |
  | <-- request id=r-1 action=screenshot - |
  | --- response id=r-1 chunks=3 --------> |
  | --- chunk id=r-1 seq=0 --------------> |
  | <-- request id=r-2 emergency_stop ---- |   bypasses the queue
  | --- response id=r-2 ok ---------------> |
  | --- chunk id=r-1 seq=1 --------------> |
  | --- chunk id=r-1 seq=2 --------------> |
```

---

## 8. Checklist for a minimal implementation (e.g. ESP32)

1. Open `wss://<hub>/device/connect`; set the `Authorization` header if the library can, otherwise
   open `wss://<hub>/device/connect?device_id=<id>` and put `key` into `hello`.
2. Send `hello` with a static manifest string.
3. Wait for `welcome`.
4. Every 20 s send `{"type":"ping"}`.
5. On `request`: run the action, send `response` with the same `id`. Keep responses under
   48 KiB so chunking is never needed.
6. Implement `emergency_stop`. Put the hardware into its safe state **also on connection loss**:
   the hub cannot do that for you.
7. Answer unknown message types with `error` / `unknown_type`; ignore unknown fields.
8. Reconnect with backoff as in section 6.
