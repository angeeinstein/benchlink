# Android agent

The benchlink agent as an Android app, for instruments that run Android themselves (for example the
Rigol MHO900 series), and for phones on the bench (the same app, `driver = "phone"`: camera, sensors
and microphone as one device).
Installed once (over ADB on an instrument), it connects the instrument or phone to benchlink without
a PC. This is the design (status at the end); `PROTOCOL.md` is the contract it implements and
`DEVICE_SDK.md` describes the other ways to connect devices.

## Goals and limits

- **One app, nothing else changed.** An ordinary app under `/data`: no root, no `adb root`, no
  device-owner or other special rights, no changes to `/system`, the boot files or the
  instrument's own app. `adb uninstall` removes it with all its settings. If it crashes or hangs,
  the instrument still starts and works as before.
  (Settings changed on the instrument over SCPI stay as they were set: that is normal operation.)
- **Generic.** Works on any Android instrument with a local SCPI interface. Instrument knowledge
  sits in profiles and modules, not in the app core.
- **SCPI, and the screen if switched on.** The app relays SCPI to the hosts it is configured for
  and, if the owner switches the remote screen on (docs/PROTOCOL.md section 3.11), the screen stream
  and taps of the instrument's own web control (on the MHO900 `ws://127.0.0.1:8080/ws/display` and
  `/ws/control`), for the dashboard only. One narrow file exception if the owner switches it on
  (`arb_upload = true`): `upload_arb` writes a list of numbers as a new `benchlink_<name>.csv` into
  `/data/UserData`, for the generator's arbitrary waveforms. Nothing else: no ADB, shell, other file
  access, the rest of the web interface or other services of the instrument are ever reachable
  through benchlink.
- **No user interface needed on the instrument.** Setup from a PC over ADB, updates from the
  dashboard; the state is visible in the benchlink dashboard. On a phone, or an instrument with a
  touchscreen, the app's own screen also imports the configuration file.

## Requirements on the instrument

- Android 5.0 (API 21) or newer; no Google services needed (instruments such as the MHO900 run
  Android 7.1; old phones used as cameras may run Android 5 or 6).
- ADB access (USB or network), as on the MHO900.
- A SCPI interface reachable from the instrument itself (typically TCP `127.0.0.1:5555`).
  To check on each new instrument type before relying on it.

## Architecture

```
:core  (plain Kotlin/JVM, unit-tested on a PC)
  protocol v1        messages, manifest, chunking, backoff, telemetry batching
  link               WebSocket session to the hub (OkHttp), reconnects, keepalive
  scpi               TCP SCPI client: queries, IEEE 488.2 binary blocks, timeouts
  profiles           declarative actions from JSON, argument checks
  modules            built-in code for what a profile cannot express (e.g. Rigol waveforms)
  screen relay       the remote screen (opt-in): the web control's screen stream and taps
  config             agent.toml (written by pairing or the setup script), read with tomlj
:app   (Android)
  AgentService       foreground service holding the links (one per device)
  BootReceiver       starts the service after boot and after an app update
  WatchdogJob        periodic job (every 15 min) that restarts the service if it is not running
  ConfigReceiver     receives settings and start/stop/status from ADB (protected, see below)
  MainActivity       the tabs, pairing links, start/stop and Pause, STOP
                     (optional on an instrument: nothing needs the touchscreen)
```

- Kotlin, `minSdk 21` (the MHO900 runs Android 7.1, API 25; old phones Android 5 or 6), no Google
  Play services. Libraries:
  OkHttp (WebSocket, TLS; its okio does Base64, which Android 7 lacks), kotlinx.serialization
  (JSON), kotlinx.coroutines and tomlj (TOML: the same `agent.toml` as the Python agent).
- `:core` has no Android dependencies, so the protocol, SCPI and profile code is tested on the JVM
  in CI, including against the simulated Rigol from the Python agent over real TCP.
- One link per configured device, as in the Python agent. A device can also be a SCPI instrument
  elsewhere on the LAN (the instrument as a bridge), but only hosts listed in the configuration
  are ever contacted.

## Devices: profiles and modules

