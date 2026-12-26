package com.example.gpsmapcamera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Environment
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import android.graphics.*
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
import android.os.Handler
import androidx.camera.core.CameraEffect
import androidx.camera.effects.OverlayEffect
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.widget.VideoView
import android.widget.MediaController
class MainActivity : AppCompatActivity() {
    companion object {
        private const val TAG = "GeoCam"
        private const val MAP_UPDATE_DISTANCE_METERS = 5f
        private const val GEO_DATA_STALE_DISTANCE_METERS = 10f
        private const val MAP_CAPTURE_MIN_TILE_WAIT_MS = 500L
        private const val MAP_CAPTURE_MAX_TILE_WAIT_MS = 2_000L
        private const val MAP_CAPTURE_TILE_QUIET_PERIOD_MS = 350L
    }

    private lateinit var viewFinder: PreviewView
    private lateinit var tvGpsStatus: TextView
    private lateinit var tvMapDebug: TextView
    private lateinit var tvGestureHud: TextView
    private lateinit var btnMoreMenu: Button
    private lateinit var ivLastCapturedThumb: ImageView
    private lateinit var btnCapture: ImageButton

    private lateinit var tvCameraMode: TextView
    private lateinit var tvVideoMode: TextView

    private lateinit var osmMapView: MapView
    private var locationMarker: Marker? = null
    private lateinit var tvLiveCityTitle: TextView
    private lateinit var tvLiveFullAddress: TextView
    private lateinit var tvLiveCoordinates: TextView
    private lateinit var tvLiveTimestamp: TextView
    private lateinit var tvLiveNote: TextView

    private var camera: androidx.camera.core.Camera? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var isVideoMode = false
    private var isRecordingVideo = false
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
    private var lastMapRenderedLocation: Location? = null
    private var pendingGeoLocation: Location? = null
    private var geoDataUpdateJob: Job? = null
    private var thumbnailRefreshJob: Job? = null
    private var currentLandNote: String = ""
    private var tilesLoaded = 0
    private lateinit var galleryController: SwipeableGalleryController
    private var pendingVideoWithAudio = false
    private var cachedVideoMapBitmap: Bitmap? = null
    private var lastVideoMapCaptureMs = 0L
    private var latestCapturedMediaUri: Uri? = null
    private val requiredPermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { perms ->
        if (perms[Manifest.permission.CAMERA] == true && perms[Manifest.permission.ACCESS_FINE_LOCATION] == true) verifyGpsAndStart()
        else Toast.makeText(this, "Camera & Location permissions required.", Toast.LENGTH_LONG).show()
    }

