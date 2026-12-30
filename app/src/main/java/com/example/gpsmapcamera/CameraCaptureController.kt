package com.example.gpsmapcamera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Matrix
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.UseCaseGroup
import androidx.camera.effects.OverlayEffect
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

internal class CameraCaptureController(
    private val activity: AppCompatActivity,
    private val tag: String = "GeoCam",
    private val viewFinder: PreviewView,
    private val tvGestureHud: TextView,
    private val btnFlashToggle: Button,
    private val btnCapture: ImageButton,
    private val tvGpsStatus: TextView,
    private val videoOverlayRenderer: VideoGeoOverlayRenderer,
    private val mapController: SatelliteMapController,
    private val locationProvider: () -> Location?,
    private val landNoteProvider: () -> String,
    private val sizeModeProvider: () -> ImageSizeMode,
    private val onModeUiChanged: () -> Unit,
    private val onMediaSaved: (Uri?) -> Unit
) {
    private var camera: Camera? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var activeVideoOverlayEffect: OverlayEffect? = null

    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private var currentZoomRatio = 1.0f
    private var currentExposureIndex = 0
    private var isLeftEdgeDrag = false
    private var touchStartY = 0f
    private var startExposureIndex = 0
    private var isTorchOn = false

    private var recordingTimerJob: Job? = null
    private var recordingElapsedMs = 0L
    private var savedHudGravity: Int? = null
    private var savedHudTopMargin: Int? = null

    var isVideoMode: Boolean = false
        private set

    var isRecordingVideo: Boolean = false
        private set

    var isFrontCamera: Boolean = false
        private set

    var pendingVideoWithAudio: Boolean = false

    private val hideHudRunnable = Runnable { tvGestureHud.visibility = View.GONE }

    fun setVideoMode(videoMode: Boolean) {
        if (isRecordingVideo || isVideoMode == videoMode) return
        isVideoMode = videoMode
        onModeUiChanged()
        if (cameraProvider != null) startCamera()
    }

    fun toggleCameraFacing() {
        if (isRecordingVideo) return
        val nextFront = !isFrontCamera
        val targetSelector = if (nextFront) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }
        val provider = cameraProvider
        if (provider != null) {
            val hasTarget = try {
                provider.hasCamera(targetSelector)
            } catch (_: Exception) {
                false
            }
            if (!hasTarget) {
                Toast.makeText(
                    activity,
                    if (nextFront) "Front camera unavailable" else "Back camera unavailable",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
        }
        isFrontCamera = nextFront
        currentZoomRatio = 1.0f
        currentExposureIndex = 0
        onModeUiChanged()
        startCamera()
    }

    fun initFlashButton() {
        btnFlashToggle.setOnClickListener {
            val cam = camera
            if (cam == null) {
                Log.w("FlashToggle", "Camera is null; cannot toggle torch")
                return@setOnClickListener
            }
            if (!cam.cameraInfo.hasFlashUnit()) {
                btnFlashToggle.visibility = View.GONE
                return@setOnClickListener
            }
            val targetState = !isTorchOn
            val future = cam.cameraControl.enableTorch(targetState)
            future.addListener(
                {
                    try {
                        future.get()
                        isTorchOn = targetState
                        btnFlashToggle.text = "⚡"
                        btnFlashToggle.setTextColor(
                            if (isTorchOn) 0xFFFFD600.toInt() else 0xFFFFFFFF.toInt()
                        )
                    } catch (e: Exception) {
                        Log.e("FlashToggle", "Failed to toggle torch", e)
                    }
                },
                ContextCompat.getMainExecutor(activity)
            )
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun setupCameraGestures() {
        val scaleDetector = ScaleGestureDetector(
            activity,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    isLeftEdgeDrag = false
                    val zs = camera?.cameraInfo?.zoomState?.value ?: return false
                    currentZoomRatio = (currentZoomRatio * detector.scaleFactor)
                        .coerceIn(zs.minZoomRatio, zs.maxZoomRatio)
                    camera?.cameraControl?.setZoomRatio(currentZoomRatio)
                    showGestureHud(String.format(Locale.US, "Zoom: %.1fx", currentZoomRatio))
                    return true
                }
            }
        )
        viewFinder.setOnTouchListener { v, event ->
            scaleDetector.onTouchEvent(event)
            if (event.pointerCount != 1 || scaleDetector.isInProgress) {
                isLeftEdgeDrag = false
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (event.x.toInt() * 5 <= v.width) {
                        isLeftEdgeDrag = true
                        touchStartY = event.y
                        startExposureIndex = currentExposureIndex
                    } else {
                        isLeftEdgeDrag = false
                    }
                }
                MotionEvent.ACTION_MOVE -> if (isLeftEdgeDrag) {
                    val dy = touchStartY - event.y
                    val range = camera?.cameraInfo?.exposureState?.exposureCompensationRange
                    if (range != null && abs(dy) > 12f) {
                        val target = (startExposureIndex +
                            ((dy / (v.height * 0.45f)) * (range.upper - range.lower)).toInt())
                            .coerceIn(range.lower, range.upper)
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

    fun startCamera() {
        val future = ProcessCameraProvider.getInstance(activity)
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

                val cameraSelector = if (isFrontCamera) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }

                activeVideoOverlayEffect = null
                provider.unbindAll()
                camera = if (isVideoMode && videoCapture != null) {
                    val effect = videoOverlayRenderer.createOverlayEffect()
                    activeVideoOverlayEffect = effect
                    val group = UseCaseGroup.Builder()
                        .addUseCase(preview)
                        .addUseCase(videoCapture!!)
                        .addEffect(effect)
                        .build()
                    provider.bindToLifecycle(activity, cameraSelector, group)
                } else {
                    provider.bindToLifecycle(
                        activity,
                        cameraSelector,
                        *useCases.toTypedArray()
                    )
                }

                val hasFlash = camera?.cameraInfo?.hasFlashUnit() == true
                btnFlashToggle.visibility = if (hasFlash) View.VISIBLE else View.GONE
                isTorchOn = false
                btnFlashToggle.text = "⚡"
                btnFlashToggle.setTextColor(0xFFFFFFFF.toInt())
            } catch (e: Exception) {
                Log.e(tag, "startCamera failed", e)
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    fun stopCamera() {
        try {
            cameraProvider?.unbindAll()
            camera = null
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    fun startVideoRecording(withAudio: Boolean) {
        val vc = videoCapture ?: return
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "GeoCam_VID_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/GeoCam")
            }
        }
        val outputOptions = MediaStoreOutputOptions.Builder(
            activity.contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(values).build()

        var pending = vc.output.prepareRecording(activity, outputOptions)
        if (withAudio) {
            pending = pending.withAudioEnabled()
        }

        activeRecording = pending.start(ContextCompat.getMainExecutor(activity)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    isRecordingVideo = true
                    onModeUiChanged()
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
                    onModeUiChanged()
                    if (event.hasError()) {
                        Log.e(tag, "Video recording error: ${event.error}", event.cause)
                    } else {
                        onMediaSaved(event.outputResults.outputUri)
                    }
                }
            }
        }
    }

    fun stopVideoRecording() {
        stopRecordingTimer()
        val recording = activeRecording ?: return
        btnCapture.isEnabled = false
        tvGpsStatus.text = "SAVING VIDEO..."
        tvGpsStatus.setTextColor(0xFFFF3B30.toInt())
        recording.stop()
    }

    fun captureInstantPhoto() {
        val loc = locationProvider() ?: return
        val capture = imageCapture ?: return
        if (!btnCapture.isEnabled) return

        btnCapture.isEnabled = false
        mapController.recenterToLatestLocation()

        capture.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    activity.lifecycleScope.launch {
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
                                activity, loc, landNoteProvider()
                            )
                            mapController.recenterToLatestLocation()
                            mapController.waitForSatelliteTiles()
                            mapController.invalidate()
                            mapSnapshot = mapController.captureBitmap()
                            val savedUri = withContext(Dispatchers.IO) {
                                PhotoStamper.stampAndSaveForRegistry(
                                    activity, rotated, mapSnapshot, data, loc, sizeModeProvider()
                                )
                            }

                            if (savedUri != null) {
                                Toast.makeText(activity, "Saved!", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(activity, "Photo could not be saved", Toast.LENGTH_SHORT).show()
                            }
                            onMediaSaved(savedUri)
                        } catch (e: Exception) {
                            Log.e(tag, "captureInstantPhoto failed", e)
                        } finally {
                            image.close()
                            rotated?.recycle()
                            mapSnapshot?.recycle()
                            btnCapture.isEnabled = true
                        }
                    }
                }

                override fun onError(e: ImageCaptureException) {
                    activity.runOnUiThread { btnCapture.isEnabled = true }
                }
            }
        )
    }

    fun release() {
        if (isRecordingVideo) stopVideoRecording()
        tvGestureHud.removeCallbacks(hideHudRunnable)
        stopCamera()
        videoOverlayRenderer.release()
        cameraExecutor.shutdown()
    }

    private fun showGestureHud(text: String) {
        tvGestureHud.text = text
        tvGestureHud.visibility = View.VISIBLE
        tvGestureHud.removeCallbacks(hideHudRunnable)
        tvGestureHud.postDelayed(hideHudRunnable, 1100L)
    }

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
            lp.topMargin = (56f * activity.resources.displayMetrics.density).toInt()
            tvGestureHud.layoutParams = lp
        } else if (lp is ConstraintLayout.LayoutParams) {
            if (savedHudTopMargin == null) {
                savedHudTopMargin = lp.topMargin
            }
            lp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET
            lp.topToTop = ConstraintLayout.LayoutParams.PARENT_ID
            lp.startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            lp.endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            lp.topMargin = (56f * activity.resources.displayMetrics.density).toInt()
            tvGestureHud.layoutParams = lp
        }

        tvGestureHud.visibility = View.VISIBLE
        tvGestureHud.setTextColor(0xFFFF5252.toInt())
        updateRecordingTimerLabel(recordingElapsedMs)

        val anchorRealtimeMs = SystemClock.elapsedRealtime() - recordingElapsedMs
        recordingTimerJob = activity.lifecycleScope.launch {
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
        } else if (lp is ConstraintLayout.LayoutParams) {
            lp.topToTop = ConstraintLayout.LayoutParams.PARENT_ID
            lp.bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            lp.startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            lp.endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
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
}
