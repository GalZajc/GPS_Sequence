#!/usr/bin/env python3
"""Preizkus premoščanja izgube signala: python test_path_network.py (na telefonu PathNetworkTest.kt)."""

import unittest

import numpy as np

from path_network import build_graph
from walk_store import M_PER_DEG, segment_starts


def track(legs, acc=4.0):
    """Sled iz odsekov (trajanje v s, vx, vy, ali je signal) z eno meritvijo na sekundo."""
    t, p, rows = 0, np.zeros(2), []
    for seconds, vx, vy, signal in legs:
        for _ in range(seconds):
            t, p = t + 1, p + [vx, vy]
            if signal:
                rows.append((t * 1000, 46 + p[1] / M_PER_DEG, 14 + p[0] / (M_PER_DEG * np.cos(np.radians(46))), acc, np.hypot(vx, vy)))
    return dict(zip(("t", "lat", "lon", "acc", "spd"), np.array(rows, dtype=float).T))


class Gaps(unittest.TestCase):
    def pieces(self, legs, acc=4.0):
        c = track(legs, acc)
        starts = segment_starts(c["t"], c["lat"], c["lon"], c["acc"])
        walks = [{k: v[a:b] for k, v in c.items()} for a, b in zip(starts, np.r_[starts[1:], len(c["t"])])]
        self.assertEqual(len(build_graph(walks, None)["edges"]), len(walks) if acc < 20 else 0)   # nenatančna hoja se ne riše
        return len(walks)

    def test_steady_movement_is_joined(self):
        self.assertEqual(self.pieces([(200, 1.4, 0, 1), (100, 1.4, 0, 0), (200, 1.4, 0, 1)]), 1)   # hoja
        self.assertEqual(self.pieces([(60, 30, 0, 1), (8, 30, 0, 0), (60, 30, 0, 1)], 11), 1)      # avto

    def test_unknown_route_stays_open(self):
        self.assertEqual(self.pieces([(200, 1.4, 0, 1), (100, 0, 1.4, 0), (200, -1.4, 0, 1)]), 2)  # obrat drugam
        self.assertEqual(self.pieces([(200, 1.4, 0, 1), (200, 1.4, 0, 0), (200, 1.4, 0, 1)]), 2)   # predolgo
        self.assertEqual(self.pieces([(200, 1.4, 0, 1), (60, 1.4, 0, 0), (200, 1.4, 0, 1)], 24), 2)  # nenatančno


if __name__ == "__main__":
    unittest.main()
