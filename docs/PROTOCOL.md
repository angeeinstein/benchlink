# benchlink protocol v1

This document is the contract between the benchlink hub (the Cloudflare Worker) and a device. A
"device" is anything that connects to the hub: the Python `benchlink-agent` speaking for one
instrument, an agent running on the instrument itself, or firmware on a microcontroller.

The protocol is deliberately small: JSON text frames over one WebSocket, short messages, and
nothing a small C implementation on an ESP32 cannot do. Binary frames are used only by the optional
remote screen (section 3.11).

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
| Connections per device | one; a new authenticated connection for the same device replaces the old one (the hub records the event `connection_replaced` with both agent versions: level `warning` if they differ, else `info`). Requests that were on their way go over as below |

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

### 2.1 Pairing: getting a key without a file

A device that a person sets up with a screen or a PC (the benchlink app, the PC agent) gets its
id and key by **pairing** (docs/DEVICE_MODEL.md section 1). The dashboard makes a pairing link,

```
https://<hub-host>/device/connect/pair#<secret>
```

with a secret of 22 base64url characters (16 random bytes). It works **once**, for **10 minutes**;
the hub stores only its SHA-256 hash. `GET` on the link (without the secret, which browsers never
send) is a page that hands it to the benchlink app as `benchlink://pair?hub=<wss://hub-host>&t=<secret>`.

The device sends the secret, the name it suggests and an optional label:

```
POST https://<hub-host>/device/connect/pair
Content-Type: application/json

{ "token": "<secret>", "name": "Galaxy S24 Ultra", "label": "phone on the left bench" }
```

For a device where a link cannot be pasted, the dashboard shows a **code of 8 digits** with it, to type
together with benchlink's address. It goes in `token` instead of the secret (spaces and dashes in it do
not matter) and ends with the link. Because a short code can be guessed, all open codes stop working
after 10 tries, right or wrong ones; the link still works then. Hubs before the end of December 2026 have no
codes and answer one with `400`.

- `200` `{ "ok": true, "device_id": "galaxy-s24-ultra", "label": "…", "key": "<device key>", "hub_url": "wss://<hub-host>" }`:
  the hub has created the device and its key. The id comes from `name` (lower case; other
  characters become `-`; `-2`, `-3`, … when it is taken). The key is in this answer only: the
  device stores it and connects as in section 2.
- `410` `{ "ok": false, "error": "…" }`: unknown, used or expired link. Nothing was created.
- `400` for a malformed request, `413` above 4 KB.

The path is below `/device/connect`, so it is reachable where devices are let through Cloudflare
Access (docs/SETUP.md).

### 2.2 Instruments behind a gateway

An instrument plugged into a phone (USB serial, USBTMC) or reached by a PC is its own device in
benchlink, with the phone or PC as its **gateway** (docs/DEVICE_MODEL.md section 2). The gateway
adds it with **its own** device key; no step in the dashboard:

```
POST https://<hub-host>/device/connect/instrument
Authorization: Bearer <the gateway's device key>
Content-Type: application/json

{ "name": "RD6024", "label": "Riden RD6024, Modbus RTU, 115200 baud" }
```

- `200` `{ "ok": true, "device_id": "rd6024", "label": "…", "key": "<the instrument's key>", "gateway_id": "galaxy-s24-ultra" }`:
  the id comes from `name` as in section 2.1. The instrument connects with its own key as any
  device (section 2); the gateway runs that connection for it.
- `401` without a valid device key; `403` when the key is an instrument's (no instruments of
  instruments); `409` when the gateway has 16 instruments already; `400` without a name.

`DELETE /device/connect/instrument/<device_id>` with the same header removes one of the gateway's
own instruments: the device, its keys and its history. `404` when there is no such device (gone
already), `403` when it is not this gateway's instrument (for example one added with a key from the
dashboard: it is deleted there). Deleting the gateway in the dashboard deletes its instruments too.
The dashboard and `list_devices` show an instrument's `gateway_id`.

`POST /device/connect/instrument/adopt` with the same header and `{ "key": "<the instrument's key>" }`
moves an instrument to this gateway. The benchlink app does this after pairing again with the same
benchlink, for the instruments it runs, so that deleting the old phone does not delete them. `400`
for a key that is not a device's (or the gateway's own), `409` for a device that has instruments of
its own or when the gateway has 16 already.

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

