"""Offline dispatch checks. No issuer or signing credentials in the gateway."""
import asyncio
import json
import time
from contextlib import asynccontextmanager
from dataclasses import dataclass

from livekit import api


@dataclass(frozen=True)
class Binding:
    # All fields must come independently from the protected authority.
    room: str
    dispatch_id: str
    participant: str
    expires_at: int

    @asynccontextmanager
    async def confirmed(self, backend):
        if not self.room.startswith('wispr-voice-') or not self.room.removeprefix('wispr-voice-'):
            raise ValueError('Invalid room')
        try:
            async with asyncio.timeout(10):
                dispatch, = await backend.agent_dispatch.list_dispatch(self.room)
            now = time.time()
            expected = json.dumps(dict(participant=self.participant, expires_at=self.expires_at))
            if (not self.dispatch_id or not self.participant or type(self.expires_at) is not int
                    or not now < self.expires_at <= now + 600
                    or dispatch.agent_name != 'wispr-phonic' or dispatch.id != self.dispatch_id
                    or dispatch.room != self.room or dispatch.metadata != expected):
                raise ValueError('Unconfirmed dispatch')
            yield
        finally:
            # Never use a room name supplied by the lookup result for cleanup.
            async with asyncio.timeout(5):
                await backend.room.delete_room(api.DeleteRoomRequest(room=self.room))
