package com.example.gpsmapcamera

import android.Manifest
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.VideoView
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

internal data class SavedMediaItem(
    val uri: Uri,
    val isVideo: Boolean,
    val dateAddedSec: Long
)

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
    companion object {
        private const val VIEW_TYPE_IMAGE = 0
        private const val VIEW_TYPE_VIDEO = 1
    }

    private val imageLoader = GalleryImageLoader(activity, tag)
    private val decodeJobs = WeakHashMap<ImageView, Job>()
    private var activeOverlay: View? = null
    private var closeActiveGallery: (() -> Unit)? = null
    private var activeVideoView: VideoView? = null

    val isShowing: Boolean
        get() = activeOverlay != null

    fun close(): Boolean {
        val close = closeActiveGallery ?: return false
        close()
        return true
    }

    internal suspend fun fetchSavedMedia(): MutableList<SavedMediaItem> = withContext(Dispatchers.IO) {
        val items = mutableListOf<SavedMediaItem>()
        items.addAll(queryMediaCollection(isVideo = false))
        items.addAll(queryMediaCollection(isVideo = true))
        items.sortByDescending { it.dateAddedSec }
        items
    }

    suspend fun fetchSavedPhotos(): MutableList<Uri> =
        fetchSavedMedia().map { it.uri }.toMutableList()

    private fun queryMediaCollection(isVideo: Boolean): List<SavedMediaItem> {
        val result = mutableListOf<SavedMediaItem>()
        try {
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (isVideo) {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
            } else {
                if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }

            val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DATE_ADDED,
                    MediaStore.MediaColumns.SIZE
                )
            } else {
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DATE_ADDED
                )
            }

            val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "(${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? OR ${MediaStore.MediaColumns.BUCKET_DISPLAY_NAME} = ?) " +
                    "AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
            } else {
                "${MediaStore.MediaColumns.DATA} LIKE ?"
            }

            val selectionArgs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                arrayOf("%GeoCam%", "GeoCam")
            } else {
                arrayOf("%GeoCam%")
            }

            val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"

            activity.contentResolver.query(
                collection,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val sizeCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                } else {
                    -1
                }
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    if (sizeCol >= 0 && cursor.getLong(sizeCol) <= 0L) continue
                    val dateAdded = cursor.getLong(dateCol)
                    result.add(
                        SavedMediaItem(
                            uri = ContentUris.withAppendedId(collection, id),
                            isVideo = isVideo,
                            dateAddedSec = dateAdded
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "queryMediaCollection(isVideo=$isVideo) failed", e)
        }
        return result
    }

    fun open() {
        if (isShowing || activity.isFinishing || activity.isDestroyed) return
        activity.lifecycleScope.launch {
            val items = fetchSavedMedia()
            if (items.isEmpty()) {
                AlertDialog.Builder(activity)
                    .setTitle("No Captured Media Yet")
                    .setMessage("Your GeoCam folder is empty. Capture a photo or record a video when GPS is READY.")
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
                stopActiveVideo()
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

                    override fun getItemViewType(position: Int): Int =
                        if (items[position].isVideo) VIEW_TYPE_VIDEO else VIEW_TYPE_IMAGE

                    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                        return if (viewType == VIEW_TYPE_VIDEO) {
                            VideoPageViewHolder(createVideoPageContainer(parent))
                        } else {
                            val imageView = ZoomableImageView(parent.context).apply {
                                layoutParams = RecyclerView.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                setBackgroundColor(Color.BLACK)
                            }
                            object : RecyclerView.ViewHolder(imageView) {}
                        }
                    }

                    override fun getItemCount(): Int = items.size

                    override fun getItemId(position: Int): Long {
                        val item = items[position]
                        val id = item.uri.lastPathSegment?.toLongOrNull() ?: item.uri.hashCode().toLong()
                        return if (item.isVideo) -id else id
                    }

                    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, pos: Int) {
                        if (pos !in items.indices) return
                        val item = items[pos]
                        val uri = item.uri
                        val cacheKey = uri.toString()

                        if (holder is VideoPageViewHolder) {
                            bindVideoHolder(holder, uri, cacheKey, fallbackW, fallbackH)
                            return
                        }

                        val imageView = holder.itemView as ZoomableImageView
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
                        if (holder is VideoPageViewHolder) {
                            decodeJobs.remove(holder.thumbnailView)?.cancel()
                            holder.thumbnailView.tag = null
                            holder.thumbnailView.setImageDrawable(null)
                            holder.resetPlayback()
                            if (activeVideoView === holder.videoView) {
                                activeVideoView = null
                            }
                            return
                        }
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
                prefetchAdjacent(0, prefetchDirection, items, reqW, reqH)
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
                text = "1 / ${items.size}"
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
                visibility = if (items.first().isVideo) View.GONE else View.VISIBLE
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
                visibility = if (items.first().isVideo) View.GONE else View.VISIBLE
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
                    if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                        stopActiveVideo()
                    }
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        val snapView = snapHelper.findSnapView(lm) ?: return
                        val pos = lm.getPosition(snapView)
                        if (pos in items.indices) {
                            currentIndex = pos
                            val currentItem = items[pos]
                            counterTv.text = "${pos + 1} / ${items.size}"
                            val zoomVisibility = if (currentItem.isVideo) View.GONE else View.VISIBLE
                            btnZoomOut.visibility = zoomVisibility
                            btnZoomIn.visibility = zoomVisibility
                            val reqW = recycler.width.takeIf { it > 0 } ?: fallbackW
                            val reqH = recycler.height.takeIf { it > 0 } ?: fallbackH
                            prefetchAdjacent(pos, prefetchDirection, items, reqW, reqH)
                        }
                    }
                }
            })

            btnMenu.setOnClickListener { anchor ->
                onAnimateTap(anchor) {
                    val item = items.getOrNull(currentIndex) ?: return@onAnimateTap
                    val uri = item.uri
                    val menu = PopupMenu(activity, anchor)
                    menu.menu.add(0, 1, 0, "Share")
                    menu.menu.add(0, 2, 1, "Delete")
                    menu.menu.add(0, 3, 2, "Properties")
                    if (!item.isVideo) {
                        menu.menu.add(0, 4, 3, "Print")
                    }
                    menu.menu.add(0, 5, 4, "Rename")
                    menu.setOnMenuItemClickListener { menuItem: MenuItem ->
                        when (menuItem.itemId) {
                            1 -> activity.startActivity(
                                Intent.createChooser(
                                    Intent(Intent.ACTION_SEND).apply {
                                        type = if (item.isVideo) "video/mp4" else "image/jpeg"
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    },
                                    if (item.isVideo) "Share GeoCam Video" else "Share Property Photo"
                                )
                            )
                            2 -> AlertDialog.Builder(activity)
                                .setTitle(if (item.isVideo) "Delete Video?" else "Delete Photo?")
                                .setMessage(
                                    if (item.isVideo) "Remove this video from GeoCam?"
                                    else "Remove this photo from GeoCam?"
                                )
                                .setPositiveButton("Delete") { _, _ ->
                                    try {
                                        stopActiveVideo()
                                        val removedIndex = currentIndex
                                        val removedItem = items.removeAt(removedIndex)
                                        imageLoader.invalidate(removedItem.uri)
                                        activity.contentResolver.delete(removedItem.uri, null, null)
                                        onRefreshThumbnail()
                                        if (items.isEmpty()) {
                                            closeGallery()
                                        } else {
                                            recycler.adapter?.notifyItemRemoved(removedIndex)
                                            currentIndex = removedIndex.coerceAtMost(items.size - 1)
                                            recycler.adapter?.notifyItemRangeChanged(currentIndex, items.size - currentIndex)
                                            counterTv.text = "${currentIndex + 1} / ${items.size}"
                                            val zoomVisibility = if (items[currentIndex].isVideo) View.GONE else View.VISIBLE
                                            btnZoomOut.visibility = zoomVisibility
                                            btnZoomIn.visibility = zoomVisibility
                                        }
                                    } catch (e: Exception) {
                                        Log.e(tag, "Delete media failed", e)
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
        stopActiveVideo()
        cancelAllDecodeJobs()
        imageLoader.release()
        activeOverlay = null
        closeActiveGallery = null
    }

    private class VideoPageViewHolder(
        val container: FrameLayout
    ) : RecyclerView.ViewHolder(container) {
        val thumbnailView: ImageView = container.getChildAt(0) as ImageView
        val videoView: VideoView = container.getChildAt(1) as VideoView
        val playButton: TextView = container.getChildAt(2) as TextView

        fun resetPlayback() {
            videoView.stopPlayback()
            videoView.visibility = View.GONE
            thumbnailView.visibility = View.VISIBLE
            playButton.visibility = View.VISIBLE
        }
    }

    private fun createVideoPageContainer(parent: ViewGroup): FrameLayout {
        val ctx = parent.context
        val container = FrameLayout(ctx).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
        }

        val thumbView = ImageView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.parseColor("#1E293B"))
        }

        val videoView = VideoView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            visibility = View.GONE
        }

        val badgeSize = (72f * ctx.resources.displayMetrics.density).toInt()
        val playButton = TextView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(badgeSize, badgeSize, Gravity.CENTER)
            text = "▶"
            textSize = 28f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#B3000000"))
                setStroke(3, Color.WHITE)
            }
            contentDescription = "Play video"
        }

        container.addView(thumbView)
        container.addView(videoView)
        container.addView(playButton)
        return container
    }

    private fun bindVideoHolder(
        holder: VideoPageViewHolder,
        uri: Uri,
        cacheKey: String,
        fallbackW: Int,
        fallbackH: Int
    ) {
        holder.resetPlayback()

        val thumbView = holder.thumbnailView
        if (thumbView.tag != cacheKey || thumbView.drawable == null) {
            decodeJobs.remove(thumbView)?.cancel()
            thumbView.tag = cacheKey
            thumbView.setImageDrawable(null)

            val reqW = thumbView.width.takeIf { it > 0 } ?: fallbackW
            val reqH = thumbView.height.takeIf { it > 0 } ?: fallbackH
            val job = activity.lifecycleScope.launch {
                val decoded = imageLoader.loadThumbnail(uri, reqW, reqH)
                    ?: imageLoader.load(uri, reqW, reqH)
                if (isActive && thumbView.tag == cacheKey) {
                    if (decoded != null && !decoded.isRecycled) {
                        thumbView.setImageBitmap(decoded)
                    } else {
                        thumbView.setImageResource(android.R.drawable.ic_media_play)
                    }
                }
            }
            decodeJobs[thumbView] = job
        }

        val startPlayback = {
            stopActiveVideo()
            holder.thumbnailView.visibility = View.GONE
            holder.playButton.visibility = View.GONE
            holder.videoView.visibility = View.VISIBLE

            val controller = MediaController(activity).apply {
                setAnchorView(holder.videoView)
            }
            holder.videoView.setMediaController(controller)
            holder.videoView.setVideoURI(uri)
            holder.videoView.setOnPreparedListener { mp ->
                mp.isLooping = false
                holder.videoView.start()
            }
            holder.videoView.setOnCompletionListener {
                holder.resetPlayback()
                if (activeVideoView === holder.videoView) {
                    activeVideoView = null
                }
            }
            activeVideoView = holder.videoView
        }

        holder.playButton.setOnClickListener { startPlayback() }
        holder.thumbnailView.setOnClickListener { startPlayback() }
    }

    private fun stopActiveVideo() {
        activeVideoView?.let { vv ->
            vv.stopPlayback()
            vv.visibility = View.GONE
            val parent = vv.parent as? FrameLayout
            parent?.getChildAt(0)?.visibility = View.VISIBLE
            parent?.getChildAt(2)?.visibility = View.VISIBLE
        }
        activeVideoView = null
    }

    private fun cancelAllDecodeJobs() {
        decodeJobs.values.forEach { it.cancel() }
        decodeJobs.clear()
    }

    private fun prefetchAdjacent(
        centerPos: Int,
        direction: Int,
        items: List<SavedMediaItem>,
        reqW: Int,
        reqH: Int
    ) {
        val targetPos = centerPos + direction
        if (targetPos !in items.indices) return
        val imageUris = items.map { it.uri }
        imageLoader.prefetch(imageUris, listOf(targetPos), reqW, reqH)
    }

    suspend fun loadThumbnailBitmap(uri: Uri, reqWidth: Int, reqHeight: Int): Bitmap? =
        imageLoader.loadThumbnail(uri, reqWidth, reqHeight)
            ?: imageLoader.load(uri, reqWidth, reqHeight)
}