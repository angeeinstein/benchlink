// A file on a device, fetched piece by piece (session_read, docs/SESSIONS.md) and put together here:
// no single request carries more than one piece, however long the file is.
import type { CallResult } from "./api";

export const PIECE_BYTES = 1 << 20;
const TRIES = 4;

export type ReadPiece = (offset: number, length: number) => Promise<CallResult>;

/** The whole file; null when cancelled. A piece that fails (the phone changes its network) is asked again. */
export async function download(read: ReadPiece, signal: AbortSignal, progress: (done: number, size: number) => void, waitMs = 2000): Promise<Blob | null> {
  const parts: Blob[] = [];
  let offset = 0, size = -1;
  while (size < 0 || offset < size) {
    let piece: { bytes: Uint8Array; size: number } | null = null, why = "";
    for (let i = 0; i < TRIES && !piece; i++) {
      if (signal.aborted) return null;
      if (i) await new Promise((r) => setTimeout(r, waitMs * i));
      const res = await read(offset, PIECE_BYTES);
      if (signal.aborted) return null;
      if (res.auth) throw new Error(res.error ?? "signed out");
      piece = pieceOf(res, offset);
      why = res.error ?? "not a piece of this file";
    }
    if (!piece) throw new Error(`the download stopped after ${fmtBytes(offset)}: ${why}`);
    if (size >= 0 && piece.size !== size) throw new Error("the file changed while it was read");
    size = piece.size;
    // nothing although the file goes on: never ask for the same again and again
    if (!piece.bytes.length && offset < size) throw new Error(`the download stopped after ${fmtBytes(offset)} of ${fmtBytes(size)}`);
    parts.push(new Blob([piece.bytes as Uint8Array<ArrayBuffer>]));
    offset += piece.bytes.length;
    progress(offset, size);
  }
  return new Blob(parts, { type: "application/octet-stream" });
}

function pieceOf(res: CallResult, offset: number): { bytes: Uint8Array; size: number } | null {
  const data = res.ok ? (res.content?.find((c) => c.type === "data") as { data: string } | undefined)?.data : undefined;
  const meta = (res.content?.find((c) => c.type === "json") as { data: { offset?: number; size?: number; bytes?: number } } | undefined)?.data;
  if (data === undefined || !meta || meta.offset !== offset || typeof meta.size !== "number") return null;
  const bin = atob(data), bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
  return bytes.length === meta.bytes ? { bytes, size: meta.size } : null;
}

export function fmtBytes(n: number): string {
  if (n < 1000) return `${n} B`;
  const u = ["kB", "MB", "GB"];
  let v = n / 1000, i = 0;
  while (v >= 999.5 && i < 2) { v /= 1000; i++; }
  return `${v < 10 ? v.toFixed(1) : Math.round(v)} ${u[i]}`;
}

/** 75.4 -> "1:15", 3700 -> "1:01:40" */
export function fmtDuration(s: number): string {
  const t = Math.max(0, Math.floor(s)), h = Math.floor(t / 3600), p = (n: number) => String(n).padStart(2, "0");
  return h ? `${h}:${p(Math.floor((t % 3600) / 60))}:${p(t % 60)}` : `${Math.floor(t / 60)}:${p(t % 60)}`;
}
