# Task: benchlink – a remote MCP hub for my lab instruments

Build **benchlink**: a Cloudflare Worker that acts as a remote MCP server for claude.ai and as a relay
to my lab instruments. Devices (or small agents next to them) open an **outbound WebSocket** to the
Worker and authenticate with a per-device key. No inbound ports, no Cloudflare Tunnel, location
independent: a device only needs internet.

```
claude.ai ──OAuth (GitHub)──> Worker "benchlink" (MCP /mcp + dashboard /)
                                 └─ one Durable Object per device (mho934, later dps5020, can-lab …)
                                        ▲  WebSocket /device/connect  + device key
              ┌─────────────────────────┼──────────────────────────┐
     benchlink-agent (Python)     later: ESP32 firmware      later: agent on the scope itself
     on my PC / LXC, talks SCPI   (power supply, speaks      (Termux on the MHO934)
     to LAN instruments           a small SCPI subset)
```

Phase 1 (this task): Worker + protocol v1 + Python agent with a generic SCPI driver and a Rigol MHO
driver, tested end-to-end with my oscilloscope. Design for more devices, but do not build phase 2.

Names, identifiers and code comments in English. Ask me before anything that needs my accounts
(GitHub OAuth app, Cloudflare login, `wrangler deploy`).

---

## 1. What we already know about the first device (Rigol MHO900 series)

Facts measured on an MHO934 (firmware 00.01.00). Installation-specific details (IP address, my
network, other services on my devices) are **not** in this public repo: they are in the git-ignored
`LOCAL_NOTES.md` in my working copy. Read it if present; never commit it or copy its content into
tracked files.

- **SCPI: raw TCP socket on port 5555**, commands terminated with `\n`.
  - Plain queries answer one line ending in `\n`.
  - `:DISPlay:DATA? PNG` answers an IEEE 488.2 definite-length block (`#9<len><bytes>`), PNG,
    ~80–110 KB, ~360 ms. Opening a fresh TCP connection per command worked fine.
  - Default-ish waveform export settings seen on the device: `:WAV:SOUR CHAN1`, `:WAV:MODE NORM`,
    `:WAV:FORM ASC`, `:WAV:POIN 1000`. In ASC mode `:WAV:DATA?` returns plain text without a `#`
    header (first byte `+`). Use `BYTE`/`WORD` for real transfers.
  - `:WAV:PRE?` example: `2,0,1000,1,2.000000E-11,6.800000E-8,0.000000,6.6667E-05,-7500,32768`
    (format, type, points, count, xincrement, xorigin, xreference, yincrement, yorigin, yreference).
    **Verify the voltage conversion formula against the MHO900 Programming Guide** and against a
    known DC level before trusting it. The scope is 12-bit, so WORD is probably the right format.
  - Other useful queries: `:SYST:OPT:LIST?`, `:BUS1:DATA?` (decoder table, also a definite-length
    block), `:SYSTem:ERRor?`.
- The scope runs Android (7.1.2, arm64) and exposes other network services besides SCPI (web
  control, ADB, and more). **benchlink relays SCPI only** and must never expose or tunnel anything
  else.
- MHO900 Programming Guide (PDF) is available online, e.g.
  https://www.lambdaphoto.co.uk/pdfs/Rigol/LAMBDA_MHO900_PG.pdf – check exact command syntax there.

Prior art of mine: `can-lab` (MCP server on a Raspberry Pi behind a Cloudflare Tunnel, secret URL
path, job queue, emergency stop, small status page). benchlink should be able to replace that
transport later, so keep the device model generic.

---

## 2. Worker (`/worker`, TypeScript, wrangler)

Start from Cloudflare's current remote-MCP + GitHub OAuth template (Agents SDK `McpAgent` +
`@cloudflare/workers-oauth-provider`). Check the current versions and docs first; these APIs move.

### Auth for MCP clients
- OAuth 2.1 via `workers-oauth-provider`, upstream login with **GitHub**; only GitHub logins in the
  secret `ALLOWED_GITHUB_LOGINS` (comma-separated) get a token.
- Must work as a **claude.ai custom connector** with only the URL entered (dynamic client
  registration, redirect `https://claude.ai/api/mcp/auth_callback`), and from Claude Code and
  MCP Inspector. Streamable HTTP at `/mcp` (SSE fallback only if the template provides it for free).

