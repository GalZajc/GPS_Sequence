package com.gpssequence.tracker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gpssequence.tracker.data.EditStore
import com.gpssequence.tracker.map.PathStyle
import com.gpssequence.tracker.network.GpsSyncManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Vprašanji po hoji: barva segmenta izven poti in ali so v križišču raziskane že vse poti. */
object WalkPrompts {
    private const val CHANNEL_ID = "gps_sequence_questions"
    private const val SEGMENT_ID = 1002
    private const val VERTEX_ID = 1003
    private const val EXTRA_LAT = "lat"
    private const val EXTRA_LON = "lon"
    private const val EXTRA_ALL = "all"

    /** Shranjevanje naj se konča tudi, če uporabnik zaslon medtem zapre. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun color(name: String): Int = AppConfig.PATH_COLORS[name] ?: AppConfig.PATH_COLOR

    /** Dokler je zaslon viden, za vsako odprto vprašanje pokaže pogovorno okno. */
    fun observe(activity: AppCompatActivity) {
        activity.lifecycleScope.launch {
            var dialog: AlertDialog? = null
            val postponed = HashSet<Any>()
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                postponed.clear()
                fun next() {
                    if (dialog?.isShowing == true) return
                    val state = OffPath.getInstance(activity).state.value
                    val segment = state.pending.firstOrNull { it !in postponed }
                    val question = state.questions.firstOrNull { it !in postponed }
                    dialog = when {
                        segment != null -> segmentDialog(activity, segment).apply { setOnDismissListener { postponed.add(segment); next() } }
                        question != null -> vertexDialog(activity, true) { all -> answer(activity, question, all) }
                            .apply { setOnDismissListener { postponed.add(question); next() } }
                        else -> null
                    }
                }
                OffPath.getInstance(activity).state.collect { next() }
            }
        }
    }

    private fun segmentDialog(activity: AppCompatActivity, segment: PendingSegment): AlertDialog {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        val dashed = CheckBox(activity).apply { setText(R.string.path_dashed); textSize = 13f }
        lateinit var dialog: AlertDialog
        fun choose(color: String) {
            OffPath.getInstance(activity).resolve(segment)
            cancelNotifications(activity)
            val style = PathStyle(color, dashed.isChecked)
            val context = activity.applicationContext
            scope.launch {
                if (saveSegment(context, segment, style)) sendEdits(context)
                else withContext(Dispatchers.Main) { Toast.makeText(context, R.string.segment_empty, Toast.LENGTH_LONG).show() }
            }
            dialog.dismiss()
        }
        val names = listOf(
            "blue" to R.string.path_blue, "green" to R.string.path_green, "yellow" to R.string.path_yellow,
            "orange" to R.string.path_orange, "red" to R.string.path_red, "danger" to R.string.path_danger
        )
        for ((color, name) in names) {
            content.addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(9))
                addView(View(activity).apply {
                    background = GradientDrawable().apply { setColor(color(color)); cornerRadius = dp(3).toFloat() }
                }, LinearLayout.LayoutParams(dp(30), dp(6)).apply { marginEnd = dp(12) })
                addView(TextView(activity).apply {
                    text = if (color == "danger") "⚠ " + activity.getString(name) else activity.getString(name)
                    textSize = 14f
                })
                setOnClickListener { choose(color) }
            })
        }
        content.addView(dashed)
        val title = if (segment.auto) {
            activity.getString(R.string.segment_auto_ended, SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(segment.to)))
        } else activity.getString(R.string.segment_question)
        dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(content)
            .setNegativeButton(R.string.segment_discard) { _, _ ->
                OffPath.getInstance(activity).resolve(segment)
                cancelNotifications(activity)
            }
            .show()
        readableButtons(dialog)
        return dialog
    }

    /** [open]: križišče je označeno kot neraziskano. Odgovor pove, ali so raziskane vse poti. */
    fun vertexDialog(activity: AppCompatActivity, open: Boolean, answer: (Boolean) -> Unit): AlertDialog =
        AlertDialog.Builder(activity)
            .setMessage(if (open) R.string.vertex_question else R.string.vertex_mark_question)
            .setNegativeButton(R.string.no) { _, _ -> if (open) answer(false) }
            .setPositiveButton(R.string.yes) { _, _ -> answer(open) }
            .show()
            .also(::readableButtons)

    /** Vijolična barva teme se na temnem ozadju okna skoraj ne vidi. */
    fun readableButtons(dialog: AlertDialog) {
        for (which in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE)) {
            dialog.getButton(which)?.setTextColor(0xFFFFFFFF.toInt())
        }
    }

    private fun answer(context: Context, question: VertexQuestion, all: Boolean) {
        OffPath.getInstance(context).resolve(question)
        cancelNotifications(context)
        if (all) markVertex(context, question.lat, question.lon, open = false)
    }

    fun markVertex(context: Context, lat: Double, lon: Double, open: Boolean) {
        val app = context.applicationContext
        scope.launch {
            EditStore.getInstance(app).markVertex(lat, lon, open)
            sendEdits(app)
        }
    }

    private suspend fun sendEdits(context: Context) {
        val webhook = context.getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE).getString(AppConfig.KEY_WEBHOOK, "")
        GpsSyncManager(context).syncEdits(webhook.orEmpty())
    }

    // --- Obvestila, kadar aplikacija ni odprta ---

    fun notify(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.questions_channel), NotificationManager.IMPORTANCE_HIGH)
        )
        val open = PendingIntent.getActivity(
            context, 2, Intent(context, MapActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        fun build(text: String) = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_location)
            .setContentTitle(text)
            .setStyle(NotificationCompat.BigTextStyle())
            .setContentIntent(open)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        val state = OffPath.getInstance(context).state.value
        if (state.pending.isNotEmpty()) manager.notify(SEGMENT_ID, build(context.getString(R.string.segment_notification)).build())
        state.questions.lastOrNull()?.let { q ->
            fun action(all: Boolean) = PendingIntent.getBroadcast(
                context, if (all) 3 else 4,
                Intent(context, AnswerReceiver::class.java).putExtra(EXTRA_LAT, q.lat).putExtra(EXTRA_LON, q.lon).putExtra(EXTRA_ALL, all),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            manager.notify(
                VERTEX_ID, build(context.getString(R.string.vertex_question))
                    .addAction(0, context.getString(R.string.yes), action(true))
                    .addAction(0, context.getString(R.string.no), action(false)).build()
            )
        }
    }

    private fun cancelNotifications(context: Context) {
        val state = OffPath.getInstance(context).state.value
        val manager = context.getSystemService(NotificationManager::class.java)
        if (state.pending.isEmpty()) manager.cancel(SEGMENT_ID)
        if (state.questions.isEmpty()) manager.cancel(VERTEX_ID)
    }

    class AnswerReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = answer(
            context, VertexQuestion(intent.getDoubleExtra(EXTRA_LAT, 0.0), intent.getDoubleExtra(EXTRA_LON, 0.0)),
            intent.getBooleanExtra(EXTRA_ALL, false)
        )
    }
}