    private fun drawGeoOverlayFrame(
        canvas: Canvas,
        rotationDegrees: Int
    ): Boolean {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        val loc = latestLocation
        val geo = latestGeoData
            ?: loc?.let { GeoLocationHelper.buildLivePreviewData(it, currentLandNote) }
            ?: return true

        val rootSave = canvas.save()
        try {
            val rawW = canvas.width.toFloat()
            val rawH = canvas.height.toFloat()

            val w: Float
            val h: Float
            when (rotationDegrees) {
                90 -> {
                    canvas.translate(0f, rawH)
                    canvas.rotate(-90f)
                    w = rawH
                    h = rawW
                }
                270 -> {
                    canvas.translate(rawW, 0f)
                    canvas.rotate(90f)
                    w = rawH
                    h = rawW
                }
                180 -> {
                    canvas.translate(rawW, rawH)
                    canvas.rotate(180f)
                    w = rawW
                    h = rawH
                }
                else -> {
                    w = rawW
                    h = rawH
                }
            }

            val now = SystemClock.elapsedRealtime()
            if (cachedVideoMapBitmap == null || now - lastVideoMapCaptureMs > 1_000L) {
                captureMapViewBitmap()?.let { cachedVideoMapBitmap = it }
                lastVideoMapCaptureMs = now
            }

            val margin = (minOf(w, h) * 0.025f).coerceAtLeast(18f)
            val horizontalPad = 14f
            val verticalPad = 12f
            val gapBetweenMapAndText = 14f

            // 1. Measure text layout first so the card fits tightly around content
            val maxCardWidth = (w - margin * 2f).coerceAtLeast(120f)
            val hasMap = cachedVideoMapBitmap?.let { !it.isRecycled } == true
            val initialMapSize = if (hasMap) {
                (minOf(w, h) * 0.18f).coerceIn(80f, maxCardWidth * 0.25f)
            } else {
                0f
            }
            val textLeftLocal = if (hasMap) {
                horizontalPad + initialMapSize + gapBetweenMapAndText
            } else {
                horizontalPad
            }
            val textWidth = (maxCardWidth - textLeftLocal - horizontalPad).coerceAtLeast(80f).toInt()

            val formattedNote = geo.note.trim().takeIf { it.isNotBlank() }?.let { noteText ->
                val cleanNote = noteText.removePrefix("Note").removePrefix(":").trim()
                "Note\u00A0: $cleanNote"
            }

            val lines = listOfNotNull(
                geo.cityTitle.trim().takeIf { it.isNotBlank() },
                geo.fullAddress.trim().takeIf { it.isNotBlank() },
                geo.coordinates.trim().takeIf { it.isNotBlank() },
                geo.timestamp.trim().takeIf { it.isNotBlank() },
                formattedNote
            )

            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = (minOf(w, h) * 0.025f).coerceIn(14f, 25f)
            }

            val text = lines.joinToString("\n")
            val layout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                StaticLayout.Builder
                    .obtain(text, 0, text.length, paint, textWidth)
                    .setMaxLines(7)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                StaticLayout(
                    text, paint, textWidth,
                    Layout.Alignment.ALIGN_NORMAL, 1.0f, 0f, false
                )
            }

            // 2. Match map height to text block height and wrap card tightly
            val mapSize = if (hasMap) {
                layout.height.toFloat().coerceIn(80f, maxCardWidth * 0.26f)
            } else {
                0f
            }
            val contentHeight = maxOf(mapSize, layout.height.toFloat())
            val bannerH = (contentHeight + verticalPad * 2f).coerceAtMost(h * 0.35f)
            val bottom = h - margin
            val top = bottom - bannerH
            val left = margin
            val right = w - margin
            val cardRect = RectF(left, top, right, bottom)

