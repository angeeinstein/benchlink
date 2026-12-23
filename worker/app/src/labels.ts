// Plain-language names for what the dashboard shows: action and event names, access levels, arguments
// and who made a request. Kept free of JSX and browser APIs for the Worker's unit tests.
import type { Access, CallResult } from "./api";

/** set_output -> "Set output" (an action's ui.label wins where there is one). */
export const human = (n: string) => n.replace(/_/g, " ").replace(/^./, (c) => c.toUpperCase());

/** The same words everywhere: Manage, the action badges and the confirmation. */
export const ACCESS_LABEL: Record<Access, string> = {
  normal: "Free",
  explicit: "Ask first",
  dashboard: "No",
  none: "Off",
};
/** For AI agents (any MCP client); a person in the dashboard may run everything but what is off. */
export const ACCESS_HELP: Record<Access, string> = {
  normal: "AI agents and the dashboard may run this.",
  explicit: "AI agents run this only when you asked for exactly this; the dashboard runs it directly.",
  dashboard: "Only a person in the dashboard may run this, never an AI agent.",
  none: "Nobody can run this through benchlink.",
};

/** One value for display: yes/no, numbers as they are, short lists inline, anything else as JSON. */
export function valueText(v: unknown): string {
  if (v === true) return "yes";
  if (v === false) return "no";
  if (v === null || v === undefined) return "–";
  if (typeof v === "number" || typeof v === "string") return String(v);
  if (Array.isArray(v) && v.length <= 8 && v.every((x) => typeof x !== "object" || x === null)) return v.map(valueText).join(", ");
  const s = JSON.stringify(v);
  return s.length > 80 ? s.slice(0, 77) + "…" : s;
}

/** An action's arguments as "Enabled: yes, Voltage v: 5" (empty for none). */
export function argsText(args: unknown): string {
  let a = args;
  if (typeof a === "string") { try { a = JSON.parse(a); } catch { return a as string; } }
  if (!a || typeof a !== "object" || Array.isArray(a)) return a == null ? "" : valueText(a);
  return Object.entries(a as Record<string, unknown>).map(([k, v]) => human(k) + ": " + valueText(v)).join(", ");
}

/** Who made a request: "Dashboard (alice)", "AI agent (alice)", "AI agent (alice), raw SCPI" or a device (a gateway). */
export function callerText(caller: string, tool?: string): string {
  if (caller.startsWith("dashboard:")) return "Dashboard (" + caller.slice(10) + ")";
  if (caller.startsWith("device:")) return "Device " + caller.slice(7);
  return "AI agent (" + caller + ")" + (tool?.startsWith("scpi") ? ", raw SCPI" : "");
}

/** An event's text: its message where it has one, else its data in short. */
export function eventText(data: unknown): string {
  if (data && typeof data === "object" && typeof (data as { message?: unknown }).message === "string") return (data as { message: string }).message;
  return argsText(data);
}

export const levelText = (level?: string) => (level === "alarm" ? "Alarm" : level === "warning" ? "Warning" : "Info");

/** The hub's own "is offline": benchlink cannot reach the device. Not a device that says that something
 *  behind it is offline: that is a stop that failed. */
export const notReachable = (error?: string) => /^device '[^']*' (is|went) offline$/.test(error ?? "");

/** The result of STOP ALL: stopped, not reachable (offline: nothing to stop through benchlink) and failed. */
export function stopSummary(res: Record<string, CallResult>): string {
  const all = Object.entries(res);
  if (!all.length) return "No devices to stop.";
  const offline = (x: CallResult) => !x.ok && notReachable(x.error);
  const ok = all.filter(([, x]) => x.ok).map(([id]) => id);
  const off = all.filter(([, x]) => offline(x)).map(([id]) => id);
  const bad = all.filter(([, x]) => !x.ok && !offline(x));
  return [
    bad.length ? "Emergency stop FAILED for " + bad.map(([id, x]) => id + " (" + (x.error ?? "unknown error") + ")").join(", ") + "." : "",
    ok.length ? "Stopped: " + ok.join(", ") + "." : "",
    off.length ? "Offline, so not reachable (check them on the bench): " + off.join(", ") + "." : "",
  ].filter(Boolean).join(" ");
}
