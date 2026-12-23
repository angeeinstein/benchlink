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
| Self-built device: ESP32 or another microcontroller | **Firmware library**: the device connects to the hub itself, no agent (below, `firmware/`) | core done, modules planned |

All three speak protocol v1 and look the same to the hub.

## What every device must do

The minimum from `PROTOCOL.md`, which the libraries below implement for you:

1. Connect with its own key (Bearer header, or `?device_id=` and the key in `hello`).
2. Send `hello` with a manifest; it must include `emergency_stop`.
3. Answer `ping`, send a `ping` every `ping_interval_s`, reconnect with backoff.
4. Answer every `request` with a `response` (or chunks for large answers), and errors as `ok: false`.
5. Run `emergency_stop` at any time, even while another request is running.
6. **Go to the safe state when the connection is lost**: the hub cannot do that for you. Only a
   device that supervises itself may go on instead, and says so in its description
   (`PROTOCOL.md` section 8, point 6); with the ESP32 library, leave out `onConnectionLost`.

Optional: access levels and UI hints in the manifest, traits, events with levels, telemetry.

## ESP32 library

A library for your own firmware: it handles the connection, the protocol and the safety rules, and
your code only describes what the device can do.

### Platform

- ESP-IDF 5.x (PlatformIO with `framework = espidf`, or `idf.py`): the library is an ESP-IDF
  component, TLS through `esp-tls` and the CA bundle. And the Arduino core for ESP32 (3.x, also
  2.x with C++17) from PlatformIO, the Arduino IDE or arduino-cli. ESP32, ESP32-S3 and ESP32-C3
  are the targets that CI builds for; the ESP-IDF build also runs in QEMU in CI.
- Dependencies: ArduinoJson 7 only. The WebSocket client (RFC 6455: handshake, text frames,
  ping/pong, close codes) is part of the library, about 300 lines on top of a byte stream. That
  gives the library the hub's close codes (4401, 4409, ...), frames sent in parts without a buffer
  for chunked answers, and the same code on the ESP32 and in the PC tests. On the ESP32 the stream
  is a `WiFiClientSecure` (Arduino) or an `esp-tls` connection (ESP-IDF).
- TLS against the hub with certificate checks: the core's CA bundle (arduino-esp32 3.3.12 and
  later), otherwise a built-in set of common root CAs; `rootCA(pem)` for a private CA. The hub
  certificate is not pinned, so a certificate renewal does not break devices.

### Layers

```
your firmware            actions, telemetry, safe state, hardware access
───────────────────────────────────────────────────────────────────────
modules (optional)       Limits (NVS), Scpi, traits: PowerOutput, Telemetry
device API               Benchlink: describe, action, telemetry, event, onEmergencyStop, ...
protocol core            messages, manifest, argument checks, chunking, backoff, timers
                         portable C++, no Arduino or ESP-IDF calls: runs on a PC for tests
transport                WebSocket over esp-tls (ESP-IDF) | WiFiClientSecure (Arduino) | POSIX sockets (PC)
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
    .handler([](Args& a, Reply& r) { r.json()["celsius"] = readTemp(); });

  bl.action("set_heater", "Heater power in percent")
    .mutating()
    .ui("Heater")
    .number("percent", 0, 100, "%", "Heater power").required().widget("slider")
    .handler([](Args& a, Reply& r) { setHeater(a.number("percent")); });

  bl.telemetry("temp", "°C", "Temperature").every(1000, [] { return readTemp(); });

  bl.onEmergencyStop([] { setHeater(0); });               // required
  bl.onConnectionLost(5000, [] { setHeater(0); });        // safe state 5 s after the link drops
  bl.begin();                                              // WiFi must already be connected
}

void loop() { bl.loop(); }                                 // non-blocking
```

- **Actions** are described with small builders (`number`, `integer`, `boolean`, `string`,
  `choice`, `object` and `array` with a JSON schema (the argument may have 12 levels, `bl.maxNesting(n)` for another limit; every level costs stack, see [`firmware/README.md`](../firmware/README.md)), then `required`, `widget`, `step`, `optionsFrom` for that argument; `mutating`, `access(Access::Explicit)`,
  `confirm`, `checkAction`, `ui(group, widget)`, `order`, `unit`, `label` for the action), which produce the JSON
  schema, access level and UI hints of the manifest. Arguments are checked before your handler
  runs. A handler that returns without an error answers `ok`.
- **Long actions** (a ramp, a measurement over seconds) call `r.defer()`, keep the `Reply` and
  finish it later from `loop()`; the library never blocks. `emergency_stop` is handled the moment
  it arrives, even while a long action runs, and it ends that action; `onCancel` is called when
  the hub gives up on a request.
- **Emergency stop** says what happened: `onEmergencyStop([](Reply& r) {...})` may `defer()` and
  answers once the safe state is confirmed, or with an error; no answer within 2 s becomes an error.
  The form without `Reply` answers "safe state applied" by itself, for outputs that are off at once.
- **Events**: `bl.event("limit_refused", "12 V is above the limit", Level::Warning)`, or with a
  callback that fills the data. The library also reports its own: after a reconnect it sends
  `safe_state_entered` if the safe state was applied while offline.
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

Best is **pairing**, as with the phone: the firmware has a page (or a display) with one field for the
pairing link from the dashboard, or fields for benchlink's address and the code of 8 digits. It calls
`benchlink::pair(...)` (`benchlink/Pair.h`) and stores the address, id and key it gets in NVS. Nobody sees or
copies the key, it is not part of the firmware image, and the same binary works for several devices.
What such a page needs:

- a platform object of its own for `pair()`, called from a task that may wait some seconds, not from the
  one that runs `Device::loop()`;
- the result's `error` shown as it is: it says whether the link is wrong, used up or benchlink is not
  reachable;
