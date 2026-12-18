# First session with the real MHO934

> **Status (2026-12-16):** sections A–D were run on the MHO934 (firmware 00.01.00) using the
> built-in generator on CH1 instead of the probe compensation output. Everything passed; results
> and two instrument quirks are in [RIGOL_MHO900.md](RIGOL_MHO900.md#verified-on-the-mho934-firmware-000100-2026-12-16).
> RAW reads with large memory depths were checked later (1,000,000 points, see RIGOL_MHO900.md).
> Use this list again for a new firmware or another MHO900 model.

benchlink was built and tested against a simulated scope. These checks confirm the details that only
the real instrument can confirm. Run them with the agent's `local` command (no hub needed) from a
machine on the scope's network:

```bash
cd agent
python -m benchlink_agent -c agent.toml local mho934 <action> '<json args>'
```

`local` refuses everything that can change the scope unless `--allow-mutating` is given.

Legend: **[read]** only queries. **[export]** changes only the waveform export settings
(`:WAV:SOUR/MODE/FORM/POIN/STAR/STOP`), not the acquisition. **[CHANGES STATE]** changes what the
scope does; the brief asks for your OK before the first time.

## A. Basics

1. **[read]** `identify` → `RIGOL TECHNOLOGIES,MHO934,…`
2. **[read]** `scpi '{"command": ":SYSTem:ERRor?"}'` → `0,"No error"` (clears an old error, if any)
3. **[read]** `get_settings` → check the values against the screen: timebase, sample rate, memory
   depth, trigger, and per channel scale/offset/coupling/probe.
   If a field is `null`, an `errors` list says which query failed. Report it so the query can be
   fixed.
4. **[read]** `screenshot` → writes `mho934_screenshot.png`; it should match the screen.

## B. Voltage conversion (the important one)

Connect CH1 to the probe compensation output (square wave, about 3 V, 1 kHz, see the scope's
manual), or to a known DC voltage.

5. **[export]** `get_waveform '{"channel": "CHAN1"}'`
   - `summary.vpp_v`, `min_v`, `max_v` must match the screen, and `frequency_hz` should be about 1000.
   - `preamble.format` must be `WORD`.
6. **[CHANGES STATE]** (adds the item to the measurement panel and switches its source on, see
   RIGOL_MHO900.md; needs `--allow-mutating`) `measure '{"item": "VPP", "source": "CHAN1"}'` and
   `measure '{"item": "VAVG", "source": "CHAN1"}'`: these must agree with step 5 within a few percent.
7. **Byte order:** if step 5 shows nonsense, for example values jumping between huge positive and
   negative numbers, set `word_byteorder = "big"` in `[device.options]` and repeat step 5. Report
   which one was right.
8. Change the channel offset on the scope by hand and repeat step 5: the volts must not move,
   although the trace moves on the screen. This checks the sign of `yorigin`.
9. **[read]** `scpi '{"command": ":WAV:PRE?"}'` after step 5: note `yreference` (expected `32768`
   for WORD).

## C. Larger reads

10. **[CHANGES STATE]** `stop --allow-mutating`, then **[export]**
    `get_waveform '{"channel": "CHAN1", "mode": "RAW", "output": "decimated"}'`.
    - Note `read_time_s` and `summary`/`decimated.points_total`. The note in `meta` says whether
      the memory holds more than `raw_max_points`.
    - Check whether `:ACQuire:MDEPth?` or the preamble's points is the true number of points in
      memory: `scpi '{"command": ":ACQ:MDEP?"}'`.
    - Then **[CHANGES STATE]** `run --allow-mutating`.
11. If RAW reads fail with large windows, lower `raw_window_points` (default 250000) and report the
    largest value that works.

## D. Emergency stop

12. **[read]** `scpi '{"command": ":SYSTem:OPTion:LIST?"}'` or `scpi '{"command": "*OPT?"}'`: does this
    MHO934 have the built-in generator?
13. **[read]** `scpi '{"command": ":SOURce1:OUTPut:STATe?"}'`: answers `0` or `1` if the generator
    exists; an error or timeout means it does not.
14. **[CHANGES STATE]** `emergency_stop --allow-mutating`: sends `:SOURce1:OUTPut:STATe OFF` and
    `:SOURce2:OUTPut:STATe OFF` on a separate connection. Without a generator, set
    `emergency_stop_commands = []` (or other commands) in `[device.options]`.

## E. Then through the hub

15. Start the agent normally, then from claude.ai or Claude Code run acceptance checks 1–11 of
    BRIEF.md section 6. Checks 5–10 can be done from the dashboard plus a terminal.

Report back the results of 3, 5–9, 10–11 and 12–14. The driver defaults (`word_byteorder`,
`raw_window_points`, the memory depth source, `emergency_stop_commands`) will be adjusted to match.
