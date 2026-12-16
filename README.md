# benchlink

Remote MCP hub for lab instruments: a Cloudflare Worker that claude.ai connects to (OAuth, with the
login done by GitHub or by your Cloudflare Access),
and small agents or devices that connect to it over an **outbound WebSocket** with per-device keys.
No inbound ports, no tunnel: a device only needs internet.

```
claude.ai / Claude Code ──OAuth (GitHub)──> Worker "benchlink"   /mcp  +  dashboard /
                                              └─ one Durable Object per device
                                                     ▲ WebSocket /device/connect + device key
                                     benchlink-agent (Python) ──SCPI TCP:5555──> Rigol MHO934
```

First device: Rigol MHO934 oscilloscope via SCPI. Planned: ESP32-controlled DPS5020 power supply,
can-lab.

## Repository

| Path | What |
|---|---|
| [`worker/`](worker) | Cloudflare Worker (TypeScript): OAuth, MCP tools, `DeviceHub` Durable Object, dashboard, D1 migrations |
| [`agent/`](agent) | `benchlink-agent` (Python ≥ 3.10, pure Python): drivers `scpi_raw` and `rigol_mho`, simulator, tests |
| [`docs/PROTOCOL.md`](docs/PROTOCOL.md) | device protocol v1: the contract for agents and firmware |
| [`docs/SETUP.md`](docs/SETUP.md) | step-by-step setup: GitHub OAuth app, Cloudflare, deploy, agent, claude.ai |
| [`docs/HARDWARE_CHECKS.md`](docs/HARDWARE_CHECKS.md) | checks for the first session with the real scope |
| [`docs/RIGOL_MHO900.md`](docs/RIGOL_MHO900.md) | SCPI notes for the MHO900 series, results verified on the MHO934 |
| [`docs/ROADMAP.md`](docs/ROADMAP.md) | design direction: traits, access levels, telemetry, sequences, ESP32 power supply, dashboard |
| [`e2e/`](e2e) | end-to-end test: Worker + agent + simulated scope + fake GitHub |

## Dashboard

At `/`, behind the same login as the MCP endpoint (GitHub or Cloudflare Access):

- **Devices**: a card per device with its state, last screenshot and an emergency stop.
- **Device page**: the screen (full-screen view, refresh every 1–10 s or live), the manifest's
  actions grouped into "read / measure" and "changes the instrument" (waveforms are plotted), an SCPI
  console, the **measurement history** (last 100 results of reading actions, from the dashboard and
  from Claude), and device management (keys, read-only switch, delete).
- **Activity**: the audit log with filters (device, caller, errors only) and device events.

## MCP tools

| Tool | Purpose |
|---|---|
| `list_devices()` | id, kind, model, online, last_seen, read_only |
| `describe_device(device_id)` | manifest: description and actions with JSON-schema parameters |
| `call(device_id, action, args)` | run a manifest action; returns text, JSON (as text) or images |
| `scpi(device_id, command, timeout_ms?)` | raw SCPI; read-only devices allow queries only |
| `emergency_stop(device_id \| "all")` | safe state now, bypassing the request queue |
| `get_audit_log(device_id?, limit?)` | recent requests |

## Status

Phase 1 is implemented and tested against a simulated MHO934: 69 agent tests, 32 Worker tests, and
end-to-end runs through the real Worker runtime (`wrangler dev`): 47 checks in GitHub mode (49 with the slow offline check), 23 in
Cloudflare Access mode. Not done yet: the
deployment (needs your accounts, see [SETUP.md](docs/SETUP.md)) and the checks against the real
instrument (see [HARDWARE_CHECKS.md](docs/HARDWARE_CHECKS.md)).
