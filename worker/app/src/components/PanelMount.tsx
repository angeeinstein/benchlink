// Mounts a panel of the shared panel library (power supply controls, pictures, values) in Preact.
import { useEffect, useRef } from "preact/hooks";
import BLP, { injectPanelCss, type Panel, type PanelDev } from "virtual:panels";
import { BenchChart } from "./BenchChart";

// the panel is built again when the device's actions change in any way (access level, confirm,
// arguments, UI hints)
const actionsKey = (dev: PanelDev) => JSON.stringify(dev.actions);

export function PanelMount(props: { panel: Panel; dev: PanelDev; log?: (action: string, args: unknown, res: unknown) => void }) {
  return props.panel.type === "chart" ? <BenchChart panel={props.panel} dev={props.dev} /> : <LibraryPanel {...props} />;
}

function LibraryPanel({ panel, dev, log }: { panel: Panel; dev: PanelDev; log?: (action: string, args: unknown, res: unknown) => void }) {
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => {
    injectPanelCss();
    const node = BLP.render(panel, { ...dev }, { log });
    ref.current!.append(node);
    return () => node.remove(); // its subscriptions end once it has left the page
  }, [panel.type, panel.key, JSON.stringify(panel.opts ?? null), dev.id, actionsKey(dev)]);
  return <div class="panelmount" ref={ref} />;
}
