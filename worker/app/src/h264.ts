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

/** Collects NAL units into pictures (one WebCodecs chunk each). SPS (7), PPS (8) and SEI (6) go
 *  with the next picture; the slices (1 or 5) of one picture stay together: a slice whose
 *  first_mb_in_slice is 0 starts a new picture, and so do parameter sets, an access unit delimiter
 *  (9) and the end of a message (the relay sends whole access units). Other NAL units are dropped. */
export class PictureBuilder {
  private pending: Uint8Array[] = [];
  private codec: string | undefined;

  push(buf: Uint8Array): Picture[] {
    const out: Picture[] = [];
    let slices: Uint8Array[] = [];
    let key = false;
    const emit = () => {
      if (!slices.length) return;
      const data = new Uint8Array(slices.reduce((n, p) => n + p.length, 0));
      let o = 0;
      for (const p of slices) {
        data.set(p, o);
        o += p.length;
      }
      out.push(key ? { key: true, data, codec: this.codec } : { key: false, data });
      slices = [];
      key = false;
    };
    for (const nal of splitNals(buf)) {
      const t = nalType(nal);
      if (t === 7 || t === 8 || t === 6) {
        emit();
        if (t === 7) this.codec = codecFromSps(nal);
        this.pending.push(nal);
      } else if (t === 9) emit();
      else if (t === 1 || t === 5) {
        // first_mb_in_slice is ue(v): it is 0 exactly when the first bit after the header is 1
        const firstSlice = (nal[headerAt(nal) + 1] & 0x80) !== 0;
        if (firstSlice) emit();
        if (!slices.length) {
          slices = this.pending;
          this.pending = [];
        }
        slices.push(nal);
        if (t === 5) key = true;
      }
    }
    emit();
    return out;
  }
}
