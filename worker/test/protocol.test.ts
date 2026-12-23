import { describe, expect, it } from "vitest";
import {
  ChunkAssembler,
  ProtocolError,
  bytesToB64,
  isQuery,
  normalizeContent,
  parseFrame,
  requestBy,
  splitScpi,
  toMcpContent,
  validateArgs,
  validateManifest,
  validateScpiCommand,
} from "../src/protocol";

const b64 = (s: string | Uint8Array) => bytesToB64(typeof s === "string" ? new TextEncoder().encode(s) : s);

describe("read-only query check", () => {
  it("accepts queries", () => {
    for (const c of ["*IDN?", "*OPC?", ":WAV:DATA?", ":MEASure:ITEM? VPP,CHANnel1", ":WAV:PRE?;:WAV:DATA?", "*IDN?\n", "  :SYST:ERR?  "]) {
      expect(isQuery(c), c).toBe(true);
    }
  });
  it("rejects commands", () => {
    for (const c of [":RUN", "*RST", ":WAV:SOUR CHAN1", "*IDN?;:RUN", ":RUN;*IDN?", "", "  ", ";", "*IDN?;", "*IDN?\u0000", ":RUN\r*IDN?", ':DISP:TEXT "what?"', '*IDN? ";:RUN', "*IDN? ';:RUN"]) {
      expect(isQuery(c), JSON.stringify(c)).toBe(false);
    }
  });
  it("refuses a write hidden on a second line", () => {
    for (const c of ["*IDN?\n:RUN", "*IDN?\r\n:RUN", "*IDN?\n:RUN\n"]) {
      expect(isQuery(c), JSON.stringify(c)).toBe(false);
      expect(() => validateScpiCommand(c), JSON.stringify(c)).toThrow(ProtocolError);
    }
  });
  it("splits outside quotes", () => {
    expect(splitScpi(':A "x;y";:B?')).toEqual([':A "x;y"', ":B?"]);
  });
  it("validates commands", () => {
    expect(validateScpiCommand("*IDN?\n")).toBe("*IDN?");
    expect(() => validateScpiCommand("")).toThrow(ProtocolError);
    expect(() => validateScpiCommand("a\nb")).toThrow(ProtocolError);
    expect(() => validateScpiCommand(42)).toThrow(ProtocolError);
  });
});

describe("frames and manifest", () => {
  it("parses frames", () => {
    expect(parseFrame('{"type":"ping","x":1}').type).toBe("ping");
    for (const bad of ["[]", "1", "{}", '{"type":2}', "nope"]) expect(() => parseFrame(bad)).toThrow(ProtocolError);
  });
  const base = {
    vendor: "RIGOL",
    model: "MHO934",
    kind: "oscilloscope",
    description: "d",
    supports_scpi: true,
    actions: [
      { name: "screenshot", description: "s", input_schema: { type: "object" }, mutating: false },
      { name: "emergency_stop", description: "e", input_schema: { type: "object" }, mutating: true },
      { name: "scpi", description: "reserved", input_schema: { type: "object" }, mutating: true },
    ],
    future_field: 1,
  };
  it("accepts a valid manifest, drops reserved scpi, ignores unknown fields", () => {
    const m = validateManifest(base);
    expect(m.actions.map((a) => a.name)).toEqual(["screenshot", "emergency_stop"]);
    expect(m.supports_scpi).toBe(true);
  });
  it("requires emergency_stop", () => {
    expect(() => validateManifest({ ...base, actions: [base.actions[0]] })).toThrow(/emergency_stop/);
  });
  it("rejects bad action names and duplicates", () => {
    expect(() => validateManifest({ ...base, actions: [...base.actions, { name: "Bad Name" }] })).toThrow(ProtocolError);
    expect(() => validateManifest({ ...base, actions: [...base.actions, base.actions[0]] })).toThrow(/duplicate/);
  });
  it("rejects huge manifests", () => {
    expect(() => validateManifest({ ...base, description: "x".repeat(70_000) })).toThrow(/bytes/);
  });
});

