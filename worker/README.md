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
