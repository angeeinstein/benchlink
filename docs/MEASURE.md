# Measurements on the phone

A phone with the benchlink app measures on its own: Claude describes a measurement and the phone
runs it at its sensors' full rate. It computes stopwatch times, frequencies, periods and statistics
on the spot and returns numbers. This covers what is too fast for one request per value: a
stopwatch to the millisecond, a pendulum's period, a fan's speed, a drop's height.

The phone offers measurements whenever it shares its sensors, microphone or camera (the app's
switches). They have their own category, `measure`, so the owner can set who may use them in the
dashboard. Measurements of the microphone return numbers (levels, frequencies, times), never the
sound; measurements of the camera return numbers about an area, never a picture.

## Actions

| Action | What it does |
|---|---|
| `measure` | Runs a measurement and waits for its result: at most 280 s, with curves. Pass `timeout_ms` of the duration × 1000 + 20000 in the call. |
| `measure_start` | Starts one in the background (up to 1 h) and answers at once. |
| `measure_status` | Shows what it found so far: the state (`waiting`, `running`, `done`), the time, and every step's values (`curves: true` adds the curves so far). |
| `measure_result` | Gives the result of the latest measurement with its curves. `wait_s` waits for one still running. |
| `measure_stop` | Ends it now and answers with what it found. |
| `measure_presets` | Lists the ready measurements; with `name`, shows one whole, as an example. |
| `get_info` | Lists the inputs on this phone, the kinds of steps, the functions and the limits. |
| `emergency_stop` | Ends the measurement and switches its flashlight off. |

One measurement runs at a time. `measure` and `measure_start` are mutating, because they may switch
the flashlight, so a read-only phone refuses them. Give them either:
- `preset` (optionally with `params` to change), or
- `pipeline`, a measurement of your own.

`camera` (`crop`, `focus_m`, `exposure_ev`) sets the camera's area for either. `light: true` keeps the
flashlight on during a camera preset, for dim light.

### Which measurement a result is

