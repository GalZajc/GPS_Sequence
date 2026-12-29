#!/usr/bin/env python3
"""
Sled hoje za svetlo modro črto: iz surovih meritev izlušči samo gibanje in ga rahlo zgladi.
Pravila in meje so ista kot na telefonu (PathNetwork.movingRuns in excursions ter LastWalk.smooth).
Točke med gibanjem se za vsako datoteko shranijo v desktop/.walk_cache, zato se ob novih meritvah
prebere le datoteka, ki se je spremenila. Surove meritve se samo berejo.
"""

import hashlib
import json
import os
import struct
import threading

import numpy as np

# --- Parametri (enaki kot v AppConfig.kt in PathNetwork.kt) ---
MAX_ACCURACY_M = 25.0
SMOOTH_S = 6.0                # polovična širina okna za glajenje
GAP_S = 10.0
JUMP_M = 60.0
MIN_NET_30S_M = 6.0
MIN_NET_60S_M = 12.0
MIN_TRIP_EXTENT_M = 45.0
MIN_TRIP_LENGTH_M = 60.0
MIN_SPEED_CONSISTENCY = 0.4
M_PER_DEG = 111_194.93
# Luknja, daljša od JUMP_M, se poveže, če se nadaljevanji gibanja z obeh strani srečata blizu njene sredine.
LINK_MAX_S = 120.0
LINK_MAX_M = 300.0
LINK_WINDOW_S = 20.0          # iz toliko sekund pred luknjo in po njej se oceni hitrost
LINK_MISS = 0.6               # največji zgrešek glede na dolžino luknje
LINK_ACCURACY = 0.5           # največja vsota natančnosti obeh robov glede na dolžino luknje
# Dom (kjer je telefon največ): znotraj kroga šum riše lažne sprehode, zato šteje šele dovolj dolg izlet.
HUB_CELL_M = 25.0
HUB_MIN_FIXES = 10_000
HUB_RADIUS_M = 50.0
HUB_ARRIVAL_M = 8.0
HUB_MIN_EXCURSION_M = 110.0
HUB_SHORT_EXCURSION_M = 250.0
HUB_SHORT_MAX_ACCURACY_M = 6.0
LAT_CELL = HUB_CELL_M / M_PER_DEG
LON_CELL = LAT_CELL / np.cos(np.radians(46.0))   # celice morajo biti v vseh datotekah iste

CACHE_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".walk_cache")
CACHE_VERSION = 2
COLUMNS = ("t", "lat", "lon", "alt", "acc", "spd")


def to_xy(lat, lon):
    kx = M_PER_DEG * np.cos(np.radians(lat[0]))
    return (lon - lon[0]) * kx, (lat - lat[0]) * M_PER_DEG


def moving_mask(t, lat, lon, spd):
    """Točke, pri katerih se telefon res premika. `t` je naraščajoč čas v sekundah."""
    mask = np.zeros(len(t), dtype=bool)
    if len(t) < 10:
        return mask
    x, y = to_xy(lat, lon)
    step = np.hypot(np.diff(x), np.diff(y))
    cuts = np.where((np.diff(t) > GAP_S) | (step > JUMP_M))[0] + 1
    for a, b in zip(np.r_[0, cuts], np.r_[cuts, len(t)]):
        if b - a < 10:
            continue
        rt, rx, ry = t[a:b], x[a:b], y[a:b]

        def net(w):
            p = np.searchsorted(rt, rt - w, side="left")
            q = np.searchsorted(rt, rt + w, side="right") - 1
            return np.maximum(np.hypot(rx[q] - rx, ry[q] - ry), np.hypot(rx - rx[p], ry - ry[p]))

        moving = np.where((net(30.0) >= MIN_NET_30S_M) & (net(60.0) >= MIN_NET_60S_M))[0]
        if not len(moving):
            continue
        for run in np.split(moving, np.where(np.diff(rt[moving]) > GAP_S)[0] + 1):
            i, end = run[0], run[-1] + 1
            sx, sy = rx[i:end], ry[i:end]
            length = step[a + i:a + end - 1].sum()
            by_speed = (spd[a + i + 1:a + end] * np.diff(rt[i:end])).sum()
            if (np.hypot(np.ptp(sx), np.ptp(sy)) >= MIN_TRIP_EXTENT_M and length >= MIN_TRIP_LENGTH_M
                    and by_speed >= MIN_SPEED_CONSISTENCY * length):
                mask[a + i:a + end] = True
    return mask