Drivers in the app now: `rigol_mho`, `scpi_raw`, `serial`, and `phone`, which combines the drivers
`camera` (Android's camera API, `android/core/.../CameraDriver.kt` with the app's `PhoneCamera`; the
manifest matches the PC agent's camera driver, compared in a test), `sensors` and `microphone` into
one device (`PhoneDriver.kt`: the features' actions, traits, telemetry and events; one `get_info`
with a section per feature and one `emergency_stop` for all). The three still work on their own. The plan below for profiles still holds.

A **profile** describes an instrument family in JSON: how to recognise it (`*IDN?` pattern) and its
actions. Simple actions need no code:

```json
{
  "profile": "rigol_mho900",
  "match": { "idn": "^RIGOL TECHNOLOGIES,MHO9\\d\\d" },
  "manifest": { "vendor": "RIGOL", "model": "MHO900 series", "kind": "oscilloscope",
                "traits": ["screenshot/1", "waveform/1"] },
  "supports_scpi": true,
  "emergency_stop": [":SOURce1:OUTPut:STATe OFF", ":SOURce2:OUTPut:STATe OFF"],
  "actions": [
    { "name": "identify", "description": "Instrument identity (*IDN?)", "query": "*IDN?" },
    { "name": "screenshot", "description": "Current screen as PNG",
      "block": ":DISPlay:DATA? PNG", "result": { "image": "image/png" }, "timeout_s": 10 },
    { "name": "run", "description": "Start acquisition", "write": ":RUN", "mutating": true },
    { "name": "measure", "description": "One built-in measurement",
      "args": { "item": { "enum": ["VPP", "VMAX", "FREQUENCY"] }, "source": { "enum": ["CHAN1", "CHAN2"], "default": "CHAN1" } },
      "query": ":MEASure:ITEM? {item},{source}", "result": "number" },
    { "name": "get_waveform", "module": "rigol_waveform", "description": "..." }
  ]
}
```

- Action kinds: `query` (text, number or JSON result), `write`, `block` (binary data such as an
  image), `sequence` (several commands), and `module` for built-in code.
- **Modules** are for logic a list of commands cannot express. The first one is `rigol_waveform`:
  the same output as the Python `rigol_mho` driver (`summary`, `decimated`, `csv`, `spectrum`, `file`, RAW reads in
  windows, waiting for the trigger state).
- **Same names and results as the Python drivers**, so Claude sees the same device whichever agent
  runs it. The JVM tests compare both against the simulated scope.
- Planned: profiles ship inside the APK; more can be added through the configuration without a new
  app. (Today the MHO900 support is code, `rigol_mho`; profiles are not implemented yet.)
- Without a matching profile the app still offers raw `scpi`, `identify` and the configured
  emergency-stop commands, so any SCPI instrument works at a basic level.

## Setup without a touchscreen

A script for Windows (PowerShell) and Linux/macOS (shell) does everything over ADB:

1. `adb install -r benchlink-agent.apk`
2. Hand over the configuration: with a pairing link from the dashboard, the script pairs the scope
   from the computer (`POST /device/connect/pair`, docs/PROTOCOL.md section 2.1) and writes its
   configuration (`rigol_mho` at `127.0.0.1`; `--remote-screen` and `--arb-upload` switch those on);
   or a whole configuration file, for development and the emulator tests.
3. Start the app once (Android does not deliver the boot broadcast to an app that was never
   started).
4. Check the state (the app's status, or the device card in the dashboard).

The configuration is passed to a broadcast receiver that only the ADB shell may call (it requires
`android.permission.DUMP`, which the shell has and ordinary apps cannot get):

```
adb shell am broadcast -f 0x20 -n io.github.angeeinstein.benchlink/.app.ConfigReceiver --es config <base64 of agent.toml>
adb shell am broadcast -f 0x20 -n io.github.angeeinstein.benchlink/.app.ConfigReceiver --es command status|start|stop|restart
```

The app checks a configuration before saving it (a broken one is refused, the old one stays and is started again,
since the script installs the app first) and
answers in the broadcast result. The scripts are `android/scripts/benchlink-android-setup.sh` and
`.ps1`; how to use them: `android/README.md`.

Updates: from the dashboard (section Updates below), or the same script with the new APK (`adb install -r` keeps the settings). Removal:
`adb uninstall`.

## Signing and releases

Android only installs an update over an existing app if both are signed with the same key. CI
builds and tests the APK on every pull request; release builds are signed with a key kept as a
GitHub Actions secret, which the repository owner creates once (`android/README.md`, "Releases
and signing"). Releases are published like the single-file agent: every app version that changed
something under `android/` gets its own release `android-v0.1.<N>`, and `android-latest`, the
moving pointer, holds the newest APK, the setup scripts and `benchlink-agent.json` (version code and
name, SHA-256 and size of the APK).

**Checking a download:** the release job attests the APK and the setup scripts (GitHub's artifact
attestations: a record, signed through Sigstore, that the file was built by this repository's
workflow from a given commit). With the GitHub CLI:
`gh attestation verify benchlink-agent.apk -R angeeinstein/benchlink` prints the workflow run and
commit, or fails for a file that was not built there. Attestations need a public repository (or
GitHub Enterprise Cloud for a private one).

## Updates

The app's own Settings (App) compare the installed version with the same release and save its APK, after
the same checks as below, to the Downloads folder; the owner opens it there. That installs nothing by
itself. While the app is not paired the files come from the public GitHub release instead of the hub.

Two actions the app adds to each of its devices, both access `dashboard` (never MCP):
`app_update_check` (not mutating, so it works while the device is read-only) reads
`/device/connect/app-update/android.json` on its hub; `app_update` (mutating) also downloads
`/device/connect/app-update/android.apk` (both with the device's key; the Worker passes on only
these two files of the release in `ANDROID_RELEASE_URL`, because Android 7 lacks the root
certificates of GitHub's download servers). It checks size, SHA-256, package name and a version code
higher than the installed one, then hands the APK to Android's `PackageInstaller`, which asks on the
screen. After the update `MY_PACKAGE_REPLACED` starts the agent again (the boot receiver); the
watchdog job is scheduled again whenever the app starts. The emulator check in CI runs the whole
update, including the tap on Install.

## Tests

- **JVM (CI):** protocol, chunking, config parsing, profiles, the SCPI client and the Rigol module
  against the simulated scope; the test tool from `DEVICE_SDK.md` against the `:core` link.
- **Emulator (CI):** Android 7.1 like the MHO900; install and configure with the setup script,
  connect to a local Worker, actions against the simulated scope on the host, stop and start over
  ADB, a refused configuration, and coming back after a reboot (`e2e/android_check.py`).
- **On the instrument** (with the owner, in this order):
  1. read-only checks: Android version, whether SCPI answers on `127.0.0.1:5555` from the device;
  2. install, configure, start; device online in the dashboard;
  3. identify, screenshot, waveform, a measurement;
  4. emergency stop (generator outputs off);
  5. reboot the instrument: the agent comes back by itself;
  6. uninstall: nothing left behind.

## Risks to check on real instruments

- Whether the instrument's firmware delivers the boot broadcast and leaves a foreground service
  running (the watchdog job is the second way in).
- Whether the SCPI server accepts connections from `127.0.0.1` (it might only listen on the LAN
  interface).
- Older Android versions with stricter or looser background rules than expected.
- TLS: Android 7 and older may lack the newer root certificates that Cloudflare's certificates chain
  to. The app trusts the system's roots plus the current Let's Encrypt (ISRG Root X1, X2) and Google
  Trust Services (GTS Root R1, R3, R4) roots, which it bundles (public certificates): from Android 7
  through `network_security_config.xml`, before Android 7 (which ignores that file) by adding them to
  the connection in code (`Compat.kt`).

## Status and order

1. Done: `:core` with protocol, config, SCPI client, the link, the generic `scpi_raw` driver and
   `rigol_mho` (code, not a profile yet: the MHO900 actions and the waveform module, compared with
   the Python driver on the simulated scope: same results, same SCPI commands), tested on the JVM
   and against the device test tool; `:app` (service, boot, watchdog, config receiver, status
   screen); CI build, lint, emulator tests (Android 7.1 and 6); setup scripts; release job.
   The remote screen relay (opt-in, as in the Python agent); `upload_arb`; self-update from the
   dashboard; Import configuration… on the app's screen; the camera driver for phones; crash reports
   (`app_crashed`). Signed releases; installed and checked on the MHO934.
2. Next, when needed: JSON profiles for other instruments.
