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
# Dom je kraj, kjer telefon preživi največ časa; zanj ni treba ničesar nastaviti. Znotraj kroga šum riše lažne sprehode, zato šteje šele dovolj dolg izlet.
HUB_CELL_M = 25.0
HUB_MIN_TIME_S = 3 * 3600.0
HUB_MAX_GAP_S = 12 * 3600.0   # premor brez meritev šteje do te meje, če se konča tam, kjer se je začel
HUB_CANDIDATES = 50
HUB_RADIUS_M = 50.0
HUB_ARRIVAL_M = 8.0
HUB_MAX_PAUSE_S = 120.0       # po daljšem premoru pri domu odhod ali prihod ni več del istega sprehoda
HUB_MIN_EXCURSION_M = 110.0
HUB_SHORT_EXCURSION_M = 250.0
HUB_SHORT_MAX_ACCURACY_M = 6.0
LAT_CELL = HUB_CELL_M / M_PER_DEG

CACHE_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".walk_cache")
CACHE_VERSION = 3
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


def dwell_seconds(t, lat, lon):
    """Koliko sekund je telefon ostal pri vsaki točki do naslednje (`t` v ms); zadnja dobi 0."""
    if len(t) < 2:
        return np.zeros(len(t))
    dt = np.diff(t) / 1000
    d = np.hypot(np.diff(lat), np.diff(lon) * np.cos(np.radians(lat[:-1]))) * M_PER_DEG
    return np.r_[np.minimum(dt, np.where(d <= HUB_RADIUS_M, HUB_MAX_GAP_S, GAP_S)), 0.0]


def dwell_cells(lat, lon, seconds):
    """Vrstice [lat, lon, sekunde] s središči zasedenih celic; mreža je v vseh datotekah ista in velja povsod po svetu."""
    row = np.floor(lat / LAT_CELL)
    lon_cell = LAT_CELL / np.maximum(np.cos(np.radians((row + 0.5) * LAT_CELL)), 1e-3)
    keys, group = np.unique(np.column_stack([row, np.floor(lon / lon_cell)]), axis=0, return_inverse=True)
    row = keys[:, 0] + 0.5
    lon_cell = LAT_CELL / np.maximum(np.cos(np.radians(row * LAT_CELL)), 1e-3)
    return np.column_stack([row * LAT_CELL, (keys[:, 1] + 0.5) * lon_cell, np.bincount(group.ravel(), seconds, len(keys))])


def find_hub(cells):
    """Kraj, kjer je telefon v krogu HUB_RADIUS_M preživel največ časa, ali None, dokler ga ni vsaj HUB_MIN_TIME_S."""
    best, hub = HUB_MIN_TIME_S, None
    for lat, lon, _ in cells[np.argsort(-cells[:, 2], kind="stable")[:HUB_CANDIDATES]]:
        near = np.hypot(cells[:, 0] - lat, (cells[:, 1] - lon) * np.cos(np.radians(lat))) * M_PER_DEG <= HUB_RADIUS_M
        total = cells[near, 2].sum()
        if total > best:
            best, hub = total, cells[near, 2] @ cells[near, :2] / total
    return hub


