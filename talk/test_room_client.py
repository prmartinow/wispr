"""Offline app contract and crash recovery. No provider, device or issuer credentials."""

import asyncio
import json
import secrets
import ssl
import subprocess
import tempfile
import threading
import unittest
import uuid
from pathlib import Path
from unittest.mock import Mock, patch

from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer
from multidict import CIMultiDict

import owner
from room_client import Issuer, Rooms, grant, initialize
from test_owner import DICTATE, upload

ROOM = "/v1/app/room"
SIGNAL = "wss://rtc.example.org"


def new_id():
    return str(uuid.uuid4())


def synthetic_ticket():
    token = ".".join(secrets.token_urlsafe(16) for _ in range(3))
    return dict(url=SIGNAL, room="wispr-voice-" + new_id(), token=token)


class ClientTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.path = Path(self.enterContext(tempfile.TemporaryDirectory())) / "ledger"
        initialize(self.path)
        self.config = owner.Config(secrets.token_hex(32), secrets.token_hex(32))
        self.key = new_id()
        self.ticket = synthetic_ticket()
        self.issuer = Mock()
        self.calls = []

        def exchange(method, key):
            self.calls.append((method, key))
            return (200, self.ticket) if method == "POST" else (204, None)

        self.issuer.request.side_effect = exchange
        await self.start()

    async def start(self):
        self.rooms = Rooms(self.path, self.issuer)
        app = owner.make_app(self.config, offline_rooms=self.rooms)
        self.client = await self.enterAsyncContext(TestClient(TestServer(app)))

    def headers(self, key=None):
        return {"Authorization": f"Bearer {self.config.app_token}", "X-Request-ID": key or self.key}

    async def send(self, method="POST", key=None):
        result = await self.client.request(method, ROOM, headers=self.headers(key))
        self.assertEqual(result.headers["Cache-Control"], "no-store")
        return result.status

    async def test_one_owner_one_grant(self):
        statuses = await asyncio.gather(self.send(), self.send())
        self.assertEqual(sorted(statuses), [200, 409])
        self.assertEqual(await self.send("DELETE", new_id()), 403)
        self.assertEqual(await self.send("DELETE"), 204)
        self.assertEqual(await self.send("DELETE"), 204)
        self.assertEqual(await self.send(), 409)
        self.assertEqual(self.calls, [("POST", self.key), ("DELETE", self.key)])
        for value in (self.config.app_token, self.config.dictation_token, *self.ticket.values()):
            self.assertNotIn(value.encode(), self.path.read_bytes())

    async def test_deny_before_reservation(self):
        for method in ("POST", "DELETE"):
            for headers, status in [
                ({}, 401),
                ({"Authorization": "Bearer " + self.config.dictation_token}, 401),
                ({**self.headers(), "Origin": "null"}, 403),
                ({**self.headers(), "Idempotency-Key": new_id()}, 400),
                ({"Authorization": self.headers()["Authorization"]}, 400),
                ([*self.headers().items(), ("X-Request-ID", new_id())], 400),
                ([*self.headers().items(), ("Authorization", "Bearer other")], 401),
                (self.headers(self.key.replace("-", "")), 400),
                (self.headers("00000000-0000-1000-8000-000000000000"), 400),
            ]:
                response = await self.client.request(method, ROOM, headers=headers)
                self.assertEqual(response.status, status)
            response = await self.client.request(method, ROOM, headers=self.headers(), data=b"extra")
            self.assertEqual(response.status, 400)
        self.assertFalse(self.calls)

    async def test_restart_recovery_and_other_owner(self):
        self.assertEqual(await self.send(), 200)
        # Simulate loss of the process before graceful shutdown.
        self.rooms.db.close()
        self.rooms.db = None
        await self.client.close()
        self.config = owner.Config(secrets.token_hex(32), self.config.dictation_token)
        await self.start()
        self.assertEqual(self.calls, [("POST", self.key), ("DELETE", self.key)])
        self.assertEqual(await self.send(), 403)
        self.assertEqual(await self.send("DELETE"), 403)
        self.assertEqual(len(self.calls), 2)

    async def test_exclusive_writer_and_missing_ledger(self):
        first = self.client
        await self.start()
        self.assertEqual(await self.send(), 503)
        self.assertEqual((await first.post(ROOM, headers=self.headers())).status, 200)
        await first.close()
        self.assertEqual(self.calls[-1], ("DELETE", self.key))
        with self.assertRaises(FileExistsError):
            initialize(self.path)
        self.path = self.path.with_name("lost")
        await self.start()
        self.assertEqual(await self.send(), 503)
        self.assertFalse(self.path.exists())

    async def test_lost_create_withdraws_without_reissue(self):
        self.issuer.request.side_effect = [TimeoutError, (204, None)]
        self.assertEqual(await self.send(), 503)
        self.assertEqual(await self.send(), 409)
        self.assertEqual(await self.send("DELETE"), 204)
        self.assertEqual([c.args for c in self.issuer.request.call_args_list],
                         [("POST", self.key), ("DELETE", self.key)])

    async def test_lost_withdrawal_blocks_across_restart_but_dictation_continues(self):
        self.assertEqual(await self.send(), 200)
        self.issuer.request.side_effect = TimeoutError
        self.assertEqual(await self.send("DELETE"), 503)
        await self.client.close()
        await self.start()
        self.assertEqual(await self.send("DELETE"), 503)
        self.assertEqual(await self.send(key=new_id()), 409)
        with patch("owner.transcribe", return_value=web.json_response({"text": "ok"})) as speech:
            result = await self.client.post(DICTATE, headers=self.headers(), data=upload("audio"))
            self.assertEqual(await result.json(), {"text": "ok"})
            self.assertEqual(speech.await_args.args[1], self.config.dictation_token)
        self.assertEqual(self.issuer.request.call_count, 2)

    async def test_conflict_never_withdraws_someone_elses_room(self):
        self.issuer.request.side_effect = [(409, None)]
        self.assertEqual(await self.send(), 409)
        self.assertEqual(await self.send("DELETE"), 403)
        self.assertEqual(self.issuer.request.call_count, 1)

    async def test_crash_after_reservation_never_resubmits(self):
        with self.rooms.db:
            self.rooms.db.execute("INSERT INTO requests VALUES (?, ?, 'opening')", (self.key, b"owner"))
        self.rooms.db.close()
        self.rooms.db = None
        await self.client.close()
        await self.start()
        self.assertEqual(self.calls, [("DELETE", self.key)])
        self.assertEqual(await self.send(), 403)

    async def test_graceful_shutdown_and_rollback(self):
        self.assertEqual(await self.send(), 200)
        await self.client.close()
        self.assertEqual(self.calls, [("POST", self.key), ("DELETE", self.key)])
        baseline = owner.make_app(self.config)
        async with TestClient(TestServer(baseline)) as client:
            for method in ("POST", "DELETE"):
                result = await client.request(method, ROOM, headers=self.headers())
                self.assertEqual(result.status, 503)
        self.assertEqual(len(self.calls), 2)

    async def test_cancelled_open_settles_before_cleanup(self):
        started = asyncio.Event()
        release = threading.Event()
        loop = asyncio.get_running_loop()
        exchange = self.issuer.request.side_effect

        def pending(method, key):
            if method == "POST":
                loop.call_soon_threadsafe(started.set)
                self.assertTrue(release.wait(5))
            return exchange(method, key)

        self.issuer.request.side_effect = pending
        request = Mock(method="POST", can_read_body=False)
        request.headers = CIMultiDict(self.headers())
        task = asyncio.create_task(self.rooms.handle(request, self.config.app_token))
        await asyncio.wait_for(started.wait(), 2)
        task.cancel()
        release.set()
        with self.assertRaises(asyncio.CancelledError):
            await task
        self.assertEqual(self.calls, [("POST", self.key), ("DELETE", self.key)])
        self.assertEqual(await self.send(), 409)

    def test_strict_grant(self):
        body = json.dumps(self.ticket).encode()
        self.assertEqual(grant(body, SIGNAL), self.ticket)
        for change in (dict(extra=True), dict(token=None), dict(token="bad"), dict(room=new_id()),
                       dict(url=SIGNAL + "/"), dict(token="a.b." + "a" * 8192)):
            with self.assertRaises(ValueError):
                grant(json.dumps({**self.ticket, **change}).encode(), SIGNAL)
        for invalid in [b"{}", b"[]", b'{"url":"other",' + body[1:]]:
            with self.assertRaises(ValueError):
                grant(invalid, SIGNAL)

    def test_reject_public_issuer_and_invalid_signal(self):
        for host, url in [("8.8.8.8", SIGNAL), ("127.0.0.1", "ws://rtc.example.org"),
                          ("127.0.0.1", SIGNAL + "?a=1"), ("127.0.0.1", SIGNAL + "/room")]:
            with self.assertRaises(ValueError):
                Issuer(host, 443, url, None, None, None)


class TransportTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        for role in ("gateway", "issuer", "worker"):
            subprocess.run([
                "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                "-nodes", "-days", "1", "-subj", "/CN=" + role, "-addext", "subjectAltName=IP:127.0.0.1",
                "-keyout", role + ".key", "-out", role + ".crt",
            ], cwd=directory, check=True, stderr=subprocess.DEVNULL)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_3
        context.load_cert_chain(directory / "issuer.crt", directory / "issuer.key")
        context.verify_mode = ssl.CERT_REQUIRED
        context.load_verify_locations(directory / "gateway.crt")
        self.ticket = synthetic_ticket()
        self.seen = []
        self.reply = None

        async def receive(request):
            self.seen.append((request.method, request.path, request.headers, await request.read()))
            if self.reply is not None:
                return self.reply
            if request.method == "DELETE":
                return web.Response(status=204, headers={"Cache-Control": "no-store"})
            return web.json_response(self.ticket, headers={"Cache-Control": "no-store"})

        app = web.Application()
        app.router.add_route("*", "/{tail:.*}", receive)
        server = TestServer(app)
        await server.start_server(ssl=context)
        self.addAsyncCleanup(server.close)

        def client(pin="issuer", role="gateway"):
            return Issuer("127.0.0.1", server.port, SIGNAL, directory / (pin + ".crt"),
                          directory / (role + ".crt"), directory / (role + ".key"))

        self.client = client

    async def test_pinned_mtls_and_same_key(self):
        key = new_id()
        issuer = self.client()
        for method, expected in [("POST", (200, self.ticket)), ("DELETE", (204, None))]:
            self.assertEqual(await asyncio.to_thread(issuer.request, method, key), expected)
        self.assertEqual(len(self.seen), 2)
        for method, path, headers, body in self.seen:
            self.assertEqual((path, body), ("/room", b""))
            self.assertEqual(headers.getall("Idempotency-Key"), [key])
            self.assertNotIn("Authorization", headers)
            self.assertNotIn("Cookie", headers)

    async def test_wrong_issuer_pin(self):
        # The test server expects the client to abort this TLS handshake.
        asyncio.get_running_loop().set_debug(False)
        with self.assertRaises(ssl.SSLCertVerificationError):
            await asyncio.to_thread(self.client(pin="worker").request, "POST", new_id())
        self.assertFalse(self.seen)

    async def test_reject_redirect_cacheable_and_oversized_replies(self):
        issuer = self.client()
        for reply in [web.Response(status=307, headers={"Location": "/other"}),
                      web.json_response(self.ticket),
                      web.Response(body=b"x" * 16385, content_type="application/json",
                                   headers={"Cache-Control": "no-store"})]:
            self.reply = reply
            with self.assertRaises(ValueError):
                await asyncio.to_thread(issuer.request, "POST", new_id())
        self.assertEqual(len(self.seen), 3)
