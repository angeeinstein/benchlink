// A small router for /app/...: history API, links with data-link or plain <a href="/app/...">.
import { useEffect, useState } from "preact/hooks";

export const BASE = "/app";
const listeners = new Set<() => void>();
export function navigate(to: string) {
  if (to === location.pathname + location.search) return;
  history.pushState(null, "", to);
  for (const l of listeners) l();
  window.scrollTo(0, 0);
}
window.addEventListener("popstate", () => { for (const l of listeners) l(); });
// same-origin links into the app are handled here; everything else (sign-in, images, /mcp) loads normally
document.addEventListener("click", (ev) => {
  const a = (ev.target as Element | null)?.closest?.("a");
  if (!a || ev.defaultPrevented || ev.button !== 0 || ev.metaKey || ev.ctrlKey || ev.shiftKey || a.target || a.hasAttribute("download")) return;
  const url = new URL(a.href, location.href);
  if (url.origin !== location.origin || !(url.pathname === BASE || url.pathname.startsWith(BASE + "/"))) return;
  if (url.hash && url.pathname + url.search === location.pathname + location.search) return; // a jump within the page
  ev.preventDefault();
  navigate(url.pathname + url.search);
});

/** The current path below /app, e.g. "/devices", and its query. */
export function useRoute(): { path: string; query: URLSearchParams } {
  const read = () => ({ path: location.pathname.slice(BASE.length) || "/", query: new URLSearchParams(location.search) });
  const [r, setR] = useState(read);
  useEffect(() => { const l = () => setR(read()); listeners.add(l); return () => { listeners.delete(l); }; }, []);
  return r;
}
