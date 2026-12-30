#!/usr/bin/env python3
"""
Ročni popravki poti (barve, brisanje, risanje, radirka, neraziskana križišča).

Popravki so dnevnik posegov, ki se ob vsakem prikazu znova uporabijo na izračunanem grafu. Surovih
meritev nikoli ne spreminjajo. Vsak poseg je zapisan s koordinatami in ne s številko povezave, zato
velja tudi potem, ko novi sprehodi graf spremenijo, in enako na telefonu, ki poti računa sam.
Ista pravila izvaja android/.../map/PathEdits.kt; obe izvedbi preverja skupna datoteka
android/app/src/test/resources/path_edits_cases.json.

Posegi (polja: id, t, op ...):
  style  line, ends, color, dashed   pobarva pot
  erase  line, ends                  izbriše pot ali njen del
  draw   line, ends, color, dashed   ročno dorisana pot
  track  line, color, dashed         na telefonu posnet segment: pobarva ga, manjkajoče dele doda
  vertex lat, lon, state             'open' = tu so še neraziskane poti, 'done' = ni jih več,
                                     'node' = navadno vozlišče sredi poti, 'remove' = izbriše ga
  undo   target                      razveljavi poseg (tudi drug undo)
"ends" pove, kje se je črta začela in končala: "v" vozlišče, "e" sredina poti, "" prosto.
"""

import json
import math
import os

import numpy as np

# --- Parametri (enaki kot v PathEdits.kt) ---
STEP_M = 3.0             # korak vzorčenja pri primerjanju črt
MATCH_M = 15.0           # največji odmik popravka od poti
MIN_ALIGNMENT = 0.6      # najmanjši |cos| kota med popravkom in potjo
MIN_RUN_M = 12.0         # krajši deli ujemanja so naključje (sosednja pot ob križišču)
SNAP_VERTEX_M = 25.0     # konec, ki je bil na vozlišču, se prilepi na vozlišče do te razdalje
SNAP_FREE_M = 3.0        # drug konec samo, če je tik ob njem
TRACK_SNAP_M = 15.0      # posneti segment se začne in konča manj natančno
ATTACH_FREE_M = 12.0     # posneti segment se ob koncu priključi na tako bližnjo pot
MIN_MISSING_M = 15.0     # manjkajoči del posnetega segmenta, ki se doriše
COVERED_M = 8.0          # dorisana pot, ki jo pozneje prehodiš, se ne podvoji
MARK_M = 20.0            # neraziskano križišče se prilepi na vozlišče ali pot do te razdalje
ROAD_MATCH_M = 12.0      # odmik od osi ceste samo za avtomobile
ROAD_ALIGNMENT = 0.9
ROAD_MIN_RUN_M = 40.0
ROAD_MIN_SPEED = 6.0     # m/s; kjer si hodil ali kolesaril, pot ni cesta samo za avtomobile
RESAMPLE_M = 3.5

COLORS = ("blue", "green", "yellow", "orange", "red", "danger", "gray")
NORMAL = ("blue", False)

M_PER_DEG = 111_194.93


class Edge:
    __slots__ = ("u", "v", "pts", "style", "speed", "manual", "changed", "base")

    def __init__(self, u, v, pts, style=NORMAL, speed=None, manual=False, changed=True, base=None):
        self.u, self.v, self.pts = u, v, pts
        self.style = style
        self.speed = speed      # povprečna hitrost v m/s; None pri ročno dorisani poti
        self.manual = manual
        self.changed = changed
        self.base = base

    @property
    def cum(self):
        return np.insert(np.cumsum(np.hypot(*np.diff(self.pts, axis=0).T)), 0, 0.0)

    @property
    def length(self):
        return float(self.cum[-1])


