# 🛰️ GPS Sequence

**GPS Sequence** is a full-stack, high-precision GPS tracking and visualization suite. It consists of:
1. **Android GPS Tracker**: A lightweight Kotlin background service that records high-frequency location fixes with local SQLite caching and automatic cloud synchronization.
2. **Google Apps Script Bridge**: A serverless endpoint that receives encrypted/batched GPS packets and appends them daily to `.jsonl` files in Google Drive.
3. **Desktop Satellite Viewer**: A hardware-accelerated interactive satellite web application with YouTube-style timeline scrubbing, vehicle follow & heading orientation modes, downsampling, and CSV export.

---

## 🌍 Language Support / Podpora za jezike

The entire suite (both the **Desktop Satellite Viewer** and the **Android Tracker mobile app**) provides full **bilingual support** with crisp vector flag icons:
- 🇸🇮 **Slovenščina**: Privzeto pri zagonu na `localhost` in v mobilni aplikaciji (markerji `OD` in `DO`, vmesnik in obvestila v slovenščini).
- 🇬🇧 **English**: Default on external/hosted deployments or selectable via the flag switch (markers `FR` and `TO`, English interface and notifications).
- High-resolution SVG / vector flag graphics for Slovenia and the United Kingdom ensure sharp rendering across all displays.
- Language preference is persisted on both platforms (`localStorage` on desktop, `SharedPreferences` on Android).

---

## ✨ Features

### 📱 Android Tracker (`android/`)
- **Foreground Location Service**: Continuous tracking with `FusedLocationProviderClient` even when the screen is locked or the app is minimized.
- **Offline Resilience**: Stores points in local SQLite database when cellular connectivity is unavailable.
- **Batch Synchronization**: Uploads all queued points at once every 15 minutes by default (`t2`), because every upload keeps the mobile radio on for much longer than the transfer itself. Pressing *Stop* uploads the remaining points immediately.
- **Battery-Friendly Recording**: The measurement rate (`t1`) never changes, but while no screen of the app is visible, fixes are delivered and written in 60-second batches, without a permanent wake lock.
- **GPS Pause While Still**: After 3 minutes without movement GPS is switched off. The phone's motion sensor and step detector, which run in the sensor chip, switch it back on when it moves; a network position every 5 minutes is the fallback. GPS never pauses while the app is on screen.
- **Map**: Satellite view (Esri World Imagery; the last 1500 viewed tiles, about 150 MB, are cached). Around home it uses a local copy of the Slovenian national orthophoto (© Geodetska uprava RS, DOF025, CC BY 4.0), prepared with `android/orodja/prenesi_satelit.py`, which also works offline. The map shows the usual paths in blue and, as a thinner, lighter line on top, the lightly smoothed path since the phone was last at home (at most one day back; when at home, the last outing). The offline OpenStreetMap map of Slovenia (Mapsforge, 240 MB) can be downloaded once and works without internet. Everything runs only while the map is open.
  The position is an arrow; the ⌖ button centres the map and keeps the walking direction up (tap again for north up, drag to stop following).
- **Off-Path Segments**: *Izven poti* (main screen and map) starts and stops a segment, then asks for its colour. If you forget to stop it, it ends by itself where you reach a path that is already mapped.
- **Unexplored Junctions**: The violet ● button (or a tap on a junction) marks a junction with paths still to be explored. When you later pass it along a new path, the app asks whether all its paths are now explored.
- All adjustable parameters are in `AppConfig.kt`.
- **Dynamic Configuration**: Adjustable sync interval, accuracy filter, and distance thresholds.

### 🌐 Desktop Satellite Viewer (`desktop/`)
- **YouTube-Style Scrubber & Dual Timeline Navigation**:
  - Drag the timeline scrubber to travel through time with real-time map marker interpolation.
  - Drag the range bar or handles (`OD`/`DO` in Slovenian, `FR`/`TO` in English) to narrow down playback windows.
  - **Alt + Mouse Wheel**: Zoom in/out on the time axis around the cursor.
  - **Mouse Wheel**: Pan the time window left/right.
  - **Double Click** on the time window: Instant zoom to full track span.
- **Intelligent Vehicle Camera**:
  - **Follow Mode (`Shift + Enter`)**: Keeps the active vehicle position centered on the map.
  - **Heading Mode (`Ctrl + Shift + Enter`)**: Smoothly rotates the satellite map to align with the direction of travel. Features an automatic noise threshold filter to prevent map jitter during stationary stops.
