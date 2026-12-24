# Rigol MHO900: SCPI notes for the `rigol_mho` driver

Source: *MHO900 Programming Guide* (Rigol), plus measurements on an MHO934 with firmware 00.01.00.
What is verified on the real instrument is listed in the next section.

## Verified on the MHO934 (firmware 00.01.00, 2026-12-16)

Checked through benchlink with the built-in generator (GI) wired to CH1 and compared with the
scope's own `:MEASure:ITEM?` results:

| Item | Result |
|---|---|
| Conversion `(raw - yorigin - yreference) * yincrement`, WORD | correct: 2 Vpp sine read as 2.048 Vpp (scope 2.052 Vpp), RMS 0.709 V (expected 0.707 V) |
| WORD byte order | **little-endian** (`word_byteorder = "little"`, the default) |
| Offset sign | correct: GI offset +1 V with CH1 offset −1 V read as mean 1.0096 V (scope 1.0099 V); `yorigin` = −15000 |
| `yreference` for WORD | 32768 |
| NORM: `xincrement` | timebase / 100 (1000 points over 10 divisions) |
| RAW | 10,000 points (memory depth 10k) in 0.28 s; `:ACQuire:MDEPth?` returns the number of points (same as the preamble) |
| Frequency estimate | sine 1 kHz → 1000 Hz, square 5 kHz → 5000 Hz |
| Emergency stop `:SOURce<n>:OUTPut:STATe OFF` | works: output 1 on → off, no error. This MHO934 has the generator (`:SOURce1:OUTPut:STATe?` answers 0/1) |
| Screenshot `:DISPlay:DATA? PNG` | ~400 ms end to end through benchlink |

Quirks seen on the instrument:

- `:TRIGger:STATus?` reports the new state a few hundred ms after `:RUN`/`:STOP`/`:SINGle`
  (still `STOP` right after `:RUN`). The driver polls for up to 2 s until the status has changed.
- Several `:MEASure:ITEM?` queries chained with `;` in one command all return the value of the
  **last** item. Query measurements one at a time (the `measure` action does).

## Field test 2026-12-16/17 (MHO934, Android app and PC agent)

Behaviour found while driving the scope through benchlink, including its generator (AFG):

- **Out-of-range values are clamped silently**, without an SCPI error: `:CHAN1:SCAL 100` → 10,
  `:SOUR1:FREQ 500e6` → 100e6, `:SOUR1:VOLT:AMPL 20` → 10 Vpp. Always read back. The driver's raw
  `scpi` reads generator setpoints back after setting them (`generator_readback`) and can refuse
  values beyond limits from the agent config (`generator_max_vpp`, `generator_max_frequency_hz`,
  `generator_max_abs_v`) before anything is sent.
- **Unknown queries get no answer at all** (e.g. `:SOURce1:OUTPut:IMPedance?`): the read times out.
  The error is only in `:SYSTem:ERRor?`, which the driver reads after a timeout and reports. Invalid
  enum values likewise (e.g. `-222` for `:FUNC ECG`). Every SCPI error also shows a "Remote Cmd
  Error" message on the scope's screen. The MCP `scpi` tool takes a list of `commands` and reads the
  error queue after each one.
- Command names found by trial: `:LA:ENABle` (not `:LA:STATe` → -100), `:MEASure:DELete` (not
  `:MEASure:CLEar ALL` → -108).
- Generator function names: `SIN, SQU, RAMP, NOIS, DC, ARB, EXPR, EXPF, ECG1, GAUS, LOR, HAV, SINC`.
  Output impedance is `:SOURce<n>:IMPedance OMEG|FIFTy` (`:OUTPut:IMPedance` and `:OUTPut:LOAD` do
  not exist). `:SOURce<n>:OUTPut:STATe OFF` (the emergency stop) verified.
- Modulation (`:SOURce<n>:MOD:...`) only works with basic waveforms (e.g. `SIN`); with `ECG1` or
  `ARB` the commands are accepted without error and ignored.
