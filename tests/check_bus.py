#!/usr/bin/python3
"""Run local protocol acceptance with controlled adapter endpoints and an optional real host WM."""
import argparse
import array
import os
import contextlib
import hashlib
import json
from pathlib import Path
import select
import socket
import subprocess
import tempfile
import time

REALMS = ["waydroid", "phone", "cloud_android", "windows", "macos"]
ACTIONS = ["pair", "send_file", "microphone", "clipboard"]
PEER = hashlib.sha256(b"enrolled-test-peer").hexdigest()


def send(channel, **msg):
    channel.send(json.dumps(msg).encode())


def receive(channel):
    return json.loads(channel.recv(8192))


def call(channel, **msg):
    send(channel, **msg)
    return receive(channel)


def quiet(channel):
    assert not select.select([channel], [], [], 0.04)[
        0
    ], "unexpected provider or gate event"


def close_process(proc):
    if proc.poll() is None:
        proc.terminate()
    proc.wait(timeout=3)


def connect(stack, path):
    peer = stack.enter_context(socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET))
    peer.settimeout(3)
    peer.connect(str(path))
    return peer


def wait_for(fn):
    end = time.monotonic() + 4
    while time.monotonic() < end:
        result = fn()
        if result:
            return result
        time.sleep(0.015)
    raise RuntimeError("target state not reached")


def setup(stack, binary, path, fixture=None):
    options = []
    local = {}
    children = []
    for label in ["gate", *REALMS]:
        here, child = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        stack.enter_context(here)
        stack.enter_context(child)
        here.settimeout(2)
        children.append(child)
        local[label] = here
        options += (
            ["--gate-fd", str(child.fileno())]
            if label == "gate"
            else ["--adapter", f"{label}={child.fileno()}"]
        )
    daemon = subprocess.Popen(
        [binary, "serve", path, *options],
        pass_fds=[c.fileno() for c in children],
        env={},
    )
    stack.callback(close_process, daemon)
    for child in children:
        child.close()
    wait_for(path.is_socket)
    wire = connect(stack, path)
    assert call(wire, op="status") == {"ok": False, "error": "denied"}
    assert call(
        wire, op="hello", version=1, capabilities=["status", "schedule", "request_gate"]
    )["ok"]
    for realm in REALMS:
        send(
            local[realm],
            op="ready",
            version=1,
            realm=realm,
            capabilities=["schedule", "offers"]
            + (["otp", "notifications"] if realm in ("phone", "waydroid") else [])
            + (["window_leases"] if realm == "waydroid" else [])
            + (["launch", "notifications"] if realm == "cloud_android" else []),
            enrolled_peer=PEER if realm != "waydroid" else None,
            state="active",
        )
    status = lambda: call(wire, op="status")["realms"]
    wait_for(lambda: all(r["state"] == "active" for r in status()))
    wm = None
    if fixture:
        wm = subprocess.Popen(
            [fixture, path.parent / "wm.sock"],
            env=dict(XR_SYNAPSE_GATE_FD=str(local["gate"].fileno())),
            pass_fds=[local["gate"].fileno()],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            text=True,
        )
        stack.callback(close_process, wm)
        wait_for(lambda: wm.stdout.readline().strip() == "ready")
    return wire, local, wm, status


def publish(provider, status, action):
    spec = dict(
        id="private-offer",
        action=action,
        resource="Test object",
        destination="Test peer",
        resource_digest=hashlib.sha256(b"fixture-version").hexdigest(),
        peer_digest=PEER,
    )
    send(provider, op="offer", offer=spec)
    issued = wait_for(
        lambda: next(
            (
                r["offers"][0]
                for r in status()
                if r["realm"] == "windows" and r["offers"]
            ),
            None,
        )
    )
    assert issued["action"] == action and issued["id"] != spec["id"]
    return spec, issued["id"]