- **Same Map as on the Phone**: the usual paths and junctions (dark blue) are always visible, whatever time range is selected. The time range selects only the light blue track drawn over them, slightly smoothed and without standstills.
- **Finds Home by Itself**: home is the place where the phone spends the most time, anywhere in the world; nothing has to be entered. It is known after 3 hours in one place. GPS noise around it is then left out of the paths, and the paths are recomputed if you move.
- **Path Editing** (raw measurements are never changed):
  - Click a path for its menu: blue (usual), green, yellow, orange and red (off path, from very easy to very hard), red with a warning sign (dangerous), gray (road for cars only), dashed (walkable only part of the year), a white dot (plain vertex, splits the path so that its parts can have different colors), a violet dot (an unexplored path branches off here) and delete.
  - Click a vertex to mark it explored (white) or unexplored (violet). A vertex in the middle of a path can also be deleted (`Delete`): the path is joined and takes the color of its longer part. The program never adds such vertices to the computed paths by itself; they appear only where you place them or where two of your colors meet.
  - Pencil (`R`) draws a missing connection, eraser (`E`) removes part of a path; junctions are added and removed accordingly. `Ctrl+Z` / `Ctrl+Y` undo and redo.
  - Motorways and other car-only roads are gray automatically, exceptions can be set by hand (`skupno/ceste_avtomobili.json`, © OpenStreetMap contributors, refreshed with `python desktop/prenesi_ceste.py`); gaps up to 350 m between two prohibited sections of the same road are filled.
  - Edits are a separate log in the Drive folder `gps_sequence_popravki`, shared with the phone and re-applied whenever the paths are recomputed. Rules and parameters are in `path_edits.py`; `PathEdits.kt` applies the same ones on the phone.
- **Fast with Long Histories**:
  - The browser receives only points recorded while moving (`walk_store.py`), not the raw files. They are cached per file in `desktop/.walk_cache`, so only new measurements are read again.
  - Points that cannot be told apart on the screen are skipped; the point limit (1,000 to 10,000, or All) makes the light blue track coarser if needed.
- **Data Export & Inspection**:
  - **CSV Export**: Exports all raw measurements of the active time slice, including standstills, into a 4-column CSV (`time_utc,latitude,longitude,altitude_m`) using the native Windows Save File Picker.
  - **Proximity Hover**: Interactive tooltip showing precise timestamp, latitude, longitude, altitude, speed, and accuracy.
  - **Double Click on Point**: Modal dialog to copy (t, lat, lon) triplets, raw coordinates, or full JSON.
- **Map Layers**: Google Satellite Hybrid, Pure Google Satellite, Esri World Imagery, and OpenStreetMap.

---

## ⌨️ Keyboard Shortcuts

| Shortcut | Action |
| :--- | :--- |
| <kbd>Space</kbd> | Play / Pause playback |
| <kbd>S</kbd> | Slow down playback speed |
| <kbd>D</kbd> | Speed up playback speed |
| <kbd>Shift</kbd> + <kbd>Enter</kbd> | Toggle Follow vehicle mode (Center) |
| <kbd>Ctrl</kbd> + <kbd>Shift</kbd> + <kbd>Enter</kbd> | Toggle Heading orientation mode |
| <kbd>Alt</kbd> + <kbd>Scroll</kbd> | Zoom timeline time axis in / out |
| <kbd>Scroll</kbd> | Pan timeline left / right |
| Click on a path | Colour, dashed, delete |
| <kbd>R</kbd> / <kbd>E</kbd> | Draw a missing path / eraser |
| <kbd>Ctrl</kbd> + <kbd>Z</kbd> / <kbd>Y</kbd> | Undo / redo a path edit |
| <kbd>M</kbd> | Open / Close settings menu drawer |
| <kbd>Esc</kbd> | Close opened dialogs or drawer |
| Double-click on track | Open point coordinate copy dialog |

---

## 🚀 Quick Start

### 1. Launching the Desktop Viewer
Requirements: **Python 3.8+** and any modern web browser.

#### Windows (Instant Launch):
Double-click `Zazeni_GPS_Viewer.vbs` in the root folder. It starts the local Python server in the background and opens `http://localhost:8050` directly in your default browser.

