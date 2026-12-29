#!/usr/bin/env python3
"""
Mreža ustaljenih poti iz sledi hoje, po istem postopku in z istimi mejami kot na telefonu
(PathNetwork.kt in PathGraph.kt). Vsak sprehod se po vrsti zlije z obstoječo mrežo: kjer poteka ob že
znani poti, jo le rahlo popravi, drugod doda novo. Šum v mirovanju in okrog doma izloči walk_store.py.
"""

import math

import numpy as np

# --- Parametri (enaki kot v PathNetwork.kt in PathGraph.kt) ---
MAX_ACCURACY_M = 12.0
WALK_MAX_ACCURACY_M = 8.0   # pri hoji mora biti meritev natančnejša kot pri vožnji ...
WALK_MAX_SPEED = 3.0        # ... torej do te hitrosti v m/s
JUMP_M = 60.0
STEP_M = 6.0
MERGE_RADIUS_M = 16.0
MIN_ALIGNMENT = 0.6
MAX_NODE_WEIGHT = 30
MIN_SPUR_M = 40.0
HUB_RADIUS_M = 50.0
HUB_SPUR_M = 110.0          # do te dolžine se odstrani slepa pot, ki se konča ob domu: GPS je bil ob odhodu zamaknjen
SLIVER_SHORT_M = 70.0
SLIVER_LONG_M = 380.0
SLIVER_WIDTH_M = 12.0
MERGE_JUNCTIONS_M = 18.0
M_PER_DEG = 111_194.93
INTERVAL_GAP_S = 60.0       # daljši premor razdeli interval gibanja na časovnici


