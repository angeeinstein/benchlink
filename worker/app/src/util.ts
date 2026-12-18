export { ago, fmtChannel, fmtNum, isOnOff } from "./format";

/** Calls fn now and every ms while the tab is visible; stops on unmount (returned cleanup). */
export function every(ms: number, fn: () => void): () => void {
  fn();
  const t = setInterval(() => { if (document.visibilityState === "visible") fn(); }, ms);
  const v = () => { if (document.visibilityState === "visible") fn(); };
  document.addEventListener("visibilitychange", v);
  return () => { clearInterval(t); document.removeEventListener("visibilitychange", v); };
}

/** An error for display: its message, without "Error:"; no answer at all reads as no connection. */
export function errText(e: unknown): string {
  if (e instanceof TypeError) return "No connection to benchlink. It retries by itself.";
  return e instanceof Error ? e.message : String(e);
}