describe("args validation", () => {
  const schema = {
    type: "object",
    properties: {
      channel: { type: "string", enum: ["CHAN1", "CHAN2"] },
      points: { type: "integer", minimum: 1, maximum: 1000 },
    },
    required: ["channel"],
    additionalProperties: false,
  };
  it("accepts valid args (enum case-insensitive)", () => {
    expect(validateArgs({ channel: "chan1", points: 5 }, schema)).toEqual({ channel: "chan1", points: 5 });
  });
  it("rejects invalid args", () => {
    for (const bad of [{}, { channel: "CHAN9" }, { channel: "CHAN1", points: 0 }, { channel: "CHAN1", points: 1.5 }, { channel: "CHAN1", x: 1 }, []]) {
      expect(() => validateArgs(bad, schema), JSON.stringify(bad)).toThrow(ProtocolError);
    }
  });
});

describe("chunk reassembly", () => {
  const png = new Uint8Array(150_000).map((_, i) => (i * 7) % 256);
  png.set([0x89, 0x50, 0x4e, 0x47], 0);
  const size = 49152;
  const head = { type: "response", id: "r1", ok: true, chunks: Math.ceil(png.length / size), content: [{ type: "text", text: "cap" }, { type: "image", mime_type: "image/png", chunked: true }] };
  const chunks = Array.from({ length: head.chunks }, (_, i) => ({ type: "chunk", id: "r1", seq: i, data_b64: b64(png.subarray(i * size, (i + 1) * size)) }));

  it("reassembles an image", () => {
    const a = new ChunkAssembler(head);
    const done = chunks.map((c) => a.add(c));
    expect(done).toEqual([false, false, false, true]);
    const content = a.content();
    expect(content[0]).toEqual({ type: "text", text: "cap" });
    expect(content[1].type).toBe("image");
    expect((content[1] as { data: string }).data).toBe(b64(png));
  });
  it("rejects out-of-order chunks", () => {
    const a = new ChunkAssembler(head);
    expect(() => a.add(chunks[1])).toThrow(/seq/);
  });
  it("enforces the size limit", () => {
    const a = new ChunkAssembler(head, 60_000);
    a.add(chunks[0]);
    expect(() => a.add(chunks[1])).toThrow(/exceeds/);
  });
  it("reassembles json and text", () => {
    const data = { v: [1, 2, 3], s: "ä" };
    const bytes = new TextEncoder().encode(JSON.stringify(data));
    const a = new ChunkAssembler({ chunks: 1, content: [{ type: "json", chunked: true }] });
    a.add({ seq: 0, data_b64: b64(bytes) });
    expect(a.content()).toEqual([{ type: "json", data }]);
    const t = new ChunkAssembler({ chunks: 1, content: [{ type: "text", chunked: true }] });
    t.add({ seq: 0, data_b64: b64("hello") });
    expect(t.content()).toEqual([{ type: "text", text: "hello" }]);
  });
  it("reassembles audio and passes it to MCP clients as audio content (known types only)", () => {
    const a = new ChunkAssembler({ chunks: 1, content: [{ type: "audio", mime_type: "audio/wav", chunked: true }] });
    a.add({ seq: 0, data_b64: b64("RIFF") });
    const items = a.content();
    expect(items).toEqual([{ type: "audio", mime_type: "audio/wav", data: btoa("RIFF") }]);
    expect(toMcpContent(items)).toEqual([{ type: "audio", data: btoa("RIFF"), mimeType: "audio/wav" }]);
    const f = new ChunkAssembler({ chunks: 1, content: [{ type: "file", name: "a.csv", mime_type: "text/csv", chunked: true }] });
    f.add({ seq: 0, data_b64: b64("a,b") });
    expect(f.content()).toEqual([{ type: "file", name: "a.csv", mime_type: "text/csv", data: btoa("a,b") }]);
    expect(normalizeContent([{ type: "audio", data: "AAAA" }])).toEqual([{ type: "audio", mime_type: "audio/wav", data: "AAAA" }]);
    expect(normalizeContent([{ type: "audio", mime_type: "application/x-sh", data: "AAAA" }])).toEqual([]);
  });
  it("requires exactly one chunked item", () => {
    expect(() => new ChunkAssembler({ chunks: 1, content: [{ type: "text", text: "x" }] })).toThrow(ProtocolError);
    expect(() => new ChunkAssembler({ chunks: 0, content: [{ type: "text", chunked: true }] })).toThrow(ProtocolError);
  });
});

