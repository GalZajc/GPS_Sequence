package com.gpssequence.tracker.map

import android.graphics.Paint
import android.graphics.Path
import org.mapsforge.core.graphics.Canvas
import org.mapsforge.core.model.BoundingBox
import org.mapsforge.core.model.LatLong
import org.mapsforge.core.model.Point
import org.mapsforge.core.model.Rotation
import org.mapsforge.core.util.MercatorProjection
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.layer.Layer
import kotlin.math.hypot
import kotlin.math.pow

private fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
private fun stroke(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    this.color = color; style = Paint.Style.STROKE; strokeWidth = width; strokeJoin = Paint.Join.ROUND
}

/** Trenutni položaj: puščica v smeri hoje. Platno je že zasukano s karto, zato zadošča azimut. */
class ArrowLayer(private val size: Float, color: Int, borderColor: Int, border: Float) : Layer() {
    private val fill = fill(color)
    private val outline = stroke(borderColor, border)
    private var place: LatLong? = null
    var bearing = 0f
        private set

    private val shape = Path().apply {
        moveTo(0f, -size)
        lineTo(size * 0.72f, size * 0.8f)
        lineTo(0f, size * 0.42f)
        lineTo(-size * 0.72f, size * 0.8f)
        close()
    }

    fun set(place: LatLong, bearing: Float) {
        this.place = place
        this.bearing = bearing
        requestRedraw()
    }

    override fun getPosition() = place

    override fun draw(box: BoundingBox, zoom: Byte, canvas: Canvas, topLeft: Point, rotation: Rotation) {
        val p = place ?: return
        val mapSize = MercatorProjection.getMapSize(zoom, displayModel.tileSize)
        AndroidGraphicFactory.getCanvas(canvas).run {
            save()
            translate(
                (MercatorProjection.longitudeToPixelX(p.longitude, mapSize) - topLeft.x).toFloat(),
                (MercatorProjection.latitudeToPixelY(p.latitude, mapSize) - topLeft.y).toFloat()
            )
            rotate(bearing)
            drawPath(shape, outline)
            drawPath(shape, fill)
            restore()
        }
    }
}

/** Križišča in konci poti (neraziskana vijolično) ter opozorila ob nevarnih poteh. */
class VertexLayer(
    private val vertices: List<Vertex>,
    private val danger: List<List<LatLong>>,
    private val radius: Float,
    border: Float,
    pathColor: Int,
    openColor: Int,
    private val fullSizeZoom: Int,
    private val warningSpacing: Float,
    private val tapRadius: Float,
    private val onVertexTap: (Vertex) -> Unit
) : Layer() {
    class Vertex(val place: LatLong, val open: Boolean)

    private val white = fill(0xFFFFFFFF.toInt())
    private val ring = stroke(pathColor, border)
    private val violet = fill(openColor)
    private val whiteRing = stroke(0xFFFFFFFF.toInt(), border)
    private val yellow = fill(0xFFFFD400.toInt())
    private val black = stroke(0xFF000000.toInt(), border * 0.8f)
    private val blackFill = fill(0xFF000000.toInt())
    private val warningSize = radius * 1.3f
    private val triangle = Path().apply {
        moveTo(0f, -warningSize)
        lineTo(warningSize, warningSize * 0.8f)
        lineTo(-warningSize, warningSize * 0.8f)
        close()
    }

    override fun draw(box: BoundingBox, zoom: Byte, canvas: Canvas, topLeft: Point, rotation: Rotation) {
        val mapSize = MercatorProjection.getMapSize(zoom, displayModel.tileSize)
        fun x(p: LatLong) = (MercatorProjection.longitudeToPixelX(p.longitude, mapSize) - topLeft.x).toFloat()
        fun y(p: LatLong) = (MercatorProjection.latitudeToPixelY(p.latitude, mapSize) - topLeft.y).toFloat()
        // Ob oddaljenem pogledu bi se pikice zlile, zato se tam zmanjšajo.
        val metersPerPixel = MercatorProjection.calculateGroundResolution(box.centerPoint.latitude, mapSize)
        val full = MercatorProjection.calculateGroundResolution(box.centerPoint.latitude, MercatorProjection.getMapSize(fullSizeZoom.toByte(), 256))
        val scale = (full / metersPerPixel).pow(0.7).coerceIn(0.3, 1.0).toFloat()
        val c = AndroidGraphicFactory.getCanvas(canvas)

        for (line in danger) {
            var toNext = warningSpacing / 2
            for ((a, b) in line.zipWithNext()) {
                val ax = x(a); val ay = y(a); val bx = x(b); val by = y(b)
                val length = hypot(bx - ax, by - ay)
                while (toNext <= length && length > 0) {
                    val f = toNext / length
                    warning(c, ax + f * (bx - ax), ay + f * (by - ay), scale, rotation)
                    toNext += warningSpacing
                }
                toNext -= length
            }
        }
        for (v in vertices) {
            if (!box.contains(v.place)) continue
            c.drawCircle(x(v.place), y(v.place), radius * scale, if (v.open) violet else white)
            c.drawCircle(x(v.place), y(v.place), radius * scale, if (v.open) whiteRing else ring)
        }
    }

    private fun warning(c: android.graphics.Canvas, x: Float, y: Float, scale: Float, rotation: Rotation) = c.run {
        save()
        translate(x, y)
        rotate(-rotation.degrees)
        scale(scale, scale)
        drawPath(triangle, yellow)
        drawPath(triangle, black)
        drawRect(-warningSize * 0.09f, -warningSize * 0.45f, warningSize * 0.09f, warningSize * 0.25f, blackFill)
        drawCircle(0f, warningSize * 0.5f, warningSize * 0.11f, blackFill)
        restore()
    }

    override fun onTap(tap: LatLong, layerXY: Point?, tapXY: Point): Boolean {
        // V metrih na zemljišču; odvisno od povečave, ne pa od zasuka karte.
        val v = vertices.minByOrNull { it.place.sphericalDistance(tap) } ?: return false
        if (v.place.sphericalDistance(tap) > tapRadius * metersPerPixel(tap)) return false
        onVertexTap(v)
        return true
    }

    /** Nastavi zemljevid ob vsaki spremembi povečave. */
    var zoom: () -> Byte = { 17 }
    private fun metersPerPixel(p: LatLong) =
        MercatorProjection.calculateGroundResolution(p.latitude, MercatorProjection.getMapSize(zoom(), displayModel.tileSize))
}
