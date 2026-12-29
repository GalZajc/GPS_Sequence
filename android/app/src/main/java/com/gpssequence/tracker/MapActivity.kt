package com.gpssequence.tracker

import android.graphics.Point
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gpssequence.tracker.data.EditStore
import com.gpssequence.tracker.data.GpsDatabaseHelper
import com.gpssequence.tracker.data.GpsPoint
import com.gpssequence.tracker.databinding.ActivityMapBinding
import com.gpssequence.tracker.map.Fix
import com.gpssequence.tracker.map.LastWalk
import com.gpssequence.tracker.map.LocalFirstTileCache
import com.gpssequence.tracker.map.LocalSatellite
import com.gpssequence.tracker.map.OfflineLayer
import com.gpssequence.tracker.map.OfflineMap
import com.gpssequence.tracker.map.ArrowLayer
import com.gpssequence.tracker.map.PathGraph
import com.gpssequence.tracker.map.PathNetwork
import com.gpssequence.tracker.map.PathStyle
import com.gpssequence.tracker.map.SatelliteLayer
import com.gpssequence.tracker.map.VertexLayer
import com.gpssequence.tracker.network.GpsSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mapsforge.core.graphics.Cap
import org.mapsforge.core.graphics.Join
import org.mapsforge.core.graphics.Paint
import org.mapsforge.core.graphics.Style
import org.mapsforge.core.model.LatLong
import org.mapsforge.core.model.Rotation
import org.mapsforge.core.model.Tile
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.android.util.AndroidUtil
import org.mapsforge.map.layer.Layer
import org.mapsforge.map.layer.cache.FileSystemTileCache
import org.mapsforge.map.layer.cache.InMemoryTileCache
import org.mapsforge.map.layer.cache.TileCache
import org.mapsforge.map.layer.cache.TwoLevelTileCache
import org.mapsforge.map.layer.download.TileDownloadLayer
import org.mapsforge.map.layer.download.tilesource.AbstractTileSource
import org.mapsforge.map.layer.overlay.Polyline
import org.mapsforge.map.reader.MapFile
import org.mapsforge.map.view.InputListener
import java.io.File
import java.net.URL
import kotlin.math.atan2
import kotlin.math.cos

/**
 * Zemljevid. Vse (izris, izračun poti, prenos ploščic) živi samo v tej aktivnosti; ko je zaprta,
 * od nje ne ostane nobena nit, časovnik ali naročilo na lokacijo.
 */
class MapActivity : AppCompatActivity() {

    private object Satellite : AbstractTileSource(arrayOf("services.arcgisonline.com"), 443) {
        init { userAgent = "GpsSequence" }
        override fun getParallelRequestsLimit() = 6
        override fun getTileUrl(tile: Tile) =
            URL("https://${hostNames[0]}/arcgis/rest/services/World_Imagery/MapServer/tile/${tile.zoomLevel}/${tile.tileY}/${tile.tileX}")
        override fun getZoomLevelMin(): Byte = 1
        override fun getZoomLevelMax(): Byte = AppConfig.SATELLITE_MAX_ZOOM.toByte()
        override fun hasAlpha() = false
    }

    private lateinit var binding: ActivityMapBinding
    private lateinit var db: GpsDatabaseHelper
    private lateinit var offlineMap: OfflineMap

    private var baseLayer: Layer? = null
    private var baseCache: TileCache? = null
    private var satellite = true

    private val pathLines = ArrayList<Polyline>()
    private val walkLines = ArrayList<Polyline>()
    @Volatile private var hub: DoubleArray? = null
    private lateinit var position: ArrowLayer
    private var lastPosition: LatLong? = null
    /** Karta sledi položaju in je obrnjena v smer hoje. */
    private var following = false
    private var bearingKnown = false

