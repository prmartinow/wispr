"""One private wispr Talk session at a time, independent of the dictation queue."""

import asyncio
import hmac
import json
import logging
import os
from dataclasses import dataclass, field
from datetime import timedelta
from urllib.parse import urlsplit
from uuid import uuid4

from aiohttp import web
from livekit import api, rtc
from livekit.rtc.participant import PublishDataError

from conversation import PHONIC_URL, RATE, converse, until_first

CALL_LIMIT_SECONDS = 600
MIC = rtc.TrackSource.SOURCE_MICROPHONE
AGENT = "wispr-agent"
CLIENT = "wispr-client"
LOG = logging.getLogger("wispr.talk")


@dataclass(frozen=True)
class Config:
    token: str = field(repr=False)
    livekit_url: str
    livekit_key: str = field(repr=False)
    livekit_secret: str = field(repr=False)
    phonic_key: str = field(repr=False)

    def __post_init__(self):
        if not all(value.strip() for value in vars(self).values()):
            raise ValueError("Missing Talk configuration")
        parsed = urlsplit(self.livekit_url)
        if not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment:
            raise ValueError("Expected a LiveKit URL without credentials or query parameters")
        if parsed.scheme != "wss" and not (parsed.scheme == "ws" and parsed.hostname == "127.0.0.1"):
            raise ValueError("Use wss for LiveKit outside local tests")

    @classmethod
    def from_env(cls):
        return cls(*(os.environ[k] for k in (
            "WISPR_TALK_TOKEN", "LIVEKIT_URL", "LIVEKIT_API_KEY", "LIVEKIT_API_SECRET", "PHONIC_API_KEY"
        )))

    def grant(self, room, *, agent=False):
        permissions = api.VideoGrants(
            room_join=True, room=room, can_subscribe=True, can_publish=True,
            can_publish_sources=["microphone"], can_publish_data=agent, can_update_own_metadata=False,
        )
        return (api.AccessToken(self.livekit_key, self.livekit_secret)
                .with_identity(AGENT if agent else CLIENT)
                .with_kind("agent" if agent else "standard")
                .with_grants(permissions).with_ttl(timedelta(seconds=60)).to_jwt())


class Call:
    def __init__(self):
        self.name = f"wispr-talk-{uuid4()}"
        self.room = rtc.Room()
        self.closed = asyncio.Event()
        self.mic = asyncio.get_running_loop().create_future()
        self.source = rtc.AudioSource(RATE, 1, queue_size_ms=100)
        self.room.on("disconnected", lambda reason: self.closed.set())
        self.room.on("participant_disconnected", lambda participant: self.closed.set())
        self.room.on("track_subscribed", self.subscribed)

    def subscribed(self, track, publication, participant):
        if participant.identity == CLIENT and publication.source == MIC and not self.mic.done():
            self.mic.set_result(track)

    async def join(self, config):
        await self.room.connect(config.livekit_url, config.grant(self.name, agent=True))
        self.output = rtc.LocalAudioTrack.create_audio_track("reply", self.source)
        await self.room.local_participant.publish_track(self.output, rtc.TrackPublishOptions(source=MIC))

    async def notify(self, status, **fields):
        data = json.dumps({"status": status, **fields})
        await asyncio.wait_for(self.room.local_participant.publish_data(
            data, topic="wispr.talk", reliable=True, destination_identities=[CLIENT]), 2)

    async def run(self, config, url):
        # A grant alone must never start a paid conversation.
        mic = await asyncio.wait_for(self.mic, 25)
        stream = rtc.AudioStream.from_track(track=mic, capacity=20, sample_rate=RATE,
                                            num_channels=1, frame_size_ms=20)
        try:
            await converse(stream, self.source, self.notify, config.phonic_key, url)
        finally:
            await stream.aclose()

    async def close(self):
        try:
            await self.room.disconnect()
        finally:
            await self.source.aclose()


def make_app(config: Config, *, phonic_url: str = PHONIC_URL) -> web.Application:
    app = web.Application(client_max_size=1024)
    slot = asyncio.Lock()
    session = None

    async def supervise(call):
        # Join-token expiry does not end an established LiveKit session.
        deadline = asyncio.timeout(CALL_LIMIT_SECONDS)
        status = "call_ended"
        try:
            try:
                async with deadline:
                    await until_first(call.closed.wait(), call.run(config, phonic_url))
            except Exception as exc:
                if not deadline.expired():
                    LOG.warning("Talk session failed (%s)", type(exc).__name__)
                    status = "voice_unavailable"
            if not call.closed.is_set() and call.room.isconnected():
                # Let the client handle the final status before tearing down the data channel.
                try:
                    await call.notify(status)
                    await asyncio.wait_for(call.closed.wait(), 1)
                except (TimeoutError, RuntimeError, PublishDataError):
                    pass
        finally:
            await call.close()

    async def create(request):
        nonlocal session
        auth = request.headers.get("Authorization", "")
        if not hmac.compare_digest(auth.encode(), ("Bearer " + config.token).encode()):
            raise web.HTTPUnauthorized()
        if request.can_read_body:
            raise web.HTTPBadRequest(text="Send an empty request")
        if slot.locked() or (session and not session.done()):
            raise web.HTTPConflict(text="Talk is busy")
        async with slot:
            call = Call()
            try:
                async with asyncio.timeout(8):
                    await call.join(config)
                ticket = {"url": config.livekit_url, "room": call.name, "token": config.grant(call.name)}
            except asyncio.CancelledError:
                await call.close()
                raise
            except Exception as exc:
                LOG.warning("Room unavailable (%s)", type(exc).__name__)
                await call.close()
                raise web.HTTPServiceUnavailable(text="Room unavailable") from None
            session = asyncio.create_task(supervise(call))
            return web.json_response(ticket, headers={"Cache-Control": "no-store"})

    async def stop(_):
        if session:
            session.cancel()
            await asyncio.gather(session, return_exceptions=True)

    app.router.add_post("/v1/talk/room", create)
    app.on_shutdown.append(stop)
    return app


if __name__ == "__main__":
    web.run_app(make_app(Config.from_env()), host="127.0.0.1",
                port=int(os.environ.get("WISPR_TALK_PORT", "8091")), access_log=None)
