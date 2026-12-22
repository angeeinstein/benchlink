# First test of the ESP32 library on a real board

Step by step from an empty ESP32 to a device on the hub. It takes about half an hour, needs no
hardware other than the board and a USB cable, and touches no instrument.

Three stages, each one checking more:

1. **On the bench, without the hub**: the board talks to the device test tool on your computer.
2. **On the hub**: the board as a real device in the dashboard and for Claude.
3. **Safety**: emergency stop, and the safe state when the hub is unreachable.

The example used is `sim_power_supply`: a simulated power supply, so nothing real is switched. The
board's LED shows its "output" (on most ESP32 dev boards the blue LED on GPIO 2).

## 0. What you need

- An ESP32, ESP32-S3 or ESP32-C3 board and a USB data cable.
- A computer on the same WiFi as the board (for stage 1).
- Arduino IDE 2 (or arduino-cli / PlatformIO, see `firmware/README.md`).
- Python 3.10 or newer and `benchlink-agent.pyzw` (the latest one from the releases page), for the
  test tool.

Steps 1 and 2 below use the Arduino IDE. With **PlatformIO and ESP-IDF** (VS Code), do this
instead and continue with "3. Stage 2":

1. Open the folder `firmware/examples/espidf` in VS Code (PlatformIO extension installed).
2. In `main/main.cpp` fill in `WIFI_SSID`, `WIFI_PASSWORD`, `HUB_URL` (for stage 1 the address
   the test tool prints, e.g. `ws://192.168.1.20:8799`), `DEVICE_ID`, `DEVICE_KEY` (for stage 1
   any text), and `LED_GPIO` if your board's LED is not on GPIO 2.
3. Pick the environment for your chip (`esp32`, `esp32s3`, `esp32c3`) and run *Upload and
   Monitor* (or `pio run -e esp32 -t upload -t monitor`). The first build downloads ESP-IDF and
   ArduinoJson and takes a few minutes.
4. The monitor shows `I (...) benchlink: connecting to ...` and `online as 'psu-esp32'`; the
   test tool runs its checks as in step 2.4 below.

The same project also builds with plain ESP-IDF: `idf.py set-target esp32 && idf.py build flash
monitor` in that folder.

## 1. Install (Arduino IDE)

1. **ESP32 support**: Arduino IDE → *Tools → Board → Boards Manager* → search "esp32" → install
   **esp32 by Espressif Systems**, version **3.x** (3.3.12 or newer is best; 3.0 and later work).
2. **ArduinoJson**: *Tools → Manage Libraries* → search "ArduinoJson" → install version **7.x**
   (by Benoit Blanchon).
3. **The benchlink library**: get the repository up to date (`git pull`) and copy the folder
   `firmware/benchlink` into your sketchbook's library folder as `Benchlink`:
   - Windows: `Documents\Arduino\libraries\Benchlink`
   - macOS / Linux: `~/Documents/Arduino/libraries/Benchlink` or `~/Arduino/libraries/Benchlink`

   Restart the IDE. *File → Examples → Benchlink* now lists `sensor` and `sim_power_supply`.
4. **Board**: *Tools → Board → esp32* → your board (e.g. "ESP32 Dev Module", "ESP32S3 Dev Module",
   "ESP32C3 Dev Module"), and the right *Port*. ESP32-S3/-C3 with the USB port on the chip itself:
   set *USB CDC On Boot* to *Enabled*, otherwise the serial monitor stays empty.

## 2. Stage 1: against the test tool (no hub, no key; Arduino IDE)

1. On your computer, start the test tool in a terminal (not by double-clicking: it prints its
   report to the terminal):

   ```
   py benchlink-agent.pyzw conform            # Windows
   python3 benchlink-agent.pyzw conform       # macOS / Linux
   ```

   It prints the address to use, e.g. `ws://192.168.1.20:8799/device/connect`, and waits. On
   Windows, allow the firewall prompt for *private networks*: the board must reach port 8799.
2. In the IDE open *File → Examples → Benchlink → sim_power_supply* and save a copy. At the top,
   fill in:

   ```cpp
   const char* WIFI_SSID = "your-wifi";
   const char* WIFI_PASSWORD = "your-password";
   const char* HUB_URL = "ws://192.168.1.20:8799";   // the address the test tool printed
   const char* DEVICE_ID = "psu-esp32";
   const char* DEVICE_KEY = "test";                  // the test tool takes any key
   ```

