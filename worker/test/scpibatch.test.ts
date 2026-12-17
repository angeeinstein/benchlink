import { describe, expect, it } from "vitest";
import type { DeviceResult } from "../src/protocol";
import { isNoError, scpiBatch } from "../src/scpibatch";

/** An instrument that queues an error for unknown headers and answers queries. */
function fakeScope() {
  const queue: string[] = [];
  const sent: string[] = [];
  const call = async (cmd: string): Promise<DeviceResult> => {
    sent.push(cmd);
    if (cmd === ":SYSTem:ERRor?") return { ok: true, content: [{ type: "text", text: queue.shift() ?? '0,"No error"' }], duration_ms: 1 };
    if (cmd.startsWith(":BAD")) {
      queue.push('-113,"Undefined header"');
      return { ok: true, content: [{ type: "text", text: "OK" }], duration_ms: 1 };
    }
    if (cmd === ":READONLY") return { ok: false, content: [], error: "device is read-only", duration_ms: 1 };
    return { ok: true, content: [{ type: "text", text: cmd.endsWith("?") ? "42" : "OK" }], duration_ms: 1 };
  };
  return { call, sent };
}

describe("scpi batch", () => {
  it("reads the error queue after each command and stops at the first problem", async () => {
    const s = fakeScope();
    const r = await scpiBatch(s.call, [":CHAN1:SCAL 1", ":BAD:THING 3", ":CHAN2:SCAL 1"]);
    expect(r.entries.map((e) => [e.ok, e.skipped ?? false])).toEqual([[true, false], [false, false], [false, true]]);
    expect(r.entries[1].instrument_errors).toEqual(['-113,"Undefined header"']);
    expect(r.failed).toBe(1);
    expect(s.sent).toEqual([":CHAN1:SCAL 1", ":SYSTem:ERRor?", ":BAD:THING 3", ":SYSTem:ERRor?", ":SYSTem:ERRor?"]);
  });
  it("goes on when asked, and without error checks sends only the commands", async () => {
    const s = fakeScope();
    const r = await scpiBatch(s.call, [":READONLY", "*IDN?"], false, false);
    expect(r.entries.map((e) => e.ok)).toEqual([false, true]);
    expect(r.entries[0].error).toBe("device is read-only");
    expect(r.entries[1].answer).toBe("42");
    expect(s.sent).toEqual([":READONLY", "*IDN?"]);
  });
  it("an error queue that cannot be read counts as a failure", async () => {
    const sent: string[] = [];
    const call = async (cmd: string): Promise<DeviceResult> => {
      sent.push(cmd);
      if (cmd === ":SYSTem:ERRor?") return { ok: false, content: [], error: "timed out", duration_ms: 1 };
      return { ok: true, content: [{ type: "text", text: "OK" }], duration_ms: 1 };
    };
    const r = await scpiBatch(call, [":CHAN1:SCAL 1", ":CHAN2:SCAL 1"]);
    expect(r.entries[0]).toMatchObject({ ok: false, error_check_failed: "timed out" });
    expect(r.entries[1].skipped).toBe(true);
    expect(r.failed).toBe(1);
    expect(sent).toEqual([":CHAN1:SCAL 1", ":SYSTem:ERRor?"]);
  });
  it("knows an empty error queue", () => {
    for (const t of ['0,"No error"', '+0,"No error"', "0", " 0, ok"]) expect(isNoError(t)).toBe(true);
    for (const t of ['-113,"Undefined header"', '10,"x"']) expect(isNoError(t)).toBe(false);
  });
});