Only the latest measurement is kept. Every report has its `run` number, when it `started` (UTC, by the
phone's clock) and its age in seconds (`age_s`). Pass the `run` that `measure_start` gave you to
`measure_status`, `measure_result` or `measure_stop`: if another measurement has taken its place, you
get an error instead of the wrong numbers. If the last start was refused, the report of the
measurement before it says so in `note`.

### Curves and short events

A curve has at most 400 points unless you ask for more with `max_points` (up to 5000), in the
pipeline or in `measure`, `measure_status`, `measure_result` and `measure_stop`. A curve with more
samples than that is averaged. It then says how many samples are in each point (`averaged_over`) and
how many there were (`samples`). A short shock can disappear in such a mean, so catch it with a step
(`events`, `stats`), which sees every sample. The phone keeps up to 16384 points per curve, so you can
ask for the same result again with more points. 5000 points are about 85,000 characters per curve, and
the hub cuts an answer to an AI agent off at 200,000: record one or two curves for that many points.

### When another app takes the microphone

During a phone call, or while another app takes dictation, Android gives benchlink silence instead of
sound. A report with a microphone input then has `silenced: true`, the silent stretches in seconds
(`silent_ranges_s`) and a `silenced_note`. `record_audio` and `frequency_response` report it the same
way. Android 10 and newer say so themselves; on any version, 0.3 s or more of samples that are exactly
zero count as silence.

## A pipeline

```json
{
  "params": {"L": 0.5},
  "rate_hz": 100,
  "steps": [
    {"id": "swing", "formula": "gyro.x + gyro.y + gyro.z"},
    {"id": "period", "type": "frequency", "input": "swing", "min_hz": 0.1, "max_hz": 5}
  ],
  "start": "abs(swing) > 0.2",
  "duration_s": 20,
  "results": {"g": "4 * pi^2 * L / period.period_s^2"},
  "record": ["swing"]
}
```

| Key | What it is |
|---|---|
| `steps` | Run in order, each on the samples of what it reads (see below). |
| `params` | Named numbers. Formulas use them, and a step's number may name one (`"above": "threshold"`). Presets let the caller change them. |
| `start` | A formula: before it is true, only formulas and filters run; afterwards every step. Without it, the measurement starts at once. |
| `stop` | A formula that ends the measurement when true, e.g. `"lap.count >= 1"`. |
| `duration_s` | How long after the start. |
| `timeout_s` | The end at the latest, counted from the beginning, including the wait for `start`. Default: `duration_s` (or 60 s without one), plus 60 s with a start condition. |
| `results` | Formulas computed for the report from params and the steps' outputs. |
| `record` | Steps or inputs to keep as curves (at most 8), averaged down to `max_points` (default 400, at most 5000). |
| `rate_hz` | The sensors' rate at least: default 100, or `"max"` for the fastest this phone's motion sensors give (`max_rate_hz` in `get_info`: 200 to 500 on many phones). A higher number than that means the fastest. Phones often deliver more than asked for; every reading counts. |
| `mic` | `sample_rate` (default 16000) and `window_ms` (default 10: one `mic` sample per window; 1 for a stopwatch). |
| `camera` | `crop` `{x, y, w, h}` (fractions of the picture as `capture` shows it), `focus_m`, `exposure_ev`; `exposure_ms`, `iso`, `white_balance` where the camera has them (as in `capture`). |
| `light` | The flashlight: `{"mode": "on"}`, `{"mode": "blink", "hz": 10, "duty": 0.2}` or `{"mode": "sweep", "from_hz": 2, "to_hz": 15, "seconds": 30}`. At most about 20 Hz. It only stays on (no blinking) while the camera measures, and it is off afterwards. |

### Inputs

Each input is a stream of samples (a clock) with its channels. `get_info` lists the ones this phone
shares now.

| Clock | Channels | What |
|---|---|---|
| `acc` | `acc.x`, `acc.y`, `acc.z`, `lin.x`, `lin.y`, `lin.z` | Acceleration, m/s², in the phone's axes (x right, y up the screen, z out of it). `acc.*` includes gravity; `lin.*` is without it (gravity is filtered out over 0.2 s). |
| `gyro` | `gyro.x`, `gyro.y`, `gyro.z` | Rotation rate, rad/s. |
| `mag` | `mag.x`, `mag.y`, `mag.z` | Magnetic field, µT. |
| `light` | `light` | Light sensor, lx. Most phones deliver only on change. |
| `pressure` | `pressure` | Air pressure, hPa. |
| `mic` | `mic.level`, `mic.peak`, `mic.freq` | Per window: level in dBFS (RMS), peak 0..1, the loudest frequency in Hz (over the last 43 to 64 ms). |
| `audio` | `audio` | The microphone's samples, -1..1, at `mic.sample_rate`. They never leave the phone as such: no curve records them or a step that copies them (also onto another clock), and events on them report counts and intervals, not times. Only what is computed from them (frequencies, spectra, levels, statistics) comes back; `record_audio` is for recordings, with its own access. |
| `cam` | `cam.bright`, `cam.motion`, `cam.r`, `cam.g`, `cam.b` | Per camera frame (~30 a second), from about 1 s after the camera opens, when its exposure is held (a telephoto lens that searches its focus: up to about 20 s; sooner with `focus_m`): the area's brightness 0..1, the change from the frame before, and its colour. |
| `flash` | `flash` | The flashlight's switching (1 on, 0 off) when `light` blinks. |

Each step runs on the samples of its input. A formula that reads inputs from several clocks runs on
the first one it names (or on the one `on` names) and uses the newest value of the others. `t` is
the time in seconds since the measurement began; `elapsed` is the time since its start condition.

### Kinds of steps

A step's value per sample can be read by later steps and formulas as its id (`swing`). Its outputs
are read as `id.output` (`period.period_s`).

| Type | Fields | Value / outputs |
|---|---|---|
| `formula` (or just `formula`) | `formula`, `on`? | The formula's value per sample. |
| `smooth` | `input`, `tau_s` (default 0.1) or `window_s` | Exponential smoothing, or the mean over the window (at most 65536 samples). |
| `derivative` | `input` | Change per second. |
| `integral` | `input` | Sum over time since the start. |
| `baseline` | `input`, `seconds` (default 1) | The mean over its first seconds (from its first sample after the start), then fixed (a reference). Outputs `ready` and `std` (the noise during that time). |
| `stats` | `input` | Since the start: `mean` (the value), `min`, `max`, `pp`, `std`, `rms`, `count`, `first`, `last`. |
| `events` | `input`, `above`, `below` (default `above`), `edge` (`rising`, `falling`, `both`), `min_gap_s` | Threshold crossings with hysteresis, timed between samples: `count` (the value), `first`, `last`, `last_interval`, `interval_mean`, `interval_median`, `interval_std`, `interval_min`, `interval_max`, `rate_hz` (all over every event; the median over the newest 100000); the report lists the newest times. |
| `timer` | `start`, `stop` (events steps; the same one pairs 1-2, 3-4, ...) | Durations: `last` (the value), `first`, `count`, `mean`, `min`, `max`. |
| `frequency` | `input`, `min_hz`, `max_hz`, `window_s` (default 10 s; of sound 0.5 s) | The strongest repetition (autocorrelation): `hz` (the value), `period_s`, `rpm`, `amplitude`, `clarity` (0..1, how cleanly it repeats). |
| `spectrum` | `input`, `min_hz`, `max_hz`, `window_s` (default 30 s; of sound 2 s), `peaks` (default 5) | Amplitude spectrum (Welch): `peak_hz` (the value), `peak_amplitude`; the report lists the peaks and the curve. |
| `slope` | `input`, `window_s` | A straight line through the newest window: `per_s` (the value), `at_start`, `r2`. |

### Formulas

- Operators: arithmetic `+ - * / % ^`; comparisons `< <= > >= == !=`; logic `&& || !`; and `c ? a : b`.
- True is 1, false is 0. A missing value is NaN, and comparisons with it are false.
- Functions: `sqrt abs sin cos tan asin acos atan atan2 exp ln log10 log2 pow floor ceil round sign min max hypot clamp deg rad valid or_else between height`.
- `height(p, p0)` gives metres from the pressures in hPa.
- A step cannot have the name of a function or a constant: call it `h`, not `height`.
- Constants: `pi`, `e`, `g0` (9.80665) and `nan`.
- Formulas have no loops and no assignment, so a formula always finishes at once.

## Presets

`measure_presets` lists them with their params, and `measure_presets` with a name shows a whole
pipeline:
- **Stopwatches:** `stopwatch_sound` (claps), `stopwatch_motion` (taps) and `stopwatch_camera` (something passing a part of the picture).
  - `stopwatch_sound` counts sounds less than 0.3 s apart as one, because a clap echoes in a room. Lower
    `min_gap_s` to time something shorter.
  - `stopwatch_camera` compares the brightness with its first half second: `change` is a share of it
    (default 0.06, 6 %), and never less than 6 times the noise. The result shows the change it needed.
- **`drop_height`:** free-fall time gives the height.
- **`sound_frequency`, `vibration_spectrum`.**
- **`pendulum`** (with g from the length) and **`spring`** (with the spring constant from the mass).
- **`elevator`:** height and speed from the air pressure, for a ride of up to about a minute (see the
  limits).
- **Rotation speed:**
  - `rotation_sound`: blade-pass frequency.
  - `rotation_optical`: the flashlight and the camera count a mark, up to about 15 turns a second.
  - `stroboscope`: the flashlight blinks; for a person watching.
- **`led_blink`:** how often an LED blinks, its duty cycle and its colour.

## Limits

- **Timing between inputs:** each input's own timestamps are used and placed on one clock (by the
  shortest delay over its first samples). Times within one input keep the input's own spacing; between
  inputs (a sound against a camera frame), expect some milliseconds to tens of milliseconds. A
  step keeps at most the newest 131072 samples (`frequency`, `spectrum`, `slope`): about 11 minutes
  at 200 a second, 8 s of sound at 16 kHz.
- **Air pressure:** short changes of height work well, but not height over minutes. On a phone tested,
  the reading drifted by several hPa within minutes while the phone lay still, apparently with its
  temperature, and was about 50 hPa too low. 1 hPa is about 8 m. Another app showed the same raw
  values, so this is the sensor. A measurement of the pressure therefore reports the battery's
  temperature at its start and end (`battery_temp_c`): with a change of more than a degree or so, do
  not trust slow changes.
- **Light sensor:** most phones report it only when it changes, a few times a second.
- **Camera:** about 30 frames a second, so rotations above 15 turns a second alias.
- **Flashlight:** blinks at most about 20 times a second, with some jitter; the `flash` input has the
  real moments.
- **Microphone:** a measurement holds the microphone; the level telemetry pauses meanwhile, and
  `record_audio` answers that the microphone is busy (as `measure` does while a recording runs).
- **Designed to grow:** the engine is built so that new kinds of steps register by name. A step
  running a script could be added later without changing the rest.
