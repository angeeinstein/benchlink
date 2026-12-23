# benchlink

Remote MCP hub for lab instruments: a Cloudflare Worker that claude.ai connects to (OAuth, with the
login done by GitHub or by your Cloudflare Access),
and small agents or devices that connect to it over an **outbound WebSocket** with per-device keys.
No inbound ports, no tunnel: a device only needs internet.

The web dashboard is just as much a goal as the MCP server: every device can be controlled, read
and watched from the browser by a person, in the same way for every device, with or without an AI
client.

```
claude.ai / Claude Code ──OAuth (GitHub)──> Worker "benchlink"   /mcp  +  dashboard /
                                              └─ one Durable Object per device
                                                     ▲ WebSocket /device/connect + device key
                                     benchlink-agent (Python) ──SCPI TCP:5555──> Rigol MHO934
```

Devices so far: the Rigol MHO934 oscilloscope (through a PC, or the benchlink app on the scope
itself) and phones as bench cameras. A Riden RD6024 power supply with its own ESP32 firmware is
built in a separate repository and connects through the protocol; can-lab may follow.

## Repository

| Path | What |
|---|---|
| [`agent/` single file](agent/README.md#single-file-with-a-window) | `benchlink-agent.pyzw`: the agent with a window, one download ([latest](https://github.com/angeeinstein/benchlink/releases/download/agent-latest/benchlink-agent.pyzw)) |
| [`worker/`](worker) | Cloudflare Worker (TypeScript): OAuth, MCP tools, `DeviceHub` Durable Object, dashboard, D1 migrations |
| [`agent/`](agent) | `benchlink-agent` (Python ≥ 3.10, pure Python): drivers `scpi_raw` and `rigol_mho`, simulator, tests |
| [`docs/PROTOCOL.md`](docs/PROTOCOL.md) | device protocol v1: the contract for agents and firmware |
| [`docs/SETUP.md`](docs/SETUP.md) | step-by-step setup: GitHub OAuth app, Cloudflare, deploy, agent, claude.ai |
| [`docs/HARDWARE_CHECKS.md`](docs/HARDWARE_CHECKS.md) | checks for the first session with the real scope |
| [`docs/RIGOL_MHO900.md`](docs/RIGOL_MHO900.md) | SCPI notes for the MHO900 series, results verified on the MHO934 |
| [`docs/ROADMAP.md`](docs/ROADMAP.md) | design direction: traits, access levels, telemetry, sequences, ESP32 power supply, dashboard |
| [`docs/DEVICE_SDK.md`](docs/DEVICE_SDK.md) | building your own devices: the three ways to connect, ESP32 library (design), the device test tool (`benchlink-agent conform`) |
| [`docs/ANDROID_AGENT.md`](docs/ANDROID_AGENT.md) | the agent as an Android app for instruments that run Android, installed over ADB (design) |
| [`android/README.md`](android/README.md) | the Android app: install and configure over ADB, build, releases and signing |
| [`docs/ESP32_FIRST_TEST.md`](docs/ESP32_FIRST_TEST.md) | first test of the ESP32 library on a real board: test tool, hub, safety checks |
| [`firmware/`](firmware) | `Benchlink` library for your own ESP32 firmware (ESP-IDF and Arduino; PlatformIO, idf.py, Arduino IDE): connection, protocol, safety rules; examples; PC and QEMU tests |
| [`protocol/cases/`](protocol/cases) | shared test cases for the hub's manifest and telemetry rules (Worker tests and the device test tool) |
| [`e2e/`](e2e) | end-to-end test: Worker + agent + simulated scope + fake GitHub |

## Dashboard

At `/`, behind the same login as the MCP endpoint (GitHub or Cloudflare Access): a phone-first app
(`worker/app`, served under `/app`) that works the same on a phone, a tablet and a wide screen.
STOP ALL is always in the top bar; on phones the pages are in a bottom navigation.

- **Devices**: a card per device with its state, live values, last picture, newest warning and an
  emergency stop; **+ Add device** creates a device and its key (with the agent config download).
- **Device page**: **controls** built from the device's traits (e.g. a power supply's on/off switch
  and voltage/current setpoints as sliders or knobs, applied directly), the screen or camera picture
  (full-screen view, refresh every 1–10 s or live), live values and charts, the manifest's actions
  (waveforms are plotted), an SCPI console, the **measurement history** (last 100 results of
  reading actions, from the dashboard and from Claude), and **Manage**: keys, read-only, who may
  run what, delete.
- **Remote screen** (optional, per device): the instrument's own screen, live, operated by tapping
  it, e.g. a Rigol MHO900's web control relayed by its agent (screen stream and taps only;
  dashboard only, never Claude). See `docs/SETUP.md` section 10.
- **Benches**: pages you arrange yourself from elements of several devices, like a lab bench (e.g.
  a camera picture in the middle, a power supply's switch, a voltage knob and an instrument's
  buttons next to it), with frames around elements that belong together and one emergency stop
  for everything on the bench. Add elements by tapping or dragging them from the library.
- **Activity**: the audit log with filters (device, caller, errors only) and device events.

## MCP tools

| Tool | Purpose |
|---|---|
| `list_devices()` | id, kind, model, online, last_seen, read_only, newest telemetry values and alert |
| `describe_device(device_id, actions?)` | manifest: description, traits, telemetry channels and actions with JSON-schema parameters and access levels; above 20 actions first only names, descriptions and argument names, then with `actions` the full schemas of the ones needed |
| `call(device_id, action, args, confirm?)` | run a manifest action; returns text, JSON (as text) or images. `confirm: true` only for actions with access `explicit`, when the user asked for exactly that |
| `scpi(device_id, command, timeout_ms?, confirm?)` | raw SCPI; read-only devices allow queries only |
| `emergency_stop(device_id \| "all")` | safe state now, bypassing the request queue |
| `get_audit_log(device_id?, limit?)` | recent requests |
| `get_telemetry(device_id, channels?, minutes?, since?, until?, max_points?)` | streamed measurements (e.g. supply voltage and current), compact |
| `get_events(device_id, level?, limit?)` | events the device reported: limit hits (warning), protection trips (alarm), ... |

AI agents may use what a device offers, as far as the device and its owner allow: per camera,
microphone or instrument the owner chooses *Free*, *Ask first* or *No* in the dashboard, and a device
can keep single actions stricter (`explicit`: only with `confirm: true`, `dashboard`: only a person,
`none`). The hub enforces it; hard limits stay in the device. See [PROTOCOL.md](docs/PROTOCOL.md) section 3.1.

## Status

Phase 1 is deployed and verified on the real Rigol MHO934 ([RIGOL_MHO900.md](docs/RIGOL_MHO900.md)).
Since then: the dashboard overhaul, and access levels, traits, UI hints, events with levels,
telemetry and a simulated power supply ([ROADMAP.md](docs/ROADMAP.md)). Tests: agent and Worker
unit tests, and end-to-end runs through the real Worker runtime (`wrangler dev`) with the real agent,
a simulated scope and a simulated power supply, in GitHub and Cloudflare Access mode, plus a
Chromium check of the dashboard forms. CI runs all of them on every pull request
([e2e/README.md](e2e/README.md)).
