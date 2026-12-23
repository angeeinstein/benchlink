# Session recordings on the phone

A phone with the benchlink app records a session of up to an hour by itself: its sensors, and its
sound, its position and the signal strength of one radio device where asked, all on one clock. It goes on with the screen off and without a
connection. While it runs, a moment can be marked ("throttle open"), in the app with one large
button, in the dashboard, or by an AI agent.

The files stay on the phone. Nothing is stored in the cloud: a person downloads them in the dashboard
(device page, *Sessions*), and AI agents read overviews and time ranges instead of whole files.

What a session can take along is what this phone has and shares (the app's switches). Rates come from
the phone too: the motion sensors up to their fastest, the sound at the sample rates it records.

## Actions (trait `session/1`)

| Action | Access | What it does |
|---|---|---|
| `session_start` | normal, mutating | Starts one. `sensors` (default true) with `rate_hz` (default 100), `audio` with `sample_rate`, `location`, `signal` (below), `name`, `max_minutes` (default and most: 60). |
| `session_mark` | normal, mutating | Notes this moment, with a `text`. |
| `session_stop` | normal, mutating | Ends it: its files are then complete. |
| `session_list` | normal | The sessions, newest first, and the space they take. |
| `session_info` | normal | One session: its files, the rates reached, marks, stretches without sound, problems. |
| `session_sensors` | normal, category `sensors` | One sensor over a time range: the readings, or with more than `max_points` of them stretches with mean, smallest and largest value. |
| `session_audio` | explicit, free allowed, category `microphone` | Up to 20 s: the sound, its level and frequencies, a spectrogram. Longer: only the level over time, to find the part needed. |
| `session_location` | explicit, free allowed, category `location` | The positions over a time range. |
| `session_signal` | normal, category `bluetooth` | The signal strength over a time range, reduced like `session_sensors`. |
| `session_keep` | normal, mutating | Keeps a session from being deleted to make room (`keep: false` lets it go again). |
| `session_delete` | dashboard, mutating | Deletes one with its files. |
| `session_read` | dashboard | A piece (at most 1 MiB) of a file, for the download. |

Without `session`, the reading actions take the newest one. All times are seconds since the session's
start. A running session can be read; its files can be downloaded once it has ended.

**Access.** For AI agents, starting a session with sound also needs the choice for the microphone, with
the position the one for the position, with a signal the one for Bluetooth, with the sensors the one for the sensors (`uses` in the
manifest, docs/PROTOCOL.md section 3.1). Reading them back follows the same choices.

## Files

| File | Content |
|---|---|
| `session.json` | name, start, length, why it ended, marks, rates, problems |
| `acceleration.csv`, `rotation.csv`, `magnetic.csv`, `light.csv`, `pressure.csv` | `t_s` and the readings; the unit is in the column's name. Light at most 10 and air pressure at most 25 times a second |
| `location.csv` | `t_s,lat,lon,accuracy_m,altitude_m,speed_m_s,provider`, about once a second |
| `signal.csv` | `t_s,dbm`, one line per reading |
| `audio.wav` | mono, 16 bit, without voice processing |

**One clock.** Sensor times are the sensors' own, moved onto the session's clock by the smallest delay
at the start. A microphone's clock runs slightly differently from the phone's, so `audio_sync` in
`session.json` lists pairs of a sample number and its `t_s`, one about every 10 s: between two of them
the time runs evenly. `session_audio` already uses them.

## Signal strength

`signal` takes the address of a Bluetooth LE device (from `scan`), or `wifi` for the network the phone
is in. It is there where the phone shares Bluetooth. With `location` too, walking around gives a map of
the signal: match `signal.csv` and `location.csv` by time.

- A Bluetooth LE device is measured whenever it is heard: as often as it sends, from ten times a second
  to every few seconds. While the app is connected to it, twice a second. Gaps are times without it.
- The Wi-Fi is read once a second, but Android itself refreshes the value only every few seconds.
- Phones measure differently, and a hand around the phone costs several dB: compare readings of the
  same phone, held the same way.
- For up to two minutes at once: `signal_strength` (trait `bluetooth/1`).

## Limits

- An hour at most, one session at a time. An hour of sound at 16000 samples/s is about 115 MB.
- All sessions together take at most 2 GB, and never more than half of the free storage they could have.
  When that is full, the oldest are deleted first, except kept ones and the one running.
- While a session records sound, other actions that need the microphone are refused.
- Turning a feature on or off in the app, or pausing it, ends a running session; what was recorded
  is kept. The same after a crash or an empty battery: the files are repaired at the next start.
- Android 11 and later: the microphone and the position work in the background only once the app was
  opened after a restart of the phone. If another app takes the microphone (a call), Android gives
  silence: `session_info` lists those stretches.
