// A device key that was just created: shown once, with copy, and the agent config file built in
// the browser (nothing is sent anywhere): a complete agent.toml with the hub address and this one
// device, for "Import device file…" in the agent window. The device type decides the driver lines.
import { useEffect, useMemo, useState } from "preact/hooks";

import { ALL_PHONE, agentConfig, guessType, onPhone, PHONE_FEATURES, TESTING, TYPES, type DeviceType, type NewKeyInfo, type PhoneChoice, type PhoneFeature } from "../agentConfig";

export { guessType, type DeviceType, type NewKeyInfo } from "../agentConfig";

/** For a phone: which features it offers (at least one) and whether the position may be asked for. */
export function PhoneFeatures({ value, onChange }: { value: PhoneChoice; onChange: (c: PhoneChoice) => void }) {
  const toggle = (f: PhoneFeature, on: boolean) => {
    const features = PHONE_FEATURES.map(([x]) => x).filter((x) => (x === f ? on : value.features.includes(x)));
    if (features.length) onChange({ features, location: value.location && features.includes("sensors") });
  };
  return (
    <fieldset class="phonefeat" data-phone-features>
      <legend class="mut small">What should it offer? (one device in the dashboard, with a permission per feature)</legend>
      {PHONE_FEATURES.map(([f, label]) => (
        <label class="chk"><input type="checkbox" checked={value.features.includes(f)} data-feature={f}
          onChange={(e) => toggle(f, (e.target as HTMLInputElement).checked)} /> {label}</label>
      ))}
      <label class="chk sub"><input type="checkbox" checked={value.location} disabled={!value.features.includes("sensors")} data-feature="location"
        onChange={(e) => onChange({ ...value, location: (e.target as HTMLInputElement).checked })} /> Position (GPS), on explicit request like a picture</label>
    </fieldset>
  );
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
  const [phone, setPhone] = useState<PhoneChoice>(ALL_PHONE);
  const [copied, setCopied] = useState(false);
  const href = useMemo(() => URL.createObjectURL(new Blob([agentConfig(info, type, undefined, phone)], { type: "application/toml" })), [info, type, phone]);
  useEffect(() => () => URL.revokeObjectURL(href), [href]);
  async function copy() {
    try { await navigator.clipboard.writeText(info.key); setCopied(true); setTimeout(() => setCopied(false), 2000); }
    catch { /* no clipboard (e.g. plain http): the key can still be selected */ }
  }
  const app = type === "rigol_mho_app" || onPhone(type);
  const allow = type === "phone_app"
    ? [phone.features.includes("camera") && "Allow camera", phone.features.includes("microphone") && "Allow microphone", phone.location && "Allow location"].filter((x): x is string => !!x)
    : [];
  return (
    <section class="card newkey" role="alert">
      <h2>{info.existing ? "New key for " : "Connect "}<span class="mono">{info.device_id}</span></h2>
      <ol class="steps">
        <li><label>What is it? <DeviceTypeSelect value={type} onChange={setType} /></label>
          {type === "phone_app" && <PhoneFeatures value={phone} onChange={setPhone} />}</li>
        <li>
          <a class="btn primary" download={`benchlink-${info.device_id}.toml`} href={href}>Download configuration file</a>
          <span class="mut small hint">It holds the device's key and is offered only now: keep it private, delete it once imported.</span>
        </li>
        <li>{onPhone(type)
          ? <>On the phone: install the <a href={RELEASES + "/tag/android-latest"} target="_blank" rel="noopener">benchlink app</a>, download this file there and open it with <b>Import configuration…</b>{type === "serial_app" ? <>; connect the adapter with an OTG cable and tap <b>Allow USB device</b></> : allow.length ? <>; then tap {allow.map((a, i) => <>{i ? (i === allow.length - 1 ? " and " : ", ") : ""}<b>{a}</b></>)}</> : ""}.</>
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