def _sample(line, step=STEP_M):
    """Enakomerno vzorčena črta: točke, smeri in dolžina."""
    s = np.insert(np.cumsum(np.hypot(*np.diff(line, axis=0).T)), 0, 0.0)
    total = float(s[-1])
    if total < 1e-6:
        return line[:1], np.zeros((1, 2)), 0.0
    n = max(int(math.ceil(total / step)), 1) + 1
    grid = np.linspace(0, total, n)
    p = np.column_stack([np.interp(grid, s, line[:, 0]), np.interp(grid, s, line[:, 1])])
    a, b = np.maximum(np.arange(n) - 1, 0), np.minimum(np.arange(n) + 1, n - 1)
    d = p[b] - p[a]
    return p, d / np.maximum(np.hypot(d[:, 0], d[:, 1]), 1e-9)[:, None], total


def _project(p, pts):
    """Za vsako točko p najbližje mesto na lomljenki: (razdalja, dolžina od začetka, smer)."""
    a, d = pts[:-1], np.diff(pts, axis=0)
    l2 = np.maximum((d ** 2).sum(1), 1e-12)
    ap = p[:, None, :] - a[None]
    t = np.clip((ap * d[None]).sum(2) / l2, 0, 1)
    dist = np.hypot(ap[..., 0] - t * d[:, 0], ap[..., 1] - t * d[:, 1])
    k = dist.argmin(1)
    i = np.arange(len(p))
    seg = np.sqrt(l2)
    start = np.insert(np.cumsum(seg), 0, 0.0)
    return dist[i, k], start[k] + t[i, k] * seg[k], d[k] / seg[k][:, None]


def _cut(pts, cum, s0, s1):
    """Del lomljenke med dolžinama s0 in s1."""
    inner = pts[(cum > s0 + 1e-6) & (cum < s1 - 1e-6)]
    end = [[np.interp(s, cum, pts[:, 0]), np.interp(s, cum, pts[:, 1])] for s in (s0, s1)]
    return np.vstack([end[:1], inner, end[1:]])


