// Mounts a panel of the shared panel library (power supply controls, pictures, values) in Preact.
import { useEffect, useRef } from "preact/hooks";
import BLP, { injectPanelCss, type Panel, type PanelDev } from "virtual:panels";

// the panel is built again when the device's actions change (e.g. another access level)
const actionsKey = (dev: PanelDev) => JSON.stringify((dev.actions as { name: string; access?: string; input_schema?: unknown }[]).map((a) => [a.name, a.access ?? "normal", a.input_schema]));

export function PanelMount({ panel, dev, log }: { panel: Panel; dev: PanelDev; log?: (action: string, args: unknown, res: unknown) => void }) {
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => {
    injectPanelCss();
    const node = BLP.render(panel, { ...dev }, { log });
    ref.current!.append(node);
    return () => node.remove(); // its subscriptions end once it has left the page
  }, [panel.type, panel.key, dev.id, actionsKey(dev)]);
  return <div class="panelmount" ref={ref} />;
}
