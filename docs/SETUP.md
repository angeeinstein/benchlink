# benchlink setup

Step by step, from nothing to "Claude can see my oscilloscope". Steps 1–4 need your GitHub and
Cloudflare accounts; nothing in this repository does them for you.

Placeholders used below:

| Placeholder | Example |
|---|---|
| `<host>` | `benchlink.angeeinstein.stream` (already configured in `worker/wrangler.jsonc`) |
| `<login>` | your GitHub login |

Requirements: Node.js 20 or newer (for wrangler), Python 3.10 or newer (for the agent), a Cloudflare
account (the free plan is enough) and a GitHub account.

**Login mode.** benchlink supports two ways to log in. Both protect the MCP endpoint *and* the
dashboard; devices always use their own keys.

| `AUTH_MODE` | Who does the login | What you set up |
|---|---|---|
| `github` (default) | benchlink is the OAuth server; you sign in with GitHub | a GitHub OAuth app (step 1), its client id in `wrangler.jsonc` and its secret |
| `access` | Cloudflare Access in front of the hostname (your existing Zero Trust setup) | two Access applications, see [Alternative: Cloudflare Access](#alternative-cloudflare-access) |

The steps below are for `github` mode. For `access` mode, skip step 1, follow step 2 (D1 and KV),
then the Access section at the end.

---

## 1. Create the GitHub OAuth app

GitHub → Settings → Developer settings → **OAuth Apps** → **New OAuth App**:

| Field | Value |
|---|---|
| Application name | `benchlink` |
| Homepage URL | `https://<host>` |
| Authorization callback URLs (redirect URIs) | `https://<host>/callback` **and** `https://<host>/callback/dashboard` |
| Wildcard / sub-path matching | **off** |

The form takes a list of redirect URIs. Register both URLs explicitly: `/callback` is used when
claude.ai or Claude Code log in, `/callback/dashboard` when you log in to the dashboard. GitHub
matches sub-paths only when wildcard matching is enabled, and benchlink does not need that, so
leave it off and list both.

Click **Register application**, then **Generate a new client secret**. Keep the client ID and secret
for step 3.

For local development with `wrangler dev`, create a second OAuth app with homepage
`http://localhost:8787` and the redirect URIs `http://localhost:8787/callback` and
`http://localhost:8787/callback/dashboard` (wildcard off).

## 2. Create the Cloudflare resources

The D1 database `benchlink` and the KV namespace `OAUTH_KV` already exist; their ids are in
`worker/wrangler.jsonc` (`d1_databases[0].database_id`, `kv_namespaces[0].id`). These ids are not
secrets. To create them again (e.g. in another account): dashboard → **Storage & Databases** →
**D1** → Create (`benchlink`, automatic location) and **KV** → Create (`OAUTH_KV`), then put the new
ids into `wrangler.jsonc`.

`vars.MCP_RESOURCE` is already set to `https://<host>/mcp`. Every OAuth token is bound to this URL,
so it must be exactly the URL you enter in claude.ai.

The database tables are created by the deploy command (step 3). The Durable Object (`DeviceHub`)
needs no manual step: its migration (`v1`, SQLite-backed) is in `wrangler.jsonc` and runs on the
first deploy.

## 3. Deploy from GitHub (Workers Builds)

Cloudflare builds and deploys the Worker from this repository on every push; nothing has to run on
your machine.

Dashboard → **Workers & Pages** → **Create** → **Import a repository** → `angeeinstein/benchlink`:

First give the **Cloudflare Workers and Pages** GitHub app access to the repository
(https://github.com/settings/installations → Configure → Repository access). Cloudflare can clone a
public repository without it, so the first build works anyway, but without access it never hears
about new pushes and later builds do not start.

| Setting | Value |
|---|---|
| Project name | `benchlink` (must match `"name"` in `wrangler.jsonc`) |
| Production branch | `main` (or the branch you deploy from) |
| Root directory | `worker` |
| Build command | *(empty: wrangler bundles the TypeScript; dependencies are installed automatically)* |
| Deploy command | `npx wrangler d1 migrations apply benchlink --remote && npx wrangler deploy` |

The deploy command first applies new database migrations (on the first build: creates the
tables), then deploys. The API token that Workers Builds creates has no D1 permission: in
**My Profile** → **API Tokens**, edit the build token and add **Account → D1 → Edit**, otherwise
the migration step fails. The custom domain (step 5) is also created by the deploy; if the build
log shows a permission error there, add **Zone → DNS → Edit** for the zone to the same token.

The first build creates the Worker. Until step 4 is done, every page answers "benchlink is not
configured" and names the missing secrets.

## 4. Set the secrets

Worker `benchlink` → **Settings** → **Variables and Secrets** → **Add**, type **Secret**:

| Name | Value |
|---|---|
| `GITHUB_CLIENT_SECRET` | from step 1 |
| `COOKIE_ENCRYPTION_KEY` | 64 random hex characters, e.g. `openssl rand -hex 32` or a password generator |

Saving deploys a new version; later builds keep the secrets.

The non-secret settings are in `vars` in `worker/wrangler.jsonc`: `GITHUB_CLIENT_ID` (from step 1;
it is public, it appears in every login URL) and `ALLOWED_GITHUB_LOGINS` (comma-separated GitHub
logins). Change them there, not in the dashboard: every deploy replaces the plain variables with
the ones in `wrangler.jsonc`, so a variable added only in the dashboard disappears with the next
build.

Only the GitHub logins in `ALLOWED_GITHUB_LOGINS` get an MCP token or a dashboard session. The check
also runs on every MCP request, so removing a login takes effect with the next deploy.

Check the deployment:

```bash
curl https://<host>/healthz                                   # ok
curl https://<host>/.well-known/oauth-protected-resource/mcp  # shows "resource": "https://<host>/mcp"
```

If the resource URL is wrong, fix `MCP_RESOURCE` in `wrangler.jsonc` and push.

**Deploying from your machine instead** (equivalent, from the `worker` folder):

```bash
npm install && npx wrangler login
npx wrangler d1 migrations apply benchlink --remote
npx wrangler secret put GITHUB_CLIENT_SECRET   # and COOKIE_ENCRYPTION_KEY
npx wrangler deploy
```

## 5. The custom domain

The hostname is already configured in `worker/wrangler.jsonc`:

```jsonc
"routes": [{ "pattern": "benchlink.angeeinstein.stream", "custom_domain": true }]
```

The `angeeinstein.stream` zone must be in the same Cloudflare account you logged in to with
`wrangler login`. On the first `npx wrangler deploy`, Cloudflare creates the DNS record and the
certificate for `benchlink.angeeinstein.stream`. If a DNS record with that name already exists,
the deploy fails: delete the record and deploy again.

The Worker is also reachable at its workers.dev URL, but OAuth tokens are bound to
`MCP_RESOURCE`, so use `https://<host>` everywhere. To switch the workers.dev URL off, add
`"workers_dev": false` to `wrangler.jsonc`.

To use another hostname, change the route, `MCP_RESOURCE` and the two redirect URIs of the GitHub
OAuth app together.

## 6. Add the device in the dashboard

Open `https://<host>/` and sign in with GitHub. On **Devices**, tap **+ Add device**:

- **Phone, tablet, scope, PC or ESP32**: benchlink shows a pairing link and its QR code (once, for 10
  minutes). Scan it in the benchlink app (or with the phone's camera app), or *Copy link* and paste it into the benchlink app, the PC
  agent's window (**Pair…**) or the scope's setup script (docs/DEVICE_MODEL.md section 1). The
  device gets its id and key itself; neither is ever shown. A PC's instruments are added in its
  window (**Add to benchlink**). For an ESP32 whose firmware has a page of its own, paste the link
  there, or type benchlink's address and the code of 8 digits shown under the link.
- **With a device key** (firmware that cannot pair): enter an id such as `psu-esp32`; the card
  shows the three lines the firmware needs (address, id, key), offered only now (the hub stores
  only the key's SHA-256 hash).

Tap a device card (**Open**) for its device page:

- **Picture**: take a screenshot (or a camera picture), enlarge it (tap the picture; Esc or a tap
  closes), or let it refresh every 1, 2, 5 or 10 s or **live** (the next frame as soon as the
  previous one arrived). Auto-refresh runs only while the tab is visible and its frames are not kept.
- **Controls**: e.g. a power supply's switch and setpoints, applied directly.
- **Actions**: a form for every action in the device's manifest, in the device's groups. Waveforms
  are plotted. Raw SCPI is in the **SCPI console**.
- **Measurement history**: the last 100 results of reading actions (screenshots, waveforms,
  measurements), from the dashboard and from AI agents; raw SCPI is not kept. Tap to view again.
- **Manage device**: give it another **name** (its id stays, because the device signs in with it), make the device **read-only** (mutating actions and non-query SCPI commands
  are then refused), choose what **AI agents** may use, create another key (**New key**; older keys are marked
  red until you **Revoke** them, which disconnects a device using them), delete it.
- **STOP** for this device; **STOP ALL** in the top bar stops all devices.

The round button with your initial (top right) shows the address to add benchlink to Claude
(`https://<host>/mcp`) and **Log out**.

Requests from the dashboard use the same queue, read-only rules and audit log as Claude's (caller
`dashboard:<login>`). **Activity** shows the audit log and the device events, with quick filters
(everyone, AI agents, the dashboard, errors only, one device); identical requests in a row are shown
as one line with a count.

To try a power supply without hardware, add a device (e.g. `psu-sim`) and give it the driver
`sim_psu` in the agent (commented example in `agent/agent.example.toml`). It has hard limits that
an AI agent can only change when you asked for it, a protection reset that only the dashboard
can do, live telemetry and events.

## 7. Configure and start the agent

The agent runs on a machine that can reach the scope on the LAN (your PC or an LXC container).

**On a PC with a desktop, the simplest way:** download the single-file agent with a window,
[`benchlink-agent.pyzw`](https://github.com/angeeinstein/benchlink/releases/download/agent-latest/benchlink-agent.pyzw),
double-click it (needs Python 3.10+ from python.org) and enter the hub URL, the device and its
key in the window. Details: [agent/README.md](../agent/README.md), section "Single file with a
window". The rest of this step is the command-line way (servers, containers, Termux).

```bash
cd agent
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt        # Windows: .venv\Scripts\pip install -r requirements.txt
cp agent.example.toml agent.toml
```

Edit `agent.toml`:

- `[hub] url = "wss://<host>"`
- `[[device]] id = "mho934"`, `driver = "rigol_mho"`, `host = "<scope IP>"`, `port = 5555`
- the key: preferably `key_env = "BENCHLINK_KEY_MHO934"` and set that environment variable, or
  `key_file = "mho934.key"` (both `agent.toml` and `*.key` are git-ignored).

Test the configuration and the scope connection without the hub (read-only):

```bash
.venv/bin/python -m benchlink_agent -c agent.toml check
.venv/bin/python -m benchlink_agent -c agent.toml local mho934 identify
```

Then run it:

- **Windows:** double-click `start_agent.cmd`, or run it in a terminal. To set the key for the
  current user: `setx BENCHLINK_KEY_MHO934 "<key>"` (open a new terminal afterwards).
- **Linux / LXC with systemd:** follow the comments in `deploy/benchlink-agent.service`. Put
  `BENCHLINK_KEY_MHO934=<key>` into `/etc/benchlink-agent.env` (mode 600).
- **On the scope itself:** use the benchlink Android app instead of a PC (`android/README.md`).
  The older way, the Python agent in Termux (`deploy/termux-boot-benchlink.sh`), still works but is
  no longer needed.

The dashboard should now show `mho934` as online. The agent logs to the console and to
`benchlink-agent.log`.

## 8. Connect claude.ai and Claude Code

**claude.ai:** Settings → **Connectors** → **Add custom connector**. Name `benchlink`, URL
`https://<host>/mcp`. Leave client ID and secret empty: claude.ai registers itself (dynamic client
registration). Click **Connect**, approve on the benchlink consent page, then sign in with GitHub.
In a chat, enable the connector under the tools menu.

**Claude Code:**

```bash
claude mcp add --transport http benchlink https://<host>/mcp
```

Then run `/mcp` in Claude Code and choose **Authenticate**.

**MCP Inspector (debugging):** `npx @modelcontextprotocol/inspector`, transport "Streamable HTTP",
URL `https://<host>/mcp`.

Try: "List my benchlink devices", "Take a screenshot of the scope", "What is the frequency on
channel 1?".

## 9. First session with the real scope

Follow [HARDWARE_CHECKS.md](HARDWARE_CHECKS.md). It lists the read-only checks, and marks the few
steps that change the scope's state.

---

## 10. Remote screen (optional)

The Rigol MHO900's web control shows the scope's screen in a browser and takes clicks on it.
benchlink can relay exactly that part to the dashboard: **Remote screen** on the device page shows
the live screen, and a tap or click on it is a touch on the scope. It is for you in the dashboard
only; Claude cannot open it.

1. In the agent window, tick **Remote screen in the dashboard** for the scope (or add
   `remote_screen = true` to its `[[device]]` in `agent.toml`). The agent then looks for the
   scope's web control on its usual ports (MHO900: `ws://<host>`, then `ws://<host>:8080`), keeps
   the first that answers (option `remote_screen_url` sets one address and turns the search off), and only
   to its screen stream (`/ws/display`) and taps (`/ws/control`): nothing else of the scope's web
   interface, such as its network settings, is reachable through benchlink.
2. Restart the agent. The device page shows **Remote screen** while the scope is online.

With the benchlink app on the scope itself (`android/README.md`), add `remote_screen = true` to the
device in its config and hand the config over again with the setup script (or open it with **Import
configuration…** on the scope's screen); the app relays the
same two addresses on the scope (`ws://127.0.0.1:8080` on the MHO900, then `ws://127.0.0.1`).

What to expect:

- One viewer at a time: opening it on another device ends the first one. A session ends after
  30 minutes; **Open again** starts a new one. Every session is in **Activity** (`remote_screen`).
- Changes made on the remote screen bypass benchlink's per-action settings (as on the scope
  itself). A **read-only** device can be watched but not operated.
- The stream is H.264, about 2–5 Mbit/s while the picture moves (roughly 1–2 GB per hour, worth
  knowing on a phone hotspot). It runs in Chrome, Edge, Safari 16.4 or newer and Firefox 130 or
  newer.
- On Cloudflare's free plan a few hours of remote screen a day fit within the Durable Object
  limits (the agent bundles the video into about 10 messages a second).

Because the remote screen makes the scope operable from anywhere you are logged in, consider
putting Cloudflare Access in front of the dashboard (next section).

---

## Extra protection: Cloudflare Access in front of the dashboard

With the GitHub login (the default), you can add Cloudflare Access as a second login in front of
the dashboard, without changing benchlink: Access then asks for your Zero Trust login before the
dashboard, its API and the remote screen can even be reached. Claude's MCP connection and the
devices keep working, because their paths are let through (they have their own login: GitHub
OAuth for Claude, device keys for the devices). Zero Trust is free for up to 50 users.

1. Zero Trust → **Access controls** → **Applications** → **Add an application** → **Self-hosted**:
   domain `bench.<your-domain>` (no path), policy **Allow** with your email.
2. One more **Self-hosted** application per path below, each with a policy of action **Bypass**,
   include **Everyone** (the more specific path wins over step 1):

   | Path | Used by |
   |---|---|
   | `mcp` | Claude's MCP requests |
   | `authorize`, `token`, `register`, `.well-known` | the OAuth flow of MCP clients |
   | `callback` | GitHub's answer to that flow (also covers `callback/dashboard`, the dashboard login's own GitHub answer; harmless, since it only completes a login that started behind Access) |
   | `device/connect` | the agents and devices |

3. Nothing to change in the Worker (`AUTH_MODE` stays `github`). Open the dashboard: you see the
   Access login first, then GitHub's. In claude.ai nothing changes.

Check afterwards: the dashboard asks for the Access login in a private window, Claude can still
list your devices, and the agent stays online.

---

## Alternative: Cloudflare Access

Use your existing Cloudflare Zero Trust login instead of GitHub. Access does the login for the
dashboard (normal browser login) and for MCP clients ("Managed OAuth": Access acts as the OAuth
server for claude.ai and Claude Code). No GitHub OAuth app is needed.

The Worker does not rely on Access being in front of it: it verifies the signed Access token
(`Cf-Access-Jwt-Assertion`) on every request itself. A request that reaches the Worker another
way (e.g. the workers.dev URL) has no valid token and is refused.

1. **Hostname.** Give the Worker a hostname on your zone (step 5, e.g. `bench.<your-domain>`).
2. **Access application for benchlink.** Zero Trust → **Access controls** → **Applications** →
   **Add an application** → **Self-hosted**:
   - Domain: `bench.<your-domain>` (no path).
   - Policy: **Allow**, include your email (or a group you already use). Login methods: your usual ones.
   - **Advanced settings** → turn on **Managed OAuth**:
     - **Allowed redirect URIs**: `https://claude.ai/api/mcp/auth_callback`
     - **Allow localhost clients**: on (Claude Code and MCP Inspector use a localhost callback)
     - Suggested: access token lifetime 15 minutes, grant session duration 2 weeks.
   - Save, then copy the **Application Audience (AUD) Tag** from the application's overview.
3. **Access application for devices.** Add a second **Self-hosted** application for
   `bench.<your-domain>` with path `device/connect` and a policy with action **Bypass**, include
   **Everyone**. Devices authenticate with their benchlink keys and cannot do an Access login; the
   more specific path wins over the application from step 2. The path covers what is below it, such
   as the app updates for devices (`device/connect/app-update/...`, also only with a device key) and
   pairing (`device/connect/pair`: a one-time link from the dashboard, docs/DEVICE_MODEL.md) and
   instruments a phone or PC adds behind itself (`device/connect/instrument`, with its device key).
4. **Worker settings** in `worker/wrangler.jsonc`:
   ```jsonc
   "AUTH_MODE": "access",
   "ACCESS_TEAM_DOMAIN": "https://<your-team>.cloudflareaccess.com",
   "ACCESS_AUD": "<AUD tag from step 2>"
   ```
   Secrets: only `COOKIE_ENCRYPTION_KEY` (`openssl rand -hex 32`) is required. Optional:
   `ALLOWED_EMAILS` (comma-separated) as a second allowlist on top of the Access policy; if it is
   not set, everyone the Access policy lets through is allowed. The GitHub secrets and
   `MCP_RESOURCE` are not used in this mode. The KV namespace from step 2 must still exist.
5. `npx wrangler deploy`, then continue with steps 6–8 using `https://bench.<your-domain>`. When you
   open the dashboard or connect claude.ai, you see your normal Access login.

Not yet tested with the real claude.ai: whether claude.ai completes Access's Managed OAuth flow
(it must send the RFC 8707 `resource` parameter, which the current MCP specification requires). If
connecting fails, check the Access logs (Zero Trust → Logs → Access). You can switch back to
`AUTH_MODE = "github"` at any time without other changes.

## Local development

```bash
cd worker
cp .dev.vars.example .dev.vars        # use the credentials of your localhost GitHub OAuth app
npx wrangler d1 migrations apply benchlink --local
npx wrangler dev                      # http://localhost:8787
```

`.dev.vars` sets `MCP_RESOURCE=http://localhost:8787/mcp` (overriding the deployed URL in
`wrangler.jsonc`), so use `http://localhost:8787`, not `127.0.0.1`.
Point an agent at `ws://localhost:8787`.

Tests:

```bash
cd worker && npm test                                      # Worker unit tests (vitest)
cd agent && .venv/bin/python -m unittest discover -s tests # agent unit tests (or: pytest)
```

For the end-to-end tests with a simulated scope, a fake GitHub and a fake Cloudflare Access, see
[../e2e/README.md](../e2e/README.md).

## Troubleshooting

| Symptom | Check |
|---|---|
| claude.ai: "couldn't connect" | `MCP_RESOURCE` must be exactly the URL you entered; check `/.well-known/oauth-protected-resource/mcp` |
| "GitHub user … is not allowed" | `ALLOWED_GITHUB_LOGINS` (logins, comma-separated, case does not matter) |
| GitHub says "redirect_uri is not associated with this application" | the OAuth app must list both `https://<host>/callback` and `https://<host>/callback/dashboard` as redirect URIs (step 1) |
| Agent or app: "key rejected: wrong or revoked key, or the device was deleted" | create a new key (device page → Manage → New key) and import the new config |
| Agent or app: "the device id '…' does not match the key" | the id in the config must be exactly the id shown in the dashboard |
| Agent or app: "cannot find the hub" | the hub URL (your benchlink address) and the internet connection |
| Agent connects, then gets close code 4409 | a second agent with the same key is running; the newer connection wins |
| Device shows offline although the agent runs | the agent log; the hub marks a device offline after 60 s without traffic |
| Build fails: database or KV namespace not found | the ids in `wrangler.jsonc` must belong to the Cloudflare account you deploy to (step 2) |
| Build fails at `d1 migrations apply` with an authentication or permission error | add **D1 → Edit** to the Workers Builds API token (step 3) |
| Secrets were saved in the dashboard but the Worker still reports them missing | each dashboard change creates a new *version*; check under **Deployments** that it is the active one, otherwise use "⋯" → **Deploy** / **Promote version** on it |
| A push to `main` starts no build | GitHub shows no "Workers Builds" check on the commit: check Settings → Builds (connected repository, production branch `main`, automatic builds on, build watch paths) and the Cloudflare Workers and Pages GitHub app's repository access; Cloudflare's fix is to reinstall the app. To build by hand, create a Deploy Hook (Settings → Builds → Deploy Hooks) and send a POST to its URL |
| Every page says "benchlink is not configured" | the message lists the missing secrets or vars for the current `AUTH_MODE` |
| Access mode: "Cloudflare Access token rejected: token is for another Access application" | `ACCESS_AUD` must be the AUD tag of the application in step 2 of the Access section |
| Access mode: device gets an Access login page or HTTP 302/403 | the Bypass application for `device/connect` is missing |
