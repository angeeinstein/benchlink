// Pairing a device that runs the benchlink app (docs/DEVICE_MODEL.md section 1): a one-time link as
// a QR code, watched until the device has paired. The device names itself and gets its key straight
// from benchlink; the dashboard never sees the key.
import { useEffect, useRef, useState } from "preact/hooks";
import { api, type PairingNew, type PairingStatus } from "../api";
import { every } from "../util";
import { setupCommand, type Computer } from "../setupcommand";
import { APK, Qr } from "./NewKey";

/** The same link as an Android intent: opens the app directly when the dashboard runs on the phone itself. */
function intentFor(link: string): string {
  const u = new URL(link);
  const q = new URLSearchParams({ hub: (u.protocol === "https:" ? "wss" : "ws") + "://" + u.host, t: u.hash.slice(1) }).toString();
  return "intent://pair?" + q + "#Intent;scheme=benchlink;package=io.github.angeeinstein.benchlink;S.browser_fallback_url=" + encodeURIComponent(APK) + ";end";
}

const mmss = (s: number) => `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}`;

/** The command that pairs the scope from a computer in the same network. */
function ScopeSetup({ link }: { link: string }) {
  const [computer, setComputer] = useState<Computer>(/Windows/i.test(navigator.userAgent) ? "windows" : "unix");
  const [copied, setCopied] = useState(false);
  const command = setupCommand(computer, link);
  async function copy() {
    try { await navigator.clipboard.writeText(command); setCopied(true); setTimeout(() => setCopied(false), 2000); }
    catch { /* no clipboard (plain http): the command can be selected */ }
  }
  return (
    <details class="adv" data-pair-scope>
      <summary class="mut small">The scope (no camera, no browser): pair it from a PC</summary>
      <p class="small">Switch on ADB in the scope's settings, then run this on a computer in the same network. It looks for the scope, asks before it installs the app, and pairs it.</p>
      <div class="seg" role="group" aria-label="The computer">
        <button type="button" class={computer === "windows" ? "primary" : ""} aria-pressed={computer === "windows"} onClick={() => setComputer("windows")}>Windows</button>
        <button type="button" class={computer === "unix" ? "primary" : ""} aria-pressed={computer === "unix"} onClick={() => setComputer("unix")}>Linux or macOS</button>
      </div>
      <code class="key" data-pair-command>{command}</code>
      <div class="row"><button type="button" onClick={copy}>{copied ? "Copied" : "Copy command"}</button></div>
      <p class="mut small">On Windows, paste it into PowerShell or the Command Prompt. The <a href="https://github.com/angeeinstein/benchlink/blob/main/android/README.md#install-and-configure" target="_blank" rel="noopener">setup script</a> can also be downloaded and started with a double-click.</p>
    </details>
  );
}

