# Building benchlink devices

How to connect any instrument or any self-built device to benchlink: the three ways a device can
talk to the hub, the ESP32 library for your own firmware, Python for Raspberry Pi projects, and the
test tool that tells you whether a device speaks the protocol correctly.

This is the design for what is being built (status at the end). `PROTOCOL.md` stays the contract;
this document describes the tools around it.

## Design rules

- **Generic first.** Nothing in the libraries knows about a specific instrument. Instrument
  knowledge lives in drivers, profiles or the device's own firmware, never in the core.
- **The device describes itself** (manifest), and benchlink needs no change for a new device.
- **Safety lives in the device**: safe state on connection loss and on emergency stop, hard limits
  checked on every setpoint. The libraries make this the default, not an extra.
- **Testable without hardware.** Every library has a core that runs on a normal computer, so CI
  tests it end to end. Real hardware is the last check, not the only one.
- **Same behaviour everywhere.** The same action names and result formats for the same kind of
  device, whichever way it connects (see `traits/`), so Claude and the dashboard treat a Rigol
  scope the same whether it runs the Python agent or the Android app.

## Three ways to connect a device

| Device | Way | Status |
|---|---|---|
| Instrument on the LAN, USB or serial, without its own Android (most bench instruments) | **Bridge agent** on a PC, LXC container or Raspberry Pi: `agent/` (Python), with a window or headless | done |
| Instrument that runs Android itself (e.g. Rigol MHO900 and other newer Rigol series) | **Android agent**: an APK installed over ADB, talks SCPI to the instrument on `127.0.0.1` (`ANDROID_AGENT.md`) | planned |
| Self-built device: ESP32 or another microcontroller | **Firmware library**: the device connects to the hub itself, no agent (below) | planned |

All three speak protocol v1 and look the same to the hub.

## What every device must do

The minimum from `PROTOCOL.md`, which the libraries below implement for you:

1. Connect with its own key (Bearer header, or `?device_id=` and the key in `hello`).
2. Send `hello` with a manifest; it must include `emergency_stop`.
3. Answer `ping`, send a `ping` every `ping_interval_s`, reconnect with backoff.
4. Answer every `request` with a `response` (or chunks for large answers), and errors as `ok: false`.
5. Run `emergency_stop` at any time, even while another request is running.
6. **Go to the safe state when the connection is lost**: the hub cannot do that for you.

Optional: access levels and UI hints in the manifest, traits, events with levels, telemetry.

## ESP32 library

A library for your own firmware: it handles the connection, the protocol and the safety rules, and
your code only describes what the device can do.

### Platform

- Arduino core for ESP32 (3.x, based on ESP-IDF 5), usable from PlatformIO and the Arduino IDE.
  ESP32, ESP32-S3 and ESP32-C3 are the targets that CI builds for.
- Dependencies: ArduinoJson 7, and a WebSocket client with TLS and custom headers. The candidate is
  arduinoWebSockets (links2004); ESP-IDF's `esp_websocket_client` is the alternative. It sits
  behind a transport interface, so it can be replaced without touching the rest.
- TLS against the hub with a CA bundle; the hub certificate is not pinned, so a certificate
  renewal does not break devices.

### Layers

```
your firmware            actions, telemetry, safe state, hardware access
───────────────────────────────────────────────────────────────────────
modules (optional)       Limits (NVS), Scpi, traits: PowerOutput, Telemetry
device API               Benchlink: describe, action, telemetry, event, onEmergencyStop, ...
protocol core            messages, manifest, argument checks, chunking, backoff, timers
                         portable C++, no Arduino or ESP-IDF calls: runs on a PC for tests
transport                WebSocket + TLS (ESP32)  |  plain WebSocket over POSIX sockets (tests)
```

The portable core is what makes the library testable without a board: CI builds the examples for
the PC (POSIX transport) and runs them against the test tool.

### API sketch

```cpp
#include <Benchlink.h>

Benchlink bl;

void setup() {
  bl.hub(HUB_URL).device("thermo1", DEVICE_KEY);          // or from NVS, see "Provisioning"
  bl.describe("thermometer", "ESP32 temperature probe").vendor("diy").model("thermo v1");

  bl.action("read_temperature", "Temperature of the probe in °C")
    .handler([](Args& a, Reply& r) { r.json("celsius", readTemp()); });

  bl.action("set_heater", "Heater power in percent")
    .mutating()
    .number("percent", 0, 100, "%").required()
    .ui("Heater", "slider")
    .handler([](Args& a, Reply& r) { setHeater(a.number("percent")); r.ok(); });

  bl.telemetry("temp", "°C", "Temperature").every(1000, [] { return readTemp(); });

  bl.onEmergencyStop([] { setHeater(0); });               // required
  bl.onConnectionLost(5000, [] { setHeater(0); });        // safe state 5 s after the link drops
  bl.begin();                                              // WiFi must already be connected
}

void loop() { bl.loop(); }                                 // non-blocking
```

