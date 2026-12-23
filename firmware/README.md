# benchlink device library (ESP32)

Connect your own firmware to a benchlink hub. The library handles the connection (WebSocket over
TLS), protocol v1 and the safety rules. Your code describes what the device can do. The design is
in [`docs/DEVICE_SDK.md`](../docs/DEVICE_SDK.md) and the protocol in
[`docs/PROTOCOL.md`](../docs/PROTOCOL.md).

| Path | What |
|---|---|
| [`benchlink/`](benchlink) | the library: an Arduino library *and* an ESP-IDF component (`src/`, `examples/`, `library.json`, `library.properties`, `CMakeLists.txt`, `idf_component.yml`) |
| [`examples/espidf/`](examples/espidf) | ESP-IDF project (PlatformIO with `framework = espidf`, or `idf.py`): the simulated power supply |
| [`examples/pio-arduino/`](examples/pio-arduino) | PlatformIO project for the Arduino framework (the `sim_power_supply` sketch) |
| [`host/`](host) | the library on a PC (unit tests, examples against the test tool) and in QEMU (`host/qemu`) |

## Frameworks and tools

The same library and the same device code (`SimPowerSupply.h`, `SensorExample.h`) work with:

| Framework | Tools | Status |
|---|---|---|
| **ESP-IDF 5.x** | PlatformIO (`framework = espidf`), `idf.py` | CI builds for ESP32, ESP32-C3, ESP32-S3; runs in QEMU against the test tool (`ws://` and `wss://`) |
| **Arduino core 3.x** | PlatformIO (pioarduino platform), Arduino IDE, arduino-cli | CI builds 3.3.13 and 3.0.7 |
| **Arduino core 2.x** | PlatformIO (its own `espressif32` platform), with C++17 | CI builds |

