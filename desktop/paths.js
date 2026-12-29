/**
 * Urejanje poti: barve, brisanje, risanje manjkajočih povezav, radirka in vozlišča.
 * Vsak poseg se pošlje strežniku (/api/edits), ki vrne popravljeni graf; surove meritve ostanejo nedotaknjene.
 */

// --- Parametri ---
const PATH_COLORS = {
  blue: PATH_COLOR,
  green: "#35e04a",
  yellow: "#ffe600",
  orange: "#ff9100",
  red: "#ff2020",
  danger: "#ff2020",
  gray: "#a6a6a6"
};
const OPEN_VERTEX_COLOR = "#b04cff";
const PICK_PX = 10;            // razdalja klika od poti ali vozlišča
const SNAP_VERTEX_PX = 13;     // med risanjem in brisanjem
const DRAW_STEP_PX = 4;
const DANGER_SPACING_M = 120;  // razmik znakcev za nevarnost
const MIN_STROKE_M = 2;

const WARNING_SVG = '<svg viewBox="0 0 16 15" width="16" height="15"><path d="M8 1 15 14H1z" fill="#ffd600" stroke="#000" stroke-width="1.2" stroke-linejoin="round"/><path d="M8 5.2v4.4M8 11v1.4" stroke="#000" stroke-width="1.7"/></svg>';

const TRASH_SVG = '<svg viewBox="0 0 16 16" width="14" height="14"><path d="M2.5 4h11M6 4V2.5h4V4M4 4l.7 9.5h6.6L12 4M6.7 6.5v4.5M9.3 6.5v4.5" fill="none" stroke="currentColor" stroke-width="1.4"/></svg>';

let pathsLayer = null;         // ustaljene poti vseh barv
let pathsCanvas = null;
let editCanvas = null;
let editOverlayLayer = null;   // izbrana pot in predogled poteze
let pathTool = null;           // null | "draw" | "erase"
let pathMenuTarget = null;     // { edge } ali { vertex }
let stroke = null;             // poteza v teku

function edgeKey(edge) {
  return `${edge.color || "blue"}${edge.dashed ? "-" : ""}`;
}

function drawPathEdges(edges) {
  pathsLayer.clearLayers();
  const groups = new Map();
  for (const edge of edges) {
    const key = edgeKey(edge);
    if (!groups.has(key)) groups.set(key, { edge, lines: [] });
    groups.get(key).lines.push(edge.coords);
  }
  for (const { edge, lines } of groups.values()) {
    pathsLayer.addLayer(L.polyline(lines, {
      renderer: pathsCanvas,
      pane: "pathsPane",
      color: PATH_COLORS[edge.color] || PATH_COLOR,
      weight: trajectoryWeight,
      opacity: 0.95,
      dashArray: edge.dashed ? `${trajectoryWeight * 2.5} ${trajectoryWeight * 2.5}` : null,
      lineCap: edge.dashed ? "butt" : "round",
      interactive: false
    }));
    if (edge.color === "danger") {
      lines.forEach(line => warningPositions(line).forEach(p => pathsLayer.addLayer(L.marker(p, {
        icon: L.divIcon({ className: "path-warning-icon", html: WARNING_SVG, iconSize: [16, 15], iconAnchor: [8, 8] }),
        interactive: false
      }))));
    }
  }
}

function lineLengths(line) {
  const s = [0];
  for (let i = 1; i < line.length; i++) {
    s.push(s[i - 1] + haversineDistance(line[i - 1][0], line[i - 1][1], line[i][0], line[i][1]));
  }
  return s;
}

function warningPositions(line) {
  const s = lineLengths(line);
  const total = s[s.length - 1];
  const n = Math.max(1, Math.round(total / DANGER_SPACING_M));
  const out = [];
  for (let k = 0, i = 0; k < n; k++) {
    const at = (k + 0.5) * total / n;
    while (i < s.length - 2 && s[i + 1] < at) i++;
    const f = (at - s[i]) / Math.max(s[i + 1] - s[i], 1e-9);
    out.push([line[i][0] + f * (line[i + 1][0] - line[i][0]), line[i][1] + f * (line[i + 1][1] - line[i][1])]);
  }
  return out;
}

/* ---------- Iskanje poti in vozlišč pod kazalcem ---------- */

/** Položaj miške v okviru zemljevida; upošteva tudi zemljevid, obrnjen v smeri gibanja. */
function mapPoint(ev) {
  const el = map.getContainer();
  const r = el.getBoundingClientRect();
  const dx = ev.clientX - (r.left + r.right) / 2;
  const dy = ev.clientY - (r.top + r.bottom) / 2;
  const a = (isHeadingMode ? currentHeadingAngle : 0) * Math.PI / 180;
  return L.point(el.offsetWidth / 2 + dx * Math.cos(a) - dy * Math.sin(a),
                 el.offsetHeight / 2 + dx * Math.sin(a) + dy * Math.cos(a));
}

