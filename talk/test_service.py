import asyncio
import base64
import secrets
import unittest
from unittest.mock import AsyncMock, Mock, patch

from aiohttp.test_utils import TestClient, TestServer
from livekit import api

from conversation import CONFIG, FRAME_BYTES, Playback
from service import Config, make_app


class RoomTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.config = Config(secrets.token_hex(32), "wss://livekit.example.org", "dev",
                             secrets.token_hex(32), secrets.token_hex(32))
        self.headers = {"Authorization": f"Bearer {self.config.token}"}
        self.client = await self.enterAsyncContext(TestClient(TestServer(make_app(self.config))))
        factory = self.enterContext(patch("service.Call"))
        self.call = factory.return_value
        self.call.name = "wispr-talk-test"
        self.call.join = AsyncMock()
        self.call.run = AsyncMock(side_effect=self.wait)
        self.call.closed = asyncio.Event()
        self.call.close = AsyncMock()
        self.call.room.isconnected.return_value = True
        self.call.notify = AsyncMock(side_effect=lambda status: self.call.closed.set())

    async def wait(self, *args):
        await asyncio.Event().wait()

    async def post(self, **kwargs):
        return await self.client.post("/v1/talk/room", **kwargs)

    async def test_authorize_before_opening_a_room(self):
        self.assertEqual((await self.post()).status, 401)
        self.assertEqual((await self.post(headers={"Authorization": "Bearer wrong"})).status, 401)
        self.assertEqual((await self.post(headers=self.headers, data=b"unexpected")).status, 400)
        self.call.join.assert_not_awaited()

    async def test_grant_is_fresh_and_restricted_to_audio_in_one_room(self):
        response = await self.post(headers=self.headers)
        self.assertEqual(response.status, 200)
        self.assertEqual(response.headers["Cache-Control"], "no-store")
        ticket = await response.json()
        self.assertEqual(set(ticket), {"url", "room", "token"})
        verifier = api.TokenVerifier(self.config.livekit_key, self.config.livekit_secret)
        claims = verifier.verify(ticket["token"])
        self.assertEqual(claims.identity, "wispr-client")
        self.assertEqual(claims.video.room, ticket["room"])
        self.assertTrue(claims.video.room_join and claims.video.can_subscribe)
        self.assertFalse(claims.video.can_publish_data or claims.video.room_admin)
        self.assertEqual(claims.video.can_publish_sources, ["microphone"])
        self.assertEqual((await self.post(headers=self.headers)).status, 409)
        self.call.join.assert_awaited_once()
        self.call.closed.set()
        async with asyncio.timeout(1):
            while not self.call.close.await_count:
                await asyncio.sleep(.01)
        self.assertEqual((await self.post(headers=self.headers)).status, 200)

    async def test_join_failure_closes_resources_without_leaking_keys(self):
        self.call.join.side_effect = RuntimeError(self.config.livekit_secret)
        with self.assertLogs("wispr.talk", level="WARNING") as logs:
            response = await self.post(headers=self.headers)
        self.assertEqual(response.status, 503)
        self.assertNotIn(self.config.livekit_secret, str(logs.output) + await response.text())
        self.call.close.assert_awaited_once()

    async def test_call_limit_is_a_normal_end(self):
        with patch("service.CALL_LIMIT_SECONDS", .05):
            self.assertEqual((await self.post(headers=self.headers)).status, 200)
            await asyncio.wait_for(self.call.closed.wait(), 1)
        self.call.notify.assert_awaited_once_with("call_ended")

    async def test_provider_timeout_is_an_error(self):
        self.call.run.side_effect = TimeoutError()
        with self.assertLogs("wispr.talk", level="WARNING"):
            self.assertEqual((await self.post(headers=self.headers)).status, 200)
            await asyncio.wait_for(self.call.closed.wait(), 1)
        self.call.notify.assert_awaited_once_with("voice_unavailable")

    async def test_invalid_urls(self):
        for url in ("ws://public.example.org", "https://livekit.example.org",
                    "wss://alice:pw@livekit.example.org", "wss://example.org?token=unsafe"):
            with self.assertRaises(ValueError):
                Config("secret", url, "dev", "secret", "phonic")


class PlaybackTests(unittest.IsolatedAsyncioTestCase):
    async def test_barge_in_discards_both_queued_and_late_audio(self):
        source, notify = Mock(), AsyncMock()
        output = Playback(source, notify)
        first = {"type": "audio_chunk", "audio": base64.b64encode(b"a" * FRAME_BYTES).decode()}
        second = {"type": "audio_chunk", "audio": base64.b64encode(b"b" * FRAME_BYTES).decode()}
        start = {"type": "assistant_started_speaking"}
        socket = Mock()
        socket.receive_json = AsyncMock(side_effect=[
            start, first, first, {"type": "user_started_speaking"}, first,
            {"type": "user_finished_speaking"}, start, second, {"type": "assistant_finished_speaking"},
        ])
        with self.assertRaises(StopAsyncIteration):
            await output.receive(socket)
        source.clear_queue.assert_called_once()
        self.assertEqual(output.frames.get_nowait()[1], b"b" * FRAME_BYTES)
        self.assertIsNone(output.frames.get_nowait()[1])
        self.assertTrue(output.frames.empty())
        self.assertEqual([call.args[0] for call in notify.await_args_list],
                         ["speaking", "listening", "thinking", "speaking"])

    async def test_final_transcript_without_end_event(self):
        source, notify = Mock(), AsyncMock()
        source.wait_for_playout = AsyncMock()
        output, socket = Playback(source, notify), Mock()
        socket.receive_json = AsyncMock(side_effect=[
            {"type": "user_started_speaking"}, {"type": "input_text", "text": "Hi"},
            {"type": "assistant_ended_conversation"},
        ])
        await output.receive(socket)
        self.assertEqual([call.args[0] for call in notify.await_args_list], ["listening", "thinking"])
        source.wait_for_playout.assert_awaited_once()

    async def test_bad_pcm_and_bounded_backlog(self):
        output = Playback(Mock(), AsyncMock())
        with self.assertRaises(ValueError):
            output.enqueue("YQ==")
        with self.assertRaises(asyncio.QueueFull):
            output.enqueue(base64.b64encode(bytes(FRAME_BYTES * 151)))

    async def test_model_and_timer(self):
        self.assertEqual(CONFIG["model"], "phonic-1.1")
        self.assertNotIn("phonic_model", CONFIG)
        self.assertEqual([t["tool_schema"]["function"]["name"] for t in CONFIG["tools"]], ["timer"])
