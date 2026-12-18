import type { OAuthHelpers } from "@cloudflare/workers-oauth-provider";

export interface Env {
  DB: D1Database;
  OAUTH_KV: KVNamespace;
  DEVICE_HUB: DurableObjectNamespace;
  OAUTH_PROVIDER: OAuthHelpers;
  /** The built dashboard app (worker/app -> public/app), served under /app. Missing if not built. */
  ASSETS?: Fetcher;

  /** "github" (default): benchlink is the OAuth server and GitHub does the login.
   *  "access": Cloudflare Access does the login (Managed OAuth for MCP clients). */
  AUTH_MODE?: string;

  // secrets, both modes
  COOKIE_ENCRYPTION_KEY: string;

  // GitHub mode
  GITHUB_CLIENT_ID: string;
  GITHUB_CLIENT_SECRET: string;
  ALLOWED_GITHUB_LOGINS: string;
  MCP_RESOURCE: string;

  // Access mode
  /** https://<team>.cloudflareaccess.com */
  ACCESS_TEAM_DOMAIN?: string;
  /** AUD tag(s) of the Access application, comma-separated */
  ACCESS_AUD?: string;
  /** Optional extra allowlist; empty = everyone the Access policy lets through */
  ALLOWED_EMAILS?: string;

  /** App updates for devices: the release with benchlink-agent.apk and benchlink-agent.json. */
  ANDROID_RELEASE_URL?: string;

  /** Telemetry: seconds between stored rows per device (default 5) and hours kept (default 24). */
  TELEMETRY_INTERVAL_S?: string;
  TELEMETRY_RETENTION_H?: string;

  /** Only for local end-to-end tests against a fake GitHub; leave unset in production. */
  GITHUB_OAUTH_BASE?: string;
  GITHUB_API_BASE?: string;
}

export interface UserProps {
  login: string;
  name: string | null;
  [k: string]: unknown;
}
