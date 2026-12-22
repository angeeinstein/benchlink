// All devices as cards: state, newest picture, live values, newest warning, and a stop button.
import { AlertBanner } from "../components/AlertBanner";
import { useEffect, useState } from "preact/hooks";
import { api, imageUrl, type DeviceSummary } from "../api";
import { DeviceTypeSelect, guessType, NewKey, type DeviceType, type NewKeyInfo } from "../components/NewKey";
import { Pair } from "../components/Pair";
import { ago, errText, every, fmtChannel, isOnOff } from "../util";

export function DevicesPage() {
  const [devices, setDevices] = useState<DeviceSummary[] | null>(null);
  const [err, setErr] = useState("");
  const [msg, setMsg] = useState<Record<string, string>>({});
  useEffect(() => every(3000, () => api.devices().then((d) => { setDevices(d); setErr(""); }, (e) => setErr(errText(e)))), []);

  async function stop(id: string) {
    setMsg((m) => ({ ...m, [id]: "stopping…" }));
    const r = await api.estop(id);
    const res = "results" in r && r.results ? r.results[id] : r;
    const text = res && res.ok ? "Stopped ✓ " + new Date().toLocaleTimeString()
      : /offline/i.test(res?.error ?? "") ? "Offline: benchlink cannot reach it, check it on the bench."
      : "Stop FAILED: " + (res?.error ?? "unknown error");
    setMsg((m) => ({ ...m, [id]: text }));
  }

  const [newKey, setNewKey] = useState<NewKeyInfo | null>(null);
  const [adding, setAdding] = useState(false);

  if (!devices) return err ? <div class="notice err">{err}</div> : <p class="mut">Loading devices…</p>;
  return (
    <>
      <div class="pagehead"><h1>Devices</h1><button type="button" onClick={() => setAdding((x) => !x)} aria-expanded={adding}>+ Add device</button></div>
      {err && <div class="notice err">{err}</div>}
      {newKey && <NewKey info={newKey} onClose={() => setNewKey(null)} />}
      {adding && <AddDevice onAdded={(k) => { setNewKey(k); setAdding(false); api.devices().then(setDevices, () => {}); }}
        onPaired={() => api.devices().then(setDevices, () => {})} onCancel={() => setAdding(false)} />}
      {!devices.length && !adding && !newKey && (
        <div class="empty firstrun">
          <p><b>No devices yet.</b> Two steps to get started:</p>
          <ol>
            <li>Add a device here: a phone, tablet or scope with the benchlink app, or a PC with the agent, pairs with a link or QR code; an ESP32 gets a device key.</li>
            <li>Add benchlink to Claude as a connector with this address: <code>{location.origin + "/mcp"}</code></li>
          </ol>
          <button type="button" class="primary" onClick={() => setAdding(true)}>Add your first device</button>
        </div>
      )}
      <div class="cards">
        {byGateway(devices).map((d) => {
          const chans = d.telemetry_channels.length ? d.telemetry_channels : Object.keys(d.telemetry_latest?.values ?? {}).map((name) => ({ name }));
          return (
            <section class={"card dev" + (d.gateway_id ? " child" : "")} data-device={d.id} data-gateway={d.gateway_id ?? undefined}>
              <div class="head">
                <span class={"dot" + (d.online ? " on" : "")} title={d.online ? "online" : "offline"} />
                {/* the label (a person's name for it) is the title; the id (Claude's name for it) below */}
                <a href={"/app/devices/" + encodeURIComponent(d.id)}>{d.label || d.id}</a>
                {d.read_only && <span class="mut" style="font-size:12px">read-only</span>}
              </div>
              {d.gateway_id && <div class="mut small via">via <a href={"/app/devices/" + encodeURIComponent(d.gateway_id)}>{d.gateway_id}</a></div>}
              <div class="meta mut">{d.label && <span class="mono">{d.id}</span>}{d.label && " · "}{[d.vendor && d.model ? d.vendor + " " + d.model : d.model].filter(Boolean).join(" · ")}
                {d.model && " · "}{d.online ? <span class="ok">online</span> : d.last_seen ? <>offline, seen {ago(d.last_seen)}</> : <>waiting for its first connection</>}</div>
              {d.last_image_id != null && <img class="thumb" src={imageUrl(d.id, d.last_image_id)} alt={"last picture of " + d.id} loading="lazy" />}
              {d.telemetry_latest && (
                <div class="ros">
                  {chans.slice(0, 6).map((c) => (
                    <div class="ro" data-ch={c.name}><b>{fmtChannel(c.name, d.telemetry_latest!.values[c.name])}{"unit" in c && c.unit && !isOnOff(c.name) ? <small>{c.unit}</small> : null}</b><span>{("label" in c && c.label) || c.name}</span></div>
                  ))}
                </div>
              )}
              <AlertBanner id={d.id} alert={d.last_alert} onDismissed={() => api.devices().then(setDevices, () => {})} />
              {msg[d.id] && <div class={msg[d.id].includes("FAILED") ? "bad" : msg[d.id].startsWith("Stopped") ? "ok" : "mut"} role="status">{msg[d.id]}</div>}
              <div class="actions">
                <a class="btn" href={"/app/devices/" + encodeURIComponent(d.id)}>Open</a>
                {d.outputs && <button class="stop" onClick={() => stop(d.id)}>STOP</button>}
              </div>
            </section>
          );
        })}
      </div>
    </>
  );
}

