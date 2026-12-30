package com.example.gpsmapcamera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.osmdroid.views.MapView

class MainActivity : AppCompatActivity() {
    companion object {
        private const val TAG = "GeoCam"
    }

    private lateinit var viewFinder: PreviewView
    private lateinit var tvGpsStatus: TextView
    private lateinit var tvMapDebug: TextView
    private lateinit var tvGestureHud: TextView
    private lateinit var btnMoreMenu: Button
    private lateinit var ivLastCapturedThumb: ImageView
    private lateinit var btnCapture: ImageButton
    private lateinit var btnSwitchCamera: ImageButton
    private lateinit var tvCameraMode: TextView
    private lateinit var tvVideoMode: TextView
    private val btnFlashToggle by lazy { findViewById<Button>(R.id.btnFlashToggle) }

    private lateinit var osmMapView: MapView
    private lateinit var tvLiveCityTitle: TextView
    private lateinit var tvLiveFullAddress: TextView
    private lateinit var tvLiveCoordinates: TextView
    private lateinit var tvLiveTimestamp: TextView
    private lateinit var tvLiveNote: TextView

    private lateinit var mapController: SatelliteMapController
    private lateinit var locationTracker: LocationTracker
    private lateinit var videoOverlayRenderer: VideoGeoOverlayRenderer
    private lateinit var cameraController: CameraCaptureController
    private lateinit var galleryController: SwipeableGalleryController

    private var selectedSizeMode = ImageSizeMode.ORIGINAL
    private var maxAllowedAccuracyMeters: Float = 10f
    private var currentLandNote: String = ""
    private var thumbnailRefreshJob: Job? = null