    private val store by lazy { PathStore(this) }
    private val edits by lazy { EditStore.getInstance(this) }
    private val roads by lazy { store.roads() }
    @Volatile private var network: PathNetwork? = null
    private var vertexLayer: VertexLayer? = null
    private var openVertices: List<VertexLayer.Vertex> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidGraphicFactory.createInstance(application)
        binding = ActivityMapBinding.inflate(layoutInflater)
        setContentView(binding.root)
        db = GpsDatabaseHelper.getInstance(this)
        offlineMap = OfflineMap(this)

        val density = resources.displayMetrics.density
        position = ArrowLayer(
            AppConfig.ARROW_SIZE_DP * density, AppConfig.WALK_COLOR, AppConfig.PATH_COLOR, AppConfig.ARROW_BORDER_DP * density
        )

        with(binding.mapView) {
            isClickable = true
            setBuiltInZoomControls(false)
            mapScaleBar.isVisible = true
            setZoomLevelMin(AppConfig.MAP_MIN_ZOOM.toByte())
            setZoomLevel(AppConfig.MAP_DEFAULT_ZOOM.toByte())
        }
        val downloading = offlineMap.progress() != null
        showBase(satellite = hasInternet() || offlineMap.satelliteFile.exists() || !offlineMap.isReady)
        binding.mapView.layerManager.layers.add(position)

        binding.btnLayer.setOnClickListener {
            if (satellite && !offlineMap.isReady) offerDownload() else showBase(!satellite)
        }
        binding.btnLocate.setOnClickListener { setFollowing(!following) }
        binding.btnOffPath.setOnClickListener { toggleOffPath() }
        binding.btnOpenVertex.setOnClickListener { markHere() }
        binding.mapView.addInputListener(object : InputListener {
            override fun onMoveEvent() { if (following) setFollowing(false, keepView = true) }
            override fun onZoomEvent() = Unit
        })

