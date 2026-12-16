# benchlink device library (ESP32)

Connect your own firmware to a benchlink hub. The library handles the connection (WebSocket over
TLS), protocol v1 and the safety rules. Your code describes what the device can do. The design is
in [`docs/DEVICE_SDK.md`](../docs/DEVICE_SDK.md) and the protocol in
[`docs/PROTOCOL.md`](../docs/PROTOCOL.md).

| Path | What |
|---|---|
| [`benchlink/`](benchlink) | the Arduino library `Benchlink` (`src/`, `examples/`, `library.properties`, `library.json`) |
| [`host/`](host) | the same library built for a PC: unit tests, and the examples as devices for the test tool |

## Requirements

- An ESP32, ESP32-S3 or ESP32-C3 with the Arduino core for ESP32 **3.x** (Arduino IDE, arduino-cli
  or PlatformIO with a 3.x platform). CI compiles the examples with 3.3.13 and 3.0.7.
- [ArduinoJson](https://arduinojson.org) 7 (Library Manager).
- Nothing else: the WebSocket client is part of the library.

Size: the examples take about 1.1 MB of flash (85–88 % of the default 1.3 MB app partition, mostly
the core's WiFi and TLS stack) and about 15 % of the RAM. For bigger firmware choose a partition
scheme with a larger app partition, e.g. *Huge APP* in the Arduino IDE (Tools → Partition Scheme)
or `board_build.partitions = huge_app.csv` in PlatformIO.

## Install

- **Arduino IDE**: copy (or link) `firmware/benchlink` into your sketchbook's `libraries` folder,
  e.g. `~/Arduino/libraries/Benchlink`, and install ArduinoJson from the Library Manager. The
  examples then appear under *File → Examples → Benchlink*.
- **arduino-cli**: `arduino-cli compile --library path/to/firmware/benchlink --fqbn esp32:esp32:esp32 <sketch>`.
- **PlatformIO**: `lib_deps = bblanchon/ArduinoJson@^7` plus the library folder, e.g.
  `lib_extra_dirs = path/to/firmware` (needs a platform with the Arduino core 3.x).

## A device in a few lines

```cpp
#include <WiFi.h>
#include <Benchlink.h>

Benchlink bl;

void setup() {
  Serial.begin(115200);
  WiFi.begin("wifi", "password");
  while (WiFi.status() != WL_CONNECTED) delay(200);

  bl.logTo(Serial);
  bl.hub("wss://benchlink.example.com").device("heater1", "key from the dashboard");
  bl.describe("heater", "Heater plate with a temperature probe").vendor("diy").model("plate v1");

  bl.action("read_temperature", "Temperature of the plate in °C")
    .handler([](benchlink::Args&, benchlink::Reply& r) { r.json()["celsius"] = readTemp(); });

  bl.action("set_heater", "Heater power in percent")
    .mutating()
    .number("percent", 0, 100, "%", "Heater power").required().widget("slider")
    .handler([](benchlink::Args& a, benchlink::Reply& r) { setHeater(a.number("percent")); });

  bl.telemetry("temp", "°C", "Temperature").every(1000, [] { return readTemp(); });

  bl.onEmergencyStop([] { setHeater(0); });           // required
  bl.onConnectionLost(5000, [] { setHeater(0); });    // safe state 5 s after the hub is gone
  bl.begin();
}

void loop() { bl.loop(); }                             // never blocks (except while connecting)
```

What the library does for you:

- **Connection**: TLS with certificate checks against the core's CA bundle (arduino-esp32
  3.3.12 and later), before that a built-in set of common root CAs; `bl.rootCA(pem)` for a
  private CA. No clock or NTP is needed: the Arduino core's TLS checks the chain, not the validity
  dates (a custom ESP-IDF build with `CONFIG_MBEDTLS_HAVE_TIME_DATE` must set the clock, e.g. with
  `configTime()`, before `bl.begin()`). The key goes in the `Authorization` header (or
  `bl.keyInHello()`). Reconnects with backoff and jitter, waits 60 s after "unauthorized", pings,
  notices a dead connection.
- **Manifest** from your builders: JSON schema of the arguments, access levels
  (`.access(benchlink::Access::Explicit)`), `confirm()`, dashboard hints (`ui`, `order`, `unit`,
  `label`, per argument `widget` and `step`).
- **Arguments are checked** (types, ranges, required, unknown arguments, choices) before your
  handler runs.
- **Answers**: `r.text(...)`, `r.json()["key"] = value`, `r.image(data, len)`, `r.largeText(...)`,
  `r.error("why")`. Large answers go out in chunks without copying (the data must stay valid
  until `send()` returns; between the chunks the library handles incoming messages, so an
  emergency stop is not held up by a long transfer). A handler that needs time calls
  `r.defer()`, keeps the `Reply` and finishes it later from `loop()` with `send()` or `error()`;
  `onCancel` tells you when the hub gave up on it.
- **Emergency stop** is built in: it runs your `onEmergencyStop` the moment it arrives, also
  while a deferred request is open, and ends that request.
- **Safe state when the hub is unreachable** (`onConnectionLost`), reported as the event
  `safe_state_entered` after the reconnect.
- **Telemetry**: channels sampled on your interval, sent in batches at the hub's interval, with
  the time taken from the hub (no NTP needed), only if the hub offers telemetry.
- **Events**: `bl.event("limit_refused", "12 V is above the limit", benchlink::Level::Warning)`,
  kept while offline (the last 16).
- `bl.status()` gives a line for a display or the serial console.

## Examples

| Example | Shows |
|---|---|
| [`sensor`](benchlink/examples/sensor) | read-only actions, telemetry, a large answer (CSV log) sent in chunks |
| [`sim_power_supply`](benchlink/examples/sim_power_supply) | the Python `sim_psu` as firmware: hard limits, protection trip with a dashboard-only reset, access levels, events, telemetry, a ramp that answers later, safe state on connection loss |

Each example keeps its device logic in a header (`SensorExample.h`, `SimPowerSupply.h`) and its
`.ino` only adds WiFi and the hub settings, so the same code also runs on a PC.

## Testing without a board, and before connecting to the hub

First time on a real board: [`docs/ESP32_FIRST_TEST.md`](../docs/ESP32_FIRST_TEST.md) goes from an
empty ESP32 to a device on the hub, step by step.

On the ESP32: point `HUB_URL` at the device test tool on your computer
(`python benchlink-agent.pyzw conform`, then `ws://<computer>:8799`) and read its report.

On a PC (what CI runs):

```bash
cmake -S firmware/host -B build/firmware && cmake --build build/firmware -j
build/firmware/core_tests                                   # unit tests
python firmware/host/test_host.py -v                        # examples against the test tool and a test hub
build/firmware/run_example sim_power_supply ws://127.0.0.1:8799 psu-test anykey   # by hand
```

## Status

Done: connection, protocol, actions, deferred answers, chunks, telemetry, events, emergency stop,
safe state; examples; PC build and tests; CI builds for ESP32, ESP32-S3 and ESP32-C3. Not yet
checked on a real board. Planned (`docs/DEVICE_SDK.md`): the Limits module (hard limits in NVS),
the Scpi module, trait helpers (`PowerOutput`), provisioning over the serial console, and the
RD60xx power supply example.