`features` (optional): array of strings, the optional hub messages the device understands, e.g.
`["telemetry_live"]` (section 3.12). A hub sends such messages only to a device that listed them;
hubs that do not know the field ignore it.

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
| `actions[].mutating` | bool | true if the action changes the instrument state; refused when the device is read-only. An action that is not mutating may be sent twice, see below |

The whole manifest must be at most **64 KiB** when serialized. The hub stores the latest manifest it
received; a reconnect with a different manifest replaces it.

**Requests during a reconnect.** A device that changes its network connects again while the hub still
thinks the old connection is alive. A request sent into the old connection gets no answer there. When
the new connection has its `welcome`, the hub sends such a request once more, with a new `id` and the
time that is left, if its action is not `mutating` and the caller may still run it (the new manifest and the owner's
settings as they are then).
Any other request (a `mutating` action, `scpi`) fails with an error that says it may or may not have run.

Every device **must** implement the action `emergency_stop` and list it in `actions` with
`mutating: true`. It must be safe to call at any time and must bring the device into its safe
state (for an oscilloscope: generator outputs off; for a power supply: output off). If there is
nothing to do, it returns `ok: true` with a text saying so.

#### Optional manifest fields

All optional; a hub that does not know them ignores them, and a manifest without them works as
before.

| Field | Type | Notes |
|---|---|---|
| `traits` | array of strings | shared conventions the device follows, e.g. `"power_output/1"`, `"telemetry/1"`, `"limits/1"` (`docs/ROADMAP.md`). Format `name/version`. |
| `telemetry` | array | channels the device streams (section 3.10): `{"name": "out1.v", "unit": "V", "label": "Voltage"}`; `name` matches `[A-Za-z0-9_.:-]{1,64}`, at most 32 |
| `actions[].access` | string | who may run the action, enforced by the hub (table below). Default `"normal"`. |
| `actions[].access_min` | string | the loosest level the device's owner may choose in the dashboard (e.g. a camera: `access` `"explicit"`, `access_min` `"normal"` for its free mode). Only a known level looser than `access` counts. Without it the owner can only make the action stricter. |
| `actions[].confirm` | bool | the dashboard asks before running it |
| `actions[].check_action` | string | another action of the device that only reads and takes the same arguments, e.g. `"check_charge"` on `start_charge`: the dashboard runs it first and shows its text in the question (it then asks also without `confirm`). When the check answers with an error, or its JSON has `"ok": false`, the dashboard shows that and does not offer to start. Arguments the check does not know are left out. Optional; ignored when there is no such action or it is `mutating`. An AI agent gets the hint in `describe_device`; the device checks again itself when the action runs |
| `actions[].advanced` | bool | for testing or service, not for everyday use: `describe_device` first gives an AI agent only its name (the rest when asked for with `actions`), the dashboard keeps it in a folded section at the end and offers no bench control for it. It can be called like any other, with the same access rules. Optional; ignored on `emergency_stop`. Hubs before the end of December 2026 list it like any other |
| `actions[].category` | string | what the action uses, e.g. `"camera"`, `"microphone"`, `"sensors"`, `"location"` (`[a-z][a-z0-9_]{0,31}`): the owner can set access for a whole category at once. Optional; ignored on `emergency_stop` and when not such a name. |
| `actions[].uses` | object | arguments that make the action use another category as well, e.g. `{"audio": "microphone"}`: when such an argument is true or a text (or left out with such a default), an AI agent also needs the owner's choice for that category, as strict as its strictest action that the owner may set free. Optional; names as for `category`, at most 16 |
| `actions[].history` | bool | keep the results in the measurement history although the action is `mutating` (e.g. a measurement that also switches a channel on); optional |
| `actions[].concurrent` | bool | the device runs it beside another action, e.g. one that waits minutes for a charge to end: the hub sends it at once, outside the queue (section 3.4). Optional; ignored on `emergency_stop`. Hubs before the end of December 2026 queue it like any other |
| `actions[].ui` | object | dashboard hints: `group` (section name), `widget` (`readout`: show the result inside the action), `unit`, `label`, `order` |
| `input_schema.properties.<arg>.ui` | object | per-argument hints: `widget` (`slider` for numbers with `minimum` and `maximum`, `toggle` for booleans, `number`: typed only), `unit`, `step`, `channel` (the telemetry channel with the argument's current value; `{relay}` in it stands for the action's argument `relay`, e.g. `"relay{relay}.on"`; `null` in it: not known, so the control shows no value). A bench builds a switch, slider or knob from a boolean or a number with `minimum` and `maximum` (whole numbers, a `step` or the widget `slider`), one per choice where the action needs a second argument with an `enum`; not for actions marked `confirm`. `options_from`: choices that depend on what is stored in the device, `{"action": "list_batteries", "items": "batteries", "value": "id", "label": "name"}`: the form calls that action (it only reads and needs no arguments), takes the entries from the list `items` in its JSON answer, shows `label` and sends `value` (defaults `id` and the value itself; an entry may also be a plain text or number; at most 200). When the list cannot be read or is empty, the form shows a text field |
| `local_url` | string | the device's own page in its network, e.g. `"http://192.0.2.10/"`: the dashboard shows it as the link **Open its own page**, which works only in the same network. Only `http` and `https`, at most 200 characters, no user name or password; anything else is dropped. The hub never opens it, and AI agents do not get it. Optional |
| `remote_screen` | object | the device can show its screen in the dashboard and take taps (section 3.11): `{"codec": "h264", "width": 1024, "height": 600}`. Only when the device's owner switched it on. |
| `outputs` | boolean | `false` when the device switches nothing (sensors, a microphone, a webcam): the dashboard and the app then show no STOP button for it (docs/DEVICE_MODEL.md section 5). Leave it out otherwise; any other value counts as a device with outputs. `emergency_stop` is still required and still sent by STOP ALL. |

