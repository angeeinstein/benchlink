// App updates for devices: only the two release files, checked release information (src/appupdate.ts).
import { describe, expect, it } from "vitest";
import { appUpdateFile, parseRelease } from "../src/appupdate";

const good = { version_code: 160, version_name: "0.1.160", sha256: "a".repeat(64), size: 1234 };

describe("app updates", () => {
  it("accepts only well-formed release information", () => {
    expect(parseRelease(good)).toEqual(good);
    for (const bad of [null, [], { ...good, version_code: 0 }, { ...good, version_code: 1.5 }, { ...good, sha256: "A".repeat(64) }, { ...good, sha256: "ab" },
      { ...good, size: 0 }, { ...good, size: 200 * 1024 * 1024 }, { ...good, version_name: "x y" }]) {
      expect(typeof parseRelease(bad)).toBe("string");
    }
    expect(parseRelease({ ...good, extra: "<script>" })).toEqual(good); // nothing else is passed on
  });

  it("passes on only the release's two files", async () => {
    const seen: string[] = [];
    const fetcher = async (url: string) => {
      seen.push(url);
      return url.endsWith(".json") ? Response.json({ ...good, extra: 1 }) : new Response(new Uint8Array([0x50, 0x4b]), { headers: { "Content-Length": "2" } });
    };
    const base = "https://github.com/o/r/releases/download/android-latest/";
    const j = await appUpdateFile("android.json", base, fetcher);
    expect(await j.json()).toEqual(good);
    const a = await appUpdateFile("android.apk", base, fetcher);
    expect(a.headers.get("Content-Type")).toBe("application/vnd.android.package-archive");
    expect([...new Uint8Array(await a.arrayBuffer())]).toEqual([0x50, 0x4b]);
    expect((await appUpdateFile("../secrets", base, fetcher)).status).toBe(404);
    expect((await appUpdateFile("benchlink-agent.apk", base, fetcher)).status).toBe(404);
    expect(seen).toEqual([base + "benchlink-agent.json", base + "benchlink-agent.apk"]);
  });

  it("reports a missing setting or a broken release", async () => {
    expect((await appUpdateFile("android.json", "", async () => Response.json(good))).status).toBe(404);
    expect((await appUpdateFile("android.json", "https://x", async () => new Response("nope", { status: 404 }))).status).toBe(502);
    expect((await appUpdateFile("android.json", "https://x", async () => new Response("<html>"))).status).toBe(502);
    expect((await appUpdateFile("android.json", "https://x", async () => Response.json({ ...good, sha256: "zz" }))).status).toBe(502);
    expect((await appUpdateFile("android.apk", "https://x", async () => { throw new Error("down"); })).status).toBe(502);
  });
});