        db.getLastPoint()?.let { showPosition(it) }
        center()
        WalkPrompts.observe(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                OffPath.getInstance(this@MapActivity).state.collect {
                    binding.btnOffPath.setText(if (it.start == null) R.string.off_path_start else R.string.off_path_stop)
                }
            }
        }
        lifecycleScope.launch {
            val webhook = getSharedPreferences(AppConfig.PREFS_NAME, MODE_PRIVATE).getString(AppConfig.KEY_WEBHOOK, "")
            GpsSyncManager(this@MapActivity).syncEdits(webhook.orEmpty())
        }
        if (downloading) watchDownload()
        observeWalk()
    }

    override fun onStart() {
        super.onStart()
        LocationService.onScreenStart()
        binding.mapView.layerManager.proceed()
        if (baseLayer == null) showBase(satellite)
    }

    override fun onStop() {
        // Niti knjižnice tečejo tudi, ko zemljevida ni videti, in same preverjajo delo petkrat na sekundo.
        removeBase()
        binding.mapView.layerManager.pause()
        LocationService.onScreenStop()
        super.onStop()
    }

    override fun onDestroy() {
        binding.mapView.destroyAll()
        AndroidGraphicFactory.clearResourceMemoryCache()
        super.onDestroy()
    }

    private fun paint(color: Int, width: Float, style: Style): Paint =
        AndroidGraphicFactory.INSTANCE.createPaint().apply {
            setColor(color)
            setStrokeWidth(width)
            setStyle(style)
            setStrokeCap(Cap.ROUND)
            setStrokeJoin(Join.ROUND)
        }

    private fun hasInternet(): Boolean {
        val manager = getSystemService(ConnectivityManager::class.java)
        return manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    // --- Podlaga ---

    private fun showBase(satellite: Boolean) {
        val view = binding.mapView
        removeBase()

        // Satelit se riše 1:1 (256 px), karta z 512 px zaradi berljivih napisov. Za enako merilo
        // ima karta zato eno stopnjo povečave manj.
        val tileSize = if (satellite) 256 else 512
        val zoom = view.model.mapViewPosition.zoomLevel + (if (satellite == this.satellite) 0 else if (satellite) 1 else -1)
        this.satellite = satellite
        view.model.displayModel.setFixedTileSize(tileSize)
        view.setZoomLevelMax((if (satellite) AppConfig.SATELLITE_MAX_ZOOM else AppConfig.OFFLINE_MAX_ZOOM).toByte())
        view.setZoomLevel(zoom.toByte())

        var credit = getString(R.string.map_credit_offline)
        val cache: TileCache
        val layer: Layer
        @Suppress("DEPRECATION")
        val screen = Point().also(windowManager.defaultDisplay::getRealSize)
        if (satellite) {
            // Ogledane ploščice ostanejo na disku, zato znana okolica deluje tudi brez interneta.
            val dir = File(cacheDir, "satellite").apply { mkdirs() }
            val local = LocalSatellite.open(offlineMap.satelliteFile)
            val downloaded = FileSystemTileCache(AppConfig.SATELLITE_CACHE_TILES, dir, AndroidGraphicFactory.INSTANCE, true)
            cache = TwoLevelTileCache(
                InMemoryTileCache(AndroidUtil.getMinimumCacheSize(tileSize, AppConfig.TILE_CACHE_MARGIN, screen.x, screen.y)),
                if (local == null) downloaded else LocalFirstTileCache(local, downloaded, ::hasInternet)
            )
            credit = listOfNotNull(local?.attribution, getString(R.string.map_credit_satellite), getString(R.string.map_credit_roads)).joinToString("\n")
            layer = SatelliteLayer(cache, view.model.mapViewPosition, Satellite)
            layer.cacheTimeToLive = AppConfig.SATELLITE_CACHE_TTL_MS
        } else {
            cache = AndroidUtil.createTileCache(this, "offline", tileSize, screen.x, screen.y, AppConfig.TILE_CACHE_MARGIN)
            layer = OfflineLayer(cache, view.model.mapViewPosition, MapFile(offlineMap.file))
        }
        view.layerManager.layers.add(0, layer)
        if (layer is TileDownloadLayer) layer.start()
        baseLayer = layer
        baseCache = cache
        binding.btnLayer.setText(if (satellite) R.string.map_layer_offline else R.string.map_layer_satellite)
        binding.tvAttribution.text = credit
    }

    private fun removeBase() {
        baseLayer?.let { binding.mapView.layerManager.layers.remove(it); it.onDestroy() }
        baseCache?.destroy()
        baseLayer = null
        baseCache = null
    }

    private fun offerDownload() {
        if (offlineMap.progress() != null) return
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.map_download_question, AppConfig.OFFLINE_MAP_MB))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.map_download) { _, _ ->
                offlineMap.startDownload()
                watchDownload()
            }
            .show()
            .also(WalkPrompts::readableButtons)
    }

    private fun watchDownload() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val percent = withContext(Dispatchers.IO) { offlineMap.progress() } ?: break
                    showInfo(getString(R.string.map_download_progress, percent))
                    delay(2_000)
                }
                showInfo(null)
                if (offlineMap.isReady && satellite) showBase(satellite = false)
                this@launch.cancel()
            }
        }
    }

    private fun showInfo(text: String?) {
        binding.tvInfo.text = text
        binding.tvInfo.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    // --- Položaj in zadnja hoja ---

    private fun showPosition(p: GpsPoint) {
        val here = LatLong(p.latitude, p.longitude)
        lastPosition = here
        var bearing = position.bearing
        if (p.speed >= AppConfig.BEARING_MIN_SPEED && p.bearing != 0f) {
            val turn = (p.bearing - bearing + 540f) % 360f - 180f
            bearing = if (bearingKnown) (bearing + turn * AppConfig.BEARING_SMOOTHING + 360f) % 360f else p.bearing
            bearingKnown = true
        }
        position.set(here, bearing)
        if (following) turnMap(bearing)
    }

    /** Prvi dotik: karta sledi položaju, smer hoje je zgoraj. Drugi: sever je spet zgoraj. */
    private fun setFollowing(on: Boolean, keepView: Boolean = false) {
        following = on
        binding.btnLocate.setTextColor(if (on) AppConfig.WALK_COLOR else 0xFFFFFFFF.toInt())
        if (!keepView) turnMap(if (on) position.bearing else 0f)
    }

    private fun turnMap(bearing: Float) {
        with(binding.mapView) { rotate(Rotation(-bearing, width * 0.5f, height * 0.5f)) }
        center()
    }

    private fun center() {
        lastPosition?.let { binding.mapView.setCenter(it) }
    }

    private fun observeWalk() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                LocationService.serviceState.collect { state -> state.lastPoint?.let(::showPosition) }
            }
        }
        lifecycleScope.launch {
            val recent = ArrayList<Fix>()
            var lastId = 0L
            var pathsStarted = false
            var usedHub: DoubleArray? = null
            withContext(Dispatchers.Default) { hub = store.load()?.hub() }
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val walk = withContext(Dispatchers.Default) {
                        val sinceMs = System.currentTimeMillis() - AppConfig.WALK_LOOKBACK_H * 3_600_000L
                        val added = db.getRecentPoints(lastId, sinceMs)
                        if (added.isEmpty() && usedHub === hub) return@withContext null
                        usedHub = hub
                        added.lastOrNull()?.let { lastId = it.id }
                        added.filter { it.accuracy <= AppConfig.WALK_MAX_ACCURACY_M }.mapTo(recent) { it.toFix() }
                        recent.removeAll { it.t < sinceMs }
                        LastWalk.find(recent, hub, AppConfig.WALK_SMOOTH_S)
                    }
                    if (walk != null) {
                        drawWalk(walk)
                        if (!bearingKnown) useLastDirection(walk)
                    }
                    if (!pathsStarted) {
                        pathsStarted = true
                        loadPaths(beforeMs = walk?.firstOrNull()?.firstOrNull()?.t ?: Long.MAX_VALUE)
                    }
                    delay(AppConfig.WALK_REFRESH_MS)
                }
            }
        }
    }

    /** Dokler miruješ, puščica kaže v smer, v katero si nazadnje hodil. */
    private fun useLastDirection(walk: List<List<Fix>>) {
        val line = walk.lastOrNull() ?: return
        val end = LatLong(line.last().lat, line.last().lon)
        val before = line.asReversed().map { LatLong(it.lat, it.lon) }
            .firstOrNull { it.sphericalDistance(end) >= AppConfig.DIRECTION_BASE_M } ?: return
        bearingKnown = true
        val east = (end.longitude - before.longitude) * cos(Math.toRadians(end.latitude))
        val bearing = ((Math.toDegrees(atan2(east, end.latitude - before.latitude)) + 360.0) % 360.0).toFloat()
        lastPosition?.let { position.set(it, bearing) }
        if (following) turnMap(bearing)
    }

    private fun drawWalk(segments: List<List<Fix>>) {
        val layers = binding.mapView.layerManager.layers
        val stroke = paint(AppConfig.WALK_COLOR, AppConfig.WALK_WIDTH_DP * resources.displayMetrics.density, Style.STROKE)
        walkLines.forEach { layers.remove(it, false) }
        walkLines.clear()
        segments.mapTo(walkLines) { segment ->
            Polyline(stroke, AndroidGraphicFactory.INSTANCE).apply { setPoints(segment.map { LatLong(it.lat, it.lon) }) }
        }
        layers.addAll(layers.indexOf(vertexLayer ?: position), walkLines.toList<Layer>())
    }

    // --- Ustaljene poti ---

    /** Nariše shranjeno mrežo in ji doda sprehode, posnete od zadnjega odprtja (brez trenutne hoje). */
    private fun loadPaths(beforeMs: Long) {
        lifecycleScope.launch(Dispatchers.Default) {
            store.load()?.let { drawPaths(it) }
            val (updated, changed) = store.update(beforeMs) { percent ->
                withContext(Dispatchers.Main) { showInfo(getString(R.string.map_paths_progress, percent)) }
            }
            if (changed) hub = updated.hub()
            if (changed || network == null) drawPaths(updated)
            withContext(Dispatchers.Main) { showInfo(null) }
            // Popravki s telefona ali računalnika se pokažejo takoj.
            edits.revision.drop(1).collect { network?.let { drawPaths(it) } }
        }
    }

    private suspend fun drawPaths(network: PathNetwork) {
        this.network = network
        val graph = store.graph(network, roads)
        val density = resources.displayMetrics.density
        val strokes = HashMap<PathStyle, Paint>()
        fun place(x: Double, y: Double) = LatLong(graph.lat(y), graph.lon(x))
        fun points(e: PathGraph.Edge) = e.x.indices.map { place(e.x[it], e.y[it]) }
        val lines = graph.edges.map { edge ->
            val stroke = strokes.getOrPut(edge.style) {
                paint(WalkPrompts.color(edge.style.color), AppConfig.PATH_WIDTH_DP * density, Style.STROKE).apply {
                    if (edge.style.dashed) {
                        // Zaobljeni konci bi presledke zapolnili.
                        setStrokeCap(Cap.BUTT)
                        setDashPathEffect(FloatArray(2) { AppConfig.PATH_DASH_DP * density })
                    }
                }
            }
            Polyline(stroke, AndroidGraphicFactory.INSTANCE).apply { setPoints(points(edge)) }
        }
        val degrees = graph.degrees()
        val vertices = graph.pos.filter { it.key in graph.open || it.key in graph.kept || degrees[it.key] != 2 }
            .map { VertexLayer.Vertex(place(it.value[0], it.value[1]), it.key in graph.open) }
        val layer = VertexLayer(
            vertices, graph.edges.filter { it.style.color == "danger" }.map(::points),
            AppConfig.VERTEX_RADIUS_DP * density, AppConfig.VERTEX_BORDER_DP * density,
            AppConfig.PATH_COLOR, AppConfig.VERTEX_OPEN_COLOR, AppConfig.VERTEX_FULL_SIZE_ZOOM,
            AppConfig.WARNING_SPACING_DP * density, AppConfig.VERTEX_TAP_DP * density, ::askVertex
        )
        layer.zoom = { binding.mapView.model.mapViewPosition.zoomLevel }
        withContext(Dispatchers.Main) {
            val layers = binding.mapView.layerManager.layers
            pathLines.forEach { layers.remove(it, false) }
            pathLines.clear()
            pathLines.addAll(lines)
            layers.addAll(1, lines)
            vertexLayer?.let { layers.remove(it, false) }
            vertexLayer = layer
            openVertices = vertices.filter { it.open }
            layers.add(layers.indexOf(position), layer)
        }
    }

    // --- Izven poti in neraziskana križišča ---

    private fun askVertex(v: VertexLayer.Vertex) {
        WalkPrompts.vertexDialog(this, v.open) { done ->
            WalkPrompts.markVertex(this, v.place.latitude, v.place.longitude, open = !done)
        }
    }

    /** Označi križišče na trenutnem mestu; če je tu že neraziskano, vpraša, ali je zdaj raziskano. */
    private fun markHere() {
        val here = lastPosition ?: return Toast.makeText(this, R.string.vertex_no_position, Toast.LENGTH_SHORT).show()
        val near = openVertices.minByOrNull { it.place.sphericalDistance(here) }
            ?.takeIf { it.place.sphericalDistance(here) <= AppConfig.VERTEX_NEAR_M }
        if (near != null) askVertex(near)
        else WalkPrompts.markVertex(this, here.latitude, here.longitude, open = true)
    }

    private fun toggleOffPath() {
        val offPath = OffPath.getInstance(this)
        when {
            offPath.state.value.start != null -> offPath.finish()
            LocationService.serviceState.value.isRunning -> offPath.start()
            else -> Toast.makeText(this, R.string.off_path_needs_tracking, Toast.LENGTH_SHORT).show()
        }
    }
}
