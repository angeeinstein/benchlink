// A ZIP file put together in the browser, without compression (JPEG pictures do not get smaller):
// the pictures of a series as single files. Up to 4 GB and 65535 files, more than a phone keeps.

export interface ZipFile { name: string; data: Blob; date?: Date }

const TABLE = Uint32Array.from({ length: 256 }, (_, n) => { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? (c >>> 1) ^ 0xedb88320 : c >>> 1; return c >>> 0; });

export function crc32(b: Uint8Array): number {
  let c = 0xffffffff;
  for (let i = 0; i < b.length; i++) c = (c >>> 8) ^ TABLE[(c ^ b[i]!) & 255]!;
  return (c ^ 0xffffffff) >>> 0;
}

/** A record of little-endian numbers: [value, bytes] each. */
function record(...fields: [number, 2 | 4][]): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(fields.reduce((n, [, s]) => n + s, 0)), v = new DataView(out.buffer);
  let at = 0;
  for (const [value, size] of fields) { if (size === 2) v.setUint16(at, value, true); else v.setUint32(at, value, true); at += size; }
  return out;
}

export async function zip(files: ZipFile[]): Promise<Blob> {
  const parts: (Blob | Uint8Array<ArrayBuffer>)[] = [], directory: Uint8Array<ArrayBuffer>[] = [];
  let offset = 0, dirBytes = 0;
  for (const f of files) {
    const name = new TextEncoder().encode(f.name) as Uint8Array<ArrayBuffer>, d = f.date ?? new Date();
    const crc = crc32(new Uint8Array(await f.data.arrayBuffer()));
    // local time, in steps of 2 s, from 1980 on
    const time = (d.getHours() << 11) | (d.getMinutes() << 5) | (d.getSeconds() >> 1);
    const day = (Math.max(0, d.getFullYear() - 1980) << 9) | ((d.getMonth() + 1) << 5) | d.getDate();
    // version 2.0, names in UTF-8, stored; then the same in both headers
    const common: [number, 2 | 4][] = [[20, 2], [0x0800, 2], [0, 2], [time, 2], [day, 2], [crc, 4], [f.data.size, 4], [f.data.size, 4], [name.length, 2], [0, 2]];
    const local = record([0x04034b50, 4], ...common);
    const entry = record([0x02014b50, 4], [20, 2], ...common, [0, 2], [0, 2], [0, 2], [0, 4], [offset, 4]);
    parts.push(local, name, f.data);
    directory.push(entry, name);
    offset += local.length + name.length + f.data.size;
    dirBytes += entry.length + name.length;
  }
  const end = record([0x06054b50, 4], [0, 2], [0, 2], [files.length, 2], [files.length, 2], [dirBytes, 4], [offset, 4], [0, 2]);
  return new Blob([...parts, ...directory, end], { type: "application/zip" });
}

/** The pictures of a series (its pictures.mjpeg, cut as its pictures.csv says) and the table itself. */
export async function seriesZip(csv: Blob, pictures: Blob, started: string): Promise<Blob> {
  const t0 = Date.parse(started), rows = (await csv.text()).trim().split("\n").slice(1).map((l) => l.split(","));
  const files: ZipFile[] = [{ name: "pictures.csv", data: csv }];
  for (const [i, r] of rows.entries()) {
    const [t, offset, bytes] = r.map(Number) as [number, number, number];
    if (!(offset + bytes <= pictures.size)) continue;
    const s = Math.floor(t), p = (n: number) => String(n).padStart(2, "0");
    const data = pictures.slice(offset, offset + bytes);
    const png = new Uint8Array(await data.slice(0, 1).arrayBuffer())[0] === 0x89;
    files.push({ name: `${String(i + 1).padStart(5, "0")}_${Math.floor(s / 3600)}h${p(Math.floor((s % 3600) / 60))}m${p(s % 60)}s.${png ? "png" : "jpg"}`, data, date: isNaN(t0) ? undefined : new Date(t0 + t * 1000) });
  }
  return zip(files);
}
