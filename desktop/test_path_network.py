#!/usr/bin/env python3
"""Preizkus premoščanja izgube signala: python test_path_network.py (na telefonu PathNetworkTest.kt)."""

import unittest

import numpy as np

from path_network import build_graph
from walk_store import M_PER_DEG, dwell_cells, dwell_seconds, excursions, find_hub, segment_starts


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


class Home(unittest.TestCase):
    """Dom je kraj z največ časa, ne z največ meritvami, kjer koli na svetu."""

    def hub(self, stays):
        """Postanki kot (vzhod v m, trajanje v h, razmik meritev v s) okrog Sydneyja."""
        rnd, t, rows = np.random.default_rng(1), 0.0, []
        for east, hours, step in stays:
            for _ in range(int(hours * 3600 / step)):
                x, y = rnd.normal(0, 6, 2)
                rows.append((t, -33.87 + y / M_PER_DEG, 151.21 + (east + x) / (M_PER_DEG * np.cos(np.radians(33.87)))))
                t += step * 1000
        t, lat, lon = np.array(rows).T
        hub = find_hub(dwell_cells(lat, lon, dwell_seconds(t, lat, lon)))
        return None if hub is None else (hub[1] - 151.21) * M_PER_DEG * np.cos(np.radians(33.87))

    def test_longest_stay_wins_despite_gps_pauses(self):
        self.assertAlmostEqual(self.hub([(0, 10, 300), (5000, 5, 1), (0, 10, 300)]), 0, delta=6)
        self.assertAlmostEqual(self.hub([(0, 4, 1), (5000, 9, 1)]), 5000, delta=6)

    def test_unknown_until_enough_time(self):
        self.assertIsNone(self.hub([(0, 2, 1)]))

    def test_noise_near_home_is_not_part_of_the_walk(self):
        # Šum ob domu ure pred odhodom in zamaknjen začetek hoje ne smeta pustiti kraka ob domu.
        kx = M_PER_DEG * np.cos(np.radians(46))
        leg = lambda t0, p, q: [(t0 + i * 1000.0, *(np.array(p) + (np.array(q) - p) * i / 100)) for i in range(101)]
        noise = leg(0, (-45, 30), (45, 30))
        walk = leg(2e7, (0, 0), (150, 0)) + leg(2e7 + 101e3, (150, 0), (300, 0)) + leg(2e7 + 202e3, (300, 0), (450, 0))
        t, x, y = np.array(noise + walk).T
        c = {"t": t, "lat": 46 + y / M_PER_DEG, "lon": 14 + x / kx, "acc": np.full(len(t), 4.0), "spd": np.full(len(t), 1.5)}
        hub = np.array([46.0, 14.0])
        parts = excursions(c["t"], c["lat"], c["lon"], c["acc"], np.array([0]), hub)
        (first, last), = parts
        self.assertTrue(len(noise) <= first < len(noise) + 8 and last == len(t), parts)

        shifted = {**c, "lat": c["lat"] - np.where(t < 2e7 + 55e3, 30, 0) / M_PER_DEG}
        walks = [{k: v[len(noise):] for k, v in d.items()} for d in (c, c, shifted)]
        ends = [v for v in build_graph(walks, hub)["vertices"] if v["type"] == "terminal"]
        self.assertEqual(len(ends), 1)


if __name__ == "__main__":
    unittest.main()
