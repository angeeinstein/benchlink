// The camera by hand (camera/1): brightness, exposure time, ISO, focus and white balance, as far as the
// device's capture action offers them. Empty fields are left to the camera.
import type { JsonSchema } from "../api";

/** What is in the fields, by argument name; focus in centimetres. */
export type Hand = Record<string, string>;

const NUMBERS: [string, string, string][] = [["exposure_ev", "Brightness (EV)", "0"], ["exposure_ms", "Exposure (ms)", "auto"], ["iso", "ISO", "auto"], ["focus_m", "Focus distance (cm)", "auto"]];

export function handArgs(h: Hand, props: JsonSchema["properties"] = {}): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  for (const [k, v] of Object.entries(h)) {
    if (!v || !props[k]) continue;
    out[k] = k === "white_balance" ? v : k === "focus_m" ? Number(v) / 100 : Number(v);
  }
  return out;
}

/**
 * How long to wait for a picture: the phone allows 30 s and three times the exposure. With only the ISO
 * set, the phone works the exposure out and it can be the camera's longest. undefined: the usual time.
 */
export function handTimeout(h: Hand, props: JsonSchema["properties"] = {}): number | undefined {
  const a = handArgs(h, props), ms = a.exposure_ms ?? (a.iso != null ? props.exposure_ms?.maximum : undefined);
  return typeof ms === "number" ? Math.min(300_000, Math.round(35_000 + 3 * ms)) : undefined;
}

/** How the camera says it took a picture: "exposed 10 ms, ISO 400"; and where a telephoto lens was asked for but not used. */
export function exposed(meta: unknown): string {
  const m = (meta ?? {}) as { exposure_ms?: number; iso?: number; brightness_ev?: number; camera?: string; lens?: string; warning?: string };
  const lens = m.lens && m.lens !== m.camera ? `taken with ${m.lens} and enlarged (too near or too dark for ${m.camera})` : "";
  const extra = [lens, m.warning].filter(Boolean).join(" · ");
  if (m.exposure_ms == null) return extra;
  const off = m.brightness_ev ? `, ${Math.abs(m.brightness_ev)} EV ${m.brightness_ev < 0 ? "darker" : "brighter"} than automatic` : "";
  return `exposed ${Number(m.exposure_ms.toPrecision(3))} ms` + (m.iso != null ? `, ISO ${m.iso}` : "") + off + (extra && ` · ${extra}`);
}

export function ByHand({ props = {}, value, onChange }: { props?: JsonSchema["properties"]; value: Hand; onChange: (h: Hand) => void }) {
  const numbers = NUMBERS.filter(([k]) => props[k]);
  const balances = (props.white_balance?.enum as string[] | undefined) ?? [];
  if (!numbers.length && !balances.length) return null;
  const set = (k: string) => (e: Event) => onChange({ ...value, [k]: (e.target as HTMLInputElement | HTMLSelectElement).value });
  const used = Object.values(value).filter(Boolean).length;
  return (
    <details class="byhand" data-by-hand>
      <summary>By hand <span class="mut">· {used ? `${used} set` : "all automatic"}</span></summary>
      <div class="fields">
        {numbers.map(([k, label, empty]) => {
          const cm = k === "focus_m" ? 100 : 1, { minimum: min, maximum: max } = props[k]!;
          return <label key={k}>{label}<input type="number" name={k} step="any" placeholder={empty} title={props[k]!.description} min={min != null ? min * cm : undefined} max={max != null ? max * cm : undefined} value={value[k] ?? ""} onInput={set(k)} /></label>;
        })}
        {balances.length > 0 && <label>White balance<select name="white_balance" value={value.white_balance ?? ""} onChange={set("white_balance")}><option value="">auto</option>{balances.map((b) => <option value={b}>{b.replace(/_/g, " ")}</option>)}</select></label>}
      </div>
      {used > 0 && <button type="button" class="link" onClick={() => onChange({})}>All automatic</button>}
    </details>
  );
}
