package com.example.gpsmapcamera

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.location.Location
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import java.io.*

enum class ImageSizeMode(val label: String) {
    ORIGINAL("Original High Quality (Full Res)"),
    MEDIUM("Medium Size (~2 MB)"),
    SMALL_500KB("Small Size (< 500 KB)")
}

object PhotoStamper {
    private const val TAG = "PhotoStamper"

    fun stampAndSaveForRegistry(
        context: Context,
        originalBitmap: Bitmap,
        mapBitmap: Bitmap?,
        data: GeoStampData,
        location: Location,
        sizeMode: ImageSizeMode = ImageSizeMode.ORIGINAL
    ): Uri? {
        val targetBitmap = when (sizeMode) {
            ImageSizeMode.ORIGINAL -> originalBitmap
            ImageSizeMode.MEDIUM -> scaleToMaxWidth(originalBitmap, 2048)
            ImageSizeMode.SMALL_500KB -> scaleToMaxWidth(originalBitmap, 1600)
        }
        val result = targetBitmap.copy(Bitmap.Config.ARGB_8888, true)
        if (targetBitmap !== originalBitmap && !targetBitmap.isRecycled) {
            targetBitmap.recycle()
        }

        val jpegBytes = try {
            drawOverlayCard(result, mapBitmap, data)
            compressToJpeg(result, sizeMode)
        } finally {
            if (!result.isRecycled) result.recycle()
        }

        val tempFile = File(context.cacheDir, "temp_reg_${System.currentTimeMillis()}.jpg")
        return try {
            FileOutputStream(tempFile).use { it.write(jpegBytes) }
            ExifInterface(tempFile.absolutePath).apply {
                setGpsInfo(location)
                saveAttributes()
            }
            saveToMediaStore(context, tempFile)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stamp and save photo", e)
            null
        } finally {
            tempFile.delete()
        }
    }

    private fun drawOverlayCard(
        result: Bitmap,
        mapBitmap: Bitmap?,
        data: GeoStampData
    ) {
        val canvas = Canvas(result)
        val width = result.width.toFloat()
        val height = result.height.toFloat()
        val padding = width * 0.025f
        val cardHeight = height * 0.19f
        val cardTop = height - cardHeight - padding

        val badgeW = width * 0.22f
        val badgeH = badgeW * 0.24f
        val badgeR = width - padding
        val badgeL = badgeR - badgeW
        val badgeB = cardTop - (padding * 0.3f)
        val badgeT = badgeB - badgeH

        canvas.drawRoundRect(
            RectF(badgeL, badgeT, badgeR, badgeB), 10f, 10f,
            Paint().apply { color = Color.parseColor("#B3000000") }
        )
        canvas.drawText(
            "GeoCam",
            badgeL + badgeW * 0.12f,
            badgeB - badgeH * 0.28f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = badgeH * 0.54f
                isFakeBoldText = true
            }
        )

        val mapRect = RectF(padding, cardTop, padding + cardHeight, cardTop + cardHeight)
        canvas.save()
        canvas.clipPath(Path().apply { addRoundRect(mapRect, 16f, 16f, Path.Direction.CW) })
        if (mapBitmap != null) {
            canvas.drawBitmap(mapBitmap, null, mapRect, null)
        } else {
            canvas.drawColor(Color.parseColor("#CC1E293B"))
        }
        canvas.restore()

        val boxL = mapRect.right + (padding * 0.6f)
        val boxR = width - padding
        canvas.drawRoundRect(
            RectF(boxL, cardTop, boxR, cardTop + cardHeight), 16f, 16f,
            Paint().apply { color = Color.parseColor("#A6000000") }
        )

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = cardHeight * 0.18f
            isFakeBoldText = true
        }
        val textX = boxL + (padding * 0.7f)
        var curY = cardTop + (cardHeight * 0.23f)
        canvas.drawText(data.cityTitle, textX, curY, textPaint)

        textPaint.textSize = cardHeight * 0.115f
        textPaint.isFakeBoldText = false
        listOf(data.fullAddress, data.coordinates, data.timestamp, data.note).forEach { line ->
            curY += cardHeight * 0.172f
            canvas.drawText(line, textX, curY, textPaint)
        }
    }

    private fun compressToJpeg(bitmap: Bitmap, sizeMode: ImageSizeMode): ByteArray {
        val stream = ByteArrayOutputStream()
        when (sizeMode) {
            ImageSizeMode.ORIGINAL -> bitmap.compress(Bitmap.CompressFormat.JPEG, 98, stream)
            ImageSizeMode.MEDIUM -> bitmap.compress(Bitmap.CompressFormat.JPEG, 88, stream)
            ImageSizeMode.SMALL_500KB -> {
                var quality = 90
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
                while (stream.size() > 480 * 1024 && quality > 45) {
                    stream.reset()
                    quality -= 10
                    bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
                }
            }
        }
        return stream.toByteArray()
    }

    private fun saveToMediaStore(context: Context, tempFile: File): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "GEOCAM_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/GeoCam")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        return try {
            val output = context.contentResolver.openOutputStream(uri)
                ?: throw IOException("Unable to open output stream for $uri")
            output.use { tempFile.inputStream().use { input -> input.copyTo(it) } }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val published = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                if (context.contentResolver.update(uri, published, null, null) <= 0) {
                    throw IOException("Unable to publish saved photo $uri")
                }
            }
            uri
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save photo to MediaStore", e)
            context.contentResolver.delete(uri, null, null)
            null
        }
    }

    private fun scaleToMaxWidth(bitmap: Bitmap, maxWidth: Int): Bitmap {
        if (bitmap.width <= maxWidth) return bitmap
        val ratio = maxWidth.toFloat() / bitmap.width.toFloat()
        return Bitmap.createScaledBitmap(bitmap, maxWidth, (bitmap.height * ratio).toInt(), true)
    }
}
