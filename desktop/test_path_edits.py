#!/usr/bin/env python3
"""
Testi popravkov poti: python test_path_edits.py
Primeri so v android/app/src/test/resources/path_edits_cases.json in jih preverja tudi telefon (PathEditsTest.kt).
Koordinate v primerih so metri proti vzhodu in severu od izhodišča.
"""

import json
import math
import os
import unittest

from path_edits import M_PER_DEG, active, apply_edits, validate

HERE = os.path.dirname(os.path.abspath(__file__))
CASES = os.path.join(HERE, "..", "android", "app", "src", "test", "resources", "path_edits_cases.json")
LAT0, LON0 = 46.0, 14.0
KX = M_PER_DEG * math.cos(math.radians(LAT0))


def latlon(p):
    return [LAT0 + p[1] / M_PER_DEG, LON0 + p[0] / KX]


def dense(line, step=3.5):
    out = [line[0]]
    for a, b in zip(line, line[1:]):
        n = max(int(math.dist(a, b) / step), 1)
        out += [[a[0] + (b[0] - a[0]) * i / n, a[1] + (b[1] - a[1]) * i / n] for i in range(1, n + 1)]
    return out


def build(case):
    vertices = [dict(zip(("lat", "lon"), latlon(p)), id=i, type="") for i, p in enumerate(case["vertices"])]
    edges = [{"u": e["u"], "v": e["v"], "coords": [latlon(p) for p in dense(e["line"])],
              "speed": e.get("speed")} for e in case["edges"]]
    ops = []
    for i, op in enumerate(case["ops"]):
        op = {"id": str(i), "t": i, **op}
        if "line" in op:
            op["line"] = [latlon(p) for p in op["line"]]
        if "at" in op:
            op["lat"], op["lon"] = latlon(op.pop("at"))
        assert validate(op), op
        ops.append(op)
    roads = [[latlon(p) for p in r] for r in case.get("roads", [])]
    return apply_edits({"vertices": vertices, "edges": edges}, ops, roads)


class SharedCases(unittest.TestCase):
    def test_cases(self):
        with open(CASES, encoding="utf-8") as f:
            cases = json.load(f)
        for case in cases:
            with self.subTest(case["name"]):
                g, want = build(case), case["expect"]
                edges = sorted([e["color"] + ("-" if e["dashed"] else ""), round(e["length_m"])] for e in g["edges"])
                wanted = sorted(want["edges"])
                self.assertEqual([e[0] for e in edges], [e[0] for e in wanted], edges)
                for got, exp in zip(edges, wanted):
                    self.assertAlmostEqual(got[1], exp[1], delta=5, msg=str(edges))
                shown = [v for v in g["vertices"] if v["type"] != "joint" or v["open"] or v["kept"]]
                for kind in ("junction", "terminal"):
                    self.assertEqual(sum(v["type"] == kind for v in shown), want[kind], (kind, g["vertices"]))
                self.assertEqual(sum(v["open"] for v in shown), want.get("open", 0))
                self.assertEqual(sum(v["kept"] and not v["open"] for v in shown), want.get("kept", 0))


class Rules(unittest.TestCase):
    base = {"vertices": [[0, 0], [100, 0], [400, 0], [100, 50]], "edges": [
        {"u": 0, "v": 1, "line": [[0, 0], [100, 0]], "speed": 2.0},
        {"u": 1, "v": 2, "line": [[100, 0], [400, 0]], "speed": 10.0},
        {"u": 3, "v": 1, "line": [[100, 50], [100, 0]]}]}

    def test_merge_averages_speed(self):
        g = build({**self.base, "ops": [{"op": "erase", "line": [[100, 50], [100, 0]], "ends": ["v", "v"]}]})
        self.assertEqual([e["speed"] for e in g["edges"]], [8.0])

    def test_split_keeps_speed(self):
        g = build({**self.base, "ops": [{"op": "erase", "line": [[40, 0], [60, 0]], "ends": ["e", "e"]}]})
        self.assertEqual(sorted(e["speed"] for e in g["edges"] if e["speed"]), [2.0, 2.0, 10.0])

    def test_only_driven_path_is_car_road(self):
        g = build({**self.base, "ops": [], "roads": [[[-50, 0], [450, 0]]]})
        self.assertEqual({(e["speed"], e["color"]) for e in g["edges"]}, {(2.0, "blue"), (10.0, "gray"), (None, "blue")})

    def test_undo_and_redo(self):
        ops = [{"id": "a", "t": 1, "op": "erase"}, {"id": "b", "t": 2, "op": "undo", "target": "a"},
               {"id": "c", "t": 3, "op": "undo", "target": "b"}]
        self.assertEqual([o["id"] for o in active(ops[:2])], [])
        self.assertEqual([o["id"] for o in active(ops)], ["a"])

    def test_validation(self):
        good = {"id": "a", "t": 1, "op": "draw", "line": [[46, 14], [46, 14.1]], "ends": ["v", ""], "color": "red"}
        self.assertTrue(validate(good))
        for bad in ({"color": "pink"}, {"line": [[46, 14]]}, {"line": [[46, "x"], [1, 2]]}, {"ends": ["x", ""]}, {"id": 3}):
            self.assertFalse(validate({**good, **bad}), bad)


if __name__ == "__main__":
    unittest.main()
