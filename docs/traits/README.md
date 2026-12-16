# Traits

A trait is an optional, versioned convention on a few action names, argument names and units. A
device lists the traits it follows in its manifest (`"traits": ["power_output/1", ...]`); the
dashboard and Claude can then rely on them. Traits only fix the minimum: a device may add
arguments, result fields and any other actions. See `docs/ROADMAP.md` section 1.

Traits are written down here when a device first uses them. The reference implementation for the
three below is the agent driver `sim_psu` (`agent/benchlink_agent/drivers/sim_psu.py`); the ESP32
power-supply firmware should follow the same names.

## `power_output/1`

| Action | Access | Arguments | Result |
|---|---|---|---|
| `get_status` | normal, not mutating | none | `{"outputs": [{"id", "enabled", "v_set", "i_set", "v_meas", "i_meas", "p_meas"?, "mode"}], ...}` |
| `set_output` | normal, mutating | `voltage_v`?, `current_a`?, `enabled`?; plus `id` on devices with more than one output | same as `get_status` |

- Units: volts, amperes, watts. `mode`: `"CV"`, `"CC"` or `"OFF"`.
- `set_output` refuses setpoints above the hard limits (`limits/1`) with an error, and reports the
  refusal as a `warning` event named `setpoint_refused`.
- `emergency_stop` switches all outputs off.

## `limits/1`

| Action | Access | Arguments | Result |
|---|---|---|---|
| `get_limits` | normal, not mutating | none | `{"v_max", "i_max", "hardware": {"v_max", "i_max"}}` |
| `set_limits` | **explicit**, mutating, confirm | `v_max`?, `i_max`? | the new limits, and `setpoints_lowered` |

- The limits are enforced **in the device** on every setpoint, whatever its source, and survive a
  restart (ESP32: NVS).
- Setpoints above new, lower limits are lowered to them.
- A change is reported as a `warning` event named `limits_changed` with the old and new values.

## `telemetry/1`

The device declares its channels in the manifest (`"telemetry": [{"name", "unit", "label"}]`) and
streams them with `telemetry` messages (`docs/PROTOCOL.md` section 3.10).

- Channel names: `<output>.<quantity>`, e.g. `out1.v`, `out1.i`, `out1.p`, `out1.on` (1/0).
- Sample every 1 s or faster as needed. Send one message per `telemetry_interval_s` from `welcome`,
  with the samples collected in between.
