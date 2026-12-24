# Traits

A trait is an optional, versioned convention on a few action names, argument names and units. A
device lists the traits it follows in its manifest (`"traits": ["power_output/1", ...]`); the
dashboard and Claude can then rely on them. Traits only fix the minimum: a device may add
arguments, result fields and any other actions. See `docs/ROADMAP.md` section 1.

**A device with several traits** that each have a `get_info` (a phone with camera, sensors and
microphone: driver `phone` of the Android app) has one `get_info` with a section per feature:
`{"features": ["camera", "sensors", "microphone"], "camera": {...camera/1 result}, "microphone":
{...audio/1 result}, ...}`. Its other actions are the traits' own, unchanged.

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
- The answer to `set_output` has readings from **after** the output has settled: wait for a new reading
  (usually up to 1 s) before answering. A device that answers earlier puts `"settled": false` into the
  output's entry, because `v_meas`, `i_meas` and `mode` can still be those of before the change (a supply
  that has just been switched on reads 0 V and "CC" for a moment); whoever asks then reads `get_status` again.
- Not known (the supply behind the device does not answer): `null` for `enabled`, the setpoints, the
  measured values and `mode`, in the status as in the telemetry. Never the last value, never 0: the
  dashboard then shows "–" instead of ON or OFF.

Optional, shown in the dashboard's panel when the device sends it:

- `locked` in the status: one sentence that says why the output cannot simply be changed now (a STOP is
  active, a charge controls the output, the front panel is in use), or `null`. With it, `stop_active`
  (true or false): the panel then offers **Release STOP** only for a STOP. Without `stop_active` it is
  offered whenever `locked` is set and the device has `release_stop`.
