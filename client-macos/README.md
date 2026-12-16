# wispr for macOS

Choose **Dictation** from the menu bar or use the global shortcut. wispr sends the
recording to your configured [dictation server](../contract/transcribe.md) and pastes
the transcript into the focused app. The optional build adds **Voice agent…**.

## Build & run
```sh
cd client-macos
./scripts/package_app.sh        # -> wispr.app (Info.plist, app icon, stable local signing)
open ./wispr.app              # configure in Dictation settings or seed via env
# WISPR_SERVER_URL=https://wispr.local:8443 \
# WISPR_TOKEN=replace-me \
#   open ./wispr.app
```
Set the server URL in Dictation settings or seed it once with `WISPR_SERVER_URL`. The token and client
mTLS files are stored under `~/Library/Application Support/wispr` with private permissions.

New builds create a local signing identity and save its random keychain password in
`~/Library/Application Support/wispr/signing-keychain.pass` with mode `0600`.
An existing unlocked identity works automatically. If an older keychain is locked,
unlock it in Keychain Access or supply `WISPR_SIGNING_KEYCHAIN_PASSWORD` privately
for the build. Ad-hoc signing can require granting microphone and Accessibility access again.

## Optional voice agent

The default build has no LiveKit dependency. To add voice, use Xcode 26 or newer
with Swift 6.2 and [LiveKit Swift 2.21.0](https://github.com/livekit/client-sdk-swift/releases/tag/2.21.0).
Run these commands from `client-macos`, replacing the example origin with the approved host.

```sh
WISPR_BUILD_TALK=1 WISPR_PUBLIC_ORIGIN=https://voice.example.org ./scripts/package_app.sh
open ./wispr.app
```

The packaged HTTPS origin must match a host already configured for client certificates
(port 443 or 8443). Without a matching origin the voice window stays offline. The
app requests a [room](../talk/) with an empty `POST /v1/app/room` using the existing
mTLS identity. It blocks redirects and sends no dictation token. The server must
authorize this device separately. Packaging the app grants no access.

Open **Voice agent…** and choose **Start**. The microphone turns on while the call
connects. Wait for **Listening**, then speak. Phonic processes your voice and may
retain audio and transcripts. **Mute** silences your microphone. **End** or closing
the window disconnects. The orb follows participant audio levels and respects Reduce
Motion. Calls bypass history, paste and queued dictation retries. Dictation and retries
pause during a call.

This optional build has not yet been compiled or run on macOS. Check signing, audio
in both directions, muting, closing the window and resuming dictation before use.

## GUI
- **Floating HUD pill** (bottom-center, always-on-top, non-activating so it never steals focus):
  live **waveform** while recording → **"transcribing…"** during the wait → brief **"inserted"** / error.
- **Menu-bar state machine**: `waveform` idle → `mic.fill` (red) recording → `waveform` (yellow)
  transcribing → green check / orange error.
- **Dock icon** — Click wispr to reopen Dictation settings when no window is visible.
- **Dictation settings** — Set the server URL, bearer token, **activation mode**, global **shortcut** (click to
  record a new combo) and **microphone**. Choose **Test connection** to check `/healthz`.
- **History** window: recent transcripts (persisted), **Copy** or **Paste** (re-insert into the last app).

## Activation in Dictation settings
- **Toggle** — press the shortcut to start, press again to stop.
- **Push-to-talk** — hold the shortcut to record, release to send.
- Default shortcut: **⌘⇧1** (⌘⌥Space collides with Finder's "Search This Mac"). Rebind in Dictation settings.

## Permissions (first run)
- **Microphone** — prompted on first launch (`NSMicrophoneUsageDescription` in the bundle).
- **Accessibility** — System Settings ▸ Privacy & Security ▸ Accessibility, enable **wispr**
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
| `Talk.swift` / `VoiceOrb.swift` | optional voice session, controls and animated orb |
