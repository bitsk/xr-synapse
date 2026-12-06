# SPDX-License-Identifier: GPL-3.0-or-later
"""Local Wi-Fi transport. The broker alone owns the compositor approval channel."""
import asyncio
import base64
import contextlib
import fcntl
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import ssl
import stat
import struct
import subprocess
import tempfile
import time

from catalog import atomic_file as atomic, publish_catalog

MIRROR_ICON = "iVBORw0KGgoAAAANSUhEUgAAADAAAAAwCAYAAABXAvmHAAAAxElEQVR42u2Z0Q2DMAxEwWKHdp4uAkjtAh2kCxQJWIR5YIp2AtQ4caxAn7+T872c/BNX1cGrjrl0ad+fHGa2+VFnBchlPAVESjOv7SWlmdf2lNMP8d5LLK/e1MjtOUbNQ1QC1uZTNKUE8ynah58BAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA+AvW9wi4rRFq9GuTQb74bMwNkAgvaxmi3lOt1/nrl2Q5BWyL74PxLQpmBRodt6sRb0NK9KwCMNz0cqpr72ezfMalLNPAAAAABJRU5ErkJggg=="


MAX_FILE = 8 * 1024 * 1024
MAX_FRAME = 1024 * 1024
GROUP = "239.255.42.73"
PROBE = b"LUMEN-PHONE/1"
PACKAGE = re.compile(r"[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+")
DIGEST = re.compile("[0-9a-f]{64}")
ERRORS = (OSError, ValueError, KeyError, TypeError, asyncio.IncompleteReadError)
sha = lambda value: hashlib.sha256(value).hexdigest()


def check(condition):
    if not condition:
        raise ValueError("unavailable operation")


def wireless_devices():
    devices = list(Path("/sys/class/net").iterdir())
    names = {
        d.name
        for d in devices
        if (d / "wireless").exists() or (d / "phy80211").exists()
    }
    proc = Path("/proc/net/wireless")
    if proc.is_file():
        names.update(
            row.split(":", 1)[0].strip()
            for row in proc.read_text().splitlines()
            if ":" in row
        )
    if not names and shutil.which("nmcli"):
        # Some vendor Wi-Fi drivers expose only the NetworkManager device type.
        result = subprocess.run(
            ["nmcli", "-t", "-f", "DEVICE,TYPE", "device"],
            capture_output=True,
            text=True,
            timeout=3,
            env=dict(os.environ, LC_ALL="C"),
        )
        names.update(
            row.split(":")[0]
            for row in result.stdout.splitlines()
            if row.endswith(":wifi")
        )
    return [d for d in devices if d.name in names]


def wifi_address():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        for dev in wireless_devices():
            try:
                addr, mask = [
                    socket.inet_ntoa(
                        fcntl.ioctl(
                            sock, cmd, struct.pack("256s", os.fsencode(dev.name))
                        )[20:24]
                    )
                    for cmd in (0x8915, 0x891B)
                ]
                return addr, ipaddress.ip_network((addr, mask), strict=False)
            except OSError:
                continue
    raise OSError("Wi-Fi unavailable")


def context(identity, peer=None):
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ctx.maximum_version = ssl.TLSVersion.TLSv1_3
    ctx.num_tickets = 0
    ctx.load_cert_chain(identity / "cert.pem", identity / "key.pem")
    if peer:
        ctx.load_verify_locations(cadata=peer)
        ctx.verify_flags |= ssl.VERIFY_X509_PARTIAL_CHAIN
        ctx.verify_mode = ssl.CERT_REQUIRED
    return ctx


