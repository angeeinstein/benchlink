# benchlink for Android instruments and phones

The benchlink agent as an Android app, for instruments that run Android themselves (for example the
Rigol MHO900 oscilloscopes), and for phones used as a bench camera. Installed once (over ADB on an
instrument, like any downloaded app on a phone), it connects the instrument or phone to your
benchlink hub without a PC. One app for all of them: the
configuration decides what it runs. Design and limits: [`docs/ANDROID_AGENT.md`](../docs/ANDROID_AGENT.md).

It is an ordinary app: no root, nothing changed on the instrument's system, and `adb uninstall`
removes it with all its settings. On an instrument it relays SCPI and, where switched on, the remote
screen and `upload_arb`; on a phone it takes pictures. Nothing else of the device is reachable
through it.

**Drivers:** `rigol_mho` (the MHO900 actions of the Python driver: `screenshot`, `get_waveform`,
`measure`, `get_settings`, `run`/`stop`/`single`, `emergency_stop`, raw `scpi`; tested against the
Python driver for identical results) and `scpi_raw` (any SCPI instrument: raw `scpi`, `identify`,
configured emergency-stop commands), `phone` (a phone's camera, sensors and microphone as one device,
see below) and `serial` (an instrument at the phone's USB port).

**The app's screen** (docs/DEVICE_MODEL.md section 6): tabs at the bottom (on a wide screen such as
the scope, at the side). On a phone: *This phone* (what it shares, as tiles: a tile's switch decides
whether benchlink may use the feature at all, it shows the value as sent and Android's permission,
which a tap asks for; Camera, Tilt and motion, Bluetooth and Sound output open their own page),
*Instruments* (USB instruments at the phone), *Activity* (what benchlink did on this phone and who
asked for it, an AI agent or the dashboard: the last 24 hours, at most 200 entries; older ones are in
the dashboard's Activity page) and *Dashboard* (the web dashboard itself, see below). While an AI
agent uses the camera, the microphone or the position, a line under the top bar says so.
While anything records sound, films or takes pictures, the app's notification says so too, with a
*Stop* button that ends it (also a session or a picture series; what the phone switches or plays, its
connections and instruments go on).
On an instrument such as the scope: its status (this app's devices, a button to the browser, one
STOP) and *Activity*. The top bar has the connection chip (a tap pauses benchlink here, or resumes it), *STOP* for
this app's devices and the gear for *Settings*: the connection with *Run in the background*, battery
and notifications; this app's devices (each opens its page with its state, newest log lines and
*Remove*), pairing and importing; the dashboard; the app's version and its *Log*. The app follows the phone's dark mode, as the dashboard does.

**The dashboard in the app** (phones whose Android System WebView is version 94 or later, i.e.
any phone with updates since 2021): the first tab shows the web dashboard, as the Home Assistant app
shows its own.
- You sign in once with GitHub inside the app; the login stays as in a browser.
- Back goes to the page before, and tapping the tab again opens the dashboard's start page.
- Pairing links from it (Add device → Phone, tablet, scope or PC) open the app's own question at once.
- Files it offers (CSV) are saved where you choose.
- Other websites open in the browser.
- Settings → Dashboard → *Dashboard in the app* turns it off; the tab then has a button to the browser.
  Phones with an older WebView and instruments keep that button.

**A phone** (Android 5 or later) is one device with `driver = "phone"` (paired: dashboard,
*+ Add device*, *Phone, tablet, scope or PC*). **What it shares is chosen in the app**, in *This phone*,
and nothing is shared until switched on there: the camera (pictures, and the flash light separately),
each sensor (tilt and motion, compass, light, air pressure, battery; with the value as last sent to
benchlink), the microphone and the position. A switch that needs Android's permission asks for it.
The phone then connects again with its new list, and the dashboard shows what it shares within
seconds. The configuration file only connects it:

```toml
[[device]]
id = "phone"
driver = "phone"
key = "..."
# [device.options.camera]   # the camera's options (below), e.g. width, height, quality
```

