// Managing one device: read-only mode, who may run what, its keys (new, revoke) and deleting it.
import { useEffect, useRef, useState } from "preact/hooks";
import { api, type Access, type ActionSpec, type DeviceDetail } from "../api";
import { NewKey, type NewKeyInfo } from "../components/NewKey";
import { navigate } from "../router";
import { ago } from "../util";
import { ACCESS_LABEL as LABEL, human } from "../labels";

const CHOICES: Access[] = ["normal", "explicit", "dashboard"];
/** Everything without a category: an instrument's own actions and raw SCPI (worker/src/protocol.ts). */
const REST = "*";

export function Manage({ d, readOnly, onChange }: { d: DeviceDetail; readOnly: boolean; onChange: () => void }) {
  const id = d.device.id;
  const [msg, setMsg] = useState<{ text: string; err?: boolean } | null>(null);
  const [newKey, setNewKey] = useState<NewKeyInfo | null>(null);
  const [busy, setBusy] = useState(false);
  const [name, setName] = useState(d.device.label);
  // renamed elsewhere meanwhile: follow it, unless somebody is typing here
  const shown = useRef(d.device.label);
  useEffect(() => { setName((n) => (n === shown.current ? d.device.label : n)); shown.current = d.device.label; }, [d.device.label]);
  const done = (r: { ok: boolean; error?: string }, text: string) => {
    setMsg(r.ok ? { text } : { text: r.error ?? "failed", err: true });
    onChange();
  };
  async function rename(e: Event) {
    e.preventDefault();
    setBusy(true);
    try {
      const r = await api.setLabel(id, name);
      const now = ("label" in r && r.label) || "";
      if (r.ok) setName(now);
      done(r, now ? `${id} is now shown as “${now}”.` : `${id} is shown with its id.`);
    } finally { setBusy(false); }
  }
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
  const others = actions.filter((a) => !a.category);
  // beside categories (a phone) only where something in it could be the AI agents' to change: not for get_info alone
  const rest = !!d.manifest && (d.manifest.supports_scpi || (categories.length ? others.some((a) => a.mutating && !["dashboard", "none"].includes(a.access_min ?? a.access_default ?? a.access ?? "normal")) || others.some((a) => a.access_default) || REST in (d.category_access ?? {}) : others.length > 0));

  return (
    <section class="card manage" id="manage">
      <h2>Manage device</h2>
      {msg && <div class={"notice" + (msg.err ? " err" : "")} role="status">{msg.text}</div>}
      {newKey && <NewKey info={newKey} onClose={() => setNewKey(null)} />}

      <h3>Name</h3>
      <form class="mrow" data-rename onSubmit={rename}>
        <input type="text" value={name} maxLength={100} placeholder={id} aria-label="Name" onInput={(e) => setName((e.target as HTMLInputElement).value)} />
        <button type="submit" disabled={busy || name.trim() === d.device.label}>Rename</button>
        <span class="mut small">Shown in this dashboard and to AI agents. Its id stays <code>{id}</code>, because the device signs in with it; for another id, pair it again.</span>
      </form>

      <h3>Access</h3>
      <div class="mrow">
        <span>{readOnly ? <><b>Read-only</b>: AI agents and this page can only read.</> : <><b>Read/write</b>: AI agents and this page may change the instrument.</>}</span>
        <button type="button" disabled={busy} onClick={toggleRo} data-ro>{readOnly ? "Allow writes" : "Make read-only"}</button>
      </div>

      {(categories.length > 0 || rest) && (
        <div class="perms" data-permissions>
          <h3>AI agents</h3>
          <p class="mut small">What AI agents (Claude or any other MCP client) may use. You, in this dashboard, may always use everything. The emergency stop always works.</p>
          {categories.map((c) => <CategoryRow id={id} category={c} label={CATEGORY_LABEL[c] ?? human(c)} actions={actions.filter((a) => a.category === c)} set={d.category_access?.[c]} onDone={done} />)}
          {rest && <CategoryRow id={id} category={REST} label={categories.length ? "Everything else" : "This device"} actions={others} set={d.category_access?.[REST]} scpi={d.manifest?.supports_scpi ? d.scpi_access ?? "normal" : undefined} onDone={done} />}
        </div>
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

const CATEGORY_LABEL: Record<string, string> = { camera: "Camera", microphone: "Microphone", sensors: "Sensors", location: "Position (GPS)", generator: "Sound output", bluetooth: "Bluetooth", measure: "Measurements", sessions: "Session recordings" };

/** One choice for AI agents: everything of a kind (e.g. the camera), or an instrument as a whole. */
function CategoryRow({ id, category, label, actions, set, scpi, onDone }: { id: string; category: string; label: string; actions: ActionSpec[]; set?: Access; scpi?: Access; onDone: (r: { ok: boolean; error?: string }, text: string) => void }) {
  const floor = (a: ActionSpec) => a.access_min ?? a.access_default ?? a.access ?? "normal";
  // set one by one in an earlier version, or by the camera's switch on a device without categories
  const value = set ?? (actions.some((a) => (a.access ?? "normal") !== floor(a)) || (scpi && scpi !== "normal") ? "custom" : "normal");
  async function change(v: string) {
    if (v === "custom") return;
    // free is the default: nothing stored for it
    const r = await api.setCategoryAccess(id, category, v === "normal" ? null : (v as Access));
    onDone(r, `${label}, for AI agents: ${LABEL[v as Access]}.`);
  }
  const strict = actions.filter((a) => floor(a) !== "normal");
  const help = value === "explicit" && category === REST ? "Reading stays free; anything that changes the instrument only when you ask for it."
    : value === "explicit" ? "Only when you ask for it in the conversation."
    : value === "dashboard" ? "AI agents cannot use it." : value === "none" ? "Nobody can use it through benchlink, not even you here." : "";
  return (
    <div class="accblock" data-category={category}>
      <label class="accrow">
        <span class="accname">{label} <span class="mut small">{actions.map((a) => a.ui?.label ?? human(a.name)).join(", ")}{scpi ? (actions.length ? ", " : "") + "raw SCPI" : ""}</span></span>
        <select value={value} onChange={(e) => change((e.target as HTMLSelectElement).value)}>
          {CHOICES.map((x) => <option value={x}>{LABEL[x]}</option>)}
          {value === "none" && <option value="none">{LABEL.none}</option>}
          {value === "custom" && <option value="custom">Set one by one</option>}
        </select>
      </label>
      {help && <p class="mut small">{help}</p>}
      {strict.length > 0 && <p class="mut small" data-strict>The device itself is stricter with: {strict.map((a) => `${a.ui?.label ?? human(a.name)} (${LABEL[floor(a)]})`).join(", ")}.</p>}
    </div>
  );
}
