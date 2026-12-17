// Who did what: the audit log (Claude's and the dashboard's requests) and device events.
// Quick filters (who, errors, device); identical requests in a row are folded into one line
// (e.g. the dashboard reading a supply's state several times); "Show more" loads older ones.
import { useEffect, useState } from "preact/hooks";
import { api, type AuditRow, type DeviceSummary, type EventRow } from "../api";
import { navigate } from "../router";
import { foldRuns, whenText, whoText } from "../activityText";
import { ago } from "../util";

const LIMITS = [50, 100, 200, 500];
const WHO = [["", "Everyone"], ["claude", "Claude"], ["dashboard", "Dashboard"]] as const;

export function ActivityPage({ query }: { query: URLSearchParams }) {
  const device = query.get("device") ?? "", errors = query.get("errors") === "1";
  const who = query.get("source") === "claude" || query.get("source") === "dashboard" ? query.get("source")! : "";
  const [limit, setLimit] = useState(LIMITS[0]);
  const [data, setData] = useState<{ audit: AuditRow[]; events: EventRow[] } | null>(null);
  const [devices, setDevices] = useState<DeviceSummary[]>([]);
  const [err, setErr] = useState("");
  useEffect(() => { api.devices().then(setDevices, () => {}); }, []);
  // other filters: the rows shown so far belong to the old ones (only "Show more" keeps them)
  useEffect(() => { setLimit(LIMITS[0]); setData(null); }, [device, errors, who]);
  // only the answer for the current filters is shown, even when an older one arrives later
  useEffect(() => {
    let current = true;
    setErr("");
    api.activity({ device, errors, source: who, limit }).then((d) => { if (current) setData(d); }, (e) => { if (current) setErr(String(e)); });
    return () => { current = false; };
  }, [device, errors, who, limit]);
  const set = (k: string, v: string) => { const q = new URLSearchParams(query); if (v) q.set(k, v); else q.delete(k); navigate("/app/activity" + (q.toString() ? "?" + q : "")); };
  const groups = data ? foldRuns(data.audit) : [];
  const more = data && data.audit.length >= limit && limit < LIMITS[LIMITS.length - 1];

  return (
    <>
      <h1>Activity</h1>
      <div class="filters">
        <div class="chips" role="group" aria-label="Who">
          {WHO.map(([v, label]) => <button type="button" class={"chip" + (who === v ? " on" : "")} aria-pressed={who === v} onClick={() => set("source", v)}>{label}</button>)}
          <button type="button" class={"chip" + (errors ? " on bad" : "")} aria-pressed={errors} onClick={() => set("errors", errors ? "" : "1")}>Errors only</button>
        </div>
        <select value={device} onChange={(e) => set("device", (e.target as HTMLSelectElement).value)} aria-label="Device">
          <option value="">All devices</option>
          {devices.map((d) => <option value={d.id}>{d.id}</option>)}
        </select>
      </div>
      {err && <div class="notice err">{err}</div>}
      {!data ? <p class="mut">Loading…</p> : (
        <>
          <h2>Requests</h2>
          {!data.audit.length && <p class="mut">Nothing here.</p>}
          <div class="log">
            {groups.map(({ row: a, count, oldest }) => (
              <div class={"entry" + (a.ok ? "" : " err")} data-count={count}>
                <div class="l1">
                  <span class="act">{a.action}</span>
                  {count > 1 && <span class="badge" title={`${count} identical requests in a row`}>×{count}</span>}
                  <span class="mut">{a.device_id}</span>
                  <span class={a.ok ? "ok" : "bad"}>{a.ok ? "ok" : "error"}</span>
                  <span class="mut" style="margin-left:auto" title={a.ts}>{whenText(a.ts, oldest, count, a.duration_ms)}</span>
                </div>
                <div class="mut">{whoText(a)}</div>
                {a.args && a.args !== "{}" && <div class="args">{a.args.slice(0, 160)}</div>}
                {!a.ok && a.error && <div class="bad">{a.error.slice(0, 240)}</div>}
              </div>
            ))}
          </div>
          {more && <div class="row" style="justify-content:center;margin-top:10px"><button type="button" onClick={() => setLimit(LIMITS[LIMITS.indexOf(limit) + 1])}>Show more</button></div>}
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
