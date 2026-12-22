// A bench: a page you arrange yourself from elements of several devices, like a lab bench.
// View: the elements, live. Edit: a library of every device's elements (drag onto the bench or
// tap), move by the header, resize by the corner or the arrows, frames around elements that belong
// together. Phones: one column in reading order, frames as headings.
import { useEffect, useMemo, useRef, useState } from "preact/hooks";
import BLP, { injectPanelCss, type Panel, type PanelDev } from "virtual:panels";
import { api, HttpError, type BenchDetail, type CallResult } from "../api";
import { bottom, clampBox, inside, readingOrder, settle, sizeOf, type Frame, type Limits, type Tile } from "../benchLayout";
import { PanelMount } from "../components/PanelMount";
import { navigate } from "../router";
import { errText, every } from "../util";

const ROW = 24, GAP = 12;
const newId = () => Math.random().toString(36).slice(2, 10);
const headTitle = (p: Panel) => p.title.replace(/ \((slider|knob)\)$/, "");
const GROUPS: [string, string[]][] = [["Panels", ["power_output", "picture", "readouts"]], ["Controls", ["power_switch", "power_setpoint", "control"]], ["Values", ["value", "chart"]], ["Actions", ["action"]]];

function useNarrow() {
  const q = "(max-width:900px)";
  const [n, setN] = useState(() => window.matchMedia(q).matches);
  useEffect(() => { const m = window.matchMedia(q); const f = () => setN(m.matches); m.addEventListener("change", f); return () => m.removeEventListener("change", f); }, []);
  return n;
}

/** The panel a tile shows, or null when its device no longer offers it. */
function panelFor(t: Tile, dev: PanelDev | undefined): Panel | null {
  if (!dev) return null;
  const all = BLP.panelsFor(dev, "bench");
  let p = all.find((q) => q.type === t.type && q.key === t.key && (!q.opts?.style || t.opts?.style === q.opts.style)) ?? all.find((q) => q.type === t.type && q.key === t.key);
  // a supply with several outputs and no declared ids learns them from its first status
  if (!p && BLP.isPower(dev) && (t.type === "power_switch" || t.type === "power_setpoint"))
    p = { type: t.type, key: t.key, title: t.type === "power_switch" ? "Output switch " + t.key : "Setpoint " + t.key.replace(":", " ") };
  return p ? { ...p, opts: { ...(p.opts ?? {}), ...(t.opts ?? {}) } } : null;
}

function PreviewMount({ p, dev }: { p: Panel; dev: PanelDev }) {
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => { injectPanelCss(); const n = BLP.preview(p, dev); ref.current!.append(n); return () => n.remove(); }, [p.type, p.key, dev.id]);
  return <div class="pvbox" ref={ref} />;
}

// saves under way per bench, also from pages already left: a bench opened again waits for them
const writes = new Map<string, Promise<void>>();

/**
 * Tablet mode, for a tablet or an old phone that stays on the bench: the page alone (no header and
 * tabs), full screen where the browser allows it, the screen kept on, bigger values. The address
 * keeps ?tablet=1, so a bookmark or a home-screen icon opens the bench this way.
 */
