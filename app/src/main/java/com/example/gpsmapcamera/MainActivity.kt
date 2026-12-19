package com.example.gpsmapcamera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.preference.PreferenceManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.util.Log
import android.view.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import androidx.print.PrintHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.gms.location.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.MapTileProviderArray
import org.osmdroid.tileprovider.modules.MapTileModuleProviderBase
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.abs
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.util.concurrent.Executors
import kotlinx.coroutines.isActive
class MainActivity : AppCompatActivity() {
    companion object { private const val TAG = "GeoCam" }

    private lateinit var viewFinder: PreviewView
    private lateinit var tvGpsStatus: TextView
    private lateinit var tvMapDebug: TextView
    private lateinit var tvGestureHud: TextView
    private lateinit var btnMoreMenu: Button
    private lateinit var ivLastCapturedThumb: ImageView
    private lateinit var btnCapture: ImageButton

    private lateinit var osmMapView: MapView
    private var locationMarker: Marker? = null
    private lateinit var tvLiveCityTitle: TextView
    private lateinit var tvLiveFullAddress: TextView
    private lateinit var tvLiveCoordinates: TextView
    private lateinit var tvLiveTimestamp: TextView
    private lateinit var tvLiveNote: TextView

    private var camera: androidx.camera.core.Camera? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var activeGalleryOverlay: View? = null
    private var imageCapture: ImageCapture? = null
    private var currentZoomRatio = 1.0f
    private var currentExposureIndex = 0
    private var isLeftEdgeDrag = false
    private var touchStartY = 0f
    private var startExposureIndex = 0
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var selectedSizeMode = ImageSizeMode.ORIGINAL
    private var maxAllowedAccuracyMeters: Float = 10f

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private var locationCallback: LocationCallback? = null
    private var latestLocation: Location? = null
    private var latestGeoData: GeoStampData? = null
    private var currentLandNote: String = ""
    private var tilesLoaded = 0

    private val requiredPermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { perms ->
        if (perms[Manifest.permission.CAMERA] == true && perms[Manifest.permission.ACCESS_FINE_LOCATION] == true) verifyGpsAndStart()
        else Toast.makeText(this, "Camera & Location permissions required.", Toast.LENGTH_LONG).show()
    }
    private val btnFlashToggle by lazy { findViewById<Button>(R.id.btnFlashToggle) }
    private var isTorchOn = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val osmConf = Configuration.getInstance()
        val baseDir = File(cacheDir, "osmdroid").apply { mkdirs() }
        val tileCacheDir = File(baseDir, "tiles").apply { mkdirs() }
        osmConf.osmdroidBasePath = baseDir
        osmConf.osmdroidTileCache = tileCacheDir
        osmConf.userAgentValue = packageName
        osmConf.load(applicationContext, PreferenceManager.getDefaultSharedPreferences(applicationContext))

        setContentView(R.layout.activity_main)

        viewFinder = findViewById(R.id.viewFinder)
        tvGpsStatus = findViewById(R.id.tvGpsStatus)
        tvMapDebug = findViewById(R.id.tvMapDebug)
        tvGestureHud = findViewById(R.id.tvGestureHud)
        btnMoreMenu = findViewById(R.id.btnMoreMenu)
        ivLastCapturedThumb = findViewById(R.id.ivLastCapturedThumb)
        btnCapture = findViewById(R.id.btnCapture)

