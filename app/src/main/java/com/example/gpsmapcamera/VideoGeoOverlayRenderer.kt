package com.example.gpsmapcamera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import androidx.camera.core.CameraEffect
import androidx.camera.effects.OverlayEffect
import androidx.core.util.Consumer

internal class VideoGeoOverlayRenderer(
    private val tag: String = "GeoCam",
    private val locationProvider: () -> Location?,
    private val geoDataProvider: () -> GeoStampData?,
    private val landNoteProvider: () -> String,
    private val mapBitmapProvider: () -> Bitmap?
) {
    private var cachedMapBitmap: Bitmap? = null
    private var lastMapCaptureMs = 0L

    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E60F172A")
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }

    fun createOverlayEffect(): OverlayEffect {
        val effect = OverlayEffect(
            CameraEffect.VIDEO_CAPTURE,
            0, // queueDepth = 0 for synchronous drawing inside setOnDrawListener
            Handler(Looper.getMainLooper()),
            Consumer { throwable ->
                Log.e(tag, "OverlayEffect error", throwable)
            }
        )

        effect.setOnDrawListener { frame ->
            drawFrame(
                canvas = frame.overlayCanvas,
                rotationDegrees = frame.rotationDegrees
            )
        }

        return effect
    }

    fun release() {
        cachedMapBitmap?.takeUnless { it.isRecycled }?.recycle()
        cachedMapBitmap = null
        lastMapCaptureMs = 0L
    }

    private fun drawFrame(canvas: Canvas, rotationDegrees: Int): Boolean {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        val loc = locationProvider()
        val geo = geoDataProvider()
            ?: loc?.let { GeoLocationHelper.buildLivePreviewData(it, landNoteProvider()) }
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
            if (cachedMapBitmap == null || now - lastMapCaptureMs > 1_000L) {
                mapBitmapProvider()?.let { newBitmap ->
                    if (cachedMapBitmap !== newBitmap) {
                        cachedMapBitmap?.takeUnless { it.isRecycled }?.recycle()
                    }
                    cachedMapBitmap = newBitmap
                }
                lastMapCaptureMs = now
            }

            val margin = (minOf(w, h) * 0.025f).coerceAtLeast(18f)
            val horizontalPad = 14f
            val verticalPad = 12f
            val gapBetweenMapAndText = 14f

            val maxCardWidth = (w - margin * 2f).coerceAtLeast(120f)
            val hasMap = cachedMapBitmap?.let { !it.isRecycled } == true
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

            textPaint.textSize = (minOf(w, h) * 0.025f).coerceIn(14f, 25f)

            val text = lines.joinToString("\n")
            val layout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                StaticLayout.Builder
                    .obtain(text, 0, text.length, textPaint, textWidth)
                    .setMaxLines(7)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                StaticLayout(
                    text, textPaint, textWidth,
                    Layout.Alignment.ALIGN_NORMAL, 1.0f, 0f, false
                )
            }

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

            canvas.drawRoundRect(cardRect, 18f, 18f, cardPaint)

            val cardSave = canvas.save()
            try {
                canvas.clipRect(cardRect)

                if (hasMap) {
                    cachedMapBitmap?.let { mapBmp ->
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
}