function useTablet(initial: boolean): [boolean, (on: boolean) => void, string] {
  const [on, setOn] = useState(initial);
  const [note, setNote] = useState("");
  useEffect(() => {
    document.documentElement.classList.toggle("tablet", on);
    const u = new URL(location.href);
    if (on) u.searchParams.set("tablet", "1"); else u.searchParams.delete("tablet");
    history.replaceState(history.state, "", u.pathname + u.search + u.hash);
    if (!on) return () => {};
    // the screen stays on while the page is visible (the lock ends when the tab is hidden: taken again)
    let lock: { release(): Promise<void> } | null = null;
    let gone = false;
    const take = async () => {
      if (gone || document.visibilityState !== "visible") return;
      const wl = (navigator as unknown as { wakeLock?: { request(t: "screen"): Promise<{ release(): Promise<void> }> } }).wakeLock;
      if (!wl) { setNote("this browser cannot keep the screen on: set the display's sleep time in its settings"); return; }
      try {
        const l = await wl.request("screen");
        // left tablet mode while the request was pending: let go at once
        if (gone) { void l.release().catch(() => {}); return; }
        lock = l; setNote("");
      } catch { setNote("the screen may turn off (the browser did not allow keeping it on)"); }
    };
    void take();
    const vis = () => { void take(); };
    document.addEventListener("visibilitychange", vis);
    return () => {
      gone = true;
      document.removeEventListener("visibilitychange", vis);
      document.documentElement.classList.remove("tablet");
      void lock?.release().catch(() => {});
      // left the bench some other way than Exit (a link, the bench deleted): out of full screen too
      try { if (document.fullscreenElement) void document.exitFullscreen().catch(() => {}); } catch { /* not offered */ }
    };
  }, [on]);
  const set = (v: boolean) => {
    setOn(v);
    // full screen needs a tap: asked here, where the tap is; leaving tablet mode leaves it too
    try {
      if (v && !document.fullscreenElement) void document.documentElement.requestFullscreen?.().catch(() => {});
      if (!v && document.fullscreenElement) void document.exitFullscreen().catch(() => {});
    } catch { /* not offered (iPhone) */ }
  };
  return [on, set, note];
}