            val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#E60F172A")
            }
            canvas.drawRoundRect(cardRect, 18f, 18f, cardPaint)

            val cardSave = canvas.save()
            try {
                canvas.clipRect(cardRect)

                if (hasMap) {
                    cachedVideoMapBitmap?.let { mapBmp ->
                        val mapTop = top + (bannerH - mapSize) / 2f
                        val dst = RectF(
                            left + horizontalPad,
                            mapTop,
                            left + horizontalPad + mapSize,
                            mapTop + mapSize
                        )
                        val mapSave = canvas.save()
                        try {
                            val mapClipPath = Path().apply {
                                addRoundRect(dst, 12f, 12f, Path.Direction.CW)
                            }
                            canvas.clipPath(mapClipPath)
                            canvas.drawBitmap(mapBmp, null, dst, null)
                        } finally {
                            canvas.restoreToCount(mapSave)
                        }
                    }
                }

                val finalTextLeft = if (hasMap) {
                    left + horizontalPad + mapSize + gapBetweenMapAndText
                } else {
                    left + horizontalPad
                }
                val textTop = top + (bannerH - layout.height) / 2f
                val textSave = canvas.save()
                try {
                    canvas.translate(finalTextLeft, textTop)
                    layout.draw(canvas)
                } finally {
                    canvas.restoreToCount(textSave)
                }
            } finally {
                canvas.restoreToCount(cardSave)
            }
        } finally {
            canvas.restoreToCount(rootSave)
        }

        return true
    }

    private fun createVideoGeoOverlayEffect(): OverlayEffect {
        val effect = OverlayEffect(
            CameraEffect.VIDEO_CAPTURE,
            0, // queueDepth = 0 for synchronous drawing inside setOnDrawListener
            Handler(Looper.getMainLooper()),
            androidx.core.util.Consumer<Throwable> { throwable ->
                Log.e(TAG, "OverlayEffect error", throwable)
            }
        )

        effect.setOnDrawListener { frame ->
            drawGeoOverlayFrame(
                canvas = frame.overlayCanvas,
                rotationDegrees = frame.rotationDegrees
            )
        }

        return effect
    }
    private val videoPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            val storageOk = Build.VERSION.SDK_INT > Build.VERSION_CODES.P ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
            val audioOk = !pendingVideoWithAudio ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

            if (!storageOk) {
                Toast.makeText(this, "Storage permission is required to record video.", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            if (pendingVideoWithAudio && !audioOk) {
                Toast.makeText(this, "Mic permission denied — recording video without audio.", Toast.LENGTH_SHORT).show()
            }
            if (isVideoMode) {
                startVideoRecording(withAudio = pendingVideoWithAudio && audioOk)
            }
        }

    private fun videoPermissionsRequired(includeAudio: Boolean): Array<String> {
        val permissions = mutableListOf<String>()
        if (includeAudio) {
            permissions.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return permissions.toTypedArray()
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
        tvCameraMode = findViewById(R.id.tvCameraMode)
        tvVideoMode = findViewById(R.id.tvVideoMode)
        updateCaptureModeUi()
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
        galleryController = SwipeableGalleryController(
            activity = this,
            tag = TAG,
            onAnimateTap = { v, action -> animateTap(v, action) },
            onStopCamera = { stopCamera() },
            onStartCamera = { startCamera() },
            onStopLocationUpdates = { stopLocationUpdates() },
            onStartLocationUpdates = { startLiveLocationUpdates() },
            onRefreshThumbnail = { refreshBottomLeftThumbnail() },
            onShowProperties = { uri -> showPhotoPropertiesDialog(uri) },
            onPrintPhoto = { uri -> printPhoto(uri) },
            onRenamePhoto = { uri -> showRenamePhotoDialog(uri) }
        )
        checkPermissions()
        refreshBottomLeftThumbnail()

        ivLastCapturedThumb.setOnClickListener { view ->
            animateTap(view) { 
                val uri = latestCapturedMediaUri
                if (uri != null) {
                    openMediaInPreview(uri)
                } else {
                    galleryController.open()
                }
            }
        }    
        tvCameraMode.setOnClickListener { setVideoMode(false) }
        tvVideoMode.setOnClickListener { setVideoMode(true) }
        btnCapture.setOnClickListener {
            if (isVideoMode) {
                if (isRecordingVideo) stopVideoRecording() else requestVideoRecording()
            } else {
                captureInstantPhoto()
            }
        }
    }
    private fun setVideoMode(videoMode: Boolean) {
        if (isRecordingVideo || isVideoMode == videoMode) return
        isVideoMode = videoMode
        updateCaptureModeUi()
        if (cameraProvider != null) startCamera()
    }
    private fun isVideoUri(uri: Uri): Boolean {
        val mime = contentResolver.getType(uri)
        if (mime?.startsWith("video/") == true) return true
        return uri.toString().lowercase(Locale.US).endsWith(".mp4")
    }

    private fun openMediaInPreview(uri: Uri) {
        if (isVideoUri(uri)) {
            showVideoPreviewDialog(uri)
        } else {
            // Existing photo viewer / galleryController.open() flow
            galleryController.open()
        }
    }
    private fun updateCaptureModeUi() {
        val offset = 48f * resources.displayMetrics.density
        tvCameraMode.translationX = if (isVideoMode) -offset else 0f
        tvVideoMode.translationX = if (isVideoMode) 0f else offset
        tvCameraMode.setTextColor(if (isVideoMode) 0xFFB0BEC5.toInt() else 0xFFFFFFFF.toInt())
        tvVideoMode.setTextColor(if (isVideoMode) 0xFFFFFFFF.toInt() else 0xFFB0BEC5.toInt())
        tvCameraMode.isSelected = !isVideoMode
        tvVideoMode.isSelected = isVideoMode
        tvCameraMode.isEnabled = !isRecordingVideo
        tvVideoMode.isEnabled = !isRecordingVideo
        ivLastCapturedThumb.isEnabled = !isRecordingVideo
        btnCapture.setImageResource(
            when {
                isRecordingVideo -> R.drawable.ic_video_stop
                isVideoMode -> R.drawable.ic_video_record
                else -> R.drawable.ic_shutter_lens
            }
        )
        btnCapture.imageTintList = ColorStateList.valueOf(
            if (isVideoMode) 0xFFFF3B30.toInt() else 0xFF111318.toInt()
        )
        btnCapture.contentDescription = when {
            isRecordingVideo -> "Stop video recording"
            isVideoMode -> "Start video recording"
            else -> "Capture photo"
        }
        if (isRecordingVideo) {
            btnCapture.isEnabled = true
        }
    }
    private fun showVideoPreviewDialog(videoUri: Uri) {
        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            setPadding(16, 16, 16, 16)
        }

        val videoView = VideoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            setVideoURI(videoUri)
            val controller = MediaController(this@MainActivity).apply {
                setAnchorView(this@apply)
            }
            setMediaController(controller)
            setOnPreparedListener { mp ->
                mp.isLooping = false
                start()
            }
        }

        container.addView(videoView)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Recorded Video Preview")
            .setView(container)
            .setPositiveButton("Close") { d, _ -> d.dismiss() }
            .create()

        dialog.setOnDismissListener {
            videoView.stopPlayback()
        }

        dialog.show()
    }
    private fun requestVideoRecording() {
        if (isRecordingVideo) {
            stopVideoRecording()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Record Audio?")
            .setMessage("Do you want to record audio along with the video?")
            .setPositiveButton("Yes") { _, _ ->
                pendingVideoWithAudio = true
                val missing = videoPermissionsRequired(includeAudio = true).filter {
                    ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
                }
                if (missing.isEmpty()) {
                    startVideoRecording(withAudio = true)
                } else {
                    videoPermissionLauncher.launch(missing.toTypedArray())
                }
            }
            .setNegativeButton("No") { _, _ ->
                pendingVideoWithAudio = false
                val missing = videoPermissionsRequired(includeAudio = false).filter {
                    ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
                }
                if (missing.isEmpty()) {
                    startVideoRecording(withAudio = false)
                } else {
                    videoPermissionLauncher.launch(missing.toTypedArray())
                }
            }
            .setNeutralButton("Cancel", null)
            .show()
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
        osmMapView.setFlingEnabled(false)
        osmMapView.controller.setZoom(18.0); osmMapView.controller.setCenter(GeoPoint(25.5941, 85.1376))
        locationMarker = Marker(osmMapView).apply { setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM); icon = createRedPinDrawable(); setOnMarkerClickListener { _, _ -> true } }
        osmMapView.overlays.add(locationMarker)
        installMapAutoRecenter()
    }

    private fun installMapAutoRecenter() {
        osmMapView.setOnTouchListener { mapView, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                mapView.post {
                    if (!isFinishing && !isDestroyed) recenterMapToLatestLocation()
                }
            }
            false
        }
    }

    private fun recenterMapToLatestLocation() {
        latestLocation?.let { loc ->
            osmMapView.controller.setCenter(GeoPoint(loc.latitude, loc.longitude))
            osmMapView.invalidate()
            lastMapRenderedLocation = Location(loc)
        }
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
        //if (isRecordingVideo) return
        val acc = loc.accuracy
        if (acc <= maxAllowedAccuracyMeters) { btnCapture.isEnabled = true; tvGpsStatus.text = "READY • ±${acc.toInt()}m"; tvGpsStatus.setTextColor(0xFF4CAF50.toInt()) }
        else { btnCapture.isEnabled = false; tvGpsStatus.text = "GPS ±${acc.toInt()}m (Need ${maxAllowedAccuracyMeters.toInt()}m)"; tvGpsStatus.setTextColor(0xFFFFEB3B.toInt()) }
    }

    private fun updateLiveOverlayPreview(loc: Location) {
        val previewData = GeoLocationHelper.buildLivePreviewData(loc, currentLandNote)
        tvLiveCoordinates.text = previewData.coordinates
        tvLiveTimestamp.text = previewData.timestamp
        tvLiveNote.text = previewData.note
        if (latestGeoData == null) {
            tvLiveCityTitle.text = previewData.cityTitle
            tvLiveFullAddress.text = previewData.fullAddress
        }

        val gp = GeoPoint(loc.latitude, loc.longitude)
        locationMarker?.position = gp
        val lastRenderedLocation = lastMapRenderedLocation
        if (lastRenderedLocation == null || lastRenderedLocation.distanceTo(loc) >= MAP_UPDATE_DISTANCE_METERS) {
            osmMapView.controller.setCenter(gp)
            osmMapView.invalidate()
            lastMapRenderedLocation = Location(loc)
        }

        pendingGeoLocation = Location(loc)
        if (geoDataUpdateJob?.isActive == true) return

        geoDataUpdateJob = lifecycleScope.launch {
            while (isActive) {
                val requestedLocation = pendingGeoLocation ?: break
                pendingGeoLocation = null
                val data = GeoLocationHelper.buildGeoData(
                    this@MainActivity,
                    requestedLocation,
                    currentLandNote
                )
                val currentLocation = latestLocation
                if (currentLocation != null &&
                    currentLocation.distanceTo(requestedLocation) < GEO_DATA_STALE_DISTANCE_METERS
                ) {
                    latestGeoData = data
                    tvLiveCityTitle.text = data.cityTitle
                    tvLiveFullAddress.text = data.fullAddress
                    tvLiveCoordinates.text = data.coordinates
                    tvLiveTimestamp.text = data.timestamp
                    tvLiveNote.text = data.note
                }
            }
        }
    }

    private fun captureMapViewBitmap(): Bitmap? = try {
        if (osmMapView.width <= 0 || osmMapView.height <= 0) null
        else Bitmap.createBitmap(osmMapView.width, osmMapView.height, Bitmap.Config.ARGB_8888).also { osmMapView.draw(Canvas(it)) }
    } catch (e: Exception) { null }

    private suspend fun waitForSatelliteTiles() {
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

    private fun refreshBottomLeftThumbnail(preferredUri: Uri? = null) {
        thumbnailRefreshJob?.cancel()
        ivLastCapturedThumb.setImageResource(android.R.drawable.ic_menu_gallery)
        thumbnailRefreshJob = lifecycleScope.launch {
            val uri = preferredUri ?: galleryController.fetchSavedPhotos().firstOrNull()
            if (uri == null) {
                if (isActive) ivLastCapturedThumb.setImageBitmap(createDummyThumbnailBitmap())
                return@launch
            }
            val targetSize = (56f * resources.displayMetrics.density).toInt().coerceAtLeast(1)
            val thumbnail = galleryController.loadThumbnailBitmap(uri, targetSize, targetSize)
            latestCapturedMediaUri = uri
            if (!isActive) return@launch
            if (thumbnail != null) {
                ivLastCapturedThumb.setImageBitmap(thumbnail)
            } else {
                android.util.Log.e("GeoCam", "Unable to load thumbnail for saved photo: $uri")
            }
        }
    }

    private fun animateTap(v: View, action: () -> Unit) {
        v.animate().scaleX(0.85f).scaleY(0.85f).setDuration(80).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(80).withEndAction { action() }.start()
        }.start()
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

private var activeVideoOverlayEffect: OverlayEffect? = null

private fun startCamera() {
    val future = ProcessCameraProvider.getInstance(this)
    future.addListener({
        try {
            val provider = future.get()
            cameraProvider = provider
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(viewFinder.surfaceProvider)
            }
            val useCases = mutableListOf<UseCase>(preview)
            if (isVideoMode) {
                imageCapture = null
                videoCapture = VideoCapture.withOutput(
                    Recorder.Builder()
                        .setQualitySelector(QualitySelector.from(Quality.HD))
                        .build()
                )
                useCases.add(videoCapture!!)
            } else {
                videoCapture = null
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setFlashMode(if (isTorchOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF)
                    .build()
                useCases.add(imageCapture!!)
            }

            activeVideoOverlayEffect = null

            provider.unbindAll()
            camera = if (isVideoMode && videoCapture != null) {
                val effect = createVideoGeoOverlayEffect()
                activeVideoOverlayEffect = effect
                val group = UseCaseGroup.Builder()
                    .addUseCase(preview)
                    .addUseCase(videoCapture!!)
                    .addEffect(effect)
                    .build()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, group)
            } else {
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    *useCases.toTypedArray()
                )
            }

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
private var recordingTimerJob: Job? = null
private var recordingElapsedMs = 0L

private var savedHudGravity: Int? = null
private var savedHudTopMargin: Int? = null

private fun startRecordingTimer(initialElapsedMs: Long = 0L) {
    recordingElapsedMs = initialElapsedMs
    recordingTimerJob?.cancel()
    tvGestureHud.removeCallbacks(hideHudRunnable)

    val lp = tvGestureHud.layoutParams
    if (lp is FrameLayout.LayoutParams) {
        if (savedHudGravity == null) {
            savedHudGravity = lp.gravity
            savedHudTopMargin = lp.topMargin
        }
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.topMargin = (56f * resources.displayMetrics.density).toInt()
        tvGestureHud.layoutParams = lp
    } else if (lp is androidx.constraintlayout.widget.ConstraintLayout.LayoutParams) {
        if (savedHudTopMargin == null) {
            savedHudTopMargin = lp.topMargin
        }
        lp.bottomToBottom = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.UNSET
        lp.topToTop = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
        lp.startToStart = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
        lp.endToEnd = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
        lp.topMargin = (56f * resources.displayMetrics.density).toInt()
        tvGestureHud.layoutParams = lp
    }

    tvGestureHud.visibility = View.VISIBLE
    tvGestureHud.setTextColor(0xFFFF5252.toInt())
    updateRecordingTimerLabel(recordingElapsedMs)

    val anchorRealtimeMs = SystemClock.elapsedRealtime() - recordingElapsedMs
    recordingTimerJob = lifecycleScope.launch {
        while (isActive && isRecordingVideo) {
            recordingElapsedMs = (SystemClock.elapsedRealtime() - anchorRealtimeMs).coerceAtLeast(0L)
            updateRecordingTimerLabel(recordingElapsedMs)
            delay(500L)
        }
    }
}

private fun stopRecordingTimer() {
    recordingTimerJob?.cancel()
    recordingTimerJob = null
    recordingElapsedMs = 0L

    val lp = tvGestureHud.layoutParams
    if (lp is FrameLayout.LayoutParams && savedHudGravity != null) {
        lp.gravity = savedHudGravity!!
        lp.topMargin = savedHudTopMargin ?: 0
        tvGestureHud.layoutParams = lp
    } else if (lp is androidx.constraintlayout.widget.ConstraintLayout.LayoutParams) {
        lp.topToTop = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
        lp.bottomToBottom = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
        lp.startToStart = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
        lp.endToEnd = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
        lp.topMargin = savedHudTopMargin ?: 0
        tvGestureHud.layoutParams = lp
    }
    savedHudGravity = null
    savedHudTopMargin = null

    tvGestureHud.setTextColor(0xFFFFFFFF.toInt())
    tvGestureHud.visibility = View.GONE
}

private fun updateRecordingTimerLabel(elapsedMs: Long) {
    val totalSeconds = elapsedMs / 1000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    val audioState = if (pendingVideoWithAudio) "MIC" else "MUTED"
    tvGestureHud.text = String.format(Locale.US, "REC %02d:%02d  [%s]", minutes, seconds, audioState)
}

@SuppressLint("MissingPermission")
    private fun startVideoRecording(withAudio: Boolean) {
        val vc = videoCapture ?: return
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "GeoCam_VID_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/GeoCam")
            }
        }
        val outputOptions = MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(values).build()

        var pending = vc.output.prepareRecording(this, outputOptions)
        if (withAudio) {
            pending = pending.withAudioEnabled()
        }

        activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    isRecordingVideo = true
                    updateCaptureModeUi()
                    startRecordingTimer(0L)
                }
                is VideoRecordEvent.Status -> {
                    if (isRecordingVideo) {
                        recordingElapsedMs = event.recordingStats.recordedDurationNanos / 1_000_000L
                        updateRecordingTimerLabel(recordingElapsedMs)
                    }
                }
                is VideoRecordEvent.Finalize -> {
                    isRecordingVideo = false
                    activeRecording = null
                    updateCaptureModeUi()
                    if (event.hasError()) {
                        Log.e(TAG, "Video recording error: ${event.error}", event.cause)
                    } else {
                        refreshBottomLeftThumbnail(event.outputResults.outputUri)
                    }
                }
            }
        }
    }

