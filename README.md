# wispr

wispr supports two separate voice workflows.

- **Dictate** is the existing Mac workflow. Record speech, transcribe it on the Node backend and insert the result in the focused app.
- **Talk** is the Android-first voice agent. Start a private call, interrupt spoken answers and control a session timer. The [Android app](client-android/README.md) and [optional Mac build](client-macos/README.md#optional-talk-build) share the same [Talk service](talk/README.md). It can run independently of Chromium and the dictation server.

## Layout

- `client-android/` - Kotlin and Compose Talk app.
- `client-macos/` - Swift/AppKit menu bar and Dock app.
- `talk/` - Python room issuer and speech-to-speech worker.
- `server/` - Node HTTP/WebSocket service and dictation-service browser driver.
- `contract/` - batch, streaming and [Talk](contract/talk.md) API contracts.
- `deploy/` - systemd user units and deployment scripts.
- `docs/` - implementation notes that are safe to keep with the source.

Keep runtime state outside the repository. The server stores its configuration,
browser profiles, certificates, VNC credentials and logs in an app-owned
directory. The Mac client uses the user's Application Support and Logs folders.

## Dictation configuration

Copy `server/.env.example` to a private env file and fill in the deployment
values:

```bash
install -d -m 700 "$HOME/.wispr/env"
cp server/.env.example "$HOME/.wispr/env/server.env"
chmod 600 "$HOME/.wispr/env/server.env"
```

The production systemd templates read `%h/.wispr/env/server.env`. Local
development may still use `server/.env`, which is gitignored.

The macOS client reads the server URL from Settings or from `WISPR_SERVER_URL`
on first launch. The bearer token and client mTLS files are stored outside the
repo with private permissions.