class Network:
    def __init__(self, graph, origin=(0.0, 0.0)):
        """`origin` je izhodišče računanja v metrih, če graf še nima nobenega vozlišča."""
        vs = graph["vertices"]
        self.lat0, self.lon0 = (vs[0]["lat"], vs[0]["lon"]) if vs else origin
        self.kx = M_PER_DEG * math.cos(math.radians(self.lat0))
        self.pos, self.home, self.marked = {}, set(), set()
        self.kept = set()  # navadna vozlišča z dvema povezavama, ki jih je postavil uporabnik
        for v in vs:
            self.pos[v["id"]] = self.xy([[v["lat"], v["lon"]]])[0]
            if v.get("type") == "home":
                self.home.add(v["id"])
        self.edges = [
            Edge(e["u"], e["v"], self.xy(e["coords"]), (e.get("color", "blue"), bool(e.get("dashed"))),
                 e.get("speed"), changed=False, base=e)
            for e in graph["edges"] if len(e["coords"]) >= 2
        ]
        self.next_id = max(self.pos, default=-1) + 1

    def xy(self, coords):
        c = np.asarray(coords, dtype=float).reshape(-1, 2)
        return np.column_stack([(c[:, 1] - self.lon0) * self.kx, (c[:, 0] - self.lat0) * M_PER_DEG])

    def latlon(self, pts):
        return [[round(self.lat0 + y / M_PER_DEG, 6), round(self.lon0 + x / self.kx, 6)] for x, y in pts.tolist()]

    def add_vertex(self, p):
        self.pos[self.next_id] = np.asarray(p, dtype=float)
        self.next_id += 1
        return self.next_id - 1

    # --- Osnovne operacije ---

    def split(self, edge, s):
        """Razdeli povezavo na dolžini s; vrne vozlišče in oba dela (None, če je s na koncu)."""
        cum = edge.cum
        total = cum[-1]
        if s <= 1.0:
            return edge.u, None, edge
        if s >= total - 1.0:
            return edge.v, edge, None
        left, right = _cut(edge.pts, cum, 0, s), _cut(edge.pts, cum, s, total)
        node = self.add_vertex(left[-1])
        a = Edge(edge.u, node, left, edge.style, edge.speed, edge.manual)
        b = Edge(node, edge.v, right, edge.style, edge.speed, edge.manual)
        k = self.edges.index(edge)
        self.edges[k:k + 1] = [a, b]
        return node, a, b

    def isolate(self, edge, s0, s1):
        """Izreže del [s0, s1] v svojo povezavo; vrne del pred njim (ali None) in izrezani del."""
        _, before, rest = self.split(edge, s0)
        if rest is None:
            return before, None
        return before, self.split(rest, s1 - (s0 if before else 0.0))[1]

    def near_edges(self, lo, hi, margin):
        for e in self.edges:
            if (e.pts.min(0) <= hi + margin).all() and (e.pts.max(0) >= lo - margin).all():
                yield e

    def match(self, line, radius=MATCH_M, alignment=MIN_ALIGNMENT, min_run=MIN_RUN_M):
        """
        Poveže črto z najbližjimi potmi v podobni smeri. Vrne vzorce črte in odseke ujemanja
        [povezava, s ob začetku, s ob koncu, prvi vzorec, zadnji vzorec] v vrstnem redu črte.
        """
        p, d, total = _sample(line)
        best = np.full(len(p), radius)
        owner = np.full(len(p), -1)
        at = np.zeros(len(p))
        found = list(self.near_edges(p.min(0), p.max(0), radius))
        for k, e in enumerate(found):
            dist, s, direction = _project(p, e.pts)
            ok = dist < best
            if total >= 2 * STEP_M:
                ok &= np.abs((direction * d).sum(1)) >= alignment
            best[ok], owner[ok], at[ok] = dist[ok], k, s[ok]
        runs = []
        for i in np.flatnonzero(owner >= 0):
            last = runs[-1] if runs else None
            if last and last[0] == owner[i] and i - last[4] <= 3:
                last[2], last[4] = at[i], i
                last[5], last[6] = min(last[5], at[i]), max(last[6], at[i])
            else:
                runs.append([owner[i], at[i], at[i], i, i, at[i], at[i]])
        kept = []
        for k, s0, s1, i0, i1, lo, hi in runs:
            e, size = found[k], hi - lo
            if size >= min_run or size >= 0.5 * e.length or size >= 0.5 * total > 0:
                a, b = (lo, hi) if s1 >= s0 else (hi, lo)
                kept.append([e, a, b, int(i0), int(i1)])
        return p, kept

    def pieces(self, runs, n, ends, free_snap=SNAP_FREE_M):
        """Odseke ujemanja razreže v samostojne povezave; konci na vozliščih se prilepijo nanje."""
        by_edge = {}
        for e, a, b, i0, i1 in runs:
            # Znotraj črte se odsek konča tam, kjer pot preide v drugo, torej na vozlišču.
            snap_a = SNAP_VERTEX_M if i0 > 2 or ends[0] == "v" else free_snap
            snap_b = SNAP_VERTEX_M if i1 < n - 3 or ends[1] == "v" else free_snap
            lo, hi, snap_lo, snap_hi = (a, b, snap_a, snap_b) if a <= b else (b, a, snap_b, snap_a)
            total = e.length
            if lo <= min(snap_lo, total / 2):
                lo = 0.0
            if hi >= total - min(snap_hi, total / 2):
                hi = total
            by_edge.setdefault(id(e), (e, []))[1].append((lo, hi))
        out = []
        for e, spans in by_edge.values():
            spans.sort()
            merged = [list(spans[0])]
            for lo, hi in spans[1:]:
                if lo <= merged[-1][1] + 2 * STEP_M:
                    merged[-1][1] = max(merged[-1][1], hi)
                else:
                    merged.append([lo, hi])
            for lo, hi in reversed(merged):  # od konca, da začetni del ostane ista povezava
                e, piece = self.isolate(e, lo, hi)
                if piece is not None:
                    out.append(piece)
        return out

    def nearest_vertex(self, p, radius):
        best = min(self.pos, key=lambda i: math.dist(self.pos[i], p), default=None)
        return best if best is not None and math.dist(self.pos[best], p) <= radius else None

    def attach(self, p, kind, radius):
        """Vozlišče, na katero se priključi konec črte; po potrebi razdeli pot ali doda prosto vozlišče."""
        if kind == "v":
            node = self.nearest_vertex(p, radius)
            if node is not None:
                return node
        if kind:
            p2 = np.asarray(p, dtype=float)[None]
            best = None
            for e in self.near_edges(p2[0], p2[0], radius):
                dist, s, _ = _project(p2, e.pts)
                if dist[0] <= radius and (best is None or dist[0] < best[0]):
                    best = (float(dist[0]), e, float(s[0]))
            if best:
                _, e, s = best
                total = e.length
                if s <= min(4.0, total / 2):
                    return e.u
                if s >= total - min(4.0, total / 2):
                    return e.v
                return self.split(e, s)[0]
        node = self.nearest_vertex(p, 1.0)
        return node if node is not None else self.add_vertex(p)

    def add_line(self, line, ends, radius, style):
        """Doda pot: konca priključi, kjer seka druge poti, pa naredi križišča."""
        u = self.attach(line[0], ends[0], radius[0])
        v = self.attach(line[-1], ends[1], radius[1])
        s = np.insert(np.cumsum(np.hypot(*np.diff(line, axis=0).T)), 0, 0.0)
        f = (s / max(s[-1], 1e-9))[:, None]
        line = line + (1 - f) * (self.pos[u] - line[0]) + f * (self.pos[v] - line[-1])
        cum = np.insert(np.cumsum(np.hypot(*np.diff(line, axis=0).T)), 0, 0.0)
        total = cum[-1]
        if total < 1.0:
            return
        cuts = [(0.0, u)]
        for at in self.crossings(line, cum):
            if 4.0 < at < total - 4.0 and at - cuts[-1][0] > 4.0:
                here = np.array([np.interp(at, cum, line[:, 0]), np.interp(at, cum, line[:, 1])])
                cuts.append((at, self.attach(here, "e", 1.0)))
        cuts.append((total, v))
        for (a, na), (b, nb) in zip(cuts, cuts[1:]):
            part = _cut(line, cum, a, b)
            part[0], part[-1] = self.pos[na], self.pos[nb]
            self.edges.append(Edge(na, nb, part, style, manual=True))

    def crossings(self, line, cum):
        out = []
        p, r = line[:-1], np.diff(line, axis=0)
        for e in self.near_edges(line.min(0), line.max(0), 0.0):
            q, w = e.pts[:-1], np.diff(e.pts, axis=0)
            den = r[:, None, 0] * w[None, :, 1] - r[:, None, 1] * w[None, :, 0]
            dq = q[None] - p[:, None]
            with np.errstate(divide="ignore", invalid="ignore"):
                t = (dq[..., 0] * w[None, :, 1] - dq[..., 1] * w[None, :, 0]) / den
                k = (dq[..., 0] * r[:, None, 1] - dq[..., 1] * r[:, None, 0]) / den
            for i, j in zip(*np.nonzero((np.abs(den) > 1e-9) & (t >= 0) & (t <= 1) & (k >= 0) & (k <= 1))):
                out.append(float(cum[i] + t[i, j] * math.hypot(*r[i])))
        return sorted(out)

    # --- Posegi ---

    def apply(self, op):
        kind = op["op"]
        if kind == "vertex":
            self.mark(self.xy([[op["lat"], op["lon"]]])[0], op["state"])
            return
        line = self.xy(op["line"])
        if len(line) < 2:
            return
        ends = op.get("ends") or ["", ""]
        style = (op.get("color", "blue"), bool(op.get("dashed")))
        if kind == "track":
            self.track(line, style)
            return
        if kind == "draw":
            p, runs = self.match(line, COVERED_M)
            if sum(i1 - i0 + 1 for *_, i0, i1 in runs) < 0.9 * len(p):
                self.add_line(line, ends, [SNAP_VERTEX_M if k else 0.0 for k in ends], style)
                return
        else:
            p, runs = self.match(line)
        for e in self.pieces(runs, len(p), ends):
            if kind == "erase":
                self.edges.remove(e)
            else:
                e.style = style

    def track(self, line, style):
        p, runs = self.match(line)
        covered = np.zeros(len(p), dtype=bool)
        for *_, i0, i1 in runs:
            covered[i0:i1 + 1] = True
        for e in self.pieces(runs, len(p), ["", ""], TRACK_SNAP_M):
            e.style = style
        i = 0
        while i < len(p):
            if covered[i]:
                i += 1
                continue
            j = i
            while j + 1 < len(p) and not covered[j + 1]:
                j += 1
            part = p[max(i - 1, 0):j + 2]
            inner = (i > 0, j < len(p) - 1)
            if len(part) >= 2 and np.hypot(*np.diff(part, axis=0).T).sum() >= MIN_MISSING_M:
                self.add_line(part, ["v" if k else "e" for k in inner],
                              [SNAP_VERTEX_M if k else ATTACH_FREE_M for k in inner], style)
            i = j + 1

    def mark(self, p, state):
        if state == "open":
            self.marked.add(self.attach(p, "v", MARK_M))
            return
        if state == "node":
            node = self.attach(p, "e", MARK_M)
            if len(self.incident(node)) == 2:
                self.kept.add(node)
            return
        if state == "remove":
            self.simplify()  # pot naj se združi v celoti, tudi prek mest, kjer je bil izbrisan odcep
        among = self.marked if state == "done" else \
            [i for i in self.pos if i not in self.home and self.is_joint(self.incident(i))]
        near = [i for i in among if math.dist(self.pos[i], p) <= SNAP_VERTEX_M]
        if not near:
            return
        node = min(near, key=lambda i: math.dist(self.pos[i], p))
        self.marked.discard(node)
        if state == "done":
            if len(self.incident(node)) == 2:
                self.kept.add(node)
        else:
            self.kept.discard(node)
            a, b = self.incident(node)
            self.join(node, a, b, max(a, b, key=lambda e: e.length).style)

    def roads(self, roads):
        """Ceste samo za avtomobile pobarva sivo, razen kjer hitrost kaže, da si hodil ali kolesaril."""
        if not self.edges:
            return
        pts = np.vstack([e.pts for e in self.edges])
        lo, hi = pts.min(0) - 50, pts.max(0) + 50
        near = Network.__new__(Network)
        near.edges = []
        for road in roads:
            r = self.xy(road)
            if (r.min(0) <= hi).all() and (r.max(0) >= lo).all():
                near.edges.append(Edge(-1, -1, r))
        if not near.edges:
            return
        for e in list(self.edges):
            if e.speed is not None and e.speed < ROAD_MIN_SPEED:
                continue
            p, runs = near.match(e.pts, ROAD_MATCH_M, ROAD_ALIGNMENT, 0.0)
            on = np.zeros(len(p), dtype=bool)
            for *_, i0, i1 in runs:
                on[i0:i1 + 1] = True
            step = e.length / max(len(p) - 1, 1)
            spans, i = [], 0
            while i < len(p):
                j = i
                while j + 1 < len(p) and on[j + 1] == on[i]:
                    j += 1
                # Kratke vrzeli (nadvoz, odmik GPS-a) ceste ne prekinejo.
                if on[i]:
                    if spans and (i - spans[-1][1]) * step < ROAD_MIN_RUN_M:
                        spans[-1][1] = j
                    else:
                        spans.append([i, j])
                i = j + 1
            total = e.length
            for i0, i1 in reversed(spans):
                a, b = i0 * step, i1 * step
                a = 0.0 if a < SNAP_VERTEX_M else a
                b = total if b > total - SNAP_VERTEX_M else b
                if b - a < min(ROAD_MIN_RUN_M, 0.8 * total):
                    continue
                e, piece = self.isolate(e, a, b)
                if piece is not None:
                    piece.style = ("gray", False)

    # --- Čiščenje in izpis ---

    def incident(self, i):
        return [e for e in self.edges for end in (e.u, e.v) if end == i]

    @staticmethod
    def is_joint(inc):
        return len(inc) == 2 and inc[0] is not inc[1]

    def join(self, i, a, b, style):
        """Povezavi, ki se stikata v vozlišču i, združi v eno in vozlišče odstrani."""
        if a.v != i:
            self.flip(a)
        if b.u != i:
            self.flip(b)
        known = [(e.speed, e.length) for e in (a, b) if e.speed is not None]
        speed = sum(v * w for v, w in known) / max(sum(w for _, w in known), 1e-9) if known else None
        joined = Edge(a.u, b.v, np.vstack([a.pts, b.pts[1:]]), style, speed, a.manual and b.manual)
        self.edges[self.edges.index(a)] = joined
        self.edges.remove(b)
        del self.pos[i]
        return joined

    def simplify(self):
        """Odstrani osamljena vozlišča in združi poti, med katerima križišča ni več."""
        at = {}
        for e in self.edges:
            at.setdefault(e.u, []).append(e)
            at.setdefault(e.v, []).append(e)
        for i in list(self.pos):
            inc = at.get(i, [])
            if i in self.marked:
                continue
            if not inc:
                if i not in self.home:
                    del self.pos[i]
                continue
            if not self.is_joint(inc) or i in self.home or i in self.kept:
                continue
            a, b = inc
            if a.style != b.style:
                continue
            joined = self.join(i, a, b, a.style)
            for node, old in ((a.u, a), (b.v, b)):
                k = next(k for k, x in enumerate(at[node]) if x is old)
                at[node][k] = joined

    def keep_borders(self):
        """Meja ročno določenih barv je vidno vozlišče; samodejna siva cesta ga ne naredi."""
        for i in self.pos:
            inc = self.incident(i)
            if self.is_joint(inc) and inc[0].style != inc[1].style and "gray" not in (inc[0].style[0], inc[1].style[0]):
                self.kept.add(i)

    @staticmethod
    def flip(e):
        e.u, e.v, e.pts, e.changed = e.v, e.u, e.pts[::-1], True

    def to_graph(self, graph):
        degree = {}
        for e in self.edges:
            degree[e.u] = degree.get(e.u, 0) + 1
            degree[e.v] = degree.get(e.v, 0) + 1
        vertices = []
        for i, p in self.pos.items():
            d = degree.get(i, 0)
            (lat, lon), = self.latlon(p[None])
            kind = "home" if i in self.home else "terminal" if d == 1 else "joint" if d == 2 else "junction"
            vertices.append({"id": i, "lat": lat, "lon": lon, "degree": d, "type": kind,
                             "open": i in self.marked, "kept": d == 2 and i in self.kept})
        edges = []
        for k, e in enumerate(self.edges):
            if e.changed:
                n = max(int(round(e.length / RESAMPLE_M)), 1) + 1
                s, cum = np.linspace(0, e.length, n), e.cum
                pts = np.column_stack([np.interp(s, cum, e.pts[:, 0]), np.interp(s, cum, e.pts[:, 1])])
                coords, length = self.latlon(pts), round(e.length, 1)
            else:
                coords, length = e.base["coords"], e.base.get("length_m", round(e.length, 1))
            edges.append({"id": k, "u": e.u, "v": e.v, "length_m": length, "coords": coords,
                          "speed": None if e.speed is None else round(e.speed, 2),
                          "color": e.style[0], "dashed": e.style[1], "manual": e.manual})
        return {**graph, "vertices": vertices, "edges": edges}


