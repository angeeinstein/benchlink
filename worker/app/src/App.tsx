// Shell: top bar (brand, page title, emergency stop for everything), the pages, and the bottom
// navigation on phones (in the top bar on wide screens).
import { useEffect, useRef, useState } from "preact/hooks";
import { api, loginUrl, NotLoggedIn, onConnection, onSignedOut, type Me } from "./api";
import { errText } from "./util";
import { stopSummary } from "./labels";
import { useRoute } from "./router";
import { ActivityPage } from "./pages/Activity";
import { BenchPage } from "./pages/Bench";
import { BenchesPage } from "./pages/Benches";
import { DevicePage } from "./pages/Device";
import { DevicesPage } from "./pages/Devices";
import { RemoteScreenPage } from "./pages/RemoteScreen";

const icons = {
  devices: <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><rect x="3" y="4" width="18" height="12" rx="2" /><path d="M8 20h8M12 16v4" /></svg>,
  benches: <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><rect x="3" y="3" width="8" height="8" rx="1.5" /><rect x="13" y="3" width="8" height="5" rx="1.5" /><rect x="13" y="10" width="8" height="11" rx="1.5" /><rect x="3" y="13" width="8" height="8" rx="1.5" /></svg>,
  activity: <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M3 12h4l3-8 4 16 3-8h4" /></svg>,
};
const TABS = [
  { path: "/devices", label: "Devices", icon: icons.devices },
  { path: "/benches", label: "Benches", icon: icons.benches },
  { path: "/activity", label: "Activity", icon: icons.activity },
] as const;

export function App() {
  const { path, query } = useRoute();
  const [me, setMe] = useState<Me | null>(null);
  const [error, setError] = useState("");
  const [stopMsg, setStopMsg] = useState("");
  const [offline, setOffline] = useState(false);
  const [signedOut, setSignedOut] = useState(false);
  const [stopping, setStopping] = useState(false);
  useEffect(() => onConnection((ok) => setOffline(!ok)), []);
  useEffect(() => onSignedOut(() => setSignedOut(true)), []);
  // while there is no connection, ask every 5 s (pages that do not poll would not notice it is back)
  useEffect(() => {
    if (!offline) return;
    // the answer also completes a start that failed for lack of a connection
    const t = setInterval(() => { api.me().then((m) => { setMe(m); setError(""); }, () => {}); }, 5000);
    return () => clearInterval(t);
  }, [offline]);
  useEffect(() => {
    api.me().then(setMe, (err) => {
      if (err instanceof NotLoggedIn) location.href = loginUrl();
      else setError(errText(err));
    });
  }, []);
  const tab = TABS.find((t) => path === t.path || path.startsWith(t.path + "/")) ?? (path === "/" ? TABS[0] : null);

  async function stopAll() {
    if (stopping || !confirm("Emergency stop ALL devices?")) return;
    setStopping(true);
    setStopMsg("Stopping all devices…");
    try {
      const r = await api.estop("all");
      if (!r.ok && !("results" in r && r.results)) { setStopMsg("Emergency stop FAILED: " + (r.error ?? "unknown error")); return; }
      setStopMsg(stopSummary(("results" in r && r.results) || {}));
    } finally { setStopping(false); }
  }

  let page;
  if (!me) page = error ? <div class="notice err">{error}</div> : <p class="mut">Loading…</p>;
  else if (path.startsWith("/benches/")) { const id = decodeURIComponent(path.slice("/benches/".length)); page = <BenchPage key={id} id={id} edit={query.get("edit") === "1"} tablet={query.get("tablet") === "1"} />; }
  else if (tab?.path === "/benches") page = <BenchesPage />;
  else if (tab?.path === "/activity") page = <ActivityPage query={query} />;
  // keyed by id: another device gets a fresh page (no state or late answers of the previous one)
  else if (/^\/devices\/[^/]+\/screen$/.test(path)) { const id = decodeURIComponent(path.split("/")[2]); page = <RemoteScreenPage key={id} id={id} />; }
  else if (path.startsWith("/devices/")) { const id = decodeURIComponent(path.slice("/devices/".length)); page = <DevicePage key={id} id={id} />; }
  else if (tab) page = <DevicesPage />;
  else page = <div class="notice">Page not found. <a href="/app/devices">Devices</a></div>;

  return (
    <>
      <header class="top">
        <a class="brand" href="/app/devices" aria-label="benchlink: all devices"><img src="/app/icon.svg" alt="" width="28" height="28" />benchlink</a>
        <nav aria-label="Main">{TABS.map((t) => <a href={"/app" + t.path} class={tab === t ? "cur" : ""}>{t.label}</a>)}</nav>
        <span class="grow" />
        <button class="stop stopall" onClick={stopAll} disabled={stopping} title="Emergency stop for every device">STOP ALL</button>
        {me && <UserMenu me={me} />}
      </header>
      {offline && <div class="offline" role="alert">No connection to benchlink. Values on this page may be old; it reconnects by itself.</div>}
      {signedOut && <div class="offline" role="alert" data-signed-out>Your sign-in has expired, so this page no longer updates. <a href={loginUrl()}>Sign in again</a></div>}
      <main>
        {stopMsg && <div class={"notice stopmsg" + (stopMsg.includes("FAILED") ? " err" : "")} role="status"><span>{stopMsg}</span> <button class="x" onClick={() => setStopMsg("")} aria-label="Close">✕</button></div>}
        {page}
      </main>
      <nav class="tabs" aria-label="Main">
        {TABS.map((t) => <a href={"/app" + t.path} class={tab === t ? "cur" : ""} aria-current={tab === t ? "page" : undefined}>{t.icon}<span>{t.label}</span></a>)}
      </nav>
    </>
  );
}

/** Who is signed in, the address to add benchlink to an AI agent, and log out. */
function UserMenu({ me }: { me: Me }) {
  const mcp = location.origin + "/mcp";
  const [copied, setCopied] = useState(false);
  const ref = useRef<HTMLDetailsElement>(null);
  // a tap anywhere else closes the menu
  useEffect(() => {
    const close = (e: Event) => { if (ref.current?.open && !ref.current.contains(e.target as Node)) ref.current.open = false; };
    document.addEventListener("click", close);
    return () => document.removeEventListener("click", close);
  }, []);
  return (
    <details class="usermenu" ref={ref}>
      <summary aria-label={"Account: " + me.login} title={me.login}>{me.login.slice(0, 1).toUpperCase()}</summary>
      <div class="menu">
        <div>Signed in as <b>{me.login}</b></div>
        <div class="mut small">Add benchlink to Claude (or another AI agent) as a connector with this address:</div>
        <div class="mcpurl"><code>{mcp}</code><button type="button" onClick={() => navigator.clipboard?.writeText(mcp).then(() => { setCopied(true); setTimeout(() => setCopied(false), 1500); }, () => {})}>{copied ? "Copied" : "Copy"}</button></div>
        <form method="post" action="/logout"><button class="logout">Log out</button></form>
      </div>
    </details>
  );
}
