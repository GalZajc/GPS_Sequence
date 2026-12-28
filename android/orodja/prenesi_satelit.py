#!/usr/bin/env python3
"""
Prenese državni ortofoto (GURS DOF025, CC BY 4.0) okrog doma in ga shrani kot satelit.mbtiles
za zemljevid v telefonu. Dom je mesto, kjer je telefon največ miroval (iz zadnjih posnetih poti).

Prenos na telefon (USB razhroščevanje vklopljeno):
  adb push satelit.mbtiles /sdcard/Android/data/com.gpssequence.tracker/files/maps/satelit.mbtiles
"""
import glob
import io
import json
import math
import os
import sqlite3
import sys
import time
import urllib.request
from collections import Counter
from concurrent.futures import ThreadPoolExecutor

from PIL import Image

# --- Parametri ---
RADIUS_M = 5000
ZOOM_MAX = 18            # 18 = okoli 0,4 m na piko
ZOOM_MIN = 10
JPEG_QUALITY = 80
TRACKS_DIR = r"G:\Moj disk\gps_tracks"
TRACK_FILES = 8          # iz koliko zadnjih datotek se določi dom
CENTER = None            # npr. (46.05, 14.50); None = samodejno
BLOCK = 8                # ena zahteva pokrije BLOCK x BLOCK ploščic
PARALLEL = 3
RETRIES = 4
WMS = "https://ipi.eprostor.gov.si/wms-si-gurs-dts/wms"
LAYER = "SI.GURS.ZPDZ:DOF025_3857"
USER_AGENT = "GpsSequence/1.0"
OUTPUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "satelit.mbtiles")

WORLD = 2 * math.pi * 6378137.0


def find_home():
    cells = Counter()
    for path in sorted(glob.glob(os.path.join(TRACKS_DIR, "*.jsonl")))[-TRACK_FILES:]:
        with open(path, encoding="utf-8") as f:
            for line in f:
                try:
                    p = json.loads(line)
                    cells[(round(p["lat"] / 0.00025), round(p["lon"] / 0.00035))] += 1
                except (ValueError, KeyError):
                    pass
    (a, b), _ = cells.most_common(1)[0]
    return a * 0.00025, b * 0.00035


def tile_xy(lat, lon, z):
    n = 2 ** z
    return (lon + 180) / 360 * n, (1 - math.asinh(math.tan(math.radians(lat))) / math.pi) / 2 * n


def tiles_in_radius(lat, lon, z):
    cx, cy = tile_xy(lat, lon, z)
    r = RADIUS_M / (WORLD * math.cos(math.radians(lat)) / 2 ** z)
    return {
        (x, y)
        for x in range(int(cx - r), int(cx + r) + 1)
        for y in range(int(cy - r), int(cy + r) + 1)
        if math.hypot(max(x - cx, 0, cx - x - 1), max(y - cy, 0, cy - y - 1)) <= r
    }


def fetch(z, x, y, n):
    """Slika n x n ploščic; x in y štejeta v korakih po n ploščic."""
    size = WORLD / 2 ** z * n
    x0, y1 = -WORLD / 2 + x * size, WORLD / 2 - y * size
    url = (f"{WMS}?SERVICE=WMS&VERSION=1.1.1&REQUEST=GetMap&LAYERS={LAYER}&STYLES=&SRS=EPSG:3857"
           f"&BBOX={x0},{y1 - size},{x0 + size},{y1}&WIDTH={256 * n}&HEIGHT={256 * n}&FORMAT=image/jpeg")
    for attempt in range(RETRIES):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(req, timeout=60) as r:
                return x, y, Image.open(io.BytesIO(r.read())).convert("RGB")
        except Exception:
            if attempt == RETRIES - 1:
                raise
            time.sleep(3 * (attempt + 1))


def jpeg(img):
    out = io.BytesIO()
    img.save(out, "JPEG", quality=JPEG_QUALITY, optimize=True)
    return out.getvalue()


def main():
    lat, lon = CENTER or find_home()
    tmp = OUTPUT + ".part"
    if os.path.exists(tmp):
        os.remove(tmp)
    db = sqlite3.connect(tmp)
    db.execute("CREATE TABLE metadata (name TEXT, value TEXT)")
    db.execute("CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, "
               "PRIMARY KEY (zoom_level, tile_column, tile_row)) WITHOUT ROWID")
    today = time.strftime("%d. %m. %Y")
    db.executemany("INSERT INTO metadata VALUES (?, ?)", [
        ("name", "GURS DOF025"), ("format", "jpg"), ("minzoom", str(ZOOM_MIN)), ("maxzoom", str(ZOOM_MAX)),
        ("center", f"{lon:.4f},{lat:.4f},{ZOOM_MAX}"),
        ("attribution", f"Geodetska uprava RS, DOF025, {today}")])

    def put(z, x, y, img):   # MBTiles šteje vrstice od juga
        db.execute("INSERT INTO tiles VALUES (?, ?, ?, ?)", (z, x, 2 ** z - 1 - y, jpeg(img)))

    # S strežnika se bere najpodrobnejša stopnja. Znotraj bloka (BLOCK = 2^k) se manj podrobne sestavijo
    # iz nje; še manj podrobne segajo čez rob prenesenega območja, zato se preberejo neposredno.
    wanted = tiles_in_radius(lat, lon, ZOOM_MAX)
    blocks = sorted({(x // BLOCK, y // BLOCK) for x, y in wanted})
    half = {}
    start = time.time()
    with ThreadPoolExecutor(PARALLEL) as pool:
        for i, (bx, by, img) in enumerate(pool.map(lambda b: fetch(ZOOM_MAX, *b, BLOCK), blocks), 1):
            for dx in range(BLOCK):
                for dy in range(BLOCK):
                    x, y = bx * BLOCK + dx, by * BLOCK + dy
                    tile = img.crop((dx * 256, dy * 256, dx * 256 + 256, dy * 256 + 256))
                    half[(x, y)] = tile.resize((128, 128), Image.LANCZOS)
                    if (x, y) in wanted:
                        put(ZOOM_MAX, x, y, tile)
            db.commit()
            done = int(30 * i / len(blocks))
            print(f"\r[{'#' * done}{'.' * (30 - done)}] {i}/{len(blocks)}  {time.time() - start:.0f} s", end="", flush=True)
    composed = ZOOM_MAX - int(math.log2(BLOCK))
    for z in range(ZOOM_MAX - 1, composed - 1, -1):
        parents = {}
        for (x, y), img in half.items():
            parents.setdefault((x // 2, y // 2), Image.new("RGB", (256, 256), "white")).paste(img, (x % 2 * 128, y % 2 * 128))
        wanted = tiles_in_radius(lat, lon, z)
        for (x, y), img in parents.items():
            if (x, y) in wanted:
                put(z, x, y, img)
        half = {k: v.resize((128, 128), Image.LANCZOS) for k, v in parents.items()}
    overview = [(z, x, y) for z in range(ZOOM_MIN, composed) for x, y in tiles_in_radius(lat, lon, z)]
    with ThreadPoolExecutor(PARALLEL) as pool:
        for (z, _, _), (x, y, img) in zip(overview, pool.map(lambda t: fetch(*t, 1), overview)):
            put(z, x, y, img)
    db.commit()
    count = db.execute("SELECT COUNT(*) FROM tiles").fetchone()[0]
    db.close()
    os.replace(tmp, OUTPUT)
    print(f"\n{count} ploščic, {os.path.getsize(OUTPUT) / 1e6:.0f} MB -> {OUTPUT}")


if __name__ == "__main__":
    sys.exit(main())