def bridgeable(t, x, y, acc, i):
    """Ali je bila med točkama i in i + 1 verjetno le izguba signala med enakomernim gibanjem (`t` v sekundah)."""
    dt, dx, dy = t[i + 1] - t[i], x[i + 1] - x[i], y[i + 1] - y[i]
    d = np.hypot(dx, dy)
    if dt > LINK_MAX_S or d > LINK_MAX_M or acc[i] + acc[i + 1] > LINK_ACCURACY * d:
        return False
    a = np.searchsorted(t, t[i] - LINK_WINDOW_S)
    b = np.searchsorted(t, t[i + 1] + LINK_WINDOW_S, side="right") - 1
    before, after = max(t[i] - t[a], 1.0), max(t[b] - t[i + 1], 1.0)
    # Od vsakega roba pol časa naprej oziroma nazaj z dotedanjo hitrostjo.
    miss_x = dx - ((x[i] - x[a]) / before + (x[b] - x[i + 1]) / after) * dt / 2
    miss_y = dy - ((y[i] - y[a]) / before + (y[b] - y[i + 1]) / after) * dt / 2
    return np.hypot(miss_x, miss_y) <= LINK_MISS * d


def segment_starts(t, lat, lon, acc):
    """Indeksi, kjer se sprehod začne znova: pri skoku, daljšem od JUMP_M, ki ga ni mogoče premostiti."""
    if not len(lat):
        return np.zeros(0, dtype=np.int64)
    x, y = to_xy(lat, lon)
    jumps = np.flatnonzero(np.hypot(np.diff(x), np.diff(y)) > JUMP_M)
    return np.array([0] + [i + 1 for i in jumps if not bridgeable(t / 1000, x, y, acc, i)], dtype=np.int64)


def find_hub(cells):
    """Središče najbolj obiskane celice ali None; `cells` so vrstice [celica_lat, celica_lon, število]."""
    if not len(cells):
        return None
    keys, group = np.unique(cells[:, :2], axis=0, return_inverse=True)
    counts = np.bincount(group.ravel(), cells[:, 2])
    best = np.argmax(counts)
    return ((keys[best] + 0.5) * [LAT_CELL, LON_CELL]) if counts[best] >= HUB_MIN_FIXES else None


def excursions(lat, lon, acc, starts, hub):
    """Odseki [začetek, konec), ki sežejo dovolj daleč od doma, z neposrednim odhodom in prihodom."""
    kx = M_PER_DEG * np.cos(np.radians(hub[0]))
    d = np.hypot((lat - hub[0]) * M_PER_DEG, (lon - hub[1]) * kx)
    out = []
    for a, b in zip(starts, np.r_[starts[1:], len(lat)]):
        away = np.flatnonzero(np.diff(np.r_[False, d[a:b] > HUB_RADIUS_M, False]))
        previous_end = a
        for k, (i, end) in enumerate(zip(a + away[0::2], a + away[1::2])):
            farthest = d[i:end].max()
            if farthest < HUB_SHORT_EXCURSION_M and not (
                    farthest >= HUB_MIN_EXCURSION_M and np.median(acc[i:end]) <= HUB_SHORT_MAX_ACCURACY_M):
                previous_end = end
                continue
            next_start = a + away[2 * k + 2] if 2 * k + 2 < len(away) else b
            # Do prve točke, ki je domu skoraj najbližje; tavanje pri domu se izpusti.
            before, after = d[previous_end:i][::-1], d[end:next_start]
            first = i - 1 - np.argmax(before <= before.min() + HUB_ARRIVAL_M) if len(before) else i
            last = end + np.argmax(after <= after.min() + HUB_ARRIVAL_M) + 1 if len(after) else end
            out.append((first, last))
            previous_end = end
    return out


def smooth(t, lat, lon, starts):
    """Trikotno uteženo povprečje v oknu +-SMOOTH_S; proti koncem odseka se okno oži, zato konca ostaneta točna."""
    n = len(t)
    seg = np.zeros(n, dtype=np.int64)
    seg[starts[1:]] = 1
    seg = np.cumsum(seg)
    s_lat, s_lon, total = lat.copy(), lon.copy(), np.ones(n)
    active = np.arange(n)
    k = 1
    while True:
        active = active[(active >= k) & (active + k < n)]
        a, b = active - k, active + k
        dt = np.maximum(t[active] - t[a], t[b] - t[active])
        keep = (seg[a] == seg[b]) & (dt < SMOOTH_S)
        active, a, b = active[keep], a[keep], b[keep]
        if not len(active):
            return s_lat / total, s_lon / total
        w = 1 - dt[keep] / SMOOTH_S
        s_lat[active] += w * (lat[a] + lat[b])
        s_lon[active] += w * (lon[a] + lon[b])
        total[active] += 2 * w
        k += 1


