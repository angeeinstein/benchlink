// benchlink Worker entry point.
//   /mcp                 MCP (streamable HTTP), OAuth 2.1 protected (workers-oauth-provider)
//   /authorize, /token, /register, /.well-known/*   OAuth endpoints for MCP clients
//   /callback            GitHub login for MCP clients
//   /, /login, /dashboard/*   dashboard (GitHub login, session cookie)
//   /device/connect      device WebSocket (protocol v1, per-device keys)

import { env as globalEnv } from "cloudflare:workers";
import OAuthProvider from "@cloudflare/workers-oauth-provider";
import { createMcpHandler } from "agents/mcp/server";
import { app } from "./app";
import { isAllowed } from "./auth";
import type { Env, UserProps } from "./env";
import { createServer } from "./mcp";

export { DeviceHub } from "./hub";

const mcpHandler = createMcpHandler(() => createServer(globalEnv as unknown as Env), { route: "/mcp" });

const apiHandler = {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    // Defence in depth: tokens are only issued to allowed logins, but the list can change.
    const props = (ctx as unknown as { props?: UserProps }).props;
    if (!isAllowed(env, props?.login)) {
      return new Response(JSON.stringify({ error: "forbidden", error_description: "GitHub login is not (or no longer) allowed" }), {
        status: 403,
        headers: { "Content-Type": "application/json" },
      });
    }
    return mcpHandler(request, env, ctx);
  },
} satisfies ExportedHandler<Env>;

export default new OAuthProvider<Env>({
  apiRoute: "/mcp",
  apiHandler,
  defaultHandler: app as unknown as ExportedHandler<Env>,
  authorizeEndpoint: "/authorize",
  tokenEndpoint: "/token",
  clientRegistrationEndpoint: "/register",
  scopesSupported: ["benchlink"],
  accessTokenTTL: 3600,
  // Every token is bound to this URL: set MCP_RESOURCE to the deployed .../mcp URL.
  resourceMetadata: { resource: (globalEnv as unknown as Env).MCP_RESOURCE },
});
