"""Loopback HTTP and WebSocket tests with synthetic audio and throwaway credentials."""

import secrets
import unittest
from unittest.mock import patch

import aiohttp
from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer

import owner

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
        self.config = owner.Config(*(secrets.token_hex(32) for _ in range(2)))
        self.headers = {"Authorization": f"Bearer {self.config.app_token}"}
        self.posts = []
        self.result = 200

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
        fake.router.add_post("/transcribe", dictate)
        fake.router.add_route("*", "/redirect", redirect)
        server = await self.enterAsyncContext(TestServer(fake))
        self.enterContext(patch("owner.TRANSCRIBE_URL", str(server.make_url("/transcribe"))))
        app = owner.make_app(self.config)
        self.client = await self.enterAsyncContext(TestClient(TestServer(app)))

    async def test_unavailable(self):
        socket = await self.client.ws_connect(VOICE, headers=self.headers)
        self.assertEqual(await socket.receive_json(), {"status": "voice_unavailable"})
        self.assertEqual((await socket.receive()).type, aiohttp.WSMsgType.CLOSE)
        for headers, status in [({}, 401), (self.headers, 503), ({**self.headers, "Origin": "null"}, 403)]:
            self.assertEqual((await self.client.post("/v1/app/room", headers=headers)).status, status)
        self.assertFalse(self.posts)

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
        with patch("owner.MAX_UPLOAD", len(PCM)):
            result = await self.client.post(DICTATE, headers=self.headers, data=upload("audio"))
            self.assertEqual(result.status, 413)
        self.assertFalse(self.posts)

    async def test_local_settings_cannot_enable_rooms(self):
        import uuid
        with patch.dict('os.environ', WISPR_ROOM_URL='wss://rtc.example.org',
                        WISPR_ROOM_KEY=secrets.token_hex(16), WISPR_ROOM_SECRET=secrets.token_hex(32)), \
                patch("livekit.api.LiveKitAPI") as backend, patch("livekit.api.AccessToken") as sign:
            client = await self.enterAsyncContext(TestClient(TestServer(owner.make_app(self.config))))
            headers = {**self.headers, 'X-Request-ID': str(uuid.uuid4())}
            for method in ('POST', 'DELETE'):
                response = await client.request(method, '/v1/app/room', headers=headers)
                self.assertEqual(response.status, 503)
                self.assertEqual(response.headers['Cache-Control'], 'no-store')
            backend.assert_not_called()
            sign.assert_not_called()
            self.assertFalse(self.posts)


class BindingTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        import time
        import json
        from unittest.mock import AsyncMock, MagicMock
        from livekit import api
        from rooms import Binding
        self.binding = Binding('wispr-voice-original', 'dispatch', 'device', int(time.time()) + 600)
        self.dispatch = api.AgentDispatch(id='dispatch', room=self.binding.room, agent_name='wispr-phonic',
                                          metadata=json.dumps(dict(participant='device', expires_at=self.binding.expires_at)))
        self.backend = MagicMock()
        self.lookup = self.backend.agent_dispatch.list_dispatch = AsyncMock(return_value=[self.dispatch])
        self.delete = self.backend.room.delete_room = AsyncMock()

    def check_cleanup(self):
        self.delete.assert_awaited_once()
        self.assertEqual(self.delete.await_args.args[0].room, self.binding.room)

    async def reject(self):
        with self.assertRaises(ValueError):
            async with self.binding.confirmed(self.backend):
                self.fail('unexpected admission')
        self.check_cleanup()

    async def test_teardown(self):
        async with self.binding.confirmed(self.backend):
            self.delete.assert_not_awaited()
        self.check_cleanup()

    async def test_copied_metadata(self):
        self.dispatch.room = 'wispr-voice-other'
        await self.reject()

    async def test_replaced_dispatch(self):
        self.dispatch.id = 'other'
        await self.reject()

    async def test_wrong_identity(self):
        self.dispatch.metadata = self.dispatch.metadata.replace('device', 'other')
        await self.reject()

    async def test_duplicate(self):
        self.lookup.return_value = [self.dispatch, self.dispatch]
        await self.reject()

    async def test_expired(self):
        with patch('rooms.time.time', return_value=self.binding.expires_at):
            await self.reject()

    async def test_cleanup_failure_propagates(self):
        self.delete.side_effect = TimeoutError
        with self.assertRaises(TimeoutError):
            async with self.binding.confirmed(self.backend):
                pass
        self.check_cleanup()