class WalkStore:
    """`parse` prebere datoteko meritev in vrne seznam veljavnih točk."""

    def __init__(self, parse):
        self.parse = parse
        self.lock = threading.Lock()
        self.files = {}     # pot: (podpis, podatki)
        self.packed = {}    # izbor datotek: (podpisi, odgovor)

    def _cache_path(self, path):
        return os.path.join(CACHE_DIR, hashlib.sha1(path.encode("utf-8")).hexdigest()[:16] + ".npz")

    def _file(self, path):
        st = os.stat(path)
        key = json.dumps([CACHE_VERSION, st.st_size, st.st_mtime_ns])
        if path in self.files and self.files[path][0] == key:
            return self.files[path]
        cached = self._cache_path(path)
        try:
            with np.load(cached, allow_pickle=False) as z:
                if str(z["key"]) == key:
                    self.files[path] = (key, {name: z[name] for name in z.files if name != "key"})
                    return self.files[path]
        except (OSError, ValueError, KeyError):
            pass
        data = self._extract(self.parse(path))
        os.makedirs(CACHE_DIR, exist_ok=True)
        part = cached + ".part"
        with open(part, "wb") as f:
            np.savez(f, key=np.array(key), **data)
        os.replace(part, cached)
        self.files[path] = (key, data)
        return self.files[path]

    @staticmethod
    def _extract(points):
        times = np.array([p["time_ms"] for p in points], dtype=np.float64)
        column = lambda name, missing: np.array(
            [missing if p.get(name) is None else p[name] for p in points], dtype=np.float64)
        c = {"t": times, "lat": column("lat", 0), "lon": column("lon", 0), "alt": column("alt", 0),
             "acc": column("acc", 0), "spd": column("spd", 0)}
        # Vsak trenutek šteje enkrat, slabe meritve pa bi črto le nazobčale.
        _, first = np.unique(times, return_index=True)
        first = first[c["acc"][first] <= MAX_ACCURACY_M]
        c = {k: v[first] for k, v in c.items()}
        cells, seen = np.unique(np.floor(np.column_stack([c["lat"] / LAT_CELL, c["lon"] / LON_CELL])),
                                axis=0, return_counts=True)
        mask = moving_mask(c["t"] / 1000, c["lat"], c["lon"], c["spd"])
        span = [times.min(), times.max()] if len(times) else [0, 0]
        return {**{k: v[mask] for k, v in c.items()}, "span": np.array(span),
                "cells": np.column_stack([cells, seen]), "count": np.array(len(np.unique(times)))}

    def spans(self, paths):
        """Časovni razpon vsake datoteke, da se za izvoz ne berejo vse."""
        with self.lock:
            return [tuple(self._file(p)[1]["span"]) for p in paths]

    def response(self, paths):
        """
        Dvojiški odgovor: dolžina glave (uint32), glava JSON, nato stolpci
        t (float64), surova in zglajena lat ter lon (int32, 1e-7 stopinje), alt, acc, spd (float32).
        """
        with self.lock:
            loaded = [self._file(p) for p in paths]
            key = json.dumps([list(paths), [k for k, _ in loaded]])
            name = "|".join(paths)
            if name not in self.packed or self.packed[name][0] != key:
                self.packed = {name: (key, self._pack([d for _, d in loaded]))}
            return self.packed[name][1]

    def walks(self, paths):
        """Sprehodi po času kot slovarji stolpcev COLUMNS in dom kot (lat, lon) ali None; vhod za path_network.py."""
        with self.lock:
            files = [self._file(p)[1] for p in paths]
        c, starts, hub = self._walks(files)
        return [{k: v[a:b] for k, v in c.items()} for a, b in zip(starts, np.r_[starts[1:], len(c["t"])])], hub

    @staticmethod
    def _walks(files):
        """Združene točke gibanja brez šuma okrog doma, začetki sprehodov in dom."""
        files = [d for d in files if d["count"] > 0]
        c = {k: np.concatenate([d[k] for d in files] or [np.zeros(0)]) for k in COLUMNS}
        _, order = np.unique(c["t"], return_index=True)
        c = {k: v[order] for k, v in c.items()}
        starts = segment_starts(c["t"], c["lat"], c["lon"], c["acc"])
        hub = find_hub(np.concatenate([d["cells"] for d in files])) if files else None
        if hub is not None and len(order):
            parts = [part for part in excursions(c["lat"], c["lon"], c["acc"], starts, hub) if part[1] - part[0] > 1]
            c = {k: np.concatenate([v[a:b] for a, b in parts] or [v[:0]]) for k, v in c.items()}
            starts = np.cumsum([0] + [b - a for a, b in parts])[:-1]
        return c, np.asarray(starts, dtype=np.int64), hub

    @staticmethod
    def _pack(files):
        c, starts, _ = WalkStore._walks(files)
        s_lat, s_lon = smooth(c["t"] / 1000, c["lat"], c["lon"], starts)
        header = json.dumps({
            "n": len(c["t"]),
            "total": int(sum(d["count"] for d in files)),
            "t_min": min((d["span"][0] for d in files), default=0),
            "t_max": max((d["span"][1] for d in files), default=0),
            "starts": starts.tolist(),
        }).encode()
        header += b" " * (-(len(header) + 4) % 8)   # stolpci float64 morajo biti poravnani
        degrees = [np.round(v * 1e7).astype("<i4").tobytes() for v in (c["lat"], c["lon"], s_lat, s_lon)]
        rest = [c[k].astype("<f4").tobytes() for k in ("alt", "acc", "spd")]
        return b"".join([struct.pack("<I", len(header)), header, c["t"].astype("<f8").tobytes(), *degrees, *rest])
