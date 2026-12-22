// The page a pairing link opens (GET /device/connect/pair#<secret>): it hands benchlink's address
// and the secret to the benchlink app. The older connect links (GET /connect#…&key=…) are gone:
// devices pair instead (docs/DEVICE_MODEL.md section 1).

const esc = (s: string) => s.replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`);

/**
 * A pairing link's page (GET /device/connect/pair#<secret>, docs/DEVICE_MODEL.md section 1): opened
 * by a phone's camera app or browser, it hands benchlink's address and the secret to the benchlink
 * app (benchlink://pair?hub=…&t=…), which asks before it pairs. Under /device/connect so that
 * Cloudflare Access lets phones reach it; the secret after '#' never reaches a server.
 */
export function pairPage(apkUrl: string): string {
  return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="robots" content="noindex">
<title>Pair with benchlink</title>
<style>
[hidden]{display:none!important}
body{margin:0;font-family:system-ui,-apple-system,sans-serif;background:#f6f6f3;color:#1d1d1b}
main{max-width:480px;margin:0 auto;padding:24px 16px;display:flex;flex-direction:column;gap:16px}
h1{margin:0;font-size:24px}
.card{background:#fff;border:1px solid #deded8;border-radius:14px;padding:16px;display:flex;flex-direction:column;gap:12px}
.btn{display:flex;align-items:center;justify-content:center;min-height:50px;border-radius:12px;font-weight:700;font-size:16px;text-decoration:none}
.primary{background:#2f6fd6;color:#fff}
.plain{border:1px solid #c9c9c2;color:#1d1d1b;background:#fff}
p{margin:0;line-height:1.5}.mut{color:#6b6b66;font-size:14px}.err{color:#b42318}
dl{margin:0;display:grid;grid-template-columns:auto 1fr;gap:6px 12px}dt{color:#6b6b66}dd{margin:0;font-weight:700;word-break:break-all}
@media (prefers-color-scheme:dark){body{background:#141413;color:#ececea}.card{background:#1e1e1c;border-color:#33332f}.plain{background:#1e1e1c;color:#ececea;border-color:#55554f}dt,.mut{color:#9b9b95}.primary{background:#6ea8ff;color:#0b1a33}}
</style>
</head>
<body>
<main>
<h1>Pair with benchlink</h1>
<div class="card" id="ok" hidden>
  <dl><dt>benchlink</dt><dd id="host"></dd></dl>
  <a class="btn primary" id="open" href="#">Open in the benchlink app</a>
  <p class="mut" id="desk" hidden>This is a computer: open this link on the phone or tablet instead, or scan the code in the dashboard with the benchlink app there.</p>
</div>
<div class="card" id="bad" hidden><p class="err">This link is incomplete. Copy it again from the benchlink dashboard (Devices, + Add device).</p></div>
<div class="card">
  <p><b>No benchlink app on this phone yet?</b> Download it, install it (Android asks to allow installs from the browser once), then come back here and tap the button above.</p>
  <a class="btn plain" href="${esc(apkUrl)}">Download the benchlink app</a>
</div>
<p class="mut">The link works once, for 10 minutes. The app asks before it pairs, and nothing is shared until you switch it on in the app.</p>
</main>
<script>
(function () {
  window.addEventListener("hashchange", function () { location.reload(); });
  var t = location.hash.slice(1);
  if (!/^[A-Za-z0-9_-]{22}$/.test(t)) {
    document.getElementById("bad").hidden = false;
    return;
  }
  var hub = (location.protocol === "https:" ? "wss" : "ws") + "://" + location.host;
  var q = new URLSearchParams({ hub: hub, t: t }).toString();
  var android = /Android/i.test(navigator.userAgent);
  document.getElementById("host").textContent = location.host;
  document.getElementById("open").href = android
    ? "intent://pair?" + q + "#Intent;scheme=benchlink;package=io.github.angeeinstein.benchlink;S.browser_fallback_url=" + encodeURIComponent(${JSON.stringify(apkUrl)}) + ";end"
    : "benchlink://pair?" + q;
  document.getElementById("desk").hidden = android || /iPhone|iPad/i.test(navigator.userAgent);
  document.getElementById("ok").hidden = false;
})();
</script>
</body>
</html>`;
}
