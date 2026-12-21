package com.example.gpsmapcamera

import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import kotlin.math.min

internal class ZoomableImageView(context: Context) : ImageView(context) {
    private val imageTransform = Matrix()
    private var currentScale = 1f
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scaleBy(detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    fun resetZoom() {
        currentScale = 1f
        fitImageToView()
    }

    fun zoomIn() {
        scaleBy(1.5f, width / 2f, height / 2f)
    }

    fun zoomOut() {
        scaleBy(1f / 1.5f, width / 2f, height / 2f)
    }

    fun fitImageToView() {
        val image = drawable ?: return
        if (width <= 0 || height <= 0 || image.intrinsicWidth <= 0 || image.intrinsicHeight <= 0) return

        val baseScale = min(
            width.toFloat() / image.intrinsicWidth,
            height.toFloat() / image.intrinsicHeight
        )
        val dx = (width - image.intrinsicWidth * baseScale) / 2f
        val dy = (height - image.intrinsicHeight * baseScale) / 2f

        imageTransform.setScale(baseScale, baseScale)
        imageTransform.postTranslate(dx, dy)
        currentScale = 1f
        imageMatrix = imageTransform
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fitImageToView()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                parent?.requestDisallowInterceptTouchEvent(currentScale > 1f)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress && currentScale > 1f && event.pointerCount == 1) {
                    val dx = event.x - lastTouchX
                    val dy = event.y - lastTouchY
                    imageTransform.postTranslate(dx, dy)
                    constrainImage()
                    imageMatrix = imageTransform
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                lastTouchX = event.getX(0)
                lastTouchY = event.getY(0)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remainingPointer = if (event.actionIndex == 0) 1 else 0
                if (remainingPointer < event.pointerCount) {
                    lastTouchX = event.getX(remainingPointer)
                    lastTouchY = event.getY(remainingPointer)
                }
                parent?.requestDisallowInterceptTouchEvent(currentScale > 1f)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (currentScale <= 1f) resetZoom()
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun scaleBy(factor: Float, focusX: Float, focusY: Float) {
        if (drawable == null || width <= 0 || height <= 0) return
        val nextScale = (currentScale * factor).coerceIn(1f, 5f)
        val appliedFactor = nextScale / currentScale
        imageTransform.postScale(appliedFactor, appliedFactor, focusX, focusY)
        currentScale = nextScale
        constrainImage()
        imageMatrix = imageTransform
    }

    private fun constrainImage() {
        val image = drawable ?: return
        if (width <= 0 || height <= 0) return

        val bounds = RectF(
            0f,
            0f,
            image.intrinsicWidth.toFloat(),
            image.intrinsicHeight.toFloat()
        )
        imageTransform.mapRect(bounds)

        val dx = when {
            bounds.width() <= width -> width / 2f - bounds.centerX()
            bounds.left > 0f -> -bounds.left
            bounds.right < width -> width - bounds.right
            else -> 0f
        }
        val dy = when {
            bounds.height() <= height -> height / 2f - bounds.centerY()
            bounds.top > 0f -> -bounds.top
            bounds.bottom < height -> height - bounds.bottom
            else -> 0f
        }
        imageTransform.postTranslate(dx, dy)
    }
}
