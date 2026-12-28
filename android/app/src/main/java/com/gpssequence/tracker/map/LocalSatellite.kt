package com.gpssequence.tracker.map

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import org.mapsforge.core.graphics.TileBitmap
import org.mapsforge.core.model.Tile
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.layer.cache.TileCache
import org.mapsforge.map.layer.queue.Job
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File

/** Slike okrog doma v datoteki MBTiles. Samo za branje. */
class LocalSatellite private constructor(private val db: SQLiteDatabase) : Closeable {

    val maxZoom = metadata("maxzoom")?.toIntOrNull() ?: 0
    val attribution = metadata("attribution").orEmpty()

    private fun metadata(name: String): String? =
        db.rawQuery("SELECT value FROM metadata WHERE name = ?", arrayOf(name)).use { if (it.moveToFirst()) it.getString(0) else null }

    /** Zaklenjeno, ker lahko zemljevid datoteko zapre, medtem ko nit za izris še bere. */
    @Synchronized
    private fun <T> query(columns: String, z: Int, x: Int, y: Int, read: (Cursor) -> T): T? =
        if (!db.isOpen) null else db.rawQuery(
            "SELECT $columns FROM tiles WHERE zoom_level = ? AND tile_column = ? AND tile_row = ?",
            arrayOf(z.toString(), x.toString(), ((1 shl z) - 1 - y).toString())   // MBTiles šteje vrstice od juga
        ).use { if (it.moveToFirst()) read(it) else null }

    fun has(z: Int, x: Int, y: Int): Boolean = query("1", z, x, y) { true } ?: false

    fun read(z: Int, x: Int, y: Int): ByteArray? = query("tile_data", z, x, y) { it.getBlob(0) }

    @Synchronized
    override fun close() = db.close()

    companion object {
        fun open(file: File): LocalSatellite? = if (!file.exists()) null else runCatching {
            LocalSatellite(SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY))
        }.getOrNull()
    }
}

/** Lokalne slike imajo prednost pred prenesenimi; ker so v tem predpomnilniku »že na voljo«, se ne prenašajo. */
class LocalFirstTileCache(
    private val local: LocalSatellite,
    private val downloaded: TileCache,
    private val online: () -> Boolean
) : TileCache by downloaded {

    private fun has(t: Tile) = local.has(t.zoomLevel.toInt(), t.tileX, t.tileY)

    /** Brez interneta se podrobnejša stopnja od shranjene nadomesti s povečano lokalno sliko. */
    private fun canEnlarge(t: Tile) = t.zoomLevel.toInt() == local.maxZoom + 1 && has(t.parent) && !online()

    override fun containsKey(key: Job): Boolean =
        has(key.tile) || downloaded.containsKey(key) || canEnlarge(key.tile)

    override fun get(key: Job): TileBitmap? {
        val tile = key.tile
        local.read(tile.zoomLevel.toInt(), tile.tileX, tile.tileY)?.let {
            return AndroidGraphicFactory.INSTANCE.createTileBitmap(ByteArrayInputStream(it), tile.tileSize, key.hasAlpha)
        }
        downloaded.get(key)?.let { return it }
        return if (canEnlarge(tile)) enlarge(tile, key.hasAlpha) else null
    }

    private fun enlarge(tile: Tile, alpha: Boolean): TileBitmap? {
        val parent = tile.parent
        val bytes = local.read(parent.zoomLevel.toInt(), parent.tileX, parent.tileY) ?: return null
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val half = source.width / 2
        val left = (tile.tileX and 1) * half
        val top = (tile.tileY and 1) * half
        val result = AndroidGraphicFactory.INSTANCE.createTileBitmap(tile.tileSize, alpha)
        Canvas(AndroidGraphicFactory.getBitmap(result)).drawBitmap(
            source, Rect(left, top, left + half, top + half),
            Rect(0, 0, tile.tileSize, tile.tileSize), Paint(Paint.FILTER_BITMAP_FLAG)
        )
        source.recycle()
        return result
    }

    override fun getImmediately(key: Job): TileBitmap? = get(key)

    override fun destroy() {
        local.close()
        downloaded.destroy()
    }
}
