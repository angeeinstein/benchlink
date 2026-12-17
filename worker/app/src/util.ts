export function ago(iso: string | null | undefined): string {
  if (!iso) return "never";
  const s = Math.round((Date.now() - Date.parse(iso)) / 1000);
  if (!isFinite(s)) return "";
  if (s < 5) return "just now";
  if (s < 90) return s + " s ago";
  if (s < 5400) return Math.round(s / 60) + " min ago";
  if (s < 129600) return Math.round(s / 3600) + " h ago";
  return Math.round(s / 86400) + " days ago";
}
export function fmtNum(v: number | null | undefined): string {
  if (v == null || !isFinite(v)) return "–";
  if (Number.isInteger(v)) return String(v);
  const a = Math.abs(v);
  return a < 1e-3 || a >= 1e6 ? v.toExponential(3) : String(Number(v.toPrecision(4)));
}
/** Calls fn now and every ms while the tab is visible; stops on unmount (returned cleanup). */
export function every(ms: number, fn: () => void): () => void {
  fn();
  const t = setInterval(() => { if (document.visibilityState === "visible") fn(); }, ms);
  const v = () => { if (document.visibilityState === "visible") fn(); };
  document.addEventListener("visibilitychange", v);
  return () => { clearInterval(t); document.removeEventListener("visibilitychange", v); };
}
