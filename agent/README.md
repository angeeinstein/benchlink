# benchlink-agent

Connects lab instruments to the benchlink hub. One process, several devices, one outbound
WebSocket per device (protocol: [../docs/PROTOCOL.md](../docs/PROTOCOL.md)).

Pure Python ≥ 3.10, dependencies: `websockets` (+ `tomli` on 3.10). No compiled extensions, so it
also runs in Termux on Android.

## Single file with a window

The easiest way to run the agent: one file, no installation besides Python.

1. Install Python 3.10 or newer. On Windows use the installer from python.org: it includes Tk
   (the window toolkit) and opens `.pyzw` files with a double-click.
2. Download
   [`benchlink-agent.pyzw`](https://github.com/angeeinstein/benchlink/releases/download/agent-latest/benchlink-agent.pyzw)
   (release `agent-latest`, the newest version; every version that changed the agent also has its
   own release `agent-v0.1.<N>` with its changes, and reports that version to the hub).
3. Double-click it. If Windows does not know the file type: `pyw benchlink-agent.pyzw`.

To check that a download was built by this repository's GitHub Actions workflow (and from which
commit): `gh attestation verify benchlink-agent.pyzw -R angeeinstein/benchlink` (GitHub CLI).

In the window:

- **Pair…**: the easiest start (docs/DEVICE_MODEL.md). In the dashboard, *Devices*, *+ Add device*,
  *Phone, tablet, scope or PC*: copy the pairing link (it works once, for 10 minutes), click
  **Pair…** here and paste it. This PC becomes a device of its own in benchlink (driver
  `computer`) with its key, written straight into the config file; no key is shown or copied.
  Its instruments then are devices of their own *behind* this PC: **Add device**, choose the
  driver and its settings (the scope's address), then **Add to benchlink**: benchlink gives it its
  own id and key with this PC's key. **Remove** deletes such an instrument in benchlink too.
  Pairing again with the same benchlink keeps the instruments and moves them to the new identity;
  with another benchlink the old file is kept as `agent.toml.bak`.
- **Hub**: the URL of your benchlink (`wss://...`).
- **Devices**: one per instrument. **Add to benchlink** gives it its id and key (above); a device
  with a key of its own (dashboard: *With a device key*) can also be entered by hand. Pick the driver; for a scope enter its IP address, or tick
  **Use the built-in simulated scope** to test without hardware (no second program needed). The
  simulated power supply (`sim_psu`) needs no instrument at all. **Remote screen in the
  dashboard** relays the scope's own screen (its web control: only the screen stream and taps) to
  the dashboard's **Remote screen** page; the simulated scope has a stand-in for it.
- **Test instrument** asks the selected instrument for its identity (read-only, without the hub).
- **Start agent** connects all enabled devices; the list shows each one's state (connected, or
  why not, e.g. "key rejected"). Tick **Start the agent when this window opens** for everyday use.

