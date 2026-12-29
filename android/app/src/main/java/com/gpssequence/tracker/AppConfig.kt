package com.gpssequence.tracker

/** Vsi nastavljivi parametri aplikacije na enem mestu. */
object AppConfig {
    // --- Shranjene nastavitve ---
    const val PREFS_NAME = "gps_sequence_prefs"
    const val KEY_T1 = "pref_t1"
    const val KEY_T2 = "pref_t2"
    const val KEY_WEBHOOK = "pref_webhook"
    const val KEY_LANG = "pref_lang"
    const val KEY_BATTERY_MIGRATED = "pref_battery_migrated"
    /** Ali naj sledenje teče; po njem se nadaljuje, če sistem aplikacijo ubije. */
    const val KEY_TRACKING = "pref_tracking"
    const val KEY_OFF_PATH = "pref_off_path"
    const val KEY_EDITS_SENT = "pref_edits_sent"

    // --- Merjenje in pošiljanje ---
    const val DEFAULT_T1_S = 1L
    const val DEFAULT_T2_S = 900L
    /** Ko vmesnik ni viden, se meritve (še vedno vsakih t1) dostavijo v paketih na toliko sekund. */
    const val BACKGROUND_BATCH_S = 60L
    /** Najmanjši razmik med poskusi, kadar pošiljanje ne uspe. */
    const val SYNC_RETRY_S = 300L
    const val SYNC_CHUNK_POINTS = 2000
    const val SYNC_WAKELOCK_TIMEOUT_MS = 5 * 60 * 1000L
    const val RESUME_WAKELOCK_MS = 10_000L
    const val NOTIFICATION_MIN_INTERVAL_MS = 60_000L
    /** Če procesor v ozadju porabi večji delež časa, se v datoteko zapiše, katere niti ga trošijo. */
    const val CPU_LOG_FILE = "poraba_procesorja.txt"
    const val CPU_LOG_MAX_SHARE = 0.05
    const val CPU_LOG_INTERVAL_MS = 5 * 60_000L
    const val CPU_LOG_MAX_BYTES = 50_000L

    // --- Premor GPS-a, ko telefon miruje ---
    /** Po toliko časa brez gibanja se GPS ustavi; ob premiku ga znova vklopi tipalo gibanja. */
    const val STILL_AFTER_S = 180L
    const val STILL_RADIUS_M = 30.0
    const val STILL_MOVING_SPEED = 0.7
    /** Med premorom GPS vklopi tudi toliko korakov v tem času (hitreje od splošnega tipala gibanja). */
    const val STILL_WAKE_STEPS = 12
    const val STILL_WAKE_STEPS_MS = 15_000L
    /** Varovalo med premorom: občasen položaj iz omrežja (brez GPS-a), če bi tipalo premik zgrešilo. */
    const val STILL_CHECK_S = 300L
    const val STILL_CHECK_MOVED_M = 200f

    // --- Zemljevid ---
    const val MAP_DEFAULT_ZOOM = 17
    const val MAP_MIN_ZOOM = 7
    const val SATELLITE_MAX_ZOOM = 19
    const val OFFLINE_MAX_ZOOM = 20
    /** Največje število ploščic v predpomnilniku na disku (okoli 0,1 MB na ploščico). */
    const val SATELLITE_CACHE_TILES = 1500
    /** Predpomnilnik sličic v pomnilniku glede na zaslon; knjižnica jih riše za 1,2-krat večjega. */
    const val TILE_CACHE_MARGIN = 1.3
    /** Lokalne slike okrog doma; pripravi jih android/orodja/prenesi_satelit.py. */
    const val SATELLITE_LOCAL_FILE = "satelit.mbtiles"
    const val SATELLITE_CACHE_TTL_MS = 30L * 24 * 3600 * 1000
    const val OFFLINE_MAP_URL = "https://download.mapsforge.org/maps/v5/europe/slovenia.map"
    const val OFFLINE_MAP_FILE = "slovenia.map"
    const val OFFLINE_MAP_MB = 240

    const val PATH_NETWORK_FILE = "path_network.bin"
    const val PATH_CHUNK_POINTS = 100_000
    const val PATH_COLOR = 0xFF1565FF.toInt()
    /** Imena barv so ista kot v desktop/path_edits.py in desktop/paths.js. */
    val PATH_COLORS = mapOf(
        "blue" to PATH_COLOR,
        "green" to 0xFF2ECC40.toInt(),
        "yellow" to 0xFFFFE100.toInt(),
        "orange" to 0xFFFF8C00.toInt(),
        "red" to 0xFFFF2020.toInt(),
        "danger" to 0xFFFF2020.toInt(),
        "gray" to 0xFF9AA0A6.toInt()
    )
    /** Dolžina črtice in presledka pri poteh, pohodnih samo del leta. */
    const val PATH_DASH_DP = 7f
    /** Ceste samo za avtomobile; datoteka je v mapi skupno/. */
    const val ROADS_ASSET = "ceste_avtomobili.json"
    const val EDITS_OWN_FILE = "popravki_telefon.jsonl"
    const val EDITS_DESKTOP_FILE = "popravki_racunalnik.jsonl"
    /** Križišča: 0,8 velikosti nekdanjega krogca za položaj. */
    const val VERTEX_RADIUS_DP = 5.6f
    const val VERTEX_BORDER_DP = 2f
    const val VERTEX_OPEN_COLOR = 0xFFB04CFF.toInt()
    /** Pod to povečavo (satelit) se krogci križišč manjšajo. */
    const val VERTEX_FULL_SIZE_ZOOM = 16
    const val VERTEX_TAP_DP = 24f
    /** Ob tako bližnjem neraziskanem križišču gumb vpraša, ali je že raziskano. */
    const val VERTEX_NEAR_M = 25.0
    const val WARNING_SPACING_DP = 110f
    const val ARROW_SIZE_DP = 8f
    const val ARROW_BORDER_DP = 2f
    /** Pri počasnejšem gibanju smer iz GPS-a ni zanesljiva, zato ostane zadnja. */
    const val BEARING_MIN_SPEED = 0.6f
    /** Delež nove smeri ob vsaki meritvi; manj pomeni mirnejše obračanje karte. */
    const val BEARING_SMOOTHING = 0.5f
    /** Na tolikšni razdalji se iz zadnje hoje določi začetna smer puščice. */
    const val DIRECTION_BASE_M = 15.0

    // --- Spremljanje segmentov izven poti in neraziskanih križišč (meje so v map/WalkWatcher.kt) ---
    const val WATCHER_MAX_AGE_MS = 12 * 3_600_000L
    const val WATCHER_WAKELOCK_MS = 120_000L
    /** Pred zamenjavo načina dostave se počaka, da pridejo vse že izmerjene točke. */
    const val FLUSH_SETTLE_MS = 500L
    const val PATH_WIDTH_DP = 4f
    const val WALK_COLOR = 0xFF8FE3FF.toInt()
    const val WALK_WIDTH_DP = 1.8f

    /** Svetlo modra pot: odkar je bil telefon nazadnje doma, a največ toliko ur nazaj. */
    const val WALK_LOOKBACK_H = 24
    /** Polovična širina okna za glajenje svetlo modre poti. */
    const val WALK_SMOOTH_S = 6.0
    const val WALK_MAX_ACCURACY_M = 25f
    const val WALK_REFRESH_MS = 5_000L
}
