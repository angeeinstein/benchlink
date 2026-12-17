// Remote screen (PROTOCOL.md section 3.11): the instrument's own screen, live, operated by tapping
// or clicking it. The picture is H.264 from the instrument's web control, relayed by its agent and
// the hub, decoded in the browser (WebCodecs). Dashboard only; one viewer at a time; each session
// is in the audit log and ends after a while (the hub says how long).
import { useEffect, useRef, useState } from "preact/hooks";
import { api } from "../api";
import { PictureBuilder } from "../h264";

type State = { phase: "connecting" | "live" | "closed"; text: string };
// at most this many moves a second are sent while a finger or the mouse button is down
const MOVE_INTERVAL_MS = 40;

export function RemoteScreenPage({ id }: { id: string }) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const ws = useRef<WebSocket | null>(null);
  const [state, setState] = useState<State>({ phase: "connecting", text: "Connecting to the instrument…" });
  const [readOnly, setReadOnly] = useState(false);
  const [size, setSize] = useState({ width: 1024, height: 600 });
  const [stats, setStats] = useState({ fps: 0, kbps: 0 });
  const [notice, setNotice] = useState("");
  const [attempt, setAttempt] = useState(0);
  const supported = typeof VideoDecoder !== "undefined";

  useEffect(() => {
    if (!supported) {
      setState({ phase: "closed", text: "This browser cannot show the remote screen: it needs H.264 in WebCodecs (Chrome, Edge, Safari 16.4 or newer, Firefox 130 or newer)." });
      return;
    }
    setState({ phase: "connecting", text: "Connecting to the instrument…" });
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const sock = new WebSocket(`${proto}//${location.host}/dashboard/api/device/${encodeURIComponent(id)}/screen?csrf=${encodeURIComponent(api.csrf())}`);
    sock.binaryType = "arraybuffer";
    ws.current = sock;
    const builder = new PictureBuilder();
    let decoder: VideoDecoder | null = null;
    let codec = "";
    let ts = 0;
    let frames = 0, bytes = 0, lastStats = performance.now();
    let ended = false;
    let needKey = true; // after dropping data, only a key picture can start the stream again
    const end = (text: string) => {
      if (ended) return;
      ended = true;
      setState({ phase: "closed", text });
    };
    const makeDecoder = (c: string) => {
      decoder?.close();
      codec = c;
      decoder = new VideoDecoder({
        output: (frame) => {
          const cv = canvas.current;
          // behind: decode every picture (later ones build on it), draw only the newest
          if (cv && decoder && decoder.decodeQueueSize <= 1) {
            if (cv.width !== frame.displayWidth || cv.height !== frame.displayHeight) {
              cv.width = frame.displayWidth;
              cv.height = frame.displayHeight;
            }
            cv.getContext("2d")!.drawImage(frame, 0, 0);
          }
          frame.close();
          frames++;
        },
        // a broken picture: start again at the next key picture
        error: () => { decoder = null; },
      });
      decoder.configure({ codec: c, optimizeForLatency: true });
    };
    sock.onmessage = (ev) => {
      if (typeof ev.data === "string") {
        const m = JSON.parse(ev.data) as Record<string, unknown>;
        if (m.type === "ready") {
          setReadOnly(!!m.read_only);
          if (typeof m.width === "number" && typeof m.height === "number") setSize({ width: m.width, height: m.height });
          setState({ phase: "live", text: "" });
        } else if (m.type === "info" && typeof m.width === "number" && typeof m.height === "number") setSize({ width: m.width, height: m.height });
        else if (m.type === "refused") setNotice(String(m.reason ?? "refused"));
        else if (m.type === "read_only") setReadOnly(!!m.read_only);
        else if (m.type === "closed") end(String(m.reason ?? "The remote screen was closed."));
        return;
      }
      bytes += (ev.data as ArrayBuffer).byteLength;
      for (const pic of builder.push(new Uint8Array(ev.data as ArrayBuffer))) {
        if (pic.key && pic.codec && (!decoder || pic.codec !== codec)) makeDecoder(pic.codec);
        if (!decoder || decoder.state !== "configured") continue;
        // far behind: drop pictures, then wait for a key picture (a delta picture without the
        // ones before it would show a corrupted screen)
        if (!pic.key && decoder.decodeQueueSize > 30) needKey = true;
        if (pic.key) needKey = false;
        else if (needKey) continue;
        ts += 33_333;
        try {
          decoder.decode(new EncodedVideoChunk({ type: pic.key ? "key" : "delta", timestamp: ts, data: pic.data }));
        } catch {
          decoder = null; // waits for the next key picture
        }
      }
      const now = performance.now();
      if (now - lastStats > 1000) {
        setStats({ fps: Math.round((frames * 1000) / (now - lastStats)), kbps: Math.round((bytes * 8) / (now - lastStats)) });
        frames = 0;
        bytes = 0;
        lastStats = now;
      }
    };
    sock.onclose = () => end("The connection to the remote screen ended.");
    sock.onerror = () => end("The remote screen could not be opened (is the device online, and is the remote screen switched on in its agent?).");
    return () => {
      ended = true;
      try {
        if (sock.readyState === WebSocket.OPEN) sock.send(JSON.stringify({ type: "close" }));
        sock.close();
      } catch { /* closed */ }
      decoder?.close();
      ws.current = null;
    };
  }, [id, attempt]);

  // taps and drags, in the instrument's screen pixels
  useEffect(() => {
    const cv = canvas.current;
    if (!cv) return;
    let down = false, lastMove = 0;
    const point = (e: PointerEvent) => {
      const r = cv.getBoundingClientRect();
      return { x: Math.round(((e.clientX - r.left) / r.width) * size.width), y: Math.round(((e.clientY - r.top) / r.height) * size.height) };
    };
    const send = (event: "down" | "move" | "up", e: PointerEvent) => {
      const s = ws.current;
      if (!s || s.readyState !== WebSocket.OPEN) return;
      const p = point(e);
      s.send(JSON.stringify({ type: "input", event, x: Math.min(size.width, Math.max(0, p.x)), y: Math.min(size.height, Math.max(0, p.y)) }));
    };
    const onDown = (e: PointerEvent) => {
      if (e.button !== 0) return;
      e.preventDefault();
      cv.setPointerCapture(e.pointerId);
      down = true;
      setNotice("");
      send("down", e);
    };
    const onMove = (e: PointerEvent) => {
      if (!down || e.timeStamp - lastMove < MOVE_INTERVAL_MS) return;
      lastMove = e.timeStamp;
      send("move", e);
    };
    const onUp = (e: PointerEvent) => {
      if (!down) return;
      down = false;
      send("up", e);
    };
    cv.addEventListener("pointerdown", onDown);
    cv.addEventListener("pointermove", onMove);
    cv.addEventListener("pointerup", onUp);
    cv.addEventListener("pointercancel", onUp);
    return () => {
      cv.removeEventListener("pointerdown", onDown);
      cv.removeEventListener("pointermove", onMove);
      cv.removeEventListener("pointerup", onUp);
      cv.removeEventListener("pointercancel", onUp);
    };
  }, [size.width, size.height]);

  const full = () => canvas.current?.parentElement?.requestFullscreen?.().catch(() => {});

  return (
    <div class="rscreen">
      <div class="rhead">
        <a href={"/app/devices/" + encodeURIComponent(id)} class="btn">‹ {id}</a>
        <h1>Remote screen</h1>
        <span class="grow" />
        {state.phase === "live" && <span class="mut small" data-stats>{stats.fps} fps · {stats.kbps} kbit/s</span>}
        {readOnly && <span class="badge warn" title="The device is read-only: its screen can be watched, not operated">watch only</span>}
        <button type="button" onClick={full} title="Full screen">⤢</button>
      </div>
      <div class="rstage" style={{ aspectRatio: `${size.width} / ${size.height}`, "--ar": String(size.width / size.height) }}>
        <canvas ref={canvas} width={size.width} height={size.height} aria-label={"Screen of " + id + (readOnly ? " (watch only)" : ": tap to operate")} />
        {state.phase !== "live" && (
          <div class="rover" role="status">
            <p>{state.text}</p>
            {state.phase === "closed" && supported && <button type="button" class="primary" onClick={() => setAttempt((n) => n + 1)}>Open again</button>}
          </div>
        )}
      </div>
      {notice && <div class="notice" role="status">{notice}</div>}
      <p class="mut small">Taps and drags go to the instrument as touches on its screen. One viewer at a time; every session is in the activity log. Changes made here are not limited by benchlink's per-action settings — only read-only mode blocks them.</p>
    </div>
  );
}
