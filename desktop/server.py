#!/usr/bin/env python3
"""
GPS Sequence - Lokalni strežnik za pregledovanje meritev.
Bere neposredno iz uporabnikovega Google Drive (G:\\Moj disk\\gps_tracks)
ter servira spletni pregledovalnik na http://localhost:8050.
"""

import os
import sys
import json
import socket
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer

PORT = 8050
SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

from walk_store import WalkStore

# V primeru zagona z pythonw.exe (brez konzole) preusmeri stdout/stderr v devnull
if sys.stdout is None:
    sys.stdout = open(os.devnull, "w", encoding="utf-8")
if sys.stderr is None:
    sys.stderr = open(os.devnull, "w", encoding="utf-8")

# Pot do Google Drive mape z meritvami
GDRIVE_DIR = r"G:\Moj disk\gps_tracks"
FALLBACK_DIR = os.path.join(SCRIPT_DIR, "tracks")
# Ročni popravki poti so v svoji mapi, ločeni od surovih meritev
GDRIVE_EDITS_DIR = r"G:\Moj disk\gps_sequence_popravki"
FALLBACK_EDITS_DIR = os.path.join(SCRIPT_DIR, "popravki")
ROADS_FILE = os.path.join(SCRIPT_DIR, "..", "skupno", "ceste_avtomobili.json")
MAX_EDIT_BYTES = 2_000_000

def code_version():
    """Čas zadnje spremembe strežniške kode; po njem nov zagon prepozna, ali že tekoči strežnik uporablja staro."""
    return str(max(os.stat(os.path.join(SCRIPT_DIR, f)).st_mtime_ns for f in os.listdir(SCRIPT_DIR) if f.endswith(".py")))

VERSION = code_version()

def get_tracks_dir():
    if os.path.exists(GDRIVE_DIR):
        return GDRIVE_DIR
    if not os.path.exists(FALLBACK_DIR):
        os.makedirs(FALLBACK_DIR, exist_ok=True)
    return FALLBACK_DIR

def get_edits_dir():
    return GDRIVE_EDITS_DIR if os.path.exists(GDRIVE_DIR) else FALLBACK_EDITS_DIR

def track_files(tracks_dir):
    return sorted(f for f in os.listdir(tracks_dir) if f.endswith((".jsonl", ".json")) and not f.startswith("."))

def signature(tracks_dir, filename):
    """Prepozna spremembo meritev brez branja vsebine."""
    names = track_files(tracks_dir) if filename in ("__ALL__", "ALL", "all") else [filename]
    stats = [(n, os.stat(os.path.join(tracks_dir, n))) for n in names]
    return json.dumps([[n, st.st_size, st.st_mtime_ns] for n, st in stats])

def valid_points(path):
    """Meritve iz datoteke, ki imajo čas in položaj."""
    return [p for p in parse_lines(path) if p.get("time_ms") and p.get("lat") is not None and p.get("lon") is not None]

def parse_lines(path):
    """Točke iz datoteke JSONL. Cela datoteka se razčleni naenkrat, po vrsticah le, če je katera pokvarjena."""
    with open(path, "r", encoding="utf-8") as f:
        lines = [line for line in map(str.strip, f) if line]
    try:
        return json.loads("[" + ",".join(lines) + "]")
    except ValueError:
        points = []
        for line in lines:
            try:
                points.append(json.loads(line))
            except ValueError:
                pass
        return points

class GraphStore:
    """Izračunani graf brez popravkov. Izračun teče enkrat naenkrat, popravki pa se dodajo ob vsakem zahtevku."""

    def __init__(self):
        self.lock = threading.Lock()
        self.edit_lock = threading.Lock()
        self.graphs = {}
        self.marked = (None, None)   # osnovni graf in isti graf s sivimi cestami

    def base(self, filename, load_walks, wait=True):
        """Graf brez popravkov in ali je zastarel. Brez `wait` raje takoj vrne prejšnjega, če nov še ni izračunan."""
        from graph_cache import get_cached_or_build_graph, get_cached_graph
        if not wait:
            key = signature(get_tracks_dir(), filename)
            known = self.graphs.get(filename) or get_cached_graph(filename)
            if known:
                self.graphs.setdefault(filename, known)
                return known[1], known[0] != key
        with self.lock:
            tracks_dir = get_tracks_dir()
            key = signature(tracks_dir, filename)
            if filename not in self.graphs or self.graphs[filename][0] != key:
                self.graphs[filename] = (key, get_cached_or_build_graph(filename, key, load_walks))
            return self.graphs[filename][1], False

    def edited(self, base):
        from path_edits import apply_edits, mark_roads, read_ops
        source, marked = self.marked
        if source is not base:
            try:
                with open(ROADS_FILE, encoding="utf-8") as f:
                    marked = mark_roads(base, json.load(f)["roads"])
            except FileNotFoundError:
                marked = base
            self.marked = (base, marked)
        return apply_edits(marked, read_ops(get_edits_dir()))

