// App updates for devices (docs/ANDROID_AGENT.md, "Updates"): the benchlink app on an instrument
// asks its hub for the newest release and downloads it from here, because Android 7 lacks the root
// certificates of GitHub's download servers. Only the two files of the fixed release
// ANDROID_RELEASE_URL are passed on, and only to a device presenting an active key. The app checks
// size, SHA-256, package name and version; Android itself checks the signature.

export interface AppRelease {
  version_code: number;
  version_name: string;
  sha256: string;
  size: number;
}

/** Path under /device/connect/app-update/ → file name in the release. */
export const APP_UPDATE_FILES: Record<string, string> = {
  "android.json": "benchlink-agent.json",
  "android.apk": "benchlink-agent.apk",
};

const MAX_APK_BYTES = 100 * 1024 * 1024;

/** The release information, checked; an error text if it is not usable. */
export function parseRelease(x: unknown): AppRelease | string {
  if (!x || typeof x !== "object" || Array.isArray(x)) return "not an object";
  const r = x as Record<string, unknown>;
  if (!Number.isInteger(r.version_code) || (r.version_code as number) < 1) return "version_code must be a positive integer";
  if (typeof r.version_name !== "string" || !/^[0-9A-Za-z._+-]{1,64}$/.test(r.version_name)) return "version_name missing or invalid";
  if (typeof r.sha256 !== "string" || !/^[0-9a-f]{64}$/.test(r.sha256)) return "sha256 must be 64 lowercase hex digits";
  if (!Number.isInteger(r.size) || (r.size as number) < 1 || (r.size as number) > MAX_APK_BYTES) return "size missing or too large";
  return { version_code: r.version_code as number, version_name: r.version_name, sha256: r.sha256, size: r.size as number };
}

type Fetcher = (url: string, init?: RequestInit) => Promise<Response>;

/** Serves one file of the release (the caller has checked the device key). */
export async function appUpdateFile(path: string, releaseUrl: string | undefined, fetcher: Fetcher = (u, i) => fetch(u, i)): Promise<Response> {
  const file = APP_UPDATE_FILES[path];
  if (!file) return new Response("not found", { status: 404 });
  const base = (releaseUrl ?? "").trim().replace(/\/+$/, "");
  if (!/^https?:\/\//.test(base)) return new Response("app updates are not set up on this hub (ANDROID_RELEASE_URL)", { status: 404 });
  let upstream: Response;
  try {
    upstream = await fetcher(`${base}/${file}`, { redirect: "follow", cache: "no-store" });
  } catch (e) {
    return new Response(`release not reachable: ${(e as Error).message}`, { status: 502 });
  }
  if (!upstream.ok) return new Response(`release file ${file}: HTTP ${upstream.status}`, { status: 502 });
  if (path.endsWith(".json")) {
    let info: AppRelease | string;
    try {
      info = parseRelease(await upstream.json());
    } catch {
      info = "not JSON";
    }
    if (typeof info === "string") return new Response(`release information invalid: ${info}`, { status: 502 });
    return Response.json(info, { headers: { "Cache-Control": "no-store" } });
  }
  const headers = new Headers({ "Content-Type": "application/vnd.android.package-archive", "Cache-Control": "no-store" });
  const len = upstream.headers.get("Content-Length");
  if (len) headers.set("Content-Length", len);
  return new Response(upstream.body, { headers });
}
