# How devices join benchlink (the new model)

This page is the plan for how devices are added to benchlink, what a device is, and who may use
what. It replaces the configuration files for the benchlink app and the PC agent. The mockup on the
design canvas ("Redesign: pairing, phone as gateway") shows the app and the dashboard with these
decisions. Old test devices, keys and history do not need to be kept: where a step is simpler
without them, they are deleted.

## 1. Pairing instead of a configuration file

A device that can talk to the dashboard's user (the benchlink app, the PC agent) is **paired**:

1. In the dashboard: **Devices › + Add device › Phone, tablet, scope or PC**. benchlink makes a
   **pairing link** and shows it as a QR code. The link works once and for 10 minutes; its secret
   is 128 random bits, so it cannot be guessed. benchlink stores only its SHA-256 hash.
2. On the device: scan the code, or open or paste the link. The app asks
   "Pair with benchlink.example.com as galaxy-s24-ultra?" and the name can be changed there.
3. The device sends the link's secret and its name to benchlink (`POST /device/connect/pair`,
   docs/PROTOCOL.md section 2.1). benchlink creates the device and its key and answers with both.
   The key goes straight to the device: it is never shown in a link, a file or the dashboard.
4. The dashboard sees the pairing finish and shows the new device.

The link has the form `https://<benchlink>/device/connect/pair#<secret>`. The part after `#` is
never sent to a server by browsers. The page at that address (for a phone's camera app or
browser) hands the link to the benchlink app. Everything sits under `/device/connect`, which
Cloudflare Access already lets devices reach (docs/SETUP.md).

**What a device can do is never configured:** it tells benchlink itself when it connects (its
manifest). Pairing only gives it its identity and key.

- **The scope:** it has no camera and no usable browser. The setup script on a PC installs the
  app over ADB and hands it the pairing link (`setup-scope <scope address> <link>`). The same
  script switches on the scope's remote screen and waveform upload, which stay switches on the
  scope itself, never in the dashboard or for AI agents.
- **The PC agent:** its window gets **Pair…** (paste the link), the command line
  `benchlink-agent pair <link>`. Its `agent.toml` stays, but only as the PC's own settings file,
  written by the window; nothing is downloaded from the dashboard.
- **ESP32 and own firmware:** the ESP32 library pairs with the same link, or with a code of 8 digits
  and benchlink's address, entered in the device's own web page (`benchlink::pair`, docs/DEVICE_SDK.md).
  Firmware without such a page keeps the device key (dashboard: **With a device key**).

## 2. A device is one thing; a phone is a gateway for its instruments

- **The app is exactly one device: the phone (or tablet, or scope) it runs on.** There are no
  "devices inside the app" any more.
- **Instruments** plugged into the phone (USB serial, USBTMC) appear in the app's Instruments
  tab. **Share with benchlink…** makes one its own device in benchlink, created by the app
  itself (no dashboard step), shown as `rd6024 · via galaxy-s24-ultra`, with its own STOP,
  history, bench tiles and access. The phone is its gateway. The PC agent works the same way for
  the instruments it reaches (a scope by IP address, a webcam).