A configuration from before the app's switches that lists `features = [...]` is taken over once as
the switches' first state. `get_info` answers with one section per feature (`camera`, `sensors`,
`microphone`), and `emergency_stop` stops all of them at once (the light off, a recording stopped).
`get_hardware` tells what the hardware of those features can do on this phone, as Android reports it:
exposure, focus and frame rate ranges, RAW and high-speed video per camera, each sensor's fastest rate
and resolution, the microphones and their channels. `check_stereo` records a second per input to see
whether the phone gives an app two different channels. The app has no list of phones: limits and
choices come from the phone it runs on.

**USB instruments** (a power supply on a USB serial adapter, see *USB serial* below) are devices of
their own in benchlink, with this phone as their gateway (docs/DEVICE_MODEL.md section 2; the
dashboard shows them "via" the phone). Plug one in, allow it, and tap **Share with benchlink…** in
the *Instruments* tab: a name, a note on what it is (for AI agents, e.g. "Riden RD6024, Modbus
RTU"), for a serial adapter the baud rate and whether it speaks SCPI. The app adds it to benchlink
with the phone's own key (docs/PROTOCOL.md section 2.2), no step in the dashboard. The tab lists
the shared ones with a switch each, the adapter they use, their settings (baud rate, SCPI,
emergency stop commands) and **Stop sharing** (deletes it in benchlink). Deleting the phone in the
dashboard deletes its instruments too.

The older single-feature devices (`driver = "camera"`, `"sensors"`, `"microphone"`) still run from a
configuration that has them; a newly paired phone is one phone device instead.

**What AI agents may use:** the device page's *Manage* → *AI agents* has one choice each for the
camera (pictures and light), the microphone, the sensors, the position and whatever else the phone
shares: *Free* (the default), *Ask first* or *No*. A person in the dashboard may use everything.

`get_info` answers with one section per feature (`camera`, `sensors`, `microphone`), and
`emergency_stop` stops all of them at once (the light off, a recording stopped). A USB serial
instrument at the phone stays a device of its own: it is an instrument, not a part of the phone.
**Remote screen** (the scope's own screen in the dashboard, operated by tapping; docs/SETUP.md
section 10): add `remote_screen = true` to the device in the config. The app then relays the
screen stream and taps of the scope's web control (`ws://127.0.0.1:8080/ws/display`, port 80 as a fallback, and `/ws/control`
on the scope itself) when someone opens it in the dashboard, and nothing else of the web
interface. Off unless switched on.

**Arbitrary waveforms** for the generator: add `arb_upload = true` to the device in the config.
The action `upload_arb` then writes a list of numbers as a new file `benchlink_<name>.csv` into the
scope's `/data/UserData` (always 16384 points, readable for the scope's own app, never overwriting);
load it with the `scpi` tool (`load_with` in the result) and check the result with a screenshot: the
scope gives no success signal over SCPI (docs/RIGOL_MHO900.md). The app writes only for the scope it
runs on: with `arb_upload` the device's `host` must be `127.0.0.1`; for a scope elsewhere the PC
agent pushes the file with adb.

**Camera** (an old phone as a bench camera, Android 5 or later, trait `camera/1`): the phone's feature
`camera` (options in `[device.options.camera]`). `capture` takes one JPEG
with Android's camera API and `get_info` lists the phone's cameras, named by where they face:
`back`, `front`, `back2`, ... (with Android's id, the largest size and the focal length), and the
telephoto lenses behind them as `back_3x`, `back_5x`, ... (from Android 11 on; asked for directly
where the phone allows it, else by zoom; no high-speed video or `measure_flicker` with them). The
picture's pixels come upright (the app turns them; many phones only mark the turn in EXIF), so its
width and height in the result are as shown. A `capture` with only `width` or only `height` keeps the
default size's aspect ratio. Options:

```toml
[device.options.camera]   # [device.options] for the older driver = "camera"
device = "back"      # the camera to use by default (a name above or Android's id)
width = 1280         # largest size; the camera's nearest smaller size is used
height = 720
quality = 80         # JPEG, 1-100
warmup_s = 1.0       # preview frames first, so exposure and white balance settle
rotation = 0         # added to the camera's own orientation: 0, 90, 180, 270
```

The dashboard's camera view lists all cameras to choose from, and Claude may name one (`camera`).
The camera is opened only for a picture and closed right after.

- **The app's Camera section** (only when the configuration has a phone with a camera, so never on an
  instrument such as the scope): allow the camera, choose the default camera and the rotation
  (both win over the configuration), and take a test picture.
