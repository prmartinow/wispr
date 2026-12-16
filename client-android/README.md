# wispr for Android

Tap **Dictate** to record a note or **Voice agent** to start a conversation.
The controls change in place. wispr asks for microphone access after the
first tap. Open **About wispr** to check device approval without opening
the microphone or calling a speech provider.

- **Dictate** captures up to 90 seconds of mono PCM at 48 kHz. Tap **Finish**
  to transcribe it. Select, copy or share the text, then tap **Done**.
  If the whole recording is very quiet, the app offers **Discard** or
  **Send anyway** before uploading it. This volume check cannot distinguish
  speech from background noise. If no transcript comes back, **Retry** sends
  the same recording again. Cancel, discard or leave the activity to drop
  pending audio. The app keeps no audio files or transcript database.
- **Voice agent** starts a live conversation. Interrupt a reply by speaking.
  Mute stops the microphone while letting the reply play. End the call or leave
  the app to disconnect. Phonic processes speech and may retain audio and
  transcripts. Timers belong to the call.
- The orb unfolds into a waveform during dictation. In a call it follows your voice in
  turquoise, folds inward in violet while waiting for a response, and follows
  replies in amber and pink. With animations turned off the labels and colors
  still change.

## Build and enroll

Use JDK 17, Gradle 9.5.0, Android SDK 37.1 and Build Tools 37.0.0.
Set `ANDROID_HOME` and run the following in `client-android/`. Substitute the
[device service](../contract/app.md) HTTPS origin.

```sh
gradle -PwisprOrigin=https://voice.example.org testDebugUnitTest assembleDebug
apk=build/outputs/apk/debug/wispr-talk-debug.apk
apksigner verify "$apk"
adb install -r "$apk"
```

Android 8 or newer is required. The application ID remains `de.wispr.talk`.
For distribution, build and sign a release with a protected signing key.
Keep using the same signing key for updates. The app contains the service
origin, never its credentials. Without an origin it stays offline. A debug
build can use an explicit HTTP loopback origin with a port for a synthetic
service. Release builds exclude this exception.

On first launch the app creates a per-installation EC key in Android Keystore.
In **About wispr**, use **Copy public certificate** to transfer only the
certificate to the operator. Approve it on the HTTPS gateway after checking
the fingerprint through a trusted channel. Select **Check access** and expect
**Device approved**. Installing the same APK elsewhere grants no access.
Remove an old certificate when replacing a device, changing the service
origin or reinstalling. Renew before the two-year certificate expires.

## Verification

With a mock service, check that the microphone stays off until you tap
an action. Deny microphone access and return to the two actions. Finish a
silent recording. Verify zero uploads until you choose **Send anyway**.
Return a timeout and verify **Retry** sends the original audio once.
Check cancel, copy and share, mute during listening and speech, interruption, a timer,
manual and timed hang-up, and leaving during capture. A fresh call must start
without a pending timer. An unexpected disconnect should allow a retry.

The default voice transport uses the same authenticated HTTPS host for a
WebSocket. For a separate WebRTC deployment, build with
`-PwisprLiveKit=true` and supply the optional room route in the app contract.