- `ovp_v` and `ocp_a` (in the output's entry or in the status): the protection's thresholds.
- Telemetry `<output>.cc`: 1 in constant current, 0 in constant voltage. Without it the panel guesses
  from the measured values and the setpoints.

Optional actions, for a device that keeps the output off after a protection trip or a STOP:

| Action | Access | Arguments | Result |
|---|---|---|---|
| `reset_protection` | `dashboard` or `explicit`, mutating | none | `{"message"?, ...}` |
| `release_stop` | `dashboard` or `explicit`, mutating | none | `{"message"?, ...}` |

- **The device chooses the level.** `explicit` (an AI agent only when the user asked for exactly this)
  is for a device that keeps these rules: a trip or a STOP ends only by its own action, no other
  action does it on the way; `set_output` with `enabled: true` is refused meanwhile and says why.
  Without them, `dashboard` (only a person).
- **A reset or a release never switches the output on.** That is always a second action.
- **A STOP is not released while it is not known whether the output is off** (the supply does not answer):
  `release_stop` is an error then.
- Report both as events, with `clears` for the alarm they end.

## Jobs: `battery_charger/1`, `sequencer/1`, `recorder/1`

Three things a device does **by itself** for a while. It supervises them itself, and they go on when the
connection to benchlink is lost; benchlink starts them, follows them and can end them. The reference is
the agent driver `sim_charger` (`agent/benchlink_agent/drivers/sim_charger.py`). In the dashboard all
three have the same panel: choose, check, start, then text, progress and stop.

Common rules:

- **Whoever runs the job controls the output**: `set_output` is refused meanwhile and `get_status` says so
  in `locked`. The end of a job, by itself or by its stop action, leaves the output off and nothing to
  release; `emergency_stop` ends the job too.
- The status is an object with `active` (true or false) and `text`, one sentence for a person that also says
  why something ended. After the end it stays, with how it ended. Leave out or send `null` for what does
  not apply. Shares (`soc`, `progress`) are 0 to 1, times are seconds.
- A **check** action changes nothing. It answers with a text (what would happen), or an object with
  `message` and `ok`; what may not start is an error, or `"ok": false` with the reason in `message`. Name it in the
  start action's `check_action` (`docs/PROTOCOL.md` section 3.1): the dashboard then shows it in its question.
- The panel builds its form from the start action's own arguments; name the list an id comes from in
  `ui.options_from`.
- Send events for start and end (`warning` when it ended early): an open panel then asks at once.

### `battery_charger/1`

| Action | Access | Arguments | Result |
|---|---|---|---|
| `list_batteries` | normal | none | `{"batteries": [{"id", "name", ...}]}` |
| `check_charge` | normal, not mutating | as `start_charge` | the check, see above |
| `start_charge` | **explicit**, mutating, confirm | `battery_id`, and the device's own (`current_a`?, ...) | the status |
| `stop_charge` | normal, mutating | none | the status |
| `get_charge_status` | normal | none | `{"active", "phase", "phase_name"?, "text", "v", "i", "ah", "wh", "soc", "elapsed_s"?, "remaining_s", "outcome"}` |
| `get_charge_history` (optional) | normal | `battery_id` | `{"charges": [{"started_utc", "outcome", "text"?, "ah", "wh"}]}`, newest first |

`outcome`: `"running"`, `"done"`, `"aborted"` or `null`. `phase` is the device's own word (`cc`, `cv`, `rest`, ...).

### `sequencer/1`

| Action | Access | Arguments | Result |
|---|---|---|---|
| `list_sequences` | normal | none | `{"sequences": [{"id", "name", ...}]}` |
| `get_sequence` (optional) | normal | `sequence_id` | the program; **its format is the device's own** |
| `save_sequence` (optional) | normal, mutating | the device's own, described by its `input_schema` | |
| `check_sequence` | normal, not mutating | as `run_sequence` | the check, see above |
| `run_sequence` | normal, mutating | `sequence_id`, and the device's own | the status |
| `stop_sequence` | normal, mutating | none | the status |
| `get_sequence_status` | normal | none | `{"active", "state", "name", "step", "steps", "progress", "elapsed_s", "remaining_s", "text"}` |
| `get_sequence_results` (optional) | normal | none, or all optional | `{"name"?, "columns": [{"name", "unit"?}], "rows": [[...]]}` |

`state`: `"idle"`, `"running"`, `"done"` or `"aborted"`. The dashboard shows the results as a table and a curve,
and offers them as CSV.

### `recorder/1`

| Action | Access | Arguments | Result |
|---|---|---|---|
| `list_recordings` | normal | none | `{"recordings": [{"id", "name", "active", "started_utc"?, "duration_s"?, "bytes"?}]}`, newest first |
| `start_recording` | normal, mutating | `name`? and the device's own | the recording's entry |
| `stop_recording` | normal, mutating | none | the recording's entry |
| `get_recording_csv` | normal, not mutating | `recording_id` | a `file` item (`docs/PROTOCOL.md` section 3.5) |

A recording only measures: it does not lock the output, and it can run beside a charge or a program. The
dashboard downloads it under its name; an AI agent gets its size and first lines, and is told so.

## `limits/1`

| Action | Access | Arguments | Result |
|---|---|---|---|
| `get_limits` | normal, not mutating | none | `{"v_max", "i_max", "hardware": {"v_max", "i_max"}}` |
| `set_limits` | **explicit**, mutating, confirm | `v_max`?, `i_max`? | the new limits, and `setpoints_lowered` |

- The limits are enforced **in the device** on every setpoint, whatever its source, and survive a
  restart (ESP32: NVS).
- Setpoints above new, lower limits are lowered to them. A running job (a charge, a program) that needs
  more than the new limits ends, with the output off; lowering a limit is never refused because of it.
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
| `measure_flicker` (optional: a camera with exposure by hand) | as `capture` | `camera`?, `crop`?, `exposure_ms`?, `known_hz`? (calibrate) | `{"flicker", "frequency_hz"?, "error_hz"?, "flicker_percent"?, "duty_percent"?, "period"?, "range_hz", "notes"?, ...}` (below) |
| `wait_for_change` (optional: a phone's camera) | as `capture` | `timeout_s`? (1–250, default 60; `timeout_ms` = `timeout_s` × 1000 + 50000), `sensitivity_percent`?, `level`?, and `capture`'s `crop`, `focus_m`, `exposure_ev`, `width`, `height`, `camera` | one `image` of the moment it changed (or of the end), and `{"changed", "after_s", "changed_percent"?}` |

Optional arguments of `capture` where the camera offers them (a phone's camera, for watching an
instrument's display): `crop` `{x, y, w, h}` (part of the picture as shown, fractions 0..1; taken
at a higher resolution so it stays sharp), `focus_m` (fixed focus), `exposure_ev` (brighter or
darker than automatic), by hand `exposure_ms`, `iso` (only one of them: the other follows, so the
brightness stays as automatic) and `white_balance` (a fixed one by name, e.g. `daylight`), and `count` (up to 10) with `interval_s` for several pictures in one answer
(an `image` item each, then `{"pictures": [{"n", "t_s", ...}]}`). Reading the display is Claude's
part: the device only delivers small, sharp pictures and says when something changed.
Up to 30 s may be asked for with `exposure_ms`, also where the camera states less: many do more, and the result
says what it was. For more light than that see `long_exposure` in [SERIES.md](../SERIES.md).
What can be set by hand differs from camera to camera: `get_info` lists each one's `exposure_ms` and
`iso` range and its `white_balance` names, and a camera refuses what it cannot do. Where the camera
reports it, the result says how the picture was exposed: `exposure_ms`, `iso`, `focus_m`, and
`brightness_ev` when it had to get brighter (+) or darker (-) than automatic. `warning` says when the
camera did not expose the picture as asked.
A picture that would come too dark, because the camera's automatic exposure stops early, is exposed longer
by itself: only a picture without `exposure_ms`, `iso`, `exposure_ev` and `light`, only as long as needed
(up to 0.25 s and what the camera states), and only as long as the phone is still enough: the app works out
from its gyroscope and the lens how long it takes until the picture blurs (without a gyroscope: 0.1 s at
most), after that with more sensitivity. With `crop` that part counts. `capture`'s result then says so in
`exposure_note`, as what moves can be blurred. `exposure_ev: 0` keeps the camera's own exposure. Videos and
`wait_for_change`'s watching stay as they are; the pictures of a series are taken like any other.
A phone's telephoto lenses are cameras of their own, named after the camera they belong to and how much
they enlarge: `back_3x`, `back_5x` (in `get_info` with `telephoto`, the zoom ratio). The number is
rounded as phone makers do it (2.7 times: `back_3x`). `lens` in the result says whose lens took the
picture (`back_5x`, or e.g. `back`), and `lens_by` how the app got it:
- `direct`: the app asked for this very lens, and the lens delivered.
- `zoom`: the phone refused that, or the lens found no focus (too near, too dark, nothing to focus on) or gave a blurred picture. The app then zooms the
  camera and the phone decides: for something too near or too dark it enlarges another lens's picture.
  Phones often change to the lens only somewhat above its own ratio, so the app raises the zoom in small
  steps until they do, and tries that one first the next time.

`zoom` in the result is the ratio the picture was taken with. By zoom it can be up to a third more than
directly, so the picture shows less around the edges and a `crop` lies elsewhere: compare `zoom` before
comparing pictures.
Falling back to zoom makes that one picture take up to about 20 s. A lens the phone refused is asked for
again after 10 minutes, one without focus after 30 s (at once with `focus_m`, as it then needs no focus of its own).
In dim light a lens can say it is in focus while its picture is a blur. So the app looks at the picture itself:
`sharpness` compares the steepest steps between neighbouring pixels with those over a few pixels (below 0.25: out of
focus; sharp pictures have 0.3 and more). A blurred one counts as no focus found. Of the lens's own picture and the one
by zoom the sharper is kept, as a plain wall never looks sharp. A video is looked at afterwards, `lens_note` says if it is blurred.
A `focus_m` nearer than the lens says it can focus is tried all the same (not for videos): some lenses can.
From far away such a lens can miss a near thing altogether. So for a picture or a video the app moves it to the nearest
distance it says it can focus, asks for a search from there, and if that finds nothing sharp for one from four times
nearer. A picture is taken with what was found; in a video the lens then focuses by itself again. A series and other
running frames begin with the lens's own focus, and get such a search only where that keeps searching, gives up or is
blurred; the focus then stays there while the camera runs. `lens_note` says why the lens was not used directly, how far
its focus got, and when a first search was not enough.

`measure_flicker` tells how fast a light flickers, far faster than the camera's frames: the sensor
reads its rows one after the other, so a flickering light makes stripes, and the time per row (which
the camera reports) turns their distance into a frequency. The exact start of 40 frames, each of
another length, then narrows it to a fraction of a hertz; where several frequencies fit, `error_hz`
says how wide. `flicker_percent` is (max − min) / (max + min), `duty_percent` the part of a period
above the middle, `period` one period of the brightness (40 values, 1 is the mean), `range_hz` what
this camera can tell. Fill the picture with the light: a few cm from the LED, out of focus, or a
white sheet lit by nothing else.
A camera that does not tell its row time is calibrated once: `measure_flicker` with `known_hz`, the exact
frequency of the light in the picture (an LED on a function generator, about 1000 Hz, 50 % duty), answers
`{"calibrated": true, "row_time_us"}`, and the device keeps it for that camera. `flicker` of each camera in
`get_info` says whether it is ready, needs that, or cannot do it.

- **AI agents**: `capture` declares `explicit` with `access_min: "normal"`, so it is free by default
  and the owner can choose *Ask first* or *No* (the camera card's switch, or device page → *Manage* →
  *AI agents*).
- Default size about 1280 × 720 and JPEG quality about 80: a few hundred KB, quick to transfer
  and enough detail for Claude. Larger pictures cost time and are scaled down for Claude anyway;
  the hub accepts at most 5 MiB per image.
- `capture` is not mutating (it changes nothing), so it also works on a read-only device.
- Every picture Claude or the dashboard takes is in the measurement history of the device and in
  the audit log. Where the device can, it shows that it is taking a picture (an LED, a
  notification).
- The dashboard shows a camera view (take a picture, refresh every 1–10 s) for devices with this
  trait.

## `audio/1`

A microphone for short recordings: a phone with the benchlink app (driver `microphone`), or the
simulated one of the PC agent (`sim_microphone`). Claude uses it to hear what a bench does: a
beeper's pattern, a relay clicking, a motor's hum, a tone it should decode.

| Action | Access | Arguments | Result |
|---|---|---|---|
| `record_audio` | **explicit**, with `access_min: "normal"`; not mutating | `seconds`? (0.1–30, default 5), `sample_rate`? (of 8000, 16000, 22050, 44100, 48000 those the phone supports), `audio`? (the WAV, default true), `spectrogram`? (the picture, default true); phones: `channels`? (1 or 2), `input`? (with 2 channels: `mic`, `camcorder`, `unprocessed`) | an `audio` item (`audio/wav`, 16-bit; mono, or left and right), a `json` summary and an `image` item (the spectrogram, PNG) |
| `check_stereo` (phones) | as `record_audio` | none | whether the phone gives an app two different channels: per input (`mic`, `camcorder`, `unprocessed`) a `verdict`, the channels' levels, how `alike` they are and the delay between them (`delay_us`); numbers only |
| `get_info` | normal, not mutating | none | `{"backend", "sample_rates", "default_sample_rate", "max_seconds", "level_telemetry", "recording"}` |

- **Same access as a camera picture**: free for AI agents by default, or *Ask first* / *No* (device
  page → *Manage* → *AI agents*). Every recording is in the audit log, and in the
  measurement history up to 2 MiB per result (longer recordings at 44.1 or 48 kHz are not kept there);
  the phone shows Android's microphone indicator while it records.
- A recording takes its own length: for more than about 10 s, a caller passes `timeout_ms` of at least
  `seconds × 1000 + 20000` (the default request timeout is 30 s). The dashboard's Microphone card does.
- The summary is what a model reads best: `duration_s`, `rms_dbfs`, `peak_dbfs`,
  `clipped_samples`, `loudest` (the strongest frequencies of the whole recording, Hz and dB), and
  per time step (`frame_s`, at most 400 steps) `level_db` and `freq_hz` (the loudest frequency),
  plus `tones`: stretches where one frequency stays clearly above the quiet parts
  (`start_s`, `end_s`, `hz`, `db`), e.g. the beeps of a beeper. The spectrogram shows time left to
  right and frequency bottom to top (a faint line every 500, 1000 or 2000 Hz).
- `silenced: true` with `silent_ranges_s` (`[[from, to], ...]` in seconds) and `silenced_note`: the
  phone gave digital silence instead of sound, because another app had the microphone (a phone call,
  dictation). The level telemetry is null meanwhile.
- MCP clients get the WAV as audio content (5 MiB at most: 30 s at 48 kHz is about 2.9 MB); a client
  that cannot play it still has the summary and the picture.
- Optional telemetry (`level = true` in the device's options): `sound.level` and `sound.peak`
  (dBFS) and `sound.freq` (Hz), from 0.1 s of sound per sample.
- `emergency_stop` ends a recording that is running (it returns what it has, with `stopped: true`).

## `audio_out/1`

A signal output: a phone's headset jack (or speaker) with the benchlink app, the phone's feature
`generator` (switched on in the app's Phone tab; never on by default). For audio circuits, filters,
speakers and a scope's input: AC only, about 1 V at most, the level a share of full scale times the
phone's media volume (the owner sets it).

| Action | Access | Arguments | Result |
|---|---|---|---|
| `play` | normal, mutating, category `generator` | `waveform`? (sine, square, triangle, noise), `frequency_hz`?, `level`? (0..1), `channel`? (both, left, right), `seconds`? (up to 600), `output`? (default, speaker) | `{"playing": true, "route", "media_volume_percent", "warning"?, ...}` once it begins; it plays on in the background |
| `sweep` | as `play` | `from_hz`?, `to_hz`?, `log`? (default true), `level`?, `channel`?, `seconds`?, `output`? | as `play` |
| `stop` | normal, mutating | none | `{"stopped": bool}` |
| `frequency_response` (only with the microphone shared too) | **explicit** (`access_min` normal), mutating (it plays), kept in the history, category `microphone`: it records | `from_hz`?, `to_hz`?, `points`? (3..60), `level`?, `channel`?, `output`? | `{"points": [{"f_hz", "level_dbfs", "relative_db", "noise_dbfs"}], "latency_ms", "route", "media_volume_percent", "warning"?, "output_warning"?, "silenced"?, ...}` |
| `get_info` | normal | none | what plays, `route`, `media_volume_percent` |

`route` is where Android really sends the sound: `headset`, `usb`, `bluetooth`, `speaker`, `car`, `hdmi`,
or `remote` when another app takes it (Android Auto, screen casting); null where the phone does not
say. A `warning` says when the media volume is 0 or the sound goes somewhere it may not be heard.
`output: "speaker"` asks for the phone's own speaker (Android 6 or newer) while something else is
connected; the route in the answer shows whether Android followed.

`emergency_stop` stops the output. `frequency_response` plays a short marker tone (in the middle of
the range) and then a tone at each frequency while the microphone input records, without the
phone's voice processing where it can (a headset cable from the jack through the circuit back to
the jack's microphone contact); without cables it measures speaker and microphone in the room. The
marker gives the latency; where it does not come back, `latency_ms` is null and a `warning` says
the levels may be wrong.

## `bluetooth/1`

A phone's Bluetooth for AI agents and the dashboard, as raw bytes (the phone's feature `bluetooth`,
switched on in the app's This phone tab; never on by default). With it on, they may look for devices
in range and connect to any of them (docs/DEVICE_MODEL.md section 3: switching it on is the
consent); every action is in the category `bluetooth`.

| Action | Access | Arguments | Result |
|---|---|---|---|
| `scan` | normal | `seconds`? (1..30), `brief`? | `{"count", "seen", "devices": [{"address", "name", "type", "rssi", "seen", "paired", "services"?, "manufacturer_data"?}]}`; with `brief` only `address`, `name`, `rssi`, `seen` |
| `ble_services` | normal | `address` | `{"services": [{"uuid", "characteristics": [{"uuid", "properties"}]}]}` |
| `ble_read` | normal | `address`, `service`, `characteristic` | `{"bytes", "hex", "text"?}` |
| `ble_write` | **explicit** (`access_min` normal), mutating | `address`, `service`, `characteristic`, `hex` or `text`, `with_response`? | `{"written": n}` |
| `ble_listen` | normal | `address`, `service`, `characteristic`, `seconds`?, `max`? | `{"notifications": [{"t_s", "hex", "text"?}]}` |
| `serial` (classic SPP) | **explicit** (`access_min` normal), mutating | `address`, `hex` or `text`?, `read_s`?, `until`? | what came back: `{"bytes", "hex", "text"?}`; the connection stays open |
| `signal_strength` | normal | `device` (an LE device's address, or `wifi`: the network the phone is in), `seconds`? (1..120, default 10) | `{"device", "readings", "mean_dbm", "min_dbm", "max_dbm", "longest_gap_s", "t_s": [...], "v": [...]}` (at most 200 points: means of stretches beyond that) |
| `disconnect` | normal | `address`? (none: all) | `{"connected": [...]}` |

`scan` lists the devices it heard, strongest first, then those that are only paired with the phone
(`seen: false`). Not heard does not always mean not there: a paired classic device that is not
discoverable, or is connected to something else, does not answer a scan. `rssi` is null where the
phone does not know it. When `serial` cannot connect, the error says whether the last scan heard the
device.

A Bluetooth LE device added as an instrument of its own (the app's *Add as instrument*, options
`address`) offers the same actions for that one address only: `address` may be left out, another
one is refused.

UUIDs as their 16-bit short form (`180f`) or in full. `emergency_stop` closes every connection, also
one still being set up, and ends a `ble_listen`. A write without response is one packet (at most the
agreed MTU − 3 bytes); with response up to 512 bytes. An operation the device does not answer in
time drops the connection (the next call connects again). A device the owner switches off in the
app is disconnected at once.
Classic devices are paired in Android's Bluetooth settings first.

## `measure/1`

Measurements a device runs on its own (a phone with the benchlink app): Claude describes a pipeline
of steps and formulas, or picks a preset, and the device measures at its inputs' full rate and
returns numbers and curves. The whole reference is [docs/MEASURE.md](../MEASURE.md).

| Action | Access | Arguments | Result |
|---|---|---|---|
| `measure` | normal, mutating (it may switch the flashlight), category `measure` | `preset` + `params`? + `light`?, or `pipeline`; `camera`?, `max_points`? | the report: `run`, `started`, `age_s`, `state`, `ended_by`, `steps`, `results`, `inputs`, `curves`, `warnings`?, `silenced`? |
| `measure_start` | as `measure` | as `measure`, without `max_points` | `{"run", "started", "state": "started", "inputs", "ends_after_s"}` at once |
| `measure_status` | normal | `curves`?, `run`?, `max_points`? | the report so far |
| `measure_result` | normal | `wait_s`?, `run`?, `max_points`? | the report with curves |
| `measure_stop` | normal, mutating | `run`?, `max_points`? | the report with curves |
| `measure_presets` | normal | `name`? | the presets (with `name`: one with its pipeline) |

`emergency_stop` ends the measurement and switches its flashlight off.

## `session/1`

Recordings of up to an hour on a phone with the benchlink app: sound, sensors and position on one
clock, in files on the phone, with marks. Actions, files and limits: [docs/SESSIONS.md](../SESSIONS.md).
The dashboard shows a card for them (*Sessions*) and downloads the files with `session_read`: a `data`
item plus `{"offset", "bytes", "size"}`, repeated from `offset + bytes` until `size` is reached.
`emergency_stop` does not end a session: it only records.

## `series/1`

Pictures of a display over hours on a phone with the benchlink app, one every so often or at every
change, read as contact sheets. Actions, files and limits: [docs/SERIES.md](../SERIES.md). The
dashboard shows a card for them (*Picture series*). `series_sheet` answers with an image and
`{"columns", "width", "height", "cell_width", "cell_height", "shown": [{"n", "t_s"}, ...]}`, row by row:
that places each picture on the sheet. `series_read` works as `session_read`. `emergency_stop` ends
only a series that uses the camera's light. Where a phone's camera films, `clip_record` adds video
clips, read with the same actions (`video: true` in `series_list`).
