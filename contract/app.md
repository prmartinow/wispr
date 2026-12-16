# WISPR device service

The app uses one HTTPS origin. It presents its client certificate during TLS.
Only explicitly approved clients can use these routes. The edge must verify
the certificate, check the device fingerprint and **replace** Authorization
with a dedicated server credential. Reject all other routes for this identity.
Never accept a client-supplied identity or an arbitrary upstream URL.

| Request | Successful response |
| --- | --- |
| `GET /v1/app/ready` | 204. Checks authorization and service reachability without calling a provider. |
| `POST /v1/app/dictate` | JSON with a single string field, `text`. Send the [batch WAV](transcribe.md) as the sole multipart field, `audio`. Limit the request to 9,000,000 bytes. |
| `GET /v1/app/voice` | Upgrade to a WebSocket on this same host. One active call per service. |
| Optional `POST /v1/app/room` | An empty request to a separately deployed [LiveKit room issuer](talk.md). This requires a separate upstream credential. The default device service does not provide it. |

No query parameters, browser origins or redirects. Never log audio, returned
transcripts, authorization headers or WebSocket payloads. Treat a TLS failure,
401 or 403 as an access failure. A busy service returns 409. Do not retry
speech automatically.

## Real-time audio

Use raw little-endian 16-bit mono PCM sampled at 24 kHz. Each client binary
message is 960 bytes (20 ms). The server waits at most ten seconds for the
first frame before opening Phonic. While muted the phone sends silence.
The server sends binary messages of up to 960 bytes and text JSON messages
using the [turn and timer events](talk.md). On `interrupt`, discard queued
playback immediately. Close the socket on hang-up, background or failure.
The service enforces a ten-minute call limit.

## Operator setup

1. Install the dependencies in [talk](../talk/README.md) and run one
   `python owner.py` process. It listens only on IPv4 loopback port 8092.
   Configure separate `WISPR_APP_TOKEN`, `WISPR_BEARER_TOKEN` and
   `PHONIC_API_KEY` values via private service configuration. The second
   authenticates to the local dictation server on port 8090. The first is a
   fresh random secret shared only with the trusted proxy.
2. Use [the proxy example](../deploy/mtls/app.caddy.example) on a dedicated
   HTTPS host or integrate the handlers before existing routes. Keep all
   existing client checks. Pin the verified device certificate using the
   lowercase, unseparated SHA-256 digest of its DER bytes. Only add the
   public certificate to the trust pool. Do not trust a subject name alone.
3. Validate the proxy configuration and test a permitted certificate, a
   different certificate and no certificate before rollout. The last two
   must not reach the protected routes. Revoke a device by removing both
   its fingerprint and its trust entry, then terminate any active session.
   Reload private credentials after rotation.
