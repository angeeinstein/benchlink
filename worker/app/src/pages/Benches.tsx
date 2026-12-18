// The benches: open one, or create a new one.
import { useEffect, useState } from "preact/hooks";
import { api, type BenchSummary } from "../api";
import { navigate } from "../router";
import { ago, errText } from "../util";

export function BenchesPage() {
  const [benches, setBenches] = useState<BenchSummary[] | null>(null);
  const [err, setErr] = useState("");
  const [name, setName] = useState("");
  useEffect(() => { api.benches().then(setBenches, (e) => setErr(errText(e))); }, []);

  async function create(ev: Event) {
    ev.preventDefault();
    if (!name.trim()) return;
    const r = await api.createBench(name);
    if (r.ok && "id" in r && r.id) navigate("/app/benches/" + encodeURIComponent(r.id) + "?edit=1");
    else setErr(r.error ?? "could not create the bench");
  }

  return (
    <>
      <h1>Benches</h1>
      <p class="mut" style="margin-top:-6px">Pages you arrange yourself from elements of several devices, like a lab bench.</p>
      <form class="newbench" onSubmit={create}>
        <input value={name} onInput={(e) => setName((e.target as HTMLInputElement).value)} placeholder="New bench, e.g. Coffee machine project" maxLength={80} aria-label="Name of the new bench" />
        <button class="primary" type="submit">Create</button>
      </form>
      {err && <div class="notice err">{err}</div>}
      {benches && !benches.length && <div class="empty">No bench yet. Give it a name above and create it; then add elements from the library.</div>}
      <div class="cards">
        {(benches ?? []).map((b) => (
          <a class="card bench-item" href={"/app/benches/" + encodeURIComponent(b.id)} data-bench={b.id}>
            <div style="flex:1;min-width:0">
              <div class="n">{b.name}</div>
              <div class="mut" style="font-size:13px">{b.panels} element{b.panels === 1 ? "" : "s"}{b.frames ? ` · ${b.frames} frame${b.frames === 1 ? "" : "s"}` : ""} · changed {ago(b.updated_at)} by {b.updated_by}</div>
            </div>
            <span aria-hidden="true">›</span>
          </a>
        ))}
      </div>
    </>
  );
}
