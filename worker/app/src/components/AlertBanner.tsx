// A device's current alert (worker/src/alerts.ts: an alarm until cleared or dismissed, a warning for an
// hour). Dismiss hides it and everything before it; the events stay in Activity and History.
import { useState } from "preact/hooks";
import { api, type Alert } from "../api";
import { ago } from "../util";

export function AlertBanner({ id, alert, onDismissed }: { id: string; alert: Alert | null; onDismissed: () => void }) {
  const [busy, setBusy] = useState(false);
  if (!alert) return null;
  const msg = alert.data && typeof alert.data === "object" && typeof (alert.data as { message?: unknown }).message === "string" ? (alert.data as { message: string }).message : "";
  async function dismiss() {
    setBusy(true);
    try { await api.ackAlerts(id); onDismissed(); } finally { setBusy(false); }
  }
  return (
    <div class={"alert" + (alert.level === "alarm" ? " alarm" : "")} data-alert>
      <span>{alert.level}: {alert.name} · {ago(alert.ts)}{msg && <span class="amsg"> · {msg}</span>}</span>
      <button class="adismiss" disabled={busy} onClick={dismiss} title="Hide this alert (it stays in Activity and History)" aria-label="Dismiss alert" data-dismiss>Dismiss</button>
    </div>
  );
}
