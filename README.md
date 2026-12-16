# WISPR

Choose **Dictation** or **Voice agent**. The [Android app](client-android/README.md)
connects through a [private device service](contract/app.md). The [Mac app](client-macos/README.md)
keeps dictation shortcuts and supports an optional LiveKit voice panel.

- **Dictation** transcribes a recording. Copy or share the result on Android,
  or insert it into the focused app on macOS.
- **Voice agent** supports spoken replies, interruption, mute and a visual timer.
  Speech processing begins only when you start a conversation.

## Layout

- `client-android/` - Kotlin and Compose app.
- `client-macos/` - Swift/AppKit menu bar and Dock app.
- `talk/` - Private device service, voice worker and optional LiveKit room issuer.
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
