// A telemetry channel over time as a bench element. The window is remembered per channel in this browser.
import { useState } from "preact/hooks";
import type { Panel, PanelDev } from "virtual:panels";
import { isOnOff } from "../format";
import { useTelemetryWindow } from "../telemetryWindow";
import { TeleChart } from "./TeleChart";

const WINDOWS = [5, 15, 60, 360, 1440];

export function BenchChart({ panel, dev }: { panel: Panel; dev: PanelDev }) {
  const store = "blp.chart." + dev.id + "." + panel.key;
  const [win, setWin] = useState(() => { try { const n = Number(localStorage.getItem(store)); return WINDOWS.includes(n) ? n : 5; } catch { return 5; } });
  const { series, range } = useTelemetryWindow(dev.id, win);
  const c = (dev.telemetry as { name: string; unit?: string; label?: string }[]).find((x) => x.name === panel.key);
  const pick = (n: number) => { setWin(n); try { localStorage.setItem(store, String(n)); } catch { /* private window: kept while the page is open */ } };
  return (
    <div class="panel chartp" data-panel="chart" data-channel={panel.key}>
      <TeleChart title={(c?.label ?? panel.key) + (c?.unit ? ` [${c.unit}]` : "")} pts={series[panel.key] ?? []} from={range[0]} to={range[1]} onOff={isOnOff(panel.key)} />
      <select value={win} aria-label="Time window" onChange={(e) => pick(Number((e.target as HTMLSelectElement).value))}>{WINDOWS.map((w) => <option value={w}>{w < 60 ? w + " min" : w / 60 + " h"}</option>)}</select>
    </div>
  );
}