class PathNetwork:
    def __init__(self, lat0, lon0):
        self.lat0, self.lon0 = lat0, lon0
        self.kx = M_PER_DEG * math.cos(math.radians(lat0))
        self.x, self.y, self.weight, self.speed, self.links = [], [], [], [], []
        self.grid = {}

    @staticmethod
    def cell(x, y):
        return math.floor(x / MERGE_RADIUS_M), math.floor(y / MERGE_RADIUS_M)

    def add_node(self, x, y, speed):
        i = len(self.x)
        self.x.append(x)
        self.y.append(y)
        self.weight.append(1)
        self.speed.append(speed)
        self.links.append({})   # slovar ohrani vrstni red kot LinkedHashSet na telefonu
        self.grid.setdefault(self.cell(x, y), []).append(i)
        return i

    def move(self, i, x, y):
        old, new = self.cell(self.x[i], self.y[i]), self.cell(x, y)
        if old != new:
            self.grid[old].remove(i)
            self.grid.setdefault(new, []).append(i)
        self.x[i], self.y[i] = x, y

    def add_walk(self, lat, lon, acc, spd):
        """Doda sprehod. Daljše skoke v njem je walk_store.py že presodil kot premostljive, zato se povežejo naravnost."""
        x, y = (lon - self.lon0) * self.kx, (lat - self.lat0) * M_PER_DEG
        use = acc <= np.where(spd < WALK_MAX_SPEED, WALK_MAX_ACCURACY_M, MAX_ACCURACY_M)
        good = np.flatnonzero(use)
        if len(good) < 5:
            return
        # Kjer natančnih meritev ni dlje kot JUMP_M, luknjo zapolnijo manj natančne, da se pot ne prekine.
        for i in np.flatnonzero(np.hypot(np.diff(x[good]), np.diff(y[good])) > JUMP_M):
            use[good[i]:good[i + 1]] = True
        self._add_trip(x[use], y[use], spd[use])

    @staticmethod
    def _resample(x, y, spd):
        """Drseče povprečje 5 meritev in vzorčenje na korak STEP_M."""
        count = np.convolve(np.ones(len(x)), np.ones(5), "same")
        sx = (np.convolve(x, np.ones(5), "same") / count).tolist()
        sy = (np.convolve(y, np.ones(5), "same") / count).tolist()
        cx, cy = sx[0], sy[0]
        out = [(cx, cy, float(spd[0]))]
        for i in range(1, len(sx)):
            d = math.hypot(sx[i] - cx, sy[i] - cy)
            while d >= STEP_M:
                cx += (sx[i] - cx) * STEP_M / d
                cy += (sy[i] - cy) * STEP_M / d
                out.append((cx, cy, float(spd[i])))
                d = math.hypot(sx[i] - cx, sy[i] - cy)
        return out

    def _add_trip(self, x, y, spd):
        if len(x) < 5:
            return
        p = self._resample(x, y, spd)
        if len(p) < 5:
            return
        first_new = len(self.x)
        prev = -1
        for i, (px, py, v) in enumerate(p):
            a, b = p[max(0, i - 2)], p[min(len(p) - 1, i + 2)]
            tx, ty = b[0] - a[0], b[1] - a[1]
            length = math.hypot(tx, ty)
            if length < 1.0:
                continue
            tx, ty = tx / length, ty / length
            node = self._nearest(px, py, tx, ty, first_new)
            if node < 0:
                node = self.add_node(px, py, v)
            elif node < first_new:
                # Znana pot: premik samo prečno na smer hoje, da se vozlišča ne nabirajo skupaj.
                w = min(self.weight[node], MAX_NODE_WEIGHT)
                side = ((px - self.x[node]) * -ty + (py - self.y[node]) * tx) / (w + 1)
                self.move(node, self.x[node] - ty * side, self.y[node] + tx * side)
                self.speed[node] = (self.speed[node] * w + v) / (w + 1)
                self.weight[node] += 1
            if prev >= 0 and prev != node and not self._nearly_connected(prev, node):
                self.links[prev][node] = self.links[node][prev] = True
            prev = node

    def _nearest(self, x, y, tx, ty, first_new):
        best, best_d = -1, MERGE_RADIUS_M
        cx, cy = self.cell(x, y)
        newest = len(self.x) - 4
        for gx in (cx - 1, cx, cx + 1):
            for gy in (cy - 1, cy, cy + 1):
                for i in self.grid.get((gx, gy), ()):
                    d = math.hypot(self.x[i] - x, self.y[i] - y)
                    if d < best_d and not (i >= first_new and i > newest) and self._aligned(i, tx, ty):
                        best, best_d = i, d
        return best

    def _aligned(self, i, tx, ty):
        if not self.links[i]:
            return True
        for j in self.links[i]:
            dx, dy = self.x[j] - self.x[i], self.y[j] - self.y[i]
            length = math.hypot(dx, dy)
            if length < 0.5 or abs(dx * tx + dy * ty) / length >= MIN_ALIGNMENT:
                return True
        return False

    def _nearly_connected(self, a, b):
        """Ali sta vozlišči že povezani po kratki poti; s tem ni snopov vzporednih povezav."""
        X, Y = self.x, self.y
        limit = 2.0 * math.hypot(X[a] - X[b], Y[a] - Y[b]) + 2 * STEP_M
        dist, queue = {a: 0.0}, [a]
        for u in queue:
            for v in self.links[u]:
                d = dist[u] + math.hypot(X[u] - X[v], Y[u] - Y[v])
                if d > limit or d >= dist.get(v, math.inf):
                    continue
                if v == b:
                    return True
                dist[v] = d
                queue.append(v)
        return False

    def graph(self, hub=None):
        """Očiščena mreža križišč in poti; `hub` je dom kot (lat, lon)."""
        g = PathGraph()
        seen, vertex = set(), {}

        def vertex_of(i):
            if i not in vertex:
                vertex[i] = g.add_vertex(self.x[i], self.y[i])
            return vertex[i]

        for closed in (False, True):   # zaključeni krogi brez križišč pridejo na vrsto drugič
            for i, links in enumerate(self.links):
                if not closed and len(links) == 2:
                    continue
                for j in links:
                    if (min(i, j), max(i, j)) in seen:
                        continue
                    seen.add((min(i, j), max(i, j)))
                    c = [i, j]
                    while len(self.links[c[-1]]) == 2:
                        nxt = next((k for k in self.links[c[-1]] if k != c[-2]), None)
                        key = (min(c[-1], nxt), max(c[-1], nxt))
                        if key in seen:
                            break
                        seen.add(key)
                        c.append(nxt)
                    g.edges.append(Edge(vertex_of(c[0]), vertex_of(c[-1]),
                                        np.array([[self.x[k], self.y[k]] for k in c]),
                                        sum(self.weight[k] for k in c) / len(c), sum(self.speed[k] for k in c) / len(c)))
        if hub is not None and g.pos:
            h = np.array([(hub[1] - self.lon0) * self.kx, (hub[0] - self.lat0) * M_PER_DEG])
            near = min(g.pos, key=lambda i: math.dist(g.pos[i], h))
            if math.dist(g.pos[near], h) <= HUB_RADIUS_M:
                g.home.add(near)
        g.clean(MIN_SPUR_M)
        for e in g.edges:
            for _ in range(3):
                e.pts = np.vstack([e.pts[:1], (e.pts[:-2] + 2 * e.pts[1:-1] + e.pts[2:]) / 4, e.pts[-1:]])
        return g

    def latlon(self, pts):
        return [[round(self.lat0 + y / M_PER_DEG, 6), round(self.lon0 + x / self.kx, 6)] for x, y in np.asarray(pts).tolist()]


