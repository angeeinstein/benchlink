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
- Power supplies may also send their setpoints as `out1.v_set` and `out1.i_set`: the dashboard's
  power panel then shows changes made by others (Claude, the front panel) without asking the device.
- Sample every 1 s or faster as needed. Send one message per `telemetry_interval_s` from `welcome`,
  with the samples collected in between.
- Tilt: `tilt.pitch` (top edge up +), `tilt.roll` (right edge down +) and `tilt.angle` (from level),
  in degrees. A device with `tilt.pitch` and `tilt.roll` gets the dashboard's **level** panel (a
  spirit level, also on benches); its buttons use the actions `zero` (the current position becomes
  0°) and `clear_zero` where the device has them. Used by the Android app's `sensors` driver; an
  ESP32 with an accelerometer can use the same names.

## `camera/1`

A camera that takes single pictures: an old Android phone, an ESP32 camera board, a webcam on a
PC, a Raspberry Pi camera. Claude uses it to look at things while it works, e.g. what a screen
shows after each change while debugging.

| Action | Access | Arguments | Result |
|---|---|---|---|
| `capture` | **explicit**, with `access_min: "normal"`; not mutating | `width`?, `height`? (largest size, the aspect ratio is kept), `quality`? (JPEG, 1–100), `delay_s`? (wait before taking it, 0–30), `camera`? (devices with several cameras), `light`? (only where a camera has a light: on for this picture) | one `image` item (`image/jpeg`, or `image/png`), and a `json` item `{"width", "height", "taken_at", "camera"}` |
| `get_info` | normal, not mutating | none | `{"cameras": [{"id", "name"}], "default_size": [w, h], "light": bool, "zoom": bool}` |
| `set_light` (optional, only where a camera has a light) | normal, mutating | `on`, `camera`? | `{"light": bool, "camera"}`; stays so until switched again; `emergency_stop` switches it off |

- **Picture mode**: `capture` is `explicit` by default, so Claude takes a picture only when you ask
  for one in the conversation (`confirm: true`). Because the device allows `normal`
  (`access_min`), you can switch a camera to **free** mode in the dashboard (device page →
  *Camera*), e.g. for a debugging session that runs overnight, and back; or **off**. The setting
  is the hub's, per device, and every change is in the audit log.
- Default size about 1280 × 720 and JPEG quality about 80: a few hundred KB, quick to transfer
  and enough detail for Claude. Larger pictures cost time and are scaled down for Claude anyway;
  the hub accepts at most 5 MiB per image.
- `capture` is not mutating (it changes nothing), so it also works on a read-only device.
- Every picture Claude or the dashboard takes is in the measurement history of the device and in
  the audit log. Where the device can, it shows that it is taking a picture (an LED, a
  notification).
- The dashboard shows a camera view (take a picture, refresh every 1–10 s) for devices with this
  trait.
