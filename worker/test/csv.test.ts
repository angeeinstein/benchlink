// CSV exports: telemetry and the series in action results.
import { describe, expect, it } from "vitest";
import { csvField, seriesTable, tableCsv, telemetryCsv } from "../src/csv";

describe("csv", () => {
  it("quotes only where needed and leaves missing values empty", () => {
    expect(csvField(1.5)).toBe("1.5");
    expect(csvField(null)).toBe("");
    expect(csvField(NaN)).toBe("");
    expect(csvField(true)).toBe("1");
    expect(csvField('a,"b"')).toBe('"a,""b"""');
    expect(csvField("plain")).toBe("plain");
  });

  it("writes telemetry with a column per channel, in the given order", () => {
    const csv = telemetryCsv([{ t: 0, v: { "out1.v": 12, "out1.i": null } }, { t: 1000, v: { "out1.i": 0.5 } }], ["out1.v", "out1.i"]);
    expect(csv).toBe("time,unix_ms,out1.v,out1.i\r\n1970-01-01T00:00:00.000Z,0,12,\r\n1970-01-01T00:00:01.000Z,1000,,0.5\r\n");
  });

  it("finds the table in a sensors recording, a waveform and a microphone summary", () => {
    const rec = seriesTable({ summary: { n: 3 }, t_s: [0, 0.01, 0.02], v: [1, 2, 3], channels: { "tilt.roll": [0, 0, 1], short: [1] } });
    expect(rec?.columns).toEqual(["t_s", "v", "tilt.roll"]);
    expect(rec?.rows[2]).toEqual([0.02, 3, 1]);
    const wave = seriesTable({ channel: "CHAN1", decimated: { t0_s: -0.001, dt_s: 0.001, v: [0, 1, 0] } });
    expect(wave?.rows.map((r) => r[0])).toEqual([-0.001, 0, 0.001]);
    const mic = seriesTable({ duration_s: 0.06, frame_s: 0.02, level_db: [-20, -10, -30], freq_hz: [1000, null, 990], loudest: [{ hz: 1000 }] });
    expect(mic?.columns).toEqual(["t_s", "level_db", "freq_hz"]);
    expect(tableCsv(mic!)).toBe("t_s,level_db,freq_hz\r\n0,-20,1000\r\n0.02,-10,\r\n0.04,-30,990\r\n");
    expect(seriesTable({ v: 1, name: "x" })).toBeNull();
  });
});