        ivLastCapturedThumb.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) { outline.setOval(0, 0, view.width, view.height) }
        }
        ivLastCapturedThumb.clipToOutline = true

        osmMapView = findViewById(R.id.osmMapView)
        tvLiveCityTitle = findViewById(R.id.tvLiveCityTitle)
        tvLiveFullAddress = findViewById(R.id.tvLiveFullAddress)
        tvLiveCoordinates = findViewById(R.id.tvLiveCoordinates)
        tvLiveTimestamp = findViewById(R.id.tvLiveTimestamp)
        tvLiveNote = findViewById(R.id.tvLiveNote)

        btnMoreMenu.setOnClickListener { showThreeDotsMenu(it) }
        setupSatelliteMap()
        setupCameraGestures()
        initFlashButton()
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        btnCapture.isEnabled = false
        checkPermissions()
        refreshBottomLeftThumbnail()

        ivLastCapturedThumb.setOnClickListener { openSwipeableGallery() }
        btnCapture.setOnClickListener { captureInstantPhoto() }
    }

    private fun initFlashButton() {
        btnFlashToggle.setOnClickListener {
        val cam = camera
        if (cam == null) {
            android.util.Log.w("FlashToggle", "Camera is null; cannot toggle torch")
            return@setOnClickListener
        }
        if (!cam.cameraInfo.hasFlashUnit()) {
            btnFlashToggle.visibility = View.GONE
            return@setOnClickListener
        }
        val targetState = !isTorchOn
        cam.cameraControl.enableTorch(targetState).addListener(
            {
                try {
                    // Confirm future completed without exception
                    cam.cameraControl.enableTorch(targetState).get()
                    isTorchOn = targetState
                    btnFlashToggle.text = "⚡"
                    btnFlashToggle.setTextColor(
                        if (isTorchOn) 0xFFFFD600.toInt() else 0xFFFFFFFF.toInt()
                    )
                } catch (e: Exception) {
                    android.util.Log.e("FlashToggle", "Failed to toggle torch", e)
                }
            },
            androidx.core.content.ContextCompat.getMainExecutor(this)
            )
        }
    }
    private fun showThreeDotsMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Add Details")
        popup.menu.add(0, 2, 1, "GPS Accuracy Limit (${maxAllowedAccuracyMeters.toInt()}m)")
        popup.menu.add(0, 3, 2, "Image Size / Quality (${selectedSizeMode.name})")
        popup.menu.add(0, 4, 3, if (tvMapDebug.visibility == View.VISIBLE) "Hide Debug Logs" else "Show Debug Logs")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> showLandDetailsDialog()
                2 -> showAccuracyLimitDialog()
                3 -> showImageSizeDialog()
                4 -> tvMapDebug.visibility = if (tvMapDebug.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
            true
        }
        popup.show()
    }

    private fun showAccuracyLimitDialog() {
        val options = floatArrayOf(10f, 8f, 6f, 4f)
        val labels = arrayOf("10 meters (Default)", "8 meters", "6 meters", "4 meters")
        val idx = options.indexOfFirst { it == maxAllowedAccuracyMeters }.coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle("GPS Accuracy Threshold").setSingleChoiceItems(labels, idx) { d, w ->
            maxAllowedAccuracyMeters = options.elementAt(w)
            latestLocation?.let { evaluateAccuracyAndUpdateUi(it) }
            d.dismiss()
        }.setNegativeButton("Cancel", null).show()
    }

    private fun showImageSizeDialog() {
        val modes = ImageSizeMode.values()
        val labels = modes.map { it.label }.toTypedArray()
        val idx = modes.indexOf(selectedSizeMode)
        AlertDialog.Builder(this).setTitle("Select Photo Size & Quality").setSingleChoiceItems(labels, idx) { d, w ->
            selectedSizeMode = modes.elementAt(w)
            d.dismiss()
        }.setNegativeButton("Cancel", null).show()
    }

    private fun showGestureHud(text: String) {
        tvGestureHud.text = text; tvGestureHud.visibility = View.VISIBLE
        tvGestureHud.removeCallbacks(hideHudRunnable); tvGestureHud.postDelayed(hideHudRunnable, 1100L)
    }
    private val hideHudRunnable = Runnable { tvGestureHud.visibility = View.GONE }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupCameraGestures() {
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                isLeftEdgeDrag = false
                val zs = camera?.cameraInfo?.zoomState?.value ?: return false
                currentZoomRatio = (currentZoomRatio * detector.scaleFactor).coerceIn(zs.minZoomRatio, zs.maxZoomRatio)
                camera?.cameraControl?.setZoomRatio(currentZoomRatio)
                showGestureHud(String.format(Locale.US, "Zoom: %.1fx", currentZoomRatio))
                return true
            }
        })
        viewFinder.setOnTouchListener { v, event ->
            scaleDetector.onTouchEvent(event)
            if (event.pointerCount != 1 || scaleDetector.isInProgress) { isLeftEdgeDrag = false; return@setOnTouchListener true }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> if (event.x.toInt() * 5 <= v.width) { isLeftEdgeDrag = true; touchStartY = event.y; startExposureIndex = currentExposureIndex } else isLeftEdgeDrag = false
                MotionEvent.ACTION_MOVE -> if (isLeftEdgeDrag) {
                    val dy = touchStartY - event.y
                    val range = camera?.cameraInfo?.exposureState?.exposureCompensationRange
                    if (range != null && abs(dy) > 12f) {
                        val target = (startExposureIndex + ((dy / (v.height * 0.45f)) * (range.upper - range.lower)).toInt()).coerceIn(range.lower, range.upper)
                        if (target != currentExposureIndex) {
                            currentExposureIndex = target
                            camera?.cameraControl?.setExposureCompensationIndex(target)
                            showGestureHud("Brightness: ${if (target > 0) "+" else ""}$target")
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isLeftEdgeDrag = false
            }
            true
        }
    }

    private fun createRedPinDrawable(): BitmapDrawable {
        val size = 84; val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888); val c = Canvas(bmp)
        val cx = size / 2f; val cy = size / 2f
        c.drawOval(RectF(cx - 12f, cy + 20f, cx + 12f, cy + 28f), Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#66000000") })
        val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E53935") }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 3.5f }
        val path = Path().apply { moveTo(cx, cy + 24f); cubicTo(cx - 24f, cy - 2f, cx - 22f, cy - 28f, cx, cy - 28f); cubicTo(cx + 22f, cy - 28f, cx + 24f, cy - 2f, cx, cy + 24f); close() }
        c.drawPath(path, pinPaint); c.drawPath(path, stroke)
        c.drawCircle(cx, cy - 10f, 7f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        return BitmapDrawable(resources, bmp)
    }

    private fun setupSatelliteMap() {
        val diskTileDir = File(cacheDir, "sat_tiles").apply { mkdirs() }
        val host = "server." + "arcgis" + "online.com"
        val tileSource = object : OnlineTileSourceBase("ESRI_Sat_Direct", 1, 18, 256, ".jpg", arrayOf("https://$host/ArcGIS/rest/services/World_Imagery/MapServer/tile/")) {
            override fun getTileURLString(pMapTileIndex: Long): String = "$baseUrl${MapTileIndex.getZoom(pMapTileIndex)}/${MapTileIndex.getY(pMapTileIndex)}/${MapTileIndex.getX(pMapTileIndex)}"
        }
        val downloader = object : MapTileModuleProviderBase(2, 40) {
            override fun getUsesDataConnection() = true; override fun getName() = "SatDL"; override fun getThreadGroupName() = "SatT"
            override fun getMinimumZoomLevel() = 1; override fun getMaximumZoomLevel() = 18
            override fun setTileSource(pTileSource: ITileSource?) {}
            override fun getTileLoader(): TileLoader = object : TileLoader() {
                override fun loadTile(idx: Long): android.graphics.drawable.Drawable? {
                    val f = File(diskTileDir, "${MapTileIndex.getZoom(idx)}_${MapTileIndex.getX(idx)}_${MapTileIndex.getY(idx)}.jpg")
                    if (f.exists() && f.length().toInt() != 0) BitmapFactory.decodeFile(f.absolutePath)?.let { return BitmapDrawable(resources, it) }
                    return try {
                        val conn = (URL(tileSource.getTileURLString(idx)).openConnection() as HttpURLConnection).apply {
                            setRequestProperty("User-Agent", "Mozilla/5.0"); setRequestProperty("Referer", "https://arcgis.com")
                            connectTimeout = 7000; readTimeout = 7000
                        }
                        if (conn.responseCode == 200) {
                            val bytes = conn.inputStream.use { it.readBytes() }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let {
                                FileOutputStream(f).use { out -> out.write(bytes) }
                                runOnUiThread { tilesLoaded++; tvMapDebug.text = "SAT OK ($tilesLoaded)"; tvMapDebug.setTextColor(0xFF00E676.toInt()) }
                                BitmapDrawable(resources, it)
                            }
                        } else null
                    } catch (e: Exception) { null }
                }
            }
        }
        osmMapView.tileProvider = MapTileProviderArray(tileSource, SimpleRegisterReceiver(this), arrayOf(downloader))
        osmMapView.setMultiTouchControls(false); osmMapView.setBuiltInZoomControls(false)
        osmMapView.controller.setZoom(18.0); osmMapView.controller.setCenter(GeoPoint(25.5941, 85.1376))
        locationMarker = Marker(osmMapView).apply { setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM); icon = createRedPinDrawable(); setOnMarkerClickListener { _, _ -> true } }
        osmMapView.overlays.add(locationMarker)
    }

    private fun checkPermissions() {
        val missing = requiredPermissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) verifyGpsAndStart() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun verifyGpsAndStart() {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            AlertDialog.Builder(this).setTitle("Enable GPS").setMessage("GPS is required for coordinates.")
                .setPositiveButton("Settings") { _, _ -> startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }.show()
        }
        startCamera(); startLiveLocationUpdates()
    }

    @SuppressLint("MissingPermission")
    private fun startLiveLocationUpdates() {
        stopLocationUpdates()
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 800L).setMinUpdateIntervalMillis(500L).build()
        val cb = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                if (GeoLocationHelper.isLocationMocked(loc)) {
                    latestLocation = null; btnCapture.isEnabled = false; tvGpsStatus.text = "MOCK GPS BLOCKED"; tvGpsStatus.setTextColor(0xFFF44336.toInt()); return
                }
                latestLocation = loc; evaluateAccuracyAndUpdateUi(loc); updateLiveOverlayPreview(loc)
            }
        }
        locationCallback = cb; fusedLocationClient.requestLocationUpdates(req, cb, Looper.getMainLooper())
    }

    private fun stopLocationUpdates() { locationCallback?.let { fusedLocationClient.removeLocationUpdates(it) }; locationCallback = null }

    private fun evaluateAccuracyAndUpdateUi(loc: Location) {
        val acc = loc.accuracy
        if (acc <= maxAllowedAccuracyMeters) { btnCapture.isEnabled = true; tvGpsStatus.text = "READY • ±${acc.toInt()}m"; tvGpsStatus.setTextColor(0xFF4CAF50.toInt()) }
        else { btnCapture.isEnabled = false; tvGpsStatus.text = "GPS ±${acc.toInt()}m (Need ${maxAllowedAccuracyMeters.toInt()}m)"; tvGpsStatus.setTextColor(0xFFFFEB3B.toInt()) }
    }

    private fun updateLiveOverlayPreview(loc: Location) {
        val gp = GeoPoint(loc.latitude, loc.longitude)
        osmMapView.controller.setCenter(gp); locationMarker?.position = gp; osmMapView.invalidate()
        lifecycleScope.launch {
            val data = GeoLocationHelper.buildGeoData(this@MainActivity, loc, currentLandNote)
            latestGeoData = data; tvLiveCityTitle.text = data.cityTitle; tvLiveFullAddress.text = data.fullAddress
            tvLiveCoordinates.text = data.coordinates; tvLiveTimestamp.text = data.timestamp; tvLiveNote.text = data.note
        }
    }

    private fun captureMapViewBitmap(): Bitmap? = try {
        if (osmMapView.width <= 0 || osmMapView.height <= 0) null
        else Bitmap.createBitmap(osmMapView.width, osmMapView.height, Bitmap.Config.ARGB_8888).also { osmMapView.draw(Canvas(it)) }
    } catch (e: Exception) { null }

    private fun showLandDetailsDialog() {
        val input = EditText(this).apply { hint = "add any details to show on image"; setText(currentLandNote) }
        AlertDialog.Builder(this).setTitle("Add Note").setView(input).setPositiveButton("Update") { _, _ ->
            currentLandNote = input.text.toString().trim()
            tvLiveNote.text = if (currentLandNote.isBlank()) "Note : Geo-Tagged Photo" else "Note : $currentLandNote"
            latestLocation?.let { updateLiveOverlayPreview(it) }
        }.setNegativeButton("Cancel", null).show()
    }

    private fun createDummyThumbnailBitmap(): Bitmap {
        val size = 120; val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888); val c = Canvas(bmp)
        c.drawColor(Color.parseColor("#1E293B"))
        c.drawRoundRect(RectF(22f, 26f, 98f, 82f), 10f, 10f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#94A3B8"); style = Paint.Style.STROKE; strokeWidth = 4f })
        c.drawPath(Path().apply { moveTo(30f, 74f); lineTo(52f, 48f); lineTo(68f, 64f); lineTo(78f, 54f); lineTo(90f, 74f); close() }, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#64748B") })
        c.drawCircle(76f, 38f, 5f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FBBF24") })
        c.drawText("0 PHOTOS", size / 2f, 104f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 14f; textAlign = Paint.Align.CENTER; isFakeBoldText = true })
        return bmp
    }

    private val galleryCache = object : android.util.LruCache<String, Bitmap>(
        ((Runtime.getRuntime().maxMemory() / 1024) / 8).toInt().coerceAtLeast(4096)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    private suspend fun fetchSavedPhotos(): MutableList<Uri> = withContext(Dispatchers.IO) {
        val uris = mutableListOf<Uri>()
        try {
            val projection = arrayOf(MediaStore.Images.Media._ID)
            val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf("%GeoCam%")
            val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"

            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    uris.add(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id))
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("GeoCam", "fetchSavedPhotos failed", e)
        }
        uris
    }

    private fun refreshBottomLeftThumbnail() {
        ivLastCapturedThumb.setImageBitmap(createDummyThumbnailBitmap())
        lifecycleScope.launch {
            val uris = fetchSavedPhotos()
            if (uris.isNotEmpty()) { ivLastCapturedThumb.setImageURI(null); ivLastCapturedThumb.setImageURI(uris.first()) }
        }
    }

    private fun animateTap(v: View, action: () -> Unit) {
        v.animate().scaleX(0.85f).scaleY(0.85f).setDuration(80).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(80).withEndAction { action() }.start()
        }.start()
    }

    private fun openSwipeableGallery() {
        lifecycleScope.launch {
            val uris = fetchSavedPhotos()
            if (uris.isEmpty()) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("No Captured Photos Yet")
                    .setMessage("Your GeoCamera folder is empty. Tap the shutter button when GPS is READY to capture your first photo.")
                    .setPositiveButton("OK", null)
                    .show()
                return@launch
            }

            var currentIndex = 0
            var isClosing = false
            val decorView = window.decorView as ViewGroup
            val displayMetrics = resources.displayMetrics
            val fallbackW = displayMetrics.widthPixels.coerceAtLeast(720)
            val fallbackH = displayMetrics.heightPixels.coerceAtLeast(1280)
            val root = FrameLayout(this@MainActivity).apply {
                setBackgroundColor(Color.BLACK)
                isClickable = true
                isFocusable = true
                elevation = 100f
                alpha = 0f
                scaleX = 0.96f
                scaleY = 0.96f
            }

            val closeGallery: () -> Unit = closeGallery@{
                if (isClosing) return@closeGallery
                isClosing = true
                activeGalleryOverlay = null
                root.animate()
                    .alpha(0f)
                    .scaleX(0.96f)
                    .scaleY(0.96f)
                    .setDuration(150)
                    .withEndAction {
                        decorView.removeView(root)
                        galleryCache.evictAll()
                        startCamera()
                        if (ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.ACCESS_FINE_LOCATION
                            ) == PackageManager.PERMISSION_GRANTED
                        ) {
                            startLiveLocationUpdates()
                        }
                    }
                    .start()
            }

            val lm = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            val recycler = RecyclerView(this@MainActivity).apply {
                layoutManager = lm
                setHasFixedSize(true)
                setItemViewCacheSize(2)
                adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                        val imageView = ImageView(parent.context).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            scaleType = ImageView.ScaleType.FIT_CENTER
                        }
                        return object : RecyclerView.ViewHolder(imageView) {}
                    }

                    override fun getItemCount(): Int = uris.size

                    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, pos: Int) {
                        val imageView = holder.itemView as ImageView
                        val uri = uris[pos]
                        val cacheKey = uri.toString()

                        (imageView.tag as? kotlinx.coroutines.Job)?.cancel()
                        imageView.tag = null

                        galleryCache.get(cacheKey)?.let { cached ->
                            if (!cached.isRecycled) {
                                imageView.setImageBitmap(cached)
                                return
                            }
                        }

                        imageView.setImageDrawable(null)
                        val reqW = holder.itemView.width.takeIf { w -> w > 0 } ?: fallbackW
                        val reqH = holder.itemView.height.takeIf { h -> h > 0 } ?: fallbackH

                        val job = lifecycleScope.launch {
                            val decoded = withContext(Dispatchers.IO) {
                                decodeSampledBitmap(uri, reqW, reqH)
                            }
                            if (decoded != null && isActive) {
                                galleryCache.put(cacheKey, decoded)
                                imageView.setImageBitmap(decoded)
                            }
                        }
                        imageView.tag = job
                    }

                    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
                        val imageView = holder.itemView as ImageView
                        (imageView.tag as? kotlinx.coroutines.Job)?.cancel()
                        imageView.tag = null
                        imageView.setImageDrawable(null)
                    }
                }
            }
            PagerSnapHelper().attachToRecyclerView(recycler)
            root.addView(
                recycler,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )

            val topHeader = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor("#F2000000"))
                setPadding(24, 96, 24, 24)
            }

            val btnBack = TextView(this@MainActivity).apply {
                text = "←"
                setTextColor(Color.WHITE)
                textSize = 26f
                gravity = Gravity.CENTER
                setPadding(16, 8, 24, 8)
                setOnClickListener { view -> animateTap(view) { closeGallery() } }
            }

            val counterTv = TextView(this@MainActivity).apply {
                text = "1 / ${uris.size}"
                setTextColor(Color.WHITE)
                textSize = 17f
                setPadding(12, 0, 12, 0)
            }

            val btnMenu = TextView(this@MainActivity).apply {
                text = "⋮"
                setTextColor(Color.WHITE)
                textSize = 28f
                gravity = Gravity.CENTER
                setPadding(28, 8, 20, 8)
            }

            topHeader.addView(btnBack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            topHeader.addView(counterTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            topHeader.addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            topHeader.addView(btnMenu, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            root.addView(topHeader, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

            recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    val pos = lm.findFirstVisibleItemPosition()
                    if (pos >= 0) {
                        currentIndex = pos
                        counterTv.text = "${pos + 1} / ${uris.size}"
                    }
                }
            })

            btnMenu.setOnClickListener { anchor ->
                animateTap(anchor) {
                    val uri = uris.getOrNull(currentIndex) ?: return@animateTap
                    val menu = PopupMenu(this@MainActivity, anchor)
                    menu.menu.add(0, 1, 0, "Share")
                    menu.menu.add(0, 2, 1, "Delete")
                    menu.menu.add(0, 3, 2, "Properties")
                    menu.menu.add(0, 4, 3, "Print")
                    menu.menu.add(0, 5, 4, "Rename")
                    menu.setOnMenuItemClickListener { item ->
                        when (item.itemId) {
                            1 -> startActivity(
                                Intent.createChooser(
                                    Intent(Intent.ACTION_SEND).apply {
                                        type = "image/jpeg"
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    },
                                    "Share Photo"
                                )
                            )
                            2 -> AlertDialog.Builder(this@MainActivity)
                                .setTitle("Delete Photo?")
                                .setMessage("Remove this photo from GeoCam?")
                                .setPositiveButton("Delete") { _, _ ->
                                    try {
                                        val removedIndex = currentIndex
                                        val removedUri = uris.removeAt(removedIndex)
                                        galleryCache.remove(removedUri.toString())
                                        contentResolver.delete(removedUri, null, null)
                                        refreshBottomLeftThumbnail()
                                        if (uris.isEmpty()) {
                                            closeGallery()
                                        } else {
                                            recycler.adapter?.notifyItemRemoved(removedIndex)
                                            currentIndex = removedIndex.coerceAtMost(uris.size - 1)
                                            recycler.adapter?.notifyItemRangeChanged(currentIndex, uris.size - currentIndex)
                                            counterTv.text = "${currentIndex + 1} / ${uris.size}"
                                        }
                                    } catch (e: Exception) {
                                        android.util.Log.e("GeoCam", "Delete photo failed", e)
                                    }
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                            3 -> showPhotoPropertiesDialog(uri)
                            4 -> printPhoto(uri)
                            5 -> showRenamePhotoDialog(uri)
                        }
                        true
                    }
                    menu.show()
                }
            }

            activeGalleryOverlay = root
            stopCamera()
            stopLocationUpdates()
            decorView.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).start()
        }
    }

    private fun showPhotoPropertiesDialog(uri: Uri) {
        var displayName = "Unknown.jpg"; var sizeKb = 0L; var relPath = "Pictures/GeoCam/"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, MediaStore.Images.Media.RELATIVE_PATH), null, null, null)?.use { c ->
            if (c.moveToFirst()) { displayName = c.getString(0) ?: displayName; sizeKb = c.getLong(1) / 1024L; relPath = c.getString(2) ?: relPath }
        }
        var gpsText = "Not embedded"; var mapLink = "Unavailable"; var dimsText = "Unknown"
        try {
            contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                exif.latLong?.let { ll ->
                    val latStr = String.format(Locale.US, "%.6f", ll.first())
                    val lonStr = String.format(Locale.US, "%.6f", ll.last())
                    gpsText = "Lat $latStr°, Long $lonStr°"
                    val mapsHost = "maps." + "google" + ".com"
                    mapLink = "https://$mapsHost/?q=$latStr,$lonStr"
                }
                val w = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0); val h = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                if (w != 0 && h != 0) dimsText = "${w} x ${h}"
            }
        } catch (e: Exception) {}

        val tv = TextView(this).apply {
            text = buildString {
                appendLine("File Name:")
                appendLine(displayName)
                appendLine()
                appendLine("Folder Path:")
                appendLine("/$relPath$displayName")
                appendLine()
                appendLine("GPS Coordinates:")
                appendLine(gpsText)
                appendLine()
                appendLine("Google Maps Location Link (Tap to open):")
                appendLine(mapLink)
                appendLine()
                appendLine("Resolution: $dimsText")
                append("File Size: $sizeKb KB")
            }
            textSize = 14f; setPadding(48, 32, 48, 16)
            Linkify.addLinks(this, Linkify.WEB_URLS)
            movementMethod = LinkMovementMethod.getInstance()
        }
        AlertDialog.Builder(this).setTitle("Properties").setView(tv).setPositiveButton("OK", null).show()
    }

    private fun printPhoto(uri: Uri) {
        try { PrintHelper(this).apply { scaleMode = PrintHelper.SCALE_MODE_FIT; printBitmap("Geo_Cam_Photo", uri) } }
        catch (e: Exception) { Toast.makeText(this, "Print unavailable", Toast.LENGTH_SHORT).show() }
    }

    private fun showRenamePhotoDialog(uri: Uri) {
        var currentName = ""
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) currentName = c.getString(0) ?: "" }
        val input = EditText(this).apply { setText(currentName.removeSuffix(".jpg").removeSuffix(".JPG")); hint = "Enter new photo name" }
        AlertDialog.Builder(this).setTitle("Rename").setView(input).setPositiveButton("Rename") { _, _ ->
            val newName = input.text.toString().trim()
            if (newName.isNotEmpty()) {
                try {
                    contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.DISPLAY_NAME, "$newName.jpg") }, null, null)
                    Toast.makeText(this, "Renamed to $newName.jpg", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) { Toast.makeText(this, "Rename failed", Toast.LENGTH_SHORT).show() }
            }
        }.setNegativeButton("Cancel", null).show()
    }

    private fun stopCamera() {
        try {
            cameraProvider?.unbindAll()
            camera = null
        } catch (e: Exception) {}
    }
    private fun decodeSampledBitmap(uri: Uri, reqWidth: Int, reqHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return null

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds, reqWidth, reqHeight)
        }
        return contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        }
    }

    private fun calculateInSampleSize(
        options: BitmapFactory.Options,
        reqWidth: Int,
        reqHeight: Int
    ): Int {
        val (height, width) = options.outHeight to options.outWidth
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }
private fun startCamera() {
    val future = ProcessCameraProvider.getInstance(this)
    future.addListener({
        try {
            val provider = future.get()
            cameraProvider = provider
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(viewFinder.surfaceProvider)
            }
            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setFlashMode(if (isTorchOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF)
                .build()
            provider.unbindAll()
            camera = provider.bindToLifecycle(
                this,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                imageCapture
            )
            val hasFlash = camera?.cameraInfo?.hasFlashUnit() == true
            btnFlashToggle.visibility = if (hasFlash) View.VISIBLE else View.GONE
            isTorchOn = false
            btnFlashToggle.text = "⚡"
            btnFlashToggle.setTextColor(0xFFFFFFFF.toInt())
        } catch (e: Exception) {
            android.util.Log.e("GeoCam", "startCamera failed", e)
        }
    }, ContextCompat.getMainExecutor(this))
}
private fun captureInstantPhoto() {
    val loc = latestLocation ?: return
    val capture = imageCapture ?: return
    if (!btnCapture.isEnabled) return

    btnCapture.isEnabled = false
    val mapSnapshot = captureMapViewBitmap()

    capture.takePicture(
        cameraExecutor,
        object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                lifecycleScope.launch {
                    var rotated: Bitmap? = null
                    try {
                        val rotation = image.imageInfo.rotationDegrees.toFloat()
                        rotated = withContext(Dispatchers.Default) {
                            val raw = image.toBitmap()
                            val matrix = Matrix().apply { postRotate(rotation) }
                            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also {
                                if (it !== raw) raw.recycle()
                            }
                        }
                        val data = latestGeoData ?: GeoLocationHelper.buildGeoData(
                            this@MainActivity, loc, currentLandNote
                        )
                        val savedUri = withContext(Dispatchers.IO) {
                            PhotoStamper.stampAndSaveForRegistry(
                                this@MainActivity, rotated, mapSnapshot, data, loc, selectedSizeMode
                            )
                        }
                        
                        if (savedUri != null) {
                            val thumb: Bitmap? = withContext(Dispatchers.IO) {
                            decodeSampledBitmap(savedUri, 240, 240)
                            }
                            if (thumb != null) {
                                ivLastCapturedThumb.setImageBitmap(thumb)
                            }
                            Toast.makeText(this@MainActivity, "Saved!", Toast.LENGTH_SHORT).show()
                        }
                    } catch (e: Exception) {
                        android.util.Log.e("GeoCam", "captureInstantPhoto failed", e)
                    } finally {
                        image.close()
                        rotated?.recycle()
                        mapSnapshot?.recycle()
                        btnCapture.isEnabled = true
                    }
                }
            }

            override fun onError(e: ImageCaptureException) {
                mapSnapshot?.recycle()
                runOnUiThread { btnCapture.isEnabled = true }
            }
        }
    )
}

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val overlay = activeGalleryOverlay
        if (overlay != null) {
            activeGalleryOverlay = null
            (window.decorView as ViewGroup).removeView(overlay)
            startCamera()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                startLiveLocationUpdates()
            }
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onResume() { super.onResume(); osmMapView.onResume(); if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) startLiveLocationUpdates() }
    override fun onPause() { super.onPause(); osmMapView.onPause(); stopLocationUpdates() }
}
