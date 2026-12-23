# benchlink roadmap and design direction

Where benchlink is heading after phase 1, and the design rules that keep it open for devices that do
not exist yet. This is a direction, not a contract: change it when real devices show something
better. `PROTOCOL.md` stays the contract for what is implemented.

## Principles

1. **The device describes itself.** The manifest is the source of truth for what a device can do.
   benchlink does not need a code change to support a new device or a new firmware feature.
2. **Conventions, not cages.** Shared conventions ("traits", below) make the dashboard and Claude
   smarter about common things like power outputs or telemetry. They are always optional and never
   limit what a device may offer: anything outside a trait works as a plain action with a JSON-schema
   form.
3. **Safety lives in the device.** Hard limits, sequences that must not stop half-way, and the safe
   state on connection loss belong in the firmware or agent next to the hardware. The hub can lose
   its connection at any moment; it adds checks and convenience, never the only protection.
4. **Humans keep the last word.** Some actions should only be triggered by a person in the
   dashboard, never by an AI client. The manifest can say so, and the hub enforces it.
5. **Additive protocol changes.** New fields are optional and ignored by those who do not know them
   (`PROTOCOL.md`, versioning rules). New message types are only sent once the other side has
   announced it supports them. Old agents and firmware keep working.
6. **Generic and reusable, for everyone.** benchlink is meant to be open-sourced and used with
   other people's instruments and devices: other brands, other kinds of devices, self-built
   hardware. No part is written for one specific instrument when a generic part plus a driver,
   profile or configuration can do the same without losing function. Only the instruments on the
   owner's bench can be tested, so everything else is designed to be tested without hardware
   (simulators, the device test tool) and documented so others can add their own.
7. **The dashboard is a first-class way to use benchlink, not only the MCP server.** A person
   should be able to work with every device from the browser alone, without an AI client: remote
   control, readings, pictures, telemetry, in the same standardized way for every device. A new
   capability gets a usable dashboard view as well as an MCP tool; the manifest, traits and UI
   hints drive both. Features can come step by step, but neither side is an afterthought.

## Where we are (phase 1, done)

- Hub (Cloudflare Worker): MCP tools, OAuth (GitHub or Cloudflare Access), one Durable Object per
  device with queue, read-only mode, emergency stop, audit log, dashboard with a control page per
  device.
- Python agent with `scpi_raw` and `rigol_mho`. The Rigol MHO934 is verified on the real
  instrument (`RIGOL_MHO900.md`).
- Several devices per agent and several agents per hub work in parallel.
- Since then: dashboard with device cards, measurement history and an activity page; access
  levels, traits, UI hints, events with levels, telemetry (`get_telemetry`, `get_events`), and the
  simulated power supply `sim_psu` (sections 1 to 4 below).
- Then: the Android app (`android/`) on the scope itself (SCPI, remote screen, `upload_arb`,
  self-update from the dashboard) and on phones used as cameras (Android 5 and later); the ESP32
  firmware library (`firmware/`, built and tested in CI, not yet run on a real board); the dashboard
  as a phone-first app with benches; the remote screen; cameras.

## 1. Traits: optional conventions on top of free actions

A manifest may list the traits it implements:

```json
{
  "kind": "power_supply",
  "traits": ["power_output/1", "telemetry/1", "limits/1", "sequencer/1"],
  "actions": [ ... ]
}
```

A trait is a short, versioned agreement on a few action names, argument names and units. Examples:

| Trait | Convention (sketch) | What benchlink does with it |
|---|---|---|
| `power_output/1` | `get_status` → `{outputs: [{id, enabled, v_set, i_set, v_meas, i_meas, mode: "CV"\|"CC"}]}`; `set_output {id, voltage_v?, current_a?, enabled?}` | power-supply panel with setpoints, output switch, CV/CC indicator |
| `telemetry/1` | device streams measurements (section 3) | live charts, history, `get_telemetry` MCP tool |
| `limits/1` | `get_limits`, `set_limits` (usually dashboard-only, section 2) | limits panel; shows limits next to setpoints |
| `battery_charger/1` | `list_batteries`, `check_charge`, `start_charge`, `stop_charge`, `get_charge_status` (docs/traits/README.md) | charger panel: choose, check, start, progress, stop |
| `sequencer/1` | `list_sequences`, `check_sequence`, `run_sequence`, `stop_sequence`, `get_sequence_status`, `get_sequence_results`; a program's format stays the device's own | programs panel: the same, and results as table and curve |
| `recorder/1` | `list_recordings`, `start_recording`, `stop_recording`, `get_recording_csv` | recordings panel with download |
| `waveform/1` | `get_waveform` with `summary`/`decimated` output as in `rigol_mho` | waveform plot (already on the control page) |
| `screenshot/1` | `screenshot` returns one image | screen panel (already on the control page) |

