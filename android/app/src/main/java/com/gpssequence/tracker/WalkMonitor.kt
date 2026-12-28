package com.gpssequence.tracker

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.gpssequence.tracker.data.EditStore
import com.gpssequence.tracker.data.GpsPoint
import com.gpssequence.tracker.map.PathStyle
import com.gpssequence.tracker.map.WalkWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Poveže merjenje z WalkWatcher. Dokler ne snemaš segmenta izven poti in nimaš označenih neraziskanih
 * križišč, ne naredi ničesar; sicer obdela le točke, ki jih je storitev tako ali tako pravkar prejela.
 */
class WalkMonitor(private val context: Context, private val scope: CoroutineScope) {
    private val offPath = OffPath.getInstance(context)
    private val edits = EditStore.getInstance(context)
    private val store = PathStore(context)
    private val mutex = Mutex()

    private var watcher: WalkWatcher? = null
    private var builtFor: Pair<Int, Long?>? = null
    private var builtAt = 0L

    fun onPoints(points: List<GpsPoint>) {
        if (offPath.state.value.start == null && edits.revision.value == builtFor?.first && watcher == null) return
        scope.launch(Dispatchers.Default) { mutex.withLock { process(points) } }
    }

    private suspend fun process(points: List<GpsPoint>) {
        val start = offPath.state.value.start
        val key = edits.revision.value to start
        val expired = watcher != null && SystemClock.elapsedRealtime() - builtAt > AppConfig.WATCHER_MAX_AGE_MS
        val events = ArrayList<WalkWatcher.Event>()
        if (key != builtFor || expired) {
            val seenUntil = watcher?.lastT ?: (points.first().timestamp - 1)
            watcher = if (start == null && edits.all().none { it.op == "vertex" && it.state == "open" }) null else build(start)
            builtFor = key
            builtAt = SystemClock.elapsedRealtime()
            replay?.forEach { f -> watcher?.add(f)?.filterTo(events) { it is WalkWatcher.Event.SegmentEnd || it.t > seenUntil } }
            replay = null
        }
        points.forEach { p -> watcher?.add(p.toFix())?.let(events::addAll) }
        for (e in events) {
            Log.d("WalkMonitor", "${e.javaClass.simpleName} ob ${e.t}")
            when (e) {
                is WalkWatcher.Event.SegmentEnd -> offPath.finish(to = e.t, auto = true)
                is WalkWatcher.Event.NewBranch -> offPath.ask(VertexQuestion(e.lat, e.lon))
            }
        }
        if (events.isNotEmpty() && !LocationService.isScreenVisible) WalkPrompts.notify(context)
    }

    private var replay: List<com.gpssequence.tracker.map.Fix>? = null

    private suspend fun build(start: Long?): WalkWatcher? {
        val wakeLock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GpsSequence::WalkMonitor")
        wakeLock.acquire(AppConfig.WATCHER_WAKELOCK_MS)
        try {
            val around = store.surroundings()
            if (start == null && around.open.isEmpty()) return null
            replay = around.recent
            return WalkWatcher(around.known, around.open, start)
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }
}

/** Posnetemu segmentu pripiše barvo in ga doda med popravke. Vrne false, če zanj ni meritev. */
suspend fun saveSegment(context: Context, segment: PendingSegment, style: PathStyle): Boolean {
    val around = PathStore(context).surroundings()
    val db = com.gpssequence.tracker.data.GpsDatabaseHelper.getInstance(context)
    around.recent.forEach { if (it.t < segment.from && it.acc <= WalkWatcher.MAX_ACCURACY_M) around.known.add(it) }
    val fixes = db.getRecentPoints(0, segment.from).filter { it.timestamp <= segment.to }.map { it.toFix() }
    val parts = WalkWatcher.offPathParts(fixes, around.known, segment.from, AppConfig.WALK_SMOOTH_S)
    val edits = EditStore.getInstance(context)
    parts.forEach { part -> edits.addTrack(part.map { doubleArrayOf(it.lat, it.lon) }, style) }
    return parts.isNotEmpty()
}