- `:SOURce<n>:PHASe:SYNChronize` aligns the carriers only; the two internal modulation sources keep a
  fixed offset (about 8 % of the modulation period).
- ARB files (field test 2026-12-18, app 0.1.154; each result seen on the screen: toast and the
  waveform on CH1):
  - Only `.csv` loads. A `.txt` with the same content is silently ignored: no toast, no error, and
    `:SOURce1:LOAD:ARBitrary?` still names the `.txt`.
  - Exactly 16384 points. 100, 1024, 4096 and 8192 points give the toast "Operation Failed!".
  - The path without quotes: `:SOURce1:LOAD:ARBitrary C:/benchlink_x.csv`. A quoted path answers OK
    and is ignored.
  - The scope's own app (uid 1000) must be able to read the file: an app's private file (0600) does
    not load; 0644 does.
  - One value per line (LF); integers (0..1000), decimals (-1..1) and exponent notation (2.441e-06)
    all load. The scope normalises each file (min..max → the set amplitude/offset); absolute values
    are ignored.
  - A load sent right after another (same batch, no delay) is silently dropped; about 1.5 s between
    loads works, also across SOURce1/SOURce2.
  - There is no success signal over SCPI: the load always answers OK, `:SYSTem:ERRor?` stays empty,
    and `:LOAD:ARBitrary?` can name a file that was not loaded. The toast "Operation Success!" or
    "Operation Failed!" shows for 1-2 s; a screenshot about 800 ms after the load catches it.
  - Names with `-` and 54-character file names load.

  `upload_arb` follows all of this: it writes `benchlink_<name>.csv` with exactly 16384 points (any
  2..16384 values resampled as one period by linear interpolation, scaled to -1..1, 6 decimals),
  mode 0644, and the `scpi` tool refuses quoted or non-`.csv` load paths and more than one load per
  call, and waits 1.5 s between loads. Changing
  `:VOLTage:HIGH`/`:LOW` after loading de-synchronises the two channels permanently (about 1/4
  period); `SYNChronize` and `:PHASe` do not fix it, re-loading both files and `SYNChronize` does.
  `AMPLitude`/`OFFSet` set before loading (and `OFFSet` changed after) are fine. The files have to
  be in `/data/UserData` on the scope (`C:/` for `:SOURce<n>:LOAD:ARBitrary`); SCPI cannot upload
  them. The driver's `upload_arb` (opt-in, `arb_upload = true`) writes such a file: the PC agent
  with `adb push`, the Android app directly (it may write there, verified). Files of app versions up
  to 0.1.154 (`.txt`, 0600, owned by the app) do not load and `adb shell` cannot remove them:
  `adb root`, then `adb shell rm /data/UserData/benchlink_<name>.txt`.
- XY figure from two files: upload X and Y, load SOURce1, wait 1.5 s (the `scpi` tool does), load
  SOURce2, `:SOURce1:PHASe:SYNChronize`, then the XY display (below).
  Verified on the MHO934 with app 0.1.15x (2026-12-18): text drawn in the XY window from two files
  uploaded with `upload_arb` and loaded this way.
- XY: `:TIMebase:XY:ENABle ON` opens the XY window next to the YT view; `:TIMebase:XY:X` and `:Y`
  select the channels. Lissajous figures and ARB drawings worked.
- Edge trigger at 0 V on a slow, slightly noisy sine fires on the wrong slope about 25 % of the
  time; a screenshot and `:WAV:DATA?` can then show different acquisitions (looks like an inverted
  channel). `:TRIGger:NREJect ON` fixed it; `get_settings` now reports slope, coupling and noise
  reject.
- Verified working: `:ACQ:TYPE AVER` with `:ACQ:AVER 16`, `:ACQ:MDEP 1M` and `10M`,
  `:CHAN<n>:PROB 10` (conversion right in data, measure and `get_settings`), `:CHAN<n>:INV`,
  `:MATH1:OPER MULT` with `:SOUR1`/`:SOUR2`/`:DISP` (a math preamble with a non-zero `yorigin`
  converts correctly), `:BUS1:MODE RS232`, `:DISP:DATA? PNG`.