class Edge:
    __slots__ = ("u", "v", "pts", "weight", "speed")

    def __init__(self, u, v, pts, weight, speed):
        self.u, self.v, self.pts, self.weight, self.speed = u, v, pts, weight, speed

    @property
    def cum(self):
        return np.insert(np.cumsum(np.hypot(*np.diff(self.pts, axis=0).T)), 0, 0.0)

    @property
    def length(self):
        return float(np.hypot(*np.diff(self.pts, axis=0).T).sum())

    def reverse(self):
        self.u, self.v, self.pts = self.v, self.u, self.pts[::-1]


class PathGraph:
    def __init__(self):
        self.pos, self.edges, self.home, self.next_id = {}, [], set(), 0

    def add_vertex(self, x, y):
        self.pos[self.next_id] = np.array([x, y])
        self.next_id += 1
        return self.next_id - 1

    def degrees(self):
        deg = {}
        for e in self.edges:
            deg[e.u] = deg.get(e.u, 0) + 1
            deg[e.v] = deg.get(e.v, 0) + 1
        return deg

    def simplify(self):
        """Odstrani osamljena vozlišča in združi poti, med katerima križišča ni več."""
        at = {}
        for e in self.edges:
            at.setdefault(e.u, []).append(e)
            at.setdefault(e.v, []).append(e)
        for i in list(self.pos):
            inc = at.get(i, [])
            if not inc:
                if i not in self.home:
                    del self.pos[i]
                continue
            if len(inc) != 2 or inc[0] is inc[1] or i in self.home:
                continue
            a, b = inc
            if a.v != i:
                a.reverse()
            if b.u != i:
                b.reverse()
            la, lb = a.length, b.length
            f = la / max(la + lb, 1e-9)
            joined = Edge(a.u, b.v, np.vstack([a.pts, b.pts[1:]]),
                          f * a.weight + (1 - f) * b.weight, f * a.speed + (1 - f) * b.speed)
            self.edges[self.edges.index(a)] = joined
            self.edges.remove(b)
            del self.pos[i]
            for node, old in ((a.u, a), (b.v, b)):
                at[node][next(k for k, e in enumerate(at[node]) if e is old)] = joined

    def clean(self, min_spur):
        """Odstrani kratke slepe odcepe in dvojne črte iste poti, bližnja križišča pa združi."""
        self.simplify()
        while self._remove_spurs(min_spur) or self._remove_sliver() or self._merge_close():
            self.simplify()

    def _remove_spurs(self, min_spur):
        deg, before = self.degrees(), len(self.edges)

        def spur(e, end, other):
            if deg[end] != 1 or deg[other] <= 2 or end in self.home:
                return False
            by_home = any(math.dist(self.pos[end], self.pos[h]) <= HUB_RADIUS_M for h in self.home)
            return e.length < (HUB_SPUR_M if by_home else min_spur)

        self.edges = [e for e in self.edges if not (spur(e, e.u, e.v) or spur(e, e.v, e.u))]
        return len(self.edges) < before

    def _remove_sliver(self):
        groups = {}
        for e in self.edges:
            if e.u == e.v:
                if self._is_sliver(e):
                    self.edges.remove(e)
                    return True
            else:
                groups.setdefault((min(e.u, e.v), max(e.u, e.v)), []).append(e)
        for same in groups.values():
            for i in range(len(same)):
                for j in range(i):
                    if self._is_sliver(same[i], same[j]):
                        self.edges.remove(same[i] if same[i].weight < same[j].weight else same[j])
                        return True
        return False

    @staticmethod
    def _is_sliver(a, b=None):
        perimeter = a.length + (b.length if b else 0.0)
        if perimeter < SLIVER_SHORT_M:
            return True
        if perimeter >= SLIVER_LONG_M:
            return False
        p = a.pts if b is None else np.vstack([a.pts, b.pts[::-1] if b.v == a.v else b.pts])
        x, y = p.T
        area = abs((x * np.roll(y, -1) - np.roll(x, -1) * y).sum()) / 2
        return area / (perimeter / 2) < SLIVER_WIDTH_M

    def _merge_close(self):
        deg = self.degrees()
        junction = lambda i: deg[i] > 2 or i in self.home
        short = [e for e in self.edges if e.u != e.v and junction(e.u) and junction(e.v) and e.length <= MERGE_JUNCTIONS_M]
        if not short:
            return False
        e = min(short, key=lambda e: e.length)
        keep, drop = (e.v, e.u) if e.v in self.home else (e.u, e.v)
        if keep not in self.home:
            self.pos[keep] = (self.pos[keep] + self.pos[drop]) / 2
        self.edges.remove(e)
        for o in self.edges:
            if keep in (o.u, o.v) or drop in (o.u, o.v):
                o.u = keep if o.u == drop else o.u
                o.v = keep if o.v == drop else o.v
                self._stretch(o)
        del self.pos[drop]
        return True

    def _stretch(self, e):
        """Konca črte premakne na vozlišči, okolico pa mehko prilagodi."""
        c = e.cum
        reach = min(MERGE_JUNCTIONS_M, max(c[-1] / 2, 1e-6))
        a, b = self.pos[e.u], self.pos[e.v]
        fa = np.maximum(0, 1 - c / reach)[:, None]
        fb = np.maximum(0, 1 - (c[-1] - c) / reach)[:, None]
        p = e.pts + fa * (a - e.pts[0]) + fb * (b - e.pts[-1])
        p[0], p[-1] = a, b
        e.pts = p


