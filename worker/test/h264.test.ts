// The remote screen viewer's H.264 helpers (a synthetic Annex B stream; the browser check plays the
// simulator's real clip).
import { describe, expect, it } from "vitest";
import { PictureBuilder, codecFromSps, nalType, splitNals } from "../app/src/h264";

const SC4 = [0, 0, 0, 1], SC3 = [0, 0, 1];
const sps = [...SC4, 0x67, 0x42, 0xc0, 0x1f, 0xda, 0x01];
const pps = [...SC4, 0x68, 0xce, 0x3c, 0x80];
const sei = [...SC4, 0x06, 0x05, 0xff];
const idr = [...SC4, 0x65, 0x88, 0x84, 0x00, 0x33];
const p1 = [...SC3, 0x41, 0x9a, 0x02];
const p2 = [...SC4, 0x41, 0x9a, 0x04];
const stream = new Uint8Array([...sps, ...pps, ...sei, ...idr, ...p1, ...p2]);

describe("h264", () => {
  it("splits a stream into NAL units with their start codes (3 or 4 bytes)", () => {
    const nals = splitNals(stream);
    expect(nals.map(nalType)).toEqual([7, 8, 6, 5, 1, 1]);
    expect(nals.reduce((n, x) => n + x.length, 0)).toBe(stream.length);
    expect([...nals[4]]).toEqual(p1);
  });
  it("reads the codec string from the SPS", () => {
    expect(codecFromSps(new Uint8Array(sps))).toBe("avc1.42c01f");
    // the MHO900's own SPS: Baseline, level 3.1
    expect(codecFromSps(new Uint8Array([0, 0, 0, 1, 0x27, 0x42, 0x00, 0x1f]))).toBe("avc1.42001f");
  });
  it("builds one picture per single-slice frame, parameter sets in front of the key picture", () => {
    const pics = new PictureBuilder().push(stream);
    expect(pics.map((p) => p.key)).toEqual([true, false, false]);
    expect(pics[0].codec).toBe("avc1.42c01f");
    expect(splitNals(pics[0].data).map(nalType)).toEqual([7, 8, 6, 5]);
    expect([...pics[1].data]).toEqual(p1);
  });
  it("keeps the slices of one picture together (first_mb_in_slice > 0 continues a picture)", () => {
    const idr2 = [...SC4, 0x65, 0x40, 0x11]; // first_mb_in_slice = 1: same picture
    const p1b = [...SC3, 0x41, 0x40, 0x22];
    const pics = new PictureBuilder().push(new Uint8Array([...sps, ...pps, ...idr, ...idr2, ...p1, ...p1b, ...p2]));
    expect(pics.map((p) => p.key)).toEqual([true, false, false]);
    expect(splitNals(pics[0].data).map(nalType)).toEqual([7, 8, 5, 5]);
    expect([...pics[1].data]).toEqual([...p1, ...p1b]);
    expect([...pics[2].data]).toEqual(p2);
  });
  it("keeps parameter sets that arrived in an earlier message", () => {
    const b = new PictureBuilder();
    expect(b.push(new Uint8Array([...sps, ...pps]))).toEqual([]);
    const [pic] = b.push(new Uint8Array(idr));
    expect(pic.key).toBe(true);
    expect(splitNals(pic.data).map(nalType)).toEqual([7, 8, 5]);
  });
});
