"""Single-owner private audio rooms. Only the server chooses the dispatch."""
import asyncio
import json
import time
import uuid
from datetime import timedelta
from urllib.parse import urlsplit

from aiohttp import web
from livekit import api


class Rooms:
    def __init__(self, url, key, secret, backend):
        endpoint = urlsplit(url)
        if (endpoint.scheme != 'wss' or not endpoint.hostname or endpoint.username is not None
                or endpoint.query or endpoint.fragment or not key or not secret):
            raise ValueError('Invalid private room configuration')
        self.url, self.key, self.secret = url, key, secret
        self.backend = backend
        self.lock = asyncio.Lock()
        self.active = None
        self.used = set()
        self.timer = None

    async def close(self):
        if self.active:
            _, room = self.active
            async with asyncio.timeout(5):
                await self.backend.room.delete_room(api.DeleteRoomRequest(room=room))
            self.active = None
            if self.timer:
                self.timer.cancel()
                self.timer = None

    async def expire(self, request_id):
        async with self.lock:
            if self.active and self.active[0] == request_id:
                await self.close()

    async def handle(self, request):
        request_id = request.headers.get('X-Request-ID', '')
        try:
            if str(uuid.UUID(request_id, version=4)) != request_id or request.can_read_body:
                raise ValueError
        except ValueError:
            raise web.HTTPBadRequest()
        async with self.lock:
            if request.method == 'DELETE':
                if not self.active or self.active[0] != request_id:
                    raise web.HTTPNotFound()
                await self.close()
                return web.Response(status=204)
            if self.active or request_id in self.used:
                raise web.HTTPConflict()
            self.used.add(request_id)
            room = 'wispr-voice-' + str(uuid.uuid4())
            identity = 'device-' + str(uuid.uuid4())
            expires_at = int(time.time()) + 600
            metadata = json.dumps(dict(participant=identity, expires_at=expires_at))
            self.active = request_id, room
            loop = asyncio.get_running_loop()
            self.timer = loop.call_later(600, lambda: loop.create_task(self.expire(request_id)))
            try:
                async with asyncio.timeout(10):
                    await self.backend.room.create_room(api.CreateRoomRequest(
                        name=room, max_participants=2, empty_timeout=30, departure_timeout=5,
                        agents=[api.RoomAgentDispatch(agent_name='wispr-phonic', metadata=metadata)]))
                    result = await self.backend.agent_dispatch.list_dispatch(room)
                    if (len(result) != 1 or result[0].agent_name != 'wispr-phonic'
                            or not result[0].id or result[0].room != room
                            or result[0].metadata != metadata or expires_at <= time.time()):
                        raise RuntimeError('Unconfirmed dispatch')
                grants = api.VideoGrants(room_join=True, room=room, can_publish_data=False,
                                         can_publish_sources=['microphone'], can_subscribe=True)
                token = (api.AccessToken(self.key, self.secret).with_identity(identity)
                         .with_grants(grants).with_ttl(timedelta(seconds=30)).to_jwt())
                return web.json_response(dict(url=self.url, room=room, token=token),
                                         headers={'Cache-Control': 'no-store'})
            except BaseException:
                await self.close()
                raise