def build_graph(walks, hub):
    """
    `walks` so sprehodi po času kot slovarji stolpcev t, lat, lon, acc, spd. Vrne
      vertices            [{id, lat, lon, degree, type}]
      edges               [{id, u, v, length_m, speed, coords: [[lat, lon], ...]}]
      movement_intervals  [{start, end}] v ms
    """
    out = {"vertices": [], "edges": [], "movement_intervals": []}
    for w in walks:
        for part in np.split(w["t"], np.flatnonzero(np.diff(w["t"]) > INTERVAL_GAP_S * 1000) + 1):
            out["movement_intervals"].append({"start": int(part[0]), "end": int(part[-1])})
    if not walks:
        return out
    net = PathNetwork(float(walks[0]["lat"][0]), float(walks[0]["lon"][0]))
    for w in walks:
        net.add_walk(w["lat"], w["lon"], w["acc"], w["spd"])
    g = net.graph(hub)
    deg = g.degrees()
    ids = {node: k for k, node in enumerate(g.pos)}
    for node, p in g.pos.items():
        (lat, lon), = net.latlon([p])
        d = deg.get(node, 0)
        kind = "home" if node in g.home else "terminal" if d == 1 else "junction"
        out["vertices"].append({"id": ids[node], "lat": lat, "lon": lon, "degree": d, "type": kind})
    for k, e in enumerate(g.edges):
        out["edges"].append({"id": k, "u": ids[e.u], "v": ids[e.v], "length_m": round(e.length, 1),
                             "speed": round(e.speed, 2), "coords": net.latlon(e.pts)})
    return out