describe("MCP content", () => {
  it("converts json to text and images to MCP images", () => {
    const out = toMcpContent([
      { type: "json", data: { a: 1 } },
      { type: "image", mime_type: "image/png", data: "AAAA" },
    ]);
    expect(out).toEqual([
      { type: "text", text: '{"a":1}' },
      { type: "image", data: "AAAA", mimeType: "image/png" },
    ]);
  });
  it("gives an AI agent the first lines of a file, and says that it is only a part", () => {
    const f = (name: string, mime_type: string, text: string) => (toMcpContent([{ type: "file", name, mime_type, data: b64(text) }])[0] as { text: string }).text;
    expect(f("a.csv", "text/csv", "t,v\n0,1\n")).toBe('File "a.csv" (text/csv, 8 bytes), complete:\nt,v\n0,1\n');
    const long = f("a.csv", "text/csv", Array.from({ length: 5000 }, (_, i) => `${i},1.234`).join("\n"));
    expect(long).toContain("Only its beginning follows; a person can download the whole file in the dashboard");
    expect(long).toContain("\n29,1.234\n");
    expect(long).not.toContain("\n30,1.234");
    expect(f("a.csv", "text/csv", "x".repeat(100_000)).length).toBeLessThan(4300);
    expect(f("a.zip", "application/zip", "PK")).toBe('[File "a.zip" (application/zip, 2 bytes): a person can download the whole file in the dashboard]');
  });
  it("keeps a file's name harmless, and its type a type", () => {
    const n = (name: unknown, mime_type: unknown = "text/csv") => normalizeContent([{ type: "file", name, mime_type, data: "YQ==" }])[0] as { name: string; mime_type: string };
    expect(n("run 12.csv").name).toBe("run 12.csv");
    expect(n("../../etc/passwd").name).toBe("_.._etc_passwd");
    expect(n("a\u202evsc.exe").name).toBe("avsc.exe");
    expect(n(5).name).toBe("file");
    expect(n("x".repeat(300)).name.length).toBe(100);
    expect(n("a", "text/html; charset=x").mime_type).toBe("application/octet-stream");
    expect(normalizeContent([{ type: "file", name: "a" }])).toEqual([]);
  });
  it("truncates very long text", () => {
    const [t] = toMcpContent([{ type: "text", text: "x".repeat(300_000) }]);
    expect((t as { text: string }).text.length).toBeLessThan(201_000);
    expect((t as { text: string }).text).toMatch(/truncated/);
  });
});

describe("requestBy (who sent a request, for the device's activity list)", () => {
  it("names the person and the AI agent", () => {
    expect(requestBy({ source: "mcp", caller: "octo", client: "Claude" })).toEqual({ source: "mcp", user: "octo", client: "Claude" });
    expect(requestBy({ source: "dashboard", caller: "dashboard:octo" })).toEqual({ source: "dashboard", user: "octo" });
  });
  it("leaves out what is unknown", () => {
    expect(requestBy({ source: "mcp", caller: "unknown", client: null })).toEqual({ source: "mcp" });
    expect(requestBy({ source: "dashboard", caller: "dashboard:octo", client: "x" })).toEqual({ source: "dashboard", user: "octo" });
  });
});