export function BenchPage({ id, edit, tablet: tabletAtStart = false }: { id: string; edit: boolean; tablet?: boolean }) {
  const [data, setData] = useState<BenchDetail | null>(null);
  const [err, setErr] = useState("");
  const [tiles, setTiles] = useState<Tile[]>([]);
  const [frames, setFrames] = useState<Frame[]>([]);
  const [name, setName] = useState("");
  const [editing, setEditing] = useState(edit);
  const [libOpen, setLibOpen] = useState(false);
  const [search, setSearch] = useState("");
  const [saveState, setSaveState] = useState<{ text: string; bad?: boolean }>({ text: "" });
  const [stopLog, setStopLog] = useState<{ id: string; res: CallResult }[] | null>(null);
  const [ghost, setGhost] = useState<{ x: number; y: number; w: number; h: number } | null>(null);
  const [, setIdsTick] = useState(0);
  const narrow = useNarrow();
  const grid = useRef<HTMLDivElement>(null);
  const dragItem = useRef<{ dev: PanelDev; p: Panel } | null>(null);
  const [tablet, setTablet, tabletNote] = useTablet(tabletAtStart && !edit);

  useEffect(() => {
    // a save of this bench from a page left a moment ago goes first, so the layout loaded is the newest
    (writes.get(id) ?? Promise.resolve()).catch(() => {}).then(() => api.bench(id))
      .then((d) => { setData(d); setTiles(d.layout.tiles); setFrames(d.layout.frames ?? []); setName(d.bench.name); }, (e) => setErr(e instanceof HttpError && e.status === 404 ? "This bench does not exist (any more)." : errText(e)));
  }, [id]);
  const devs = useMemo(() => new Map((data?.devices ?? []).map((d) => [d.id, { ...d, csrf: api.csrf() } as PanelDev])), [data]);
  const lim: Limits = data ? { columns: data.limits.columns, maxTileRows: data.limits.max_tile_rows, maxRows: data.limits.max_rows } : { columns: 12, maxTileRows: 80, maxRows: 5121 };
  // power supplies: the shared model learns their outputs; the library follows
  useEffect(() => { for (const d of devs.values()) if (BLP.isPower(d)) BLP.powerModel({ ...d }).onIds(() => setIdsTick((n) => n + 1)); }, [devs]);
  // online/offline of every device, for the tile headers and the library (the panels follow it themselves)
  const [online, setOnline] = useState<Record<string, boolean>>({});
  // the devices on the bench, live (PROTOCOL.md 3.12); those only in the library: now and then
  const shown = [...new Set(tiles.map((t) => t.device))].filter((d) => devs.has(d)).sort().join(" ");
  useEffect(() => {
    BLP.setCsrf(api.csrf());
    const revs = new Map<string, string>();
    const stops = (shown ? shown.split(" ") : []).map((d) => BLP.live(d, (s) => {
      setOnline((o) => (o[d] === s.online ? o : { ...o, [d]: s.online }));
      // the device came back with other actions: its elements and the library follow (the arrangement stays)
      const old = revs.get(d);
      if (s.manifest_rev) revs.set(d, s.manifest_rev);
      if (old && s.manifest_rev && old !== s.manifest_rev) api.bench(id).then((x) => setData((cur) => (cur ? { ...cur, devices: x.devices } : cur)), () => {});
    }));
    return () => stops.forEach((f) => f());
  }, [id, shown]);
  useEffect(() => (editing ? every(30_000, () => api.devices().then((l) => setOnline(Object.fromEntries(l.map((d) => [d.id, d.online]))), () => {})) : undefined), [editing]);
  const isOnline = (id: string) => online[id] ?? devs.get(id)?.online ?? false;

  // -- saving: every change, a moment later; changes made while saving follow ------------------------
  const pending = useRef<{ tiles: Tile[]; frames: Frame[]; name: string } | null>(null);
  const saving = useRef(false), timer = useRef<number | undefined>(undefined);
  function save(next: { tiles?: Tile[]; frames?: Frame[]; name?: string }) {
    pending.current = { tiles: next.tiles ?? tiles, frames: next.frames ?? frames, name: next.name ?? name };
    setSaveState({ text: "saving…" });
    clearTimeout(timer.current);
    timer.current = window.setTimeout(flush, 400);
  }
  function flush() {
    if (saving.current || !pending.current) return;
    saving.current = true;
    const run = (async () => {
      while (pending.current) {
        const p = pending.current; pending.current = null;
        const r = await api.saveBench(id, { name: p.name.trim() || undefined, layout: { tiles: p.tiles, frames: p.frames } });
        setSaveState(r.ok ? { text: "saved" } : { text: "not saved: " + (r.error ?? "unknown error"), bad: true });
      }
      saving.current = false;
    })();
    writes.set(id, run);
    run.finally(() => { if (writes.get(id) === run) writes.delete(id); });
  }
  // leaving the page: a change still waiting for its moment is sent now
  useEffect(() => () => { if (pending.current) { clearTimeout(timer.current); flush(); } }, []);
  const update = (t: Tile[], f: Frame[] = frames) => { setTiles(t); setFrames(f); save({ tiles: t, frames: f }); };

  if (!data) return err ? <div class="notice err">{err} <a href="/app/benches">All benches</a></div> : <p class="mut">Loading…</p>;

  // -- editing --------------------------------------------------------------------------------------
  function add(dev: PanelDev, p: Panel, at?: { x: number; y: number }) {
    if (tiles.length >= data!.limits.max_tiles) { setSaveState({ text: `a bench holds at most ${data!.limits.max_tiles} elements`, bad: true }); return; }
    const [w, h] = sizeOf(p.type, p.opts);
    const t: Tile = clampBox({ id: newId(), device: dev.id, type: p.type, key: p.key, x: at?.x ?? 1, y: at?.y ?? bottom(tiles), w, h, ...(p.opts && Object.keys(p.opts).length ? { opts: { ...(p.opts as Record<string, string>) } } : {}) }, lim.maxTileRows, lim);
    update(settle([...tiles, t], frames, [t.id]));
    if (narrow) setLibOpen(false);
  }
  const remove = (tid: string) => update(settle(tiles.filter((t) => t.id !== tid), frames));
  const resizeBy = (tid: string, dw: number, dh: number) => update(settle(tiles.map((t) => (t.id === tid ? clampBox({ ...t, w: t.w + dw, h: t.h + dh }, lim.maxTileRows, lim) : t)), frames, [tid]));
  function addFrame() {
    if (frames.length >= data!.limits.max_frames) { setSaveState({ text: `a bench holds at most ${data!.limits.max_frames} frames`, bad: true }); return; }
    const label = prompt("Label of the frame, e.g. Power supply", "");
    if (label == null) return;
    update(tiles, [...frames, { id: newId(), label: label.slice(0, 60), x: 1, y: bottom(tiles), w: 6, h: 8 }]);
  }
  const renameFrame = (f: Frame) => { const v = prompt("Frame label", f.label); if (v != null) update(tiles, frames.map((x) => (x.id === f.id ? { ...x, label: v.slice(0, 60) } : x))); };
  const removeFrame = (fid: string) => update(tiles, frames.filter((f) => f.id !== fid));

  // drag a tile's header or a frame's label to move, the corner to resize; snaps to the grid.
  // A frame takes the tiles inside it along.
  function startDrag(ev: PointerEvent, box: Tile | Frame, mode: "move" | "resize", isFrame: boolean) {
    if (!editing || narrow || ev.button > 0 || (ev.target as Element).closest("button")) return;
    ev.preventDefault();
    const r = grid.current!.getBoundingClientRect();
    const colW = (r.width + GAP) / lim.columns, rowH = ROW + GAP;
    const start = { px: ev.clientX, py: ev.clientY, ...box };
    const carried = isFrame && mode === "move" ? tiles.filter((t) => inside(t, box)) : [];
    let cur = { tiles, frames };
    const move = (e: PointerEvent) => {
      const dc = Math.round((e.clientX - start.px) / colW), dr = Math.round((e.clientY - start.py) / rowH);
      const nb = clampBox(mode === "move" ? { ...box, x: start.x + dc, y: start.y + dr } : { ...box, w: start.w + dc, h: start.h + dr }, isFrame ? lim.maxRows : lim.maxTileRows, lim);
      const dx = nb.x - start.x, dy = nb.y - start.y;
      cur = isFrame
        ? { frames: frames.map((f) => (f.id === box.id ? (nb as Frame) : f)), tiles: tiles.map((t) => (carried.includes(t) ? clampBox({ ...t, x: t.x + dx, y: t.y + dy }, lim.maxTileRows, lim) : t)) }
        : { frames, tiles: tiles.map((t) => (t.id === box.id ? (nb as Tile) : t)) };
      setTiles(cur.tiles); setFrames(cur.frames);
    };
    const up = () => {
      window.removeEventListener("pointermove", move); window.removeEventListener("pointerup", up); window.removeEventListener("pointercancel", up);
      const firsts = isFrame ? carried.map((t) => t.id) : [box.id];
      update(isFrame && !carried.length ? cur.tiles : settle(cur.tiles, cur.frames, firsts), cur.frames);
    };
    window.addEventListener("pointermove", move); window.addEventListener("pointerup", up); window.addEventListener("pointercancel", up);
  }
  function cellAt(ev: DragEvent, w: number) {
    const r = grid.current!.getBoundingClientRect(), colW = (r.width + GAP) / lim.columns, rowH = ROW + GAP;
    const x = Math.floor((ev.clientX - r.left) / colW) + 1 - Math.floor(w / 2), y = Math.floor((ev.clientY - r.top) / rowH) + 1;
    return { x: Math.max(1, Math.min(lim.columns - w + 1, x)), y: Math.max(1, y) };
  }

  async function stopBench() {
    const ids = [...new Set(tiles.map((t) => t.device))].filter((d) => devs.has(d));
    if (!ids.length) { setStopLog([]); return; }
    const res = await Promise.all(ids.map((d) => api.call(d, "emergency_stop", {})));
    setStopLog(ids.map((d, i) => ({ id: d, res: res[i] })));
  }
  async function deleteBench() {
    if (!confirm("Delete this bench? The devices and their data stay.")) return;
    const r = await api.deleteBench(id);
    if (r.ok) navigate("/app/benches"); else setSaveState({ text: "not deleted: " + (r.error ?? ""), bad: true });
  }

  const order = narrow ? readingOrder(tiles, frames) : {};
  const place = (b: { x: number; y: number; w: number; h: number }) => (narrow ? {} : { gridColumn: `${b.x} / span ${b.w}`, gridRow: `${b.y} / span ${b.h}` });
  const q = search.trim().toLowerCase();

  return (
    <div class="benchpage">
      <div class="benchhead">
        {editing ? <input class="bname" value={name} maxLength={80} aria-label="Bench name" onInput={(e) => { const v = (e.target as HTMLInputElement).value; setName(v); save({ name: v }); }} /> : <h1>{name}</h1>}
        <span class={"small " + (saveState.bad ? "bad" : "mut")} role="status">{saveState.text}</span>
        <span class="grow" />
        {tablet && <span class="small mut" role="status" data-tablet-note>{tabletNote}</span>}
        {tablet && <button onClick={() => setTablet(false)} title="Back to the normal page" data-tablet-exit>Exit tablet mode</button>}
        {!tablet && !editing && <button onClick={() => setTablet(true)} title="Full screen, the screen kept on, bigger values: for a tablet on the bench" data-tablet>Tablet mode</button>}
        {editing && narrow && <button onClick={() => setLibOpen(!libOpen)} aria-expanded={libOpen}>+ Add</button>}
        {editing && <button onClick={addFrame} title="A labelled rectangle around elements that belong together">+ Frame</button>}
        {!tablet && <button class={editing ? "primary" : ""} onClick={() => { setEditing(!editing); setLibOpen(false); }}>{editing ? "Done" : "Edit"}</button>}
        <button class="stop" onClick={stopBench} title="Emergency stop for every device on this bench">STOP bench</button>
      </div>
      {stopLog && <div class="notice" role="status">{stopLog.length ? stopLog.map((s) => <div class={s.res.ok ? "ok" : "bad"}>{s.id}: {s.res.ok ? "stopped" : "FAILED (" + s.res.error + ")"}</div>) : "No devices on this bench."}</div>}
      <div class={"benchwrap" + (editing && (libOpen || !narrow) ? " withlib" : "")}>
        <div ref={grid} class={"bgrid" + (editing ? " editing" : "") + (narrow ? " narrow" : "")}
          onDragOver={(e) => { if (!dragItem.current || !editing) return; e.preventDefault(); const [w, h] = sizeOf(dragItem.current.p.type, dragItem.current.p.opts); setGhost({ ...cellAt(e, w), w, h }); }}
          onDragLeave={(e) => { if (!grid.current!.contains(e.relatedTarget as Node)) setGhost(null); }}
          onDrop={(e) => { if (!dragItem.current || !editing) return; e.preventDefault(); const d = dragItem.current; dragItem.current = null; setGhost(null); add(d.dev, d.p, cellAt(e, sizeOf(d.p.type, d.p.opts)[0])); }}>
          {!tiles.length && <div class="bempty">This bench is empty. {editing ? "Drag elements from the library, or tap them." : "Press “Edit”, then add elements from the library."}</div>}
          {frames.map((f) => (
            <div class="bframe" key={f.id} data-frame={f.id} style={{ ...place(f), order: order[f.id] }}>
              <div class="fl" onPointerDown={(e) => startDrag(e as PointerEvent, f, "move", true)}>
                <span>{f.label || "Frame"}</span>
                {editing && <button onClick={() => renameFrame(f)} title="Rename">✎</button>}
                {editing && <button onClick={() => removeFrame(f.id)} title="Remove the frame (the elements stay)">✕</button>}
              </div>
              {editing && !narrow && <div class="resize" onPointerDown={(e) => startDrag(e as PointerEvent, f, "resize", true)} />}
            </div>
          ))}
          {tiles.map((t) => {
            const dev = devs.get(t.device), p = panelFor(t, dev);
            const slim = t.w <= 3;
            return (
              <div class={"btile" + (p ? "" : " missing") + (t.w <= 4 ? " half" : "")} key={t.id} data-tile={t.id} data-panel-type={t.type} style={{ ...place(t), order: order[t.id] }}>
                <div class="bth" onPointerDown={(e) => startDrag(e as PointerEvent, t, "move", false)}>
                  <span class={"dot" + (isOnline(t.device) ? " on" : "")} title={isOnline(t.device) ? "online" : "offline"} />
                  <span class="t">{dev ? <a href={"/app/devices/" + encodeURIComponent(t.device)}>{t.device}</a> : t.device} · {p ? headTitle(p) : t.type}</span>
                  {editing && !slim && <>
                    <button onClick={() => resizeBy(t.id, -1, 0)} title="Narrower">◂</button><button onClick={() => resizeBy(t.id, 1, 0)} title="Wider">▸</button>
                    <button onClick={() => resizeBy(t.id, 0, -1)} title="Lower">▴</button><button onClick={() => resizeBy(t.id, 0, 1)} title="Taller">▾</button>
                  </>}
                  {editing && <button class="rm" onClick={() => remove(t.id)} title="Remove from the bench">✕</button>}
                </div>
                <div class="btb">
                  {!dev ? <p class="mut">Device '{t.device}' no longer exists.</p> : !p ? <p class="mut">{dev.actions.length ? `'${t.device}' does not offer this element any more.` : `'${t.device}' has not connected yet.`}</p> : <PanelMount panel={p} dev={dev} />}
                </div>
                {editing && !narrow && <div class="resize" onPointerDown={(e) => startDrag(e as PointerEvent, t, "resize", false)} />}
              </div>
            );
          })}
          {ghost && !narrow && <div class="dropghost" style={place(ghost)} />}
        </div>
        {editing && (libOpen || !narrow) && (
          <aside class="library" aria-label="Library">
            <div class="row" style="justify-content:space-between"><h3>Library</h3>{narrow && <button onClick={() => setLibOpen(false)} aria-label="Close the library">✕</button>}</div>
            <p class="mut small">{narrow ? "Tap an element to add it." : "Drag an element onto the bench, or click it to add it at the bottom."} Elements can be added more than once.</p>
            <input type="search" placeholder="Search, e.g. voltage, camera" value={search} onInput={(e) => setSearch((e.target as HTMLInputElement).value)} aria-label="Search the library" />
            {[...devs.values()].map((dev) => {
              const all = BLP.panelsFor(dev, "bench").filter((p) => !q || `${dev.id} ${dev.label ?? ""} ${p.title} ${p.type}`.toLowerCase().includes(q));
              if (q && !all.length) return null;
              return (
                <div class="libdev">
                  <b>{dev.id}</b> {dev.label && <span class="mut">{dev.label}</span>} {!isOnline(dev.id) && <span class="mut">· offline</span>}
                  {!all.length && <div class="mut small">{dev.actions.length ? "no elements" : "has not connected yet"}</div>}
                  {GROUPS.map(([label, types]) => {
                    const group = all.filter((p) => types.includes(p.type));
                    if (!group.length) return null;
                    return (
                      <>
                        <div class="kind">{label}</div>
                        <div class="lcards">
                          {group.map((p) => {
                            const key = `${dev.id}|${p.type}|${p.key}${p.opts?.style ? "|" + p.opts.style : ""}`;
                            const used = tiles.filter((t) => t.device === dev.id && t.type === p.type && t.key === p.key && (t.opts?.style ?? null) === (p.opts?.style ?? null)).length;
                            return (
                              <button class="lcard" draggable data-add={key} onClick={() => add(dev, p)}
                                onDragStart={(e) => { dragItem.current = { dev, p }; e.dataTransfer!.setData("text/plain", key); e.dataTransfer!.effectAllowed = "copy"; }}
                                onDragEnd={() => { dragItem.current = null; setGhost(null); }}>
                                <PreviewMount p={p} dev={dev} />
                                <span class="lt">{p.title}</span>
                                {used > 0 && <span class="used">on this bench{used > 1 ? " ×" + used : ""}</span>}
                              </button>
                            );
                          })}
                        </div>
                      </>
                    );
                  })}
                </div>
              );
            })}
            {!devs.size && <p class="mut">No devices yet.</p>}
          </aside>
        )}
      </div>
      <details class="card manage">
        <summary>Manage bench</summary>
        <p class="mut small">Created {localTime(data.bench.created_at)} by {data.bench.created_by}; last change {localTime(data.bench.updated_at)} by {data.bench.updated_by}.</p>
        <button onClick={deleteBench}>Delete bench</button> <span class="mut small">Only the arrangement is deleted; devices, history and the audit log stay.</span>
      </details>
    </div>
  );
}

/** A stored time (UTC, from D1 or ISO) in the browser's local time. */
function localTime(t: string): string {
  const ms = Date.parse(/[zZ]|[+-]\d\d:\d\d$/.test(t) ? t : t.replace(" ", "T") + "Z");
  return isFinite(ms) ? new Date(ms).toLocaleString([], { dateStyle: "medium", timeStyle: "short" }) : t;
}
