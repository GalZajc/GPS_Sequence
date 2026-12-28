package com.gpssequence.tracker

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.AlarmManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.gpssequence.tracker.data.GpsDatabaseHelper
import com.gpssequence.tracker.data.GpsPoint
import com.gpssequence.tracker.map.Fix
import com.gpssequence.tracker.network.GpsSyncManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ServiceState(
    val isRunning: Boolean = false,
    val lastPoint: GpsPoint? = null,
    val totalPoints: Long = 0,
    val unsyncedPoints: Long = 0,
    val lastSyncStatus: String = "Čakanje na prvi prenos"
)

class LocationService : Service() {

    companion object {
        private const val TAG = "LocationService"
        const val ACTION_START = "com.gpssequence.tracker.ACTION_START"
        const val ACTION_STOP = "com.gpssequence.tracker.ACTION_STOP"
        const val EXTRA_T1_SECONDS = "extra_t1_seconds"
        const val EXTRA_T2_SECONDS = "extra_t2_seconds"
        const val EXTRA_WEBHOOK_URL = "extra_webhook_url"

        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "gps_sequence_channel"

        private val _serviceState = MutableStateFlow(ServiceState())
        val serviceState: StateFlow<ServiceState> = _serviceState.asStateFlow()

        // Število vidnih zaslonov aplikacije. Dokler je 0, se meritve dostavljajo v paketih.
        private val visibleScreens = MutableStateFlow(0)
        fun onScreenStart() = visibleScreens.update { it + 1 }
        fun onScreenStop() = visibleScreens.update { it - 1 }
        val isScreenVisible get() = visibleScreens.value > 0
    }

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private lateinit var dbHelper: GpsDatabaseHelper
    private lateinit var syncManager: GpsSyncManager

    private val serviceScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var visibilityJob: Job? = null
    private var syncJob: Job? = null
    private var finishJob: Job? = null
    private var nextSyncAt = 0L
    private var lastNotificationAt = 0L
    private val monitor by lazy { WalkMonitor(this, serviceScope) }
    private val cpuWatch by lazy { CpuWatch(this) }
    private val prefs by lazy { getSharedPreferences(AppConfig.PREFS_NAME, MODE_PRIVATE) }

    /** Ali GPS že dostavlja točke in katera naročnina je zadnja; glej requestLocations. */
    private var receiving = false
    private var requestNumber = 0
    private var lastFixNanos = 0L

