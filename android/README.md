# benchlink for Android instruments

The benchlink agent as an Android app, for instruments that run Android themselves (for example the
Rigol MHO900 oscilloscopes). Installed once over ADB, it connects the instrument to your benchlink
hub without a PC. Design and limits: [`docs/ANDROID_AGENT.md`](../docs/ANDROID_AGENT.md).

It is an ordinary app: no root, nothing changed on the instrument's system, and `adb uninstall`
removes it with all its settings. It relays SCPI to the instrument (and nothing else).

**Drivers:** `rigol_mho` (the MHO900 actions of the Python driver: `screenshot`, `get_waveform`,
`measure`, `get_settings`, `run`/`stop`/`single`, `emergency_stop`, raw `scpi`; tested against the
Python driver for identical results) and `scpi_raw` (any SCPI instrument: raw `scpi`, `identify`,
configured emergency-stop commands).

**Remote screen** (the scope's own screen in the dashboard, operated by tapping; docs/SETUP.md
section 10): add `remote_screen = true` to the device in the config. The app then relays the
screen stream and taps of the scope's web control (`ws://127.0.0.1/ws/display` and `/ws/control`
on the scope itself) when someone opens it in the dashboard, and nothing else of the web
interface. Off unless switched on.

## Install and configure

You need ADB on your computer ([Android platform-tools](https://developer.android.com/tools/releases/platform-tools))
and ADB access to the instrument (USB, or over the network: on the MHO900 with ADB switched on in
its settings).

1. In the benchlink dashboard, add the instrument as a device (or give it a new key) and download
   its agent config with the device type **Rigol MHO900, benchlink app on the scope itself**
   (`driver = "rigol_mho"`, `host = "127.0.0.1"`, `port = 5555`: the scope's own SCPI port). For
   another SCPI instrument use `driver = "scpi_raw"` with its address.
2. Download the setup script for your computer from the
   [android-latest release](https://github.com/angeeinstein/benchlink/releases/tag/android-latest):
   `benchlink-android-setup.sh` (Linux, macOS) or `benchlink-android-setup.ps1` (Windows).
3. Run it with the instrument's address and the config file:

```bash
sh benchlink-android-setup.sh -s 192.0.2.10:5555 agent.toml
```

```powershell
.\benchlink-android-setup.ps1 -Serial 192.0.2.10:5555 agent.toml
```

The script downloads the app, installs it, hands over the configuration and shows the connection
state. The device card in the dashboard turns online. The app starts again by itself after a
reboot of the instrument.

Other commands (same `-s` / `-Serial`):

| sh | PowerShell | |
|---|---|---|
| `status` | `-Command status` | state and the last log lines |
| `stop` / `start` | `-Command stop` / `start` | stop stays in effect after a reboot, until `start` |
| `restart` | `-Command restart` | reconnect with the saved configuration |
| `uninstall` | `-Command uninstall` | remove the app and its settings |
| `agent.toml` again | `agent.toml` again | a new configuration (e.g. a new device key) |

Updates: run the script again without a config file; the app keeps its settings.

The configuration can only be handed over through ADB: the app accepts it only from the ADB shell
(its receiver requires a permission ordinary apps cannot get). It is kept in the app's private
storage. The app's own screen (in the instrument's app list) shows the state and the log, with
Start and Stop.

The hub must be reached over `wss://` (plain `ws://` is refused, except to the instrument itself
for local tests).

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
the simulated scope, lint, and the app on an Android 7.1 emulator (the MHO900's version) against a
local Worker: install and configure with the setup script, actions, stop and start, reboot
(`e2e/android_check.py`).

## Releases and signing (maintainers)

Android installs an update only if it is signed with the same key as the installed app. CI signs
release builds with a key from the repository secrets and publishes them on every push to `main`
as the `android-latest` release (APK and setup scripts). Without the secrets nothing is published.

The repository owner creates the key once, on their own computer, and keeps a backup of it (with
a lost key, existing installs can only be updated after an uninstall):

```bash
keytool -genkeypair -v -keystore benchlink-release.jks -alias benchlink \
  -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=benchlink"
base64 -w0 benchlink-release.jks > benchlink-release.jks.b64     # macOS: base64 -i benchlink-release.jks
```

Then in GitHub, **Settings > Secrets and variables > Actions > New repository secret**:

- `ANDROID_KEYSTORE_BASE64`: the content of `benchlink-release.jks.b64`
- `ANDROID_KEYSTORE_PASSWORD`: the password chosen in `keytool` (used for the key as well)

Never commit the key or put it anywhere else in the repository (`*.jks` and `*.keystore` are
ignored).
