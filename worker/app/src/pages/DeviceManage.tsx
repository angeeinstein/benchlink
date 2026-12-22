// Managing one device: read-only mode, who may run what, its keys (new, revoke) and deleting it.
import { useState } from "preact/hooks";
import { api, type Access, type ActionSpec, type DeviceDetail } from "../api";
import { NewKey, type NewKeyInfo } from "../components/NewKey";
import { navigate } from "../router";
import { ago } from "../util";
import { ACCESS_LABEL as LABEL, human } from "../labels";

const ORDER: Access[] = ["normal", "explicit", "dashboard", "none"];

export function Manage({ d, readOnly, onChange }: { d: DeviceDetail; readOnly: boolean; onChange: () => void }) {
  const id = d.device.id;
  const [msg, setMsg] = useState<{ text: string; err?: boolean } | null>(null);
  const [newKey, setNewKey] = useState<NewKeyInfo | null>(null);
  const [busy, setBusy] = useState(false);
  const done = (r: { ok: boolean; error?: string }, text: string) => {
    setMsg(r.ok ? { text } : { text: r.error ?? "failed", err: true });
    onChange();
  };
  async function toggleRo() {
    setBusy(true);
    try { done(await api.setReadOnly(id, !readOnly), `${id} is now ${readOnly ? "read/write" : "read-only"}.`); } finally { setBusy(false); }
  }
  async function createKey() {
    setBusy(true);
    try {
      const r = await api.newKey(id);
      if (r.ok && "key" in r) { setNewKey({ device_id: r.device_id, key: r.key, label: r.label, hub_url: r.hub_url, existing: true }); setMsg(null); onChange(); }
      else setMsg({ text: r.error ?? "failed", err: true });
    } finally { setBusy(false); }
  }
  async function revoke(keyId: string) {
    if (!confirm("Revoke this key? The device is disconnected immediately if it uses it.")) return;
    const r = await api.revokeKey(keyId);
    done(r, "Key revoked" + ("disconnected" in r && r.disconnected ? "; the device was disconnected." : "."));
  }
  async function remove() {
    if (!confirm(`Delete device ${id}, its keys and its measurement history? Instruments plugged into it (added by it) are deleted too.`)) return;
    const r = await api.deleteDevice(id);
    if (r.ok) navigate("/app/devices"); else setMsg({ text: r.error ?? "failed", err: true });
  }
  const keys = d.keys.filter((k) => !k.revoked_at);
  const actions = (d.manifest?.actions ?? []).filter((a) => a.name !== "emergency_stop");
  const categories = [...new Set(actions.map((a) => a.category).filter((c): c is string => !!c))];

  return (
    <section class="card manage" id="manage">
      <h2>Manage device</h2>
      {msg && <div class={"notice" + (msg.err ? " err" : "")} role="status">{msg.text}</div>}
      {newKey && <NewKey info={newKey} onClose={() => setNewKey(null)} />}

      <h3>Access</h3>
      <div class="mrow">
        <span>{readOnly ? <><b>Read-only</b>: AI agents and this page can only read.</> : <><b>Read/write</b>: AI agents and this page may change the instrument.</>}</span>
        <button type="button" disabled={busy} onClick={toggleRo} data-ro>{readOnly ? "Allow writes" : "Make read-only"}</button>
      </div>

      {categories.length > 0 && (
        <div class="perms" data-permissions>
          <h3>Permissions</h3>
          <p class="mut small">For AI agents, one setting for everything of a kind, e.g. all of the camera: {LABEL.normal} (the default), {LABEL.explicit} or {LABEL.dashboard}. Each action stays within what the device allows. A person in this dashboard may use everything the device offers.</p>
          {categories.map((c) => <CategoryRow id={id} category={c} actions={actions.filter((a) => a.category === c)} set={d.category_access?.[c]} onDone={done} />)}
        </div>
      )}

      {actions.length > 0 && (
        <details class="group">
          <summary>Who may run what <span class="mut">({actions.filter((a) => a.access_default).length ? actions.filter((a) => a.access_default).length + " changed by you" : "all at the device's defaults"})</span></summary>
          <p class="mut small">Stricter than the device's own level is always possible; looser only as far as the device allows (e.g. a camera's free mode). Changes are in the audit log. The emergency stop is always allowed.</p>
          <div class="acctable">{actions.map((a) => <AccessRow id={id} a={a} onDone={done} />)}</div>
        </details>
      )}

      <h3>Device keys</h3>
      {!keys.length && <p class="bad">No active key: the device cannot connect. Create one below.</p>}
      <div class="keys">
        {keys.map((k, i) => (
          <div class={"keyrow" + (i > 0 ? " old" : "")} data-keyid={k.id}>
            <div><code>{k.key_prefix}…</code> {i === 0 ? <span class="badge">newest</span> : <span class="badge bad" title="An older key: revoke it once the agent uses the newest key.">older key</span>}</div>
            <div class="mut small">created {ago(k.created_at)} by {k.created_by} · used {ago(k.last_used_at)}</div>
            <button type="button" onClick={() => revoke(k.id)}>Revoke</button>
          </div>
        ))}
      </div>
      <div class="mrow">
        <button type="button" disabled={busy} onClick={createKey}>New key</button>
        <span class="mut small">The old key keeps working until you revoke it, so the agent can be switched without downtime.</span>
      </div>

      <h3>Delete</h3>
      <div class="mrow">
        <button type="button" class="danger" onClick={remove}>Delete device</button>
        <span class="mut small">Removes the device, its keys and its measurement history, and the instruments it added. The audit log is kept.</span>
      </div>
    </section>
  );
}

