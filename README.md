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
- **Path Editing** (network view; raw measurements are never changed):
  - Click a path for its menu: blue (usual), green, yellow, orange and red (off path, from very easy to very hard), red with a warning sign (dangerous), dashed (walkable only part of the year), a violet dot (an unexplored path branches off here) and delete.
  - Pencil (`R`) draws a missing connection, eraser (`E`) removes part of a path; junctions are added and removed accordingly. `Ctrl+Z` / `Ctrl+Y` undo and redo.
  - Motorways and other car-only roads are gray automatically (`skupno/ceste_avtomobili.json`, © OpenStreetMap contributors, refreshed with `python desktop/prenesi_ceste.py`).
  - Edits are a separate log in the Drive folder `gps_sequence_popravki`, shared with the phone and re-applied whenever the paths are recomputed. Rules and parameters are in `path_edits.py`; `PathEdits.kt` applies the same ones on the phone.
- **Performance Downsampling**:
  - Real-time downsampling selector (1,000, 3,000, 5,000, 10,000, or All points) ensuring 60 FPS performance even over multi-hour trips with hundreds of thousands of coordinates.
- **Data Export & Inspection**:
  - **CSV Export**: Exports the active time slice into a 4-column CSV (`time_utc,latitude,longitude,altitude_m`) using the native Windows Save File Picker.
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
│   ├── graph_engine.py        # Path network from raw measurements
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

## 📄 License
MIT License. Developed for high-precision GPS tracking, trajectory analysis, and navigation research.
