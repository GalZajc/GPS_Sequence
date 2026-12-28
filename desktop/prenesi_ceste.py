#!/usr/bin/env python3
"""
Iz OpenStreetMap prenese ceste, po katerih ni dovoljeno ne hoditi ne kolesariti (avtoceste, hitre ceste
ipd.), in jih shrani v skupno/ceste_avtomobili.json. Uporabljata jih spletna stran in telefon.
Zahteva vedno zajame vso Slovenijo z okolico, zato ne razkrije, kje se gibljete.
"""

import collections
import datetime
import json
import math
import os
import urllib.parse
import urllib.request

# --- Parametri ---
BOX = "45.3,13.3,46.95,16.7"     # jug, zahod, sever, vzhod
SIMPLIFY_M = 1.0
SERVER = "https://overpass-api.de/api/interpreter"
OUTPUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "skupno", "ceste_avtomobili.json")

QUERY = f"""[out:json][timeout:120];(
way["highway"~"^(motorway|motorway_link|trunk|trunk_link)$"]({BOX});
way["highway"]["motorroad"="yes"]({BOX});
way["highway"]["foot"="no"]["bicycle"="no"]({BOX}););out tags geom;"""
FAST = {"primary", "secondary", "tertiary", "unclassified", "residential",
        "primary_link", "secondary_link", "tertiary_link"}
ALLOWED = {"yes", "designated", "permissive"}


def cars_only(tags):
    kind, foot, bicycle = tags["highway"], tags.get("foot"), tags.get("bicycle")
    if kind in ("motorway", "motorway_link"):
        return True
    if kind in ("trunk", "trunk_link"):
        return tags.get("motorroad") == "yes" or not (
            {foot, bicycle} & ALLOWED or tags.get("sidewalk") in ("both", "left", "right"))
    return kind in FAST and (tags.get("motorroad") == "yes" or foot == "no" and bicycle == "no")


def simplify(p):
    """Douglas-Peucker v metrih."""
    keep, stack = {0, len(p) - 1}, [(0, len(p) - 1)]
    while stack:
        a, b = stack.pop()
        (ax, ay), (bx, by) = p[a], p[b]
        length, worst, index = math.hypot(bx - ax, by - ay), SIMPLIFY_M, None
        for i in range(a + 1, b):
            x, y = p[i]
            d = abs((bx - ax) * (ay - y) - (ax - x) * (by - ay)) / length if length else math.hypot(x - ax, y - ay)
            if d > worst:
                worst, index = d, i
        if index:
            keep.add(index)
            stack += [(a, index), (index, b)]
    return [p[i] for i in sorted(keep)]


def main():
    request = urllib.request.Request(SERVER, urllib.parse.urlencode({"data": QUERY}).encode(),
                                     {"User-Agent": "GpsSequence/1.0"})
    with urllib.request.urlopen(request, timeout=150) as response:
        elements = json.load(response)["elements"]
    ky, kx = 111_195.0, 111_195.0 * math.cos(math.radians(46.1))
    roads, kinds = [], collections.Counter()
    for way in elements:
        if way["type"] != "way" or not way.get("geometry") or not cars_only(way["tags"]):
            continue
        kinds[way["tags"]["highway"]] += 1
        line = simplify([(g["lon"] * kx, g["lat"] * ky) for g in way["geometry"]])
        roads.append([[round(y / ky, 5), round(x / kx, 5)] for x, y in line])
    with open(OUTPUT, "w", encoding="utf-8") as f:
        json.dump({"source": "© OpenStreetMap contributors, ODbL", "date": datetime.date.today().isoformat(),
                   "roads": roads}, f, separators=(",", ":"), ensure_ascii=False)
    print(f"Shranjenih cest: {len(roads)} {dict(kinds)}")


if __name__ == "__main__":
    main()
