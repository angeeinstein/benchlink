import type { OAuthHelpers } from "@cloudflare/workers-oauth-provider";

export interface Env {
  DB: D1Database;
  OAUTH_KV: KVNamespace;
  DEVICE_HUB: DurableObjectNamespace;
  OAUTH_PROVIDER: OAuthHelpers;

  // secrets
  GITHUB_CLIENT_ID: string;
  GITHUB_CLIENT_SECRET: string;
  COOKIE_ENCRYPTION_KEY: string;
  ALLOWED_GITHUB_LOGINS: string;

  // vars
  MCP_RESOURCE: string;
  /** Only for local end-to-end tests against a fake GitHub; leave unset in production. */
  GITHUB_OAUTH_BASE?: string;
  GITHUB_API_BASE?: string;
}

export interface UserProps {
  login: string;
  name: string | null;
  [k: string]: unknown;
}
