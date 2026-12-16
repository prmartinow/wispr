# wispr Talk for Android

A foreground Kotlin and Jetpack Compose voice client for the [Talk service](../talk/).
It uses the native LiveKit SDK. It has no connection to the Wispr dictation queue.
Phonic processes the call and may retain audio and transcripts.

## Build

Use JDK 17, Gradle 9.5.0, Android SDK 37.1 and Build Tools 37.0.0.
Set `ANDROID_HOME` to your Android SDK and run these commands from
`client-android/`. Add `--offline` if you have cached the dependencies.

```sh
gradle testDebugUnitTest assembleDebug
apk=build/outputs/apk/debug/wispr-talk-debug.apk
apksigner verify "$apk"
adb install -r "$apk"
```

The app ID is `de.wispr.talk`. The app supports Android 8.0 and newer.
Use the same debug signing key for updates. An APK signed with a different
debug key needs a fresh install.

## Run

1. Tap **Set up Talk**. Enter the HTTPS origin of the Talk service and its
   dedicated access token without the `Bearer` prefix. Keep provider and LiveKit
   secrets on the server. Tap **Done**.
2. Tap **Start**, grant microphone access and wait for **Listening**.
   Try “Set a timer for thirty seconds.” The counter is visual and lasts only
   during this call. **Mute** turns off microphone transmission.
3. Tap **End** or leave the activity to disconnect and release the room.
   Settings stay in activity memory and disappear when the activity is destroyed.

The orb follows microphone volume in turquoise while listening, folds inward
in violet while preparing a reply, and follows the agent’s voice in amber and
pink while speaking. Interrupt a reply to return to listening. The microphone
badge stays independent, so you can still see the agent speaking on mute.
The meter uses the call’s existing audio tracks and keeps no audio samples.

For a debug build only, `adb reverse tcp:PORT tcp:PORT` lets the phone use
`http://127.0.0.1:PORT` on the ADB host. A loopback LiveKit signaling URL
(`ws://127.0.0.1:PORT`) needs its own reverse mapping. WebRTC media also needs a
reachable ICE route. ADB reverse alone does not forward UDP.

## Smoke check

On a fresh emulator, check that **Set up Talk** shows both inputs, rejects
cleartext addresses outside debug loopback, and masks the token. Tap **Cancel**
to return to the idle screen. No network request or microphone permission
prompt should occur until **Start**. With a configured service, verify that a
denied permission or unavailable service shows a retry, an active room waits for
the agent’s `voice_ready`, and backgrounding drops the microphone.

Mute while listening and check that the orb settles to a still grey. With
Android animations disabled, the orb should change color and the status label
should update on each turn without continuous motion.

For the time limit check, send `{"status":"call_ended"}` from `wispr-agent` on
`wispr.talk` before disconnecting. Expect **Ready to talk** and **Start**, with
the microphone off and any timer cleared. An unexpected disconnect or a
`voice_unavailable` event should still show **Retry**.