- never the key in a log, an answer of the device's own API, or a backup that others can read;
- a protection of its own (a PIN): whoever can pair the device decides which benchlink controls it.

Without a page: hub URL, id and key compiled in (examples), from *With a device key* in the dashboard.

### Examples

| Example | Shows | Needs hardware |
|---|---|---|
| `sensor` (done) | read-only actions, telemetry, a large answer in chunks | no (simulated values) |
| `sim_power_supply` (done) | the `sim_psu` behaviour: power_output/limits traits, access levels, protection trip with dashboard-only reset, events, a ramp that answers later, safe state on connection loss | no |
| `scpi_device` (planned) | Scpi module, raw `scpi` tool | no |
| `rd60xx_power_supply` (planned) | the Riden RD60xx over Modbus RTU as a real power supply (Modbus part outside the library) | yes, RD60xx + wiring |

## Python devices (Raspberry Pi and similar)

No separate library: the agent's driver class is the device library. A Raspberry Pi project writes
a `Driver` subclass (actions with `@action`, `traits`, `telemetry_channels`, `read_telemetry`,
`emit_event`, see `agent/benchlink_agent/drivers/sim_psu.py`) and runs it with the agent, or from
its own script through a small entry point (`benchlink_agent.run(driver, hub_url, device_id, key)`,
to add). Everything else (connection, protocol, telemetry, events, the window) comes with the agent.

## Test tool for devices

A hub on your computer that checks whether a device speaks the protocol correctly. It needs no
account, no Cloudflare and no internet, so it works for anyone building a device:

```bash
python -m benchlink_agent.conform              # from agent/, or:
python benchlink-agent.pyzw conform            # the single-file agent
```

It prints the address to point the device at (`ws://<this computer>:8799/device/connect`, any
device key), waits for the device and runs the checks below. Each line of the report is:

| Result | Meaning |
|---|---|
| **pass** | the device does what `PROTOCOL.md` asks |
| **note** | a "should" is not followed, or something the hub quietly ignores (an invalid trait, a missing description, ...) |
| **fail** | a "must" is broken: the device will not work properly with the hub |
| **skip** | not tested: the device does not use the feature, or `--skip` |

A device that follows the protocol always passes, even when it does not implement every
recommendation. The exit code is 1 if a check failed; `--json report.json` also writes the report
as JSON.

**What the tool calls on the device:** every read-only action (`mutating: false`) that needs no
arguments, the first read-only action with required arguments once *without* them (it must be
refused), `*IDN?` if the device offers raw SCPI, and **`emergency_stop`** (safe state, e.g.
outputs off). It never calls other mutating actions. `--skip emergency_stop,screenshot` leaves
actions out.

The checks:

- **Connect**: `hello` within 10 s, protocol version, device id, the key (header, or in `hello`
  with `?device_id=` in the URL), manifest valid by the hub's rules (`emergency_stop` present and
  `mutating: true`, names, schemas, access levels, traits, telemetry channels).
- **Keepalive**: answers the hub's `ping`; sends pings on the interval from `welcome`, byte for
  byte `{"type":"ping"}`.
- **Unknown message type**: answered with `error` `unknown_type`, connection stays open.
- **Requests**: an unknown action is answered with `ok: false`; every read-only action without
  required arguments answers (content items valid, ids echoed); unknown fields in a request are
  ignored.
- **Cancel**: the device keeps working after a `cancel` (the next request is answered). A late
  answer to the cancelled request is allowed (`PROTOCOL.md` 3.7) and only gives a note.
- **Emergency stop**: answered within 2 s, also while another request is running (the slowest
  read-only action is started just before it); the other request is still answered.
- **Large answers**: chunks in order, complete, of `chunk_bytes`, decodable. The Python agent
  chunks only frames above `max_frame_bytes`; `--max-frame-bytes 65536 --chunk-bytes 16384`
  makes screenshots and similar answers chunked.
- **Telemetry and events**: telemetry accepted by the hub, at most one message per
  `telemetry_interval_s`, channels declared; event names and levels valid.
- **Messages**: only JSON text frames, within `max_frame_bytes`.
- **Reconnect**: after the tool closes the connection (`4408`) the device comes back with
  backoff; the tool then acts as an older hub without `features`, and the device must not send
  telemetry. A `safe_state_entered` event is reported if the device sends one (devices built with
  the library do; for others check the safe state on the device itself). Last, after close code
  `4401` the device should wait 60 s before it retries; this takes up to 75 s, `--quick` leaves
  it out.

Options: `--port`, `--device-id` (test only this device; others are refused), `--key` (accept only
this key), `--timeout` (per action, default 30 s), `--ping-interval` and `--telemetry-interval`
(sent in `welcome`, defaults 5 s and 2 s), `--chunk-bytes`, `--max-frame-bytes`, `--wait`.

The same tool runs in CI against the Python agent with its simulated scope and power supply, and
against a deliberately broken device (`agent/tests/test_conform.py`); the ESP32 examples built for
the PC will follow. The hub's manifest and telemetry rules are kept as shared test cases in
`protocol/cases/`, checked by the Worker's unit tests and by the tool's rules
(`agent/benchlink_agent/rules.py`) alike, so the two cannot drift apart.

## Status and order

1. Test tool, with the shared test cases: **done**.
2. ESP32 library: portable core, PC build, CI against the test tool, ESP32 transport, the
   `sensor` and `sim_power_supply` examples, CI builds for ESP32/-S3/-C3: **done**
   (`firmware/`). Next: a check on real boards, then the Limits and Scpi modules, trait helpers
   and provisioning over the serial console.
3. `rd60xx_power_supply` example, once the RD60xx is on the bench.
4. Python entry point for own scripts.