- `:BUS1:DATA?` returns the decoded table as text inside a binary block; the driver returns
  printable blocks as text. Large binary blocks in raw `scpi` (e.g. RAW `:WAV:DATA?`) are cut to
  their first 64 bytes with a pointer to `get_waveform`.
- RAW reads: 1,000,000 points take 1.6 s in the Android app on the scope (2.0 s from a PC over the
  LAN). The preamble's `points` reflects the last `:WAV:STARt`/`:STOP` window, not the record:
  `get_waveform` reports the record length (`record_points`, and `preamble.points`) and whether it
  read everything (`truncated`, at most `raw_max_points` per call).
- NORM reads: the driver reads the whole screen (1000 points, `:WAV:STARt 1`/`:STOP 1000`) and
  cuts `start`/`points` itself, with the time axis shifted by `start` (`:WAV:STARt`/`:STOP` in NORM
  gave a window about 20 points off on the instrument).
- The scope always boots with default settings (generator off, 5 Vpp / 1 kHz sine preset, CH1
  50 mV/div, 2 µs/div); it does not restore the last state. It delivers `BOOT_COMPLETED` to apps:
  the benchlink app was connected about 4 s after boot.

## Spectrum: `get_waveform` or the scope's own FFT

**In a record (nothing on the scope changes):** `stop`, then `get_waveform` with `mode: "RAW"`,
`output: "spectrum"` and `max_hz`. The driver reads the memory (at most `raw_max_points` per call),
filters it down to `max_hz` and answers with the strongest frequencies, their voltages (RMS and peak
to peak), the noise floor and a short curve. The duration of the record
decides what can be seen: two frequencies must be about 2.5 / duration apart to be told from each other
(`resolution_hz`), and nothing below 3 / duration can be told from the mean value (`lowest_hz`). For the
ripple of a switching supply (some 10 kHz to 1 MHz) that is e.g. 1 ms/div with `:ACQ:MDEP 1M` (10 ms,
100 MSa/s: 250 Hz and 300 Hz; with `max_hz` 1 MHz 320 Hz and 380 Hz, as long records are averaged), and
not 4 µs at 1 GSa/s. Hum and drift below that range are taken into account, not listed.

`output: "file"` gives the record as a CSV or NPY file to download in the dashboard, up to 4 MB: about
1,000,000 points as NPY, about 200,000 as CSV. If it holds only a part, the answer says `truncated` and
from which `start` to go on.

**The scope's FFT (guide section 3.16; field test 2026-12-24, CH3):**

| Command | Values | Tried |
|---|---|---|
| `:MATH1:OPERator FFT` | | works |
| `:MATH1:FFT:SOURce` | `CHANnel1..4`, `MATH1..3` | works (`CHANnel3`) |
| `:MATH1:FFT:WINDow` | `HANNing`, `RECTangle`, `BLACkman`, `HAMMing`, `FLATtop`, `TRIangle` | works (`HANNing`) |
| `:MATH1:FFT:UNIT` | `DB`, `VRMS` | works (`DB`) |
| `:MATH1:FFT:HCENter` | centre, 5 Hz to 2 GHz | works |
| `:MATH1:FFT:HSCale` | the **whole** range across the screen, 10 Hz to 2 GHz, not Hz per division | works |
| `:MATH1:FFT:FREQuency:STARt`, `:FREQuency:END` | first and last frequency, at least 10 Hz apart | guide only |
| `:MATH1:FFT:SCALe`, `:OFFSet`, `:MODE`, `:AVCNt` | vertical scale and offset; `NORMal`, `AVERage` or `MAXHold`; number of averages | guide only |
| `:MATH1:FFT:SEARch:ENABle ON`, `:NUM`, `:THReshold`, `:EXCursion`, `:ORDer` | the scope's peak search, at most 15 peaks | guide only |
| `:MATH1:FFT:SEARch:RES?` | the peaks as lines: `1,2.50000MHz,-24.98dBV` | guide only |