**Access levels** (`actions[].access`):

| `access` | From MCP clients (AI agents) | From the dashboard (a signed-in person) |
|---|---|---|
| `"normal"` (default; *Free*) | allowed | allowed |
| `"explicit"` (*Ask first*) | only with `confirm: true` in the `call` tool; the tool tells the model to set it only when the user explicitly asked for exactly this change | allowed (a person has everything the device offers) |
| `"dashboard"` | refused | allowed |
| `"none"` | refused | refused (listed for information, e.g. only on the device's front panel) |

- **Without a choice of the owner, an action has the loosest level the device allows** (its
  `access_min`, else its `access`): AI agents are free by default, also with the camera and the
  microphone (docs/DEVICE_MODEL.md section 4), while what the device keeps stricter stays (a power
  supply's limits ask first, calibration is off).
- `emergency_stop` is always `"normal"`, whatever the manifest says.
- An unknown value is treated as `"dashboard"`: a newer level may be stricter, so the model is
  refused while a person can still use the action.
- Read-only mode applies on top: a `mutating` action is refused on a read-only device whatever its
  access level.
- **The owner chooses per category** in the dashboard (device page → *Manage* → *AI agents*): *Free*
  (the default), *Ask first* (`explicit`) or *No* (`dashboard`), one choice for all actions of a
  `category`, each as far as the device allows (never looser than its `access_min`). The hub keeps
  the choice, applies it to every call and to actions the device adds later, shows it to AI agents
  (`describe_device`; `access_default` marks an owner's choice with the device's declared level) and
  logs every change in the audit log as `set_access`.
- **Actions without a category**, an instrument's own ones, have one choice together, and the
  instrument's raw SCPI follows it: *Ask first* is then for what changes the instrument (`mutating`
  actions, SCPI commands that are not queries) and for actions that declare `explicit` themselves (a
  camera's picture), reading stays free; *No* refuses all but `emergency_stop`.
- **Telemetry and events follow the choice** (`get_telemetry`, `get_events`, the newest values and
  alert in `list_devices`): an instrument set to *No* gives AI agents none of them; a phone's channels
  follow the sensors, `sound.*` the microphone, and are withheld for *Ask first* too.
- The audit log marks confirmed calls (tool `call+confirm`).
- **The device must still enforce its own safety.** Access levels decide who may *ask*; hard limits
  belong in the firmware, which refuses setpoints beyond them whoever asks. Raw SCPI (section 4)
  follows the owner's choice for the instrument, but not the level of a single action, so a device
  with protected settings should not offer it.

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
  "chunk_bytes": 49152,
  "features": ["telemetry", "event_levels", "remote_screen", "telemetry_live", "files", "manifest"],
  "telemetry_interval_s": 5
}
```

The device should use `ping_interval_s` and `chunk_bytes` from `welcome` instead of hard-coded
values when present.

`features` lists optional message types and fields the hub understands. A device uses the remote
screen (section 3.11) only if `features` contains `"remote_screen"`, and sends a changed manifest
(section 3.13) only if it contains `"manifest"`. A device sends
`telemetry` messages (section 3.10) only if `features` contains `"telemetry"`; older hubs send no
`features` and would answer them with `unknown_type`. `telemetry_interval_s` is the shortest
interval between telemetry messages the hub wants (default 5 s), except while a page watches the
live values (section 3.12).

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
  "timeout_ms": 30000,
  "by": { "source": "mcp", "user": "octocat", "client": "Claude" }
}
```

- `id`: opaque string, max 64 characters, unique per connection. The response must echo it.
- `args`: an object, validated by the hub against the action's `input_schema` (basic checks:
  type, required, enum). The device should still validate.
