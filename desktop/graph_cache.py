#!/usr/bin/env python3
"""
Cache of the computed path graphs, so that an unchanged graph is available immediately after the server starts.
"""

import json
import os

from path_network import build_graph

CACHE_VERSION = 11
CACHE_ENTRIES = 15


def _cache_path():
    return os.path.join(os.path.dirname(os.path.abspath(__file__)), ".graph_cache.json")


def _read_cache():
    try:
        with open(_cache_path(), "r", encoding="utf-8") as f:
            cache = json.load(f)
        return cache["entries"] if cache.get("version") == CACHE_VERSION else {}
    except (OSError, ValueError):
        return {}


def get_cached_graph(filename):
    """Latest known graph of the file as (signature it was built from, graph), even if the file has changed since."""
    entry = _read_cache().get(filename)
    return (entry["signature"], entry["graph"]) if entry else None


def get_cached_or_build_graph(filename, signature, load_walks):
    """
    Caches computed path graphs in desktop/.graph_cache.json. The signature contains the size and time of
    the track files, so an unchanged graph is returned without reading the measurements at all.
    """
    entries = _read_cache()
    entry = entries.pop(filename, None)
    if entry and entry["signature"] == signature:
        return entry["graph"]

    graph_res = build_graph(*load_walks())
    for k in list(entries)[:max(0, len(entries) - CACHE_ENTRIES + 1)]:
        del entries[k]
    entries[filename] = {"signature": signature, "graph": graph_res}
    try:
        with open(_cache_path(), "w", encoding="utf-8") as f:
            json.dump({"version": CACHE_VERSION, "entries": entries}, f, separators=(",", ":"))
    except OSError:
        pass
    return graph_res
