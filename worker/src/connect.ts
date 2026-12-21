// The page a connect link opens (GET /connect#hub=…&id=…&key=…&type=phone): it hands the device's
// address, id and key to the benchlink app on the phone (benchlink://connect?…), which asks before it
// connects. The values are in the part after '#', which browsers never send to a server, so the key
// is in no request, log or Referer; the page itself needs no login. If the app is missing, the
// page offers its download first.

const esc = (s: string) => s.replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`);

export function connectPage(apkUrl: string): string {
  return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="robots" content="noindex">
<title>Connect to benchlink</title>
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
<h1>Connect to benchlink</h1>
<div class="card" id="ok" hidden>
  <dl><dt>benchlink</dt><dd id="host"></dd><dt>As device</dt><dd id="dev"></dd></dl>
  <a class="btn primary" id="open" href="#">Open in the benchlink app</a>
  <p class="mut" id="desk" hidden>This is a computer: open this link on the phone instead, or scan the code in the dashboard with the phone's camera.</p>
</div>
<div class="card" id="bad" hidden><p class="err">This link is incomplete. Copy it again from the benchlink dashboard (Add device, or New key on the device's page).</p></div>
<div class="card">
  <p><b>No benchlink app on this phone yet?</b> Download it, install it (Android asks to allow installs from the browser once), then come back here and tap the button above.</p>
  <a class="btn plain" href="${esc(apkUrl)}">Download the benchlink app</a>
</div>
<p class="mut">The device key is only in this page's address and goes from here straight to the app; the app asks before it connects. Keep the link private.</p>
</main>
<script>
(function () {
  // another link pasted into this tab: only the part after '#' changes, so read it again
  window.addEventListener("hashchange", function () { location.reload(); });
  var p = new URLSearchParams(location.hash.slice(1));
  var hub = p.get("hub") || "", id = p.get("id") || "", key = p.get("key") || "", type = p.get("type") || "phone";
  var host = (hub.match(/^wss?:\\/\\/([^\\/]+)/) || [])[1];
  if (!host || !/^[a-z0-9][a-z0-9_-]{0,63}$/.test(id) || !/^[A-Za-z0-9_.-]{16,200}$/.test(key) || !/^(phone|serial|usbtmc)$/.test(type)) {
    document.getElementById("bad").hidden = false;
    return;
  }
  var q = new URLSearchParams({ hub: hub, id: id, key: key, type: type }).toString();
  var android = /Android/i.test(navigator.userAgent);
  document.getElementById("host").textContent = host;
  document.getElementById("dev").textContent = id + (type === "serial" ? " (a USB instrument at the phone)" : type === "usbtmc" ? " (a USBTMC instrument at the phone)" : " (this phone)");
  document.getElementById("open").href = android
    ? "intent://connect?" + q + "#Intent;scheme=benchlink;package=io.github.angeeinstein.benchlink;S.browser_fallback_url=" + encodeURIComponent(${JSON.stringify(apkUrl)}) + ";end"
    : "benchlink://connect?" + q;
  document.getElementById("desk").hidden = android || /iPhone|iPad/i.test(navigator.userAgent);
  document.getElementById("ok").hidden = false;
})();
</script>
</body>
</html>`;
}