    private val requiredPermissions: Array<String>
        get() = buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
                add(Manifest.permission.READ_MEDIA_VIDEO)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }.toTypedArray()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { perms ->
            val cameraOk = perms[Manifest.permission.CAMERA] == true ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            val locationOk = perms[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (cameraOk && locationOk) {
                verifyGpsAndStart()
            } else {
                Toast.makeText(this, "Camera & Location permissions required.", Toast.LENGTH_LONG).show()
            }
            refreshBottomLeftThumbnail()
        }

    private val videoPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            val storageOk = Build.VERSION.SDK_INT > Build.VERSION_CODES.P ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
            val audioOk = !cameraController.pendingVideoWithAudio ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

            if (!storageOk) {
                Toast.makeText(this, "Storage permission is required to record video.", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            if (cameraController.pendingVideoWithAudio && !audioOk) {
                Toast.makeText(this, "Mic permission denied — recording video without audio.", Toast.LENGTH_SHORT).show()
            }
            if (cameraController.isVideoMode) {
                cameraController.startVideoRecording(withAudio = cameraController.pendingVideoWithAudio && audioOk)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SatelliteMapController.configureOsmDroid(applicationContext)
        setContentView(R.layout.activity_main)

        bindViews()
        setupControllers()
        setupListeners()
        updateCaptureModeUi()
        checkPermissions()
        refreshBottomLeftThumbnail()
    }

    private fun bindViews() {
        viewFinder = findViewById(R.id.viewFinder)
        tvGpsStatus = findViewById(R.id.tvGpsStatus)
        tvMapDebug = findViewById(R.id.tvMapDebug)
        tvGestureHud = findViewById(R.id.tvGestureHud)
        btnMoreMenu = findViewById(R.id.btnMoreMenu)
        ivLastCapturedThumb = findViewById(R.id.ivLastCapturedThumb)
        btnCapture = findViewById(R.id.btnCapture)
        btnSwitchCamera = findViewById(R.id.btnSwitchCamera)
        tvCameraMode = findViewById(R.id.tvCameraMode)
        tvVideoMode = findViewById(R.id.tvVideoMode)

        osmMapView = findViewById(R.id.osmMapView)
        tvLiveCityTitle = findViewById(R.id.tvLiveCityTitle)
        tvLiveFullAddress = findViewById(R.id.tvLiveFullAddress)
        tvLiveCoordinates = findViewById(R.id.tvLiveCoordinates)
        tvLiveTimestamp = findViewById(R.id.tvLiveTimestamp)
        tvLiveNote = findViewById(R.id.tvLiveNote)

        ivLastCapturedThumb.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        ivLastCapturedThumb.clipToOutline = true
        btnCapture.isEnabled = false
    }

    private fun setupControllers() {
        mapController = SatelliteMapController(
            activity = this,
            mapView = osmMapView,
            tvMapDebug = tvMapDebug,
            latestLocationProvider = { locationTracker.latestLocation }
        ).apply { setup() }

        locationTracker = LocationTracker(
            context = this,
            scope = lifecycleScope,
            landNoteProvider = { currentLandNote },
            onMockLocationDetected = {
                btnCapture.isEnabled = false
                tvGpsStatus.text = "MOCK GPS BLOCKED"
                tvGpsStatus.setTextColor(0xFFF44336.toInt())
            },
            onLocationUpdated = { loc, previewData ->
                evaluateAccuracyAndUpdateUi(loc)
                applyLiveOverlayPreview(loc, previewData)
            },
            onGeoDataResolved = { data ->
                applyGeoDataLabels(data)
            }
        )

        videoOverlayRenderer = VideoGeoOverlayRenderer(
            tag = TAG,
            locationProvider = { locationTracker.latestLocation },
            geoDataProvider = { locationTracker.latestGeoData },
            landNoteProvider = { currentLandNote },
            mapBitmapProvider = { mapController.captureBitmap() }
        )

        cameraController = CameraCaptureController(
            activity = this,
            tag = TAG,
            viewFinder = viewFinder,
            tvGestureHud = tvGestureHud,
            btnFlashToggle = btnFlashToggle,
            btnCapture = btnCapture,
            tvGpsStatus = tvGpsStatus,
            videoOverlayRenderer = videoOverlayRenderer,
            mapController = mapController,
            locationProvider = { locationTracker.latestLocation },
            landNoteProvider = { currentLandNote },
            sizeModeProvider = { selectedSizeMode },
            onModeUiChanged = { updateCaptureModeUi() },
            onMediaSaved = { uri -> refreshBottomLeftThumbnail(uri) }
        ).apply {
            setupCameraGestures()
            initFlashButton()
        }

        galleryController = SwipeableGalleryController(
            activity = this,
            tag = TAG,
            onAnimateTap = { v, action -> animateTap(v, action) },
            onStopCamera = { cameraController.stopCamera() },
            onStartCamera = { cameraController.startCamera() },
            onStopLocationUpdates = { locationTracker.stopUpdates() },
            onStartLocationUpdates = { locationTracker.startUpdates() },
            onRefreshThumbnail = { refreshBottomLeftThumbnail() },
            onShowProperties = { uri -> GeoCamDialogs.showPhotoPropertiesDialog(this, uri) },
            onPrintPhoto = { uri -> GeoCamDialogs.printPhoto(this, uri) },
            onRenamePhoto = { uri -> GeoCamDialogs.showRenamePhotoDialog(this, uri) }
        )
    }

    private fun setupListeners() {
        btnMoreMenu.setOnClickListener { showThreeDotsMenu(it) }

        ivLastCapturedThumb.setOnClickListener { view ->
            animateTap(view) {
                galleryController.open()
            }
        }

        tvCameraMode.setOnClickListener { cameraController.setVideoMode(false) }
        tvVideoMode.setOnClickListener { cameraController.setVideoMode(true) }

        btnCapture.setOnClickListener {
            if (cameraController.isVideoMode) {
                if (cameraController.isRecordingVideo) {
                    cameraController.stopVideoRecording()
                } else {
                    requestVideoRecording()
                }
            } else {
                cameraController.captureInstantPhoto()
            }
        }

        btnSwitchCamera.setOnClickListener { view ->
            animateTap(view) {
                cameraController.toggleCameraFacing()
            }
        }
    }

    private fun checkPermissions() {
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) verifyGpsAndStart() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun verifyGpsAndStart() {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            AlertDialog.Builder(this)
                .setTitle("Enable GPS")
                .setMessage("GPS is required for coordinates.")
                .setPositiveButton("Settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
                .show()
        }
        cameraController.startCamera()
        locationTracker.startUpdates()
    }

    private fun evaluateAccuracyAndUpdateUi(loc: Location) {
        val acc = loc.accuracy
        if (acc <= maxAllowedAccuracyMeters) {
            btnCapture.isEnabled = true
            tvGpsStatus.text = "READY • ±${acc.toInt()}m"
            tvGpsStatus.setTextColor(0xFF4CAF50.toInt())
        } else {
            btnCapture.isEnabled = false
            tvGpsStatus.text = "GPS ±${acc.toInt()}m (Need ${maxAllowedAccuracyMeters.toInt()}m)"
            tvGpsStatus.setTextColor(0xFFFFEB3B.toInt())
        }
    }

    private fun applyLiveOverlayPreview(loc: Location, previewData: GeoStampData) {
        tvLiveCoordinates.text = previewData.coordinates
        tvLiveTimestamp.text = previewData.timestamp
        tvLiveNote.text = previewData.note
        if (locationTracker.latestGeoData == null) {
            tvLiveCityTitle.text = previewData.cityTitle
            tvLiveFullAddress.text = previewData.fullAddress
        }
        mapController.updateLocation(loc)
    }

    private fun applyGeoDataLabels(data: GeoStampData) {
        tvLiveCityTitle.text = data.cityTitle
        tvLiveFullAddress.text = data.fullAddress
        tvLiveCoordinates.text = data.coordinates
        tvLiveTimestamp.text = data.timestamp
        tvLiveNote.text = data.note
    }

    private fun updateCaptureModeUi() {
        val isVideoMode = cameraController.isVideoMode
        val isRecordingVideo = cameraController.isRecordingVideo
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
        btnSwitchCamera.isEnabled = !isRecordingVideo
        btnSwitchCamera.alpha = if (isRecordingVideo) 0.4f else 1.0f
        btnSwitchCamera.contentDescription = if (cameraController.isFrontCamera) {
            "Switch to back camera"
        } else {
            "Switch to front camera"
        }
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

    private fun requestVideoRecording() {
        if (cameraController.isRecordingVideo) {
            cameraController.stopVideoRecording()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Record Audio?")
            .setMessage("Do you want to record audio along with the video?")
            .setPositiveButton("Yes") { _, _ -> launchVideoRecordingWithAudio(true) }
            .setNegativeButton("No") { _, _ -> launchVideoRecordingWithAudio(false) }
            .setNeutralButton("Cancel", null)
            .show()
    }

    private fun launchVideoRecordingWithAudio(includeAudio: Boolean) {
        cameraController.pendingVideoWithAudio = includeAudio
        val missing = videoPermissionsRequired(includeAudio).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            cameraController.startVideoRecording(withAudio = includeAudio)
        } else {
            videoPermissionLauncher.launch(missing.toTypedArray())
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

    private fun showThreeDotsMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Add Details")
        popup.menu.add(0, 2, 1, "GPS Accuracy Limit (${maxAllowedAccuracyMeters.toInt()}m)")
        popup.menu.add(0, 3, 2, "Image Size / Quality (${selectedSizeMode.name})")
        popup.menu.add(0, 4, 3, if (tvMapDebug.visibility == View.VISIBLE) "Hide Debug Logs" else "Show Debug Logs")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> GeoCamDialogs.showLandDetailsDialog(this, currentLandNote) { note ->
                    currentLandNote = note
                    tvLiveNote.text = if (note.isBlank()) "Note : Geo-Tagged Photo" else "Note : $note"
                    locationTracker.latestLocation?.let { locationTracker.refreshPreviewAndGeocode(it) }
                }
                2 -> GeoCamDialogs.showAccuracyLimitDialog(this, maxAllowedAccuracyMeters) { limit ->
                    maxAllowedAccuracyMeters = limit
                    locationTracker.latestLocation?.let { evaluateAccuracyAndUpdateUi(it) }
                }
                3 -> GeoCamDialogs.showImageSizeDialog(this, selectedSizeMode) { mode ->
                    selectedSizeMode = mode
                }
                4 -> tvMapDebug.visibility = if (tvMapDebug.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
            true
        }
        popup.show()
    }

    private fun refreshBottomLeftThumbnail(preferredUri: Uri? = null) {
        thumbnailRefreshJob?.cancel()
        ivLastCapturedThumb.setImageResource(android.R.drawable.ic_menu_gallery)
        thumbnailRefreshJob = lifecycleScope.launch {
            val uri = preferredUri ?: galleryController.fetchSavedMedia().firstOrNull()?.uri
            if (uri == null) {
                if (isActive) ivLastCapturedThumb.setImageBitmap(createDummyThumbnailBitmap())
                return@launch
            }
            val targetSize = (56f * resources.displayMetrics.density).toInt().coerceAtLeast(1)
            val thumbnail = galleryController.loadThumbnailBitmap(uri, targetSize, targetSize)
            if (!isActive) return@launch
            if (thumbnail != null) {
                ivLastCapturedThumb.setImageBitmap(thumbnail)
            } else {
                Log.e(TAG, "Unable to load thumbnail for saved media: $uri")
            }
        }
    }

    private fun createDummyThumbnailBitmap(): Bitmap {
        val size = 120
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.parseColor("#1E293B"))
        c.drawRoundRect(
            RectF(22f, 26f, 98f, 82f), 10f, 10f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#94A3B8")
                style = Paint.Style.STROKE
                strokeWidth = 4f
            }
        )
        c.drawPath(
            Path().apply {
                moveTo(30f, 74f)
                lineTo(52f, 48f)
                lineTo(68f, 64f)
                lineTo(78f, 54f)
                lineTo(90f, 74f)
                close()
            },
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#64748B") }
        )
        c.drawCircle(76f, 38f, 5f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FBBF24") })
        c.drawText(
            "0 PHOTOS", size / 2f, 104f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 14f
                textAlign = Paint.Align.CENTER
                isFakeBoldText = true
            }
        )
        return bmp
    }

    private fun animateTap(v: View, action: () -> Unit) {
        v.animate().scaleX(0.85f).scaleY(0.85f).setDuration(80).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(80).withEndAction { action() }.start()
        }.start()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::galleryController.isInitialized && galleryController.close()) {
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        mapController.onResume()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            locationTracker.startUpdates()
        }
    }

    override fun onPause() {
        if (cameraController.isRecordingVideo) cameraController.stopVideoRecording()
        super.onPause()
        mapController.onPause()
        locationTracker.stopUpdates()
    }

    override fun onDestroy() {
        cameraController.release()
        if (::galleryController.isInitialized) {
            galleryController.release()
        }
        super.onDestroy()
    }
}
