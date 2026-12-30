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


class AdmissionTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        import uuid
        from unittest.mock import AsyncMock, MagicMock
        from livekit import api
        self.backend = MagicMock()
        self.backend.room.create_room = AsyncMock()
        self.backend.room.delete_room = AsyncMock()
        def dispatch(room):
            request = self.backend.room.create_room.call_args.args[0]
            agent = request.agents[0]
            return [api.AgentDispatch(id='dispatch', agent_name=agent.agent_name,
                                      room=room, metadata=agent.metadata)]

        self.backend.agent_dispatch.list_dispatch = AsyncMock(side_effect=dispatch)
        self.key = secrets.token_hex(16)
        self.secret = secrets.token_hex(32)
        self.enterContext(patch.dict('os.environ', WISPR_ROOM_URL='wss://rtc.example.org',
                                     WISPR_ROOM_KEY=self.key, WISPR_ROOM_SECRET=self.secret))
        service = self.enterContext(patch('livekit.api.LiveKitAPI'))
        service.return_value.__aenter__.return_value = self.backend
        config = owner.Config(secrets.token_hex(16), secrets.token_hex(16))
        self.headers = {'Authorization': 'Bearer ' + config.app_token, 'X-Request-ID': str(uuid.uuid4())}
        self.client = await self.enterAsyncContext(TestClient(TestServer(owner.make_app(config))))
        self.path = '/v1/app/room'

    async def test_private_grant_and_teardown(self):
        import jwt
        import json
        import uuid
        response = await self.client.post(self.path, headers=self.headers)
        self.assertEqual(response.status, 200)
        result = await response.json()
        self.assertEqual(set(result), {'url', 'room', 'token'})
        claims = jwt.decode(result['token'], self.secret, algorithms=['HS256'], issuer=self.key)
        grant = claims['video']
        self.assertEqual(grant['canPublishSources'], ['microphone'])
        self.assertFalse(grant['canPublishData'])
        self.assertTrue(grant['canSubscribe'])
        request = self.backend.room.create_room.call_args.args[0]
        self.assertEqual(request.name, grant['room'])
        self.assertEqual(request.name, result['room'])
        self.assertEqual(request.agents[0].agent_name, 'wispr-phonic')
        ticket = json.loads(request.agents[0].metadata)
        self.assertEqual(set(ticket), {'participant', 'expires_at'})
        self.assertEqual(ticket['participant'], claims['sub'])
        self.assertIs(type(ticket['expires_at']), int)
        self.assertAlmostEqual(ticket['expires_at'], claims['exp'] + 570, delta=1)
        other = {**self.headers, 'X-Request-ID': str(uuid.uuid4())}
        self.assertEqual((await self.client.delete(self.path, headers=other)).status, 404)
        self.assertEqual((await self.client.delete(self.path, headers=self.headers)).status, 204)
        self.assertEqual((await self.client.post(self.path, headers=self.headers)).status, 409)
        self.backend.room.create_room.assert_awaited_once()
        self.backend.room.delete_room.assert_awaited_once()

    async def test_unconfirmed_dispatch(self):
        self.backend.agent_dispatch.list_dispatch.side_effect = None
        self.backend.agent_dispatch.list_dispatch.return_value = []
        self.assertEqual((await self.client.post(self.path, headers=self.headers)).status, 503)
        self.backend.room.delete_room.assert_awaited_once()

    async def test_mismatched_ticket(self):
        lookup = self.backend.agent_dispatch.list_dispatch
        original = lookup.side_effect

        def mismatch(room):
            result = original(room)
            result[0].metadata = result[0].metadata.replace('device-', 'other-')
            return result

        lookup.side_effect = mismatch
        self.assertEqual((await self.client.post(self.path, headers=self.headers)).status, 503)
        self.backend.room.delete_room.assert_awaited_once()

    async def test_expired_ticket(self):
        from unittest.mock import Mock
        clock = Mock()
        clock.time.side_effect = [1000, 1600]
        with patch('rooms.time', clock):
            self.assertEqual((await self.client.post(self.path, headers=self.headers)).status, 503)
        self.backend.room.delete_room.assert_awaited_once()