def active(ops):
    """Posegi, ki niso razveljavljeni, po času. Undo lahko razveljavi tudi drug undo (ponovna uveljavitev)."""
    unique = {op["id"]: op for op in ops}
    ordered = sorted(unique.values(), key=lambda op: (op["t"], op["id"]))
    undone, out = set(), []
    for op in reversed(ordered):
        if op["id"] in undone:
            continue
        if op["op"] == "undo":
            undone.add(op["target"])
        else:
            out.append(op)
    return out[::-1]


def history(ops):
    """Poseg, ki ga razveljavi Ctrl+Z, in undo, ki ga razveljavi Ctrl+Y."""
    kept = active(ops)
    ids = {op["id"]: op for op in ops}
    undone_undos = {op["target"] for op in ops if op["op"] == "undo" and ids.get(op["target"], {}).get("op") == "undo"}
    undos = [op for op in ops if op["op"] == "undo" and op["id"] not in undone_undos
             and ids.get(op["target"], {}).get("op") not in ("undo", None)]
    last_edit = max((op["t"] for op in ops if op["op"] != "undo"), default=0)
    redo = max(undos, key=lambda op: op["t"], default=None)
    return {"undo": kept[-1]["id"] if kept else None,
            "redo": redo["id"] if redo and redo["t"] > last_edit else None}


