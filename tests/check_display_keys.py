# SPDX-License-Identifier: GPL-3.0-or-later
"""Verify the key packets written to the owning scrcpy control connection."""
import runpy
import struct
import unittest
from pathlib import Path


control = runpy.run_path(str(Path(__file__).resolve().parents[1] / "bin/xr-synapse-android-host"))["control"]


class DisplayKeys(unittest.TestCase):
    def test_key_and_meta_on_both_edges(self):
        for down in (True, False):
            packet = control(dict(op="key", code=29, down=down, meta=0x1001), (960, 640))
            self.assertEqual(struct.unpack(">BBIII", packet), (0, int(not down), 29, 0, 0x1001))

    def test_rejects_invalid_meta_code_and_edge(self):
        for field, value in [("down", 1), ("code", True), ("code", 0), ("meta", -1), ("meta", 1 << 31)]:
            event = dict(op="key", code=21, down=True, meta=0)
            event[field] = value
            with self.assertRaises(ValueError):
                control(event, (960, 640))


if __name__ == "__main__":
    unittest.main()
