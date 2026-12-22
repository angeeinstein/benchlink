// A device key that was just created ("With a device key": an ESP32 or other own firmware): shown
// once, with what the firmware needs. Phones, scopes and PCs pair instead (Pair.tsx) and never see
// their key; their old configuration files and connect links are gone (docs/DEVICE_MODEL.md).
import { useMemo, useState } from "preact/hooks";

import qrcode from "qrcode-generator";

/** A key just created, shown once. */
export interface NewKeyInfo { device_id: string; key: string; label?: string; hub_url: string; existing?: boolean }

export const RELEASES = "https://github.com/angeeinstein/benchlink/releases";
export const APK = RELEASES + "/download/android-latest/benchlink-agent.apk";
const LIBRARY = "https://github.com/angeeinstein/benchlink/tree/main/firmware";

const c = (s: string) => '"' + s.replace(/\\/g, "\\\\").replace(/"/g, '\\"') + '"';

/** The three lines the device library's examples start with. */
export function firmwareLines(k: NewKeyInfo): string {
  return [
    "static const char* HUB_URL = " + c(k.hub_url) + ";",
    "static const char* DEVICE_ID = " + c(k.device_id) + ";",
    "static const char* DEVICE_KEY = " + c(k.key) + ";",
  ].join("\n");
}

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
  const [copied, setCopied] = useState("");
  const lines = useMemo(() => firmwareLines(info), [info]);
  async function copy(what: string, text: string) {
    try { await navigator.clipboard.writeText(text); setCopied(what); setTimeout(() => setCopied(""), 2000); }
    catch { /* no clipboard (e.g. plain http): the text can still be selected */ }
  }
  return (
    <section class="card newkey" role="alert">
      <h2>{info.existing ? "New key for " : "Key for "}<span class="mono">{info.device_id}</span></h2>
      <p>For an ESP32 or your own firmware with the <a href={LIBRARY} target="_blank" rel="noopener">benchlink device library</a>: put these lines into it. The key is shown only now: keep it private.</p>
      <pre class="keylines" data-firmware>{lines}</pre>
      <div class="row">
        <button type="button" class="primary" onClick={() => copy("lines", lines)}>{copied === "lines" ? "Copied" : "Copy the lines"}</button>
        <button type="button" onClick={() => copy("key", info.key)} data-copy-key>{copied === "key" ? "Copied" : "Copy the key only"}</button>
      </div>
      <code class="key" hidden data-key>{info.key}</code>
      {info.existing
        ? <p class="mut small">The older key keeps working until you revoke it below: revoke it once the device uses this one. A phone, scope or PC pairs again instead (Devices, + Add device): it gets its key itself.</p>
        : <p class="mut small">The device then shows as online here once its firmware connects.</p>}
      <div class="row"><button type="button" onClick={onClose}>Done</button></div>
    </section>
  );
}