- **Permission:** Android asks once. Tap *Allow camera* in the app, or over ADB:
  `adb shell pm grant io.github.angeeinstein.benchlink android.permission.CAMERA`. Without it,
  `capture` answers with exactly this hint.
- **Android 11 and later** let an app use the camera from the background only if its service was
  started while the app was on the screen. After a reboot (and after allowing the camera), open the
  app once: it starts its service again (a few seconds offline), and from then on pictures work in
  the background. Android 5 to 10 have no such limit (before Android 6 the camera permission is
  granted when the app is installed). Other devices keep running either way.
- **Light:** on a phone with a flash LED (Android 6 and later), `capture` takes `light: true` to
  light one picture, and `set_light` switches the LED on or off as a torch; it stays on across
  pictures until switched off, and `emergency_stop` switches it off. In the dashboard: *with light*
  and *Light on* / *Light off* in the camera card.
- AI agents may take pictures freely unless you set the camera to *Ask first* or *No* (device page).
- **Watching a display** (an old phone on a stand in front of an instrument without an interface):
  - `capture` takes `crop` (only the display, taken at a higher resolution so the digits stay sharp),
    `focus_m` (a fixed focus, e.g. 0.15) and `exposure_ev` (e.g. -1 for a bright display).
  - By hand, on phones whose camera allows it: `exposure_ms`, `iso` and `white_balance` (in the
    dashboard: *By hand* in the camera card). 20 or 40 ms avoid stripes from lamps and displays that
    flicker with 50 Hz mains; a short time freezes a movement. The app asks each camera what it can do.
  - `measure_flicker` tells the frequency of a flickering light (PWM of an LED or a backlight, a lamp
    on the mains) from a few Hz to some 10 kHz: hold the camera close to the light, so that it fills
    the picture, and keep the phone still. Only on phones whose camera allows exposure by hand. Where
    it does not report how fast it reads its rows (a Galaxy S24 Ultra), calibrate it once: an LED on a
    function generator (1000 Hz, 50 % duty) fills the picture, then `measure_flicker` with `known_hz: 1000`.
  - With `count` and `interval_s` it returns up to 10 pictures in one answer.
  - `wait_for_change` watches the cropped area and answers only when it changes (a reading, an LED),
    with a picture of that moment: the phone compares small frames itself, Claude reads the picture.

Files written by app versions up to 0.1.154 (`benchlink_<name>.txt`, mode 0600, owned by the app)
cannot be loaded, and `adb shell` cannot remove them; remove them as root:
`adb root`, then `adb shell rm /data/UserData/benchlink_<name>.txt`.

