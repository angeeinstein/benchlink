// A device key that was just created: shown once, with copy, and the agent config file built in
// the browser (nothing is sent anywhere): a complete agent.toml with the hub address and this one
// device, for "Import device file…" in the agent window. The device type decides the driver lines.
import { useEffect, useMemo, useState } from "preact/hooks";

import qrcode from "qrcode-generator";
import { agentConfig, connectLinks, guessType, onPhone, TESTING, TYPES, type DeviceType, type NewKeyInfo } from "../agentConfig";

export { guessType, type DeviceType, type NewKeyInfo } from "../agentConfig";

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

export const RELEASES = "https://github.com/angeeinstein/benchlink/releases";
export const APK = RELEASES + "/download/android-latest/benchlink-agent.apk";

/** A QR code as one SVG path (no HTML from elsewhere): the phone's camera app opens the link in it. */
export function Qr({ text, label = "QR code with the connect link" }: { text: string; label?: string }) {
  const d = useMemo(() => {
    const q = qrcode(0, "M");
    q.addData(text);
    q.make();
    const n = q.getModuleCount();
    let path = "";
    for (let r = 0; r < n; r++) for (let c = 0; c < n; c++) if (q.isDark(r, c)) path += `M${c} ${r}h1v1h-1z`;
    return { n, path };
  }, [text]);
  return (
    <svg class="qr" viewBox={`-2 -2 ${d.n + 4} ${d.n + 4}`} role="img" aria-label={label} data-qr shape-rendering="crispEdges">
      <rect x="-2" y="-2" width={d.n + 4} height={d.n + 4} fill="#fff" />
      <path d={d.path} fill="#000" />
    </svg>
  );
}

export function NewKey({ info, onClose }: { info: NewKeyInfo; onClose: () => void }) {
  const [type, setType] = useState<DeviceType>(info.type ?? guessType(info.device_id));
  const [copied, setCopied] = useState(false);
  const href = useMemo(() => URL.createObjectURL(new Blob([agentConfig(info, type)], { type: "application/toml" })), [info, type]);
  useEffect(() => () => URL.revokeObjectURL(href), [href]);
  async function copy() {
    try { await navigator.clipboard.writeText(info.key); setCopied(true); setTimeout(() => setCopied(false), 2000); }
    catch { /* no clipboard (e.g. plain http): the key can still be selected */ }
  }
  const app = type === "rigol_mho_app" || onPhone(type);
  const links = connectLinks(info, type, location.origin, APK);
  const android = /Android/i.test(navigator.userAgent);
  const [linkCopied, setLinkCopied] = useState(false);
  async function copyLink() {
    if (!links) return;
    try { await navigator.clipboard.writeText(links.page); setLinkCopied(true); setTimeout(() => setLinkCopied(false), 2000); }
    catch { /* no clipboard: the code and the button still work */ }
  }
  return (
    <section class="card newkey" role="alert">
      <h2>{info.existing ? "New key for " : "Connect "}<span class="mono">{info.device_id}</span></h2>
      <ol class="steps">
        <li><label>What is it? <DeviceTypeSelect value={type} onChange={setType} /></label></li>
        {links && (
          <li class="connect" data-connect>
            <div class="connect-text">
              <p>On the phone: open this link, or scan the code with the phone's camera. The benchlink app opens and asks to connect{type === "serial_app" || type === "usbtmc_app" ? " the instrument" : ""}.</p>
              <a class="btn primary" href={android ? links.intent : links.page} data-connect-link>Open in the benchlink app</a>
              <button type="button" onClick={copyLink}>{linkCopied ? "Copied" : "Copy link"}</button>
              <span class="mut small hint">No app yet? The link offers the download first. The key is in the link and the file: keep both private.</span>
            </div>
            <Qr text={links.page} />
          </li>
        )}
        <li>
          <a class={"btn" + (links ? "" : " primary")} download={`benchlink-${info.device_id}.toml`} href={href}>{links ? "Download configuration file (backup)" : "Download configuration file"}</a>
          <span class="mut small hint">It holds the device's key and is offered only now: keep it private, delete it once imported.</span>
        </li>
        <li>{onPhone(type)
          ? <>Without the link: install the <a href={RELEASES + "/tag/android-latest"} target="_blank" rel="noopener">benchlink app</a>, download this file there and open it with <b>Import configuration…</b>. Then{type === "serial_app" || type === "usbtmc_app" ? <> connect the {type === "usbtmc_app" ? "instrument" : "adapter"} with an OTG cable and tap <b>Allow USB device</b> (Instruments tab)</> : <> switch on in the app (<b>This phone</b>) what it shares</>}.</>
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
