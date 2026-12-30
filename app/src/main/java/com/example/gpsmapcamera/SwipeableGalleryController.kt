package com.example.gpsmapcamera

import android.Manifest
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.WeakHashMap

class SwipeableGalleryController(
    private val activity: AppCompatActivity,
    private val tag: String = "GeoCam",
    private val onAnimateTap: (View, () -> Unit) -> Unit,
    private val onStopCamera: () -> Unit,
    private val onStartCamera: () -> Unit,
    private val onStopLocationUpdates: () -> Unit,
    private val onStartLocationUpdates: () -> Unit,
    private val onRefreshThumbnail: () -> Unit,
    private val onShowProperties: (Uri) -> Unit,
    private val onPrintPhoto: (Uri) -> Unit,
    private val onRenamePhoto: (Uri) -> Unit
) {
    private val imageLoader = GalleryImageLoader(activity, tag)
    private val decodeJobs = WeakHashMap<ImageView, Job>()
    private var activeOverlay: View? = null
    private var closeActiveGallery: (() -> Unit)? = null

    val isShowing: Boolean
        get() = activeOverlay != null

    fun close(): Boolean {
        val close = closeActiveGallery ?: return false
        close()
        return true
    }

    suspend fun fetchSavedPhotos(): MutableList<Uri> = withContext(Dispatchers.IO) {
        val uris = mutableListOf<Uri>()
        try {
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }

            val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.SIZE
                )
            } else {
                arrayOf(MediaStore.Images.Media._ID)
            }

            val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "(${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.Images.Media.BUCKET_DISPLAY_NAME} = ?) " +
                    "AND ${MediaStore.Images.Media.IS_PENDING} = 0"
            } else {
                "${MediaStore.Images.Media.DATA} LIKE ?"
            }

            val selectionArgs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                arrayOf("%GeoCam%", "GeoCam")
            } else {
                arrayOf("%GeoCam%")
            }

            val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"

            activity.contentResolver.query(
                collection,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val sizeCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                } else {
                    -1
                }
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    if (sizeCol >= 0 && cursor.getLong(sizeCol) <= 0L) continue
                    uris.add(ContentUris.withAppendedId(collection, id))
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "fetchSavedPhotos failed", e)
        }
        uris
    }

    fun open() {
        if (isShowing || activity.isFinishing || activity.isDestroyed) return
        activity.lifecycleScope.launch {
            val uris = fetchSavedPhotos()
            if (uris.isEmpty()) {
                AlertDialog.Builder(activity)
                    .setTitle("No Captured Photos Yet")
                    .setMessage("Your GeoCamera folder is empty. Tap the shutter button when GPS is READY to capture your first photo.")
                    .setPositiveButton("OK", null)
                    .show()
                return@launch
            }

            val displayMetrics = activity.resources.displayMetrics
            val fallbackW = displayMetrics.widthPixels.coerceAtLeast(720)
            val fallbackH = displayMetrics.heightPixels.coerceAtLeast(1280)

            var currentIndex = 0
            var prefetchDirection = 1
            var isClosing = false
            val decorView = activity.window.decorView as ViewGroup

            val root = FrameLayout(activity).apply {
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
                activeOverlay = null
                closeActiveGallery = null
                cancelAllDecodeJobs()
                imageLoader.cancelPending()
                root.animate()
                    .alpha(0f)
                    .scaleX(0.96f)
                    .scaleY(0.96f)
                    .setDuration(150)
                    .withEndAction {
                        decorView.removeView(root)
                        onStartCamera()
                        if (ContextCompat.checkSelfPermission(
                                activity,
                                Manifest.permission.ACCESS_FINE_LOCATION
                            ) == PackageManager.PERMISSION_GRANTED
                        ) {
                            onStartLocationUpdates()
                        }
                    }
                    .start()
            }

            val lm = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            val recycler = RecyclerView(activity).apply {
                layoutManager = lm
                setHasFixedSize(true)
                setItemViewCacheSize(3)
                adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                    init {
                        setHasStableIds(true)
                    }

                    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                        val imageView = ZoomableImageView(parent.context).apply {
                            layoutParams = RecyclerView.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            setBackgroundColor(Color.BLACK)
                        }
                        return object : RecyclerView.ViewHolder(imageView) {}
                    }

                    override fun getItemCount(): Int = uris.size

                    override fun getItemId(position: Int): Long {
                        val uri = uris[position]
                        return uri.lastPathSegment?.toLongOrNull() ?: uri.hashCode().toLong()
                    }

                    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, pos: Int) {
                        if (pos !in uris.indices) return
                        val imageView = holder.itemView as ZoomableImageView
                        val uri = uris[pos]
                        val cacheKey = uri.toString()

                        if (imageView.tag == cacheKey &&
                            (imageView.drawable != null || decodeJobs[imageView]?.isActive == true)
                        ) {
                            return
                        }

                        decodeJobs.remove(imageView)?.cancel()
                        imageView.tag = cacheKey
                        imageView.setBackgroundColor(Color.parseColor("#1E293B"))
                        imageView.setImageDrawable(null)
                        imageView.resetZoom()

                        val reqW = imageView.width.takeIf { it > 0 } ?: fallbackW
                        val reqH = imageView.height.takeIf { it > 0 } ?: fallbackH

                        val job = activity.lifecycleScope.launch {
                            val decoded = imageLoader.load(uri, reqW, reqH)
                            if (isActive && imageView.tag == cacheKey) {
                                if (decoded != null && !decoded.isRecycled) {
                                    imageView.setImageBitmap(decoded)
                                    imageView.fitImageToView()
                                } else {
                                    imageView.setImageResource(android.R.drawable.ic_menu_report_image)
                                    imageView.fitImageToView()
                                }
                            }
                        }
                        decodeJobs[imageView] = job
                    }

                    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
                        val imageView = holder.itemView as ZoomableImageView
                        decodeJobs.remove(imageView)?.cancel()
                        imageView.tag = null
                        imageView.setImageDrawable(null)
                        imageView.resetZoom()
                    }
                }
            }

            val snapHelper = PagerSnapHelper().apply { attachToRecyclerView(recycler) }
            root.addView(
                recycler,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            recycler.post {
                val reqW = recycler.width.takeIf { it > 0 } ?: fallbackW
                val reqH = recycler.height.takeIf { it > 0 } ?: fallbackH
                prefetchAdjacent(0, prefetchDirection, uris, reqW, reqH)
            }

            val topHeader = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor("#F2000000"))
                setPadding(24, 96, 24, 24)
            }

            val btnBack = TextView(activity).apply {
                text = "←"
                setTextColor(Color.WHITE)
                textSize = 26f
                gravity = Gravity.CENTER
                setPadding(16, 8, 24, 8)
                setOnClickListener { view -> onAnimateTap(view) { closeGallery() } }
            }

            val counterTv = TextView(activity).apply {
                text = "1 / ${uris.size}"
                setTextColor(Color.WHITE)
                textSize = 17f
                setPadding(12, 0, 12, 0)
            }

            val btnZoomOut = TextView(activity).apply {
                text = "−"
                contentDescription = "Zoom out"
                setTextColor(Color.WHITE)
                textSize = 24f
                gravity = Gravity.CENTER
                setPadding(12, 8, 12, 8)
                setOnClickListener {
                    (snapHelper.findSnapView(lm) as? ZoomableImageView)?.zoomOut()
                }
            }

            val btnZoomIn = TextView(activity).apply {
                text = "+"
                contentDescription = "Zoom in"
                setTextColor(Color.WHITE)
                textSize = 24f
                gravity = Gravity.CENTER
                setPadding(12, 8, 12, 8)
                setOnClickListener {
                    (snapHelper.findSnapView(lm) as? ZoomableImageView)?.zoomIn()
                }
            }

            val btnMenu = TextView(activity).apply {
                text = "⋮"
                setTextColor(Color.WHITE)
                textSize = 28f
                gravity = Gravity.CENTER
                setPadding(28, 8, 20, 8)
            }

            topHeader.addView(btnBack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            topHeader.addView(counterTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            topHeader.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            topHeader.addView(btnZoomOut, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            topHeader.addView(btnZoomIn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            topHeader.addView(btnMenu, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            root.addView(topHeader, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

            recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dx != 0) prefetchDirection = if (dx > 0) 1 else -1
                }

                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        val snapView = snapHelper.findSnapView(lm) ?: return
                        val pos = lm.getPosition(snapView)
                        if (pos in uris.indices) {
                            currentIndex = pos
                            counterTv.text = "${pos + 1} / ${uris.size}"
                            val reqW = recycler.width.takeIf { it > 0 } ?: fallbackW
                            val reqH = recycler.height.takeIf { it > 0 } ?: fallbackH
                            prefetchAdjacent(pos, prefetchDirection, uris, reqW, reqH)
                        }
                    }
                }
            })

            btnMenu.setOnClickListener { anchor ->
                onAnimateTap(anchor) {
                    val uri = uris.getOrNull(currentIndex) ?: return@onAnimateTap
                    val menu = PopupMenu(activity, anchor)
                    menu.menu.add(0, 1, 0, "Share")
                    menu.menu.add(0, 2, 1, "Delete")
                    menu.menu.add(0, 3, 2, "Properties")
                    menu.menu.add(0, 4, 3, "Print")
                    menu.menu.add(0, 5, 4, "Rename")
                    menu.setOnMenuItemClickListener { item:android.view.MenuItem ->
                        when (item.itemId) {
                            1 -> activity.startActivity(
                                Intent.createChooser(
                                    Intent(Intent.ACTION_SEND).apply {
                                        type = "image/jpeg"
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    },
                                    "Share Property Photo"
                                )
                            )
                            2 -> AlertDialog.Builder(activity)
                                .setTitle("Delete Photo?")
                                .setMessage("Remove this photo from GeoCam?")
                                .setPositiveButton("Delete") { _, _ ->
                                    try {
                                        val removedIndex = currentIndex
                                        val removedUri = uris.removeAt(removedIndex)
                                        imageLoader.invalidate(removedUri)
                                        activity.contentResolver.delete(removedUri, null, null)
                                        onRefreshThumbnail()
                                        if (uris.isEmpty()) {
                                            closeGallery()
                                        } else {
                                            recycler.adapter?.notifyItemRemoved(removedIndex)
                                            currentIndex = removedIndex.coerceAtMost(uris.size - 1)
                                            recycler.adapter?.notifyItemRangeChanged(currentIndex, uris.size - currentIndex)
                                            counterTv.text = "${currentIndex + 1} / ${uris.size}"
                                        }
                                    } catch (e: Exception) {
                                        Log.e(tag, "Delete photo failed", e)
                                    }
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                            3 -> onShowProperties(uri)
                            4 -> onPrintPhoto(uri)
                            5 -> onRenamePhoto(uri)
                        }
                        true
                    }
                    menu.show()
                }
            }

            activeOverlay = root
            closeActiveGallery = closeGallery
            onStopCamera()
            onStopLocationUpdates()
            decorView.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).start()
        }
    }

    fun release() {
        cancelAllDecodeJobs()
        imageLoader.release()
        activeOverlay = null
        closeActiveGallery = null
    }

    private fun cancelAllDecodeJobs() {
        decodeJobs.values.forEach { it.cancel() }
        decodeJobs.clear()
    }

    private fun prefetchAdjacent(
        centerPos: Int,
        direction: Int,
        uris: List<Uri>,
        reqW: Int,
        reqH: Int
    ) {
        val targets = listOf(centerPos + direction).filter { it in uris.indices }
        imageLoader.prefetch(uris, targets, reqW, reqH)
    }

    suspend fun loadThumbnailBitmap(uri: Uri, reqWidth: Int, reqHeight: Int): Bitmap? =
        imageLoader.loadThumbnail(uri, reqWidth, reqHeight)
            ?: imageLoader.load(uri, reqWidth, reqHeight)
}