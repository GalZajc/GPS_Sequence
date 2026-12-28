package com.gpssequence.tracker.map

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import com.gpssequence.tracker.AppConfig
import com.gpssequence.tracker.R
import java.io.File

/** Lokalna karta Slovenije (OpenStreetMap v obliki Mapsforge). Prenese jo sistemski DownloadManager. */
class OfflineMap(private val context: Context) {
    private val dir = File(context.getExternalFilesDir(null), "maps")
    val file = File(dir, AppConfig.OFFLINE_MAP_FILE)
    val satelliteFile = File(dir, AppConfig.SATELLITE_LOCAL_FILE)
    private val partial = File(dir, AppConfig.OFFLINE_MAP_FILE + ".part")
    private val manager = context.getSystemService(DownloadManager::class.java)

    val isReady get() = file.exists()

    fun startDownload() {
        dir.mkdirs()
        partial.delete()
        manager.enqueue(
            DownloadManager.Request(Uri.parse(AppConfig.OFFLINE_MAP_URL))
                .setTitle(context.getString(R.string.map_download_title))
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationUri(Uri.fromFile(partial))
        )
    }

    /** Odstotek prenosa ali null, če prenos ne teče. Končan prenos preimenuje v pravo ime. */
    fun progress(): Int? {
        manager.query(DownloadManager.Query()).use { c ->
            while (c.moveToNext()) {
                if (c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_URI)) != AppConfig.OFFLINE_MAP_URL) continue
                val id = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID))
                when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        // Preimenovanje pred remove(), ker remove() izbriše preneseno datoteko.
                        if (partial.exists()) partial.renameTo(file)
                        manager.remove(id)
                    }
                    DownloadManager.STATUS_FAILED -> manager.remove(id)
                    else -> {
                        val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                        val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                        return if (total > 0) (100 * done / total).toInt() else 0
                    }
                }
            }
        }
        return null
    }
}
