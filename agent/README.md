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

A new driver is a subclass of `Driver` (or `ScpiRawDriver`) with methods decorated with
`@action(...)`, registered in `benchlink_agent/drivers/__init__.py`.

## Simulator and tests

```bash
python -m benchlink_agent.sim.fake_rigol --port 5555 --fragment   # simulated MHO934
python -m unittest discover -s tests                              # or: pytest tests
```
