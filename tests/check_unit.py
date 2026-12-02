#!/usr/bin/python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Round-trip one disposable systemd user service through the production scheduling adapter."""
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import time
import uuid
import sys
from check_bus import call


def main():
    binary = Path(sys.argv[1]).resolve()
    wrapper = Path(__file__).resolve().parents[1] / "bin/xr-synapse-session"
    unit = "xr-synapse-check-" + uuid.uuid4().hex + ".service"
    properties = ["-p", "FreezerState", "--value"]

    def systemctl(*options):
        return subprocess.check_output(
            ["systemctl", "--user", *options, "--", unit], text=True
        ).strip()

    subprocess.run(
        [
            "systemd-run",
            "--user",
            "--collect",
            "--quiet",
            "--unit",
            unit,
            "--property=RuntimeMaxSec=45s",
            "/usr/bin/sleep",
            "40",
        ],
        check=True,
    )
    try:
        with tempfile.TemporaryDirectory(prefix="xrs-unit-") as tmp:
            path = Path(tmp) / "session/control.sock"
            env = dict(
                os.environ,
                XROS_SYNAPSE_SOCKET=str(path),
                XROS_SYNAPSE_EXECUTABLE=str(binary),
            )
            broker = subprocess.Popen(
                [
                    wrapper,
                    "--unit",
                    "windows",
                    unit,
                    "a" * 64,
                    "--",
                    "/usr/bin/sleep",
                    "35",
                ],
                env=env,
            )
            try:
                deadline = time.monotonic() + 15
                while (
                    not path.is_socket()
                    and broker.poll() is None
                    and time.monotonic() < deadline
                ):
                    time.sleep(0.01)
                with socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET) as client:
                    client.settimeout(3)
                    client.connect(str(path))
                    assert call(
                        client,
                        op="hello",
                        version=1,
                        capabilities=["status", "schedule"],
                    )["ok"]

                    def state():
                        return next(
                            r["state"]
                            for r in call(client, op="status")["realms"]
                            if r["realm"] == "windows"
                        )

                    def expect(value):
                        deadline = time.monotonic() + 6
                        while state() != value and time.monotonic() < deadline:
                            time.sleep(0.04)
                        assert state() == value

                    expect("active")
                    for wanted, freeze in [("frozen", "frozen"), ("active", "running")]:
                        assert (
                            call(client, op="schedule", realm="windows", state=wanted)[
                                "status"
                            ]
                            == "dispatched"
                        )
                        expect(wanted)
                        assert systemctl("show", *properties) == freeze
            finally:
                broker.terminate()
                broker.wait(timeout=5)
            assert not path.parent.exists()
        print(
            "actual user systemd unit froze and thawed through its enrolled realm; broker socket released"
        )
    finally:
        subprocess.run(["systemctl", "--user", "stop", "--", unit], check=True)


if __name__ == "__main__":
    main()
