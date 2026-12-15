# End-to-end test (no real scope, no GitHub account needed)

Runs the real Worker locally (`wrangler dev`), the real agent, a simulated Rigol MHO934 and a fake
GitHub OAuth server, and walks through the acceptance list of BRIEF.md section 6 (except the parts
that need the real instrument or claude.ai).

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
