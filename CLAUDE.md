# Working agreements for benchlink

## Merging into `main`

- **Fixes and small improvements** (bug fixes, test or CI fixes, docs, config corrections, small
  changes to existing behaviour): open a pull request, address CI failures and review findings
  (Codex reviews every PR), and **merge it yourself** once CI is green, review findings are handled
  and there is no merge conflict. No need to ask first.
- **New features or larger changes** that the owner should try out first: open the pull request,
  get it green, then **ask before merging**.
- Every push to `main` deploys to production (`https://benchlink.angeeinstein.stream`) through
  Cloudflare Workers Builds (root directory `worker`). There is no separate staging yet.

## Safety

- Never commit `LOCAL_NOTES.md` or copy its contents (IP addresses, network details) into tracked
  files.
- Real instrument: read-only queries are always fine. Before the first time anything changes the
  scope's settings beyond the waveform export settings (`:WAV:SOUR/MODE/FORM/POIN/STAR/STOP`), tell
  the owner. benchlink relays SCPI only and must never expose other services of a device (ADB, SSH,
  web control, ...).
- Ask before anything that needs the owner's accounts (GitHub OAuth app, Cloudflare dashboard,
  secrets).
- Non-secret Worker settings go into `vars` in `worker/wrangler.jsonc`: plain variables set only
  in the Cloudflare dashboard are removed by the next deploy. Secrets stay in the dashboard.

## Checks before pushing

From the repository root:

```bash
(cd agent && python -m unittest discover -s tests)       # agent
(cd worker && npx tsc --noEmit && npx vitest run)        # Worker
```

End-to-end and browser checks: see `e2e/README.md` (CI runs them on every pull request).
