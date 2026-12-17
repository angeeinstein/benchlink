// All devices as cards: state, newest picture, live values, newest warning, and a stop button.
// The device page itself is still the classic one (it moves into the app next).
import { useEffect, useState } from "preact/hooks";
import { api, imageUrl, type DeviceSummary } from "../api";
import { ago, every, fmtNum } from "../util";

export function DevicesPage() {
  const [devices, setDevices] = useState<DeviceSummary[] | null>(null);
  const [err, setErr] = useState("");
  const [msg, setMsg] = useState<Record<string, string>>({});
  useEffect(() => every(3000, () => api.devices().then((d) => { setDevices(d); setErr(""); }, (e) => setErr(String(e)))), []);

  async function stop(id: string) {
    setMsg((m) => ({ ...m, [id]: "stopping…" }));
    const r = await api.estop(id);
    const res = "results" in r && r.results ? r.results[id] : r;
    setMsg((m) => ({ ...m, [id]: res && res.ok ? "stopped" : "stop FAILED: " + (res?.error ?? "unknown error") }));
  }

  if (!devices) return err ? <div class="notice err">{err}</div> : <p class="mut">Loading devices…</p>;
  return (
    <>
      <h1>Devices</h1>
      {err && <div class="notice err">{err}</div>}
      {!devices.length && <div class="empty">No devices yet. Add one in the <a href="/">classic dashboard</a> (device keys are managed there for now).</div>}
      <div class="cards">
        {devices.map((d) => {
          const chans = d.telemetry_channels.length ? d.telemetry_channels : Object.keys(d.telemetry_latest?.values ?? {}).map((name) => ({ name }));
          return (
            <section class="card dev" data-device={d.id}>
              <div class="head">
                <span class={"dot" + (d.online ? " on" : "")} title={d.online ? "online" : "offline"} />
                <a href={"/devices/" + encodeURIComponent(d.id)}>{d.id}</a>
                {d.read_only && <span class="mut" style="font-size:12px">read-only</span>}
              </div>
              <div class="meta mut">{[d.label, d.vendor && d.model ? d.vendor + " " + d.model : d.model].filter(Boolean).join(" · ") || "never connected"}
                {" · "}{d.online ? <span class="ok">online</span> : <>offline, seen {ago(d.last_seen)}</>}</div>
              {d.last_image_id != null && <img class="thumb" src={imageUrl(d.id, d.last_image_id)} alt={"last picture of " + d.id} loading="lazy" />}
              {d.telemetry_latest && (
                <div class="ros">
                  {chans.slice(0, 6).map((c) => (
                    <div class="ro" data-ch={c.name}><b>{fmtNum(d.telemetry_latest!.values[c.name])}{"unit" in c && c.unit ? <small>{c.unit}</small> : null}</b><span>{("label" in c && c.label) || c.name}</span></div>
                  ))}
                </div>
              )}
              {d.last_alert && <div class={"alert" + (d.last_alert.level === "alarm" ? " alarm" : "")} data-alert>{d.last_alert.level}: {d.last_alert.name} · {ago(d.last_alert.ts)}</div>}
              {msg[d.id] && <div class={msg[d.id].includes("FAILED") ? "bad" : "mut"} role="status">{msg[d.id]}</div>}
              <div class="actions">
                <a class="btn" href={"/devices/" + encodeURIComponent(d.id)}>Open</a>
                <button class="stop" onClick={() => stop(d.id)}>STOP</button>
              </div>
            </section>
          );
        })}
      </div>
    </>
  );
}