def test(args, fixture):
    with tempfile.TemporaryDirectory(
        prefix="xrs-"
    ) as tmp, contextlib.ExitStack() as stack:
        path = Path(tmp) / "ctl"
        wire, channels, wm, status = setup(stack, args.binary, path, fixture)
        assert not call(wire, op="open_app", app="org.example.editor")["ok"]
        launcher = connect(stack, path)
        assert call(launcher, op="hello", version=1, capabilities=["open_app"])["ok"]
        assert not call(launcher, op="open_app", app="invalid\napp")["ok"]
        assert call(launcher, op="open_app", app="org.example.editor")["status"] == "dispatched"
        assert receive(channels["cloud_android"]) == {"op":"open_app","app":"org.example.editor"}
        provider = channels["windows"]
        for action in ACTIONS:
            spec, alias = publish(provider, status, action)
            assert (
                call(
                    wire, op="request_gate", realm="windows", offer=alias, approved=True
                )["ok"]
                is False
            )
            assert call(wire, op="request_gate", realm="windows", offer=alias) == {
                "ok": True,
                "status": "pending_physical",
            }
            quiet(provider)
            if wm:
                time.sleep(0.1)
                wm.stdin.write("click protected-approve\n")
                wm.stdin.flush()
                assert wm.stdout.readline().strip() == "ok"
            else:
                gate = channels["gate"]
                prompt = receive(gate)
                assert (
                    prompt["action"] == action and prompt["destination"] == "Test peer"
                )
                assert (
                    call(wire, op="decision", digest=prompt["digest"], approved=True)[
                        "ok"
                    ]
                    is False
                )
                send(gate, op="decision", digest="0" * 64, approved=True)
                quiet(provider)
                send(gate, op="decision", digest=prompt["digest"], approved=True)
            execution = receive(provider)
            assert execution["op"] == "execute" and execution["offer"] == spec
            if not wm:
                send(gate, op="decision", digest=prompt["digest"], approved=True)
                quiet(provider)
            assert (
                call(wire, op="request_gate", realm="windows", offer=alias)["ok"]
                is False
            )
        assert (
            call(wire, op="schedule", realm="macos", state="frozen")["status"]
            == "dispatched"
        )
        schedule = receive(channels["macos"])
        send(channels["macos"], op="state", request=schedule["request"], state="frozen")
        wait_for(lambda: status()[-1]["state"] == "frozen")
        phone, local = channels["phone"], channels["waydroid"]
        send(phone, op="notification", summary="Test notice")
        assert receive(local) == {"op": "notification", "summary": "Test notice"}
        send(local, op="focus_otp", field="field1")
        challenge = receive(phone)["challenge"]
        send(phone, op="otp", challenge=challenge, code="123456")
        assert receive(local) == {"op": "autofill", "field": "field1", "code": "123456"}
        send(phone, op="otp", challenge=challenge, code="123456")
        assert receive(phone)["ok"] is False
        quiet(local)
        assert all(
            "123456" not in json.dumps(r) and "Test notice" not in json.dumps(r)
            for r in status()
        )
        if not fixture:
            # A real SCM_RIGHTS descriptor that lacks DMA-BUF exporter metadata
            # must never become an owned Waydroid surface.
            fd = os.memfd_create("ordinary-buffer")
            try:
                local.sendmsg(
                    [b'{"op":"window","window":"w1"}'],
                    [(socket.SOL_SOCKET, socket.SCM_RIGHTS, array.array("i", [fd]))],
                )
            finally:
                os.close(fd)
            assert receive(local)["ok"] is False
            assert status()[0]["windows"] == 0
            spec, alias = publish(provider, status, "send_file")
            assert (
                call(wire, op="request_gate", realm="windows", offer=alias)["status"]
                == "pending_physical"
            )
            prompt = receive(channels["gate"])
            wire.close()
            assert receive(channels["gate"]) == {
                "op": "cancel",
                "digest": prompt["digest"],
            }
            send(
                channels["gate"], op="decision", approved=True, digest=prompt["digest"]
            )
            quiet(provider)
            if args.idle_freeze:
                local.settimeout(35)
                freeze = receive(local)
                assert freeze["op"] == "schedule" and freeze["state"] == "frozen"
                send(local, op="state", request=freeze["request"], state="frozen")
                observer = connect(stack, path)
                assert call(observer, op="hello", version=1, capabilities=["status"])[
                    "ok"
                ]
                wait_for(
                    lambda: call(observer, op="status")["realms"][0]["state"]
                    == "frozen"
                )
                assert not call(
                    observer, op="schedule", realm="windows", state="active"
                )["ok"]
        print(
            json.dumps(
                dict(
                    gate="host-wm-controller-fixture"
                    if fixture
                    else "isolated-receipt-transport",
                    protected_actions=len(ACTIONS),
                    unapproved_dispatch=0,
                    replay_dispatch=0,
                    state_acknowledged=True,
                    local_otp_once=True,
                    idle_freeze_observed=bool(args.idle_freeze and not fixture),
                )
            )
        )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--wm-fixture", type=Path)
    parser.add_argument("--idle-freeze", action="store_true")
    args = parser.parse_args()
    test(args, None)
    if args.wm_fixture:
        test(args, args.wm_fixture)


if __name__ == "__main__":
    main()
