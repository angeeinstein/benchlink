// The few pages the Worker renders itself: sign-in, messages and the OAuth consent for MCP
// clients. Everything else of the dashboard is the app (worker/app, served under /app). These
// pages share the app's look (colours, the benchlink icon) and need no script.

import { escapeHtml as e } from "./auth";

const CSS = `
:root{--bg:#f4f5f7;--fg:#16181d;--mut:#5f6673;--line:#dfe2e8;--card:#fff;--bad:#c0262d;--ok:#1d7a45;--accent:#2f6fd6;--accent-fg:#fff}
@media (prefers-color-scheme:dark){:root{--bg:#0f1115;--fg:#e8eaee;--mut:#98a0ad;--line:#2a2e36;--card:#181b21;--bad:#ff6b6b;--ok:#4cc276;--accent:#6ea8ff;--accent-fg:#0b1a33}}
*{box-sizing:border-box}
body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;padding:24px 16px;font:15px/1.5 system-ui,-apple-system,"Segoe UI",sans-serif;background:var(--bg);color:var(--fg)}
.box{width:100%;max-width:420px;background:var(--card);border:1px solid var(--line);border-radius:16px;padding:28px 24px;box-shadow:0 8px 30px rgba(0,0,0,.06)}
.brand{display:flex;align-items:center;gap:10px;font-size:22px;font-weight:700;margin:0 0 18px;color:var(--fg);text-decoration:none}
h2{font-size:17px;margin:0 0 10px}
p{margin:0 0 14px}
.mut{color:var(--mut);font-size:13px}.bad{color:var(--bad)}.ok{color:var(--ok)}
code{font-family:ui-monospace,SFMono-Regular,Menlo,monospace;font-size:13px}
a{color:var(--accent)}
.btns{display:flex;gap:10px;flex-wrap:wrap}
button,.btn{font:inherit;font-weight:600;min-height:46px;padding:10px 18px;border:1px solid var(--line);border-radius:12px;background:var(--card);color:var(--fg);cursor:pointer;text-decoration:none;display:inline-flex;align-items:center;justify-content:center;gap:8px;flex:1}
.primary{background:var(--accent);border-color:var(--accent);color:var(--accent-fg)}
form{margin:0}
`;

const GITHUB_MARK = `<svg width="20" height="20" viewBox="0 0 16 16" fill="currentColor" aria-hidden="true"><path d="M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82.64-.18 1.32-.27 2-.27.68 0 1.36.09 2 .27 1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.013 8.013 0 0016 8c0-4.42-3.58-8-8-8z"/></svg>`;

function page(title: string, body: string): string {
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>${e(title)}</title><link rel="icon" href="/app/icon.svg" type="image/svg+xml"><link rel="apple-touch-icon" href="/app/apple-touch-icon.png">
<meta name="theme-color" content="#0f1115"><style>${CSS}</style></head><body><main class="box">
<a class="brand" href="/"><img src="/app/icon.svg" alt="" width="36" height="36">benchlink</a>
${body}</main></body></html>`;
}

export function loginPage(message?: string): string {
  return page(
    "benchlink – sign in",
    `${message ? `<p class="bad" role="alert">${e(message)}</p>` : ""}<p>Your lab instruments, for you and for Claude. Sign in with an allowed GitHub account.</p>
<div class="btns"><a class="btn primary" href="/login">${GITHUB_MARK}Sign in with GitHub</a></div>`,
  );
}

export function messagePage(title: string, message: string, status = "error"): string {
  return page(title, `<p class="${status === "error" ? "bad" : "ok"}">${e(message)}</p><div class="btns"><a class="btn" href="/">Back</a></div>`);
}

// -- OAuth consent (MCP clients) ------------------------------------------------------------

export function consentPage(opts: { clientName: string; redirectHost: string; handle: string; login?: string }): string {
  return page(
    "benchlink – authorize",
    `<h2>Authorize access</h2>
<p><b>${e(opts.clientName)}</b> wants to use your benchlink lab instruments.</p>
<p class="mut">After approval you sign in. Only allowed accounts get access. You will be sent back to <code>${e(opts.redirectHost)}</code>.</p>
<form method="post" action="/authorize"><input type="hidden" name="handle" value="${e(opts.handle)}">
<div class="btns"><button name="decision" value="approve" class="primary">Approve</button><button name="decision" value="deny">Deny</button></div></form>`,
  );
}
