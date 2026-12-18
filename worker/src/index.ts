// benchlink Worker entry point.
//
// AUTH_MODE "github" (default): benchlink is the OAuth server for MCP clients, GitHub does the login.
//   /mcp                 MCP (streamable HTTP), protected by workers-oauth-provider tokens
//   /authorize, /token, /register, /.well-known/*   OAuth endpoints for MCP clients
//   /callback            GitHub login for MCP clients
//   /, /login, /dashboard/*   dashboard (GitHub login, session cookie)
//
// AUTH_MODE "access": Cloudflare Access sits in front of the hostname and does all logins
// (browser login for the dashboard, Managed OAuth for MCP clients). The Worker verifies the
// Access JWT on every request. /device/connect must be excluded from Access (Bypass policy).
//
// Both modes:
//   /device/connect      device WebSocket (protocol v1, per-device keys)
//   /device/connect/app-update/*   newest app release for devices (per-device keys)

import { env as globalEnv } from "cloudflare:workers";
import OAuthProvider from "@cloudflare/workers-oauth-provider";
import { createMcpHandler } from "agents/mcp/server";
import { app } from "./app";
import { accessUser, authMode, configProblem, isAllowedUser } from "./auth";
import type { Env, UserProps } from "./env";
import { createServer } from "./mcp";

export { DeviceHub } from "./hub";

const mcpHandler = createMcpHandler(() => createServer(globalEnv as unknown as Env), { route: "/mcp" });

function jsonError(status: number, error: string, description: string): Response {
  return new Response(JSON.stringify({ error, error_description: description }), { status, headers: { "Content-Type": "application/json" } });
}

// -- GitHub mode -------------------------------------------------------------------------------

const apiHandler = {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    // Defence in depth: tokens are only issued to allowed logins, but the list can change.
    const props = (ctx as unknown as { props?: UserProps }).props;
    if (!isAllowedUser(env, props?.login)) return jsonError(403, "forbidden", "GitHub login is not (or no longer) allowed");
    return mcpHandler(request, env, ctx);
  },
} satisfies ExportedHandler<Env>;

let oauthProvider: OAuthProvider<Env> | null = null;
function githubModeHandler(env: Env): OAuthProvider<Env> {
  oauthProvider ??= new OAuthProvider<Env>({
    apiRoute: "/mcp",
    apiHandler,
    defaultHandler: app as unknown as ExportedHandler<Env>,
    authorizeEndpoint: "/authorize",
    tokenEndpoint: "/token",
    clientRegistrationEndpoint: "/register",
    scopesSupported: ["benchlink"],
    accessTokenTTL: 3600,
    // Every token is bound to this URL: set MCP_RESOURCE to the deployed .../mcp URL.
    resourceMetadata: { resource: env.MCP_RESOURCE },
  });
  return oauthProvider;
}

// -- Access mode -------------------------------------------------------------------------------

const OAUTH_ONLY_PATHS = ["/authorize", "/callback", "/callback/dashboard", "/token", "/register"];

async function accessModeFetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
  const path = new URL(request.url).pathname;
  // Devices authenticate with their own keys; health check is public.
  if (path === "/device/connect" || path.startsWith("/device/connect/") || path === "/healthz") return app.fetch(request, env, ctx);
  if (path === "/login") return Response.redirect(new URL("/", request.url).href, 302);
  if (OAUTH_ONLY_PATHS.includes(path) || path.startsWith("/.well-known/oauth")) {
    // Served by Cloudflare Access (Managed OAuth) in this mode, never by the Worker.
    return new Response("not found (AUTH_MODE=access: OAuth is handled by Cloudflare Access)", { status: 404 });
  }
  if (path === "/mcp") {
    const r = await accessUser(env, request);
    if (!("user" in r)) return jsonError(401, "invalid_token", r.error);
    const props: UserProps = { login: r.user, name: null };
    const mcpCtx = {
      waitUntil: (p: Promise<unknown>) => ctx.waitUntil(p),
      passThroughOnException: () => ctx.passThroughOnException(),
      props,
    } as unknown as ExecutionContext;
    return mcpHandler(request, env, mcpCtx);
  }
  return app.fetch(request, env, ctx); // dashboard: readSession() verifies the Access JWT
}

// -- entry -------------------------------------------------------------------------------------

export default {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    const problem = configProblem(env);
    if (problem) {
      console.error(problem);
      return new Response(problem, { status: 500 });
    }
    if (authMode(env) === "access") return accessModeFetch(request, env, ctx);
    return githubModeHandler(env).fetch(request, env, ctx);
  },
} satisfies ExportedHandler<Env>;
