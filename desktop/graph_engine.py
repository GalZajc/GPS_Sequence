#!/usr/bin/env python3
"""
Topological Path Graph & Smart Curve Averaging Engine for GPS Sequence.
Filters out stationary noise and recording gaps (dt > 10s), extracts genuine
movement excursions, bundles repeated passes along roads/trails, constructs a
clean topological graph G = (V, E), and computes accuracy-weighted cross-section
averaged curves and exact traversal sub-intervals [t_start, t_end] for every edge.
"""

import os
import json
import time
from concurrent.futures import ThreadPoolExecutor

import numpy as np
from scipy.spatial import cKDTree
from scipy.signal import savgol_filter
import networkx as nx

R_EARTH = 6371000.0
WORKERS = min(8, os.cpu_count() or 1)


def _bundle_shift(tree, x, y, tx, ty, w, traj_id, s_val, radius, sigma, chunk=1000):
    """Lateral shift of every point towards the weighted mean of nearby passes running in a similar direction."""
    shift = np.zeros(len(x))
    pts = np.column_stack([x, y])

    def work(a):
        # Pairs come from compiled code in chunks, so memory stays bounded.
        n = min(chunk, len(x) - a)
        pairs = cKDTree(pts[a:a + n]).sparse_distance_matrix(tree, radius, output_type="ndarray")
        k, j = pairs["i"], pairs["j"]
        i = k + a
        txi, tyi = tx[i], ty[i]
        keep = np.abs(tx[j] * txi + ty[j] * tyi) > 0.55
        ds = np.abs(s_val[j] - s_val[i])
        keep &= (traj_id[j] != traj_id[i]) | (ds > 200.0) | (ds < 1.0)
        i, j, k, txi, tyi, d2 = i[keep], j[keep], k[keep], txi[keep], tyi[keep], pairs["v"][keep] ** 2
        wn = w[j] * np.exp(-d2 / (2.0 * sigma ** 2))
        lateral = (y[j] - y[i]) * txi - (x[j] - x[i]) * tyi
        total = np.bincount(k, wn, n)
        enough = np.bincount(k, minlength=n) > 1
        shift[a:a + n][enough] = np.bincount(k, wn * lateral, n)[enough] / total[enough]

    with ThreadPoolExecutor(WORKERS) as pool:
        list(pool.map(work, range(0, len(x), chunk)))
    return shift