### Device side
- WebSocket endpoint `/device/connect`. The device sends its key (`Authorization: Bearer <key>`
  header, or in the first `hello` message for clients that cannot set headers, e.g. some ESP32
  libraries). Keys are random (≥ 32 bytes, base64url), stored only as SHA-256 hashes (D1 or KV),
  bound to one `device_id`, revocable. Revoking closes an open connection immediately.
- **One Durable Object per device** (`DeviceHub`): holds the WebSocket (hibernation API), stores the
  manifest, online state and last_seen, forwards requests and matches responses by id.
  **One request at a time per device** (FIFO queue with timeout). A second connection with the same
  key replaces the first one.

### MCP tools (fixed set; device capabilities come from the manifest, not from new tools)
- `list_devices()` → id, kind, model, online, last_seen, read_only.
- `describe_device(device_id)` → manifest: description and actions with JSON-schema parameters.
- `call(device_id, action, args)` → runs a manifest action. Returns MCP content: text, JSON (as
  text), images as MCP image content (PNG base64).
- `scpi(device_id, command, timeout_ms?)` → raw SCPI pass-through for devices with
  `supports_scpi`. Any command is allowed unless the device is read-only (then only queries, i.e.
  commands whose header ends in `?`, plus `*IDN?`-style common queries).
- `emergency_stop(device_id | "all")` → sends the device's `emergency_stop` action, bypassing the
  queue.
- `get_audit_log(device_id?, limit?)` → recent entries.

### Audit log and dashboard
- D1 table: timestamp, caller (GitHub login), device, tool/action, args (truncated), ok/error,
  duration. Written for every device request.
- Small dashboard at `/` behind the same GitHub login (session cookie): device list with online
  state and last_seen, recent audit log, **per-device and global emergency stop**, add a device
  (generates a key and shows it **once**), revoke a key, toggle read-only.

### Limits
- Respect Workers/DO WebSocket message size limits: large payloads are chunked (see protocol).
- Request timeout default 30 s (configurable per call).
- Tool results must stay reasonably small for the model: no raw arrays of thousands of samples in
  text; drivers summarize or decimate.

---

## 3. Protocol v1 (`/docs/PROTOCOL.md`)

Write it as its own document: it is the contract for future devices, including an ESP32. JSON text
frames only (no binary frames required), small messages, easy to implement in C.

- `hello` (device → hub): `{type, protocol: 1, device_id, agent_version, key?, manifest}`.
  Manifest: `{vendor, model, kind, description, supports_scpi, actions: [{name, description,
  input_schema, mutating}]}`.
- `welcome` / `error` (hub → device).
- `request` (hub → device): `{type, id, action, args, timeout_ms}`. The reserved action `scpi` with
  `{command}` exists when `supports_scpi` is true. Every device must implement `emergency_stop`.
- `response` (device → hub): `{type, id, ok, content: [{type: "text"|"json"|"image", ...}], error?}`.
- `chunk` for big payloads: the response announces `chunks: n`, then `{type: "chunk", id, seq,
  data_b64}`; the hub reassembles. Pick a chunk size that is safe for DO WebSockets and document it.
- `ping`/`pong` every 20 s; the hub marks a device offline after ~60 s without traffic.
- `event` (device → hub, unsolicited): `{type, name, data}`. Just stored for now (later: logs,
  alarms).
- Reconnect: exponential backoff 1 s → 60 s with jitter.
- Versioning rule: unknown fields are ignored, unknown message types answered with `error`.

---

## 4. Agent (`/agent`, Python ≥ 3.10)

`benchlink-agent`: one process, several devices, one WebSocket per device.

- **Minimal dependencies**: `websockets` (+ `tomli` on 3.10). **No pydantic or other compiled
  extensions**, because it must later run in Termux on Android 7.1.2 / arm64 on the scope.
- Config in TOML (`agent.toml`, git-ignored; ship `agent.example.toml`): hub URL, and per device
  `id`, `key`, `driver`, `host`, `port`, driver options.
- Logging to a file and stdout; a clean shutdown sends no stray commands to instruments.
- Start scripts: `start_agent.cmd` (Windows), a systemd unit example (LXC), a note for Termux.