private fun stopVideoRecording() {
    stopRecordingTimer()
    val recording = activeRecording ?: return
    btnCapture.isEnabled = false
    tvGpsStatus.text = "SAVING VIDEO..."
    tvGpsStatus.setTextColor(0xFFFF3B30.toInt())
    recording.stop()
}

private fun captureInstantPhoto() {
    val loc = latestLocation ?: return
    val capture = imageCapture ?: return
    if (!btnCapture.isEnabled) return

    btnCapture.isEnabled = false
    recenterMapToLatestLocation()

    capture.takePicture(
        cameraExecutor,
        object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                lifecycleScope.launch {
                    var rotated: Bitmap? = null
                    var mapSnapshot: Bitmap? = null
                    try {
                        val rotation = image.imageInfo.rotationDegrees.toFloat()
                        rotated = withContext(Dispatchers.Default) {
                            val raw = image.toBitmap()
                            val matrix = Matrix().apply { postRotate(rotation) }
                            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also {
                                if (it !== raw) raw.recycle()
                            }
                        }
                        val data = GeoLocationHelper.buildGeoData(
                            this@MainActivity, loc, currentLandNote
                        )
                        recenterMapToLatestLocation()
                        waitForSatelliteTiles()
                        osmMapView.invalidate()
                        mapSnapshot = captureMapViewBitmap()
                        val savedUri = withContext(Dispatchers.IO) {
                            PhotoStamper.stampAndSaveForRegistry(
                                this@MainActivity, rotated, mapSnapshot, data, loc, selectedSizeMode
                            )
                        }
                        
                        if (savedUri != null) {
                            Toast.makeText(this@MainActivity, "Saved!", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this@MainActivity, "Photo could not be saved", Toast.LENGTH_SHORT).show()
                        }
                        refreshBottomLeftThumbnail(savedUri)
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
                runOnUiThread { btnCapture.isEnabled = true }
            }
        }
    )
}

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::galleryController.isInitialized && galleryController.close()) {
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onResume() { super.onResume(); osmMapView.onResume(); if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) startLiveLocationUpdates() }
    override fun onPause() { if (isRecordingVideo) stopVideoRecording(); super.onPause(); osmMapView.onPause(); stopLocationUpdates() }
    override fun onDestroy() {
        if (isRecordingVideo) stopVideoRecording()
        if (::galleryController.isInitialized) {
            galleryController.release()
        }
        super.onDestroy()
    }

}