3. Upload, open the serial monitor at **115200 baud**. Expected:

   ```
   benchlink: connecting to 192.168.1.20:8799
   benchlink: online as 'psu-esp32'
   ```

4. The test tool runs its checks (about 15 s, then up to 75 s for the last check). Expected
   result: **PASS** with no fail.
   - `skip` lines are fine here: *events* (nothing to report yet), *missing argument* (no
     read-only action with required arguments), *large answers* (the power supply sends small
     answers), *safe state on connection loss* (the reconnect is quicker than
     the 5 s deadline).
   - The test calls `emergency_stop`, which only switches the simulated output off.
5. Optional, the chunked answers over real WiFi: flash the `sensor` example the same way and run
   the tool with `conform --max-frame-bytes 16384 --chunk-bytes 4096`. *large answers* should now
   say **pass**.

Keep the report: `conform --json report.json` writes it to a file.

## 3. Stage 2: on the hub

1. Dashboard → *Devices* → *New device*, id `psu-esp32` → copy the key (shown once).
2. In the sketch:

   ```cpp
   const char* HUB_URL = "wss://<your hub>";        // e.g. the address of your dashboard
   const char* DEVICE_KEY = "<the key from the dashboard>";
   ```

   Upload. The serial monitor shows `online as 'psu-esp32'` after a few seconds (the first TLS
   connection takes 1–3 s).
3. In the dashboard:
   - the device card is **online**; the device page lists the actions in the groups *Output*,
     *Limits*, *Protection* and *Simulation*;
   - *Output → set_output*: 5 V, enabled → the **LED goes on**, *get_status* shows about 0.5 A
     (5 V into the simulated 10 Ω);
   - the telemetry chart shows voltage, current, power and output state, one point per second;
   - *set_output* with 30 V is refused (the limit is 25 V), and a **warning** event
     `setpoint_refused` appears;
   - *set_limits* asks before it runs, and an AI agent needs your request for it (access *explicit*); *reset_protection* exists only in
     the dashboard (access *dashboard*); *calibrate* cannot be run (access *none*).
4. With Claude (claude.ai, benchlink connector): "What is the status of psu-esp32?" and
   "Show me the voltage of psu-esp32 over the last minutes" (`get_telemetry`).

## 4. Stage 3: safety

1. **Emergency stop**: switch the output on (LED on), then use the emergency stop on the device
   card → the LED goes off at once.
2. **Ramp and emergency stop**: switch the output on again (*set_output*: 0 V, enabled; step 1
   left it off), then *ramp_voltage* to 20 V over 20 s, and use the emergency stop during the
   ramp → the LED goes off, and the ramp answers "stopped by emergency_stop".
3. **Short circuit**: *set_output* 5 V, enabled (LED on), then *set_load* 0.1 Ω → the output
   switches off (LED off), an **alarm** event `protection_tripped` appears; switching on is refused until
   *reset_protection* in the dashboard. Afterwards set the load back: *set_load* 10 Ω, then
   *reset_protection* (with 0.1 Ω the output would trip again at once).
4. **Hub unreachable**: *set_output* 5 V, enabled (LED on), then cut the board's connection for **more than 5 s**,
   for example switch off the WiFi access point briefly or take the board out of range. After
   5 s the LED goes off (serial monitor: `hub unreachable for 5000 ms: safe state`). Once it is
   back online, the dashboard shows the **warning** event `safe_state_entered`.

## If something does not work

| Symptom | Likely cause |
|---|---|
| Serial monitor stays empty | wrong baud rate (115200); ESP32-S3/-C3: *USB CDC On Boot* not enabled |
| Hangs before `connecting` | WiFi name or password; 5 GHz-only network (the ESP32 needs 2.4 GHz) |
| `connection to ... failed` against the test tool | wrong address, or the computer's firewall blocks port 8799 |
| `TLS connection to ... failed` | wrong host in `HUB_URL`, or the network blocks port 443; a hub with a private CA needs `bl.rootCA(pem)` |
| `hub answered HTTP 401` | wrong key or device id (the board then waits 60 s before it tries again) |
| `configuration is incomplete` | the log line above it says what is missing |
| Upload fails: sketch too big | choose a larger app partition: *Tools → Partition Scheme → Huge APP* |
| Resets when WiFi starts | weak USB power: another cable or port |

## What to send back

- The test tool's report (stage 1) and the serial monitor output.
- Board type and the version of *esp32 by Espressif Systems*.
- Anything in stages 2 and 3 that behaved differently from this page.
