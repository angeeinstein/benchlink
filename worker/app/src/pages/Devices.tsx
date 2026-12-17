// All devices as cards: state, newest picture, live values, newest warning, and a stop button.
import { useEffect, useState } from "preact/hooks";
import { api, imageUrl, type DeviceSummary } from "../api";
import { NewKey, type NewKeyInfo } from "../components/NewKey";
import { ago, every, fmtChannel, isOnOff } from "../util";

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

  const [newKey, setNewKey] = useState<NewKeyInfo | null>(null);
  const [adding, setAdding] = useState(false);

  if (!devices) return err ? <div class="notice err">{err}</div> : <p class="mut">Loading devices…</p>;
  return (
    <>
      <div class="pagehead"><h1>Devices</h1><button type="button" onClick={() => setAdding((x) => !x)} aria-expanded={adding}>+ Add device</button></div>
      {err && <div class="notice err">{err}</div>}
      {newKey && <NewKey info={newKey} onClose={() => setNewKey(null)} />}
      {adding && <AddDevice onAdded={(k) => { setNewKey(k); setAdding(false); api.devices().then(setDevices, () => {}); }} onCancel={() => setAdding(false)} />}
      {!devices.length && !adding && !newKey && <div class="empty">No devices yet. <button type="button" class="primary" onClick={() => setAdding(true)}>Add your first device</button></div>}
      <div class="cards">
        {devices.map((d) => {
          const chans = d.telemetry_channels.length ? d.telemetry_channels : Object.keys(d.telemetry_latest?.values ?? {}).map((name) => ({ name }));
          return (
            <section class="card dev" data-device={d.id}>
              <div class="head">
                <span class={"dot" + (d.online ? " on" : "")} title={d.online ? "online" : "offline"} />
                <a href={"/app/devices/" + encodeURIComponent(d.id)}>{d.id}</a>
                {d.read_only && <span class="mut" style="font-size:12px">read-only</span>}
              </div>
              <div class="meta mut">{[d.label, d.vendor && d.model ? d.vendor + " " + d.model : d.model].filter(Boolean).join(" · ") || "never connected"}
                {" · "}{d.online ? <span class="ok">online</span> : <>offline, seen {ago(d.last_seen)}</>}</div>
              {d.last_image_id != null && <img class="thumb" src={imageUrl(d.id, d.last_image_id)} alt={"last picture of " + d.id} loading="lazy" />}
              {d.telemetry_latest && (
                <div class="ros">
                  {chans.slice(0, 6).map((c) => (
                    <div class="ro" data-ch={c.name}><b>{fmtChannel(c.name, d.telemetry_latest!.values[c.name])}{"unit" in c && c.unit && !isOnOff(c.name) ? <small>{c.unit}</small> : null}</b><span>{("label" in c && c.label) || c.name}</span></div>
                  ))}
                </div>
              )}
              {d.last_alert && <div class={"alert" + (d.last_alert.level === "alarm" ? " alarm" : "")} data-alert>{d.last_alert.level}: {d.last_alert.name} · {ago(d.last_alert.ts)}</div>}
              {msg[d.id] && <div class={msg[d.id].includes("FAILED") ? "bad" : "mut"} role="status">{msg[d.id]}</div>}
              <div class="actions">
                <a class="btn" href={"/app/devices/" + encodeURIComponent(d.id)}>Open</a>
                <button class="stop" onClick={() => stop(d.id)}>STOP</button>
              </div>
            </section>
          );
        })}
      </div>
    </>
  );
}

function AddDevice({ onAdded, onCancel }: { onAdded: (k: NewKeyInfo) => void; onCancel: () => void }) {
  const [id, setId] = useState("");
  const [label, setLabel] = useState("");
  const [err, setErr] = useState("");
  const [busy, setBusy] = useState(false);
  async function submit(ev: Event) {
    ev.preventDefault();
    setBusy(true);
    try {
      const r = await api.addDevice(id.trim(), label.trim());
      if (r.ok && "key" in r) onAdded({ device_id: r.device_id, key: r.key, label: r.label, hub_url: r.hub_url });
      else setErr(r.error ?? "failed");
    } finally { setBusy(false); }
  }
  return (
    <section class="card adddev">
      <h2>Add a device</h2>
      <form onSubmit={submit}>
        <label>Device id <input type="text" value={id} onInput={(e) => setId((e.target as HTMLInputElement).value.toLowerCase())} placeholder="e.g. mho934" pattern="[a-z0-9][a-z0-9_\-]{0,63}" required autoFocus autocapitalize="off" autocorrect="off" spellcheck={false} /></label>
        <label>Label (optional) <input type="text" value={label} onInput={(e) => setLabel((e.target as HTMLInputElement).value)} placeholder="e.g. scope on the left bench" maxLength={100} /></label>
        {err && <div class="bad" role="alert">{err}</div>}
        <div class="row"><button class="primary" disabled={busy}>Add device and create key</button><button type="button" onClick={onCancel}>Cancel</button></div>
        <span class="mut small">Lowercase letters, digits, '-' and '_'. The key is shown once; the device connects with it.</span>
      </form>
    </section>
  );
}
