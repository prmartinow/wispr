# wispr Talk service

The Talk service issues room grants and runs one voice worker independently of dictation. Both the worker and the client need access to the same LiveKit server.

## Start a private demo

Use Python 3.12 or newer. From the repository root, create a private environment.

```sh
cd talk
python3 -m venv .venv
.venv/bin/python -m pip install -r requirements.txt
```

Supply these environment variables to the process through a private service configuration or shell. Use a LiveKit project dedicated to the demo. Provider secrets stay on the server.

| Variable | Value |
| --- | --- |
| `WISPR_TALK_TOKEN` | A new random access token for this private demo. Generate with `openssl rand -hex 32`. |
| `LIVEKIT_URL` | The client-reachable `wss://` endpoint |
| `LIVEKIT_API_KEY`, `LIVEKIT_API_SECRET` | Signing credentials for that LiveKit project |
| `PHONIC_API_KEY` | A key with access to [Phonic 1.1](https://docs.phonic.ai/docs/get-started/overview) |
| `WISPR_TALK_PORT` | Optional. The default HTTP port is 8091 on IPv4 loopback. |

```sh
.venv/bin/python service.py
```

For USB testing with the Android debug APK, run the service and ADB on the same computer. Forward the room request port to the phone.

```sh
adb reverse tcp:8091 tcp:8091
```

Enter `http://127.0.0.1:8091` and **only the Talk token** in the debug APK. This forwards the grant request. The phone still needs direct WebRTC access to LiveKit. After testing, end the call, run `adb reverse --remove tcp:8091`.

For normal Android or Mac use, route an HTTPS origin with a trusted certificate to the service on loopback. Forward just the [room route](../contract/talk.md). Use one service process for the single-call limit. Do not expose a bare HTTP listener or place secrets in a URL. A shared bearer token suits a personal demo. Give individual users their own identities before opening access more broadly.

## What to verify

1. Tap **Start** in [Android](../client-android/README.md) and wait for Listening. Ask “What is two plus three?” Confirm audible speech.
2. Interrupt a longer answer. Confirm the previous reply stops. Check mute and unmute.
3. Ask to start a three-minute timer and add a minute. Check the displayed deadline. The [timer tool](https://docs.phonic.ai/docs/build/tools/websocket_tools) deduplicates calls by ID. It only tracks a countdown during this call. It does not schedule an OS alarm.
4. End or background the app and confirm microphone release. Start a new session and check the previous countdown is gone. Test over Wi-Fi and cellular.

The worker sends live audio to Phonic. It keeps no audio files or transcript database. Phonic can retain audio and transcripts according to the [provider account policy](https://docs.phonic.ai/api-reference/agents/create). Use synthetic or non-sensitive prompts for the demo. Live sessions can incur charges.

## Offline verification

Run from `talk/`. These tests never contact Phonic.

```sh
.venv/bin/python -m unittest discover -v
LIVEKIT_SERVER_BIN="$(command -v livekit-server)" .venv/bin/python -m unittest -v test_loopback
```

The optional integration test launches a local LiveKit process with temporary keys, joins a real WebRTC client, checks different input and output tones, exchanges a timer call with a mock Phonic socket, and verifies hang-up. It uses [LiveKit Server 1.14.0](https://github.com/livekit/livekit/releases/tag/v1.14.0) and loopback UDP. On hosts where WebRTC ignores loopback ICE candidates, use a disposable private network for this test. Never change live server routing to run a fixture.
