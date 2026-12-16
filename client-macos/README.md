# client-macos

SwiftUI/AppKit menu-bar + Dock dictation client. Records mic audio → `POST /transcribe` on the
home server → pastes the returned text into the focused app. Builds against
[`../contract/transcribe.md`](../contract/transcribe.md).

## Build & run
```sh
cd client-macos
./scripts/package_app.sh        # -> wispr.app (Info.plist, app icon, stable local signing)
open ./wispr.app              # configure server/token in Settings (gear), or seed via env:
# WISPR_SERVER_URL=https://wispr.local:8443 \
# WISPR_TOKEN=replace-me \
#   open ./wispr.app
```
Set the server URL in Settings or seed it once with `WISPR_SERVER_URL`. The token and client
mTLS files are stored under `~/Library/Application Support/wispr` with private permissions.

New builds create a local signing identity and save its random keychain password in
`~/Library/Application Support/wispr/signing-keychain.pass` with mode `0600`.
An existing unlocked identity works automatically. If an older keychain is locked,
unlock it in Keychain Access or supply `WISPR_SIGNING_KEYCHAIN_PASSWORD` privately
for the build. Ad-hoc signing can require granting microphone and Accessibility access again.

## Optional Talk build

The default build keeps dictation independent of LiveKit. To include Talk, use Xcode 26 or
newer with Swift 6.2 and [LiveKit Swift 2.21.0](https://github.com/livekit/client-sdk-swift/releases/tag/2.21.0).
Run these commands from `client-macos`.

```sh
WISPR_BUILD_TALK=1 ./scripts/package_app.sh
open ./wispr.app
```

Open **Talk…** from the menu bar, enter the HTTPS origin of the [Talk service](../talk/)
and its separate bearer token without the `Bearer` prefix. Choose **Start** and wait for
**Listening**. The microphone publishes while the call connects. Phonic processes your
voice and may retain audio and transcripts. Use **Mute** to silence your microphone.
Choose **End** or close the window to disconnect.

The Talk token stays in memory for the request. Re-enter it for each call. Talk bypasses
dictation history, clipboard insertion and the retry queue. Dictation and retries are
blocked while the call is connecting, active or ending.

This optional build has not been compiled or run on macOS yet. Before a demo, verify
two-way audio and mute, close the window during a call, then test normal dictation.

## GUI
- **Floating HUD pill** (bottom-center, always-on-top, non-activating so it never steals focus):
  live **waveform** while recording → **"transcribing…"** during the wait → brief **"inserted"** / error.
- **Menu-bar state machine**: `waveform` idle → `mic.fill` (red) recording → `waveform` (yellow)
  transcribing → green check / orange error.
- **Dock icon**: wispr is Dock-visible and can be pinned; clicking it reopens Settings when no
  wispr window is visible.
- **Settings** window: server URL, bearer token, **activation mode**, global **shortcut** (click to
  record a new combo), **microphone** picker, and a **Test connection** button (`/healthz`).
- **History** window: recent transcripts (persisted), **Copy** or **Paste** (re-insert into the last app).

## Activation (configurable in Settings)
- **Toggle** — press the shortcut to start, press again to stop.
- **Push-to-talk** — hold the shortcut to record, release to send.
- Default shortcut: **⌘⇧1** (⌘⌥Space collides with Finder's "Search This Mac"). Rebind in Settings.

## Permissions (first run)
- **Microphone** — prompted on first record (`NSMicrophoneUsageDescription` in the bundle).
- **Accessibility** — System Settings ▸ Privacy & Security ▸ Accessibility, enable `wispr`
  (needed for the **global hotkey** monitor and to synthesize ⌘V into other apps).

## Files
| File | Role |
|---|---|
| `AppDelegate.swift` | status item, windows, hotkey wiring, record→transcribe→insert orchestration |
| `AppState.swift` | observable dictation state machine (phase, level, elapsed) |
| `Settings.swift` | persisted settings (UserDefaults) + private bearer token file |
| `HistoryStore.swift` | recent transcripts, JSON in Application Support |
| `AudioRecorder.swift` | mic → WAV mono/16-bit/48 kHz (contract) + live level metering |
| `AudioDevices.swift` | list input devices + set system default input (mic picker) |
| `HotKeyManager.swift` | global shortcut via NSEvent monitor — toggle + push-to-talk |
| `Net.swift` | pinned mTLS identity/CA loading + URLSession delegate |
| `TranscriptionClient.swift` | multipart `POST /transcribe`, `/healthz`, error decoding |
| `TextInserter.swift` | pasteboard + synthesized ⌘V |
| `HUD.swift` | floating pill panel + waveform view |
| `SettingsView.swift` / `HistoryView.swift` | SwiftUI windows |