ESP32, ESP32-S3 and ESP32-C3. Dependencies: [ArduinoJson](https://arduinojson.org) 7, nothing else
(the WebSocket client is part of the library; ArduinoJson is a header library that works without
Arduino too). Not yet run on a real board.

Size: WiFi and TLS take about 1 MB of flash before your code. ESP-IDF: the example uses the
*single app, large* partition table (1.5 MB) and `-Os` (see its `sdkconfig.defaults`), and is
about 0.9 MB. Arduino: about 1.1 MB, 85–88 % of the default app partition; for bigger firmware
choose *Huge APP* (Arduino IDE: Tools → Partition Scheme; PlatformIO:
`board_build.partitions = huge_app.csv`).

## Use it from another repository

Every version of the library is tagged `firmware-v<version>` (with a release) once it reaches
`main`; [`benchlink/CHANGELOG.md`](benchlink/CHANGELOG.md) says what changed. Pin one with ESP-IDF's
component manager in your project's `main/idf_component.yml` (or `src/` with PlatformIO):

```yaml
dependencies:
  benchlink:
    git: https://github.com/angeeinstein/benchlink.git
    path: firmware/benchlink
    version: firmware-v0.11.0   # a tag: a newer library never changes your build unnoticed
```

Then `PRIV_REQUIRES benchlink` in your component's `CMakeLists.txt`, as below. To move to a newer
version, change the tag and read its CHANGELOG section. While the library is 0.x, a new minor
version (0.2.0) may change the API; a patch version (0.1.1) never does.

### Changes to the library from another project

Changes the library needs (a new feature, a fix found in a device's firmware) are made here, in
this repository, as a pull request, and not in a copy:

- Raise the version in `idf_component.yml`, `library.json`, `library.properties` and the default in
  `src/benchlink/Device.h`, and add a section to `CHANGELOG.md`. CI checks both
  (`python firmware/tools/version_check.py --base origin/main`).
- Add or extend a test in `host/` (it runs on a PC, in CI) and keep the examples building.
- Keep device-specific code (a power supply's registers, its web interface) in the device's own
  project; the library stays generic.

After the merge CI tags the new version; the device's project then moves its `version:` to it.

## Use it with PlatformIO and ESP-IDF

The library is an ESP-IDF component; PlatformIO builds it like any other component. In your
project (or start from [`examples/espidf`](examples/espidf)):

1. `CMakeLists.txt` in the project folder, before `include(... project.cmake)`:

   ```cmake
   list(APPEND EXTRA_COMPONENT_DIRS "path/to/benchlink/firmware/benchlink")
   ```

   (or copy/link `firmware/benchlink` into the project's `components/` folder; from another
   repository, the component manager is easier: see above).
2. Your `src/CMakeLists.txt` (or `main/` with idf.py): `PRIV_REQUIRES benchlink`.
3. Nothing in `lib_deps`: ArduinoJson comes from the ESP Component Registry through the
   component's `idf_component.yml` (fetched on the first build). Offline: build with
   `IDF_COMPONENT_MANAGER=0` and point `BENCHLINK_ARDUINOJSON_DIR` to a folder with
   `ArduinoJson.h`.

```cpp
#include <Benchlink.h>

static Benchlink bl;

static void benchlinkTask(void*) {
  for (;;) { bl.loop(); vTaskDelay(1); }
}

extern "C" void app_main() {
  benchlink::wifiConnect("wifi", "password");   // optional helper; or your own WiFi code
  bl.hub("wss://benchlink.example.com").device("heater1", "key from the dashboard");
  bl.action("read_temperature", "Temperature of the plate in °C")
    .handler([](benchlink::Args&, benchlink::Reply& r) { r.json()["celsius"] = readTemp(); });
  bl.onEmergencyStop([] { setHeater(0); });
  bl.begin();
  xTaskCreate(benchlinkTask, "benchlink", 8192, nullptr, 5, nullptr);  // TLS needs the stack
}
```

On ESP-IDF the library logs with `ESP_LOG` (tag `benchlink`), checks the hub's certificate with
ESP-IDF's CA bundle (`CONFIG_MBEDTLS_CERTIFICATE_BUNDLE`, on by default), and uses `esp-tls`.
`benchlink::wifiConnect()` sets up NVS, the network interface and WiFi and reconnects by itself;
projects with their own WiFi or Ethernet code skip it. Build and flash:
`pio run -e esp32 -t upload -t monitor`, or `idf.py set-target esp32 && idf.py build flash monitor`.

## Use it with the Arduino framework

- **PlatformIO**: `lib_deps = bblanchon/ArduinoJson@^7.4.3` and the library folder
  (`symlink://path/to/firmware/benchlink`), see [`examples/pio-arduino`](examples/pio-arduino).
  For core 3.x use the pioarduino platform; PlatformIO's own `espressif32` platform has core 2.x,
  which needs `build_flags = -std=gnu++17` (and `build_unflags = -std=gnu++11`).
- **Arduino IDE**: copy (or link) `firmware/benchlink` into your sketchbook's `libraries` folder,
  e.g. `~/Arduino/libraries/Benchlink`, and install ArduinoJson from the Library Manager. The
  examples then appear under *File → Examples → Benchlink*.
- **arduino-cli**: `arduino-cli compile --library path/to/firmware/benchlink --fqbn esp32:esp32:esp32 <sketch>`.

## A device in a few lines (Arduino)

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
- **Structured arguments**: `.array("steps", R"({"type":"array","items":{...}})")` and `.object(...)`
  take a JSON schema, which AI agents and the dashboard get as it is; the handler loops over
  `a.array("steps")` and checks what is in it. An argument may have 12 levels of objects and lists; more
  are refused, or allowed with `bl.maxNesting(20)`. Every level takes stack: about 100 bytes to read it,
  several hundred if the handler copies the argument into a `JsonDocument` of its own. To keep one,
  write it as text with `serializeJson(a.array("steps"), text)` instead, and send it back with `r.json()["steps"] = serialized(text)`:
  an answer is copied once too.
- **Pairing instead of a key in the firmware**: `#include "benchlink/Pair.h"`, then
  `benchlink::pair(net, link, "RD6024", "supply on the left bench")` with the link from *+ Add device*
  that somebody pasted into the device's page, or with its code of 8 digits and benchlink's address:
  `pair(net, code, name, label, "benchlink.example.com")`. Store `deviceId`, `key` and `hubUrl` of the
  result (NVS) and pass them to `bl.hub(...)` and `bl.device(...)`; show its `error` when it is not
  `ok()`. More in [`docs/DEVICE_SDK.md`](../docs/DEVICE_SDK.md) ("Provisioning").
- **Live values**: while a dashboard page is open, channels are read every 250 ms instead of at their own
  rate. `bl.liveValues(1000)` for values that take long to read, `bl.liveValues(0)` for never faster.
- **Changed ranges**: `bl.range("set_output", "voltage_v", 0, 25)` at run time, e.g. after a limit changed or
  another supply was connected; the hub gets it without a new connection. After `bl.localUrl(...)`,
  `describe()` or `model()` at run time call `bl.manifestChanged()`.
- **The device's own page**: `bl.localUrl("http://192.0.2.10")` shows it as a link in the dashboard, for people
  in the same network.
- **Long waits**: `.concurrent()` on an action that answers late (`r.defer()`) lets everything else go on
  meanwhile; without it the hub sends the next request only after its answer. At most two at a time.
- **A check before an action**: `.checkAction("check_charge")` on `start_charge`: the dashboard runs the
  check first with the same arguments and shows its text in the question.
- **Choices from the device**: `.string("battery").optionsFrom("list_batteries", "batteries")`: a list with
  the names instead of a text field; the action gets the id.
- **Who asked**: `r.by().name()` ("Claude", or a person's login) for the device's own log. The hub has
  checked the access already; never decide anything on it.
- **Answers**: `r.text(...)`, `r.json()["key"] = value`, `r.image(data, len)`, `r.largeText(...)`,
  `r.file("run 12.csv", "text/csv", data, len)` (a download in the dashboard),
  `r.error("why")`. Large answers go out in chunks without copying (the data must stay valid
  until `send()` returns; between the chunks the library handles incoming messages, so an
  emergency stop is not held up by a long transfer). A handler that needs time calls
  `r.defer()`, keeps the `Reply` and finishes it later from `loop()` with `send()` or `error()`;
  `onCancel` tells you when the hub gave up on it.
- **Emergency stop** is built in: it runs your `onEmergencyStop` the moment it arrives, also
  while a deferred request is open, and ends that request. Where the outputs are not off for sure
  when that function returns (a supply on a serial line), use the form with an answer:
  `bl.onEmergencyStop([](benchlink::Reply& r) { startOff(); pending = r.defer(); })`, then
  `pending.text("output off, confirmed"); pending.send();` once it was read back, or
  `pending.error("why")`. Without an answer within 2 s (a second argument changes that) the library
  answers with an error, so nobody is told that a stop worked when that is not known.
- **Safe state when the hub is unreachable** (`onConnectionLost`), reported as the event
  `safe_state_entered` after the reconnect.
- **Telemetry**: channels sampled on your interval, sent in batches at the hub's interval, with
  the time taken from the hub (no NTP needed), only if the hub offers telemetry.
- **Events**: `bl.event("limit_refused", "12 V is above the limit", benchlink::Level::Warning)`,
  kept while offline (the last 16). `clears` as the last argument names earlier events that this one
  resolves, so an alarm does not stay on the dashboard: `bl.event("protection_reset", "reset",
  benchlink::Level::Info, {"protection_tripped"})`.
- `bl.status()` gives a line for a display or the serial console.

## Examples

| Example | Shows |
|---|---|
| [`sensor`](benchlink/examples/sensor) | read-only actions, telemetry, a large answer (CSV log) sent in chunks |
| [`sim_power_supply`](benchlink/examples/sim_power_supply) | the Python `sim_psu` as firmware: hard limits, protection trip with a dashboard-only reset, access levels, events, telemetry, a ramp that answers later, safe state on connection loss |

Each example keeps its device logic in a header (`SensorExample.h`, `SimPowerSupply.h`); the `.ino`
(Arduino) or `examples/espidf/main/main.cpp` (ESP-IDF) only adds WiFi and the hub settings, so the
same device code runs on both frameworks and on a PC.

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

In QEMU (the ESP-IDF build as real ESP32 code, with emulated Ethernet instead of WiFi), with
ESP-IDF 5.x in the environment and its `qemu-xtensa` installed
(`python $IDF_PATH/tools/idf_tools.py install qemu-xtensa`):

```bash
firmware/host/qemu/run_qemu.sh --quick          # ws://
firmware/host/qemu/run_qemu.sh --tls --quick    # wss:// with a throwaway test CA (rootCA)
```

The device test tool also serves `wss://` for a device's own TLS: `conform --tls-cert cert.pem
--tls-key key.pem`, with the device trusting that certificate's CA (`bl.rootCA(pem)`).

## Status

Done: connection, protocol, actions, deferred answers, chunks, telemetry, events, emergency stop,
safe state; Arduino and ESP-IDF (PlatformIO, idf.py, Arduino IDE); examples; PC build and tests;
QEMU runs of the ESP-IDF build; CI builds for ESP32, ESP32-S3 and ESP32-C3. Not yet checked on a
real board. Planned (`docs/DEVICE_SDK.md`): the Limits module (hard limits in NVS),
the Scpi module, trait helpers (`PowerOutput`), provisioning over the serial console. The RD60xx
power supply firmware is built in its own repository on top of this library (versions:
`benchlink/CHANGELOG.md`).
