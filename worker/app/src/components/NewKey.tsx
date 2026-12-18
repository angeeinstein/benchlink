// A device key that was just created: shown once, with copy, and the agent config file built in
// the browser (nothing is sent anywhere): a complete agent.toml with the hub address and this one
// device, for "Import device file…" in the agent window. The device type decides the driver lines.
import { useEffect, useMemo, useState } from "preact/hooks";

export interface NewKeyInfo { device_id: string; key: string; label?: string; hub_url: string; type?: DeviceType; existing?: boolean }

const TYPES = [
  ["rigol_mho", "Rigol MHO900 oscilloscope, through a PC (benchlink agent)"],
  ["rigol_mho_app", "Rigol MHO900 oscilloscope, benchlink app on the scope itself"],
  ["scpi_raw", "Other SCPI instrument, through a PC"],
  ["camera_app", "Camera: Android phone with the benchlink app"],
  ["camera", "Camera on a PC (webcam, Raspberry Pi camera)"],
  ["sensors_app", "Sensors: Android phone with the benchlink app (level, motion, light)"],
  ["microphone_app", "Microphone: Android phone with the benchlink app (recordings, sound level)"],
  ["serial_app", "Serial instrument on a phone's USB port (USB serial adapter, benchlink app)"],
  ["rigol_sim", "Simulated Rigol scope (for testing, no instrument)"],
  ["sim_psu", "Simulated power supply (for testing)"],
  ["sim_sensors", "Simulated phone sensors (for testing)"],
  ["sim_microphone", "Simulated microphone (for testing)"],
] as const;
const TESTING = new Set(["rigol_sim", "sim_psu", "sim_sensors", "sim_microphone"]);
export type DeviceType = (typeof TYPES)[number][0];

