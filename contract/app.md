# wispr device service

The app uses one HTTPS origin. It presents its client certificate during TLS.
Only explicitly approved clients can use these routes. The edge must verify
the certificate, check the device fingerprint and **replace** Authorization
with a dedicated server credential. Reject all other routes for this identity.
Never accept a client-supplied identity or an arbitrary upstream URL.

| Request | Successful response |
| --- | --- |
| `GET /v1/app/ready` | 204. Checks authorization and service reachability without calling a provider. |
| `POST /v1/app/dictate` | JSON with a single string field, `text`. Send the [batch WAV](transcribe.md) as the sole multipart field, `audio`. Limit the request to 9,000,000 bytes. |
| `GET /v1/app/voice` | Older apps receive `voice_unavailable` and a close frame. |
| `POST /v1/app/room` | Empty body with a fresh UUIDv4 `X-Request-ID`. Returns only `url`, `room`, `token`. |
| `DELETE /v1/app/room` | End the active room using the same request ID. Returns 204. |

No query parameters, browser origins or redirects. Never log audio, returned
transcripts, authorization headers or WebSocket payloads. Treat a TLS failure,
401 or 403 as an access failure. A busy service returns 409. Do not retry
speech automatically.

## Real-time audio

Authenticated room POST and DELETE return 503 with no fallback. Local signing
settings cannot enable admission. Only offline tests inject a protected issuer
client into the app. There is no runtime switch.

### Offline issuer contract

Use one verified device per dedicated app bearer. The proxy must replace the
bearer and retain exactly one canonical lowercase UUIDv4 `X-Request-ID`.
The gateway binds that ID to the authenticated credential before sending
anything. A caller cannot supply an upstream key or select a room. Sharing
the bearer across devices would collapse ownership. Drain rooms before
rotating it.

The client sends empty POST and DELETE requests to `/room` at a fixed private
IP over TLS 1.3, using the same UUID as `Idempotency-Key`. It requires the
issuer certificate pin and matching IP subject alternative name. Give it only
the gateway TLS identity. The worker identity and room signer stay separate.
Only a no-store JSON response with exactly the configured WSS origin, a
`wispr-voice-` UUIDv4 room and a compact participant token is returned.
The gateway treats the token as opaque. The issuer and worker enforce its
permissions and dispatch binding.

Maintain one private, durable SQLite file for the gateway, separate from the
issuer. Create it once. Preserve all IDs on restart and rollback. Never
restore older snapshots over spent rows. Missing or locked state disables
voice. An existing ID cannot open a second room. An interrupted or malformed
creation triggers withdrawal by that ID. Startup and graceful shutdown also
withdraw unfinished rooms. Only a confirmed 204 closes a withdrawal.
An unconfirmed withdrawal blocks new rooms across restart and requires
issuer-side reconciliation before release. Never retry a creation to resolve
uncertainty. Dictation has its own credential and remains independent.

### Release requirements

Before enabling voice, require a protected authority that authenticates the
caller and binds the exact room, dispatch ID, participant and original Unix
expiry (at most 600 seconds). Never derive that binding from dispatch metadata.
Require one `wispr-phonic` dispatch, durable replay protection and withdrawal,
and a 30-second microphone-only join token without data publishing. The worker
must independently check the binding and disconnect on departure. Android
expects `wispr-agent` to signal `voice_ready` on `wispr.talk`.

## Operator setup

1. Install the dependencies in [talk](../talk/README.md) and run one
   `python owner.py` process. It listens only on IPv4 loopback port 8092.
   Configure separate `WISPR_APP_TOKEN` and `WISPR_BEARER_TOKEN` values via private service configuration. The second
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
