# benchlink-agent

Connects lab instruments to the benchlink hub. One process, several devices, one outbound
WebSocket per device (protocol: [../docs/PROTOCOL.md](../docs/PROTOCOL.md)).

Pure Python ≥ 3.10, dependencies: `websockets` (+ `tomli` on 3.10). No compiled extensions, so it
also runs in Termux on Android.

## Quick start

```bash
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
cp agent.example.toml agent.toml      # edit: hub url, device id, key, instrument address
.venv/bin/python -m benchlink_agent -c agent.toml check    # validate config, print manifests
.venv/bin/python -m benchlink_agent -c agent.toml          # run
```

Windows: `start_agent.cmd`. Linux service: `deploy/benchlink-agent.service`.
Termux (phase 2): `deploy/termux-boot-benchlink.sh`.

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

Actions that can change the instrument (`run`, `stop`, `single`, `emergency_stop`, non-query
`scpi`) are refused unless `--allow-mutating` is given.

## Drivers

| Driver | Actions |
|---|---|
| `scpi_raw` | `scpi` (reserved), `identify`, `emergency_stop` (configurable command list) |
| `rigol_mho` | the above plus `screenshot`, `get_settings`, `get_waveform`, `measure`, `run`, `stop`, `single` |
| `sim_psu` | simulated power supply, nothing real connected: `get_status`, `set_output`, `get_limits`, `set_limits` (access `explicit`), `reset_protection` (`dashboard`), `calibrate` (`none`), `set_load`, `emergency_stop`; telemetry and events |

A new driver is a subclass of `Driver` (or `ScpiRawDriver`) with methods decorated with
`@action(...)`, registered in `benchlink_agent/drivers/__init__.py`. Optional, see
`drivers/sim_psu.py` for an example of each:

- `@action(..., access="explicit" | "dashboard" | "none", confirm=True, ui={...})`: who may run it
  and dashboard hints (`docs/PROTOCOL.md` section 3.1);
- `traits = [...]` and `telemetry_channels = [...]` on the class, and `async def read_telemetry()`
  returning the current values: the agent samples every `telemetry_period_s` and sends batches when
  the hub supports telemetry;
- `self.emit_event(name, data, level="warning")`: sent to the hub as soon as connected.

## Simulator and tests

```bash
python -m benchlink_agent.sim.fake_rigol --port 5555 --fragment   # simulated MHO934
python -m unittest discover -s tests                              # or: pytest tests
```
