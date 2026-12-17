// H.264 (Annex B) helpers for the remote screen viewer, without browser APIs (unit tested).
// The relay sends whole NAL units with start codes; the viewer turns them into one chunk per picture
// for WebCodecs' VideoDecoder, with the parameter sets in front of each key picture.

/** The NAL units of an Annex B buffer, each with its start code. */
export function splitNals(buf: Uint8Array): Uint8Array[] {
  const starts: number[] = [];
  for (let i = 0; i + 2 < buf.length; i++) {
    if (buf[i] === 0 && buf[i + 1] === 0 && buf[i + 2] === 1) {
      starts.push(i > 0 && buf[i - 1] === 0 ? i - 1 : i);
      i += 2;
    }
  }
  return starts.map((s, k) => buf.subarray(s, k + 1 < starts.length ? starts[k + 1] : buf.length));
}

/** The byte after the start code. */
const headerAt = (nal: Uint8Array) => (nal[2] === 1 ? 3 : 4);
export const nalType = (nal: Uint8Array) => nal[headerAt(nal)] & 0x1f;

/** WebCodecs codec string from an SPS NAL unit, e.g. "avc1.42001f" (profile, constraints, level). */
export function codecFromSps(sps: Uint8Array): string {
  const h = headerAt(sps);
  const hex = (b: number) => b.toString(16).padStart(2, "0");
  return "avc1." + hex(sps[h + 1]) + hex(sps[h + 2]) + hex(sps[h + 3]);
}

export interface Picture {
  key: boolean;
  data: Uint8Array;
  /** Set on a key picture: the codec string of its SPS. */
  codec?: string;
}

/** Collects NAL units into pictures: SPS (7), PPS (8) and SEI (6) go with the next picture,
 *  every slice (1 or 5) ends one. Other NAL units are dropped. */
export class PictureBuilder {
  private pending: Uint8Array[] = [];
  private codec: string | undefined;

  push(buf: Uint8Array): Picture[] {
    const out: Picture[] = [];
    for (const nal of splitNals(buf)) {
      const t = nalType(nal);
      if (t === 7) {
        this.codec = codecFromSps(nal);
        this.pending.push(nal);
      } else if (t === 8 || t === 6) this.pending.push(nal);
      else if (t === 1 || t === 5) {
        const parts = [...this.pending, nal];
        this.pending = [];
        const data = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
        let o = 0;
        for (const p of parts) {
          data.set(p, o);
          o += p.length;
        }
        out.push(t === 5 ? { key: true, data, codec: this.codec } : { key: false, data });
      }
    }
    return out;
  }
}