- `timeout_ms`: how long the hub waits for the complete response. After that the hub answers the
  caller with a timeout, sends `cancel` (section 3.7) and ignores late responses for this id.
- `by` (optional): who sent the request, for the device's own activity list (the app's Activity
  tab). `source` is `mcp` (an AI agent) or `dashboard` (a person in the dashboard); `user` is the
  person's login; `client` the AI agent's name as its OAuth client registered (`mcp` only, when
  known). Each at most 100 characters. A device must not decide anything on it: the hub has
  already checked the access.

The hub sends **one request at a time** per device (FIFO queue), with two exceptions:

- An action marked `concurrent` in the manifest is sent at once, beside the request from the queue,
  at most two of them at a time (a third one waits for one of the two). A device therefore has at
  most three requests open besides `emergency_stop`, and only if its manifest asks for that. Use it for
  an action that waits long, so that reading the status, changing a setpoint or a normal stop still work
  meanwhile.
- `emergency_stop` is sent immediately, whatever else is outstanding.

A device must therefore be able to receive an `emergency_stop` request while it is still working on another
request, and should execute it without waiting for that request to finish (for SCPI instruments:
over a separate connection to the instrument). It answers `ok: true` only when the safe state is
reached, within 10 s and better 2 s; when that is not known (the supply behind it does not answer), it
answers `ok: false` with an `error` that says so. The dashboard, the app and AI agents show that as a
stop that failed.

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
| `audio` | `mime_type`, `data` | a recording, standard base64; `audio/wav` (also `audio/mpeg`, `audio/ogg`, `audio/webm`, `audio/mp4`, `audio/aac`, `audio/flac`; the hub drops other types). MCP clients get it as audio content. Hubs before December 2026 drop it, so return a summary as `json` next to it |
| `file` | `name`, `mime_type`, `data` | a whole file, standard base64, e.g. a recording as CSV. The dashboard shows its name and size and offers **Download**; an AI agent gets name, type, size and, of a text (`text/…`, JSON, XML), the first lines (at most 30, 4,000 characters), and is told that this is only a part. `name`: at most 100 characters, not a path; the hub replaces what does not fit. Only if `welcome.features` has `"files"`: older hubs drop it, so send a text as `text` there |
| `data` | `mime_type`, `data` | a piece of a file, standard base64, for a download in the dashboard (docs/SESSIONS.md). The hub passes it on as `application/octet-stream`, never gives it to AI agents, never keeps it in the history, and logs only the piece with `offset` 0 or none in the audit log. At most one per response. Hubs before the end of December 2026 drop it |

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
- The hub concatenates the raw bytes and puts them into the marked item: for `image`, `audio`, `file` and
  `data` as base64 `data`; for `text` decoded as UTF-8 into `text`; for `json` decoded as UTF-8 and parsed into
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

```json
{ "type": "event", "name": "protection_tripped", "level": "alarm", "data": { "protection": "SCP", "message": "short circuit on out1" } }
```