def identity(directory):
    directory.mkdir(mode=0o700, exist_ok=True, parents=True)
    if not (directory / "identity").exists():
        with tempfile.TemporaryDirectory(dir=directory) as d:
            p = Path(d)
            dest = p / "identity"
            dest.mkdir(mode=0o700)
            subprocess.run(
                [
                    "openssl",
                    "req",
                    "-x509",
                    "-newkey",
                    "ec",
                    "-pkeyopt",
                    "ec_paramgen_curve:P-256",
                    "-nodes",
                    "-days",
                    "3650",
                    "-subj",
                    "/CN=Lumen",
                    "-out",
                    dest / "cert.pem",
                    "-keyout",
                    dest / "key.pem",
                ],
                check=True,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            dest.rename(directory / "identity")
    return directory / "identity"


async def frame(reader, timeout=20):
    kind, size = struct.unpack(
        "!BI", await asyncio.wait_for(reader.readexactly(5), timeout)
    )
    check(kind in (1, 2, 3) and 0 < size <= MAX_FRAME)
    data = await asyncio.wait_for(reader.readexactly(size), 10)
    return kind, json.loads(data) if kind == 1 else data


async def receive(reader, timeout=20):
    kind, data = await frame(reader, timeout)
    check(kind == 1 and isinstance(data, dict))
    return data


async def send(writer, **msg):
    data = json.dumps(msg, separators=(",", ":"), ensure_ascii=False).encode()
    check(len(data) <= MAX_FRAME)
    writer.write(struct.pack("!BI", 1, len(data)) + data)
    await asyncio.wait_for(writer.drain(), 5)


def describe(message):
    item = {key: message[key] for key in ("id", "kind", "name", "size", "sha256")}
    check(
        isinstance(item["id"], str) and re.fullmatch("[a-zA-Z0-9-]{1,64}", item["id"])
    )
    check(isinstance(item["sha256"], str) and DIGEST.fullmatch(item["sha256"]))
    name = item["name"]
    check(
        isinstance(name, str)
        and 0 < len(name.encode()) <= 200
        and not name.startswith(".")
        and name.isprintable()
        and "/" not in name
        and "\\" not in name
    )
    check(
        type(item["size"]) is int
        and 0 <= item["size"] <= MAX_FILE
        and item["kind"] in ("file", "clipboard")
    )
    check(item["kind"] != "clipboard" or item["size"] <= 16384)
    return item


class Discovery(asyncio.DatagramProtocol):
    def __init__(self, service, subnet):
        self.service, self.subnet = service, subnet

    def connection_made(self, transport):
        self.transport = transport

    def datagram_received(self, data, remote):
        if data == PROBE and ipaddress.ip_address(remote[0]) in self.subnet:
            self.transport.sendto(PROBE, remote)


class Phone:
    def __init__(self, root, config, channel):
        self.root = root
        self.config = config
        self.device_name = "Android 手机"
        self.notice_sync = not (config / "notices-off").exists()
        self.channel = channel
        self.loop = asyncio.get_running_loop()
        self.identity = identity(config)
        self.digest = sha(
            ssl.PEM_cert_to_DER_cert((self.identity / "cert.pem").read_text())
        )
        self.certfile = config / "peer.pem"
        self.enabled = (config / "enabled").exists()
        self.tag = secrets.token_hex(3)
        self.addr = None
        self.subnet = None
        self.discovery = self.bootstrap = self.listener = None
        self.session = self.candidate = self.media = None
        self.virtual = {}
        self.multi = False
        self.mirror = False
        self.next_mirror = 0
        self.stream_counter = 0
        self.media_ready = None
        self.code = None
        self.until = self.retry = 0
        self.battery = None
        self.apps = {}
        self.hidden = (
            set(json.loads((config / "hidden.json").read_bytes()))
            if (config / "hidden.json").exists()
            else set()
        )
        self.file_notices = set()
        self.notices = 0
        self.otp = None
        self.offers = {}
        self.incoming = None
        self.receipt = None
        self.gates = set()
        self.directory = root / "phone-apps"
        self.downloads = Path.home() / "Downloads" / "LumenLink"

    @property
    def peer(self):
        if self.certfile.exists():
            return sha(ssl.PEM_cert_to_DER_cert(self.certfile.read_text()))
        return None

    def event(self, **msg):
        self.channel.send(json.dumps(msg).encode())

    @staticmethod
    def port(server):
        return server.sockets[0].getsockname()[1] if server and server.sockets else 0

    def known_network(self, writer):
        return (
            self.enabled
            and self.subnet
            and ipaddress.ip_address(writer.get_extra_info("peername")[0])
            in self.subnet
        )

    async def pairing(self, reader, writer):
        try:
            check(self.known_network(writer))
            msg = await receive(reader, 5)
            if msg == {"op": "discover"}:
                await send(writer, instance=self.tag, link=self.port(self.listener))
                return
            check(
                not self.peer
                and time.monotonic() < self.until
                and not self.candidate
                and time.monotonic() >= self.retry
            )
            self.candidate = writer
            check(msg["op"] == "commit" and DIGEST.fullmatch(msg["commit"]))
            der = base64.b64decode(msg["cert"], validate=True)
            check(64 <= len(der) <= 8192)
            pem = ssl.DER_cert_to_PEM_cert(der)
            context(self.identity, pem)
            peer = sha(der)
            binding = f"Lumen Pair v1 {peer} {self.digest} ".encode("ascii")
            challenge = secrets.token_bytes(32)
            await send(writer, challenge=base64.b64encode(challenge).decode())
            nonce = base64.b64decode((await receive(reader, 5))["nonce"], validate=True)
            check(
                len(nonce) == 32
                and secrets.compare_digest(sha(binding + nonce), msg["commit"])
            )
            self.code = f"{int(sha(binding+challenge+nonce)[:8],16)%1000000:06d}"
            check(
                (await receive(reader, 75)) == {"op": "confirm"}
                and self.enabled
                and time.monotonic() < self.until
            )
            pair_id = secrets.token_hex(16)
            offer = dict(
                id=pair_id,
                action="pair",
                resource="手机 " + self.code,
                destination="此头显",
                resource_digest=sha(binding + challenge + nonce),
                peer_digest=peer,
            )
            done = self.loop.create_future()
            self.offer(offer, ("pair", pem, done))
            await asyncio.wait_for(done, 65)
            await send(writer, op="paired")
        except ERRORS:
            pass
        finally:
            if self.candidate is writer:
                self.candidate = None
                self.code = None
                self.until = 0
                self.retry = time.monotonic() + 3
                for key, (_, value, _) in list(self.offers.items()):
                    if value[0] == "pair":
                        self.withdraw(key)
            writer.close()

    def offer(self, offer, value):
        check(not self.offers)
        self.offers[offer["id"]] = offer, value, time.monotonic() + 65
        self.event(op="offer", offer=offer)
        task = self.loop.create_task(self.request_gate(offer))
        self.gates.add(task)
        task.add_done_callback(self.gates.discard)

    def withdraw(self, key):
        if self.offers.pop(key, None) is not None:
            with contextlib.suppress(OSError):
                self.event(op="withdraw", offer=key)

    async def request_gate(self, offer):
        # Keep the requesting client connected until the private WM decision or expiry.
        try:
            with socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET) as s:
                s.setblocking(False)
                await self.loop.sock_connect(s, str(self.root / "control.sock"))

                async def call(**req):
                    await self.loop.sock_sendall(s, json.dumps(req).encode())
                    result = json.loads(
                        await asyncio.wait_for(self.loop.sock_recv(s, 65536), 2)
                    )
                    check(result["ok"])
                    return result

                await call(
                    op="hello", version=1, capabilities=["request_gate", "status"]
                )
                for _ in range(15):
                    realms = (await call(op="status"))["realms"]
                    candidates = next(
                        r["offers"] for r in realms if r["realm"] == "phone"
                    )
                    if (
                        len(candidates) == 1
                        and candidates[0]["action"] == offer["action"]
                    ):
                        break
                    await asyncio.sleep(0.05)
                else:
                    return
                await call(op="request_gate", realm="phone", offer=candidates[0]["id"])
                while offer["id"] in self.offers:
                    await asyncio.sleep(0.2)
        except ERRORS:
            self.withdraw(offer["id"])

    async def execute(self, msg):
        obj = msg.get("offer", {})
        key = obj.get("id")
        entry = self.offers.pop(key, None)
        check(entry is not None)
        offer, value, deadline = entry
        check(
            offer == obj
            and time.monotonic() < deadline
            and DIGEST.fullmatch(msg["request"])
        )
        operation = value[0]
        if operation == "pair":
            check(self.candidate and not self.peer and time.monotonic() < self.until)
            _, pem, done = value
            check(not done.done())
            atomic(self.certfile, pem.encode())
            try:
                await self.listen()
            except Exception:
                self.certfile.unlink()
                raise
            self.event(
                op="paired", request=msg["request"], peer_digest=offer["peer_digest"]
            )
            done.set_result(True)
            return
        check(self.session is not None and offer["peer_digest"] == self.peer)
        _, item, body = value
        if operation == "receive":
            self.incoming = (item, bytearray(), False, time.monotonic() + 65)
            await send(
                self.session, op="approved", id=item["id"], sha256=item["sha256"]
            )
        else:
            check(sha(body) == item["sha256"])
            await send(self.session, op="begin", **item)
            for pos in range(0, len(body), 32768):
                await send(
                    self.session,
                    op="chunk",
                    id=item["id"],
                    data=base64.b64encode(body[pos : pos + 32768]).decode(),
                )
            self.receipt = (item["id"], item["sha256"])
            await send(self.session, op="finish", id=item["id"])

    async def bus(self):
        self.event(
            op="ready",
            version=1,
            realm="phone",
            enrolled_peer=self.peer,
            capabilities=["offers", "schedule", "notifications", "otp"],
            state="idle",
        )
        while True:
            data = await self.loop.sock_recv(self.channel, 65536)
            if not data:
                return
            try:
                msg = json.loads(data)
                if msg["op"] == "execute":
                    await self.execute(msg)
                elif msg["op"] == "otp_request" and self.session:
                    self.otp = (msg["challenge"], time.monotonic() + 20)
                    await send(
                        self.session, op="otp_request", challenge=msg["challenge"]
                    )
                elif msg["op"] == "schedule":
                    self.set_enabled(msg["state"] == "active")
                    self.event(op="state", request=msg["request"], state=msg["state"])
            except ERRORS:
                continue

    def set_enabled(self, enabled):
        self.enabled = enabled
        if enabled:
            atomic(self.config / "enabled", b"1")
        else:
            (self.config / "enabled").unlink(missing_ok=True)
            self.stop_network()

    def stop_network(self):
        for key in list(self.offers):
            self.withdraw(key)
        for handle in (
            self.candidate,
            self.session,
            self.media,
            self.discovery,
            self.bootstrap,
            self.listener,
        ):
            if handle:
                handle.close()
        self.listener = self.bootstrap = self.discovery = None
        self.addr = None
        self.until = 0
        self.code = None

    async def listen(self):
        if self.listener:
            self.listener.close()
            await self.listener.wait_closed()
        self.listener = None
        if self.certfile.exists():
            self.listener = await asyncio.start_server(
                self.linked,
                self.addr,
                0,
                ssl=context(self.identity, self.certfile.read_text()),
                ssl_handshake_timeout=5,
            )

    async def network(self):
        while True:
            try:
                if self.enabled:
                    addr, subnet = wifi_address()
                    if self.addr != addr:
                        self.stop_network()
                        self.addr = addr
                        self.subnet = subnet
                        self.bootstrap = await asyncio.start_server(
                            self.pairing,
                            addr,
                            38765,
                            ssl=context(self.identity),
                            ssl_handshake_timeout=5,
                        )
                        await self.listen()
                        udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                        try:
                            udp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                            udp.bind((GROUP, 38764))
                            udp.setsockopt(
                                socket.IPPROTO_IP,
                                socket.IP_ADD_MEMBERSHIP,
                                socket.inet_aton(GROUP) + socket.inet_aton(addr),
                            )
                            (
                                self.discovery,
                                _,
                            ) = await self.loop.create_datagram_endpoint(
                                lambda: Discovery(self, subnet), sock=udp
                            )
                        except BaseException:
                            udp.close()
                            raise
                for k, (_, _, deadline) in list(self.offers.items()):
                    if deadline <= time.monotonic():
                        self.withdraw(k)
            except (OSError, subprocess.TimeoutExpired):
                self.stop_network()
            await asyncio.sleep(1)

    async def linked(self, reader, writer):
        try:
            check(self.known_network(writer) and self.session is None)
            cert = writer.get_extra_info("ssl_object").getpeercert(binary_form=True)
            check(cert and secrets.compare_digest(sha(cert), self.peer or ""))
            self.session = writer
            hello = await receive(reader, 5)
            check(hello["op"] == "hello")
            self.device_name = (
                "".join(
                    c for c in str(hello.get("name", ""))[:48] if c.isprintable()
                ).strip()
                or "Android 手机"
            )
            self.battery = hello["battery"]
            self.multi = hello.get("multiscreen") is True
            self.mirror = hello.get("mirror") is True
            self.apps.clear()
            self.directory.mkdir(mode=0o700, exist_ok=True)
            self.event(op="observed", state="active")
            await send(writer, op="linked", notices=self.notice_sync)

            async def ping():
                while True:
                    await asyncio.sleep(6)
                    await send(writer, op="ping")

            ping_task = self.loop.create_task(ping())
            try:
                while self.session is writer:
                    kind, msg = await frame(reader)
                    if kind == 3:
                        check(len(msg) > 4)
                        stream = self.virtual.get(int.from_bytes(msg[:4], "big"))
                        if (
                            stream
                            and stream[1].done()
                            and not stream[1].cancelled()
                            and not stream[0].is_closing()
                        ):
                            stream[0].write(msg[4:])
                            await asyncio.wait_for(stream[0].drain(), 3)
                    elif kind == 2:
                        if self.media and self.media_ready and self.media_ready.done():
                            self.media.write(msg)
                            await asyncio.wait_for(self.media.drain(), 3)
                    else:
                        await self.message(msg)
            finally:
                ping_task.cancel()
                await asyncio.gather(ping_task, return_exceptions=True)
        except ERRORS:
            pass
        finally:
            if self.session is writer:
                self.session = None
                self.set_multi(False)
                self.mirror = False
                if self.media:
                    self.media.close()
                self.battery = None
                self.notices = 0
                self.otp = None
                self.apps.clear()
                self.incoming = None
                self.receipt = None
                for k in list(self.offers):
                    self.withdraw(k)
                shutil.rmtree(self.directory, ignore_errors=True)
                publish_catalog(self.root)
                self.event(op="observed", state="idle")
            writer.close()

    def set_multi(self, enabled):
        self.multi = enabled
        if not enabled:
            for writer, ready, _ in self.virtual.values():
                if not ready.done():
                    ready.set_result(False)
                writer.close()

    async def virtual_window(self, reader, writer, pkg):
        owner = self.session
        check(
            owner
            and len(self.virtual) < 2
            and pkg in self.apps
            and pkg not in self.hidden
        )
        self.stream_counter = self.stream_counter % 2147483647 + 1
        sid = self.stream_counter
        ready = self.loop.create_future()
        self.virtual[sid] = writer, ready, pkg
        try:
            await send(owner, op="open_virtual", package=pkg, stream=sid)
            check(await asyncio.wait_for(ready, 12))
            while self.session is owner and not writer.is_closing():
                raw = await reader.readline()
                if not raw:
                    break
                check(len(raw) < 16384)
                event = json.loads(raw)
                if event.get("op") == "toolbar":
                    await self.toolbar(event, owner, sid)
                elif event.get("op") in ("down", "up", "scroll", "key", "text", "nav"):
                    await send(owner, op="input", stream=sid, event=event)
        finally:
            self.virtual.pop(sid, None)
            if self.session is owner:
                with contextlib.suppress(*ERRORS):
                    await send(owner, op="close_virtual", stream=sid)

    def publish(self):
        apps = [
            dict(**row, visible=pkg not in self.hidden)
            for pkg, row in sorted(self.apps.items())
        ]
        if self.mirror:
            data = base64.b64decode(MIRROR_ICON)
            digest = sha(data)
            atomic(self.directory / (digest + ".png"), data)
            apps.insert(
                0, dict(package="0mirror", label="手机屏幕", icon=digest, visible=True)
            )
        atomic(
            self.directory / "apps.json", json.dumps(apps, ensure_ascii=False).encode()
        )
        publish_catalog(self.root)

    async def message(self, msg):
        op = msg["op"]
        if op == "pong":
            value = msg["battery"]
            check(type(value) is int and -1 <= value <= 100)
            self.battery = value
        elif op == "app":
            pkg = msg["package"]
            check(len(self.apps) < 384 and len(pkg) <= 175 and PACKAGE.fullmatch(pkg))
            data = base64.b64decode(msg["png"], validate=True)
            check(
                len(data) <= 32768
                and data[:16] == b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR"
                and struct.unpack(">II", data[16:24]) == (48, 48)
            )
            digest = sha(data)
            label = "".join(c for c in msg["label"][:64] if c.isprintable())
            atomic(self.directory / (digest + ".png"), data)
            self.apps[pkg] = dict(package=pkg, label=label or pkg, icon=digest)
        elif op == "catalogue_end":
            self.publish()
        elif op == "mirror_start":
            if self.mirror and not self.media and self.next_mirror <= time.monotonic():
                self.next_mirror = time.monotonic() + 5
                with contextlib.suppress(OSError):
                    intent = json.dumps(
                        dict(
                            intent="launch", app_id="xr-synapse-9phone.0mirror.desktop"
                        )
                    )
                    proc = await asyncio.create_subprocess_exec(
                        "xr-shellctl",
                        "--socket",
                        str(self.root.parent / "xr-desktop/shell.sock"),
                        "--request",
                        "WindowIntent",
                        "--payload",
                        intent,
                        stdout=asyncio.subprocess.DEVNULL,
                        stderr=asyncio.subprocess.DEVNULL,
                    )
                    self.loop.create_task(proc.wait())
        elif op == "mode":
            self.set_multi(msg.get("multiscreen") is True)
        elif op in ("virtual_opened", "virtual_closed"):
            stream = self.virtual.get(msg["stream"])
            if stream:
                writer, ready, pkg = stream
                if op == "virtual_closed":
                    if not ready.done():
                        ready.set_result(False)
                    writer.close()
                elif not ready.done() and msg["package"] == pkg:
                    writer.write(b"OK H264 BT709 LIMITED LEFT\n")
                    ready.set_result(True)
        elif op == "opened":
            if (
                self.media_ready
                and not self.media_ready.done()
                and msg["package"] == self.open_package
            ):
                self.media.write(b"OK H264 BT709 LIMITED LEFT\n")
                self.media_ready.set_result(True)
        elif op == "forget":
            self.certfile.unlink(missing_ok=True)
            self.event(op="unpaired")
            self.set_enabled(False)
        elif op == "projection_stopped":
            if self.media:
                self.media.close()
        elif op == "notice":
            if not self.notice_sync:
                return
            pkg = msg["package"]
            check(len(pkg) <= 180 and PACKAGE.fullmatch(pkg))
            summary = (
                "".join(c for c in msg["summary"][:100] if c.isprintable()) or "新通知"
            )
            self.event(op="notification", summary=summary)
            self.notices += 1
            import dbus

            try:
                proxy = dbus.SessionBus().get_object(
                    "org.freedesktop.Notifications", "/org/freedesktop/Notifications"
                )
                dbus.Interface(proxy, "org.freedesktop.Notifications").Notify(
                    "灵犀",
                    0,
                    "",
                    pkg,
                    summary,
                    dbus.Array([], signature="s"),
                    dbus.Dictionary({}, signature="sv"),
                    5000,
                    timeout=1,
                )
            except dbus.DBusException:
                pass
        elif op == "offer":
            item = describe(msg)
            if not self.offers and self.incoming is None:
                self.data_offer("receive", item, None)
        elif op in ("begin", "chunk", "finish"):
            check(self.incoming is not None)
            item, buf, begun, until = self.incoming
            check(time.monotonic() < until and msg["id"] == item["id"])
            if op == "begin":
                check(not begun and describe(msg) == item)
                self.incoming = (item, buf, True, until)
            elif op == "chunk":
                check(begun)
                chunk = base64.b64decode(msg["data"], validate=True)
                check(0 < len(chunk) <= 32768 and len(buf) + len(chunk) <= item["size"])
                buf.extend(chunk)
            else:
                self.incoming = None
                check(begun and len(buf) == item["size"] and sha(buf) == item["sha256"])
                if item["kind"] == "clipboard":
                    await self.clipboard(bytes(buf).decode())
                else:
                    self.save_file(item["name"], buf)
                    if len(self.file_notices) < 4:
                        task = self.loop.create_task(self.file_arrived(item["name"]))
                        self.file_notices.add(task)
                        task.add_done_callback(self.file_notices.discard)
                await send(
                    self.session, op="received", id=item["id"], sha256=item["sha256"]
                )
        elif op == "otp":
            pending = self.otp
            self.otp = None
            if (
                pending
                and pending[0] == msg["challenge"]
                and pending[1] > time.monotonic()
                and re.fullmatch("[0-9]{4,8}", msg["code"])
            ):
                self.event(op="otp", challenge=pending[0], code=msg["code"])
        elif op == "received":
            check((msg["id"], msg["sha256"]) == self.receipt)
            self.receipt = None

    async def file_arrived(self, name):
        # libnotify waits for this notification's action id on the user's bus.
        proc = None
        try:
            proc = await asyncio.create_subprocess_exec(
                "notify-send",
                "--app-name=Lumen Link",
                "--expire-time=15000",
                "--action=open=打开",
                "--",
                "收到手机文件",
                name,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.DEVNULL,
            )
            output, _ = await asyncio.wait_for(proc.communicate(), 18)
            if output.strip() == b"open":
                path = self.downloads / name
                if path.is_file() and not path.is_symlink():
                    viewer = await asyncio.create_subprocess_exec(
                        "xr-files", "--window", str(path)
                    )
                    self.loop.create_task(viewer.wait())
        except (OSError, TimeoutError):
            pass
        finally:
            if proc and proc.returncode is None:
                with contextlib.suppress(ProcessLookupError):
                    proc.kill()
                await proc.wait()

    def save_file(self, name, data):
        self.downloads.mkdir(mode=0o700, exist_ok=True, parents=True)
        check(not self.downloads.is_symlink())
        with tempfile.NamedTemporaryFile(dir=self.downloads, prefix=".incoming-") as f:
            f.write(data)
            f.flush()
            os.link(f.name, self.downloads / name)

    def data_offer(self, direction, item, data):
        kind = item["kind"]
        label = (
            "手机剪贴板"
            if kind == "clipboard"
            else "".join(
                c if c.isalnum() or c in " ._-" else "_" for c in item["name"]
            )[:14]
        )
        offer = dict(
            id=secrets.token_hex(16),
            action="clipboard" if kind == "clipboard" else "send_file",
            resource=label if label.strip() else "文件",
            destination="此头显" if direction == "receive" else "配对手机",
            peer_digest=self.peer,
            resource_digest=sha(json.dumps([direction, item], sort_keys=True).encode()),
        )
        self.offer(offer, (direction, item, data))

    async def clipboard(self, text=None):
        with socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET) as sock:
            sock.setblocking(False)
            await self.loop.sock_connect(
                sock, str(self.root.parent / "xr-desktop/shell.sock")
            )

            async def exchange(msg):
                await self.loop.sock_sendall(
                    sock, json.dumps(msg, ensure_ascii=False).encode()
                )
                async with asyncio.timeout(2):
                    while True:
                        packet = json.loads(await self.loop.sock_recv(sock, 65536))
                        if packet.get("request_id") == msg["request_id"]:
                            check(packet["type"] != "Error")
                            return packet

            welcome = await exchange(
                dict(
                    type="Hello",
                    request_id="1",
                    payload=dict(
                        protocol_major=2,
                        protocol_minor=0,
                        endpoint="phone-clipboard",
                        role="shell_chrome",
                        required_capabilities=["core.v1", "clipboard.v1"],
                        optional_capabilities=[],
                    ),
                )
            )
            check(welcome["type"] == "Welcome")
            reply = await exchange(
                dict(
                    type="GetClipboard" if text is None else "ClipboardSet",
                    request_id="2",
                    **{
                        k: welcome["payload"][k]
                        for k in (
                            "session_generation",
                            "component_generation",
                            "component_id",
                        )
                    },
                    payload={}
                    if text is None
                    else {"mime_type": "text/plain;charset=utf-8", "text": text},
                )
            )
            return reply["payload"].get("text", "")

    def files(self):
        d = Path.home() / "Downloads"
        if not d.is_dir():
            return []
        return sorted(
            p.name
            for p in d.iterdir()
            if not p.is_symlink()
            and p.is_file()
            and not p.name.startswith(".")
            and p.stat().st_size <= MAX_FILE
        )[:128]

    async def outgoing(self, op, j):
        check(self.session and not self.offers and not self.receipt)
        if op == "send_file":
            if "selected" in j:
                selected = Path(j["selected"])
                check(selected.is_absolute())
                parent = selected.parent.resolve(strict=True)
                relative = parent.relative_to(Path.home().resolve())
                check(not any(part.startswith(".") for part in relative.parts))
                path = parent / selected.name
            else:
                check(j["name"] in self.files())
                path = Path.home() / "Downloads" / j["name"]
            name = path.name
            with os.fdopen(
                os.open(
                    path,
                    os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK,
                ),
                "rb",
            ) as file:
                st = os.fstat(file.fileno())
                check(stat.S_ISREG(st.st_mode) and st.st_size <= MAX_FILE)
                data = file.read(MAX_FILE + 1)
            kind = "file"
        else:
            data = (await self.clipboard()).encode()
            name = "头显剪贴板"
            kind = "clipboard"
            check(data)
        item = describe(
            dict(
                id=secrets.token_hex(16),
                kind=kind,
                name=name,
                size=len(data),
                sha256=sha(data),
            )
        )
        self.data_offer("send", item, data)

    async def toolbar(self, event, owner, stream=None):
        action = event.get("action")
        if action in ("back", "home", "recent"):
            message = dict(op="input", event=dict(op="nav", action=action))
            if stream is not None:
                message["stream"] = stream
            await send(owner, **message)
        elif action == "clipboard":
            if self.offers or self.receipt:
                return
            with contextlib.suppress(*ERRORS):
                await self.outgoing("send_clipboard", {})
        elif action == "files" and not (
            getattr(self, "file_picker", None) and self.file_picker.returncode is None
        ):
            with contextlib.suppress(OSError):
                self.file_picker = await asyncio.create_subprocess_exec(
                    "xr-files", "--window", str(Path.home() / "Downloads")
                )
                self.loop.create_task(self.file_picker.wait())

    async def control(self, reader, writer):
        media = False
        try:
            j = json.loads(await asyncio.wait_for(reader.readline(), 3))
            op = j["op"]
            if op == "media":
                pkg = j["package"]
                if self.multi and pkg != "0mirror":
                    media = True
                    await self.virtual_window(reader, writer, pkg)
                    return
                check(
                    self.session
                    and self.media is None
                    and (pkg in self.apps or pkg == "0mirror" and self.mirror)
                    and pkg not in self.hidden
                )
                media = True
                self.media = writer
                self.open_package = pkg
                self.media_ready = self.loop.create_future()
                await send(self.session, op="open", package=pkg)
                await asyncio.wait_for(self.media_ready, 65)
                while self.session and not writer.is_closing():
                    data = await reader.readline()
                    if not data:
                        break
                    check(len(data) < 16384)
                    event = json.loads(data)
                    if event.get("op") == "toolbar":
                        await self.toolbar(event, self.session)
                    elif event.get("op") in ("down", "up", "scroll", "text", "key"):
                        await send(self.session, op="input", event=event)
                return
            if op == "enable":
                check(type(j["enabled"]) is bool)
                if self.session and not j["enabled"]:
                    await send(self.session, op="disconnect")
                self.set_enabled(j["enabled"])
            elif op == "pair":
                check(self.addr and self.enabled and self.peer is None)
                self.until = time.monotonic() + 100
            elif op == "unlink":
                if self.session:
                    await send(self.session, op="unlink")
                self.set_enabled(False)
                self.certfile.unlink(missing_ok=True)
                self.event(op="unpaired")
            elif op == "notifications":
                check(type(j["enabled"]) is bool)
                disabled = self.config / "notices-off"
                if j["enabled"]:
                    disabled.unlink(missing_ok=True)
                else:
                    atomic(disabled, b"1")
                self.notice_sync = j["enabled"]
                if self.session:
                    await send(
                        self.session, op="notifications", enabled=self.notice_sync
                    )
            elif op == "visible":
                pkg = j["package"]
                check(pkg in self.apps)
                if j["visible"]:
                    self.hidden.discard(pkg)
                else:
                    self.hidden.add(pkg)
                atomic(
                    self.config / "hidden.json",
                    json.dumps(sorted(self.hidden)).encode(),
                )
                self.publish()
            elif op in ("send_file", "send_clipboard"):
                await self.outgoing(op, j)
            elif op == "nav":
                check(self.media and j["action"] in ("home", "back", "recent"))
                await send(
                    self.session, op="input", event=dict(op="nav", action=j["action"])
                )
            else:
                check(op == "status")
            result = dict(
                ok=True,
                enabled=self.enabled,
                network=bool(self.addr),
                paired=bool(self.peer),
                connected=bool(self.session),
                code=self.code,
                battery=self.battery,
                instance=self.tag,
                notifications=self.notices,
                multiscreen=self.multi,
                device_name=self.device_name if self.session else None,
                notice_sync=self.notice_sync,
                apps=[
                    dict(package=p, label=a["label"], visible=p not in self.hidden)
                    for p, a in self.apps.items()
                ],
                files=self.files(),
            )
            writer.write(json.dumps(result, ensure_ascii=False).encode() + b"\n")
        except ERRORS:
            if not media:
                writer.write(b'{"ok":false}\n')
        finally:
            if media and self.media is writer:
                self.media = None
                self.media_ready = None
                if self.session:
                    with contextlib.suppress(*ERRORS):
                        await send(self.session, op="stop_video")
            writer.close()


async def main(fd):
    os.umask(0o077)
    root = Path(os.environ["XDG_RUNTIME_DIR"]) / "xr-synapse"
    config = (
        Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config")
        / "xr-synapse"
        / "phone"
    )
    with socket.socket(fileno=fd) as channel:
        check(
            channel.family == socket.AF_UNIX and channel.type == socket.SOCK_SEQPACKET
        )
        channel.setblocking(False)
        phone = Phone(root, config, channel)
        path = root / "phone.sock"
        server = await asyncio.start_unix_server(phone.control, path, limit=65536)
        task = asyncio.create_task(phone.network())
        try:
            await phone.bus()
        finally:
            task.cancel()
            phone.stop_network()
            server.close()
            await server.wait_closed()
            path.unlink(missing_ok=True)
            shutil.rmtree(phone.directory, ignore_errors=True)
            publish_catalog(phone.root)
