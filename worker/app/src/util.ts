export { ago, fmtChannel, fmtNum, isOnOff } from "./format";

/** Calls fn now and every ms while the tab is visible; stops on unmount (returned cleanup). */
export function every(ms: number, fn: () => void): () => void {
  fn();
  const t = setInterval(() => { if (document.visibilityState === "visible") fn(); }, ms);
  const v = () => { if (document.visibilityState === "visible") fn(); };
  document.addEventListener("visibilitychange", v);
  return () => { clearInterval(t); document.removeEventListener("visibilitychange", v); };
}