- **Actions** are described with small builders (`number`, `integer`, `boolean`, `string`,
  `choice`, `required`, `access(EXPLICIT)`, `ui(...)`), which produce the JSON schema, access level
  and UI hints of the manifest. Arguments are checked before your handler runs.
- **Long actions** (a ramp, a measurement over seconds) keep the `Reply` and finish it later from
  `loop()`; the library never blocks. `emergency_stop` is handled the moment it arrives, even while
  a long action runs, and it ends that action.
- **Events**: `bl.event("limit_refused", data, Level::Warning)`. The library also reports its own:
  after a reconnect it sends `safe_state_entered` if the safe state was applied while offline.
- **Telemetry**: channels are sampled on your interval, batched and sent at the hub's
  `telemetry_interval_s`, only if the hub announced the feature.
- **Large answers** (a buffer of samples, an image) are split into chunks automatically.

### Modules

- **Limits**: hard limits stored in NVS, survive a restart, checked on every setpoint whatever the
  source (benchlink, front panel, a sequence). Generates `get_limits` (normal) and `set_limits`
  (access `explicit` by default, `dashboard` if you prefer), reports refused setpoints as
  `warning` events. Optional hook for a physical confirmation (a button) before new limits apply.
- **Scpi**: map commands like `MEAS:TEMP?` or `OUTP ON` to functions; the device then also works
  with the raw `scpi` tool.
- **Traits**: helpers that create the conventional actions, e.g. `PowerOutput` registers
  `get_status`/`set_output` with the fields of `traits/README.md` and wires them to the Limits
  module. A power supply firmware then only implements "read output" and "apply setpoints".

### Provisioning

Hub URL, device id and key can be compiled in (examples), or stored in NVS and set once over USB
serial: the firmware accepts the device file from the dashboard (`Download agent config`) pasted
into the serial console. A key in NVS is not part of the firmware image, so the same binary works
for several devices.

### Examples

| Example | Shows | Needs hardware |
|---|---|---|
| `sensor` | read-only actions, telemetry | no (simulated values) |
| `sim_power_supply` | the `sim_psu` behaviour: PowerOutput and Limits traits, access levels, protection trip with dashboard-only reset, events | no |
| `scpi_device` | Scpi module, raw `scpi` tool | no |
| `rd60xx_power_supply` | the Riden RD60xx over Modbus RTU as a real power supply (Modbus part outside the library) | yes, RD60xx + wiring |

## Python devices (Raspberry Pi and similar)

No separate library: the agent's driver class is the device library. A Raspberry Pi project writes
a `Driver` subclass (actions with `@action`, `traits`, `telemetry_channels`, `read_telemetry`,
`emit_event`, see `agent/benchlink_agent/drivers/sim_psu.py`) and runs it with the agent, or from
its own script through a small entry point (`benchlink_agent.run(driver, hub_url, device_id, key)`,
to add). Everything else (connection, protocol, telemetry, events, the window) comes with the agent.

## Test tool for devices

`python -m benchlink_agent.conform` acts as a hub on your computer. Point a device at it (hub URL
`ws://<pc>:8799`, any key) and it runs the checks below and prints a report. It needs no
account, no Cloudflare and no internet, so it works for anyone building a device.

Each check reports **pass**, **note** or **fail** with the reason. Only what `PROTOCOL.md` requires
("must") can fail; what it recommends ("should") gives a note, so a device that follows the
protocol always passes, even when it does not implement every recommendation.

- **Connect**: `hello` within 10 s, protocol version, manifest valid (the same rules as the hub),
  `emergency_stop` present, action names and schemas valid.
- **Keepalive**: answers `ping`, sends pings on the interval from `welcome`.
- **Requests**: unknown action and invalid arguments answered with `ok: false`; every declared
  read-only action without required arguments answers; responses carry the request id.
- **Emergency stop**: answered while another request is still running, within 2 s.
- **Cancel**: the device keeps working after a `cancel` (the next request is answered). A late
  answer to the cancelled request is allowed (`PROTOCOL.md` 3.7) and only gives a note.
- **Large answers**: chunks are in order, complete and under the frame limit.
- **Telemetry and events**: no telemetry when the hub does not announce it; batches respect the
  interval; event levels valid.
- **Reconnect**: after the tool closes the connection the device comes back with backoff; after
  close code `4401` it waits longer; `safe_state_entered` reported if the device uses the library.

The same checks run in CI against the Python agent with its simulators, and against the ESP32
examples built for the PC. To keep the tool and the hub from drifting apart, the manifest and
message rules are kept as shared test cases (JSON files in `protocol/`) used by the Worker's unit
tests and the tool alike.

## Status and order

1. Test tool, with the shared test cases.
2. ESP32 library: portable core and POSIX transport, CI against the test tool; then the ESP32
   transport, examples, and a check on real boards.
3. `rd60xx_power_supply` example, once the RD60xx is on the bench.
4. Python entry point for own scripts.
