// The ZIP of a picture series, made in the browser.
import { describe, expect, it } from "vitest";
import { crc32, seriesZip, zip } from "../app/src/zip";

const text = (s: string) => new Blob([s]);

describe("zip", () => {
  it("crc32 is the usual one", () => expect(crc32(new TextEncoder().encode("123456789"))).toBe(0xcbf43926));

  it("has a directory that finds each file", async () => {
    const b = new Uint8Array(await (await zip([{ name: "a.txt", data: text("hello") }, { name: "ü.txt", data: text("") }])).arrayBuffer());
    const v = new DataView(b.buffer), end = b.length - 22;
    expect(v.getUint32(end, true)).toBe(0x06054b50);
    expect([v.getUint16(end + 10, true), v.getUint32(end + 12, true) + v.getUint32(end + 16, true)]).toEqual([2, end]);
    const dir = v.getUint32(end + 16, true);
    expect(v.getUint32(dir, true)).toBe(0x02014b50);
    const second = v.getUint32(dir + 46 + 5 + 42, true);
    expect(v.getUint32(second, true)).toBe(0x04034b50);
    expect(new TextDecoder().decode(b.slice(second + 30, second + 30 + v.getUint16(second + 26, true)))).toBe("ü.txt");
  });

  it("cuts the pictures of a series, without one that was lost", async () => {
    const csv = text("t_s,offset,bytes,width,height,changed_percent\n0,0,3,1,1,\n3725.4,3,4,1,1,5\n4000,7,9,1,1,\n");
    const out = await (await seriesZip(csv, text("abcdefg"), "2026-12-01T10:00:00Z")).text();
    expect(out).toContain("00001_0h00m00s.jpgabc");
    expect(out).toContain("00002_1h02m05s.jpgdefg");
    expect(out).not.toContain("00003");
  });
});
