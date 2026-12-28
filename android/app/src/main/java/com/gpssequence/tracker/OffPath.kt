package com.gpssequence.tracker

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Posnet segment, ki še čaka na izbiro barve. */
data class PendingSegment(val from: Long, val to: Long, val auto: Boolean)

/** Križišče, skozi katero si šel po novi poti in zanj še nisi odgovoril na vprašanje. */
data class VertexQuestion(val lat: Double, val lon: Double)

data class OffPathState(
    /** Začetek segmenta, ki se snema, ali null. */
    val start: Long? = null,
    val pending: List<PendingSegment> = emptyList(),
    val questions: List<VertexQuestion> = emptyList()
)

/** Stanje snemanja izven poti in odprta vprašanja; preživi tudi ponovni zagon aplikacije. */
class OffPath private constructor(private val prefs: SharedPreferences) {
    companion object {
        @Volatile private var instance: OffPath? = null
        fun getInstance(context: Context): OffPath = instance ?: synchronized(this) {
            instance ?: OffPath(
                context.applicationContext.getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE)
            ).also { instance = it }
        }
    }

    private val _state = MutableStateFlow(load())
    val state: StateFlow<OffPathState> = _state

    fun start() = change { if (it.start == null) it.copy(start = System.currentTimeMillis()) else it }

    fun finish(to: Long = System.currentTimeMillis(), auto: Boolean = false) = change {
        val from = it.start ?: return@change it
        it.copy(start = null, pending = it.pending + PendingSegment(from, to, auto))
    }

    fun resolve(segment: PendingSegment) = change { it.copy(pending = it.pending - segment) }
    fun ask(question: VertexQuestion) = change { if (question in it.questions) it else it.copy(questions = it.questions + question) }
    fun resolve(question: VertexQuestion) = change { it.copy(questions = it.questions - question) }

    @Synchronized
    private fun change(f: (OffPathState) -> OffPathState) {
        val next = f(_state.value)
        if (next == _state.value) return
        val json = JSONObject().put("start", next.start ?: 0L)
            .put("pending", JSONArray().apply { next.pending.forEach { put(JSONArray().put(it.from).put(it.to).put(it.auto)) } })
            .put("questions", JSONArray().apply { next.questions.forEach { put(JSONArray().put(it.lat).put(it.lon)) } })
        prefs.edit().putString(AppConfig.KEY_OFF_PATH, json.toString()).apply()
        _state.value = next
    }

    private fun load(): OffPathState = runCatching {
        val o = JSONObject(prefs.getString(AppConfig.KEY_OFF_PATH, null) ?: return OffPathState())
        val p = o.getJSONArray("pending")
        val q = o.getJSONArray("questions")
        OffPathState(
            o.getLong("start").takeIf { it > 0 },
            List(p.length()) { i -> p.getJSONArray(i).let { PendingSegment(it.getLong(0), it.getLong(1), it.getBoolean(2)) } },
            List(q.length()) { i -> q.getJSONArray(i).let { VertexQuestion(it.getDouble(0), it.getDouble(1)) } }
        )
    }.getOrDefault(OffPathState())
}