- These do not exist (`-100`, and each shows "Remote command error" on the screen): `:FFT:CENTer`,
  `:FFT:SPAN`, `:FFT:HSPan`, `:FFT:FREQuency:CENTer`, `:FFT:FREQuency:SPAN`. Start and stop are the
  only commands under `:FREQuency`, and the stop is called `END`.
- `HSCale 1e5` with `HCENter 5e5` showed labels from 460 to 540 kHz. That fits the guide: 450 to
  550 kHz across ten divisions of 10 kHz (the edges have no label).
- Centre and range change each other: set `HCENter` last and read both back.

## Transport

- Raw TCP socket, port 5555, commands terminated with `\n`.
- Line answers end with `\n`.
- Binary answers are IEEE 488.2 definite-length blocks: `#` + one digit `N` + `N` ASCII digits
  giving the length + the data + a trailing `\n`. Example from the guide: `#9000387356...`.
- A fresh TCP connection per command works. The driver keeps one connection open and reconnects on
  error; `emergency_stop` uses its own short-lived connection so it never waits behind a long read.
- Web control (remote screen, `/ws/display` and `/ws/control`): on the scope itself it listens on
  port 8080 (`:::8080`); port 80 answers only from the LAN. The driver tries both (from another
  computer 80 first, on the scope 8080 first) and keeps the first that answers; `remote_screen_url`
  sets one address instead.

## Waveform export (`:WAVeform`, guide section 3.28)

| Command | Values | Notes |
|---|---|---|
| `:WAV:SOUR` | `CHAN1..4`, `MATH1..4` | MATH only with mode `NORM` |
| `:WAV:MODE` | `NORM`, `MAX`, `RAW` | `NORM`: screen data, max 1000 points. `RAW`: internal memory, **only when stopped** |
| `:WAV:FORM` | `WORD`, `BYTE`, `ASC` | default `BYTE`; ASC returns comma-separated volts without block header |
| `:WAV:POIN` | NORM: 1–1000; RAW: 1–memory depth | |
| `:WAV:STAR`, `:WAV:STOP` | 1-based point indices | used for windowed RAW reads |
| `:WAV:PRE?` | 10 values | see below |
| `:WAV:DATA?` | block (BYTE/WORD) or text (ASC) | |

These commands only change the export settings, not the acquisition.

The guide gives no explicit maximum number of points per `:WAV:DATA?` in RAW mode; its examples
read 100 000 points at once. The driver reads RAW data in windows of 250 000 points (configurable
`raw_window_points`). Verified with 10k and with 1,000,000 points (several windows, see the
verified list above).

### Preamble

`<format>,<type>,<points>,<count>,<xincrement>,<xorigin>,<xreference>,<yincrement>,<yorigin>,<yreference>`

- `format`: 0 BYTE, 1 WORD, 2 ASC. `type`: 0 NORM, 1 MAX, 2 RAW.
- `count`: number of averages in average mode, otherwise 1.

### Conversion (guide 3.28, "Waveform data reading")

```
volts[i] = (raw[i] - yorigin - yreference) * yincrement
time[i]  = xorigin + (i - xreference) * xincrement      (xreference is 0)
```

In NORM mode `yincrement = vertical_scale / 7500` and `yorigin = vertical_offset / yincrement`.

Check with the preamble measured on the MHO934 (ASC export):
`2,0,1000,1,2.000000E-11,6.800000E-8,0.000000,6.6667E-05,-7500,32768`

- `yincrement = 6.6667e-5` → vertical scale = `6.6667e-5 * 7500` = 0.5 V/div.
- `yorigin = -7500` → offset = `-7500 * 6.6667e-5` = −0.5 V.
- A raw value of 32768 (screen centre) gives `(32768 + 7500 - 32768) * 6.6667e-5 = +0.5 V`. With
  an offset of −0.5 V the screen centre does show +0.5 V, so the sign convention is consistent.
