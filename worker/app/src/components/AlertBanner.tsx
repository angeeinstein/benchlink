// A device's current alert (worker/src/alerts.ts: an alarm until cleared or dismissed, a warning for an
// hour). Dismiss hides it and everything before it; the events stay in Activity and History.
import { useState } from "preact/hooks";
import { api, type Alert } from "../api";
import { ago, errText } from "../util";
import { eventText, human, levelText } from "../labels";

export function AlertBanner({ id, alert, onDismissed }: { id: string; alert: Alert | null; onDismissed: () => void }) {
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState("");
  if (!alert) return null;
  const msg = eventText(alert.data);
  async function dismiss() {
    setBusy(true); setErr("");
    try {
      const r = await api.ackAlerts(id);
      if (r.ok) onDismissed(); else setErr("Could not dismiss: " + (r.error ?? "unknown error"));
    } catch (e) { setErr("Could not dismiss: " + errText(e)); } finally { setBusy(false); }
  }
  return (
    <div class={"alert" + (alert.level === "alarm" ? " alarm" : "")} data-alert>
      <span><b>{levelText(alert.level)}: {human(alert.name)}</b>{msg && <span class="amsg"> {msg}</span>} <span class="mut">({ago(alert.ts)})</span>{err && <span class="bad"> {err}</span>}</span>
      <button class="adismiss" disabled={busy} onClick={dismiss} title="Hide this alert (it stays in Activity and History)" aria-label="Dismiss alert" data-dismiss>Dismiss</button>
    </div>
  );
}
