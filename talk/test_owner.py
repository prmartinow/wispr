"""Loopback HTTP and WebSocket tests with synthetic audio and throwaway credentials."""

import asyncio
import base64
import secrets
import unittest
from unittest.mock import patch

import aiohttp
from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer

import owner
from conversation import CONFIG, FRAME_BYTES

VOICE = "/v1/app/voice"
DICTATE = "/v1/app/dictate"
READY = "/v1/app/ready"
PCM = bytes(range(240)) * 4


def upload(*names):
    form = aiohttp.FormData()
    for name in names:
        form.add_field(name, PCM, filename="input.wav", content_type="audio/wav")
    return form


class OwnerTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.config = owner.Config(*(secrets.token_hex(32) for _ in range(3)))
        self.headers = {"Authorization": f"Bearer {self.config.app_token}"}
        self.events = asyncio.Queue()
        self.closed = asyncio.Event()
        self.posts = []
        self.result = 200

        async def provider(request):
            socket = web.WebSocketResponse()
            await socket.prepare(request)
            try:
                async for msg in socket:
                    self.events.put_nowait((socket, request.headers["Authorization"], msg.json()))
            finally:
                self.closed.set()
            return socket

        async def dictate(request):
            form = await request.multipart()
            part = await form.next()
            self.posts.append((request.headers, part.name, part.filename, await part.read(), await form.next()))
            if self.result == 307:
                raise web.HTTPTemporaryRedirect("/redirect")
            return web.json_response({"text": "test voice", "private": "omit"}, status=self.result)

        async def redirect(request):
            self.posts.append("redirect")
            return web.Response()

        fake = web.Application()
        fake.router.add_get("/phonic", provider)
        fake.router.add_post("/transcribe", dictate)
        fake.router.add_route("*", "/redirect", redirect)
        server = await self.enterAsyncContext(TestServer(fake))
        self.enterContext(patch("owner.PHONIC_URL", str(server.make_url("/phonic").with_scheme("ws"))))
        self.enterContext(patch("owner.TRANSCRIBE_URL", str(server.make_url("/transcribe"))))
        app = owner.make_app(self.config)
        self.client = await self.enterAsyncContext(TestClient(TestServer(app)))

    async def connect(self):
        return await self.client.ws_connect(VOICE, headers=self.headers)

    async def start(self):
        phone = await self.connect()
        await phone.send_bytes(PCM)
        upstream, header, hello = await asyncio.wait_for(self.events.get(), 1)
        self.assertEqual(header, f"Bearer {self.config.phonic_key}")
        self.assertEqual(hello, CONFIG)
        await upstream.send_json({"type": "ready_to_start_conversation"})
        self.assertEqual(await phone.receive_json(timeout=1), {"status": "voice_ready"})
        _, _, chunk = await asyncio.wait_for(self.events.get(), 1)
        self.assertEqual(base64.b64decode(chunk["audio"]), PCM)
        return phone, upstream

    def test_separate_credentials(self):
        for value in ["", " ", "two words", self.config.phonic_key, self.config.dictation_token]:
            with self.assertRaises(ValueError):
                owner.Config(value, self.config.dictation_token, self.config.phonic_key)
        for value in (self.config.app_token, self.config.dictation_token, self.config.phonic_key):
            self.assertNotIn(value, repr(self.config))

    def test_optional_mtls_voice_config(self):
        import ssl
        from unittest.mock import patch
        tls = ssl.create_default_context()
        cfg = owner.Config(self.config.app_token, self.config.dictation_token, "", voice_tls=tls,
                           voice_url="wss://voice.example.org/v1/sts/ws")
        self.assertIs(cfg.voice_tls, tls)
        with self.assertRaises(ValueError):
            owner.Config(self.config.app_token, self.config.dictation_token, self.config.phonic_key,
                         voice_url="ws://voice.example.org/v1/sts/ws")
        with patch.dict(owner.os.environ, {
            "WISPR_APP_TOKEN": self.config.app_token,
            "WISPR_BEARER_TOKEN": self.config.dictation_token,
            "PHONIC_TLS_CA": "/tmp/ca.crt",
        }, clear=True):
            with self.assertRaises(ValueError):
                owner.Config.from_env()

    async def test_only_three_authenticated_routes(self):
        for method, path in [("GET", READY), ("GET", VOICE), ("POST", DICTATE)]:
            for headers in [{}, {"Authorization": f"Bearer {self.config.dictation_token}"}]:
                self.assertEqual((await self.client.request(method, path, headers=headers)).status, 401)
        self.assertEqual((await self.client.get(READY, headers=self.headers)).status, 204)
        self.assertEqual((await self.client.head(READY, headers=self.headers)).status, 405)
        self.assertEqual((await self.client.post("/v1/app/room", headers=self.headers)).status, 404)
        self.assertEqual((await self.client.get(VOICE, headers=self.headers)).status, 400)
        with self.assertRaises(aiohttp.WSServerHandshakeError) as error:
            await self.client.ws_connect(VOICE, headers=self.headers, origin="https://example.org")
        self.assertEqual(error.exception.status, 403)
        self.assertTrue(self.events.empty())
        self.assertFalse(self.posts)

    async def test_one_call_and_no_paid_connection_before_mic(self):
        with patch("owner.MIC_WAIT_SECONDS", .15):
            phone = await self.connect()
            with self.assertRaises(aiohttp.WSServerHandshakeError) as error:
                await self.connect()
            self.assertEqual(error.exception.status, 409)
            self.assertEqual(await phone.receive_json(timeout=1), {"status": "voice_unavailable"})
            await phone.close()
        self.assertTrue(self.events.empty())
        self.assertFalse(self.closed.is_set())

    async def test_bad_first_frame(self):
        for packet in ("text", b"", PCM[:-2], PCM + b"ab"):
            # A close handshake can finish on the phone before its server task exits.
            async with asyncio.timeout(1):
                while True:
                    try:
                        phone = await self.connect()
                        break
                    except aiohttp.WSServerHandshakeError as error:
                        self.assertEqual(error.status, 409)
                        await asyncio.sleep(.01)
            if isinstance(packet, str):
                await phone.send_str(packet)
            else:
                await phone.send_bytes(packet)
            self.assertEqual((await phone.receive(timeout=1)).type, aiohttp.WSMsgType.CLOSE)
            await phone.close()
        self.assertTrue(self.events.empty())
        self.assertFalse(self.closed.is_set())

    async def test_bidirectional_pcm_status_interrupt_and_close(self):
        async with asyncio.timeout(3):
            phone, upstream = await self.start()
            await phone.send_bytes(PCM[::-1])
            _, _, chunk = await self.events.get()
            self.assertEqual(base64.b64decode(chunk["audio"]), PCM[::-1])
            await upstream.send_json({"type": "user_finished_speaking"})
            self.assertEqual(await phone.receive_json(), {"status": "thinking"})
            await upstream.send_json({"type": "assistant_started_speaking"})
            audio = base64.b64encode(PCM * 15).decode()
            await upstream.send_json({"type": "audio_chunk", "audio": audio})
            self.assertEqual(await phone.receive_json(), {"status": "speaking"})
            self.assertEqual(await phone.receive_bytes(), PCM)
            await upstream.send_json({"type": "user_started_speaking"})
            while (msg := await phone.receive()).type == aiohttp.WSMsgType.BINARY:
                self.assertEqual(msg.data, PCM)
            self.assertEqual(msg.json(), {"status": "interrupt"})
            self.assertEqual(await phone.receive_json(), {"status": "listening"})
            await upstream.send_json({"type": "audio_chunk", "audio": audio})
            await upstream.send_json({"type": "assistant_started_speaking"})
            await upstream.send_json({"type": "audio_chunk", "audio": base64.b64encode(PCM + b"ab").decode()})
            await upstream.send_json({"type": "assistant_finished_speaking"})
            self.assertEqual(await phone.receive_json(), {"status": "speaking"})
            self.assertEqual(await phone.receive_bytes(), PCM)
            self.assertEqual(await phone.receive_bytes(), b"ab")
            self.assertEqual(await phone.receive_json(), {"status": "listening"})
            await upstream.send_json({"type": "assistant_ended_conversation"})
            self.assertEqual(await phone.receive_json(), {"status": "call_ended"})
            await phone.close()
            await self.closed.wait()

    async def test_disconnect_during_provider_start(self):
        phone = await self.connect()
        await phone.send_bytes(PCM)
        await asyncio.wait_for(self.events.get(), 1)
        await phone.close()
        await asyncio.wait_for(self.closed.wait(), 1)

    async def test_total_time_limit(self):
        with patch("owner.CALL_LIMIT_SECONDS", .2):
            phone, _ = await self.start()
            self.assertEqual(await phone.receive_json(timeout=1), {"status": "call_ended"})
            await phone.close()
            await asyncio.wait_for(self.closed.wait(), 1)

    async def test_dictation_rebuilds_upload_and_filters_response(self):
        headers = {**self.headers, "Cookie": "client=omit", "X-App": "omit"}
        result = await self.client.post(DICTATE, headers=headers, data=upload("audio"))
        self.assertEqual(await result.json(), {"text": "test voice"})
        self.assertEqual(result.headers["Cache-Control"], "no-store")
        self.assertEqual(len(self.posts), 1)
        received, name, filename, data, extra = self.posts[0]
        self.assertEqual((name, filename, data, extra), ("audio", "voice.wav", PCM, None))
        self.assertEqual(received["Authorization"], f"Bearer {self.config.dictation_token}")
        self.assertNotIn("Cookie", received)
        self.assertNotIn("X-App", received)

    async def test_no_redirect_or_error_details(self):
        for self.result, expected in [(307, 502), (401, 502), (409, 409), (503, 503)]:
            result = await self.client.post(DICTATE, headers=self.headers, data=upload("audio"))
            self.assertEqual(result.status, expected)
            self.assertNotIn("test voice", await result.text())
        self.assertEqual(len(self.posts), 4)

    async def test_bad_uploads_never_forward(self):
        for body, expected in [(b"audio", 415), (upload("wrong"), 400), (upload("audio", "audio"), 400)]:
            result = await self.client.post(DICTATE, headers=self.headers, data=body)
            self.assertEqual(result.status, expected)
        with patch("owner.MAX_UPLOAD", FRAME_BYTES):
            result = await self.client.post(DICTATE, headers=self.headers, data=upload("audio"))
            self.assertEqual(result.status, 413)
        self.assertFalse(self.posts)