Rules:

- A device may implement **any number** of traits, **and any additional actions**. A weird test
  rig with no trait at all is fine: it gets generic forms for every action.
- A trait only fixes the minimum. A device may add arguments and fields; benchlink passes them
  through and shows unknown fields as JSON.
- Traits are versioned (`/1`). A breaking change gets `/2`; a device can declare both during a
  transition.
- Traits are documented in `docs/traits/` as they are first used, not in advance.

### UI hints (done)

Free actions can carry hints so the dashboard renders something better than a plain form, without
benchlink knowing the device:

```json
{
  "name": "set_fan",
  "description": "Fan speed of the load bank",
  "input_schema": {"type": "object", "properties": {"percent": {"type": "integer", "minimum": 0, "maximum": 100}}},
  "mutating": true,
  "ui": {"group": "Cooling", "widget": "slider", "unit": "%"}
}
```

Hints are optional and only affect the dashboard. Possible widgets: `slider`, `toggle`, `select`,
`readout`, `button`, `json`. Unknown hints are ignored.

## 2. Who may run an action: `access` and confirmation (done)

Implemented as specified in `PROTOCOL.md` section 3.1. Every action has an optional `access` field,
enforced by the hub:

| `access` | From MCP (AI agents) | From the dashboard (a signed-in person) |
|---|---|---|
| `"normal"` (default) | allowed | allowed |
| `"explicit"` | only with `confirm: true` in the call, which the model may only set when the user explicitly asked for exactly this change | allowed (asks only where the device sets `confirm`) |
| `"dashboard"` | **refused** with a clear message | allowed |
| `"none"` | refused | refused (device-internal or physical only; listed for information) |

Plus `"confirm": true`: the dashboard asks before running it.

Example, hard limits on the power supply (as in the `sim_psu` driver):

- `set_output` is `normal`: Claude sets voltage and current freely **within** the limits.
- `set_limits` is `explicit`: Claude can change the limits, but only as a separate, deliberate
  call when the user asked for it. The audit log marks it (`call+confirm`).
- `reset_protection` (after a short circuit) and `release_stop` are the device's choice: `dashboard`
  (a person checks the setup first) or, where nothing else releases them on the way, `explicit`
  (`docs/traits/README.md`, `power_output/1`). Neither ever switches the output on.
- The ESP32 stores the limits in its flash (NVS) and refuses every setpoint above them, whatever
  the source: benchlink, the front panel, a sequence. It reports the refusal as a `warning` event.
- For extra safety, the firmware can additionally require a physical confirmation, e.g. a button
  on the ESP32, before accepting new limits. benchlink does not need to know about that.

Read-only mode stays as it is: it refuses everything marked `mutating`, except `emergency_stop`.
`emergency_stop` is never protected.

## 3. Telemetry: continuous measurements and curves (done, first version)

Implemented as in `PROTOCOL.md` section 3.10, with these choices: one stored row per device per
`telemetry_interval_s` (5 s, samples batched in it), full resolution for 24 h, dashboard charts
updated every 5 s by polling only the new samples (no WebSocket to the browser yet). Still open,
parked for now (the first version is enough so far): per-minute aggregates for longer history, live
push to the browser. The original sketch:

New message type, device → hub, only sent after the hub's `welcome` lists
`"features": ["telemetry"]`:

```json
{"type": "telemetry", "t": 1765862400.125, "values": {"out1.v": 12.003, "out1.i": 0.412, "out1.p": 4.945}}
```

- The manifest declares the channels: `"telemetry": [{"name": "out1.v", "unit": "V"}, ...]`.
  Undeclared channels are stored anyway and shown without a unit.
- Rate: up to about 10 messages/s per device; the hub may ask for less in `welcome`
  (`telemetry_max_hz`). Fast data (kHz and above) is not telemetry: it belongs in a recorded
  buffer read by an action, like a scope waveform.
- Storage: the device's Durable Object (SQLite). Full resolution for a recent window (e.g.
  24 h), min/max/mean aggregates per minute for longer (e.g. 30 days). Limits are configurable.
