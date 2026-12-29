package com.gpssequence.tracker.map

import org.mapsforge.core.graphics.Canvas
import org.mapsforge.core.model.BoundingBox
import org.mapsforge.core.model.Point
import org.mapsforge.core.model.Rotation
import org.mapsforge.core.util.MercatorProjection
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.layer.cache.TileCache
import org.mapsforge.map.layer.download.TileDownloadLayer
import org.mapsforge.map.layer.download.tilesource.TileSource
import org.mapsforge.map.layer.renderer.TileRendererLayer
import org.mapsforge.map.model.MapViewPosition
import org.mapsforge.map.reader.MapFile
import org.mapsforge.map.rendertheme.internal.MapsforgeThemes

/*
 * Knjižnica sličice nariše nezasukane in zasuka šele končno sliko, pri zasukani karti pa jih vseeno
 * zahteva za do dvakrat večje območje. Te v predpomnilnik ne gredo, zato bi se vidne sproti metale
 * ven in znova nalagale (bela polja, neprestano risanje). Tu se zahteva le območje slike.
 */
private fun frame(zoom: Byte, canvas: Canvas, topLeft: Point, tileSize: Int): BoundingBox {
    val mapSize = MercatorProjection.getMapSize(zoom, tileSize)
    fun lat(y: Double) = MercatorProjection.pixelYToLatitude(y.coerceIn(0.0, mapSize.toDouble()), mapSize)
    fun lon(x: Double) = MercatorProjection.pixelXToLongitude(x.coerceIn(0.0, mapSize.toDouble()), mapSize)
    val size = canvas.dimension
    return BoundingBox(lat(topLeft.y + size.height), lon(topLeft.x), lat(topLeft.y), lon(topLeft.x + size.width))
}

class SatelliteLayer(cache: TileCache, position: MapViewPosition, source: TileSource) :
    TileDownloadLayer(cache, position, source, AndroidGraphicFactory.INSTANCE) {
    override fun draw(box: BoundingBox, zoom: Byte, canvas: Canvas, topLeft: Point, rotation: Rotation) =
        super.draw(frame(zoom, canvas, topLeft, displayModel.tileSize), zoom, canvas, topLeft, rotation)
}

class OfflineLayer(cache: TileCache, position: MapViewPosition, map: MapFile) :
    TileRendererLayer(cache, map, position, AndroidGraphicFactory.INSTANCE) {
    init { setXmlRenderTheme(MapsforgeThemes.DEFAULT) }
    override fun draw(box: BoundingBox, zoom: Byte, canvas: Canvas, topLeft: Point, rotation: Rotation) =
        super.draw(frame(zoom, canvas, topLeft, displayModel.tileSize), zoom, canvas, topLeft, rotation)
}