**Sensors** (a phone as a spirit level, motion recorder and light/pressure meter, Android 5 or later):
the phone's feature `sensors`. Optionally `location = true` in `[device.options.sensors]` for the
position (GPS; the dashboard's checkbox *Position*).

- **Telemetry** (once a second): `tilt.pitch`, `tilt.roll`, `tilt.angle` (degrees, relative to the
  zero), `heading` (compass, 0 = north), `vibration` (RMS of the acceleration without gravity over the
  last second, m/s²), `rotation` (°/s), `light` (lx), `pressure` (hPa), `battery.level`,
  `battery.temp`, each where the phone has the sensor.
- **Level:** `zero` takes the current position as 0°, e.g. to align something parallel to a reference
  surface; `clear_zero` goes back to true level (the zero lasts until the app restarts). The
  dashboard shows a spirit level for it (device page, and benches: e.g. the phone on the part, the
  bench open on a tablet).
- **Recording a movement:** `record` (up to 20 s, returns when done) or `record_start` / `record_stop`
  (up to 120 s): pitch, roll, tilt, acceleration without gravity and rotation rate as fast as
  the phone's motion sensors go (`max_rate_hz` in `get_info`), averaged down to at most 2000 points by default, with min/max/mean. The result
  has `rate_hz` (asked for) and `rate_hz_actual` (what the phone delivered, lower if its sensor
  cannot go as fast) and the channels in `channels`, with their times in `t_s`. A `note` says when
  a `record_start` ran into its `max_s`. For example, Claude starts a recording, moves a motor
  through another device, and stops it.
- **Watches:** `set_watch` with a channel and a range (e.g. `tilt.angle` max 2) reports a warning event
  `out_of_range:<channel>` when the value leaves it (the dashboard's banner, `get_events` for Claude)
  and `in_range:<channel>` when it is back, which clears only that channel's warning. Any channel
  the phone has can be watched, also without an accelerometer (light, pressure, battery).
- **Position:** with `location = true`, `get_location` (latitude, longitude, accuracy). Free for
  AI agents unless you choose *Ask first* or *No* in the dashboard. The app asks for the permission (*Allow location*); on Android 11 and later, as for
  the camera, open the app once after a restart.
- Nothing is recorded or sent beyond these values; sensors are read only while the agent runs.

**Bluetooth** (Android 5 or later; the phone's feature `bluetooth`, switched on in the This phone tab):
AI agents and the dashboard can scan for Bluetooth devices in range and connect to any of them:
Bluetooth LE (services, read, write, notifications) and classic serial (SPP) as raw bytes
(docs/traits/README.md, `bluetooth/1`). There is no list of allowed devices: switching Bluetooth on
is the consent (docs/DEVICE_MODEL.md section 3).
- `signal_strength` measures the signal of one Bluetooth LE device, or of the Wi-Fi the phone is in, over
  up to two minutes; a session recording takes it along for longer (docs/SESSIONS.md).
- The Bluetooth page lists the connections open now, each with *Disconnect*; the Activity tab shows
  who connected. Pause and STOP disconnect everything.
- **Add as instrument…** (for a connected device, or one paired with the phone): a device used again
  and again becomes its own device in benchlink, behind this phone, as a USB instrument does. A
  classic device (an HC-05 module, a meter) becomes a serial instrument over Bluetooth
  (`driver = "serial"`, `bluetooth = "<address>"`: `send_line`, `query_line`, `read_lines`, and with
  SCPI on `scpi` and `identify`); a Bluetooth LE device a device of its own for that one address
  (`driver = "bluetooth"`, `address = "<address>"`: services, read, write, subscribe). The Instruments
  tab lists them with *Stop sharing*. Everything else stays a connection through the phone.
- Android 12+ asks for *Nearby devices*; Android 6 to 11 need the position permission for scanning.
- AI agents may use all of it freely unless you set Bluetooth to *Ask first* or *No* in the dashboard.
- Classic devices (an HC-05 module, an older meter) are paired in Android's Bluetooth settings first.

**Signal output** (the headset jack as a tone generator, Android 5 or later): the phone's feature
`generator`, switched on in the app (This phone, *Sound output*), never on by default.
- `play` (sine, square, triangle or noise; frequency, level, left/right/both; up to 10 minutes in
  the background), `sweep` (logarithmic or linear) and `stop`; `emergency_stop` stops it too.
- With the microphone shared as well, `frequency_response`: a tone at each frequency out of the jack
  while the jack's microphone input records, e.g. through a filter with a TRRS headset cable; it
  uses the microphone, so the choice for the microphone applies.
- The level is a share of full scale; the phone's media volume scales it. AC only, about 1 V at
  most: for audio circuits and a scope's input, not instead of a real generator.

**Session recordings** (docs/SESSIONS.md): the phone records its sensors, and its sound, its position and
the signal strength of one Bluetooth LE device or the Wi-Fi where asked, for up to an hour into files on the phone, also with the screen off. Start one in the app
(*This phone*, with a large *Mark this moment* button while it runs), in the dashboard or through an AI
agent; download the files in the dashboard (*Sessions*).

**Picture series** (docs/SERIES.md): the phone watches a display for hours with its camera, one picture
every so often or at every change, and keeps them; look at them as contact sheets in the dashboard
(*Picture series*) or let an AI agent read them. While one runs, the phone's page shows it with a
button to stop it.

**Video clips** (docs/SERIES.md): `clip_record` films a few seconds, at 120, 240 or more frames per
second on phones that give apps high-speed video, else at the camera's normal rates (often 30 or 60).
Look at the frames with their exact times in the same card, or download the video.

**Measurements** (the phone measures on its own, Android 5 or later; docs/MEASURE.md): offered
whenever the phone shares its sensors, microphone or camera, in their own category `measure`.
- `measure` (waits, up to 280 s) or `measure_start` with `measure_status` (what it found so far),
  `measure_result` and `measure_stop`; `measure_presets` lists ready ones (stopwatches by sound,
  shock or camera, drop height, pitch, vibration spectrum, pendulum, spring, elevator, rotation by
  sound or by camera and flashlight, stroboscope, LED blinking).
- A measurement is a pipeline of steps and formulas over the inputs, run at their full rate; it
  returns numbers and curves, never the sound or a picture. The flashlight may be on or blink in
  a measurement when the camera's light is shared; it is off afterwards.

**Microphone** (recordings Claude can listen to or read, Android 5 or later): the phone's feature
`microphone`; options in `[device.options.microphone]`: `sample_rate` (default 16000) and
`level = true` for the sound level as live values.

- `record_audio` (up to 30 s) returns the recording as a WAV file, a summary (level, the loudest
  frequencies, the level and loudest frequency over time, and the tones it found: start, end,
  frequency) and a spectrogram picture (docs/traits/README.md, `audio/1`). In the dashboard: the
  *Microphone* card records and plays it back.
- `channels = 2` records two microphones as left and right (*stereo* in the dashboard's card). Which
  of Android's inputs gives an app two different channels depends on the phone: the app listens to
  each for a moment and takes the first that does. The summary's `stereo` says whether they really
  differ, their levels and the delay between them; phones without a second channel for apps give the
  same sound twice. At 48 kHz up to 27 s per recording. Session recordings stay mono.
- AI agents may record freely unless you set the microphone to *Ask first* or *No* in the dashboard. Every recording is in the audit log (and in the history up to 2 MiB), and
  Android shows its microphone indicator while the app listens.
- The app asks for the permission (*Allow microphone*). Android 9 and later give a background app
  no sound (only silence) unless its service may use the microphone: as for the camera, open the app
  once after a restart (Android 11+). A recording of only silence says so.
- With `level = true`, the app listens for 0.1 s per sample (`sound.level`, `sound.peak` in dBFS,
  `sound.freq` in Hz); without it, the microphone is used only for `record_audio`.

**USBTMC instruments** (Rigol, Siglent, Keysight and others that offer SCPI over a plain USB cable;
on the phone's USB port through an OTG adapter): a device of its own, `driver = "usbtmc"`
(Instruments tab, *Share with benchlink…*). It offers the
same as a SCPI serial instrument: `scpi`, `identify` and `emergency_stop_commands`. Android asks
once whether benchlink may use the instrument (Instruments tab, *Allow USB device*); the Instruments tab has a
switch and the stop commands for it. `usb = "VID:PID"` picks one of several.

**USB serial** (an instrument, a microcontroller board or a logger on the phone's USB port, with a
USB serial adapter and an OTG cable, Android 5 or later): a device with `driver = "serial"`
(Instruments tab, *Share with benchlink…*); options `baud` (9600), `data_bits`,
`parity`, `stop_bits`, `usb` (`"VID:PID"` of the adapter; default the first one found), `scpi`
(default true) and `emergency_stop_commands`.

- Adapters: CDC-ACM (Arduino, ESP32-S2/S3/C3 native USB, many instruments), Silicon Labs CP210x,
  WCH CH340/CH341 and FTDI. Prolific PL2303 is not supported. The chip set-ups follow the published
  protocols but have not been tried with every adapter yet: if one does not work, say which.
- With `scpi = true`: the `scpi` action and `identify`, as for a LAN instrument. Always: `send_line`,
  `query_line` (a line out, the answer back; up to 25 s), `read_lines` (what the device prints by
  itself, up to 25 s) and `get_info`. Lines end with `\n`; answers may end with `\r\n`. Without
  `scpi`, every answer is a text line (no IEEE 488.2 blocks), also one that starts with `#`.
- `emergency_stop` sends `emergency_stop_commands` without waiting for what runs on the port: a
  running `read_lines` or query ends with an error. Before a command, what a device prints by itself
  is skipped for at most 0.1 s, so a device that prints without pause can still be told to stop.
- When the adapter is connected, Android asks whether benchlink may use it (or tap *Allow USB device*
  in the app); after that the device works in the background.

## Install and configure

**On a phone, by pairing** (the easiest way, docs/DEVICE_MODEL.md): in the dashboard, *Devices*,
*+ Add device*, *Phone, tablet, scope or PC*. The card shows a one-time pairing link (it works once, for
10 minutes) and its QR code. In the benchlink app, tap *Scan QR code* (first screen; later *Settings*, *Scan a pairing
code*). Scanning with the phone's own camera app, or opening the link on the phone, works too: its page
opens the benchlink app, or offers its download first. The app asks *Pair with benchlink?*, naming
the benchlink and suggesting this phone's name there, which can be changed. After *Pair* benchlink
creates the device and gives the app its key directly: no file, and the key is never shown. The app
is one device: pairing it again replaces its earlier phone device (what it shares carries over);
pairing with another benchlink starts anew. Without a camera: *Copy link* in the dashboard,
then *Paste a pairing link* in the app (first screen, or *Settings*).

Older connect links (a device key in the link) and configuration files from the dashboard are gone:
the app says to pair instead. On an instrument without a camera or browser, such as the scope, the
setup script below pairs from a PC.

**Removing a device from the app:** *Settings*, the device, *Remove* (the app asks first).
The other devices run on; what it shared and its settings in *This phone* are forgotten. The last
device removed leaves the app unconfigured until it is paired again. Its key stays valid in
benchlink: delete the device in the dashboard (or give it a new key) to revoke it.

The scope is set up from a computer, through ADB: over the network (on the MHO900 with ADB switched on
in its settings) or USB.

**The scope, by pairing** (no file): in the dashboard, *+ Add device*, *Phone, tablet, scope or PC*,
*The scope*, choose the computer's system and *Copy command*. Paste it into PowerShell or the Command
Prompt (Windows) or a terminal (Linux, macOS) on a computer in the scope's network. The command
downloads the current setup script and starts it with the pairing link; the script

1. offers to download ADB from Google if the computer has none (Windows, macOS, Linux on x86-64);
2. looks for the scope: it asks every address in the computer's own private networks (at most 254 of
   each; not in the VPN connections it recognizes) for `*IDN?` at port 5555, and the instruments at the USB port. It lists the Rigol
   scopes that answer and says if ADB is switched off on one. If it finds none, or not yours (another
   network, a guest network), type its address;
3. asks whether to switch on its remote screen and the waveform upload. They are set only there, at the
   scope, never from the dashboard;
4. installs the app, pairs the scope and hands its configuration (`rigol_mho` at `127.0.0.1:5555`) to
   the app. The scope is named after the model it answers to `*IDN?`, so an MHO934 becomes `mho934`.
   Without an answer the script says so and takes the name of the scope's Android instead.

Or download the script (step 3 below) and double-click `benchlink-android-setup.cmd`, or run
`sh benchlink-android-setup.sh`: it then asks for the pairing link too. Press Enter there to only install
or update the app.

With the scope's address the script asks nothing, for example for use in scripts of your own (ADB
port 55555 if none is given; `-n` or `-Name` for another name):

```bash
sh benchlink-android-setup.sh -s 192.0.2.10 --remote-screen --arb-upload "https://bench.example.com/device/connect/pair#..."
```

```bat
benchlink-android-setup.cmd -Serial 192.0.2.10 -RemoteScreen -ArbUpload "https://bench.example.com/device/connect/pair#..."
```

**The scope, with a configuration file** (for development and the emulator tests; pairing above is
the way for everyone else):

1. Write the app's `agent.toml` yourself: `[hub]` with benchlink's address and one `[[device]]`
   with its id and key (a key from *With a device key* in the dashboard), `driver = "rigol_mho"`,
   `host = "127.0.0.1"`, `port = 5555` (the scope's own SCPI port). In the app an empty `host`
   means the instrument itself. For another SCPI instrument use `driver = "scpi_raw"` with its
   address.
2. **One agent per device.** If the PC agent runs this device as well, stop it there (or give the
   app its own device in the dashboard): two agents with the same key keep replacing each other.
   The device's events show it as `connection_replaced` (a warning when the agents differ).
3. Download the setup script for your computer from the
   [android-latest release](https://github.com/angeeinstein/benchlink/releases/tag/android-latest):
   `benchlink-android-setup.sh` (Linux, macOS), or on Windows `benchlink-android-setup.cmd`
   **and** `benchlink-android-setup.ps1` into the same folder (the `.cmd` starts the PowerShell
   script without changing the execution policy). Replace old copies: when it downloads the app, the
   script also says if it is not the current one itself.
4. Run it with the instrument's address and the config file:

```bash
sh benchlink-android-setup.sh -s 192.0.2.10 benchlink-mho934.toml
```

```bat
benchlink-android-setup.cmd -Serial 192.0.2.10 benchlink-mho934.toml
```

(Or `powershell -ExecutionPolicy Bypass -File benchlink-android-setup.ps1 ...`: a default Windows
install does not run downloaded `.ps1` files directly.) The Windows script finds `adb.exe` on
`PATH` or in the usual places (an unzipped `platform-tools` in Downloads, `C:\platform-tools`, the
Android SDK, winget or scoop); otherwise pass `-AdbPath C:\path\to\platform-tools`.

The script downloads the app, installs it, hands over the configuration and shows the connection
state. On Android 12 and later it also switches battery optimization off for benchlink (as Android's
settings do under Apps, benchlink, Battery, Unrestricted): only then may Android start the app in the
background for the hand-over and by its watchdog (after the phone starts, it may anyway). Set up
without the script, switch it off there yourself, or open the app after handing over a configuration. The device card in the dashboard turns online. The app starts again by itself after a
reboot of the instrument.

Other commands (same `-s` / `-Serial`):

| sh | PowerShell | |
|---|---|---|
| `status` | `-Command status` | state and the last log lines |
| `stop` / `start` | `-Command stop` / `start` | stop stays in effect after a reboot, until `start` |
| `restart` | `-Command restart` | reconnect with the saved configuration |
| `uninstall` | `-Command uninstall` | remove the app and its settings |
| the config file again | the config file again | a new configuration (e.g. a new device key) |

Updates: run the script again without a config file; the app keeps its settings.

The configuration comes from pairing, either in the app or through ADB (the setup script; the app's
receiver accepts it only from the ADB shell, through a permission ordinary apps cannot get). It is
kept in the app's private storage. The script also takes a whole configuration file, for development
and the emulator tests.

If the app ever crashes, it notes why and shows it once in its own log at the next start; the
devices of the app also report it to the dashboard as a warning event `app_crashed` (with the
app's version, the Android version and the error), so it can be read without ADB.

The hub must be reached over `wss://` (plain `ws://` is refused, except to the instrument itself
for local tests).

## Updates

From the dashboard, without ADB: the device page of an instrument running the app has a card
**App update**. **Check for update** compares the installed version with the newest release;
**Install** has the instrument download it through your benchlink hub and open Android's installer
on its screen. Tap **Install** there, or in the **Remote screen** if it shows the installer (on the
MHO934 the update from 0.1.163 to 0.1.166 was confirmed by a tap on the scope itself; whether the
remote screen shows the installer is not checked, and not needed). On Android 10 and later an app in
the background may not open the installer itself: the phone shows the notification *benchlink update
ready* instead; tap it, then **Install**. The connection, and with it the remote
screen, drops while Android replaces the app; the app starts again by itself a few seconds later and
the device page shows the new version.

The app itself also looks: **Settings > App** shows whether a newer version is there (checked when
you open Settings, at most every few hours, or with **Check**). **Download** saves its APK as
`benchlink-<version>.apk` in the phone's **Downloads** folder and **Open** shows that folder; open
the file there to install it. The app installs nothing by itself. This also works before the phone is
paired (then straight from GitHub, whose certificate Android 7 and older may not know). Android 6 to 9 ask for the storage permission first.

- Only newer versions are offered (Android refuses lower version codes), only from this
  repository's `android-latest` release, and installing from the dashboard only (never through MCP). The app
  checks the download's size, SHA-256, package name and version; Android installs it only if it is
  signed with the same key as the installed app.
- Needs "unknown sources" allowed on the instrument (Android 7: one setting for all apps; the
  MHO934 has it on). On Android 8 and later, allow "Install unknown apps" for benchlink once.
- The setup script stays the way to install and the fallback for updates:
  `sh benchlink-android-setup.sh -s <address> -a benchlink-agent.apk <config>`.

## Build from source

JDK 17 and, for the app, the Android SDK (`ANDROID_HOME` or `android/local.properties` with
`sdk.dir=...`):

```bash
cd android
./gradlew :core:test                       # the core on the JVM (protocol, SCPI, config, link)
./gradlew :app:assembleDebug               # app/build/outputs/apk/debug/app-debug.apk
```

`:core` is plain Kotlin and also runs on a PC, with the same configuration file as the Python agent:

```bash
./gradlew :core:installDist
core/build/install/core/bin/core -c agent.toml check     # validate, print the manifests
core/build/install/core/bin/core -c agent.toml           # run
```

Tests in CI: the JVM tests, the core against the device test tool (`benchlink-agent conform`) and
the simulated scope, lint, and the app on Android 7.1 (the MHO900's version) and Android 6 (old phones)
emulators against a local Worker: install and configure with the setup script, actions, stop and start, reboot
(`e2e/android_check.py`).

## Releases and signing (maintainers)

Android installs an update only if it is signed with the same key as the installed app. CI signs
release builds with a key from the repository secrets. On a push to `main` that changed something
under `android/`, it publishes a new version `0.1.<run number>`:

- its own release `android-v0.1.<N>` (APK, setup scripts, `benchlink-agent.json`), never changed
  afterwards, with the changes under `android/` since the version before in its notes;
- the same files in `android-latest`, the moving pointer the docs link to and the app's self-update
  reads (its tag is moved to the new commit).

A push without app changes publishes nothing, so the dashboard offers no empty updates (changes to
Markdown files and tests do not count). Old
versions stay for reference; going back to one means uninstalling first (Android refuses a lower
version over a higher one) and installing it with the setup script. Without the secrets nothing is
published.

The repository owner creates the key once, on their own computer, and keeps a backup of it (with
a lost key, existing installs can only be updated after an uninstall). `keytool` comes with any
JDK (e.g. `winget install EclipseAdoptium.Temurin.21.JDK`; then **open a new terminal**, or call it
as `"C:\Program Files\Eclipse Adoptium\jdk-21*\bin\keytool.exe"`).

Linux, macOS:

```bash
keytool -genkeypair -v -keystore benchlink-release.jks -alias benchlink \
  -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=benchlink"
base64 -w0 benchlink-release.jks > benchlink-release.jks.b64     # macOS: base64 -i benchlink-release.jks
```

Windows (PowerShell):

```powershell
keytool -genkeypair -v -keystore benchlink-release.jks -alias benchlink -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=benchlink"
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$PWD\benchlink-release.jks")) | Set-Content -NoNewline benchlink-release.jks.b64
Get-Content benchlink-release.jks.b64 -Raw | Set-Clipboard      # ready to paste as the secret
```

Then in GitHub, **Settings > Secrets and variables > Actions > New repository secret**:

- `ANDROID_KEYSTORE_BASE64`: the content of `benchlink-release.jks.b64`
- `ANDROID_KEYSTORE_PASSWORD`: the password chosen in `keytool` (used for the key as well)

Never commit the key or put it anywhere else in the repository (`*.jks` and `*.keystore` are
ignored).

After adding the secrets no full CI run is needed: in **Actions**, open the last run on `main` and
re-run only the job **Publish the Android app (release android-v0.1.N and android-latest)**.