    // Premor GPS-a med mirovanjem. Tipalo gibanja deluje v čipu in samo zbudi procesor.
    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val motionSensor by lazy { sensors.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) }
    private val still = StillDetector(
        AppConfig.STILL_AFTER_S * 1000L, AppConfig.STILL_RADIUS_M, AppConfig.STILL_MOVING_SPEED
    )
    private var motionArmed = false
    private var paused = false
    private var pausedAt: Location? = null
    private val stillAlarm = AlarmManager.OnAlarmListener { pauseIfStill() }
    private val motionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            motionArmed = false
            onMotion("tipalo")
        }
    }
    private val stepTimes = ArrayDeque<Long>()
    private val stepListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val t = event.timestamp / 1_000_000L
            stepTimes.addLast(t)
            while (t - stepTimes.first() > AppConfig.STILL_WAKE_STEPS_MS) stepTimes.removeFirst()
            if (stepTimes.size >= AppConfig.STILL_WAKE_STEPS) onMotion("koraki")
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }
    private val pauseCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let(::onPauseCheck)
        }
    }

    private var t1Seconds: Long = AppConfig.DEFAULT_T1_S
    private var t2Seconds: Long = AppConfig.DEFAULT_T2_S
    private var webhookUrl: String = ""

    override fun onCreate() {
        super.onCreate()
        dbHelper = GpsDatabaseHelper.getInstance(this)
        syncManager = GpsSyncManager(this)
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        createNotificationChannel()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                onNewLocations(result.locations)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                t1Seconds = (intent.getLongExtra(EXTRA_T1_SECONDS, AppConfig.DEFAULT_T1_S)).coerceAtLeast(1)
                t2Seconds = (intent.getLongExtra(EXTRA_T2_SECONDS, AppConfig.DEFAULT_T2_S)).coerceAtLeast(1)
                webhookUrl = intent.getStringExtra(EXTRA_WEBHOOK_URL) ?: ""

                finishJob?.cancel()
                prefs.edit().putBoolean(AppConfig.KEY_TRACKING, true).apply()
                startForegroundTracking()
            }
            ACTION_STOP -> {
                prefs.edit().putBoolean(AppConfig.KEY_TRACKING, false).apply()
                finishTracking()
            }
            null -> return resumeAfterKill()
        }
        return START_STICKY
    }

    /** Sistem je aplikacijo ubil in storitev znova zagnal brez navodil: nadaljuj z zadnjimi nastavitvami. */
    private fun resumeAfterKill(): Int {
        if (serviceState.value.isRunning) return START_STICKY
        if (prefs.getBoolean(AppConfig.KEY_TRACKING, false)) {
            t1Seconds = prefs.getLong(AppConfig.KEY_T1, AppConfig.DEFAULT_T1_S).coerceAtLeast(1)
            t2Seconds = prefs.getLong(AppConfig.KEY_T2, AppConfig.DEFAULT_T2_S).coerceAtLeast(1)
            webhookUrl = prefs.getString(AppConfig.KEY_WEBHOOK, "").orEmpty()
            try {
                Log.w(TAG, "Sledenje se nadaljuje po prekinitvi")
                startForegroundTracking()
                return START_STICKY
            } catch (e: IllegalStateException) {
                Log.e(TAG, "Sistem ne dovoli nadaljevanja v ozadju", e)
            }
        }
        stopSelf()
        return START_NOT_STICKY
    }

    private fun startForegroundTracking() {
        val notification = buildNotification("Zagon merjenja...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        // Posodobi začetno stanje
        val total = dbHelper.getTotalCount()
        val unsynced = dbHelper.getUnsyncedCount()
        _serviceState.value = ServiceState(
            isRunning = true,
            lastPoint = null,
            totalPoints = total,
            unsyncedPoints = unsynced,
            lastSyncStatus = "Pripravljen na sinhronizacijo"
        )

        nextSyncAt = SystemClock.elapsedRealtime() + t2Seconds * 1000L

        // Ob odprtem zaslonu dostava v živo, sicer v paketih. Pogostost meritev (t1) je ves čas enaka.
        visibilityJob?.cancel()
        visibilityJob = serviceScope.launch {
            visibleScreens.map { it > 0 }.distinctUntilChanged().collect { live ->
                cpuWatch.reset()
                if (live || !paused) resumeGps()
            }
        }
    }

    // --- Premor med mirovanjem ---

    private fun resumeGps() {
        paused = false
        pausedAt = null
        fusedLocationClient.removeLocationUpdates(pauseCallback)
        sensors.unregisterListener(stepListener)
        still.reset(SystemClock.elapsedRealtime())
        requestLocations(live = visibleScreens.value > 0)
        watchStillness()
    }

    /** Pripravi tipalo (sproži se enkrat) in alarm, ki mirovanje preveri tudi, kadar GPS nima signala. */
    private fun watchStillness() {
        val sensor = motionSensor ?: return
        if (!motionArmed) motionArmed = sensors.requestTriggerSensor(motionListener, sensor)
        getSystemService(AlarmManager::class.java).setWindow(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + AppConfig.STILL_AFTER_S * 1000L,
            AppConfig.BACKGROUND_BATCH_S * 1000L, "GpsSequence::Still", stillAlarm, Handler(Looper.getMainLooper())
        )
    }

    private fun onMotion(source: String) {
        if (!_serviceState.value.isRunning) return
        still.onMotion(SystemClock.elapsedRealtime())
        if (!paused) return
        Log.d(TAG, "Premik ($source), GPS se vklopi")
        // Kratek wakelock, da zahteva za GPS steče, preden procesor znova zaspi.
        (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GpsSequence::ResumeWakeLock")
            .acquire(AppConfig.RESUME_WAKELOCK_MS)
        resumeGps()
        showStatus()
    }

    @SuppressLint("MissingPermission")
    private fun pauseIfStill() {
        if (paused || !_serviceState.value.isRunning) return
        // Brez pripravljenega tipala premora ni, ker se GPS ne bi imel kako pravočasno vklopiti.
        if (visibleScreens.value > 0 || !motionArmed || !still.isStill(SystemClock.elapsedRealtime())) {
            watchStillness()
            return
        }
        paused = true
        pausedAt = still.place()?.let {
            Location("").apply { latitude = it.lat; longitude = it.lon; accuracy = it.acc }
        }
        getSystemService(AlarmManager::class.java).cancel(stillAlarm)
        fusedLocationClient.flushLocations().addOnCompleteListener {
            Handler(Looper.getMainLooper()).postDelayed({ if (paused) stopReceiving() }, AppConfig.FLUSH_SETTLE_MS)
        }
        val check = LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, AppConfig.STILL_CHECK_S * 1000L)
            .setMinUpdateIntervalMillis(AppConfig.STILL_CHECK_S * 1000L)
            .build()
        fusedLocationClient.requestLocationUpdates(check, pauseCallback, Looper.getMainLooper())
        stepTimes.clear()
        // Različica, ki zbudi procesor; brez dovoljenja za telesno dejavnost sistem registracijo zavrne.
        val steps = sensors.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR, true)
        val countingSteps = steps != null && sensors.registerListener(stepListener, steps, SensorManager.SENSOR_DELAY_NORMAL, 0)
        Log.d(TAG, "Telefon miruje, GPS počiva (koraki: $countingSteps)")
        showStatus()
    }

    /** Teh položajev ne shranjujemo; služijo le kot varovalo in kot sprožilec pošiljanja že zbranih točk. */
    private fun onPauseCheck(location: Location) {
        if (!paused) return
        cpuWatch.check()
        val from = pausedAt
        if (from == null) {
            pausedAt = location
        } else if (location.distanceTo(from) > AppConfig.STILL_CHECK_MOVED_M + location.accuracy + from.accuracy) {
            onMotion("omrežje")
            return
        }
        syncPending()
    }

    private fun syncPending() {
        if (dbHelper.getUnsyncedCount() > 0) syncIfDue()
    }

    private fun showStatus() {
        val prefix = if (paused) "Telefon miruje, GPS počiva | " else ""
        lastNotificationAt = SystemClock.elapsedRealtime()
        updateNotification("${prefix}Zabeleženo: ${dbHelper.getTotalCount()} točk | Čaka: ${dbHelper.getUnsyncedCount()}")
    }

    @SuppressLint("MissingPermission")
    private fun requestLocations(live: Boolean) {
        val intervalMillis = t1Seconds * 1000L
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, intervalMillis)
            .setMinUpdateIntervalMillis(intervalMillis)
            .setMinUpdateDistanceMeters(0f)
            .setWaitForAccurateLocation(false)
            .setMaxUpdateDelayMillis(if (live) 0L else AppConfig.BACKGROUND_BATCH_S * 1000L)
            .build()
        val number = ++requestNumber
        val register = Runnable {
            if (number != requestNumber) return@Runnable
            try {
                fusedLocationClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
                receiving = true
                Log.d(TAG, "GPS: interval ${t1Seconds}s, dostava v živo: $live")
            } catch (e: SecurityException) {
                Log.e(TAG, "Manjkajoča dovoljenja za lokacijo", e)
                stopSelf()
            }
        }
        if (!receiving) return register.run()
        // Nova naročnina zavrže še nedostavljen paket, zato ga je treba prej prevzeti.
        fusedLocationClient.flushLocations().addOnCompleteListener {
            Handler(Looper.getMainLooper()).postDelayed(register, AppConfig.FLUSH_SETTLE_MS)
        }
    }

    private fun stopReceiving() {
        requestNumber++
        receiving = false
        fusedLocationClient.removeLocationUpdates(locationCallback)
    }

    private fun onNewLocations(delivered: List<Location>) {
        // Ob zamenjavi naročnine lahko ista meritev pride dvakrat.
        val locations = delivered.filter { it.elapsedRealtimeNanos > lastFixNanos }
        if (locations.isEmpty()) return
        lastFixNanos = locations.maxOf { it.elapsedRealtimeNanos }
        val points = locations.map { location ->
            GpsPoint(
                timestamp = location.time.takeIf { it > 0 } ?: System.currentTimeMillis(),
                latitude = location.latitude,
                longitude = location.longitude,
                altitude = location.altitude,
                accuracy = location.accuracy,
                speed = location.speed,
                bearing = location.bearing,
                isSynced = false
            )
        }
        dbHelper.insertPoints(points)
        locations.forEach {
            still.add(Fix(it.elapsedRealtimeNanos / 1_000_000L, it.latitude, it.longitude, it.accuracy, it.speed))
        }
        publishState(points.last())
        monitor.onPoints(points)
        if (!isScreenVisible) cpuWatch.check()
        syncIfDue()
        if (paused) return
        if (!motionArmed) watchStillness()
        if (still.isStill(SystemClock.elapsedRealtime())) pauseIfStill()
    }

    private fun publishState(lastPoint: GpsPoint? = null, syncStatus: String? = null) {
        val total = dbHelper.getTotalCount()
        val unsynced = dbHelper.getUnsyncedCount()
        _serviceState.update {
            it.copy(
                lastPoint = lastPoint ?: it.lastPoint,
                totalPoints = total,
                unsyncedPoints = unsynced,
                lastSyncStatus = syncStatus ?: it.lastSyncStatus
            )
        }
        if (SystemClock.elapsedRealtime() - lastNotificationAt >= AppConfig.NOTIFICATION_MIN_INTERVAL_MS) showStatus()
    }

    /** Pošiljanje se sproži ob dostavi meritev, ko je telefon že buden, zato ne potrebuje svojega časovnika. */
    private fun syncIfDue() {
        if (syncJob?.isActive == true || SystemClock.elapsedRealtime() < nextSyncAt) return
        val wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GpsSequence::SyncWakeLock")
        wakeLock.acquire(AppConfig.SYNC_WAKELOCK_TIMEOUT_MS)
        syncJob = serviceScope.launch {
            try {
                val result = syncManager.syncAll(webhookUrl)
                val waitS = if (result.success) t2Seconds else minOf(t2Seconds, AppConfig.SYNC_RETRY_S)
                nextSyncAt = SystemClock.elapsedRealtime() + waitS * 1000L
                val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                publishState(syncStatus = "[$timeStr] ${result.message}")
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    /** Prevzame še nedostavljene meritve, pošlje vse, kar čaka, in šele nato ugasne storitev. */
    private fun finishTracking() {
        if (finishJob?.isActive == true) return
        finishJob = serviceScope.launch {
            withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    fusedLocationClient.flushLocations().addOnCompleteListener {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
            visibilityJob?.cancel()
            removeUpdates()
            OffPath.getInstance(this@LocationService).finish()
            _serviceState.update { it.copy(isRunning = false) }
            syncJob?.join()
            if (webhookUrl.isNotBlank()) {
                publishState(syncStatus = syncManager.syncAll(webhookUrl).message)
            }
            stopTracking()
            stopSelf()
        }
    }

    private fun stopTracking() {
        try {
            removeUpdates()
        } catch (e: Exception) {
            Log.e(TAG, "Napaka pri zaustavitvi GPS posodobitev", e)
        }
        visibilityJob?.cancel()
        syncJob?.cancel()

        _serviceState.value = _serviceState.value.copy(isRunning = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        Log.d(TAG, "GPS sledenje ustavljeno")
    }

    private fun removeUpdates() {
        stopReceiving()
        fusedLocationClient.removeLocationUpdates(pauseCallback)
        sensors.unregisterListener(stepListener)
        getSystemService(AlarmManager::class.java).cancel(stillAlarm)
        motionSensor?.let { sensors.cancelTriggerSensor(motionListener, it) }
        motionArmed = false
        paused = false
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "GPS Sequence Snemanje",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Neprekinjeno beleženje GPS koordinat v ozadju"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val stopIntent = Intent(this, LocationService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val title = getString(R.string.notification_title_format, t1Seconds, t2Seconds)
        val stopActionTitle = getString(R.string.notification_action_stop)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_location)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, stopActionTitle, stopPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        stopTracking()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