/** Adding a device: one with the benchlink app pairs (a QR code); everything else gets a device key. */
/** Instruments right after the phone or PC they are plugged into (docs/DEVICE_MODEL.md section 2). */
export function byGateway<T extends { id: string; gateway_id: string | null }>(devices: T[]): T[] {
  const ids = new Set(devices.map((d) => d.id));
  const top = devices.filter((d) => !d.gateway_id || !ids.has(d.gateway_id));
  return top.flatMap((g) => [g, ...devices.filter((d) => d.gateway_id === g.id)]);
}

function AddDevice({ onAdded, onPaired, onCancel }: { onAdded: (k: NewKeyInfo) => void; onPaired: (id: string) => void; onCancel: () => void }) {
  const [kind, setKind] = useState<"app" | "key">("app");
  return (
    <>
      <section class="card adddev">
        <h2>Add a device</h2>
        <div class="kinds" role="group" aria-label="What do you want to add?">
          <button type="button" class="kind" aria-pressed={kind === "app"} onClick={() => setKind("app")} data-kind="app"><b>Phone, tablet, scope or PC</b><span>the benchlink app or the PC agent: pairs with a link or QR code</span></button>
          <button type="button" class="kind" aria-pressed={kind === "key"} onClick={() => setKind("key")} data-kind="key"><b>With a device key</b><span>ESP32, own firmware</span></button>
        </div>
        {kind === "key" && <KeyDevice onAdded={onAdded} onCancel={onCancel} />}
      </section>
      {kind === "app" && <Pair onPaired={onPaired} onClose={onCancel} />}
    </>
  );
}

function KeyDevice({ onAdded, onCancel }: { onAdded: (k: NewKeyInfo) => void; onCancel: () => void }) {
  const [id, setId] = useState("");
  const [label, setLabel] = useState("");
  const [type, setType] = useState<DeviceType | "">("");
  const [err, setErr] = useState("");
  const [busy, setBusy] = useState(false);
  async function submit(ev: Event) {
    ev.preventDefault();
    setBusy(true);
    try {
      const r = await api.addDevice(id.trim(), label.trim());
      if (r.ok && "key" in r) onAdded({ device_id: r.device_id, key: r.key, label: r.label, hub_url: r.hub_url, type: type || guessType(r.device_id) });
      else setErr(r.error ?? "failed");
    } finally { setBusy(false); }
  }
  return (
      <form onSubmit={submit}>
        <label>What is it? <DeviceTypeSelect value={type || guessType(id)} onChange={setType} /></label>
        <label>Device id <input type="text" value={id} onInput={(e) => setId((e.target as HTMLInputElement).value.toLowerCase())} placeholder="e.g. mho934" pattern="[a-z0-9][a-z0-9_\-]{0,63}" required autoFocus autocapitalize="off" autocorrect="off" spellcheck={false} /></label>
        <label>Label (optional) <input type="text" value={label} onInput={(e) => setLabel((e.target as HTMLInputElement).value)} placeholder="e.g. scope on the left bench" maxLength={100} /></label>
        {err && <div class="bad" role="alert">{err}</div>}
        <span class="mut small">The id is the device's name in benchlink and for Claude: lowercase letters, digits, '-' and '_'.</span>
        <div class="row"><button class="primary" disabled={busy}>Add device</button><button type="button" onClick={onCancel}>Cancel</button></div>
      </form>
  );
}
