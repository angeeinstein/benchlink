// The panel library from worker/src/panels.ts (plain JavaScript, see vite.config.ts).
declare module "virtual:panels" {
  export interface PanelDev {
    id: string;
    csrf: string;
    online: boolean;
    read_only: boolean;
    actions: unknown[];
    traits: string[];
    telemetry: unknown[];
    telemetry_latest?: unknown;
    last_alert?: unknown;
    last_image_id?: number | null;
    label?: string;
  }
  export interface Panel { type: string; key: string; title: string; opts?: Record<string, unknown>; params?: Record<string, unknown> }
  interface BLP {
    panelsFor(dev: PanelDev, where?: "device" | "bench"): Panel[];
    render(p: Panel, dev: PanelDev, ctx?: { log?: (action: string, args: unknown, res: unknown) => void }): HTMLElement;
    preview(p: Panel, dev: PanelDev): HTMLElement;
    covers(p: Panel): string[];
    /** The device's state (a DeviceSummary's changing fields, plus manifest_rev) whenever it changes, with dev
     *  also on every new sample; returns the stop. */
    live(id: string, cb: (d: any) => void, owner?: Element | null, dev?: { id: string; csrf: string }): () => void;
    /** Live values (PROTOCOL.md 3.12): cb on every new sample while the tab is visible; returns the stop. */
    stream(dev: { id: string; csrf: string }, cb: (t: { t: string; values: Record<string, number | null> }) => void): () => void;
    /** Asks before an action the device marks confirm or gives a check_action (which runs first): null to
     *  go ahead, else the result to show (cancelled, or the check's refusal: refused). */
    ask(dev: { id: string; csrf: string; actions: unknown[] }, spec: unknown, args: Record<string, unknown>, label: string): Promise<(import("./api").CallResult & { refused?: boolean }) | null>;
    /** The choices of an argument with ui.options_from; null: not known, keep a text field. */
    options(dev: { id: string; csrf: string; online: boolean; actions: unknown[] }, spec: unknown): Promise<{ value: string; label: string }[] | null>;
    isPower(dev: PanelDev): boolean;
    powerModel(dev: PanelDev): { onIds(fn: () => void): void };
    controlsOf(dev: PanelDev): Panel[];
    /** The device's live socket is open and has brought its state: nothing needs polling. */
    isLive(id: string): boolean;
    /** The page's CSRF token, for the live sockets of subscriptions without a dev. */
    setCsrf(token: string): void;
    snap(x: number, lo: number, hi: number, step: number): number;
  }
  const blp: BLP;
  export default blp;
  export function injectPanelCss(): void;
}
