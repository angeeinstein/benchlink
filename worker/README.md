# benchlink Worker

The Cloudflare Worker: MCP server (`/mcp`), dashboard (`/`), and the device WebSocket endpoint
(`/device/connect`) with one Durable Object (`DeviceHub`) per device.

| Path | What |
|---|---|
| `src/index.ts` | entry point, chooses the login mode (`AUTH_MODE`) |
| `src/app.ts` | OAuth consent and GitHub login, dashboard routes, device endpoint |
| `src/hub.ts` | `DeviceHub` Durable Object: WebSocket, queue, chunk reassembly, read-only checks |
| `src/mcp.ts` | the MCP tools |
| `src/access.ts` | Cloudflare Access JWT verification (`AUTH_MODE=access`) |
| `src/protocol.ts` | protocol v1 helpers (see `../docs/PROTOCOL.md`) |
| `src/dashboard.ts`, `src/control.ts` | dashboard and per-device control page |
| `migrations/` | D1 schema |

Deployed by Workers Builds on every push to `main` (root directory `worker`); this needs the
Cloudflare Workers and Pages GitHub app to have access to the repository, even though it is public. Setup:
[`../docs/SETUP.md`](../docs/SETUP.md). Local development and tests:

```bash
npm install
npm test                 # unit tests
npx wrangler dev         # needs .dev.vars, see .dev.vars.example
```

## Dashboard app (`app/`)

The phone-first dashboard app (Preact + TypeScript, built with Vite) lives in `app/` with its own
`package.json`. `wrangler dev` and `wrangler deploy` build it first (`build` in `wrangler.jsonc`)
into `public/app`, which the Worker serves under `/app` to logged-in users.

```bash
npm --prefix app install
npm --prefix app run type-check
npm --prefix app run dev     # Vite dev server on :5173, API requests go to wrangler dev on :8787
```