`name`: string, max 64 characters. `data`: any JSON value, max 8 KiB serialized; a `message`
string in `data` is shown in the dashboard. `level` (optional): `"info"` (default), `"warning"` or
`"alarm"`; hubs that do not know levels ignore it. `clears` (optional): names of earlier events this
one resolves, e.g. `{"name": "protection_reset", "clears": ["protection_tripped"]}`. The hub stores
the last 100 events per device and returns them with the MCP tool `get_events`.

The dashboard shows a device's current alert on its card and page, not just its newest event: the
newest alarm that no later event has cleared, else the newest such warning of the last hour. A person
can dismiss it there (everything up to then); the events stay in Activity either way. So a device
that resolves a condition (a protection reset, a fault gone) should send an event with `clears`.

Typical uses: a setpoint refused by a hard limit (`warning`), a protection trip (`alarm`), a
sequence finished (`info`).

### 3.10 `telemetry` (device → hub, only if `welcome.features` has `"telemetry"`)

Continuous measurements, e.g. voltage and current of a power supply. One sample:

```json
{ "type": "telemetry", "t": 1765862400.125, "values": { "out1.v": 12.003, "out1.i": 0.412, "out1.on": true } }
```

or several samples in one message (preferred when sampling faster than `telemetry_interval_s`):

```json
{ "type": "telemetry", "samples": [
  { "t": 1765862400.0, "values": { "out1.v": 12.003, "out1.i": 0.412 } },
  { "t": 1765862401.0, "values": { "out1.v": 12.001, "out1.i": 0.415 } }
] }
```

- `t`: Unix time in seconds. Optional for a single sample (the hub uses its receive time),
  required in `samples`. If the newest sample is more than 5 minutes off the hub's clock (a device
  without NTP), the hub shifts all samples so the newest gets the receive time.
- `values`: channel name → number, boolean (stored as 1/0) or `null`. At most 32 channels and 600
  samples per message. Undeclared channels are stored too, without a unit.
- Send at most one message per `telemetry_interval_s`, collecting the samples in between. Fast
  data (kHz and above) is not telemetry: read it as a buffer with an action, like a scope waveform.

The hub buffers samples and writes one row per device per interval (written rows are what costs
on Cloudflare), keeps full resolution for 24 hours (`TELEMETRY_RETENTION_H`), and returns compact
series with the MCP tool `get_telemetry` (samples, or min/max/mean per bucket above `max_points`).
Up to one interval of samples can be lost if the hub restarts.

### 3.11 Remote screen (optional, only if `welcome.features` has `"remote_screen"`)

A device whose manifest has `remote_screen` can show its own screen in the dashboard and take
taps on it, e.g. an oscilloscope whose web control serves the screen as an H.264 stream. It is
meant for a person at the dashboard: **MCP clients have no way to it.** The device's owner switches
it on in the device's own configuration (the Python agent: `remote_screen = true`); the hub offers
it to one dashboard viewer at a time, records every session in the audit log (action
`remote_screen`, `open` and `close` with its length and data volume) and ends a session after
30 minutes (the viewer can open a new one). On a read-only device the screen can be watched, but
the hub passes no taps: it checks every input event (press, move and release), in order, and a
change of the read-only flag applies to an open session at once.

```json
{ "type": "screen_open",  "sid": 4711 }                                          // hub → device
{ "type": "screen_info",  "sid": 4711, "width": 1024, "height": 600 }           // device → hub, optional
{ "type": "screen_input", "sid": 4711, "event": "down", "x": 512, "y": 300 }    // hub → device
{ "type": "screen_close", "sid": 4711 }                                          // hub → device
{ "type": "screen_closed", "sid": 4711, "reason": "the instrument closed its stream" }  // device → hub
```

- `sid` (1–65535) names one viewing session. After `screen_open` the device sends the screen as
  **binary frames**: byte 0 is `0x01`, bytes 1–2 the `sid` (big-endian), then H.264 in Annex B
  format (start codes, whole NAL units; SPS and PPS before each key picture). A frame may hold
  several pictures; the device should bundle them so it sends at most about 10 frames per second,
  and each frame is at most `max_frame_bytes`.
- `screen_input` events are `down`, `move` and `up`, with `x`/`y` in screen pixels (0 to
  `width`/`height`); the hub has checked them. They arrive in order and must be applied in order.
