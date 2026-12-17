// Text helpers for the audit log (Activity page and device page), kept free of JSX for the tests.
import type { AuditRow } from "./api";
import { ago } from "./format";

/** Consecutive rows with the same device, action, caller, arguments and outcome become one group. */
export function foldRuns(rows: AuditRow[]): { row: AuditRow; count: number; oldest: string }[] {
  const out: { row: AuditRow; count: number; oldest: string }[] = [];
  for (const r of rows) {
    const last = out[out.length - 1];
    if (last && last.row.device_id === r.device_id && last.row.action === r.action && last.row.caller === r.caller && last.row.args === r.args && !!last.row.ok === !!r.ok && r.ok) {
      last.count++; last.oldest = r.ts;
    } else out.push({ row: r, count: 1, oldest: r.ts });
  }
  return out;
}

/** Who made a request: "dashboard · <login>" or "Claude · <login> · <tool>". */
export function whoText(a: AuditRow): string {
  return a.caller.startsWith("dashboard:") ? "dashboard · " + a.caller.slice(10) : "Claude · " + a.caller + " · " + a.tool;
}
/** When: one time, or the span of a folded run. */
export function whenText(newest: string, oldest: string, count: number, ms: number): string {
  if (count < 2) return `${ago(newest)} · ${ms} ms`;
  const a = ago(oldest), b = ago(newest);
  return a === b ? b : `${a} – ${b}`;
}

