# Rigol MHO900: SCPI notes for the `rigol_mho` driver

Source: *MHO900 Programming Guide* (Rigol), plus measurements on an MHO934 with firmware 00.01.00.
Items marked **verify** must be checked on the real instrument before they are trusted.

## Transport

- Raw TCP socket, port 5555, commands terminated with `\n`.
- Line answers end with `\n`.
- Binary answers are IEEE 488.2 definite-length blocks: `#` + one digit `N` + `N` ASCII digits
  giving the length + the data + a trailing `\n`. Example from the guide: `#9000387356...`.
- A fresh TCP connection per command works. The driver keeps one connection open and reconnects on
  error; `emergency_stop` uses its own short-lived connection so it never waits behind a long read.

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
`raw_window_points`). **verify** on the instrument with a large memory depth.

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
- WORD values are unsigned 16-bit. The guide does not state the byte order; the driver assumes
  **little-endian** (as on other current Rigol scopes). **verify** with a known DC level: the
  value must not change when the byte order is right, and be wildly off otherwise.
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

The query form only reads; the non-query form `:MEASure:ITEM <item>,<src>` adds the item to the
screen and is not needed. Invalid measurements (e.g. no signal) usually return a very large value
such as `9.9E37`; the driver reports these as `null`.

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
| `:CHANnel<n>:DISPlay?`, `:SCALe?`, `:OFFSet?`, `:COUPling?`, `:PROBe?` | per channel |

## Run control

`:RUN`, `:STOP`, `:SINGle` (guide 3.1).

## Generator outputs (emergency stop)

`:SOURce<n>:OUTPut:STATe OFF` for `n` in 1, 2 (guide 3.25.1). On models without the generator
option the command returns an error; the emergency stop still reports which commands were sent and
the instrument's error queue.
