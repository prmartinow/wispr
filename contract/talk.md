# wispr Talk

A call has one human and one worker. Start a new room for each attempt. Dictation endpoints and the pending recording queue never participate in a call.

## Request a room

Send an empty `POST /v1/talk/room` with `Authorization: Bearer <talk-token>` over HTTPS. The token grants access to the private Talk service. It is separate from the dictation token. Do not follow redirects or send this header to LiveKit.

The response is HTTP 200 with `Cache-Control: no-store`.

```json
{
  "url": "wss://livekit.example.org",
  "room": "wispr-talk-02d47c3d-2ac5-4fa8-a3a1-a9eef6afb876",
  "token": "<short-lived participant JWT>"
}
```

| Status | Meaning | Client behavior |
| --- | --- | --- |
| 400 | Unexpected body | Send an empty POST |
| 401 | Invalid Talk token | Ask for a new token |
| 409 | Another call is active or starting | End that call or wait before retrying |
| 503 | Worker could not join LiveKit | Show a retry action |

The worker joins first. The client grant expires after 60 seconds and allows microphone publication and subscription in this room only. The worker abandons rooms without a subscribed microphone after 25 seconds. The demo limits an established session to ten minutes including setup. The timer belongs to the call and is cleared on disconnect.

## Start and end a turn

1. Subscribe to room events before connecting. Join the returned URL with the participant JWT. Check the room name, publish a microphone track and subscribe to the worker’s audio.
2. Wait for readiness. The microphone can be active during setup. The service opens its [Phonic speech connection](https://docs.phonic.ai/docs/build/with-web-sockets/via-web-sockets) only after subscribing to the client's microphone.
3. Accept reliable JSON messages only on topic `wispr.talk` from identity `wispr-agent`. Ignore unknown fields and status values. No transcripts are required.
4. On End, failure or departure, shut down the microphone and disconnect. A retry opens a new call. Never queue audio for replay.

| `status` | Meaning |
| --- | --- |
| `voice_ready` | Phonic accepted the configuration. The user can speak. |
| `listening` | Ready for input or the user interrupted the reply |
| `thinking` | Speech ended and a response is pending |
| `speaking` | The worker received the first audio of a reply |
| `timer` | `remaining_seconds` is an integer or null. Update a monotonic countdown independently of the call status. |
| `call_ended` | Normal provider end or session limit. Release the microphone and return to idle. |
| `voice_unavailable` | End this session and offer a retry |

The worker requests mono PCM16 at 24 kHz. LiveKit handles the device rate and transport. A Phonic interruption flushes local playout and suppresses late response audio until the next assistant turn. A speaking event indicates generated audio. Only the device can confirm audible output.