export function Pair({ onPaired, onClose }: { onPaired: (deviceId: string) => void; onClose: () => void }) {
  const [round, setRound] = useState(0);
  const [p, setP] = useState<PairingNew | null>(null);
  const [st, setSt] = useState<PairingStatus["state"]>("waiting");
  const [deviceId, setDeviceId] = useState("");
  const [err, setErr] = useState("");
  const [left, setLeft] = useState(0);
  const [copied, setCopied] = useState(false);
  const [codeOk, setCodeOk] = useState(true);
  const waiting = useRef<string | null>(null); // the id of a link still waiting: cancelled when this card closes

  useEffect(() => {
    let gone = false;
    let cleanup = () => {};
    setP(null); setSt("waiting"); setErr(""); setCodeOk(true);
    api.createPairing().then((r) => {
      if (gone) { if (r.ok && "id" in r) api.cancelPairing(r.id); return; }
      if (r.ok && "id" in r && r.id) {
        setP(r);
        waiting.current = r.id;
        const deadline = Date.now() + r.ttl_s * 1000;
        setLeft(r.ttl_s);
        const stopClock = every(1000, () => setLeft(Math.max(0, Math.round((deadline - Date.now()) / 1000))));
        const stopPoll = every(2000, () => {
          api.pairing(r.id).then((s) => {
            if (gone) return; // an answer about a link this card has replaced (New link) or closed
            setCodeOk(s.code_ok !== false);
            if (s.state === "waiting" || s.state === "pairing") return; // "pairing": a device claimed it, benchlink is creating it
            setSt(s.state);
            waiting.current = null;
            stopPoll(); stopClock();
            if (s.state === "paired" && s.device_id) { setDeviceId(s.device_id); onPaired(s.device_id); }
          }, () => {});
        });
        cleanup = () => { stopPoll(); stopClock(); };
      } else setErr(r.error ?? "Could not make a pairing link.");
    });
    return () => { gone = true; cleanup(); };
  }, [round]);

  // closing the card ends a link nobody used
  useEffect(() => () => { if (waiting.current) api.cancelPairing(waiting.current); }, []);

  async function copy() {
    if (!p) return;
    try { await navigator.clipboard.writeText(p.link); setCopied(true); setTimeout(() => setCopied(false), 2000); }
    catch { /* no clipboard (plain http): the code and the button still work */ }
  }
  function again() {
    if (waiting.current) api.cancelPairing(waiting.current);
    waiting.current = null;
    setRound((n) => n + 1);
  }

  const expired = st === "expired" || st === "cancelled" || (st === "waiting" && p && left === 0);
  const android = /Android/i.test(navigator.userAgent);
  return (
    <section class="card newkey pair" data-pair>
      <h2>Pair a phone, tablet, scope, PC or ESP32</h2>
      {err && <div class="bad" role="alert">{err}</div>}
      {st === "paired" ? (
        <div role="status" data-paired={deviceId}>
          <p><b class="ok">Paired:</b> <span class="mono">{deviceId}</span>. It is in the list now; what it shares is switched on in its app.</p>
          <div class="row"><a class="btn primary" href={"/app/devices/" + encodeURIComponent(deviceId)}>Open its page</a><button type="button" onClick={onClose}>Done</button></div>
        </div>
      ) : expired ? (
        <div role="status">
          <p>This pairing link has expired.</p>
          <div class="row"><button type="button" class="primary" onClick={again}>New link</button><button type="button" onClick={onClose}>Cancel</button></div>
        </div>
      ) : p ? (
        <div class="connect" data-pair-link={p.link}>
          <div class="connect-text">
            <p>On the phone or tablet: scan this code in the benchlink app (<b>Scan QR code</b>) or with the camera app, or open the link there. The benchlink app asks before it pairs.</p>
            <a class="btn primary" href={android ? intentFor(p.link) : p.link}>Open in the benchlink app</a>
            <div class="row"><button type="button" onClick={copy}>{copied ? "Copied" : "Copy link"}</button><button type="button" onClick={again}>New link</button></div>
            <span class="mut small hint" role="status"><span class="spinner" aria-hidden="true" /> Waiting for the device… the link works once, for {mmss(left)} more.</span>
          </div>
          <Qr text={p.link} label="QR code with the pairing link" />
        </div>
      ) : !err && <p class="mut">Making a pairing link…</p>}
      {p && st !== "paired" && !expired && (
        <details class="adv" data-pair-code={p.code}>
          <summary class="mut small">An ESP32 or another device with a page of its own</summary>
          {codeOk
            ? <p class="small">Paste this link there, or type the address <code>{new URL(p.link).host}</code> and the code <code class="paircode">{p.code.slice(0, 4)} {p.code.slice(4)}</code></p>
            : <p class="small">A wrong code was entered too often. Paste the link there, or make a <b>New link</b>, which has a new code.</p>}
          <p class="mut small">Its firmware needs this step (<code>benchlink::pair</code> in the ESP32 library). Firmware without it gets a key instead: <b>With a device key</b> above.</p>
        </details>
      )}
      {p && st !== "paired" && !expired && (
        <details class="adv" data-pair-pc>
          <summary class="mut small">A PC with the benchlink agent</summary>
          <p class="mut small">In the agent's window: <b>Pair…</b> and paste this link. Or on the command line:</p>
          <code class="key">benchlink-agent pair "{p.link}"</code>
          <p class="mut small">Then add its instruments (a scope on the network, a webcam): <code>benchlink-agent add &lt;name&gt; --driver rigol_mho --set host=&lt;address&gt;</code>, or Add device and Add to benchlink in the window.</p>
        </details>
      )}
      {p && st !== "paired" && !expired && (
        <ScopeSetup link={p.link} />
      )}
      {st !== "paired" && <p class="mut small">The device names itself (the name can be changed when it pairs) and gets its key straight from benchlink: no file to download, and the key is never shown. Keep the link private while it works.</p>}
      {st !== "paired" && !expired && <div class="row"><button type="button" onClick={onClose}>Cancel</button></div>}
    </section>
  );
}