- MCP: `get_telemetry(device_id, channels?, since?, until?, max_points=100)` returns the same
  compact format as `get_waveform` (`t0`, step or buckets with min/max).
- Dashboard: live values on the device card; charts on the device page, updated live through a
  WebSocket or server-sent events from the Durable Object to the browser.

## 4. Events (levels and `get_events` done)

`event` messages are stored, with an optional `"level": "info" | "warning" | "alarm"`. Done: shown
on the device card and page, warnings and alarms as a banner until dismissed (e.g. `app_crashed` from
the Android app); MCP tool `get_events(device_id?, since?, level?)` so Claude can react ("the supply
hit its current limit at 14:02").

- Later, optional: notifications for alarms (e-mail, push).

## 5. Sequences

Sequences run **on the device** (power supply: on the ESP32). benchlink only:

- passes the sequence JSON to `load_sequence` / `run_sequence`. The format is whatever the
  device's `input_schema` says, so firmware can grow new step types without hub changes;
- shows progress from `get_sequence_status` or events;
- stops it: `emergency_stop` must also abort a running sequence (firmware rule), and
  `stop_sequence` stops it normally.

A sequence format for the power supply might look like this (a sketch, the firmware decides):

```json
{"steps": [
  {"set": {"voltage_v": 0, "current_a": 1.0, "enabled": true}},
  {"ramp": {"voltage_v": 12, "duration_s": 6}},
  {"hold": {"duration_s": 5}, "abort_if": {"current_a_gt": 2.0}},
  {"set": {"enabled": false}}
], "repeat": 1}
```

A hub-side sequencer for devices that cannot run sequences themselves (calling actions step by
step, with alarms in the Durable Object) is possible later. It is not a substitute for device-side
limits.

## 6. ESP32 + Riden RD6024 power supply

**Moved to its own repository.** The owner builds the power supply's firmware as a separate project:
the ESP32 gets its own web interface with advanced controls of the supply (battery charging profiles
and more), and the benchlink connection is one part of it, built on the firmware library
(`firmware/`) or speaking protocol v1 directly. This repository keeps the library, the protocol, the
simulator `sim_psu` and the dashboard side (power panels, telemetry, limits). The notes below stay as
the benchlink side's expectations of that firmware.

- The ESP32 talks to the RD6024 over its serial port. The RD60xx series is controlled with
  Modbus RTU over the TTL serial / Wi-Fi-module port, as far as known; **to verify** on the
  device (register map, baud rate, wiring).
- It connects **directly** to benchlink with protocol v1: WebSocket to
  `wss://<host>/device/connect?device_id=<id>`, key in `hello` if the WebSocket library cannot
  set headers. No PC agent needed.
- Manifest: `kind: "power_supply"`, traits `power_output/1`, `telemetry/1`, `limits/1`,
  `sequencer/1`, plus any custom actions.
- Firmware rules: hard limits in NVS, enforced on every setpoint; configurable safe state on
  connection loss (e.g. output off after N seconds without the hub, or keep running a sequence);
  `emergency_stop` = output off and sequence aborted; keep responses under 48 KiB so chunking is
  never needed.
- A simulator for it should come first, so the hub and dashboard side can be built and tested
  before the hardware exists: done, the agent driver `sim_psu` (hard limits, short-circuit
  protection, telemetry, access levels). The firmware can copy its manifest.

## 6b. Pairing, gateways and simpler access (done)

docs/DEVICE_MODEL.md: devices pair with a one-time link instead of a configuration file; the app is
one device, and instruments behind a phone or PC are their own devices with it as gateway;
Bluetooth without a list of allowed devices; what the phone did is listed on the phone; AI agents
get *Free / Ask first / No* per category, or once for a whole instrument; STOP only where there are
outputs. Still open:

- measurements on the phone follow the choice of the sensors they use (now a choice of their own);
- more instruments recognised by themselves (level 3 in section 2 there), and devices that speak
  benchlink through a phone (level 4).

## 6a. Ways to connect devices: SDK and Android agent

Three ways, all speaking protocol v1 (details in `DEVICE_SDK.md` and `ANDROID_AGENT.md`):

- **Bridge agent** (done): the Python agent on a PC, container or Raspberry Pi, for instruments on
  the LAN, USB or serial.
- **Android agent** (done): an APK installed over ADB on instruments that run Android, such as
  the Rigol MHO900 (verified on the MHO934), and the same app on phones used as cameras. Instrument
  knowledge in profiles and modules; nothing else on the instrument is changed, and uninstalling
  removes it completely.
- **Firmware library** (done, not yet run on a real board): an ESP32 library with a portable,
  PC-testable core, for self-built devices. The RD60xx power supply firmware lives in its own
  repository (section 6).

A **device test tool** checks any device against the protocol without a hub account, and runs in
CI against all three.

## 7. More devices

Multimeter, data logger, electronic load, custom test rigs: each either a driver in the Python
agent (instruments on the LAN, SCPI or other protocols) or its own firmware speaking protocol v1.
They pick the traits that fit (`telemetry/1` covers most loggers and meters) and add free actions
for everything else. `can-lab` (CAN tool on the Franke FM850) can move here the same way.

## 7a. Cameras (`camera/1`)

So Claude can look at things while it works, e.g. what a screen shows after each change while it
debugs. A camera is a device whose `capture` returns a picture (`docs/traits/README.md`).

- Done: the convention, the picture mode (only on request / free / off, set per camera in the
  dashboard; generally: the owner sets the access level of any action within the device's
  `access_min`), the camera view on the device page, and the `camera` driver of the Python agent
  (webcams on Windows, Linux and macOS via ffmpeg, Raspberry Pi cameras, any command, simulated).
- Done: the camera driver in the Android app, so an old phone becomes a camera (Android 5 and
  later; the same app as on the scope, with a Camera section that appears only for camera devices:
  permission, which camera, rotation, a test picture).
- Not planned for now: a camera module in the ESP32 library (ESP32-CAM, ESP32-S3 camera boards);
  a phone with the app does the same. The library already sends large pictures in chunks, should it
  come later.
- Maybe: a light (phone flash, LED), zoom and focus where a camera has them (`set_light` is in
  the convention already).

## 7b. A phone's light, sensors and microphone

- Done: the camera's light where a phone has a flash LED (`set_light`, `capture(light)`; camera/1).
- Done: the `sensors` driver in the Android app: tilt (with a zero you set), compass heading,
  vibration, rotation, light, air pressure, battery as telemetry; recordings of a movement at up to
  200 samples/s, or what the phone's sensors give (`record`, `record_start`/`record_stop`); watches that report an event when a value
  leaves a range; the position (opt-in, access `explicit`). The dashboard's **level** panel shows any
  device with `tilt.pitch`/`tilt.roll`. A simulated version (`sim_sensors`) runs in the PC agent.
- Done: live values in the dashboard. While a device page or a bench panel shows a device's values,
  the hub asks the device for 4 samples a second and pushes each one to the page (PROTOCOL.md
  section 3.12; the PC agent and the Android app; the ESP32 library keeps its rate for now).
- Done: the microphone (`microphone` driver in the app, trait `audio/1`): recordings as WAV audio
  content for Claude with a summary (tones, levels, the loudest frequency over time) and a
  spectrogram, with the same access levels as a camera picture; the sound level as optional
  telemetry. A simulated one (`sim_microphone`) runs in the PC agent.
- Done: a tablet mode for benches (full screen, the screen kept on, bigger values; `?tablet=1` opens
  it), CSV export of telemetry (device page, *Values*) and of every series in a result (recordings,
  waveforms, the microphone's summary).
- Done: USB serial over OTG (`serial` driver in the app): CDC-ACM, CP210x, CH340/CH341 and FTDI
  adapters, SCPI or plain lines.
- Done: **one phone, one device** (`phone` driver in the app): the camera, sensors and microphone
  are features of the same device, chosen with checkboxes when the device is added; the dashboard
  shows what the phone offers, and the app only the permission buttons it needs (on the scope: none).
  A USB serial instrument at the phone stays a device of its own.
- Done: access per category (`actions[].category`: camera, microphone, sensors, location): one
  setting in the dashboard for all actions of a category, within what each allows.
- Done: the app's own screen in tabs (Dashboard, Phone, Log, Settings; a rail on the scope), the
  Dashboard tab kept for the web dashboard later. What a phone shares is switched in the app (each
  sensor on its own, nothing by default), with the values as sent; USB instruments and their
  settings in the Phone tab.
- Done: connecting with a link from the dashboard (and its QR code for the phone's camera): the
  app opens, asks, and adds the device; the configuration file stays as a backup.
- Done: removing a single device in the app's Settings (after asking); the others run on.
- Done: the app follows the phone's dark mode; Settings in sections with a page per device.
- Started: **the dashboard inside the Android app**, much as the Home Assistant app wraps its web
  dashboard. The first tab on a phone shows it, with login inside, pairing links and files handled
  by the app. The web dashboard stays usable as it is, and as a PWA for anyone who does not want the
  app, and on iPhones. Next: what only an installed app can do (see the ideas discussed with the
  owner, December 2026).
- Next, agreed with the owner (December 2026): an old phone as a device Claude uses, not a remote
  control at the bench. In this order, one pull request each:
  1. **Watching a display** with the phone's camera: `capture` with `crop`, `focus_m`,
     `exposure_ev` and a series (`count`, `interval_s`); `wait_for_change` answers when the watched
     area changes. No text recognition on the phone: Claude reads the pictures (better than
     on-device OCR, and no Google services needed).
  2. **The headset jack**: a tone generator (sine, square, triangle, noise; sweep) and, with the
     microphone input, a frequency response of an audio circuit.
  3. **Bluetooth for Claude**: Bluetooth LE (scan, connect, services, read, write, subscribe) and
     classic serial (SPP), with any device in range once Bluetooth is switched on in the app (at
     first only with devices allowed in the app; the list went with docs/DEVICE_MODEL.md); tested
     against an ESP32.
  4. **USBTMC instruments** at the phone's USB port (SCPI over USB), as USB serial ones are.
  5. A current Android (14) next to Android 6 and 7.1 in the emulator checks: older versions stay
     supported (an old phone is the typical benchlink phone), newer ones are tested too (free on
     GitHub's runners for a public repository).
- Started, agreed with the owner (December 2026): **measurements on the phone**, inspired by
  phyphox ([docs/MEASURE.md](MEASURE.md)). Claude describes a pipeline of steps and formulas, or
  picks a preset; the phone measures at its sensors' full rate and returns numbers, with
  `measure_status` showing what a long one found so far. First: the engine, its steps and formulas,
  and presets (stopwatches, drop height, pitch, vibration, pendulum, spring, elevator, rotation by
  sound, by camera and flashlight, stroboscope, LED blinking). Next, after testing on a phone:
  more steps and inputs (the proximity sensor, a colour or a position in the camera's area),
  perhaps a step running a script for complex setups; the engine takes new kinds of steps by name.
- In progress (owner, December 2026): what the first field tests asked for, on any phone and with what
  its hardware offers. Built: the hardware report (`get_hardware`), motion sensors at the phone's fastest
  rate, **session recordings** ([docs/SESSIONS.md](SESSIONS.md)), and **picture series** of a display over hours,
  read as contact sheets, and long exposures of minutes to hours ([docs/SERIES.md](SERIES.md)); the camera by hand (exposure time, ISO, focus,
  white balance; later maybe RAW); the frequency of a flickering light (`measure_flicker`); recordings
  in stereo (`channels: 2`) where a phone gives an app two microphones; **video clips**, high-speed where
  a phone gives it to apps, read frame by frame (`clip_record`); the signal strength of one Bluetooth LE
  device or the Wi-Fi over time (`signal_strength`, or in a session with the position). Next: testing
  all of it on phones.
- Later, not needed now (owner, December 2026):
  - **Notifications**, opt-in per kind of event and none by default: not for a device going
    offline or a power supply's protection tripping on the bench, which happen in everyday use.
    Native push in the app; Web Push for the browser could come too.

## 8. Dashboard

Ideas, roughly in order:

1. ~~**Device cards** on the start page~~ (done: state, model, last screenshot, emergency stop,
   live telemetry values, newest warning or alarm).
2. ~~**Measurement history**~~ (done: last 100 results of reading actions per device, in the
   device's Durable Object).
3. ~~**Audit log filters**~~ (done: Activity page with device, caller, errors only).
4. ~~UI hints~~ (done: groups, sliders, toggles, units, readouts) and a telemetry panel.
   **Panels per trait** on the device page (power output, limits, sequence, telemetry charts),
   generic forms for everything else, grouped by `ui.group`.
5. ~~**Live updates**~~ (done: one WebSocket per device on a bench or device page brings its state
   when it changes and its values as they come, PROTOCOL.md section 3.12; polling only without it).
6. **Panels** (done, first types): reusable controls built from what a device declares, in
   `worker/src/panels.ts`. Each panel type says which devices it fits (traits, actions, UI hints)
   and draws itself for one device. Actions apply directly (switch, slider, knob, Enter); the
   dashboard asks first only for actions marked `confirm`. Same queue, read-only mode and audit log
   as the AI agents' calls.
   - done: `power_output/1` (on/off switch, voltage and current setpoints as slider or knob with
     -/+ and mouse wheel, measured values, CV/CC, hard-limit marker, protection reset);
   - done, for benches: picture (screen or camera, with auto refresh), live values (telemetry
     readouts), single action (any action as a small form or one button);
   - done, single elements for benches: a power supply's switch, each setpoint as a slider or as
     a knob (separate library entries), and any telemetry channel as one big value. All elements of
     one supply share one state on the page (one `get_status`, one poll);
   - done: single controls for any device, built from what it declares (a switch, slider or knob for
     one argument of one action, one per relay where the action asks which; the hint `channel` names
     its current value), and a telemetry channel as a chart. `sim_relay` in the PC agent shows it;
   - later: the device page's screen as a panel.
7. **Bench view** (done, first version): a page you arrange yourself, like sitting at a lab bench:
   e.g. the camera picture in the middle, the power supply's panel next to it, the scope's controls
   on the other side. Code: `worker/src/benches.ts`, table `benches` (`migrations/0002_benches.sql`).
   - A bench is a 12-column grid of panels chosen from any devices. Benches are shared by everyone
     who may use the dashboard, like the devices; several benches, e.g. one per project.
   - Edit mode: add panels from a picker, drag to move, drag the corner or the arrow buttons to
     resize, remove; nothing overlaps (a moved tile pushes the others down). Saved on every change.
   - One emergency stop for every device on the bench (the header's stops all devices).
   - New panel types appear in the picker automatically. On narrow screens the panels stack.
   - Library (done): in edit mode a panel beside the bench lists every element of every device as
     a card with a preview (the last screenshot, or a small drawing); drag a card onto the bench or
     click it. Elements may be added more than once.
   - Frames (done): labelled rectangles around elements that belong together; moving a frame moves
     the elements inside it.
   - Phones (done for benches): one column in reading order, frames as headings, small elements
     two per row.
   - Later: a bench as the start page, sharing a bench
     read-only.
8. **Frontend app** (done): the dashboard moved from server-rendered pages with inline scripts
   to a TypeScript app (`worker/app`: Preact, built with Vite into `worker/public/app`, served by
   the same Worker under `/app` to logged-in users) on top of the JSON API. Phone first: bottom
   navigation, STOP ALL always in reach, responsive from phone to wide screen.
   - done: shell, Devices (cards with
     live values, last picture, newest warning, stop button), Activity (requests and events,
     filters), Benches (list, create);
   - done: the device page (picture with camera modes, controls from the shared panel library,
     live values and charts, actions, SCPI console, measurement history, recent requests); the
     benchlink icon (favicon, home-screen icon, web app manifest), the logo leads home;
   - done: the bench in the app (view and editor: library with previews as a sheet on phones and a
     side panel on wide screens, tap or drag to add, move and resize, frames that carry their
     elements, STOP bench, reading order on phones);
   - done: device management in the app (pair a device, or add one with a key for own firmware; new
     key, revoke, read-only, what AI agents may use, delete);
   - done: `/` opens the app (sign-in page in the app's look, account menu with the MCP address
     and log out); the server-rendered pages are gone (their addresses lead into the app);
   - done (polish): Activity with quick filters (everyone, AI agents, dashboard, errors) and identical
     requests in a row folded into one line, "Show more"; the device page's jump bar; on/off
     channels shown as ON/OFF (also in charts, as steps); charts start at the first sample and are
     easier to read; a notice while benchlink cannot be reached; long texts wrap on phones;
   - done: **remote screen** (docs/PROTOCOL.md section 3.11): a device's own screen, live and
     operated by tapping, e.g. the MHO900's web control (H.264, decoded in the browser with
     WebCodecs); opt-in in the agent, dashboard only, one viewer, audited, 30-minute sessions,
     watch only on read-only devices. The Python agent and the Android app on the scope relay it;
   - next: the panel library (`worker/src/panels.ts`, plain JavaScript shared with the earlier
     pages) as TypeScript components of the app.

## Also on the list

- **Previews** (Cloudflare Worker Previews) with a separate D1/KV and Cloudflare Access as the
  login, for trying features before they reach production.
- **Open-source readiness** (licence, contributing guide, generic example configs, device list):
  later, once the owner has chosen a licence.

## Open questions

- Exact power-supply trait fields once the firmware exists.
- How long to keep telemetry and measurement history (Durable Object storage limits, cost).
- Whether limits set in the firmware should also be mirrored in the hub as a second check.
- Notifications for alarms: which channel, if any.
