"""One bidirectional Phonic connection. No dictation, paste, or recording."""

import asyncio
import base64

import aiohttp
from livekit import rtc

from timer import TOOL, Timer

RATE = 24_000
FRAME_BYTES = RATE * 2 // 50  # mono PCM16, 20 ms
PHONIC_URL = "wss://api.phonic.ai/v1/sts/ws"
CONFIG = {
    "type": "config",
    "model": "phonic-1.1",
    "system_prompt": (
        "You are wispr, a helpful voice assistant. Answer naturally and briefly in the user's "
        "language. Your only action is the timer tool. It is a visual countdown for this call "
        "only, with no background alarm. Only claim success after a successful tool result."
    ),
    "generate_welcome_message": False,
    "welcome_message": "",
    "generate_no_input_poke_text": False,
    "enable_assistant_backchannel": False,
    "input_format": "pcm_24000",
    "output_format": "pcm_24000",
    "stream_ahead_of_real_time": False,
    "default_language": "en",
    "additional_languages": ["de"],
    "multilingual_mode": "auto",
    "tools": [TOOL],
}


async def until_first(*jobs):
    """The call ends if either stream closes, a peer leaves, or a task fails."""
    tasks = [asyncio.create_task(job) for job in jobs]
    try:
        done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        for task in done:
            task.result()
    finally:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)


async def microphone(stream, ws):
    async for event in stream:
        audio = base64.b64encode(event.frame.data).decode("ascii")
        await ws.send_json({"type": "audio_chunk", "audio": audio})


class Playback:
    """Keep reading interruption events even when the audio device is busy."""

    def __init__(self, source, notify):
        self.source = source
        self.notify = notify
        self.frames = asyncio.Queue(maxsize=150)
        self.turn = 0
        self.interrupted = False
        self.speaking = False

    def interrupt(self):
        self.turn += 1
        self.interrupted = True
        self.speaking = False
        while not self.frames.empty():
            self.frames.get_nowait()
            self.frames.task_done()
        self.source.clear_queue()

    def enqueue(self, audio):
        pcm = base64.b64decode(audio, validate=True)
        if not pcm or len(pcm) % 2:
            raise ValueError("Invalid PCM frame")
        for i in range(0, len(pcm), FRAME_BYTES):
            self.frames.put_nowait((self.turn, pcm[i:i + FRAME_BYTES]))

    async def play(self):
        while True:
            turn, block = await self.frames.get()
            try:
                if block is None:
                    await self.source.wait_for_playout()
                    if turn == self.turn:
                        await self.notify("listening")
                else:
                    await self.source.capture_frame(rtc.AudioFrame(block, RATE, 1, len(block) // 2))
            finally:
                self.frames.task_done()

    async def receive(self, ws):
        timer = Timer()
        thinking = False
        while True:
            event = await ws.receive_json()
            kind = event.get("type")
            if kind in {"user_started_speaking", "interrupted_response"}:
                self.interrupt()
                thinking = False
                await self.notify("listening")
            elif kind in {"user_finished_speaking", "input_text"}:
                # Phonic can send the final transcript without user_finished_speaking.
                if not thinking and not self.speaking:
                    thinking = True
                    await self.notify("thinking")
            elif kind in {"input_cancelled", "assistant_chose_not_to_respond"}:
                thinking = False
                await self.notify("listening")
            elif kind == "assistant_started_speaking":
                thinking = False
                self.interrupted = False
            elif kind in {"audio_chunk", "audio_chunk_response"} and not self.interrupted:
                if not self.speaking:
                    self.speaking = True
                    await self.notify("speaking")
                self.enqueue(event["audio"])
            elif kind == "assistant_finished_speaking" and self.speaking:
                self.speaking = False
                self.frames.put_nowait((self.turn, None))
            elif kind == "tool_call":
                result = timer.handle(event)
                await ws.send_json(result)
                if result["output"]["ok"]:
                    await self.notify("timer", remaining_seconds=timer.remaining())
            elif kind == "assistant_ended_conversation":
                await self.frames.join()
                await self.source.wait_for_playout()
                return
            elif kind == "error":
                raise RuntimeError("Phonic session failed")


async def converse(stream, source, notify, auth, url):
    async def reject_redirect(*args):
        raise ValueError("Voice redirects are disabled")

    trace = aiohttp.TraceConfig()
    trace.on_request_redirect.append(reject_redirect)
    connect_args = {"ssl": auth} if hasattr(auth, "wrap_socket") else {"headers": {"Authorization": f"Bearer {auth}"}}
    async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=8), trace_configs=[trace]) as http:
        async with http.ws_connect(url, heartbeat=20, max_msg_size=512_000, **connect_args) as ws:
            await ws.send_json(CONFIG)
            async with asyncio.timeout(8):
                while True:
                    message = await ws.receive_json()
                    if message["type"] == "ready_to_start_conversation":
                        break
                    if message["type"] in {"error", "assistant_ended_conversation"}:
                        raise RuntimeError("Phonic initialization failed")
            playback = Playback(source, notify)
            await notify("voice_ready")
            try:
                await until_first(microphone(stream, ws), playback.receive(ws), playback.play())
            finally:
                playback.interrupt()
