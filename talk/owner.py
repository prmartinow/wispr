"""Loopback-only Android gateway. The mTLS proxy replaces the Authorization header."""

import hmac
import os
from dataclasses import dataclass, field

import aiohttp
from aiohttp import web
MAX_UPLOAD = 9_000_000
TRANSCRIBE_URL = "http://127.0.0.1:8090/transcribe"


@dataclass(frozen=True)
class Config:
    app_token: str = field(repr=False)
    dictation_token: str = field(repr=False)

    def __post_init__(self):
        values = (self.app_token, self.dictation_token)
        if len(set(values)) != 2 or any(not v or not all("!" <= c <= "~" for c in v) for v in values):
            raise ValueError("Set distinct nonempty app and dictation credentials")

    @classmethod
    def from_env(cls):
        return cls(os.environ["WISPR_APP_TOKEN"], os.environ["WISPR_BEARER_TOKEN"])


async def read_audio(request):
    if request.content_type != "multipart/form-data" or "Content-Encoding" in request.headers:
        raise web.HTTPUnsupportedMediaType()
    if (request.content_length or 0) > MAX_UPLOAD:
        raise web.HTTPRequestEntityTooLarge(MAX_UPLOAD)
    try:
        parts = await request.multipart()
        part = await parts.next()
        if not isinstance(part, aiohttp.BodyPartReader) or part.name != "audio":
            raise web.HTTPBadRequest()
        audio = await part.read()
        if not audio or await parts.next() is not None:
            raise web.HTTPBadRequest()
        if request.content.total_bytes > MAX_UPLOAD:
            raise web.HTTPRequestEntityTooLarge(MAX_UPLOAD)
        return audio
    except web.HTTPException:
        raise
    except Exception:
        raise web.HTTPBadRequest() from None


async def transcribe(audio, token):
    # Rebuild just the one allowed part. Never forward cookies, client headers or filenames.
    body = aiohttp.FormData()
    body.add_field("audio", audio, filename="voice.wav", content_type="audio/wav")
    headers = {"Authorization": f"Bearer {token}"}
    try:
        async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=115)) as http:
            async with http.post(TRANSCRIBE_URL, data=body, headers=headers, allow_redirects=False) as reply:
                if reply.status in {400, 409, 413, 415, 429, 503, 504}:
                    return web.Response(status=reply.status)
                if reply.status != 200:
                    raise web.HTTPBadGateway()
                text = (await reply.json())["text"]
                if not isinstance(text, str):
                    raise web.HTTPBadGateway()
                return web.json_response({"text": text}, headers={"Cache-Control": "no-store"})
    except TimeoutError:
        raise web.HTTPGatewayTimeout() from None
    except (aiohttp.ClientError, KeyError, TypeError, ValueError):
        raise web.HTTPBadGateway() from None


def make_app(config: Config, *, offline_rooms=None) -> web.Application:
    expected = f"Bearer {config.app_token}".encode()

    @web.middleware
    async def authorize(request, handler):
        auth = request.headers.getall("Authorization", [])
        if len(auth) != 1 or not hmac.compare_digest(auth[0].encode(), expected):
            raise web.HTTPUnauthorized()
        if "Origin" in request.headers:
            raise web.HTTPForbidden()
        if request.query_string or (request.method == "GET" and request.can_read_body):
            raise web.HTTPBadRequest()
        return await handler(request)

    async def ready(request):
        return web.Response(status=204, headers={"Cache-Control": "no-store"})

    async def dictate(request):
        return await transcribe(await read_audio(request), config.dictation_token)

    async def voice(request):
        # Older installations need a terminal status before sending microphone audio.
        socket = web.WebSocketResponse(compress=False, timeout=1)
        await socket.prepare(request)
        await socket.send_json({"status": "voice_unavailable"})
        await socket.close()
        return socket

    async def room(request):
        # Only the offline harness injects a client. No production configuration switch.
        if offline_rooms is not None:
            return await offline_rooms.handle(request, config.app_token)
        raise web.HTTPServiceUnavailable(headers={"Cache-Control": "no-store"})

    app = web.Application(middlewares=[authorize], client_max_size=MAX_UPLOAD)
    if offline_rooms is not None:
        app.cleanup_ctx.append(offline_rooms.lifecycle)
    app.router.add_delete("/v1/app/room", room)
    app.router.add_get("/v1/app/ready", ready, allow_head=False)
    app.router.add_get("/v1/app/voice", voice, allow_head=False)
    app.router.add_post("/v1/app/room", room)
    app.router.add_post("/v1/app/dictate", dictate)
    return app


if __name__ == "__main__":
    web.run_app(make_app(Config.from_env()), host="127.0.0.1", port=8092,
                handler_cancellation=True, access_log=None)
