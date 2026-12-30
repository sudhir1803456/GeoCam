package com.example.gpsmapcamera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.location.Location
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.delay
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.MapTileProviderArray
import org.osmdroid.tileprovider.modules.MapTileModuleProviderBase
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

internal class SatelliteMapController(
    private val activity: AppCompatActivity,
    private val mapView: MapView,
    private val tvMapDebug: TextView,
    private val latestLocationProvider: () -> Location?
) {
    companion object {
        private const val MAP_UPDATE_DISTANCE_METERS = 5f
        private const val MAP_CAPTURE_MIN_TILE_WAIT_MS = 500L
        private const val MAP_CAPTURE_MAX_TILE_WAIT_MS = 2_000L
        private const val MAP_CAPTURE_TILE_QUIET_PERIOD_MS = 350L

        fun configureOsmDroid(context: Context) {
            val osmConf = Configuration.getInstance()
            val baseDir = File(context.cacheDir, "osmdroid").apply { mkdirs() }
            val tileCacheDir = File(baseDir, "tiles").apply { mkdirs() }
            osmConf.osmdroidBasePath = baseDir
            osmConf.osmdroidTileCache = tileCacheDir
            osmConf.userAgentValue = context.packageName
            val prefs = context.getSharedPreferences("${context.packageName}_preferences", Context.MODE_PRIVATE)
            osmConf.load(context.applicationContext, prefs)
        }
    }

    private var locationMarker: Marker? = null
    private var lastMapRenderedLocation: Location? = null
    @Volatile
    private var tilesLoaded = 0

    @SuppressLint("ClickableViewAccessibility")
    fun setup() {
        val diskTileDir = File(activity.cacheDir, "sat_tiles").apply { mkdirs() }
        val host = "server.arcgisonline.com"
        val tileSource = object : OnlineTileSourceBase(
            "ESRI_Sat_Direct", 1, 18, 256, ".jpg",
            arrayOf("https://$host/ArcGIS/rest/services/World_Imagery/MapServer/tile/")
        ) {
            override fun getTileURLString(pMapTileIndex: Long): String =
                "$baseUrl${MapTileIndex.getZoom(pMapTileIndex)}/${MapTileIndex.getY(pMapTileIndex)}/${MapTileIndex.getX(pMapTileIndex)}"
        }

        val downloader = object : MapTileModuleProviderBase(2, 40) {
            override fun getUsesDataConnection() = true
            override fun getName() = "SatDL"
            override fun getThreadGroupName() = "SatT"
            override fun getMinimumZoomLevel() = 1
            override fun getMaximumZoomLevel() = 18
            override fun setTileSource(pTileSource: ITileSource?) {}
            override fun getTileLoader(): TileLoader = object : TileLoader() {
                override fun loadTile(idx: Long): Drawable? {
                    val f = File(
                        diskTileDir,
                        "${MapTileIndex.getZoom(idx)}_${MapTileIndex.getX(idx)}_${MapTileIndex.getY(idx)}.jpg"
                    )
                    if (f.exists() && f.length().toInt() != 0) {
                        BitmapFactory.decodeFile(f.absolutePath)?.let {
                            return BitmapDrawable(activity.resources, it)
                        }
                    }
                    return try {
                        val conn = (URL(tileSource.getTileURLString(idx)).openConnection() as HttpURLConnection).apply {
                            setRequestProperty("User-Agent", "Mozilla/5.0")
                            setRequestProperty("Referer", "https://arcgis.com")
                            connectTimeout = 7000
                            readTimeout = 7000
                        }
                        if (conn.responseCode == 200) {
                            val bytes = conn.inputStream.use { it.readBytes() }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { bmp ->
                                FileOutputStream(f).use { out -> out.write(bytes) }
                                activity.runOnUiThread {
                                    tilesLoaded++
                                    tvMapDebug.text = "SAT OK ($tilesLoaded)"
                                    tvMapDebug.setTextColor(0xFF00E676.toInt())
                                }
                                BitmapDrawable(activity.resources, bmp)
                            }
                        } else null
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        }

        mapView.tileProvider = MapTileProviderArray(tileSource, SimpleRegisterReceiver(activity), arrayOf(downloader))
        mapView.setMultiTouchControls(false)
        mapView.zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        mapView.setFlingEnabled(false)
        mapView.controller.setZoom(18.0)
        mapView.controller.setCenter(GeoPoint(25.5941, 85.1376))

        locationMarker = Marker(mapView).apply {
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            icon = createRedPinDrawable()
            setOnMarkerClickListener { _, _ -> true }
        }
        mapView.overlays.add(locationMarker)
        installAutoRecenter()
    }

    fun updateLocation(loc: Location) {
        val gp = GeoPoint(loc.latitude, loc.longitude)
        locationMarker?.position = gp
        val lastRendered = lastMapRenderedLocation
        if (lastRendered == null || lastRendered.distanceTo(loc) >= MAP_UPDATE_DISTANCE_METERS) {
            mapView.controller.setCenter(gp)
            mapView.invalidate()
            lastMapRenderedLocation = Location(loc)
        }
    }

    fun recenterToLatestLocation() {
        latestLocationProvider()?.let { loc ->
            mapView.controller.setCenter(GeoPoint(loc.latitude, loc.longitude))
            mapView.invalidate()
            lastMapRenderedLocation = Location(loc)
        }
    }

    fun captureBitmap(): Bitmap? = try {
        if (mapView.width <= 0 || mapView.height <= 0) null
        else Bitmap.createBitmap(mapView.width, mapView.height, Bitmap.Config.ARGB_8888).also {
            mapView.draw(Canvas(it))
        }
    } catch (_: Exception) {
        null
    }

    suspend fun waitForSatelliteTiles() {
        val startedAt = SystemClock.elapsedRealtime()
        var lastTileChangeAt = startedAt
        var lastTileCount = tilesLoaded

        while (true) {
            delay(100L)
            val now = SystemClock.elapsedRealtime()
            val currentTileCount = tilesLoaded
            if (currentTileCount != lastTileCount) {
                lastTileCount = currentTileCount
                lastTileChangeAt = now
            }

            val elapsed = now - startedAt
            if (elapsed >= MAP_CAPTURE_MAX_TILE_WAIT_MS ||
                (elapsed >= MAP_CAPTURE_MIN_TILE_WAIT_MS &&
                    now - lastTileChangeAt >= MAP_CAPTURE_TILE_QUIET_PERIOD_MS)
            ) {
                return
            }
        }
    }

    fun invalidate() = mapView.invalidate()

    fun onResume() = mapView.onResume()

    fun onPause() = mapView.onPause()

    @SuppressLint("ClickableViewAccessibility")
    private fun installAutoRecenter() {
        mapView.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                view.post {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        recenterToLatestLocation()
                    }
                }
            }
            false
        }
    }

    private fun createRedPinDrawable(): BitmapDrawable {
        val size = 84
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f
        c.drawOval(
            RectF(cx - 12f, cy + 20f, cx + 12f, cy + 28f),
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#66000000") }
        )
        val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E53935") }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 3.5f
        }
        val path = Path().apply {
            moveTo(cx, cy + 24f)
            cubicTo(cx - 24f, cy - 2f, cx - 22f, cy - 28f, cx, cy - 28f)
            cubicTo(cx + 22f, cy - 28f, cx + 24f, cy - 2f, cx, cy + 24f)
            close()
        }
        c.drawPath(path, pinPaint)
        c.drawPath(path, stroke)
        c.drawCircle(cx, cy - 10f, 7f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        return BitmapDrawable(activity.resources, bmp)
    }
}