def build_topological_graph(points):
    """
    Takes a chronological list of raw GPS point dicts:
      [{"time_ms": int, "lat": float, "lon": float, "alt": float, "spd": float, "acc": float}, ...]
    Returns a dictionary containing:
      - vertices: [{"id", "lat", "lon", "degree", "type"}]
      - edges: [{"id", "u", "v", "length_m", "coords": [[lat, lon], ...], "passages": [{"t_start", "t_end", "dir", "s_start", "s_end"}]}]
      - movement_intervals: [{"start": int, "end": int}]
    """
    if not points or len(points) < 10:
        return {"vertices": [], "edges": [], "movement_intervals": []}

    # Filter out test points in Ljubljana (lat ~ 46.056946)
    pts = [p for p in points if abs(p.get("lat", 0.0) - 46.056946) > 0.001 and "time_ms" in p]
    if len(pts) < 10:
        return {"vertices": [], "edges": [], "movement_intervals": []}

    pts.sort(key=lambda p: p["time_ms"])

    lats = np.array([p["lat"] for p in pts], dtype=np.float64)
    lons = np.array([p["lon"] for p in pts], dtype=np.float64)
    times_ms = np.array([p["time_ms"] for p in pts], dtype=np.int64)
    times = times_ms / 1000.0
    accs = np.array([p.get("acc", 10.0) if p.get("acc") is not None else 10.0 for p in pts], dtype=np.float64)

    lat0 = float(np.median( np.radians(lats) ))
    lon0 = float(np.median( np.radians(lons) ))
    cos_lat0 = float(np.cos(lat0))

    x = (np.radians(lons) - lon0) * R_EARTH * cos_lat0
    y = (np.radians(lats) - lat0) * R_EARTH

    def xy_to_latlon(px, py):
        lat_deg = np.degrees(lat0 + py / R_EARTH)
        lon_deg = np.degrees(lon0 + px / (R_EARTH * cos_lat0))
        return float(lat_deg), float(lon_deg)

    def xy_arr_to_latlon_list(ax, ay):
        lat_deg = np.degrees(lat0 + ay / R_EARTH)
        lon_deg = np.degrees(lon0 + ax / (R_EARTH * cos_lat0))
        return [[round(float(la), 6), round(float(lo), 6)] for la, lo in zip(lat_deg, lon_deg)]

    # 1. Filter to accurate points and split on recording gaps (dt > 10s or jump > 60m)
    valid_mask = np.isfinite(accs) & (accs <= 12.0)
    if np.sum(valid_mask) < 10:
        valid_mask = np.isfinite(accs) & (accs <= 25.0)
    vx = x[valid_mask]
    vy = y[valid_mask]
    vt = times[valid_mask]
    va = accs[valid_mask]

    dt = np.diff(vt)
    dx = np.diff(vx)
    dy = np.diff(vy)
    ds = np.hypot(dx, dy)

    gap_break = (dt > 10.0) | (ds > 60.0) | ((dt > 0) & (ds / np.maximum(dt, 0.1) > 35.0))
    break_indices = np.where(gap_break)[0] + 1
    raw_runs = np.split(np.arange(len(vx)), break_indices)

    def extract_moving_subruns(run):
        if len(run) < 10:
            return []
        rx, ry, rt = vx[run], vy[run], vt[run]
        n = len(run)
        j30 = np.clip(np.searchsorted(rt, rt + 30.0, side='right') - 1, 0, n - 1)
        p30 = np.searchsorted(rt, rt - 30.0, side='left')
        net30 = np.maximum(np.hypot(rx[j30] - rx, ry[j30] - ry), np.hypot(rx - rx[p30], ry - ry[p30]))

        j60 = np.clip(np.searchsorted(rt, rt + 60.0, side='right') - 1, 0, n - 1)
        p60 = np.searchsorted(rt, rt - 60.0, side='left')
        net60 = np.maximum(np.hypot(rx[j60] - rx, ry[j60] - ry), np.hypot(rx - rx[p60], ry - ry[p60]))

        moving = (net30 >= 6.0) & (net60 >= 12.0)
        pad = np.zeros(n, dtype=bool)
        mov_idx = np.where(moving)[0]
        if len(mov_idx) == 0:
            return []
        for i in mov_idx:
            i0 = np.searchsorted(rt, rt[i] - 5.0, side='left')
            i1 = np.searchsorted(rt, rt[i] + 5.0, side='right')
            pad[i0:i1] = True

        changes = np.diff(pad.astype(int))
        starts = np.where(changes == 1)[0] + 1
        ends = np.where(changes == -1)[0] + 1
        if pad[0]:
            starts = np.insert(starts, 0, 0)
        if pad[-1]:
            ends = np.append(ends, n)

        subruns = []
        for s, e in zip(starts, ends):
            if e - s < 8:
                continue
            sr = run[s:e]
            sx, sy = vx[sr], vy[sr]
            bbox_diag = np.hypot(sx.max() - sx.min(), sy.max() - sy.min())
            path_len = np.sum(np.hypot(np.diff(sx), np.diff(sy)))
            if bbox_diag >= 45.0 and path_len >= 60.0:
                subruns.append(sr)
        return subruns

    trips = []
    for r in raw_runs:
        trips.extend(extract_moving_subruns(r))

    if not trips:
        return {"vertices": [], "edges": [], "movement_intervals": []}

    # Detect Dominant Home Hub (highest stationary/overall point density in 25m grid)
    gx_bins = np.round(vx / 25.0) * 25.0
    gy_bins = np.round(vy / 25.0) * 25.0
    vals, counts_grid = np.unique(np.column_stack([gx_bins, gy_bins]), axis=0, return_counts=True)
    best_cell = vals[np.argmax(counts_grid)]
    in_hub_cell = np.hypot(vx - best_cell[0], vy - best_cell[1]) <= 30.0
    hx = float(np.median(vx[in_hub_cell]))
    hy = float(np.median(vy[in_hub_cell]))

    R_home_snap = 50.0
    R_home_min_excursion = 75.0

    clean_trips = []
    for sr in trips:
        sx, sy, st, sa = vx[sr], vy[sr], vt[sr], va[sr]
        d_home = np.hypot(sx - hx, sy - hy)
        if d_home.max() < R_home_min_excursion:
            continue
        in_home = d_home <= R_home_snap
        if not np.any(in_home):
            ex_x, ex_y, ex_t, ex_a = sx.copy(), sy.copy(), st.copy(), sa.copy()
            if d_home[0] < 80.0:
                while len(ex_x) > 5 and np.hypot(ex_x[0] - hx, ex_y[0] - hy) < 62.0:
                    ex_x, ex_y, ex_t, ex_a = ex_x[1:], ex_y[1:], ex_t[1:], ex_a[1:]
                ex_x = np.insert(ex_x, 0, hx)
                ex_y = np.insert(ex_y, 0, hy)
                ex_t = np.insert(ex_t, 0, ex_t[0] - 1.0)
                ex_a = np.insert(ex_a, 0, 3.0)
            if d_home[-1] < 80.0:
                while len(ex_x) > 5 and np.hypot(ex_x[-1] - hx, ex_y[-1] - hy) < 62.0:
                    ex_x, ex_y, ex_t, ex_a = ex_x[:-1], ex_y[:-1], ex_t[:-1], ex_a[:-1]
                ex_x = np.append(ex_x, hx)
                ex_y = np.append(ex_y, hy)
                ex_t = np.append(ex_t, ex_t[-1] + 1.0)
                ex_a = np.append(ex_a, 3.0)
            clean_trips.append((ex_x, ex_y, ex_t, ex_a))
        else:
            outside = ~in_home
            changes = np.diff(outside.astype(int))
            starts = np.where(changes == 1)[0] + 1
            ends = np.where(changes == -1)[0] + 1
            if outside[0]:
                starts = np.insert(starts, 0, 0)
            if outside[-1]:
                ends = np.append(ends, len(sr))
            for s, e in zip(starts, ends):
                if e - s < 5:
                    continue
                ex_x = sx[s:e].copy()
                ex_y = sy[s:e].copy()
                ex_t = st[s:e].copy()
                ex_a = sa[s:e].copy()
                if np.hypot(ex_x - hx, ex_y - hy).max() < R_home_min_excursion:
                    continue
                if s > 0 or np.hypot(ex_x[0] - hx, ex_y[0] - hy) < 80.0:
                    ex_x = np.insert(ex_x, 0, hx)
                    ex_y = np.insert(ex_y, 0, hy)
                    ex_t = np.insert(ex_t, 0, st[max(0, s - 1)])
                    ex_a = np.insert(ex_a, 0, 3.0)
                if e < len(sr) or np.hypot(ex_x[-1] - hx, ex_y[-1] - hy) < 80.0:
                    ex_x = np.append(ex_x, hx)
                    ex_y = np.append(ex_y, hy)
                    ex_t = np.append(ex_t, st[min(len(sr) - 1, e)])
                    ex_a = np.append(ex_a, 3.0)
                clean_trips.append((ex_x, ex_y, ex_t, ex_a))

    if not clean_trips:
        return {"vertices": [], "edges": [], "movement_intervals": []}

    # Record clean movement intervals (in ms)
    movement_intervals = []
    for ex_x, ex_y, ex_t, ex_a in clean_trips:
        t0_ms = int(round(ex_t[0] * 1000.0))
        t1_ms = int(round(ex_t[-1] * 1000.0))
        if t1_ms > t0_ms:
            movement_intervals.append({"start": t0_ms, "end": t1_ms})
    movement_intervals.sort(key=lambda iv: iv["start"])

    def resample_traj(tx, ty, tt, ta, step=4.0):
        ds_l = np.hypot(np.diff(tx), np.diff(ty))
        keep = np.insert(ds_l > 0.2, 0, True)
        tx, ty, tt, ta = tx[keep], ty[keep], tt[keep], ta[keep]
        if len(tx) < 4:
            return None
        s = np.insert(np.cumsum(np.hypot(np.diff(tx), np.diff(ty))), 0, 0.0)
        total_len = s[-1]
        if total_len < 25.0:
            return None
        n_pts = max(int(np.round(total_len / step)) + 1, 5)
        s_grid = np.linspace(0, total_len, n_pts)
        rx = np.interp(s_grid, s, tx)
        ry = np.interp(s_grid, s, ty)
        rt = np.interp(s_grid, s, tt)
        ra = np.interp(s_grid, s, ta)
        if n_pts >= 9:
            rx_s = savgol_filter(rx, window_length=7, polyorder=2)
            ry_s = savgol_filter(ry, window_length=7, polyorder=2)
            rx_s[0], rx_s[-1] = rx[0], rx[-1]
            ry_s[0], ry_s[-1] = ry[0], ry[-1]
            rx, ry = rx_s, ry_s
        return {"x": rx, "y": ry, "t": rt, "a": ra, "s": s_grid, "orig_x": rx.copy(), "orig_y": ry.copy()}

    def split_true_dead_end_retraces(tr):
        rx, ry, rt, ra = tr["x"], tr["y"], tr["t"], tr["a"]
        n = len(rx)
        w = 9
        if n < 2 * w + 5:
            return [tr]
        retrace_dist = np.full(n, 999.0)
        for i in range(w, n - w):
            vx_in, vy_in = rx[i] - rx[i - w], ry[i] - ry[i - w]
            len_in = np.hypot(vx_in, vy_in)
            if len_in < 20.0:
                continue
            ux, uy = vx_in / len_in, vy_in / len_in
            proj = (rx[i-w:i+w+1] - rx[i]) * ux + (ry[i-w:i+w+1] - ry[i]) * uy
            if np.max(proj) > 2.5:
                continue
            d_k = [np.hypot(rx[i - k] - rx[i + k], ry[i - k] - ry[i + k]) for k in range(1, w + 1)]
            retrace_dist[i] = np.mean(d_k)
        cand = np.where(retrace_dist < 10.5)[0]
        if len(cand) == 0:
            return [tr]
        splits = []
        for r in np.split(cand, np.where(np.diff(cand) > 5)[0] + 1):
            best_i = int(r[np.argmin(retrace_dist[r])])
            if w <= best_i <= n - w - 1:
                splits.append(best_i)
        if not splits:
            return [tr]
        idx_list = [0] + splits + [n - 1]
        res = []
        for k in range(len(idx_list) - 1):
            i0, i1 = idx_list[k], idx_list[k + 1] + 1
            sub = resample_traj(rx[i0:i1], ry[i0:i1], rt[i0:i1], ra[i0:i1], step=4.0)
            if sub is not None:
                res.append(sub)
        return res

    trajs = []
    for tx, ty, tt, ta in clean_trips:
        tr = resample_traj(tx, ty, tt, ta, step=4.0)
        if tr is not None:
            for sub in split_true_dead_end_retraces(tr):
                trajs.append(sub)

    if not trajs:
        return {"vertices": [], "edges": [], "movement_intervals": movement_intervals}

    true_terminals = [[hx, hy]]
    for t in trajs:
        true_terminals.append([t["orig_x"][0], t["orig_y"][0]])
        true_terminals.append([t["orig_x"][-1], t["orig_y"][-1]])
    true_term_tree = cKDTree(np.array(true_terminals))

    # 2. Lateral Ridge Bundling
    all_traj_id = np.concatenate([np.full(len(t["x"]), idx, dtype=int) for idx, t in enumerate(trajs)])
    all_s_val = np.concatenate([t["s"] for t in trajs])
    at_home = np.hypot(np.concatenate([t["orig_x"] for t in trajs]) - hx,
                       np.concatenate([t["orig_y"] for t in trajs]) - hy) < 5.0

    for _ in range(6):
        all_x = np.concatenate([t["x"] for t in trajs])
        all_y = np.concatenate([t["y"] for t in trajs])
        all_w = np.concatenate([1.0 / np.maximum(t["a"], 3.0)**2 for t in trajs])
        all_tx, all_ty = [], []
        for t in trajs:
            gx = np.gradient(t["x"])
            gy = np.gradient(t["y"])
            gn = np.maximum(np.hypot(gx, gy), 1e-6)
            all_tx.append(gx / gn)
            all_ty.append(gy / gn)
        all_tx = np.concatenate(all_tx)
        all_ty = np.concatenate(all_ty)

        tree = cKDTree(np.column_stack([all_x, all_y]))
        R_bundle = 22.0
        sigma = 11.0

        lat_shift = _bundle_shift(tree, all_x, all_y, all_tx, all_ty, all_w, all_traj_id, all_s_val, R_bundle, sigma)
        moved_x = all_x - 0.65 * lat_shift * all_ty
        moved_y = all_y + 0.65 * lat_shift * all_tx
        moved_x[at_home], moved_y[at_home] = hx, hy

        offset = 0
        for t in trajs:
            n = len(t["x"])
            new_x = moved_x[offset:offset+n]
            new_y = moved_y[offset:offset+n]
            offset += n

            if n >= 7:
                sm_x = savgol_filter(new_x, window_length=5, polyorder=2)
                sm_y = savgol_filter(new_y, window_length=5, polyorder=2)
                sm_x[0], sm_x[-1] = new_x[0], new_x[-1]
                sm_y[0], sm_y[-1] = new_y[0], new_y[-1]
                new_x, new_y = sm_x, sm_y
            t["x"], t["y"] = new_x, new_y

    # 3. Discretize Bundled Ridge into Fine Graph G_fine
    R_node = 11.5
    all_bx = np.concatenate([t["x"] for t in trajs])
    all_by = np.concatenate([t["y"] for t in trajs])
    btree = cKDTree(np.column_stack([all_bx, all_by]))
    counts = btree.query_ball_point(np.column_stack([all_bx, all_by]), r=R_node, return_length=True)
    order = np.argsort(-counts)

    node_Arr = np.empty((len(all_bx) + 1, 2))
    node_Arr[0] = hx, hy
    n_nodes = 1
    for px, py in zip(all_bx[order].tolist(), all_by[order].tolist()):
        d = node_Arr[:n_nodes] - (px, py)
        if (d * d).sum(1).min() > R_node * R_node:
            node_Arr[n_nodes] = px, py
            n_nodes += 1
    node_Arr = node_Arr[:n_nodes].copy()

    fine_tree = cKDTree(node_Arr)
    _, snapped_ids = fine_tree.query(np.column_stack([all_bx, all_by]))
    members = np.bincount(snapped_ids, minlength=n_nodes)
    used = members > 0
    used[0] = False
    for axis, values in enumerate((all_bx, all_by)):
        node_Arr[used, axis] = np.bincount(snapped_ids, values, n_nodes)[used] / members[used]
    fine_tree = cKDTree(node_Arr)

    G_fine = nx.Graph()
    for nid in range(len(node_Arr)):
        G_fine.add_node(nid, pos=(node_Arr[nid, 0], node_Arr[nid, 1]))

    for t in trajs:
        pts_t = np.column_stack([t["x"], t["y"]])
        _, nids = fine_tree.query(pts_t)
        seq = [int(nids[0])]
        seq_pts = [[0]]
        for i_pt, nid in enumerate(nids[1:], start=1):
            nid = int(nid)
            if nid == seq[-1]:
                seq_pts[-1].append(i_pt)
            else:
                u, v = seq[-1], nid
                mx, my = 0.5 * (node_Arr[u, 0] + node_Arr[v, 0]), 0.5 * (node_Arr[u, 1] + node_Arr[v, 1])
                dm, mid_nid = fine_tree.query([mx, my])
                if mid_nid != u and mid_nid != v and dm < R_node * 0.85:
                    seq.append(int(mid_nid))
                    seq_pts.append([i_pt])
                seq.append(nid)
                seq_pts.append([i_pt])

        filtered_seq = [seq[0]]
        for k in range(1, len(seq) - 1):
            if seq[k - 1] == seq[k + 1] and len(seq_pts[k]) <= 2:
                continue
            if seq[k] != filtered_seq[-1]:
                filtered_seq.append(seq[k])
        if len(seq) > 1 and seq[-1] != filtered_seq[-1]:
            filtered_seq.append(seq[-1])

        for u, v in zip(filtered_seq[:-1], filtered_seq[1:]):
            if u != v:
                if G_fine.has_edge(u, v):
                    G_fine[u][v]["weight"] += 1
                else:
                    G_fine.add_edge(u, v, weight=1)

    # 4. Unified Iterative Topological Simplification
    def polygon_area(pts_xy):
        x_c, y_c = pts_xy[:, 0], pts_xy[:, 1]
        return 0.5 * abs(np.dot(x_c, np.roll(y_c, 1)) - np.dot(y_c, np.roll(x_c, 1)))

    def prune_non_terminal_spurs():
        changed_any = False
        alive = np.zeros(len(node_Arr), dtype=bool)
        alive[list(G_fine.nodes())] = True
        while True:
            topo_candidates = {n for n, d in G_fine.degree() if (d != 2 or n == 0) and d > 0}
            deg1_leaves = [n for n, d in G_fine.degree() if d == 1 and n != 0]
            pruned_any = False
            for leaf in deg1_leaves:
                if leaf not in G_fine:
                    continue
                chain = [leaf]
                curr = leaf
                prev = None
                length = 0.0
                while True:
                    nbrs = [n for n in G_fine.neighbors(curr) if n != prev]
                    if not nbrs:
                        break
                    nxt = nbrs[0]
                    length += np.hypot(node_Arr[curr, 0] - node_Arr[nxt, 0], node_Arr[curr, 1] - node_Arr[nxt, 1])
                    chain.append(nxt)
                    if nxt in topo_candidates:
                        break
                    prev, curr = curr, nxt
                d_term, _ = true_term_tree.query(node_Arr[leaf])
                alive[chain[:-1]] = False
                others = node_Arr[alive] - node_Arr[leaf]
                min_dist_other = np.hypot(others[:, 0], others[:, 1]).min() if len(others) else 999.0
                alive[chain[:-1]] = True
                is_true_term = (d_term <= 22.0) and (length >= 45.0) and (min_dist_other >= 35.0)
                if not is_true_term:
                    for n_del in chain[:-1]:
                        if n_del != 0 and G_fine.has_node(n_del):
                            G_fine.remove_node(n_del)
                            alive[n_del] = False
                    pruned_any = True
                    changed_any = True
            if not pruned_any:
                break
        return changed_any

    while True:
        step_changed = False
        if prune_non_terminal_spurs():
            step_changed = True

        cycles = nx.cycle_basis(G_fine)
        sliver_cycles = []
        for cyc in cycles:
            pts_c = node_Arr[cyc]
            perim = sum(np.hypot(pts_c[i, 0] - pts_c[(i+1)%len(cyc), 0],
                                 pts_c[i, 1] - pts_c[(i+1)%len(cyc), 1]) for i in range(len(cyc)))
            area = polygon_area(pts_c)
            avg_width = area / max(perim * 0.5, 1e-6)
            if perim < 140.0 or (perim < 380.0 and avg_width < 28.0):
                sliver_cycles.append((perim, cyc))
        if sliver_cycles:
            sliver_cycles.sort(key=lambda x: x[0])
            _, cyc = sliver_cycles[0]
            cyc_edges = [(cyc[i], cyc[(i+1)%len(cyc)]) for i in range(len(cyc))]
            cyc_edges.sort(key=lambda e: (G_fine[e[0]][e[1]]["weight"],
                                          -np.hypot(node_Arr[e[0],0]-node_Arr[e[1],0], node_Arr[e[0],1]-node_Arr[e[1],1])))
            G_fine.remove_edge(*cyc_edges[0])
            prune_non_terminal_spurs()
            step_changed = True
            continue

        topo_nodes_curr = {n for n, d in G_fine.degree() if (d != 2 or n == 0) and d > 0}
        deg3_set = {n for n, d in G_fine.degree() if d >= 3 or n == 0}
        merged_any = False
        for u in sorted(deg3_set):
            if u not in G_fine:
                continue
            for nbr in list(G_fine.neighbors(u)):
                chain = [u, nbr]
                curr, prev = nbr, u
                dist_chain = np.hypot(node_Arr[u, 0] - node_Arr[nbr, 0], node_Arr[u, 1] - node_Arr[nbr, 1])
                while curr not in topo_nodes_curr and dist_chain <= 34.0:
                    nbrs = [n for n in G_fine.neighbors(curr) if n != prev]
                    if not nbrs:
                        break
                    nxt = nbrs[0]
                    dist_chain += np.hypot(node_Arr[curr, 0] - node_Arr[nxt, 0], node_Arr[curr, 1] - node_Arr[nxt, 1])
                    chain.append(nxt)
                    prev, curr = curr, nxt
                if curr in deg3_set and curr != u and dist_chain <= 34.0:
                    keep_n, rem_n = (u, curr) if u == 0 else ((curr, u) if curr == 0 else (u, curr))
                    if keep_n != 0:
                        node_Arr[keep_n] = 0.5 * (node_Arr[keep_n] + node_Arr[rem_n])
                    for mid_n in chain[1:-1]:
                        if G_fine.has_node(mid_n):
                            G_fine.remove_node(mid_n)
                    for r_nbr in list(G_fine.neighbors(rem_n)):
                        if r_nbr != keep_n:
                            w = G_fine[rem_n][r_nbr]["weight"]
                            if G_fine.has_edge(keep_n, r_nbr):
                                G_fine[keep_n][r_nbr]["weight"] += w
                            else:
                                G_fine.add_edge(keep_n, r_nbr, weight=w)
                    if G_fine.has_node(rem_n):
                        G_fine.remove_node(rem_n)
                    merged_any = True
                    step_changed = True
                    break
            if merged_any:
                break

        if not step_changed:
            break

    # 5. Extract Topological Vertices & Chains
    topo_nodes = sorted([n for n, d in G_fine.degree() if (d != 2 or n == 0) and d > 0])
    topo_set = set(topo_nodes)

    visited_edges = set()
    topo_chains = []
    for u in topo_nodes:
        for nbr in G_fine.neighbors(u):
            edge_key = (min(u, nbr), max(u, nbr))
            if edge_key in visited_edges:
                continue
            chain = [u, nbr]
            visited_edges.add(edge_key)
            curr = nbr
            prev = u
            while curr not in topo_set:
                nbrs = [n for n in G_fine.neighbors(curr) if n != prev]
                if not nbrs:
                    break
                nxt = nbrs[0]
                ek = (min(curr, nxt), max(curr, nxt))
                if ek in visited_edges:
                    break
                visited_edges.add(ek)
                chain.append(nxt)
                prev, curr = curr, nxt
            topo_chains.append(chain)

    # 6. Refine Each Edge Curve by Local Normal Cross-Section Averaging
    all_ox = np.concatenate([t["orig_x"] for t in trajs])
    all_oy = np.concatenate([t["orig_y"] for t in trajs])
    all_ow = np.concatenate([1.0 / np.maximum(t["a"], 3.0)**2 for t in trajs])
    all_otx, all_oty = [], []
    for t in trajs:
        gx = np.gradient(t["orig_x"])
        gy = np.gradient(t["orig_y"])
        gn = np.maximum(np.hypot(gx, gy), 1e-6)
        all_otx.append(gx / gn)
        all_oty.append(gy / gn)
    all_otx = np.concatenate(all_otx)
    all_oty = np.concatenate(all_oty)
    orig_tree = cKDTree(np.column_stack([all_ox, all_oy]))

    node_id_map = {old_id: idx for idx, old_id in enumerate(topo_nodes)}
    vertices_out = []
    for old_id in topo_nodes:
        deg = int(G_fine.degree(old_id))
        vlat, vlon = xy_to_latlon(node_Arr[old_id, 0], node_Arr[old_id, 1])
        vtype = "home" if old_id == 0 else ("terminal" if deg == 1 else "junction")
        vertices_out.append({
            "id": node_id_map[old_id],
            "lat": round(vlat, 6),
            "lon": round(vlon, 6),
            "degree": deg,
            "type": vtype
        })

    edges_data = []
    for e_idx, chain in enumerate(topo_chains):
        cx = node_Arr[chain, 0]
        cy = node_Arr[chain, 1]
        s_chain = np.insert(np.cumsum(np.hypot(np.diff(cx), np.diff(cy))), 0, 0.0)
        total_l = max(float(s_chain[-1]), 1e-6)
        n_skel = max(int(np.round(total_l / 3.5)) + 1, 5)
        s_grid = np.linspace(0, total_l, n_skel)
        sk_x = np.interp(s_grid, s_chain, cx)
        sk_y = np.interp(s_grid, s_chain, cy)

        if n_skel >= 7:
            wlen = min(n_skel if n_skel % 2 == 1 else n_skel - 1, 9)
            if wlen >= 5:
                sx = savgol_filter(sk_x, window_length=wlen, polyorder=2)
                sy = savgol_filter(sk_y, window_length=wlen, polyorder=2)
                sx[0], sx[-1] = cx[0], cx[-1]
                sy[0], sy[-1] = cy[0], cy[-1]
                sk_x, sk_y = sx, sy

        for _ in range(2):
            gx = np.gradient(sk_x)
            gy = np.gradient(sk_y)
            gn = np.maximum(np.hypot(gx, gy), 1e-6)
            tx_s = gx / gn
            ty_s = gy / gn
            nx_s = -ty_s
            ny_s = tx_s

            nbs = orig_tree.query_ball_point(np.column_stack([sk_x, sk_y]), r=16.0)
            lat_shifts = np.zeros(n_skel)
            for i in range(1, n_skel - 1):
                nb = np.array(nbs[i], dtype=int)
                if len(nb) == 0:
                    continue
                dots = np.abs(all_otx[nb] * tx_s[i] + all_oty[nb] * ty_s[i])
                dx_p = all_ox[nb] - sk_x[i]
                dy_p = all_oy[nb] - sk_y[i]
                long_dist = np.abs(dx_p * tx_s[i] + dy_p * ty_s[i])
                lat_dist = dx_p * nx_s[i] + dy_p * ny_s[i]
                mask = (dots > 0.6) & (long_dist <= 5.0) & (np.abs(lat_dist) <= 15.0)
                if not np.any(mask):
                    continue
                ld = lat_dist[mask]
                wd = all_ow[nb[mask]]
                med_l = np.median(ld)
                rob_w = wd * np.exp(-((ld - med_l) / 7.5)**2)
                lat_shifts[i] = np.sum(ld * rob_w) / np.sum(rob_w)

            sk_x = sk_x + 0.75 * lat_shifts * nx_s
            sk_y = sk_y + 0.75 * lat_shifts * ny_s
            if n_skel >= 7:
                wlen = min(n_skel if n_skel % 2 == 1 else n_skel - 1, 11)
                if wlen >= 5:
                    sx = savgol_filter(sk_x, window_length=wlen, polyorder=2)
                    sy = savgol_filter(sk_y, window_length=wlen, polyorder=2)
                    sx[0], sx[-1] = cx[0], cx[-1]
                    sy[0], sy[-1] = cy[0], cy[-1]
                    sk_x, sk_y = sx, sy

        edges_data.append({
            "id": e_idx,
            "u": node_id_map[chain[0]],
            "v": node_id_map[chain[-1]],
            "length_m": round(total_l, 1),
            "avg_x": sk_x,
            "avg_y": sk_y,
            "coords": xy_arr_to_latlon_list(sk_x, sk_y),
            "passages": []
        })

    # Map original trajectories onto averaged edge curves to extract exact [t_start_ms, t_end_ms] passages
    if edges_data:
        skel_pts = np.vstack([np.column_stack([ed["avg_x"], ed["avg_y"]]) for ed in edges_data])
        skel_edge_id = np.concatenate([np.full(len(ed["avg_x"]), ed["id"], dtype=int) for ed in edges_data])
        skel_s_norm = np.concatenate([np.linspace(0, 1, len(ed["avg_x"])) for ed in edges_data])
        skel_tree = cKDTree(skel_pts)

        for t_idx, t in enumerate(trajs):
            ox, oy, ot = t["orig_x"], t["orig_y"], t["t"]
            _, s_idxs = skel_tree.query(np.column_stack([ox, oy]))
            e_ids = skel_edge_id[s_idxs]
            s_vals = skel_s_norm[s_idxs]
            for i in range(1, len(e_ids) - 1):
                if e_ids[i - 1] == e_ids[i + 1] and e_ids[i] != e_ids[i - 1]:
                    e_ids[i] = e_ids[i - 1]
            changes = np.where(np.diff(e_ids) != 0)[0] + 1
            runs = np.split(np.arange(len(e_ids)), changes)
            for idx_r, r in enumerate(runs):
                if len(r) < 2:
                    continue
                eid = int(e_ids[r[0]])
                ed_len = max(float(edges_data[eid]["length_m"]), 1.0)
                # Extend boundaries by 1 sample to meet adjacent edge transitions seamlessly in time
                i_start = r[0] - 1 if r[0] > 0 else r[0]
                i_end = r[-1]
                s0 = float(s_vals[r[0]])
                s1 = float(s_vals[r[-1]])
                snap_m_start = 45.0 if idx_r > 0 else 25.0
                snap_m_end = 45.0 if idx_r < len(runs) - 1 else 25.0
                if s0 * ed_len <= snap_m_start:
                    s0 = 0.0
                elif (1.0 - s0) * ed_len <= snap_m_start:
                    s0 = 1.0
                if s1 * ed_len <= snap_m_end:
                    s1 = 0.0
                elif (1.0 - s1) * ed_len <= snap_m_end:
                    s1 = 1.0
                t_start_ms = int(round(ot[i_start] * 1000.0))
                t_end_ms = int(round(ot[i_end] * 1000.0))
                if t_end_ms > t_start_ms and abs(s1 - s0) * ed_len >= 4.0:
                    edges_data[eid]["passages"].append({
                        "t_start": t_start_ms,
                        "t_end": t_end_ms,
                        "s_start": round(s0, 4),
                        "s_end": round(s1, 4),
                        "dir": 1 if s1 >= s0 else -1
                    })

    edges_out = []
    for ed in edges_data:
        edges_out.append({
            "id": ed["id"],
            "u": ed["u"],
            "v": ed["v"],
            "length_m": ed["length_m"],
            "coords": ed["coords"],
            "passages": ed["passages"]
        })

    return {
        "vertices": vertices_out,
        "edges": edges_out,
        "movement_intervals": movement_intervals
    }


CACHE_VERSION = 7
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


def get_cached_or_build_graph(filename, signature, load_points):
    """
    Caches computed topological graphs in desktop/.graph_cache.json. The signature contains the size and time of
    the track files, so an unchanged graph is returned without reading the measurements at all.
    """
    entries = _read_cache()
    entry = entries.pop(filename, None)
    if entry and entry["signature"] == signature:
        return entry["graph"]

    graph_res = build_topological_graph(load_points())
    for k in list(entries)[:max(0, len(entries) - CACHE_ENTRIES + 1)]:
        del entries[k]
    entries[filename] = {"signature": signature, "graph": graph_res}
    try:
        with open(_cache_path(), "w", encoding="utf-8") as f:
            json.dump({"version": CACHE_VERSION, "entries": entries}, f, separators=(",", ":"))
    except OSError:
        pass
    return graph_res
