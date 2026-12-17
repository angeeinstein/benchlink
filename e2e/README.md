# End-to-end test (no real scope, no GitHub account needed)

Runs the real Worker locally (`wrangler dev`), the real agent, a simulated Rigol MHO934 and a fake
GitHub OAuth server, and walks through the acceptance list of BRIEF.md section 6 (except the parts
that need the real instrument or claude.ai). It also runs the simulated power supply (`sim_psu`):
access levels, hard limits, events, telemetry and the short-circuit alarm.

```bash
cd worker
npm install
cp ../e2e/dev.vars.e2e .dev.vars          # test-only secrets
npx wrangler d1 migrations apply benchlink --local
npx wrangler dev --port 8787 \
  --var GITHUB_OAUTH_BASE:http://127.0.0.1:8790 --var GITHUB_API_BASE:http://127.0.0.1:8790/api
```

In a second terminal, from the repository root (uses the agent's virtual environment):

```bash
agent/.venv/bin/python e2e/e2e.py              # about 15 s
E2E_SLOW=1 agent/.venv/bin/python e2e/e2e.py   # also the 60 s "hung agent" offline check
```

`GITHUB_OAUTH_BASE` / `GITHUB_API_BASE` exist only for this test; never set them in production.

The dashboard app in a real browser, at desktop and phone size (catches what plain HTTP requests cannot, e.g. the `Origin`
header a browser actually sends), with the same `wrangler dev` running:

```bash
(cd e2e && npm init -y && npm install playwright && npx playwright install chromium)
agent/.venv/bin/python e2e/browser_check.py
```

## Cloudflare Access mode

A fake Access server publishes a test signing key; the test signs tokens with it and sends them in
the `Cf-Access-Jwt-Assertion` header, as Access does after a login.

```bash
cd worker
npx wrangler dev --port 8787 --var AUTH_MODE:access \
  --var ACCESS_TEAM_DOMAIN:http://127.0.0.1:8790 --var ACCESS_AUD:test-aud \
  --var ALLOWED_EMAILS:alice@example.com
# second terminal, repository root:
agent/.venv/bin/python e2e/e2e_access.py
```
