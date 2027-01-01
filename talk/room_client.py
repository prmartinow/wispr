"""Offline-only client for the protected room issuer. Never signs or stores grants."""

import asyncio
import hashlib
import http.client
import ipaddress
import json
import re
import sqlite3
import ssl
import uuid
from contextlib import closing
from pathlib import Path
from urllib.parse import urlsplit

from aiohttp import web


FAILURES = (sqlite3.Error, OSError, ValueError, http.client.HTTPException, RecursionError)


def valid_id(value):
    try:
        key = uuid.UUID(value)
        return key.version == 4 and str(key) == value
    except ValueError:
        return False


def unique_object(items):
    result = dict(items)
    if len(result) != len(items):
        raise ValueError("Duplicate field")
    return result


def grant(body, signal):
    data = json.loads(body.decode("utf-8"), object_pairs_hook=unique_object)
    if (not isinstance(data, dict) or set(data) != {"url", "room", "token"}
            or not all(isinstance(v, str) for v in data.values())
            or data["url"] != signal
            or not data["room"].startswith("wispr-voice-")
            or not valid_id(data["room"].removeprefix("wispr-voice-"))
            or len(data["token"]) > 8192
            or not re.fullmatch(r"[\w-]+\.[\w-]+\.[\w-]+", data["token"], re.ASCII)):
        raise ValueError("Invalid grant")
    return data


class Issuer:
    """Fixed private address and signaling origin. One TLS connection per operation."""

    def __init__(self, address, port, signal, issuer_cert, client_cert, client_key):
        ip = ipaddress.ip_address(address)
        origin = urlsplit(signal)
        if (not ip.is_private or ip.is_unspecified or ip.is_multicast or not 1 <= port <= 65535
                or origin.scheme != "wss" or not origin.hostname or origin.username is not None
                or signal != "wss://" + origin.netloc or origin.port == 0
                or not re.fullmatch(r"[a-zA-Z0-9.:-]+", origin.netloc)):
            raise ValueError("Invalid issuer or signaling endpoint")
        self.host, self.port, self.signal = str(ip), port, signal
        pem = Path(issuer_cert).read_text()
        self.pin = ssl.PEM_cert_to_DER_cert(pem)
        self.context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        self.context.minimum_version = ssl.TLSVersion.TLSv1_3
        self.context.load_verify_locations(cadata=pem)
        self.context.load_cert_chain(client_cert, client_key)

    def request(self, method, key):
        # No connection pooling, automatic retries, redirects or forwarded app headers.
        with closing(http.client.HTTPSConnection(self.host, self.port, timeout=5,
                                                 context=self.context)) as conn:
            conn.connect()
            if conn.sock.getpeercert(binary_form=True) != self.pin:
                raise ssl.SSLError("Unexpected issuer")
            conn.request(method, "/room", headers={"Idempotency-Key": key})
            with conn.getresponse() as response:
                if method == "POST" and response.status == 409:
                    return 409, None
                if response.getheader("Cache-Control") != "no-store":
                    raise ValueError("Unprotected response")
                if method == "DELETE" and response.status == 204:
                    return 204, None
                if (method != "POST" or response.status != 200
                        or response.headers.get_content_type() != "application/json"
                        or response.getheader("Content-Encoding") is not None
                        or response.getheader("Transfer-Encoding") is not None
                        or response.length is None or not 0 < response.length <= 16384):
                    raise ValueError("Unexpected issuer response")
                return 200, grant(response.read(), self.signal)


def initialize(path):
    """One-time creation in a private directory. Never replace a lost ledger on startup."""
    path.touch(mode=0o600, exist_ok=False)
    with closing(sqlite3.connect(path)) as db:
        db.execute("""CREATE TABLE requests (
            id TEXT PRIMARY KEY, owner BLOB NOT NULL,
            state TEXT NOT NULL CHECK(state IN ('opening','active','closing','closed','busy'))
        )""")


class Rooms:
    def __init__(self, path, issuer):
        self.path, self.issuer = path, issuer
        self.lock = asyncio.Lock()
        self.db = None

    def state(self, key, state):
        with self.db:
            self.db.execute("UPDATE requests SET state=? WHERE id=?", (state, key))

    async def withdraw(self, key):
        # A lost DELETE acknowledgement requires reconciliation. Never replay it.
        self.state(key, "closing")
        await asyncio.to_thread(self.issuer.request, "DELETE", key)
        self.state(key, "closed")

    async def recover(self):
        for key, in self.db.execute("SELECT id FROM requests WHERE state IN ('opening','active')").fetchall():
            await self.withdraw(key)

    async def lifecycle(self, app):
        # Hold SQLite's exclusive writer lock across commits and recovery.
        try:
            self.db = sqlite3.connect(self.path.resolve().as_uri() + "?mode=rw", uri=True, timeout=0)
            self.db.execute("PRAGMA locking_mode=EXCLUSIVE")
            self.db.execute("PRAGMA synchronous=FULL")
            with self.db:
                self.db.execute("BEGIN EXCLUSIVE")
                self.db.execute("SELECT id,owner,state FROM requests LIMIT 0")
            await self.recover()
        except FAILURES:
            if self.db:
                self.db.close()
            self.db = None
        try:
            yield
        finally:
            async with self.lock:
                if self.db:
                    try:
                        await self.recover()
                    finally:
                        self.db.close()
                        self.db = None

    async def handle(self, request, app_token):
        headers = {"Cache-Control": "no-store"}
        ids = request.headers.getall("X-Request-ID", [])
        if (len(ids) != 1 or not valid_id(ids[0]) or request.can_read_body
                or "Idempotency-Key" in request.headers):
            return web.Response(status=400, headers=headers)
        key = ids[0]
        # The edge pins one device per dedicated app credential. Ignore caller identity headers.
        owner = hashlib.sha256((key + ":" + app_token).encode()).digest()
        async with self.lock:
            if self.db is None:
                return web.Response(status=503, headers=headers)
            try:
                # A disconnected app cannot cancel a thread in the middle of HTTPS.
                # Settle the original operation before allowing a competing DELETE.
                task = asyncio.create_task(self.process(request.method, key, owner))
                try:
                    status, data = await asyncio.shield(task)
                except asyncio.CancelledError:
                    status, _ = await task
                    if status == 200:
                        await self.withdraw(key)
                    raise
            except FAILURES:
                return web.Response(status=503, headers=headers)
        if data is None:
            return web.Response(status=status, headers=headers)
        return web.json_response(data, headers=headers)

    async def process(self, method, key, owner):
        row = self.db.execute("SELECT owner,state FROM requests WHERE id=?", (key,)).fetchone()
        if row and row[0] != owner:
            return 403, None
        if method == "DELETE":
            if not row or row[1] == "busy":
                return 403, None
            if row[1] == "closing":
                return 503, None
            if row[1] != "closed":
                await self.withdraw(key)
            return 204, None
        if row:
            return 409, None
        if self.db.execute("SELECT 1 FROM requests WHERE state IN ('opening','active','closing')").fetchone():
            return 409, None
        with self.db:
            self.db.execute("INSERT INTO requests VALUES (?,?,'opening')", (key, owner))
        try:
            status, data = await asyncio.to_thread(self.issuer.request, "POST", key)
        except FAILURES:
            await self.withdraw(key)
            raise
        self.state(key, "busy" if status == 409 else "active")
        return status, data
