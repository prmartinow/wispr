# Deploying wispr

The dictation server runs as systemd user services. Store runtime state outside
the source tree.

Default runtime layout:

```text
$HOME/.wispr/
  env/server.env
  mtls/
  profiles/service/
  profiles/lanes/
  vnc/auth/
  logs/
```

## Services

- `wispr-virtmic.service` creates the PulseAudio virtual microphone.
- `wispr-browser.service` runs the main dictation-service Chromium lane on
  `DISPLAY=:95`, CDP `127.0.0.1:9223`.
- `wispr-lane@N.service` runs internal batch lanes on CDP `9223+N`.
- `wispr-server.service` exposes batch `POST /transcribe`, streaming
  `/v1/stream`, and health endpoints.
- `vnc-xvfb`, `vnc-x11vnc`, and `vnc-novnc` provide the browser display. Raw
  VNC stays localhost-only; noVNC uses HTTPS with required client certs.

## Install / Refresh

```bash
./install.sh
```

`install.sh` creates the runtime directories with private permissions, installs
the user units, prepares the Chromium sandbox, provisions internal mTLS
material, and enables the services.

## Required Private Configuration

`$HOME/.wispr/env/server.env` should define at least:

```bash
WISPR_BEARER_TOKEN=replace-me
DICTATION_SERVICE_URL=https://dictation.example.com/
WISPR_PLAYWRIGHT_CORE_PATH=/absolute/path/to/playwright-core
WISPR_PLAYWRIGHT_BROWSERS_ROOTS=/absolute/path/to/ms-playwright
```

Deployment-specific hostnames, private IPs, tokens, browser profiles, VNC
passwords, and mTLS private keys stay outside Git.

## Browser extension disk usage

The user timer `wispr-blocker-prune.timer` checks the service profile and
seven lane profiles daily. It considers only AdBlock and Adblock Plus.
It checks the running browser, both Chrome preferences files, and staged
updates. A candidate must be unreferenced, below a known installed or
queued version, and at least 48 hours old. Ambiguous state skips that
extension until a later check and makes the job report a failure in systemd.
Sleeping workers are checked against Chromium’s live extension registry.
No browser restart is needed.

Preview with `node deploy/prune-blocker-versions.mjs --dry-run` from the
repository root. Inspect the last run with
`journalctl --user -u wispr-blocker-prune.service`.