#### Manual Terminal Launch:
```bash
python desktop/server.py
```
Then navigate to: [http://localhost:8050](http://localhost:8050)

### 2. Google Apps Script Setup
1. Open Google Drive and create a new **Google Apps Script** project.
2. Paste the code from `google-apps-script/Code.js`.
3. Deploy as **Web App** (Execute as: *Me*, Who has access: *Anyone*).
4. Copy the deployment URL into the Android app settings.
5. See `google-apps-script/NAVODILA_GOOGLE_DRIVE.md` for step-by-step instructions.

### 3. Building the Android Tracker
1. Open the `android/` directory in **Android Studio** (Koala / Ladybug or newer).
2. Sync Gradle dependencies.
3. Build and install the APK on your Android device (`Build > Build APK(s)`).
4. Grant *Precise Location* and *Background Location* permissions.
5. On Xiaomi (MIUI) phones, enable **Autostart** for GPS Sequence. Without it, the system does not restart tracking after it has closed the app; tracking then resumes only when the app is opened.

---

## 📁 Repository Structure

```
GPS Sequence/
├── android/                   # Android Studio tracker project (Kotlin)
│   ├── app/
│   │   └── src/main/java/com/gpssequence/tracker/
│   ├── build.gradle.kts
│   └── settings.gradle.kts
├── desktop/                   # Satellite web viewer
│   ├── index.html             # UI layout & responsive dialogs
│   ├── style.css              # Dark theme styling & timeline design
│   ├── viewer.js              # Leaflet engine, i18n, timeline & downsampling
│   ├── paths.js               # Path editing: menu, pencil, eraser
│   ├── server.py              # Local HTTP API server
│   ├── path_network.py        # Path network from all walks (same method as on the phone)
│   ├── graph_cache.py         # Cache of the computed network
│   ├── walk_store.py          # Smoothed track of all movements
│   ├── path_edits.py          # Manual edits applied to the network
│   ├── zazeni_pregledovalnik.bat # Batch startup script
│   └── tracks/                # Recorded .jsonl track files
├── skupno/                    # Data used by both the phone and the desktop
├── google-apps-script/        # Cloud synchronization backend
│   ├── Code.js                # Apps Script receiver endpoint
│   └── NAVODILA_GOOGLE_DRIVE.md # Cloud setup instructions
├── Zazeni_GPS_Viewer.vbs      # Silent background launcher
├── .gitignore
└── README.md
```

---

## 💡 Ideas for Later

### Smaller measurement files

Not implemented. Sizes were computed on 29 December 2026 from all real measurements (4 October to 28 December 2026: 1.70 million points, 285 MB, 168 bytes per point). The yearly figures assume the same pace.

| Variant | Size | Saving | Per year |
| :--- | ---: | ---: | ---: |
| Now | 285 MB | | 1.2 GB |
| A. Shorter records | 168 MB | 41 % | 0.7 GB |
| B. Standstills replaced by one point | 34 MB | 88 % | 0.15 GB |
| A and B together | 20 MB | 93 % | 0.09 GB |

- **A. Shorter records**: leave out `id` and `time_utc` (the same time is already in `time_ms`) and round altitude and accuracy to 0.1 m, speed to 0.01 m/s and bearing to 1°. The files stay readable text.
- **B. Standstills replaced by one point**: keep all points inside the movement intervals (the blue bars on the timeline) and 60 s on each side. Replace each standstill between them with one point: the position averaged with weights `1/acc²`, the middle time, and the number of merged points (`n`).

Only 12 % of the points so far fall within the kept intervals. The GPS pause during standstills, added on 28 December 2026, already prevents most of the remaining ones. On that day 88 % of the points were kept, so B would save only 12 % and A and B together 47 %. B is therefore mainly useful for cleaning up older files.

Before implementing B:

- The averaged position is not free of error. GPS errors last for minutes to hours, so they do not average out: averages of standstills at home longer than about half an hour are typically 5 m apart from their common centre (10 % are more than 14 m away), compared with a scatter of about 15 m for single points.
- Home is recognised by the time spent there, not by the number of points, so merging standstills does not affect it.
- Movements that the interval criterion misses, such as very short or slow walks near home, would be lost for good. Keep a copy of the original files.
- Merge only completed days, so that a file is not rewritten while the phone is still adding to it.

---

## 📄 License
MIT License. Developed for high-precision GPS tracking, trajectory analysis, and navigation research.