function projectOnEdge(edge, pt) {
  let best = { d: Infinity };
  let prev = map.latLngToContainerPoint(edge.coords[0]);
  for (let i = 1; i < edge.coords.length; i++) {
    const cur = map.latLngToContainerPoint(edge.coords[i]);
    const vx = cur.x - prev.x, vy = cur.y - prev.y;
    const f = Math.max(0, Math.min(1, ((pt.x - prev.x) * vx + (pt.y - prev.y) * vy) / (vx * vx + vy * vy || 1)));
    const d = Math.hypot(pt.x - prev.x - f * vx, pt.y - prev.y - f * vy);
    if (d < best.d) {
      const a = edge.coords[i - 1], b = edge.coords[i];
      best = { d, s: i - 1 + f, latlng: [a[0] + f * (b[0] - a[0]), a[1] + f * (b[1] - a[1])] };
    }
    prev = cur;
  }
  return best;
}

function visibleEdges() {
  return useGraphBundling && currentGraph && currentGraph.edges ? currentGraph.edges : [];
}

function pickEdge(pt, maxPx) {
  let best = null;
  for (const edge of visibleEdges()) {
    const hit = projectOnEdge(edge, pt);
    if (hit.d <= maxPx && (!best || hit.d < best.d)) best = { ...hit, edge };
  }
  return best;
}

/** Vozlišče z dvema povezavama, ki ga ni postavil uporabnik (npr. začetek samodejne sive ceste). */
function isHiddenVertex(v) {
  return v.type === "joint" && !v.open && !v.kept;
}

function pickVertex(pt, maxPx) {
  if (!useGraphBundling || !currentGraph || !currentGraph.vertices) return null;
  let best = null;
  for (const v of currentGraph.vertices) {
    if (isHiddenVertex(v)) continue;
    const d = map.latLngToContainerPoint([v.lat, v.lon]).distanceTo(pt);
    if (d <= maxPx && (!best || d < best.d)) best = { d, vertex: v };
  }
  return best;
}

/** Konec poteze: vozlišče ("v"), sredina poti ("e") ali prosto (""). */
function snapPoint(pt) {
  const v = pickVertex(pt, SNAP_VERTEX_PX);
  if (v) return { kind: "v", latlng: [v.vertex.lat, v.vertex.lon] };
  const e = pickEdge(pt, PICK_PX);
  if (e) return { kind: "e", latlng: e.latlng };
  const ll = map.containerPointToLatLng(pt);
  return { kind: "", latlng: [ll.lat, ll.lng] };
}

/* ---------- Pošiljanje posegov ---------- */

// Posegi se pošiljajo zaporedno, da hiter naslednji klik ne dela na zastarelem grafu.
let editQueue = Promise.resolve();

function sendEdits(ops) {
  editQueue = editQueue.then(() => postEdits(ops));
}

async function postEdits(ops) {
  const now = Date.now();
  const body = ops.map((op, i) => ({ id: crypto.randomUUID(), t: now + i, ...op }));
  try {
    const select = document.getElementById("trackSelect");
    const file = (select && select.value) || "__ALL__";
    const res = await fetch(`/api/edits/${encodeURIComponent(file)}`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ops: body })
    });
    const graph = await res.json();
    if (!res.ok) throw new Error(graph.error || res.status);
    setGraph(graph);
  } catch (err) {
    flashCenterIndicator(`${t("toast_edit_failed")} ${err.message}`);
  }
}

function undoEdit(redo) {
  const target = currentGraph && currentGraph.history && currentGraph.history[redo ? "redo" : "undo"];
  if (target) sendEdits([{ op: "undo", target }]);
}

/** Izpusti točke, ki od ravne črte odstopajo manj kot meter. */
function simplifyLine(line) {
  const ky = 111195, kx = ky * Math.cos(line[0][0] * Math.PI / 180);
  const p = line.map(c => L.point(c[1] * kx, c[0] * ky));
  return L.LineUtil.simplify(p, 0.7).map(q => [+(q.y / ky).toFixed(6), +(q.x / kx).toFixed(6)]);
}

function editVertex(lat, lon, state) {
  sendEdits([{ op: "vertex", lat, lon, state }]);
}

function editEdge(edge, change) {
  sendEdits([{ ...change, line: simplifyLine(edge.coords), ends: ["v", "v"] }]);
}

/* ---------- Meni ob kliku ---------- */

