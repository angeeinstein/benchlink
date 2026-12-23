import { describe, expect, it, vi } from "vitest";
import { Lane } from "../src/lane";

/** A job that ends when told to. */
function job(log: string[], name: string) {
  let end!: (v: string) => void;
  const done = new Promise<string>((r) => (end = r));
  return { run: () => (log.push(name), done), end: () => end(name) };
}
const tick = () => new Promise((r) => setTimeout(r, 0));

describe("lanes", () => {
  it("one at a time, in order; two at a time where two may run", async () => {
    for (const limit of [1, 2]) {
      const log: string[] = [];
      const lane = new Lane<string>(limit, 60_000, (e) => e);
      const jobs = ["a", "b", "c", "d"].map((n) => job(log, n));
      const results = jobs.map((j) => lane.run(j.run));
      await tick();
      expect(log).toEqual(["a", "b", "c", "d"].slice(0, limit));
      expect([lane.length, lane.busy]).toEqual([4 - limit, true]);
      jobs[0].end();
      expect(await results[0]).toBe("a");
      await tick();
      expect(log).toEqual(["a", "b", "c", "d"].slice(0, limit + 1));
      jobs.forEach((j) => j.end());
      expect(await Promise.all(results)).toEqual(["a", "b", "c", "d"]);
      await tick();
      expect([lane.length, lane.busy]).toEqual([0, false]);
    }
  });

  it("a job that throws does not block the next one; one that waits too long is not run", async () => {
    vi.useFakeTimers();
    try {
      const log: string[] = [];
      const lane = new Lane<string>(1, 1000, (e) => e);
      expect(await lane.run(() => Promise.reject(new Error("boom")))).toContain("boom");
      const long = job(log, "long");
      const first = lane.run(long.run);
      const late = lane.run(job(log, "late").run);
      await vi.advanceTimersByTimeAsync(1001);
      expect(await late).toContain("waited more than 1 s");
      long.end();
      expect(await first).toBe("long");
      expect(log).toEqual(["long"]);
    } finally {
      vi.useRealTimers();
    }
  });
});