### Driver `scpi_raw` (generic)
- TCP socket SCPI with `\n` termination. Reader handles line answers **and** definite-length blocks
  (`#<n><len><data>`, also `#0` indefinite if trivial). Per-command timeout; lock so commands to
  one instrument never interleave.
- Actions: `scpi(command)` (reserved), `identify()`, `emergency_stop()` (configurable list of
  commands in the config, may be empty).

### Driver `rigol_mho` (extends `scpi_raw`)
- `screenshot()` → `:DISPlay:DATA? PNG` → image content.
- `get_settings()` → one compact JSON with timebase, sample rate, memory depth, trigger
  status/mode/source/level, and per channel display/scale/offset/coupling/probe.
- `get_waveform(channel, mode = "NORM"|"RAW", points?, output = "summary"|"decimated"|"csv")`:
  sets `:WAV:SOUR/MODE/FORM` (this only changes export settings, not the acquisition) and reads the
  preamble and data. RAW needs the scope stopped and reading in windows (`:WAV:STAR`/`:WAV:STOP`;
  check the max points per read in the guide). Converts to volts and seconds. Returns `summary`
  (min, max, mean, RMS, Vpp, estimated frequency, number of points, xincrement) by default,
  `decimated` (≤ 500 min/max-preserving points) or `csv` (size-capped, rest truncated with a note).
- `measure(item, source)` → the scope's built-in measurement (`:MEASure:ITEM?`; check syntax).
- `run()`, `stop()`, `single()`.
- `emergency_stop()` → both generator outputs off (check the exact `:SOURce<n>:OUTPut` syntax).
- Mark `mutating` correctly in the manifest.

---

## 5. Repo layout and hygiene

```
/worker        Cloudflare Worker (wrangler.jsonc, src/, migrations/ for D1)
/agent         Python agent (benchlink_agent/, drivers/, agent.example.toml, tests/)
/docs          PROTOCOL.md, SETUP.md
README.md
```

- No secrets in git: wrangler secrets for the Worker; `agent.toml` git-ignored.
- `SETUP.md` written for me, step by step: create the GitHub OAuth app (callback URL), create the
  Cloudflare resources (D1, KV if used, DO migration), set secrets, deploy, optional custom domain on
  my Cloudflare zone (e.g. `bench.<my-domain>`), add a device in the dashboard, configure and start
  the agent, add the connector in claude.ai (Settings → Connectors → custom connector, URL `…/mcp`,
  no client ID needed).

---

## 6. Tests and acceptance

Unit tests: SCPI block parser (incl. split TCP reads), preamble parsing and voltage conversion,
protocol (de)serialization, chunk reassembly, read-only command check.

Local first (`wrangler dev` + agent on my PC against the real scope), then deployed. Acceptance:

1. `list_devices` shows `mho934` online; `describe_device` shows the Rigol actions.
2. `scpi("*IDN?")` returns the identity string.
3. `call(mho934, screenshot)` returns a viewable PNG in claude.ai.
4. `get_settings` and `get_waveform(CHAN1, summary)` return plausible values; check the volts with a
   known signal (e.g. the probe compensation output or a DC level).
5. Kill the agent → device offline within ~60 s; restart → reconnects by itself.
6. A wrong key is rejected; revoking a key in the dashboard drops the connection.
7. Read-only on → `scpi(":RUN")` is refused, `scpi("*IDN?")` still works.
8. Two parallel calls are executed one after the other, not interleaved.
9. `emergency_stop("all")` reaches the device even while a long request is queued.
10. Every request appears in the audit log and on the dashboard.
11. Works from claude.ai web **and** from Claude Code against the deployed URL.

Read-only commands against the scope are always fine (address: see `LOCAL_NOTES.md`). Anything that changes settings beyond the
waveform export settings: tell me before the first time.

---

## 7. Phase 2 (design for it, do not build)

- Agent running **on the scope** in Termux + Termux:Boot (no root needed, connects to
  `127.0.0.1:5555`).
- **ESP32 controller for my DPS5020 power supply**: connects directly with protocol v1 and speaks a
  small SCPI subset (`*IDN?`, `VOLT`, `CURR`, `OUTP`, `MEAS:VOLT?`, `MEAS:CURR?`). Hard limits and a
  safe state on connection loss live in the firmware, not in the Worker.
- Moving `can-lab` onto benchlink.
- Optional: R2 for large captures with short-lived download links.