const q = (s: string) => '"' + s.replace(/\\/g, "\\\\").replace(/"/g, '\\"').replace(/\n/g, "\\n").replace(/\r/g, "\\r").replace(/\t/g, "\\t") + '"';

export function guessType(id: string): DeviceType {
  return /cam/.test(id) ? (/phone|android/.test(id) ? "camera_app" : "camera") : /level|sensor|tilt/.test(id) ? "sensors_app" : /mic|audio|sound/.test(id) ? (/sim/.test(id) ? "sim_microphone" : "microphone_app") : /serial|uart|usb/.test(id) ? "serial_app" : /psu|supply/.test(id) ? "sim_psu" : /sim/.test(id) ? "rigol_sim" : "rigol_mho";
}

export function agentConfig(k: NewKeyInfo, t: DeviceType, today = new Date().toISOString().slice(0, 10)): string {
  const app = t === "rigol_mho_app" || t === "camera_app" || t === "sensors_app" || t === "microphone_app" || t === "serial_app";
  const L = [
    "# benchlink agent config for device " + q(k.device_id) + ", downloaded " + today,
    app
      ? (t === "camera_app" || t === "sensors_app" || t === "microphone_app" || t === "serial_app"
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
    "driver = " + q(t === "rigol_sim" || t === "rigol_mho_app" ? "rigol_mho" : t === "camera_app" ? "camera" : t === "sensors_app" ? "sensors" : t === "microphone_app" ? "microphone" : t === "serial_app" ? "serial" : t),
    "key = " + q(k.key),
  ];
  if (k.label) L.push("description = " + q(k.label));
  if (t === "rigol_mho_app") L.push('host = "127.0.0.1"   # the scope itself: the app runs on it', "port = 5555", "# remote_screen = true   # the scope's screen in the dashboard (docs/SETUP.md section 10)");
  if (t === "rigol_mho" || t === "scpi_raw") L.push('host = ""            # the instrument IP address: fill in here or in the agent window', "port = 5555");
  if (t === "rigol_sim") L.push("simulate = true      # built-in simulated scope, no instrument needed");
  if (t === "sim_psu") L.push("", "[device.options]", "v_limit = 25", "i_limit = 5");
  if (t === "serial_app") L.push("", "[device.options]", "baud = 9600           # data_bits = 8, parity = \"none\", stop_bits = 1", 'usb = ""              # which adapter, \"VID:PID\" (e.g. \"10c4:ea60\"); empty: the first one found', "scpi = true           # false for a device that is not SCPI (read_lines, send_line, query_line)", "# emergency_stop_commands = [\"OUTP OFF\"]");
  if (t === "microphone_app") L.push("", "[device.options]", "sample_rate = 16000   # recordings: 8000, 16000, 22050, 44100 or 48000", "level = false         # true: the sound level as live values (listens a moment per sample)");
  if (t === "sensors_app") L.push("", "[device.options]", "location = false      # true: Claude may ask for the phone's position (GPS), like a picture");
  if (t === "camera_app") L.push("", "[device.options]", 'device = "back"       # back, front, back2, ...: or choose it in the app (Camera section)', "width = 1280", "height = 720");
  if (t === "camera") L.push("", "[device.options]", 'backend = "auto"      # webcam via ffmpeg, Raspberry Pi camera via rpicam, or "sim"', 'device = ""           # which camera: see  benchlink-agent cameras', "width = 1280", "height = 720");
  return L.join("\n") + "\n";
}

/** Which kind of device: decides the lines of its configuration file and how it connects. */
export function DeviceTypeSelect({ value, onChange }: { value: DeviceType; onChange: (t: DeviceType) => void }) {
  const opt = ([v, l]: readonly [DeviceType, string]) => <option value={v}>{l}</option>;
  return (
    <select value={value} onChange={(e) => onChange((e.target as HTMLSelectElement).value as DeviceType)} data-type>
      {TYPES.filter(([v]) => !TESTING.has(v)).map(opt)}
      <optgroup label="For testing">{TYPES.filter(([v]) => TESTING.has(v)).map(opt)}</optgroup>
    </select>
  );
}

const RELEASES = "https://github.com/angeeinstein/benchlink/releases";

export function NewKey({ info, onClose }: { info: NewKeyInfo; onClose: () => void }) {
  const [type, setType] = useState<DeviceType>(info.type ?? guessType(info.device_id));
  const [copied, setCopied] = useState(false);
  const href = useMemo(() => URL.createObjectURL(new Blob([agentConfig(info, type)], { type: "application/toml" })), [info, type]);
  useEffect(() => () => URL.revokeObjectURL(href), [href]);
  async function copy() {
    try { await navigator.clipboard.writeText(info.key); setCopied(true); setTimeout(() => setCopied(false), 2000); }
    catch { /* no clipboard (e.g. plain http): the key can still be selected */ }
  }
  const app = type === "rigol_mho_app" || type === "camera_app" || type === "sensors_app" || type === "microphone_app" || type === "serial_app";
  return (
    <section class="card newkey" role="alert">
      <h2>{info.existing ? "New key for " : "Connect "}<span class="mono">{info.device_id}</span></h2>
      <ol class="steps">
        <li><label>What is it? <DeviceTypeSelect value={type} onChange={setType} /></label></li>
        <li>
          <a class="btn primary" download={`benchlink-${info.device_id}.toml`} href={href}>Download configuration file</a>
          <span class="mut small hint">It holds the device's key and is offered only now: keep it private, delete it once imported.</span>
        </li>
        <li>{type === "camera_app" || type === "sensors_app" || type === "microphone_app" || type === "serial_app"
          ? <>On the phone: install the <a href={RELEASES + "/tag/android-latest"} target="_blank" rel="noopener">benchlink app</a>, download this file there and open it with <b>Import configuration…</b>{type === "camera_app" ? <>; then tap <b>Allow camera</b></> : type === "microphone_app" ? <>; then tap <b>Allow microphone</b></> : type === "serial_app" ? <>; connect the adapter with an OTG cable and tap <b>Allow USB device</b></> : <> (for the position: set <code>location = true</code> in the file first, then tap <b>Allow location</b>)</>}.</>
          : type === "rigol_mho_app"
            ? <>Hand the file to the app on the scope with the setup script from a PC, or open it there with <b>Import configuration…</b> (<a href="https://github.com/angeeinstein/benchlink/blob/main/android/README.md" target="_blank" rel="noopener">how</a>).</>
            : <>On the PC: start the <a href={RELEASES + "/tag/agent-latest"} target="_blank" rel="noopener">benchlink agent</a>, click <b>Import device file…</b>{type === "rigol_mho" || type === "scpi_raw" ? ", enter the instrument's IP address" : ""} and <b>Start agent</b>.</>}
          {" "}The device then shows as online here.</li>
      </ol>
      <details class="adv">
        <summary class="mut small">Advanced: the key itself</summary>
        <p class="mut small">Shown only now. Use it instead of the file in your own <code>agent.toml</code> ({app ? "the app takes the whole file" : <><code>key = "…"</code>, <code>key_env</code> or <code>key_file</code></>}).</p>
        <div class="keybox"><code class="key" data-key>{info.key}</code><button type="button" onClick={copy}>{copied ? "Copied" : "Copy"}</button></div>
      </details>
      {info.existing && <p class="mut small">The older key keeps working until you revoke it below: revoke it once the device uses this one.</p>}
      <div class="row"><button type="button" onClick={onClose}>Done</button></div>
    </section>
  );
}