- WORD values are unsigned 16-bit, **little-endian** (verified on the MHO934, see above; the
  guide does not state the byte order).
- `yreference` depends on the format (32768 for WORD; for BYTE probably 128). The driver always
  reads the preamble **after** setting the format and never assumes these values.

## Screenshot

`:DISPlay:DATA? PNG` → definite-length block with PNG data, ~80–110 KB, ~360 ms. Default type
without argument is BMP, so always send `PNG`.

## Measurements (guide 3.17.2)

`:MEASure:ITEM? <item>,<src>` → value in scientific notation. Items:
`VMAX VMIN VPP VTOP VBASe VAMP VAVG VRMS OVERshoot PREShoot MARea MPARea PERiod FREQuency RTIMe FTIMe
PWIDth NWIDth PDUTy NDUTy TVMAX TVMIN PSLewrate NSLewrate VUPPer VMID VLOWer PVRMs PPULses NPULses
PEDGes NEDGes RRDelay RFDelay FRDelay FFDelay RRPHase RFPHase FRPHase FFPHase ACRMs`.
Sources: `CHANnel1..4`, `MATH1..4`, `D0..D15`. Delay/phase items take two sources.

**The query is not read-only** (field test, see the verified list above): `:MEASure:ITEM?` adds the item to the
measurement panel and switches its source on (measuring `CHAN3` turns CH3 on, measuring `D0` turns
the whole logic analyser on). The `measure` action is therefore `mutating`; it switches a source
that was off back off afterwards (`:CHANnel<n>:DISPlay OFF`, `:LA:ENABle OFF`) and reports that in
`restored`. It does not delete the panel item (`:MEASure:DELete` would also remove the owner's own).

Invalid measurements (e.g. no signal) usually return a very large value such as `9.9E37`; the driver
reports these as `null`. The first value after a setting change is often invalid: the driver tries
once more after 0.3 s. Delay and phase items without a second source silently use one the scope
chooses, so the driver requires `source2` for them. Phase is in degrees (`unit` in the result).

## Settings used by `get_settings`

| Query | Answer |
|---|---|
| `:TIMebase:MAIN:SCALe?`, `:TIMebase:MAIN:OFFSet?` | seconds |
| `:ACQuire:SRATe?` | Sa/s |
| `:ACQuire:MDEPth?` | points (or `AUTO`) |
| `:ACQuire:TYPE?` | `NORM`, `PEAK`, `AVER`, `ULTR` |
| `:TRIGger:STATus?` | `TD`, `WAIT`, `RUN`, `AUTO`, `STOP` |
| `:TRIGger:SWEep?` | `AUTO`, `NORM`, `SING` |
| `:TRIGger:MODE?` | `EDGE`, … |
| `:TRIGger:EDGE:SOURce?`, `:TRIGger:EDGE:LEVel?` | for edge trigger |
| `:TRIGger:EDGE:SLOPe?`, `:TRIGger:COUPling?`, `:TRIGger:NREJect?` | slope, coupling, noise reject |
| `:CHANnel<n>:DISPlay?`, `:SCALe?`, `:OFFSet?`, `:COUPling?`, `:PROBe?` | per channel |
| `:SOURce<n>:OUTPut:STATe?`, `:FUNCtion?`, `:FREQuency?`, `:VOLTage:AMPLitude?`, `:VOLTage:OFFSet?` | generator, `n` = 1, 2 (option `generator_channels`, 0 for none) |

## Run control

`:RUN`, `:STOP`, `:SINGle` (guide 3.1).

## Generator outputs (emergency stop)

`:SOURce<n>:OUTPut:STATe OFF` for `n` in 1, 2 (guide 3.25.1). On models without the generator
option the command returns an error; the emergency stop still reports which commands were sent and
the instrument's error queue.