def excursions(t, lat, lon, acc, starts, hub):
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
            pause = np.diff(t[previous_end:next_start]) > HUB_MAX_PAUSE_S * 1000
            breaks = previous_end + 1 + np.flatnonzero(pause)
            earliest = max(breaks[breaks <= i], default=previous_end)
            latest = min(breaks[breaks >= end], default=next_start)
            before, after = d[earliest:i][::-1], d[end:latest]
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
    """`parse` prebere datoteko meritev in vrne seznam veljavnih točk, `all_paths` pa vrne vse datoteke, iz katerih se določi dom."""

    def __init__(self, parse, all_paths):
        self.parse = parse
        self.all_paths = all_paths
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
        cells = dwell_cells(c["lat"], c["lon"], dwell_seconds(c["t"], c["lat"], c["lon"]))
        ends = np.array([[c[k][i] for k in ("t", "lat", "lon")] for i in (0, -1)]) if len(first) else np.zeros((0, 3))
        mask = moving_mask(c["t"] / 1000, c["lat"], c["lon"], c["spd"])
        span = [times.min(), times.max()] if len(times) else [0, 0]
        return {**{k: v[mask] for k, v in c.items()}, "span": np.array(span),
                "cells": cells, "ends": ends, "count": np.array(len(np.unique(times)))}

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
            hub = self._hub()
            key = json.dumps([list(paths), [k for k, _ in loaded], None if hub is None else hub.tolist()])
            name = "|".join(paths)
            if name not in self.packed or self.packed[name][0] != key:
                self.packed = {name: (key, self._pack([d for _, d in loaded], hub))}
            return self.packed[name][1]

    def walks(self, paths):
        """Sprehodi po času kot slovarji stolpcev COLUMNS in dom kot (lat, lon) ali None; vhod za path_network.py."""
        with self.lock:
            hub = self._hub()
            c, starts = self._walks([self._file(p)[1] for p in paths], hub)
        return [{k: v[a:b] for k, v in c.items()} for a, b in zip(starts, np.r_[starts[1:], len(c["t"])])], hub

    def hub(self):
        """Dom kot (lat, lon) ali None, če še ni znan."""
        with self.lock:
            return self._hub()

    def _hub(self):
        files = [d for d in (self._file(p)[1] for p in self.all_paths()) if len(d["ends"])]
        if not files:
            return None
        # Čas med koncem ene in začetkom naslednje datoteke, na primer noč doma.
        files.sort(key=lambda d: d["ends"][0, 0])
        t, lat, lon = np.vstack([d["ends"] for d in files]).T
        between = dwell_seconds(t, lat, lon)
        between[::2] = 0
        cells = np.vstack([d["cells"] for d in files] + [np.column_stack([lat, lon, np.maximum(between, 0)])])
        return find_hub(dwell_cells(*cells.T))

    @staticmethod
    def _walks(files, hub):
        """Združene točke gibanja brez šuma okrog doma in začetki sprehodov."""
        files = [d for d in files if d["count"] > 0]
        c = {k: np.concatenate([d[k] for d in files] or [np.zeros(0)]) for k in COLUMNS}
        _, order = np.unique(c["t"], return_index=True)
        c = {k: v[order] for k, v in c.items()}
        starts = segment_starts(c["t"], c["lat"], c["lon"], c["acc"])
        if hub is not None and len(order):
            parts = [part for part in excursions(c["t"], c["lat"], c["lon"], c["acc"], starts, hub) if part[1] - part[0] > 1]
            c = {k: np.concatenate([v[a:b] for a, b in parts] or [v[:0]]) for k, v in c.items()}
            starts = np.cumsum([0] + [b - a for a, b in parts])[:-1]
        return c, np.asarray(starts, dtype=np.int64)

    @staticmethod
    def _pack(files, hub):
        c, starts = WalkStore._walks(files, hub)
        s_lat, s_lon = smooth(c["t"] / 1000, c["lat"], c["lon"], starts)
        header = json.dumps({
            "n": len(c["t"]),
            "total": int(sum(d["count"] for d in files)),
            "t_min": min((d["span"][0] for d in files), default=0),
            "t_max": max((d["span"][1] for d in files), default=0),
            "starts": starts.tolist(),
            "place": hub.tolist() if hub is not None else max((d["ends"][-1].tolist() for d in files if len(d["ends"])), default=[None])[1:] or None,
        }).encode()
        header += b" " * (-(len(header) + 4) % 8)   # stolpci float64 morajo biti poravnani
        degrees = [np.round(v * 1e7).astype("<i4").tobytes() for v in (c["lat"], c["lon"], s_lat, s_lon)]
        rest = [c[k].astype("<f4").tobytes() for k in ("alt", "acc", "spd")]
        return b"".join([struct.pack("<I", len(header)), header, c["t"].astype("<f8").tobytes(), *degrees, *rest])
