#!/usr/bin/python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Drive a real TLS endpoint and broker with a controlled offline WM endpoint."""
import asyncio
import base64
import ipaddress
import json
import os
from pathlib import Path
import secrets
import socket
import ssl
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "phone"))
from link import Phone, identity, receive, send, sha, describe, publish_catalog

BROKER = Path(sys.argv.pop(1)).resolve() if len(sys.argv) > 1 else Path("xr-synapse")


class Endpoint(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.storage = tempfile.TemporaryDirectory(prefix="link-")
        self.base = Path(self.storage.name)
        self.root = self.base / "xr-synapse"
        self.root.mkdir(mode=0o700)
        a, b = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        gate, self.gate = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        self.gate.setblocking(False)
        self.proc = subprocess.Popen(
            [
                BROKER,
                "serve",
                self.root / "control.sock",
                "--gate-fd",
                str(gate.fileno()),
                "--adapter",
                f"phone={a.fileno()}",
            ],
            pass_fds=[gate.fileno(), a.fileno()],
        )
        a.close()
        gate.close()
        b.setblocking(False)
        self.bus = b
        self.phone = Phone(self.root, self.base / "settings", b)
        self.phone.addr = "127.0.0.1"
        self.phone.subnet = ipaddress.ip_network("127.0.0.0/8")
        self.phone.downloads = self.base / "downloads"
        self.phone.enabled = True
        self.task = asyncio.create_task(self.phone.bus())
        self.mobile = identity(self.base / "mobile")
        self.server = await asyncio.start_server(
            self.phone.pairing, self.phone.addr, 0, ssl=self.server_context()
        )
        for _ in range(60):
            if (self.root / "control.sock").exists():
                break
            await asyncio.sleep(0.025)

    def server_context(self):
        from link import context

        return context(self.phone.identity)

    async def connect(self, server, client=None, trust=None):
        c = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        c.minimum_version = ssl.TLSVersion.TLSv1_3
        c.check_hostname = False
        c.load_verify_locations(cafile=(trust or self.phone.identity) / "cert.pem")
        if client:
            c.load_cert_chain(client / "cert.pem", client / "key.pem")
        return await asyncio.open_connection(
            "127.0.0.1", self.phone.port(server), ssl=c
        )

    async def decision(self, approved):
        p = json.loads(
            await asyncio.wait_for(
                asyncio.get_running_loop().sock_recv(self.gate, 16384), 3
            )
        )
        self.assertEqual(p["type"] if "type" in p else p["op"], "prompt")
        reply = dict(op="decision", digest=p["digest"], approved=approved)
        self.gate.send(json.dumps(reply).encode())
        return reply

    async def enroll(self):
        self.phone.until = asyncio.get_running_loop().time() + 90
        r, w = await self.connect(self.server)
        der = ssl.PEM_cert_to_DER_cert((self.mobile / "cert.pem").read_text())
        peer = sha(der)
        bind = f"Lumen Pair v1 {peer} {self.phone.digest} ".encode()
        nonce = secrets.token_bytes(32)
        await send(
            w,
            op="commit",
            cert=base64.b64encode(der).decode(),
            commit=sha(bind + nonce),
        )
        challenge = base64.b64decode((await receive(r))["challenge"])
        await send(w, nonce=base64.b64encode(nonce).decode())
        await asyncio.sleep(0.05)
        self.assertEqual(
            self.phone.code, f"{int(sha(bind+challenge+nonce)[:8],16)%1000000:06d}"
        )
        self.assertIsNone(self.phone.peer)
        await send(w, op="confirm")
        decision = await self.decision(True)
        self.assertEqual(await receive(r), {"op": "paired"})
        self.assertEqual(peer, self.phone.peer)
        self.gate.send(json.dumps(decision).encode())
        w.close()
        await w.wait_closed()

    async def test_pair_and_transfer(self):
        await self.enroll()
        # A different server identity is rejected by the client during the handshake.
        wrong = identity(self.base / "wrong")
        with self.assertRaises(ssl.SSLError):
            await self.connect(self.phone.listener, self.mobile, wrong)
        # TLS 1.3 can report the server's client-certificate alert on the first read.
        with self.assertRaises((OSError, asyncio.IncompleteReadError)):
            r, w = await self.connect(self.phone.listener, wrong)
            try:
                await send(w, op="hello", battery=30)
                await receive(r, 2)
            finally:
                w.close()
        r, w = await self.connect(self.phone.listener, self.mobile)
        await send(w, op="hello", battery=88)
        self.assertEqual(await receive(r), {"op": "linked", "notices": True})
        await send(w, op="notice", package="org.example.notifications", summary="Test")
        data = "Lumen 文件".encode()
        item = describe(
            dict(
                kind="file",
                name="sample.txt",
                size=len(data),
                id="test",
                sha256=sha(data),
            )
        )
        await send(w, op="offer", **item)
        self.assertFalse(self.phone.downloads.exists())
        decision = await self.decision(True)
        self.assertEqual((await receive(r))["op"], "approved")
        await send(w, op="begin", **item)
        await send(w, op="chunk", id="test", data=base64.b64encode(data).decode())
        await send(w, op="finish", id="test")
        self.assertEqual((await receive(r))["sha256"], sha(data))
        self.assertEqual((self.phone.downloads / "sample.txt").read_bytes(), data)
        self.assertEqual(self.phone.notices, 1)
        self.gate.send(json.dumps(decision).encode())
        with self.assertRaises(TimeoutError):
            await receive(r, 0.15)
        await send(w, op="begin", **item)
        self.assertEqual(await asyncio.wait_for(r.read(1), 3), b"")
        self.assertIsNone(self.phone.session)
        self.assertFalse(self.phone.directory.exists())
        w.close()

    async def test_unapproved_and_modified_content(self):
        await self.enroll()
        r, w = await self.connect(self.phone.listener, self.mobile)
        await send(w, op="hello", battery=50)
        await receive(r)
        item = dict(kind="clipboard", name="text", size=3, id="c", sha256=sha(b"abc"))
        await send(w, op="offer", **item)
        await self.decision(False)
        with self.assertRaises(TimeoutError):
            await receive(r, 0.2)
        self.assertIsNone(self.phone.incoming)
        w.close()
        await w.wait_closed()
        await asyncio.sleep(0.1)
        r, w = await self.connect(self.phone.listener, self.mobile)
        await send(w, op="hello", battery=50)
        await receive(r)
        await send(w, op="offer", **item)
        await self.decision(True)
        await receive(r)
        await send(w, op="begin", **item)
        await send(w, op="chunk", id="c", data="eHl6")
        await send(w, op="finish", id="c")
        self.assertEqual(await asyncio.wait_for(r.read(1), 3), b"")
        w.close()

    async def test_clipboard_round_trip(self):
        # Match the compositor's capability and generation checks on both operations.
        desktop = self.base / "xr-desktop"
        desktop.mkdir()
        loop = asyncio.get_running_loop()
        text = "Clipboard 中文"
        generation = dict(
            session_generation="s", component_generation="g", component_id="42"
        )
        with socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET) as wm:
            wm.bind(str(desktop / "shell.sock"))
            wm.listen()
            wm.setblocking(False)

            async def compositor():
                for kind in ["GetClipboard", "ClipboardSet"]:
                    conn, _ = await loop.sock_accept(wm)
                    with conn:
                        first = json.loads(await loop.sock_recv(conn, 65536))
                        self.assertEqual(
                            set(first["payload"]["required_capabilities"]),
                            {"core.v1", "clipboard.v1"},
                        )
                        await loop.sock_sendall(
                            conn,
                            json.dumps(
                                dict(type="Welcome", request_id="1", payload=generation)
                            ).encode(),
                        )
                        req = json.loads(await loop.sock_recv(conn, 65536))
                        self.assertEqual(req["type"], kind)
                        self.assertEqual({k: req[k] for k in generation}, generation)
                        if kind == "ClipboardSet":
                            self.assertEqual(req["payload"]["text"], text)
                        await loop.sock_sendall(
                            conn,
                            json.dumps(
                                dict(
                                    type="ClipboardChanged"
                                    if kind == "GetClipboard"
                                    else "IntentAccepted",
                                    request_id="2",
                                    payload=dict(text=text),
                                )
                            ).encode(),
                        )

            async def client():
                self.assertEqual(await self.phone.clipboard(), text)
                await self.phone.clipboard(text)

            await asyncio.wait_for(asyncio.gather(compositor(), client()), 4)

    async def test_outbound_files_and_clipboard_use_approved_bytes(self):
        await self.enroll()
        r, w = await self.connect(self.phone.listener, self.mobile)
        await send(w, op="hello", battery=70)
        await receive(r)
        for kind, body in [
            ("clipboard", "本机确认".encode()),
            ("file", bytes(range(256)) * 130),
        ]:
            item = describe(
                dict(
                    id=kind, name="sample", kind=kind, size=len(body), sha256=sha(body)
                )
            )
            self.phone.data_offer("send", item, body)
            with self.assertRaises(TimeoutError):
                await receive(r, 0.1)
            decision = await self.decision(True)
            self.assertEqual(await receive(r), dict(op="begin", **item))
            output = bytearray()
            while True:
                block = await receive(r)
                self.assertEqual(block["id"], kind)
                if block["op"] == "finish":
                    break
                self.assertEqual(block["op"], "chunk")
                output.extend(base64.b64decode(block["data"], validate=True))
            self.assertEqual(bytes(output), body)
            await send(w, op="received", id=kind, sha256=sha(output))
            self.gate.send(json.dumps(decision).encode())
            with self.assertRaises(TimeoutError):
                await receive(r, 0.1)
        w.close()
        await w.wait_closed()

    async def test_two_streams_are_isolated_and_permission_loss_closes_both(self):
        import struct

        await self.enroll()
        r, w = await self.connect(self.phone.listener, self.mobile)
        await send(w, op="hello", battery=60, multiscreen=True, mirror=True)
        self.assertEqual((await receive(r))["op"], "linked")
        apps = ["org.example.notes", "org.example.files"]
        self.phone.apps = {
            pkg: dict(package=pkg, label=pkg, icon="0" * 64) for pkg in apps
        }
        server = await asyncio.start_unix_server(
            self.phone.control, path=self.root / "media-test.sock"
        )
        async with server:
            clients = []
            for pkg in apps:
                reader, writer = await asyncio.open_unix_connection(
                    self.root / "media-test.sock"
                )
                writer.write(json.dumps(dict(op="media", package=pkg)).encode() + b"\n")
                req = await receive(r)
                self.assertEqual((req["op"], req["package"]), ("open_virtual", pkg))
                sid = req["stream"]
                await send(w, op="virtual_opened", stream=sid, package=pkg)
                self.assertEqual(
                    await reader.readline(), b"OK H264 BT709 LIMITED LEFT\n"
                )
                clients.append((reader, writer, sid))
            self.assertNotEqual(clients[0][2], clients[1][2])
            for reader, writer, sid in reversed(clients):
                body = struct.pack("!I", sid) + bytes([sid])
                w.write(struct.pack("!BI", 3, len(body)) + body)
                self.assertEqual(
                    await asyncio.wait_for(reader.readexactly(1), 1), bytes([sid])
                )
                writer.write(b'{"op":"text","value":"sample"}\n')
                self.assertEqual((await receive(r))["stream"], sid)
            await send(w, op="mode", multiscreen=False)
            for reader, writer, _ in clients:
                self.assertEqual(await asyncio.wait_for(reader.read(1), 1), b"")
                writer.close()
                await writer.wait_closed()
            self.assertFalse(self.phone.multi)
        w.close()
        await w.wait_closed()

    async def test_catalogue_coexistence(self):
        pkg = "org.example.notes"
        digest = sha(b"icon")
        for n in ["phone-apps", "cloud-apps"]:
            d = self.root / n
            d.mkdir()
            (d / (digest + ".png")).write_bytes(b"icon")
            (d / "apps.json").write_text(
                json.dumps(
                    [dict(package=pkg, label="Notes", icon=digest, visible=True)]
                )
            )
        publish_catalog(self.root)
        entries = json.loads((self.root / "android-apps/apps.json").read_bytes())
        self.assertEqual([a["package"] for a in entries], [pkg, "9phone." + pkg])

    async def asyncTearDown(self):
        self.server.close()
        await self.server.wait_closed()
        self.phone.stop_network()
        for t in list(self.phone.gates):
            t.cancel()
        self.task.cancel()
        await asyncio.gather(self.task, *self.phone.gates, return_exceptions=True)
        self.bus.close()
        self.gate.close()
        self.proc.terminate()
        self.proc.wait(4)
        self.storage.cleanup()


if __name__ == "__main__":
    unittest.main()
