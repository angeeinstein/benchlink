# Working agreements for benchlink

## Merging into `main`

- **Early development (now): merge every pull request yourself**, new features and larger changes
  included: open the pull request, address CI failures and review findings (Codex reviews every PR;
  re-request `@codex review` after fixing its findings), and merge once CI is green, Codex has no
  open findings and there is no merge conflict. No need to ask first.
- This changes once benchlink is in real use: then new features and larger changes wait for the
  owner's OK before merging. The owner says when that point is reached.
- Every push to `main` deploys to production (`https://benchlink.angeeinstein.stream`) through
  Cloudflare Workers Builds (root directory `worker`). There is no separate staging yet.

## Safety

- Never commit `LOCAL_NOTES.md` or copy its contents (IP addresses, network details) into tracked
  files.
- Real instrument: read-only queries are always fine. Before the first time anything changes the
  scope's settings beyond the waveform export settings (`:WAV:SOUR/MODE/FORM/POIN/STAR/STOP`), tell
  the owner. benchlink relays SCPI, and a device's screen only through the remote screen
  (docs/PROTOCOL.md section 3.11): opt-in per device in its agent's configuration, dashboard only
  (never MCP), and only the web control's screen stream and taps (`/ws/display`, `/ws/control`).
  The app updates itself only from the dashboard (`app_update`, access `dashboard`; read-only blocks it), only to a newer
  version of its own `android-latest` release, and only after a tap on Install in Android's installer.
  Its Settings may check that release too and, on a tap, save its APK to Downloads; that installs nothing.
  One file exception, agreed with the owner: `upload_arb` (opt-in per device, `arb_upload = true`)
  writes a list of numbers, formatted by the agent itself, as a new file `benchlink_<name>.csv` into
  the instrument's `/data/UserData`, readable for the scope's own app (mode 0644; never overwriting,
  nothing else of its file system); the PC
  agent uses ADB for that existence check and push only. It must never expose other services of a
  device (ADB, SSH, the rest of its web interface, ...).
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
