#!/usr/bin/env python3
"""
Iz OpenStreetMap prenese ceste, po katerih ni dovoljeno ne hoditi ne kolesariti (avtoceste, hitre ceste
ipd.), in jih shrani v skupno/ceste_avtomobili.json. Uporabljata jih spletna stran in telefon.
Prepoved je ponekod vpisana le pri nekaterih odsekih iste ceste; kratke luknje med njimi se zapolnijo.
Zahteva vedno zajame vso Slovenijo z okolico, zato ne razkrije, kje se gibljete.
"""

import collections
import datetime
import heapq
import json
import math
import os
import urllib.parse
import urllib.request

# --- Parametri ---
BOX = "45.3,13.3,46.95,16.7"     # jug, zahod, sever, vzhod
SIMPLIFY_M = 1.0
MAX_HOLE_M = 350.0               # najdaljši neoznačeni del ceste med dvema odsekoma s prepovedjo
SERVER = "https://overpass-api.de/api/interpreter"
OUTPUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "skupno", "ceste_avtomobili.json")

QUERY = f"""[out:json][timeout:120];(
way["highway"~"^(motorway|motorway_link|trunk|trunk_link)$"]({BOX});
way["highway"]["motorroad"="yes"]({BOX});
way["highway"]["foot"="no"]["bicycle"="no"]({BOX}););out body geom;
way["highway"~"^(primary|secondary|tertiary)$"]["ref"]["foot"="no"]["bicycle"="no"]({BOX})->.banned;
way["highway"~"^(primary|secondary|tertiary)$"]["ref"](around.banned:{MAX_HOLE_M:.0f})({BOX});out body geom;"""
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


def walking_allowed(tags):
    return bool({tags.get("foot"), tags.get("bicycle")} & ALLOWED
                or any(k.startswith("sidewalk") and v in ("both", "left", "right", "yes") for k, v in tags.items()))


def distances(graph, start):
    """Dolžine do vozlišč, oddaljenih največ MAX_HOLE_M."""
    best, queue = {start: 0.0}, [(0.0, start)]
    while queue:
        d, a = heapq.heappop(queue)
        if d > best[a]:
            continue
        for b, length in graph[a].items():
            if d + length <= MAX_HOLE_M and d + length < best.get(b, math.inf):
                best[b] = d + length
                heapq.heappush(queue, (d + length, b))
    return best


def holes(ways, point):
    """Neoznačeni deli cest z isto številko, ki povezujejo dva odseka s prepovedjo, kot pari vozlišč."""
    by_ref = collections.defaultdict(list)
    for way in ways:
        if way["tags"].get("ref") and way["tags"]["highway"] in FAST:
            by_ref[way["tags"]["ref"]].append(way)
    out = set()
    for same in by_ref.values():
        graph, ends = collections.defaultdict(dict), set()
        for way in same:
            if cars_only(way["tags"]):
                ends |= {way["nodes"][0], way["nodes"][-1]}
            elif not walking_allowed(way["tags"]):
                for a, b in zip(way["nodes"], way["nodes"][1:]):
                    graph[a][b] = graph[b][a] = math.dist(point[a], point[b])
        far = {e: distances(graph, e) for e in ends if e in graph}
        for a, from_a in far.items():
            for b, from_b in far.items():
                if a == b or b not in from_a:
                    continue
                for u, d in from_a.items():
                    for v, length in graph[u].items():
                        # Vsak korak se mora približati drugemu odseku, sicer gre za stranski krak.
                        if from_b.get(v, math.inf) < from_b.get(u, math.inf) and d + length + from_b[v] <= MAX_HOLE_M:
                            out.add((min(u, v), max(u, v)))
    return out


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
    ways = {way["id"]: way for way in elements if way["type"] == "way" and way.get("geometry")}.values()
    point = {n: (g["lon"] * kx, g["lat"] * ky) for way in ways for n, g in zip(way["nodes"], way["geometry"])}
    missing = holes(ways, point)
    lines, kinds = [], collections.Counter()
    for way in ways:
        nodes = way["nodes"]
        if cars_only(way["tags"]):
            kinds[way["tags"]["highway"]] += 1
            lines.append(nodes)
            continue
        part = nodes[:1]
        for a, b in zip(nodes, nodes[1:]):
            if (min(a, b), max(a, b)) in missing:
                part.append(b)
                continue
            if len(part) > 1:
                lines.append(part)
            part = [b]
        if len(part) > 1:
            lines.append(part)
    roads = [[[round(y / ky, 5), round(x / kx, 5)] for x, y in simplify([point[n] for n in line])] for line in lines]
    with open(OUTPUT, "w", encoding="utf-8") as f:
        json.dump({"source": "© OpenStreetMap contributors, ODbL", "date": datetime.date.today().isoformat(),
                   "roads": roads}, f, separators=(",", ":"), ensure_ascii=False)
    print(f"Shranjenih cest: {len(roads)} {dict(kinds)}, zapolnjenih lukenj: "
          f"{sum(math.dist(point[a], point[b]) for a, b in missing) / 1000:.1f} km")


if __name__ == "__main__":
    main()
