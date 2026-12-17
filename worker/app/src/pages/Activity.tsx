// Who did what: the audit log (Claude's and the dashboard's requests) and device events.
import { useEffect, useState } from "preact/hooks";
import { api, type AuditRow, type DeviceSummary, type EventRow } from "../api";
import { navigate } from "../router";
import { ago } from "../util";

export function ActivityPage({ query }: { query: URLSearchParams }) {
  const device = query.get("device") ?? "", errors = query.get("errors") === "1";
  const [data, setData] = useState<{ audit: AuditRow[]; events: EventRow[] } | null>(null);
  const [devices, setDevices] = useState<DeviceSummary[]>([]);
  const [err, setErr] = useState("");
  useEffect(() => { api.devices().then(setDevices, () => {}); }, []);
  // only the answer for the current filters is shown, even when an older one arrives later
  useEffect(() => {
    let current = true;
    setData(null); setErr("");
    api.activity({ device, errors }).then((d) => { if (current) setData(d); }, (e) => { if (current) setErr(String(e)); });
    return () => { current = false; };
  }, [device, errors]);
  const set = (k: string, v: string) => { const q = new URLSearchParams(query); if (v) q.set(k, v); else q.delete(k); navigate("/app/activity" + (q.toString() ? "?" + q : "")); };

  return (
    <>
      <h1>Activity</h1>
      <div class="filters">
        <select value={device} onChange={(e) => set("device", (e.target as HTMLSelectElement).value)} aria-label="Device">
          <option value="">All devices</option>
          {devices.map((d) => <option value={d.id}>{d.id}</option>)}
        </select>
        <label><input type="checkbox" checked={errors} onChange={(e) => set("errors", (e.target as HTMLInputElement).checked ? "1" : "")} /> errors only</label>
      </div>
      {err && <div class="notice err">{err}</div>}
      {!data ? <p class="mut">Loading…</p> : (
        <>
          <h2>Requests</h2>
          {!data.audit.length && <p class="mut">Nothing here.</p>}
          <div class="log">
            {data.audit.map((a) => (
              <div class={"entry" + (a.ok ? "" : " err")}>
                <div class="l1"><span class="act">{a.action}</span><span class="mut">{a.device_id}</span><span class={a.ok ? "ok" : "bad"}>{a.ok ? "ok" : "error"}</span><span class="mut" style="margin-left:auto" title={a.ts}>{ago(a.ts)} · {a.duration_ms} ms</span></div>
                <div class="mut">{a.caller} · {a.tool}</div>
                {a.args && a.args !== "{}" && <div class="args">{a.args.slice(0, 160)}</div>}
                {!a.ok && a.error && <div class="bad">{a.error.slice(0, 240)}</div>}
              </div>
            ))}
          </div>
          <h2>Device events</h2>
          {!data.events.length && <p class="mut">No events.</p>}
          <div class="log">
            {data.events.map((ev) => (
              <div class="entry">
                <div class="l1"><span class={"act lv-" + (ev.level ?? "info")}>{ev.name}</span><span class="mut">{ev.device_id}</span><span class={"lv-" + (ev.level ?? "info")}>{ev.level ?? "info"}</span><span class="mut" style="margin-left:auto" title={ev.ts}>{ago(ev.ts)}</span></div>
                <div class="args">{JSON.stringify(ev.data).slice(0, 200)}</div>
              </div>
            ))}
          </div>
        </>
      )}
    </>
  );
}
