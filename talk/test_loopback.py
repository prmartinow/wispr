"""LIVEKIT_SERVER_BIN=/path/to/livekit-server python -m unittest test_loopback"""

import asyncio
import base64
import cmath
import json
import math
import os
import secrets
import socket
import struct
import unittest
from pathlib import Path

SERVER = os.environ.get("LIVEKIT_SERVER_BIN")
HOST = "127.0.0.1"
RATE = 24_000
SAMPLES = RATE // 50  # 20 ms

if SERVER:
    from aiohttp import web
    from aiohttp.test_utils import TestClient, TestServer, unused_port
    from livekit import rtc
    from service import Config, make_app


def tone(hz):
    samples = (int(9000 * math.sin(math.tau * hz * i / RATE)) for i in range(SAMPLES))
    return struct.pack(f"<{SAMPLES}h", *samples)


def audible(samples, hz):
    # Opus changes samples and phase. Check energy at the intended frequency.
    wave = -1j * math.tau * hz / RATE
    return abs(sum(x * cmath.exp(wave * i) for i, x in enumerate(samples))) > 500 * len(samples)


@unittest.skipUnless(SERVER, "set LIVEKIT_SERVER_BIN for the isolated WebRTC test")
class LiveKitLoopback(unittest.IsolatedAsyncioTestCase):
    async def start_livekit(self, key, secret):
        port = unused_port()
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.bind((HOST, 0))
            udp = sock.getsockname()[1]
        config = Path(__file__).with_name("loopback.yaml").read_text().replace("UDP_PORT", str(udp))
        proc = await asyncio.create_subprocess_exec(
            SERVER, "--config-body", config, "--port", str(port),
            env={"LIVEKIT_KEYS": f"{key}: {secret}"})

        async def stop():
            if proc.returncode is None:
                proc.terminate()
                try:
                    await asyncio.wait_for(proc.wait(), 2)
                except TimeoutError:
                    proc.kill()
                    await proc.wait()

        self.addAsyncCleanup(stop)
        while proc.returncode is None:
            try:
                _, writer = await asyncio.open_connection(HOST, port)
            except ConnectionRefusedError:
                await asyncio.sleep(.05)
                continue
            writer.close()
            await writer.wait_closed()
            return f"ws://{HOST}:{port}"
        self.fail(f"LiveKit exited with code {proc.returncode}")

    async def test_spoken_turn(self):
        async with asyncio.timeout(25):
            await self.exchange()

    async def exchange(self):
        key, secret = secrets.token_hex(8), secrets.token_hex(32)
        url = await self.start_livekit(key, secret)
        config = Config(secrets.token_hex(32), url, key, secret, secrets.token_hex(32))
        incoming = asyncio.Queue()
        closed = asyncio.Event()

        async def phonic(request):
            ws = web.WebSocketResponse()
            await ws.prepare(request)
            async for msg in ws:
                await incoming.put((ws, msg.json()))
            closed.set()
            return ws

        mock = web.Application()
        mock.router.add_get("/", phonic)
        server = await self.enterAsyncContext(TestServer(mock, host=HOST))
        app = make_app(config, phonic_url=str(server.make_url("/").with_scheme("ws")))
        http = await self.enterAsyncContext(TestClient(TestServer(app, host=HOST)))
        headers = {"Authorization": f"Bearer {config.token}"}
        async with http.post("/v1/talk/room", headers=headers) as response:
            self.assertEqual(response.status, 200)
            ticket = await response.json()
        self.assertEqual(ticket["url"], url)

        room = rtc.Room()
        audio = asyncio.Queue()
        notices = asyncio.Queue()

        @room.on("track_subscribed")
        def subscribed(track, publication, participant):
            if participant.identity == "wispr-agent" and track.kind == rtc.TrackKind.KIND_AUDIO:
                stream = rtc.AudioStream(track, sample_rate=RATE, num_channels=1)
                self.addAsyncCleanup(stream.aclose)
                audio.put_nowait(stream)

        @room.on("data_received")
        def received(packet):
            if (packet.topic == "wispr.talk" and packet.participant
                    and packet.participant.identity == "wispr-agent"):
                notices.put_nowait(json.loads(packet.data))

        mic = rtc.AudioSource(RATE, 1)
        self.addAsyncCleanup(mic.aclose)
        self.addAsyncCleanup(room.disconnect)
        await room.connect(url, ticket["token"])
        self.assertEqual(room.name, ticket["room"])
        self.assertTrue(incoming.empty(), "the model started before the microphone")
        track = rtc.LocalAudioTrack.create_audio_track("mic", mic)
        opts = rtc.TrackPublishOptions(source=rtc.TrackSource.SOURCE_MICROPHONE)
        await room.local_participant.publish_track(track, opts)
        ws, hello = await incoming.get()
        self.assertEqual((hello["type"], hello["model"]), ("config", "phonic-1.1"))
        for field in ("input_format", "output_format"):
            self.assertEqual(hello[field], "pcm_24000")
        await ws.send_json({"type": "ready_to_start_conversation"})
        self.assertEqual((await notices.get())["status"], "voice_ready")

        frame = rtc.AudioFrame(tone(500), RATE, 1, SAMPLES)
        for _ in range(25):
            await mic.capture_frame(frame)
        while True:
            _, msg = await incoming.get()
            self.assertEqual(msg["type"], "audio_chunk")
            if audible(memoryview(base64.b64decode(msg["audio"])).cast("h"), 500):
                break

        await ws.send_json({"type": "tool_call", "tool_name": "timer", "tool_call_id": "test",
                            "parameters": {"action": "start", "seconds": 30}})
        while True:
            _, result = await incoming.get()
            if result["type"] != "audio_chunk":
                break
        self.assertEqual(result, {"type": "tool_call_output", "tool_call_id": "test",
                                  "output": {"ok": True, "remaining_seconds": 30}})
        self.assertEqual(await notices.get(), {"status": "timer", "remaining_seconds": 30})

        await ws.send_json({"type": "assistant_started_speaking"})
        reply = {"type": "audio_chunk", "audio": base64.b64encode(tone(1000)).decode()}
        for _ in range(25):
            await ws.send_json(reply)
            await asyncio.sleep(.02)
        await ws.send_json({"type": "assistant_finished_speaking"})
        async for event in await audio.get():
            if audible(event.frame.data, 1000):
                break
        else:
            self.fail("Reply track ended without the assistant tone")
        await room.disconnect()
        await closed.wait()
