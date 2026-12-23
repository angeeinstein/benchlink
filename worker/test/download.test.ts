// The dashboard's download of a session file: pieces put together, repeated when one fails.
import { describe, expect, it } from "vitest";
import { download, fmtBytes, fmtDuration, PIECE_BYTES, type ReadPiece } from "../app/src/download";

const file = new Uint8Array(PIECE_BYTES + 1234).map((_, i) => (i * 31) & 255);
const b64 = (b: Uint8Array) => Buffer.from(b).toString("base64");
const answer = (offset: number, bytes: Uint8Array, size = file.length) =>
  ({ ok: true, content: [{ type: "data", mime_type: "application/octet-stream", data: b64(bytes) }, { type: "json", data: { offset, bytes: bytes.length, size } }] }) as never;
const reader = (log: number[] = []): ReadPiece => async (o, n) => { log.push(o); return answer(o, file.subarray(o, o + n)); };
const run = (read: ReadPiece, signal = new AbortController().signal) => download(read, signal, () => {}, 0);

describe("download", () => {
  it("puts the pieces together", async () => {
    const asked: number[] = [], seen: [number, number][] = [];
    const blob = await download(reader(asked), new AbortController().signal, (d, s) => seen.push([d, s]), 0);
    expect(Buffer.from(await blob!.arrayBuffer()).equals(Buffer.from(file))).toBe(true);
    expect(asked).toEqual([0, PIECE_BYTES]);
    expect(seen.at(-1)).toEqual([file.length, file.length]);
  });
  it("an empty file", async () => {
    expect((await run(async (o) => answer(o, new Uint8Array(), 0)))!.size).toBe(0);
  });
  it("asks again for a piece that failed, and gives up with the reason", async () => {
    let n = 0;
    const ok = reader();
    const blob = await run(async (o, l) => (++n === 2 ? ({ ok: false, error: "offline" } as never) : ok(o, l)));
    expect([blob!.size, n]).toEqual([file.length, 3]);
    await expect(run(async () => ({ ok: false, error: "the device is offline" }) as never)).rejects.toThrow("the device is offline");
  });
  it("does not go on with a file that changed, a wrong piece or no progress", async () => {
    await expect(run(async (o, l) => answer(o, file.subarray(o, o + l), o ? 7e6 : file.length))).rejects.toThrow("changed");
    await expect(run(async (o, l) => answer(o + 1, file.subarray(o, o + l)))).rejects.toThrow("not a piece");
    await expect(run(async (o) => answer(o, new Uint8Array()))).rejects.toThrow("stopped");
  });
  it("stops when cancelled", async () => {
    const c = new AbortController(), asked: number[] = [];
    const read = reader(asked);
    expect(await run(async (o, l) => { const r = await read(o, l); c.abort(); return r; }, c.signal)).toBeNull();
    expect(asked).toEqual([0]);
  });
  it("formats", () => {
    expect([999, 1500, 115_200_000, 2_147_483_648, 999_700].map(fmtBytes)).toEqual(["999 B", "1.5 kB", "115 MB", "2.1 GB", "1.0 MB"]);
    expect([0.4, 75.4, 3700].map(fmtDuration)).toEqual(["0:00", "1:15", "1:01:40"]);
  });
});