function onMapClickForPaths(e) {
  closePathMenu();
  if (pathTool || !useGraphBundling) return;
  const pt = mapPoint(e.originalEvent);
  const v = pickVertex(pt, PICK_PX);
  const hit = v || pickEdge(pt, PICK_PX);
  if (hit) openPathMenu(hit, e.originalEvent);
}

function openPathMenu(hit, ev) {
  pathMenuTarget = hit;
  const menu = document.getElementById("pathMenu");
  menu.innerHTML = "";
  const button = (cls, title, html, onClick, active) => {
    const b = document.createElement("button");
    b.className = `path-btn ${cls}${active ? " active" : ""}`;
    b.title = title;
    b.innerHTML = html;
    b.addEventListener("click", () => { closePathMenu(); onClick(); });
    menu.appendChild(b);
  };

  if (hit.vertex) {
    const v = hit.vertex;
    button("dot normal", t("vertex_done"), "", () => editVertex(v.lat, v.lon, "done"), !v.open);
    button("dot open", t("vertex_open"), "", () => editVertex(v.lat, v.lon, "open"), v.open);
    if (v.type === "joint") button("trash", t("vertex_delete"), TRASH_SVG, () => editVertex(v.lat, v.lon, "remove"));
  } else {
    const { edge, latlng } = hit;
    for (const color of ["blue", "green", "yellow", "orange", "red", "danger"]) {
      const hex = PATH_COLORS[color];
      button("swatch", t(`path_${color}`), `<i style="background:${hex}"></i>${color === "danger" ? WARNING_SVG : ""}`,
        () => editEdge(edge, { op: "style", color, dashed: !!edge.dashed }), edge.color === color);
    }
    button("dashed", t("path_dashed"), "<i></i>",
      () => editEdge(edge, { op: "style", color: edge.color === "gray" ? "blue" : edge.color, dashed: !edge.dashed }), edge.dashed);
    button("dot normal", t("vertex_add"), "", () => editVertex(...latlng, "node"));
    button("dot open", t("vertex_open_here"), "", () => editVertex(...latlng, "open"));
    button("trash", t("path_delete"), TRASH_SVG, () => editEdge(edge, { op: "erase" }));
    editOverlayLayer.addLayer(L.polyline(edge.coords, {
      renderer: editCanvas, pane: "editPane", color: "#ffffff", weight: trajectoryWeight + 5, opacity: 0.45, interactive: false
    }));
  }
  menu.style.display = "flex";
  const { width, height } = menu.getBoundingClientRect();
  menu.style.left = `${Math.max(4, Math.min(window.innerWidth - width - 4, ev.clientX - width / 2))}px`;
  menu.style.top = `${Math.max(4, ev.clientY - height - 12)}px`;
  document.getElementById("proximityTooltip").style.display = "none";
}

function closePathMenu() {
  if (!pathMenuTarget) return;
  pathMenuTarget = null;
  document.getElementById("pathMenu").style.display = "none";
  editOverlayLayer.clearLayers();
}

/* ---------- Svinčnik in radirka ---------- */

function setPathTool(tool) {
  closePathMenu();
  cancelStroke();
  pathTool = pathTool === tool ? null : tool;
  document.getElementById("btnToolDraw").classList.toggle("active", pathTool === "draw");
  document.getElementById("btnToolErase").classList.toggle("active", pathTool === "erase");
  map.getContainer().classList.toggle("path-tool", !!pathTool);
  map.dragging[pathTool ? "disable" : "enable"]();
  document.getElementById("proximityTooltip").style.display = "none";
  proximityMarker.setOpacity(0);
}

function cancelStroke() {
  stroke = null;
  editOverlayLayer.clearLayers();
}

function onToolDown(ev) {
  if (!pathTool || ev.button !== 0 || !useGraphBundling || !currentGraph) return;
  const pt = mapPoint(ev);
  if (pathTool === "draw") {
    const start = snapPoint(pt);
    stroke = { start, line: [start.latlng], last: pt };
  } else {
    const hit = pickEdge(pt, PICK_PX + 4);
    if (!hit) return;
    const s = snapToEnd(hit, pt);
    stroke = { edge: hit.edge, from: s, to: s };
  }
  ev.preventDefault();
}

/** Na koncu poti se radirka prime vozlišča. Vrne mesto na poti kot zvezni indeks koordinat. */
function snapToEnd(hit, pt) {
  const c = hit.edge.coords;
  const near = i => map.latLngToContainerPoint(c[i]).distanceTo(pt);
  if (Math.min(near(0), near(c.length - 1)) <= SNAP_VERTEX_PX) return near(0) < near(c.length - 1) ? 0 : c.length - 1;
  return hit.s;
}