STORE = GraphStore()
WALKS = WalkStore(valid_points, lambda: [os.path.join(get_tracks_dir(), n) for n in track_files(get_tracks_dir())])

class GpsViewerHandler(SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=SCRIPT_DIR, **kwargs)

    def end_headers(self):
        self.send_header("Cache-Control", "no-cache, no-store, must-revalidate")
        self.send_header("Pragma", "no-cache")
        self.send_header("Expires", "0")
        super().end_headers()

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path

        if path == "/api/version":
            self.send_bytes(VERSION.encode(), "text/plain")
        elif path == "/api/tracks":
            self.handle_api_tracks()
        elif path.startswith("/api/graph/"):
            filename = urllib.parse.unquote(path[len("/api/graph/"):])
            self.handle_api_graph(filename, wait=parsed.query == "wait=1")
        elif path.startswith("/api/walk/"):
            self.handle_api_walk(urllib.parse.unquote(path[len("/api/walk/"):]))
        elif path.startswith("/api/csv/"):
            self.handle_api_csv(urllib.parse.unquote(path[len("/api/csv/"):]), urllib.parse.parse_qs(parsed.query))
        else:
            # Serviraj statične datoteke (index.html, style.css, viewer.js)
            super().do_GET()

    def do_POST(self):
        path = urllib.parse.urlparse(self.path).path
        # Popravke sprejme samo od svoje strani, ne od poljubne strani, odprte v istem brskalniku.
        origin = self.headers.get("Origin")
        if origin not in (None, f"http://localhost:{PORT}", f"http://127.0.0.1:{PORT}"):
            self.send_error(403)
        elif path == "/api/shutdown" and self.headers.get("X-GPS-Sequence"):   # glave tuja stran ne more poslati
            self.send_bytes(b"ok", "text/plain")
            threading.Thread(target=self.server.shutdown).start()
        elif path.startswith("/api/edits/"):
            self.handle_api_edits(urllib.parse.unquote(path[len("/api/edits/"):]))
        else:
            self.send_error(404)

    def send_json(self, obj, status=200):
        data = json.dumps(obj, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def handle_api_edits(self, filename):
        """Doda posege v dnevnik popravkov in vrne popravljeni graf."""
        from path_edits import append_ops, validate
        try:
            size = int(self.headers.get("Content-Length", 0))
            ops = json.loads(self.rfile.read(size))["ops"] if 0 < size <= MAX_EDIT_BYTES else None
        except (ValueError, KeyError, TypeError):
            ops = None
        if not isinstance(ops, list) or not ops or not all(map(validate, ops)):
            self.send_json({"error": "Neveljaven popravek"}, 400)
            return
        if not self.track_exists(filename):
            self.send_json({"error": "Datoteka ne obstaja"}, 404)
            return
        try:
            with STORE.edit_lock:
                append_ops(get_edits_dir(), ops)
            # Popravek se pokaže takoj, tudi če so medtem prispele nove meritve, ki grafa še niso spremenile.
            known = STORE.graphs.get(filename)
            base = known[1] if known else STORE.base(filename, lambda: WALKS.walks(self.track_paths(filename)))[0]
            self.send_json(STORE.edited(base))
        except Exception as e:
            self.send_json({"error": str(e)}, 500)

    def track_exists(self, filename):
        return filename in ("__ALL__", "ALL", "all") or filename in track_files(get_tracks_dir())

    def handle_api_tracks(self):
        tracks_dir = get_tracks_dir()
        try:
            files = [f for f in os.listdir(tracks_dir) if (f.endswith(".jsonl") or f.endswith(".json")) and not f.startswith(".")]
            files.sort(reverse=True) # Najnovejši najprej
            result = ["__ALL__"] + files if len(files) > 0 else []
            data = json.dumps(result).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        except Exception as e:
            self.send_error(500, str(e))

    def send_bytes(self, data, content_type):
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def track_paths(self, filename):
        tracks_dir = get_tracks_dir()
        names = track_files(tracks_dir) if filename in ("__ALL__", "ALL", "all") else [filename]
        return [os.path.join(tracks_dir, n) for n in names]

    def handle_api_walk(self, filename):
        """Zglajena sled vseh premikov; mirovanje je izpuščeno (oblika je opisana v walk_store.py)."""
        if not self.track_exists(filename):
            self.send_error(404)
            return
        try:
            data = WALKS.response(self.track_paths(filename))
        except Exception as e:
            self.send_json({"error": str(e)}, 500)
            return
        self.send_bytes(data, "application/octet-stream")

    def handle_api_csv(self, filename, query):
        """Vse surove meritve izbranega intervala, tudi mirovanje."""
        try:
            start, end = int(query["start"][0]), int(query["end"][0])
        except (KeyError, ValueError):
            self.send_error(400)
            return
        if not self.track_exists(filename):
            self.send_error(404)
            return
        try:
            paths = self.track_paths(filename)
            points = {}
            for path, (first, last) in zip(paths, WALKS.spans(paths)):
                if first <= end and last >= start:
                    for p in valid_points(path):
                        if start <= p["time_ms"] <= end:
                            points.setdefault(p["time_ms"], p)
            rows = ["time_utc,latitude,longitude,altitude_m"]
            for t in sorted(points):
                p = points[t]
                utc = p.get("time_utc") or datetime.fromtimestamp(t / 1000, timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")
                rows.append(f"{utc},{p['lat']:.8f},{p['lon']:.8f},{p.get('alt') or 0:.2f}")
        except Exception as e:
            self.send_json({"error": str(e)}, 500)
            return
        self.send_bytes("\r\n".join(rows).encode(), "text/csv; charset=utf-8")

    def handle_api_graph(self, filename, wait):
        try:
            if not self.track_exists(filename):
                self.send_error(404, "Datoteka ne obstaja")
                return
            base, stale = STORE.base(filename, lambda: WALKS.walks(self.track_paths(filename)), wait)
            self.send_json({**STORE.edited(base), "stale": stale})
        except Exception as e:
            self.send_error(500, str(e))

class ViewerServer(ThreadingHTTPServer):
    """Vrata uporablja en sam strežnik. V Windowsih bi jih sicer lahko uporabljalo več hkrati, odgovarjal pa bi najstarejši."""
    allow_reuse_address = os.name != "nt"

    def server_bind(self):
        if os.name == "nt":
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()

def replace_running():
    """Če na vratih teče strežnik z drugačno kodo, ga ustavi. Vrne False, če že teče enak."""
    url = f"http://127.0.0.1:{PORT}/api/"
    with urllib.request.urlopen(url + "version", timeout=5) as r:
        if r.read().decode() == VERSION:
            return False
    urllib.request.urlopen(urllib.request.Request(url + "shutdown", b"", {"X-GPS-Sequence": "1"}), timeout=5).close()
    return True

def open_server():
    """Strežnik ali None, če enak že teče."""
    for _ in range(120):   # do 30 s: po zaprtju prejšnjega strežnika Windows vrata včasih sprosti z zamikom
        try:
            return ViewerServer(("127.0.0.1", PORT), GpsViewerHandler)
        except OSError:
            pass
        try:
            if not replace_running():
                return None
        except urllib.error.HTTPError:
            sys.exit(f"Na vratih {PORT} teče stara različica pregledovalnika ali drug program. Zapri njeno okno in poskusi znova.")
        except OSError:
            pass   # nihče ne odgovarja, vrata pa še niso prosta
        time.sleep(0.25)
    sys.exit(f"Vrata {PORT} se niso sprostila.")

def run_server():
    httpd = open_server()
    if httpd is None:
        print(f"Strežnik že teče na portu {PORT}. Odpiram pregledovalnik v brskalniku...")
        if "--no-browser" not in sys.argv:
            import webbrowser
            webbrowser.open(f"http://localhost:{PORT}")
        return

    tracks_dir = get_tracks_dir()
    print(f"==================================================")
    print(f"  GPS Sequence Pregledovalnik zagnan!")
    print(f"  Odpri v brskalniku: http://localhost:{PORT}")
    print(f"  Mapa meritev: {tracks_dir}")
    print(f"==================================================")

    if "--no-browser" not in sys.argv:
        import webbrowser
        threading.Timer(0.4, lambda: webbrowser.open(f"http://localhost:{PORT}")).start()

    try:
        httpd.serve_forever()
        httpd.server_close()
        print("Nadomestil ga je novejši strežnik.")
    except KeyboardInterrupt:
        print("\nStrežnik zaustavljen.")

if __name__ == "__main__":
    run_server()