- What an instrument can do comes in levels; the app picks the highest that fits by itself:
  1. **Raw:** the connection itself (serial: send, read lines, query, bytes; Bluetooth LE: read,
     write, subscribe). With a name and a note on what it is (for example "Riden RD6024, Modbus
     RTU, 115200 baud"), which goes to the AI agent as the device's description.
  2. **SCPI:** it answers `*IDN?`: the standard SCPI actions and its model.
  3. **Known driver:** a model the app recognises (by `*IDN?`, USB id or Bluetooth service) gets
     proper actions and traits, so the dashboard shows its panels (for example the power supply
     panel with the knobs). Only for instruments actually in use.
  4. Later: a device that speaks benchlink itself (an ESP32 with the benchlink library over
     Bluetooth or serial); the gateway passes it through.

## 3. Bluetooth

- **One switch on the phone, no list of allowed devices.** With Bluetooth on, AI agents and the
  dashboard may look for devices in range and connect to any of them (an ESP32, a sensor, a
  module). Switching it on is the consent.
- The app shows what is connected right now, with **Disconnect**; Activity lists every
  connection and who made it; STOP disconnects all of them.
- **Add as instrument** is optional: only for a device used again and again, to give it its own
  device in benchlink (section 2). Everything else stays a connection through the phone and
  never clutters the dashboard.

## 4. Who may use what

1. **In the app: one switch per feature** (camera, microphone, sensors, position, sound output,
   Bluetooth). Off: benchlink cannot use it at all. This is the privacy decision, made at the
   device. Android's own permission is asked right next to the switch.
2. **In the dashboard: the person always has everything** that is switched on in the app.
3. **For AI agents** (any MCP client, not only Claude): per device and category one choice:
   **Free** (the default, also for camera and microphone), **Ask first**, **No**. An instrument
   has one choice as a whole, its raw SCPI included; *Ask first* there is for what changes it,
   reading stays free. **Read-only** stays beside it, for AI agents and the dashboard alike. There
   is no table of single actions; the dashboard names what the device itself keeps stricter.
4. Measurements have no switch of their own: they use the sensors that are on. Planned: they also
   follow those sensors' choice for AI agents (a measurement with the camera asks first if the
   camera does); until then the dashboard shows a choice of their own, *Measurements*.
5. Fixed today: the emergency stop always works; the app update and the remote screen only work
   from the dashboard (CLAUDE.md). Rules like these change when we decide to change them.

## 5. STOP and Pause

- **STOP** (red) means "switch the outputs off": only devices that can switch something get the
  button (a power supply, the phone's sound output and flash, a relay). benchlink tells this from
  the device's manifest (`"outputs": false` for one that switches nothing, PROTOCOL.md section 3.1).
  Sensor-only devices get none. **STOP ALL** stays in the dashboard and still reaches every device
  (it also ends recordings and measurements).
- **Pause** is the everyday "not now": tapping the connection chip in the app ends what runs
  (measurements, recordings, Bluetooth connections) and keeps benchlink off on the phone, for AI
  agents and the dashboard, until **Resume** (the same as Run in the background off).

## 6. The app

Four tabs: **This phone** (features as tiles: switch, live value, Android permission; a tap
opens details), **Instruments**, **Activity** (the last 24 hours, at most 200 entries, on the
phone only; older ones in the dashboard), **Dashboard** (the web dashboard without its own bars;
optional). Settings behind the gear: connection, Run in the background, battery, notifications,
dashboard tab, version, log, **Unpair this phone**. An "in use now" banner shows when an AI agent
uses the camera or microphone.

## 7. Order of the work

Each step is its own pull request:

1. Pairing in benchlink and the dashboard (this page, `POST /device/connect/pair`, the pairing
   page, Add device with the QR code). The key flow stays for everything that cannot pair yet.
2. Pairing in the app (*Scan QR code*, a `benchlink://pair` link, or *Paste a pairing link*) and the scope's setup
   script (it pairs from the PC with the link and hands the configuration over ADB).
3. The app's new layout (section 6): tabs This phone, Instruments and Dashboard, the features as
   tiles with their pages, Settings behind the gear (with the Log), STOP and Pause in the top bar.
4. Activity on the phone (what benchlink did there, the last 24 hours, "in use now"), Bluetooth
   without a list (section 3).
5. Instruments as their own devices behind a gateway (hub: a device's gateway; app: Share with
   benchlink; dashboard: devices grouped by gateway).
6. Pairing in the PC agent.
7. Access for AI agents simplified (section 4): free by default as far as the device allows, the
   dashboard has everything, *Free / Ask first / No* per category; then STOP only where there are
   outputs, and the old configuration files and device types removed (each its own pull request).
