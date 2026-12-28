package com.gpssequence.tracker.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class GpsDatabaseHelper(context: Context) : SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        private const val DATABASE_NAME = "gps_sequence.db"
        private const val DATABASE_VERSION = 1

        private const val TABLE_POINTS = "gps_points"
        private const val COL_ID = "id"
        private const val COL_TIMESTAMP = "timestamp"
        private const val COL_LATITUDE = "latitude"
        private const val COL_LONGITUDE = "longitude"
        private const val COL_ALTITUDE = "altitude"
        private const val COL_ACCURACY = "accuracy"
        private const val COL_SPEED = "speed"
        private const val COL_BEARING = "bearing"
        private const val COL_SYNCED = "synced"

        @Volatile
        private var instance: GpsDatabaseHelper? = null

        fun getInstance(context: Context): GpsDatabaseHelper {
            return instance ?: synchronized(this) {
                instance ?: GpsDatabaseHelper(context.applicationContext).also { instance = it }
            }
        }
    }

    // Števca se iz baze prebereta enkrat, nato se vzdržujeta v pomnilniku.
    // COUNT(*) čez milijone vrstic ob vsaki meritvi je bil velik porabnik procesorja.
    private var totalCount = -1L
    private var unsyncedCount = -1L

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        // V načinu WAL je NORMAL varen pred okvaro baze in ne čaka na disk ob vsakem zapisu.
        db.execSQL("PRAGMA synchronous=NORMAL")
    }

    override fun onCreate(db: SQLiteDatabase) {
        val createTableSql = """
            CREATE TABLE $TABLE_POINTS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_TIMESTAMP INTEGER NOT NULL,
                $COL_LATITUDE REAL NOT NULL,
                $COL_LONGITUDE REAL NOT NULL,
                $COL_ALTITUDE REAL NOT NULL,
                $COL_ACCURACY REAL NOT NULL,
                $COL_SPEED REAL NOT NULL,
                $COL_BEARING REAL NOT NULL,
                $COL_SYNCED INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent()
        db.execSQL(createTableSql)
        db.execSQL("CREATE INDEX idx_synced ON $TABLE_POINTS ($COL_SYNCED)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS $TABLE_POINTS")
        onCreate(db)
    }

    /** Zapiše cel paket meritev v eni transakciji. */
    @Synchronized
    fun insertPoints(points: List<GpsPoint>) {
        if (points.isEmpty()) return
        loadCounts()
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (point in points) {
                val values = ContentValues().apply {
                    put(COL_TIMESTAMP, point.timestamp)
                    put(COL_LATITUDE, point.latitude)
                    put(COL_LONGITUDE, point.longitude)
                    put(COL_ALTITUDE, point.altitude)
                    put(COL_ACCURACY, point.accuracy)
                    put(COL_SPEED, point.speed)
                    put(COL_BEARING, point.bearing)
                    put(COL_SYNCED, 0)
                }
                db.insertOrThrow(TABLE_POINTS, null, values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        totalCount += points.size
        unsyncedCount += points.size
    }

    @Synchronized
    fun getUnsyncedPoints(limit: Int): List<GpsPoint> {
        return readableDatabase.query(
            TABLE_POINTS, null, "$COL_SYNCED = 0", null, null, null, "$COL_ID ASC", limit.toString()
        ).use(::readPoints)
    }

    /** Točke z id > afterId in časom < beforeMs, urejene po id; za sprotni izračun poti. */
    fun getPointsAfterId(afterId: Long, beforeMs: Long, limit: Int): List<GpsPoint> {
        return readableDatabase.query(
            TABLE_POINTS, null, "$COL_ID > ? AND $COL_TIMESTAMP < ?",
            arrayOf(afterId.toString(), beforeMs.toString()), null, null, "$COL_ID ASC", limit.toString()
        ).use(::readPoints)
    }

    /** Točke z id > afterId in časom >= sinceMs. Bere od konca nazaj, zato ne pregleda cele baze. */
    fun getRecentPoints(afterId: Long, sinceMs: Long): List<GpsPoint> {
        val list = ArrayList<GpsPoint>()
        readableDatabase.query(
            TABLE_POINTS, null, "$COL_ID > ?", arrayOf(afterId.toString()), null, null, "$COL_ID DESC"
        ).use { c ->
            while (c.moveToNext()) {
                val p = readPoint(c)
                if (p.timestamp < sinceMs) break
                list.add(p)
            }
        }
        list.reverse()
        return list
    }

    fun getLastPoint(): GpsPoint? {
        return readableDatabase.query(TABLE_POINTS, null, null, null, null, null, "$COL_ID DESC", "1")
            .use { if (it.moveToFirst()) readPoint(it) else null }
    }

    private fun readPoints(c: Cursor): List<GpsPoint> {
        val list = ArrayList<GpsPoint>()
        while (c.moveToNext()) list.add(readPoint(c))
        return list
    }

    // Vrstni red stolpcev ustreza CREATE TABLE v onCreate.
    private fun readPoint(c: Cursor) = GpsPoint(
        id = c.getLong(0),
        timestamp = c.getLong(1),
        latitude = c.getDouble(2),
        longitude = c.getDouble(3),
        altitude = c.getDouble(4),
        accuracy = c.getFloat(5),
        speed = c.getFloat(6),
        bearing = c.getFloat(7),
        isSynced = c.getInt(8) == 1
    )

    @Synchronized
    fun markPointsSynced(ids: List<Long>) {
        if (ids.isEmpty()) return
        loadCounts()
        val db = writableDatabase
        var changed = 0
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put(COL_SYNCED, 1)
            }
            // Execute in batches to prevent SQLite bind parameter overflow
            ids.chunked(400).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                val args = chunk.map { it.toString() }.toTypedArray()
                changed += db.update(TABLE_POINTS, values, "$COL_SYNCED = 0 AND $COL_ID IN ($placeholders)", args)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        unsyncedCount -= changed
    }

    private fun loadCounts() {
        if (totalCount >= 0) return
        totalCount = count("")
        unsyncedCount = count("WHERE $COL_SYNCED = 0")
    }

    private fun count(where: String): Long =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE_POINTS $where", null).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }

    @Synchronized
    fun getUnsyncedCount(): Long {
        loadCounts()
        return unsyncedCount
    }

    @Synchronized
    fun getTotalCount(): Long {
        loadCounts()
        return totalCount
    }

    @Synchronized
    fun deleteSyncedPoints(): Int {
        loadCounts()
        val deleted = writableDatabase.delete(TABLE_POINTS, "$COL_SYNCED = 1", null)
        totalCount -= deleted
        return deleted
    }
}