def mark_roads(graph, roads):
    """Graf s sivimi cestami. Ta del je počasnejši in se ob popravkih ne spremeni, zato ga strežnik shrani."""
    net = Network(graph)
    net.roads(roads)
    return net.to_graph(graph)


def apply_edits(graph, ops, roads=()):
    current = active(ops)
    origin = next((op["line"][0] for op in current if op.get("line")), (0.0, 0.0))
    net = Network(mark_roads(graph, roads) if roads else graph, origin)
    for op in current:
        net.apply(op)
    net.simplify()
    net.keep_borders()
    return {**net.to_graph(graph), "history": history(ops)}


def validate(op):
    """Zavrne nepopoln poseg, preden pride v dnevnik."""
    number = lambda x: isinstance(x, (int, float)) and not isinstance(x, bool) and math.isfinite(x)
    point = lambda p: isinstance(p, (list, tuple)) and len(p) == 2 and all(map(number, p)) \
        and abs(p[0]) <= 90 and abs(p[1]) <= 180
    if not (isinstance(op, dict) and isinstance(op.get("id"), str) and 0 < len(op["id"]) <= 80 and number(op.get("t"))):
        return False
    kind = op.get("op")
    if kind == "undo":
        return isinstance(op.get("target"), str)
    if kind == "vertex":
        return op.get("state") in ("open", "done", "node", "remove") and point([op.get("lat"), op.get("lon")])
    if kind not in ("style", "erase", "draw", "track"):
        return False
    line, ends = op.get("line"), op.get("ends", ["", ""])
    return (isinstance(line, list) and len(line) >= 2 and all(map(point, line))
            and isinstance(ends, list) and len(ends) == 2 and all(k in ("v", "e", "") for k in ends)
            and (kind == "erase" or op.get("color") in COLORS and isinstance(op.get("dashed", False), bool)))


# --- Shranjevanje ---
# Računalnik piše samo v računalnik.jsonl, telefon (prek Apps Scripta) samo v telefon.jsonl, zato se
# zapisa ne moreta povoziti. Datoteki sta ločeni od mape gps_tracks s surovimi meritvami.
DESKTOP_FILE = "racunalnik.jsonl"
PHONE_FILE = "telefon.jsonl"


def read_ops(folder):
    ops = []
    for name in (DESKTOP_FILE, PHONE_FILE):
        try:
            with open(os.path.join(folder, name), encoding="utf-8") as f:
                for line in f:
                    try:
                        op = json.loads(line)
                    except ValueError:
                        continue
                    if validate(op):
                        ops.append(op)
        except FileNotFoundError:
            pass
    return ops


def append_ops(folder, ops):
    os.makedirs(folder, exist_ok=True)
    with open(os.path.join(folder, DESKTOP_FILE), "a", encoding="utf-8") as f:
        for op in ops:
            f.write(json.dumps(op, separators=(",", ":"), ensure_ascii=False) + "\n")