The settings are saved as a normal `agent.toml`, by default in `%APPDATA%\benchlink\` (Windows) or
`~/.config/benchlink/` (Linux). **Open…** loads an existing `agent.toml`. Keys can be stored in the
file, read from an environment variable or from a key file. Variables set in one PowerShell window
are not visible to a double-clicked program, so for the window store the key itself or use a key
file. The file holds the keys in plain text: keep it private.

The same file is also the command-line agent: `python benchlink-agent.pyzw -c agent.toml run`
(or `check`, `local ...`, see below). To build it yourself: `python tools/build_single_file.py`
(writes `dist/benchlink-agent.pyzw`).

## Pairing on the command line

```bash
benchlink-agent pair "https://<your benchlink>/device/connect/pair#<secret>" --name lab-pc
benchlink-agent add MHO934 --driver rigol_mho --set host=192.0.2.10 --note "the bench scope"
benchlink-agent run
```

`pair` writes `agent.toml` (`-c` for another file) with this PC as a device of its own (driver
`computer`: it tells which computer the agent runs on; `get_info`). `add` creates an instrument in
benchlink behind this PC (`--set key=value` for its settings, `options.key=value` for its driver
options) and adds it to the file; `remove <id>` deletes it in benchlink and in the file. An
instrument benchlink or the driver refuses is not kept anywhere. The dashboard shows each instrument
"via" this PC; deleting the PC there deletes its instruments too (docs/PROTOCOL.md section 2.2).

## Quick start (from the source)

```bash
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
cp agent.example.toml agent.toml      # edit: hub url, device id, key, instrument address
.venv/bin/python -m benchlink_agent -c agent.toml check    # validate config, print manifests
.venv/bin/python -m benchlink_agent -c agent.toml          # run
```

Windows: `start_agent.cmd`. Linux service: `deploy/benchlink-agent.service`.
On the scope itself: the benchlink Android app (`android/README.md`) replaces the earlier Termux
way (`deploy/termux-boot-benchlink.sh`, kept for reference).

## Talking to an instrument without the hub

`local` runs one driver action directly, which is handy to check a driver against the real
instrument before connecting it to the hub:

```bash
python -m benchlink_agent -c agent.toml local mho934 identify
python -m benchlink_agent -c agent.toml local mho934 get_settings
python -m benchlink_agent -c agent.toml local mho934 get_waveform '{"channel": "CHAN1"}'
python -m benchlink_agent -c agent.toml local mho934 screenshot          # writes mho934_screenshot.png
python -m benchlink_agent -c agent.toml local mho934 scpi '{"command": ":WAV:PRE?"}'
```

Actions that can change the instrument (`run`, `stop`, `single`, `measure`, `emergency_stop`,
`upload_arb`, non-query `scpi`) are refused unless `--allow-mutating` is given.

## Testing a device against the protocol

`conform` is a hub on your computer that checks whether a device (your own firmware, an agent, a
driver) speaks protocol v1 correctly, and prints a report with pass / note / fail per check:

```bash
python -m benchlink_agent conform                    # listens on port 8799, any device key
python -m benchlink_agent conform --skip emergency_stop --quick
```

Point the device at the address it prints (`ws://<this computer>:8799/device/connect`). It calls
the device's read-only actions and `emergency_stop` (not other actions that change something).
To try it with the agent itself: set `url = "ws://127.0.0.1:8799"` in a copy of `agent.toml` and
run the agent with it. All checks and options: [`docs/DEVICE_SDK.md`](../docs/DEVICE_SDK.md#test-tool-for-devices).

## Drivers

| Driver | Actions |
|---|---|
| `scpi_raw` | `scpi` (reserved), `identify`, `emergency_stop` (configurable command list) |
| `rigol_mho` | the above plus `screenshot`, `get_settings`, `get_waveform`, `measure`, `run`, `stop`, `single`; `upload_arb` when switched on (`arb_upload = true`) |
| `sim_psu` | simulated power supply, nothing real connected: `get_status`, `set_output`, `get_limits`, `set_limits` (access `explicit`), `reset_protection` (`dashboard`), `calibrate` (`none`), `set_load`, `emergency_stop`; telemetry and events |
| `sim_charger` | the simulated supply that also charges batteries, runs stored programs and records (traits `battery_charger/1`, `sequencer/1`, `recorder/1`, `docs/traits/README.md`); options `charge_s`, `step_s` |
| `sim_relay` | simulated relay box with a fan, nothing real connected: `set_relay`, `set_fan`, `set_buzzer`, `set_dimmer`, `get_state`, `emergency_stop`; shows how any device gets switches, sliders and knobs on a bench |
| `computer` | this PC itself, the gateway for its instruments (written by `pair`): `get_info` (host, operating system, agent version), `emergency_stop` (nothing to switch off on the PC) |
| `camera` | trait `camera/1`: `capture` (a picture; free for AI agents unless you choose otherwise in the dashboard), `get_info`. Backends: `ffmpeg` (webcams on Windows, Linux, macOS), `rpicam` (Raspberry Pi camera), `command` (any program that prints a JPEG or PNG), `sim` (test picture) |

A new driver is a subclass of `Driver` (or `ScpiRawDriver`) with methods decorated with
`@action(...)`, registered in `benchlink_agent/drivers/__init__.py`. Optional, see
`drivers/sim_psu.py` for an example of each:

- `@action(..., access="explicit" | "dashboard" | "none", confirm=True, ui={...}, access_min=...)`:
  who may run it, dashboard hints, and how far the owner may loosen the access in the dashboard
  (`docs/PROTOCOL.md` section 3.1);
- `traits = [...]` and `telemetry_channels = [...]` on the class, and `async def read_telemetry()`
  returning the current values: the agent samples every `telemetry_period_s` and sends batches when
  the hub supports telemetry;
- `self.emit_event(name, data, level="warning")`: sent to the hub as soon as connected.

## Cameras

The `camera` driver turns a webcam or a Raspberry Pi camera into a benchlink device, e.g. so Claude
can look at a screen while it debugs something.

1. Install the capture tool: **ffmpeg** for webcams (Windows: `winget install ffmpeg`; Linux:
   `apt install ffmpeg`; macOS: `brew install ffmpeg`), or nothing on a Raspberry Pi with a camera
   module (`rpicam-still` is preinstalled).
2. `python benchlink-agent.pyzw cameras` (from a checkout: `python -m benchlink_agent cameras`)
   lists the cameras and the `device` value for each.
3. Add it in the agent window (*Add device*, driver `camera`, then *Add to benchlink*), or add:

   ```toml
   [[device]]
   id = "cam1"
   driver = "camera"
   key = "..."
   [device.options]
   backend = "auto"              # ffmpeg, rpicam, command or sim
   device = "Integrated Camera"  # from `benchlink-agent cameras` (Linux: /dev/video0)
   width = 1280                  # largest size; the aspect ratio is kept
   height = 720
   quality = 80
   ```

   In the agent window, *Test instrument* takes one picture without the hub (the log shows its size).

**Picture mode.** Claude may take a picture only when you ask for one ("take a picture of the
screen"), until you switch the camera to **Free** on its device page in the dashboard, e.g. for a
long debugging session; **Off** blocks it. Every picture and every change of the mode is in the
audit log, and pictures are kept in the device's history.

## Simulator and tests

```bash
python -m benchlink_agent.sim.fake_rigol --port 5555 --fragment   # simulated MHO934
python -m unittest discover -s tests                              # or: pytest tests
```
