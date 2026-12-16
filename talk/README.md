# WISPR voice services

The [device service](../contract/app.md) handles both Android modes on a single
HTTPS origin. Run `owner.py` behind a mutually authenticated proxy with the
private service configuration from the contract. The remaining setup here
covers the optional LiveKit deployment.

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

For Android or Mac, configure a trusted HTTPS proxy to accept the approved
client certificate on `POST /v1/app/room` and forward only that route to
`POST /v1/talk/room` on this private service. Replace the Authorization header
with the dedicated Talk bearer on the proxy. The regular Android build uses
the device service instead. See the [app contract](../contract/app.md).

## What to verify

1. Tap **Start conversation** in [Android](../client-android/README.md) and wait for Listening. Ask “What is two plus three?” Confirm audible speech.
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
