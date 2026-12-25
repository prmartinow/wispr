"""Loopback-only Android gateway. The mTLS proxy replaces the Authorization header."""

import asyncio
import hmac
import os
import ssl
from dataclasses import dataclass, field

import aiohttp
from aiohttp import web
from livekit import rtc

from conversation import FRAME_BYTES, PHONIC_URL, RATE, converse, until_first

MIC_WAIT_SECONDS = 10
CALL_LIMIT_SECONDS = 600
MAX_UPLOAD = 9_000_000
TRANSCRIBE_URL = "http://127.0.0.1:8090/transcribe"


@dataclass(frozen=True)
class Config:
    app_token: str = field(repr=False)
    dictation_token: str = field(repr=False)
    phonic_key: str = field(repr=False)
    voice_tls: ssl.SSLContext | None = field(default=None, repr=False)
    voice_url: str | None = None

    def __post_init__(self):
        if self.voice_tls is None:
            values = (self.app_token, self.dictation_token, self.phonic_key)
            if len(set(values)) != 3 or any(not v or not all("!" <= c <= "~" for c in v) for v in values):
                raise ValueError("Set distinct nonempty app, dictation and voice credentials")
        else:
            values = (self.app_token, self.dictation_token)
            if len(set(values)) != 2 or any(not v or not all("!" <= c <= "~" for c in v) for v in values):
                raise ValueError("Set distinct nonempty app and dictation credentials")
        if self.voice_url is not None and not self.voice_url.startswith("wss://"):
            raise ValueError("Voice endpoint must use wss://")

    @classmethod
    def from_env(cls):
        url = os.environ.get("PHONIC_URL") or None
        tls_vars = ("PHONIC_TLS_CA", "PHONIC_TLS_CERT", "PHONIC_TLS_KEY")
        present = [name for name in tls_vars if os.environ.get(name)]
        if present:
            if len(present) != len(tls_vars):
                raise ValueError("Set PHONIC_TLS_CA, PHONIC_TLS_CERT and PHONIC_TLS_KEY together")
            tls = ssl.create_default_context(cafile=os.environ["PHONIC_TLS_CA"])
            tls.load_cert_chain(os.environ["PHONIC_TLS_CERT"], os.environ["PHONIC_TLS_KEY"])
            return cls(os.environ["WISPR_APP_TOKEN"], os.environ["WISPR_BEARER_TOKEN"],
                       "", voice_tls=tls, voice_url=url)
        return cls(os.environ["WISPR_APP_TOKEN"], os.environ["WISPR_BEARER_TOKEN"],
                   os.environ["PHONIC_API_KEY"], voice_url=url)


class Phone:
    """Adapt PCM over WebSocket to the existing conversation stream and playback source."""

    def __init__(self, socket):
        self.socket = socket
        self.frames = asyncio.Queue(maxsize=50)
        self.turn = 0
        self.flush = False
        self.next_frame = 0.0

    async def receive(self):
        async for message in self.socket:
            if message.type != aiohttp.WSMsgType.BINARY or len(message.data) != FRAME_BYTES:
                await self.socket.close(code=aiohttp.WSCloseCode.UNSUPPORTED_DATA)
                return
            # Keep reading hangups during provider startup. Drop stale audio on overload.
            if self.frames.full():
                self.frames.get_nowait()
            self.frames.put_nowait(message.data)

    async def microphone(self, first):
        block = first
        while True:
            yield rtc.AudioFrameEvent(rtc.AudioFrame(block, RATE, 1, FRAME_BYTES // 2))
            block = await self.frames.get()

    async def talk(self, config):
        first = await asyncio.wait_for(self.frames.get(), MIC_WAIT_SECONDS)
        auth = config.voice_tls if config.voice_tls is not None else config.phonic_key
        await converse(self.microphone(first), self, self.notify, auth, config.voice_url or PHONIC_URL)

    def clear_queue(self):
        self.turn += 1
        self.next_frame = 0.0
        self.flush = True

    async def notify(self, status, **fields):
        # Playback signals listening immediately after a barge-in. Its final cleanup
        # also clears the queue, but must not flush the last audible reply.
        if self.flush and status == "listening":
            self.flush = False
            await self.socket.send_json({"status": "interrupt"})
        await self.socket.send_json({"status": status, **fields})

    async def wait_for_playout(self):
        delay = self.next_frame - asyncio.get_running_loop().time()
        if delay > 0:
            await asyncio.sleep(delay)

    async def capture_frame(self, frame):
        turn = self.turn
        await self.wait_for_playout()
        if turn != self.turn:
            return
        now = asyncio.get_running_loop().time()
        self.next_frame = (self.next_frame if now - self.next_frame < 0.005 else now) + frame.samples_per_channel / RATE
        await self.socket.send_bytes(bytes(frame.data))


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


def make_app(config: Config) -> web.Application:
    expected = f"Bearer {config.app_token}".encode()
    slot = asyncio.Lock()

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
        # aiohttp 3.14 rejects messages at the limit. The receiver enforces the exact frame size.
        socket = web.WebSocketResponse(max_msg_size=FRAME_BYTES + 1, compress=False, heartbeat=20, timeout=1)
        if not socket.can_prepare(request).ok:
            raise web.HTTPBadRequest()
        if slot.locked():
            raise web.HTTPConflict()
        async with slot:
            await socket.prepare(request)
            phone = Phone(socket)
            limit = asyncio.timeout(CALL_LIMIT_SECONDS)
            status = "call_ended"
            try:
                async with limit:
                    await until_first(phone.receive(), phone.talk(config))
            except Exception:
                if not limit.expired():
                    status = "voice_unavailable"
            finally:
                if not socket.closed:
                    try:
                        await asyncio.wait_for(phone.notify(status), 1)
                    except (TimeoutError, ConnectionError, RuntimeError):
                        pass
                    await socket.close()
            return socket

    app = web.Application(middlewares=[authorize], client_max_size=MAX_UPLOAD)
    app.router.add_get("/v1/app/ready", ready, allow_head=False)
    app.router.add_get("/v1/app/voice", voice, allow_head=False)
    app.router.add_post("/v1/app/dictate", dictate)
    return app


if __name__ == "__main__":
    web.run_app(make_app(Config.from_env()), host="127.0.0.1", port=8092,
                handler_cancellation=True, access_log=None)
