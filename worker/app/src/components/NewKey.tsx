// A device key that was just created: shown once, with copy, and the agent config file built in
// the browser (nothing is sent anywhere): a complete agent.toml with the hub address and this one
// device, for "Import device file…" in the agent window. The device type decides the driver lines.
import { useEffect, useMemo, useState } from "preact/hooks";

export interface NewKeyInfo { device_id: string; key: string; label?: string; hub_url: string }

const TYPES = [
  ["rigol_mho", "Rigol MHO900 oscilloscope"],
  ["rigol_mho_app", "Rigol MHO900, benchlink app on the scope itself"],
  ["rigol_sim", "Simulated Rigol scope (built into the agent)"],
  ["scpi_raw", "Other SCPI instrument"],
  ["sim_psu", "Simulated power supply"],
  ["camera", "Camera (webcam, Raspberry Pi camera)"],
  ["camera_app", "Camera: Android phone with the benchlink app"],
] as const;
type DeviceType = (typeof TYPES)[number][0];

const q = (s: string) => '"' + s.replace(/\\/g, "\\\\").replace(/"/g, '\\"').replace(/\n/g, "\\n").replace(/\r/g, "\\r").replace(/\t/g, "\\t") + '"';

export function guessType(id: string): DeviceType {
  return /cam/.test(id) ? (/phone|android/.test(id) ? "camera_app" : "camera") : /psu|supply/.test(id) ? "sim_psu" : /sim/.test(id) ? "rigol_sim" : "rigol_mho";
}

export function agentConfig(k: NewKeyInfo, t: DeviceType, today = new Date().toISOString().slice(0, 10)): string {
  const app = t === "rigol_mho_app" || t === "camera_app";
  const L = [
    "# benchlink agent config for device " + q(k.device_id) + ", downloaded " + today,
    app
      ? (t === "camera_app"
        ? "# For the benchlink app on the phone: open it there with Import configuration, or use the setup script (android/README.md)."
        : "# For the benchlink app on the scope: hand it over with the setup script (android/README.md).")
      : "# Import it in the benchlink agent window (Import device file...), or use it as agent.toml.",
    "# It contains the device key: keep it private and delete it after importing.",
    "",
    "[hub]",
    "url = " + q(k.hub_url),
    "",
    "[[device]]",
    "id = " + q(k.device_id),
    "driver = " + q(t === "rigol_sim" || t === "rigol_mho_app" ? "rigol_mho" : t === "camera_app" ? "camera" : t),
    "key = " + q(k.key),
  ];
  if (k.label) L.push("description = " + q(k.label));
  if (t === "rigol_mho_app") L.push('host = "127.0.0.1"   # the scope itself: the app runs on it', "port = 5555", "# remote_screen = true   # the scope's screen in the dashboard (docs/SETUP.md section 10)");
  if (t === "rigol_mho" || t === "scpi_raw") L.push('host = ""            # the instrument IP address: fill in here or in the agent window', "port = 5555");
  if (t === "rigol_sim") L.push("simulate = true      # built-in simulated scope, no instrument needed");
  if (t === "sim_psu") L.push("", "[device.options]", "v_limit = 25", "i_limit = 5");
  if (t === "camera_app") L.push("", "[device.options]", 'device = "back"       # back, front, back2, ...: or choose it in the app (Camera section)', "width = 1280", "height = 720");
  if (t === "camera") L.push("", "[device.options]", 'backend = "auto"      # webcam via ffmpeg, Raspberry Pi camera via rpicam, or "sim"', 'device = ""           # which camera: see  benchlink-agent cameras', "width = 1280", "height = 720");
  return L.join("\n") + "\n";
}

export function NewKey({ info, onClose }: { info: NewKeyInfo; onClose: () => void }) {
  const [type, setType] = useState<DeviceType>(guessType(info.device_id));
  const [copied, setCopied] = useState(false);
  const href = useMemo(() => URL.createObjectURL(new Blob([agentConfig(info, type)], { type: "application/toml" })), [info, type]);
  useEffect(() => () => URL.revokeObjectURL(href), [href]);
  async function copy() {
    try { await navigator.clipboard.writeText(info.key); setCopied(true); setTimeout(() => setCopied(false), 2000); }
    catch { /* no clipboard (e.g. plain http): the key can still be selected */ }
  }
  return (
    <section class="card newkey" role="alert">
      <h2>New key for <span class="mono">{info.device_id}</span></h2>
      <p>Copy it now: it is shown only once and cannot be recovered.</p>
      <div class="keybox"><code class="key" data-key>{info.key}</code><button type="button" onClick={copy}>{copied ? "Copied" : "Copy"}</button></div>
      <div class="agentcfg">
        <label>Device type <select value={type} onChange={(e) => setType((e.target as HTMLSelectElement).value as DeviceType)}>{TYPES.map(([v, l]) => <option value={v}>{l}</option>)}</select></label>
        <a class="btn primary" download={`benchlink-${info.device_id}.toml`} href={href}>Download agent config</a>
      </div>
      <p class="mut small">{type === "rigol_mho_app" || type === "camera_app"
        ? <>Then {type === "camera_app" ? <>download it on the phone and open it with <b>Import configuration…</b> in the benchlink app, or hand it over</> : "hand it to the app on the scope"} with the setup script (<a href="https://github.com/angeeinstein/benchlink/blob/main/android/README.md" target="_blank" rel="noopener">how</a>).</>
        : <>Then use <b>Import device file…</b> in the benchlink agent window.</>} The file contains the key: delete it after importing. Or put the key into <code>agent.toml</code> yourself (<code>key = "…"</code>, <code>key_env</code> or <code>key_file</code>). Revoke an older key once the agent uses this one.</p>
      <div class="row"><button type="button" onClick={onClose}>Done, I have stored the key</button></div>
    </section>
  );
}
