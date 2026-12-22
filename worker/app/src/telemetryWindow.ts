// The values of a device's telemetry channels over a time window, shared by every chart on the page
// that shows the same window: read once, then continued with the live samples (PROTOCOL.md section
// 3.12). Without the live socket the window is read again every few seconds.
import { useEffect, useState } from "preact/hooks";
import BLP from "virtual:panels";
import { api } from "./api";
import { addSample, MAX_POINTS, toSeries, type Series } from "./series";
import { every } from "./util";

interface Shared { series: Series; subs: Set<() => void>; stop: () => void }
const shared = new Map<string, Shared>();

function open(id: string, minutes: number): Shared {
  const windowMs = minutes * 60_000;
  const s: Shared = { series: {}, subs: new Set(), stop: () => {} };
  const tell = () => { for (const f of [...s.subs]) f(); };
  let wasLive = false, lastRead = 0, reading = false;
  const read = async () => {
    // with the live socket open new samples come by themselves (and an offline device has none): the whole
    // window is read again only now and then. Once more when the socket opens, for what came before it
    const isLive = BLP.isLive(id), opened = isLive && !wasLive;
    wasLive = isLive;
    const wait = opened ? 0 : isLive || minutes > 60 ? 60_000 : 5_000;
    if (reading || Date.now() - lastRead < wait - 500) return;
    reading = true;
    try {
      const data = await api.telemetry(id, minutes, MAX_POINTS);
      lastRead = Date.now();
      const old = s.series;
      s.series = toSeries(data);
      // samples that arrived while the answer was on its way
      for (const [n, pts] of Object.entries(old)) { const l = s.series[n]?.[s.series[n].length - 1]?.t ?? 0; const newer = pts.filter((p) => p.t > l); if (newer.length && s.series[n]) s.series[n] = [...s.series[n], ...newer]; }
      tell();
    } catch { /* the next round tries again */ } finally { reading = false; }
  };
  const stopRead = every(5000, read);
  const stopLive = BLP.stream({ id, csrf: api.csrf() }, (x) => {
    s.series = addSample(s.series, Date.parse(x.t), x.values, windowMs);
    tell();
  });
  s.stop = () => { stopRead(); stopLive(); };
  return s;
}

/** The device's series over the last [minutes], kept current while the component shows. */
export function useTelemetryWindow(id: string, minutes: number): { series: Series; range: [number, number] } {
  const [, tick] = useState(0);
  const key = id + "|" + minutes;
  useEffect(() => {
    let s = shared.get(key);
    if (!s) { s = open(id, minutes); shared.set(key, s); }
    const sub = () => tick((n) => n + 1);
    s.subs.add(sub);
    sub();
    return () => { s!.subs.delete(sub); if (!s!.subs.size) { s!.stop(); if (shared.get(key) === s) shared.delete(key); } };
  }, [key]);
  const now = Date.now();
  return { series: shared.get(key)?.series ?? {}, range: [now - minutes * 60_000, now] };
}