function onToolMove(ev) {
  if (!stroke) return;
  const pt = mapPoint(ev);
  if (stroke.edge) {
    stroke.to = snapToEnd({ ...projectOnEdge(stroke.edge, pt), edge: stroke.edge }, pt);
  } else if (pt.distanceTo(stroke.last) >= DRAW_STEP_PX) {
    const ll = map.containerPointToLatLng(pt);
    stroke.line.push([ll.lat, ll.lng]);
    stroke.last = pt;
  }
  const line = stroke.edge ? strokeSlice() : stroke.line;
  editOverlayLayer.clearLayers();
  if (line.length < 2) return;
  editOverlayLayer.addLayer(L.polyline(line, stroke.edge
    ? { renderer: editCanvas, pane: "editPane", color: "#ff2020", weight: trajectoryWeight + 4, opacity: 0.9, interactive: false }
    : { renderer: editCanvas, pane: "editPane", color: "#ffffff", weight: trajectoryWeight, opacity: 0.95, interactive: false }));
}

function strokeSlice() {
  const last = stroke.edge.coords.length - 1;
  return sliceEdgeCoords(stroke.edge.coords, Math.min(stroke.from, stroke.to) / last, Math.max(stroke.from, stroke.to) / last);
}

function onToolUp(ev) {
  if (!stroke) return;
  const done = stroke;
  if (done.edge) {
    const line = strokeSlice();
    const last = done.edge.coords.length - 1;
    const end = s => (s <= 0 || s >= last) ? "v" : "e";
    cancelStroke();
    if (line.length >= 2 && lineLengths(line).pop() >= MIN_STROKE_M) {
      sendEdits([{ op: "erase", line: simplifyLine(line), ends: [end(Math.min(done.from, done.to)), end(Math.max(done.from, done.to))] }]);
    }
    return;
  }
  const end = snapPoint(mapPoint(ev));
  cancelStroke();
  const inner = done.line.slice(1);
  // Zadnje točke ob prilepljenem koncu bi naredile kljukico.
  while (inner.length && map.latLngToContainerPoint(inner[inner.length - 1])
    .distanceTo(map.latLngToContainerPoint(end.latlng)) < SNAP_VERTEX_PX) inner.pop();
  const line = [done.start.latlng, ...smoothLine(inner), end.latlng];
  if (lineLengths(line).pop() < MIN_STROKE_M) return;
  sendEdits([{ op: "draw", line: simplifyLine(line), ends: [done.start.kind, end.kind], color: "blue", dashed: false }]);
}

/** Zgladi tresenje roke. */
function smoothLine(line) {
  let p = line;
  for (let k = 0; k < 3; k++) {
    p = p.map((c, i) => (i === 0 || i === p.length - 1) ? c
      : [0, 1].map(a => (p[i - 1][a] + 2 * c[a] + p[i + 1][a]) / 4));
  }
  return p;
}

function initPathEditor(forPaths, forEditing) {
  pathsCanvas = forPaths;
  editCanvas = forEditing;
  pathsLayer = L.layerGroup().addTo(map);
  editOverlayLayer = L.layerGroup().addTo(map);
  map.on("click", onMapClickForPaths);
  map.on("dblclick movestart zoomstart", closePathMenu);
  map.getContainer().addEventListener("mousedown", onToolDown);
  window.addEventListener("mousemove", onToolMove);
  window.addEventListener("mouseup", onToolUp);
  document.getElementById("btnToolDraw").addEventListener("click", () => setPathTool("draw"));
  document.getElementById("btnToolErase").addEventListener("click", () => setPathTool("erase"));
}

/** Bližnjice urejevalnika; vrne true, če je tipko obdelal. */
function handlePathKey(e) {
  const key = e.key.toLowerCase();
  if (e.key === "Escape") {
    if (!stroke && !pathMenuTarget && !pathTool) return false;
    if (stroke) cancelStroke();
    else if (pathMenuTarget) closePathMenu();
    else setPathTool(pathTool);
    return true;
  }
  if (e.ctrlKey && !e.altKey && (key === "z" || key === "y")) {
    undoEdit(key === "y" || e.shiftKey);
    return true;
  }
  if (e.ctrlKey || e.altKey || e.metaKey) return false;
  if (key === "r" || key === "e") {
    setPathTool(key === "r" ? "draw" : "erase");
    return true;
  }
  if (e.key === "Delete" && pathMenuTarget) {
    const { edge, vertex } = pathMenuTarget;
    if (vertex && vertex.type !== "joint") return false;
    closePathMenu();
    if (vertex) editVertex(vertex.lat, vertex.lon, "remove");
    else editEdge(edge, { op: "erase" });
    return true;
  }
  return false;
}