const CATEGORY_LABEL: Record<string, string> = { camera: "Camera", microphone: "Microphone", sensors: "Sensors", location: "Position (GPS)" };

/** One category's setting: the device's own levels, one level for all, or set per action below. */
function CategoryRow({ id, category, actions, set, onDone }: { id: string; category: string; actions: ActionSpec[]; set?: Access; onDone: (r: { ok: boolean; error?: string }, text: string) => void }) {
  const label = CATEGORY_LABEL[category] ?? human(category);
  const value = set ?? (actions.some((a) => a.access_default) ? "custom" : "default");
  async function change(v: string) {
    if (v === "custom") return;
    const r = await api.setCategoryAccess(id, category, v === "default" ? null : (v as Access));
    onDone(r, `${label}: ${v === "default" ? "the default (free where the device allows it)" : LABEL[v as Access]}.`);
  }
  return (
    <label class="accrow" data-category={category}>
      <span class="accname">{label} <span class="mut small">{actions.map((a) => a.name).join(", ")}</span></span>
      <select value={value} onChange={(e) => change((e.target as HTMLSelectElement).value)}>
        <option value="default">Default (free where the device allows it)</option>
        {ORDER.map((x) => <option value={x}>{LABEL[x]}</option>)}
        {value === "custom" && <option value="custom">Set per action (below)</option>}
      </select>
    </label>
  );
}

function AccessRow({ id, a, onDone }: { id: string; a: ActionSpec; onDone: (r: { ok: boolean; error?: string }, text: string) => void }) {
  const current = a.access ?? "normal";
  const declared = a.access_default ?? current;
  const floor = a.access_min ?? declared;
  const options = ORDER.filter((x) => ORDER.indexOf(x) >= ORDER.indexOf(floor));
  async function set(v: Access) {
    // the loosest level the device allows is the default (free for AI agents): no choice stored for it
    const r = await api.setAccess(id, a.name, v === floor ? null : v);
    onDone(r, `${a.ui?.label ?? human(a.name)}: ${LABEL[("access" in r && r.access) || v]}.`);
  }
  return (
    <label class="accrow" data-access={a.name}>
      <span class="accname" title={a.name}>{a.ui?.label ?? human(a.name)} <span class="mono mut small">{a.name}</span>{a.access_default && <span class="badge">your setting</span>}</span>
      <select value={current} onChange={(e) => set((e.target as HTMLSelectElement).value as Access)}>
        {options.map((x) => <option value={x}>{LABEL[x]}{x === floor ? " (default)" : ""}</option>)}
      </select>
    </label>
  );
}
