package com.example.gpsmapcamera

import android.content.ContentValues
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AlertDialog
import androidx.exifinterface.media.ExifInterface
import androidx.print.PrintHelper
import java.util.Locale

internal object GeoCamDialogs {
    fun showVideoPreviewDialog(context: Context, videoUri: Uri) {
        val container = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            setPadding(16, 16, 16, 16)
        }

        val controller = MediaController(context)
        val videoView = VideoView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            setVideoURI(videoUri)
            controller.setAnchorView(this)
            setMediaController(controller)
            setOnPreparedListener { mp ->
                mp.isLooping = false
                start()
            }
        }

        container.addView(videoView)

        val dialog = AlertDialog.Builder(context)
            .setTitle("Recorded Video Preview")
            .setView(container)
            .setPositiveButton("Close") { d, _ -> d.dismiss() }
            .create()

        dialog.setOnDismissListener {
            videoView.stopPlayback()
        }

        dialog.show()
    }

    fun showLandDetailsDialog(
        context: Context,
        currentNote: String,
        onUpdated: (String) -> Unit
    ) {
        val input = EditText(context).apply {
            hint = "add any details to show on image"
            setText(currentNote)
        }
        AlertDialog.Builder(context)
            .setTitle("Add Note")
            .setView(input)
            .setPositiveButton("Update") { _, _ ->
                onUpdated(input.text.toString().trim())
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showAccuracyLimitDialog(
        context: Context,
        currentLimit: Float,
        onSelected: (Float) -> Unit
    ) {
        val options = floatArrayOf(10f, 8f, 6f, 4f)
        val labels = arrayOf("10 meters (Default)", "8 meters", "6 meters", "4 meters")
        val idx = options.indexOfFirst { it == currentLimit }.coerceAtLeast(0)
        AlertDialog.Builder(context)
            .setTitle("GPS Accuracy Threshold")
            .setSingleChoiceItems(labels, idx) { d, w ->
                onSelected(options[w])
                d.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showImageSizeDialog(
        context: Context,
        currentMode: ImageSizeMode,
        onSelected: (ImageSizeMode) -> Unit
    ) {
        val modes = ImageSizeMode.values()
        val labels = modes.map { it.label }.toTypedArray()
        val idx = modes.indexOf(currentMode)
        AlertDialog.Builder(context)
            .setTitle("Select Photo Size & Quality")
            .setSingleChoiceItems(labels, idx) { d, w ->
                onSelected(modes[w])
                d.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showPhotoPropertiesDialog(context: Context, uri: Uri) {
        val isVideo = context.contentResolver.getType(uri)?.startsWith("video/") == true ||
            uri.toString().lowercase(Locale.US).contains("/video/")
        var displayName = if (isVideo) "Unknown.mp4" else "Unknown.jpg"
        var sizeKb = 0L
        var relPath = if (isVideo) "Movies/GeoCam/" else "Pictures/GeoCam/"
        context.contentResolver.query(
            uri,
            arrayOf(
                OpenableColumns.DISPLAY_NAME,
                OpenableColumns.SIZE,
                MediaStore.MediaColumns.RELATIVE_PATH
            ),
            null,
            null,
            null
        )?.use { c ->
            if (c.moveToFirst()) {
                displayName = c.getString(0) ?: displayName
                sizeKb = c.getLong(1) / 1024L
                relPath = c.getString(2) ?: relPath
            }
        }

        var gpsText = if (isVideo) "Embedded in video overlay" else "Not embedded"
        var mapLink = "Unavailable"
        var dimsText = "Unknown"
        if (!isVideo) {
            try {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val exif = ExifInterface(stream)
                    exif.latLong?.let { ll ->
                        val latStr = String.format(Locale.US, "%.6f", ll.first())
                        val lonStr = String.format(Locale.US, "%.6f", ll.last())
                        gpsText = "Lat $latStr°, Long $lonStr°"
                        mapLink = "https://maps.google.com/?q=$latStr,$lonStr"
                    }
                    val w = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                    val h = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                    if (w != 0 && h != 0) dimsText = "$w x $h"
                }
            } catch (_: Exception) {
            }
        }

        val tv = TextView(context).apply {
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
            textSize = 14f
            setPadding(48, 32, 48, 16)
            Linkify.addLinks(this, Linkify.WEB_URLS)
            movementMethod = LinkMovementMethod.getInstance()
        }
        AlertDialog.Builder(context)
            .setTitle("Properties")
            .setView(tv)
            .setPositiveButton("OK", null)
            .show()
    }

    fun printPhoto(context: Context, uri: Uri) {
        try {
            PrintHelper(context).apply {
                scaleMode = PrintHelper.SCALE_MODE_FIT
                printBitmap("Geo_Cam_Photo", uri)
            }
        } catch (_: Exception) {
            Toast.makeText(context, "Print unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    fun showRenamePhotoDialog(context: Context, uri: Uri) {
        val isVideo = context.contentResolver.getType(uri)?.startsWith("video/") == true ||
            uri.toString().lowercase(Locale.US).contains("/video/")
        val ext = if (isVideo) ".mp4" else ".jpg"
        var currentName = ""
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { c ->
            if (c.moveToFirst()) currentName = c.getString(0) ?: ""
        }
        val input = EditText(context).apply {
            setText(
                currentName
                    .removeSuffix(".jpg")
                    .removeSuffix(".JPG")
                    .removeSuffix(".mp4")
                    .removeSuffix(".MP4")
            )
            hint = if (isVideo) "Enter new video name" else "Enter new photo name"
        }
        AlertDialog.Builder(context)
            .setTitle("Rename")
            .setView(input)
            .setPositiveButton("Rename") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    try {
                        val values = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, "$newName$ext")
                        }
                        context.contentResolver.update(uri, values, null, null)
                        Toast.makeText(context, "Renamed to $newName$ext", Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) {
                        Toast.makeText(context, "Rename failed", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