- `screen_close` ends the stream; frames for a `sid` that is not open are dropped by the hub,
  which then sends `screen_close` for it once. `screen_closed` tells the hub (and the viewer) that
  the device could not start or had to end the stream.
- A device that offers no remote screen and receives `screen_open` answers `screen_closed`.
- A binary frame from a device whose manifest has no `remote_screen`, or one that does not start
  with `0x01`, is a protocol violation: the connection is closed with `4400`.
- The device relays only the screen and the taps of its own web control (the Python agent: only
  `ws://<host>/ws/display` and `/ws/control`), never anything else of its web interface.

---

### 3.12 Live values (optional, `telemetry_live`)

While a dashboard page shows a device's values (its device page, or a panel with its values on a
bench), the hub can ask the device to sample faster and to send each sample at once, so the page
shows them live. Only to devices whose `hello` listed `"telemetry_live"` in `features`; a hub that
offers it lists `"telemetry_live"` in `welcome.features`.

```json
{ "type": "telemetry_live", "on": true, "period_s": 0.25, "for_s": 60 }
{ "type": "telemetry_live", "on": false }
```

- `on: true`: sample every `period_s` (or the device's own period, if shorter) and send each sample
  in its own `telemetry` message, without waiting for `telemetry_interval_s`. The hub repeats it
  about every 15 s while a page watches; the device goes back to its normal rate `for_s` seconds after
  the last one, so a lost `on: false` costs at most that.
- `on: false`: the last page closed, back to the normal rate (samples per `telemetry_interval_s`).
- A new connection starts at the normal rate; the hub sends `on: true` after `welcome` if a page
  is still watching.

The hub stores telemetry as before, one row per `telemetry_interval_s` (with the faster samples in it
while a page watches), and forwards the newest sample of each message to the pages that show values.

Pages (the dashboard's side, not a device's) connect to `/dashboard/api/device/<id>/live` (a signed-in
session, the dashboard's own origin and the CSRF token as the query parameter `csrf`, as for the remote
screen) and receive

- `{"type": "state", "online", "last_seen", "read_only", "outputs", "last_image_id", "last_alert",
  "telemetry_latest", "manifest_rev"}` when they open and whenever one of these changes, so an open
  bench or device page does not poll. `manifest_rev` changes with the device's actions or their access;
- `{"type": "telemetry", "t": "<ISO time>", "values": {...}}` for each sample, unless they opened with
  `values=0`. A page that starts or stops showing values says `{"type": "watch", "values": true}` or
  `false`; the device samples faster only while some page shows its values.

A page in a hidden browser tab closes its socket. At most 20 pages watch one device; the oldest is
closed with code 4000 for a newer one. A page without a socket polls every 2 s and tries again. The hub
uses no timers for this, and messages to pages are not billed, so it suits Cloudflare's free plan.

### 3.13 `manifest` (device → hub, only if `welcome.features` has `"manifest"`)

```json
{ "type": "manifest", "manifest": { ... } }
```

The device's whole manifest again, as in `hello` (section 3.1), when something in it has changed: the range of
a setpoint after a new limit, an action that appears or goes away, `local_url`. The device stays online,
and open pages show the change at once. The owner's access choices are kept, also for an action that goes
away and comes back; a category they set covers new actions too.

- A manifest the hub cannot take is answered with `error` (`bad_message`, `too_large`); the old one stays.
- At most about one per second. An unchanged manifest is ignored.
- Without `"manifest"` in `features` the hub reads it only in `hello`: such a device reconnects, as before,
  after it has answered the requests it is working on.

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
| `4400` | hub | protocol violation (binary frame without a remote screen, bad hello, version) | fix and reconnect with backoff |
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
   the hub cannot do that for you. Exception: a device that supervises what it does by itself (a
   charger or a program that ends safely without the hub) may go on. It must then say so in its
   manifest's `description`: what goes on, and what ends it.
7. Answer unknown message types with `error` / `unknown_type`; ignore unknown fields.
8. Reconnect with backoff as in section 6.
9. Optional: mark protected actions with `access` (section 3.1), report limit hits and trips as
   events with a `level` (3.9), stream measurements with `telemetry` if `welcome` offers it (3.10).
