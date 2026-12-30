package com.example.gpsmapcamera

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
internal class GalleryImageLoader(context: Context, private val tag: String = "GeoCam") {
    private data class Request(
        val uri: Uri,
        val width: Int,
        val height: Int,
        val thumbnail: Boolean
    )

    private val appContext: Context = context.applicationContext
    private val resolver: ContentResolver = appContext.contentResolver
    private val cache = object : LruCache<Request, Bitmap>(
        ((Runtime.getRuntime().maxMemory() / 1024) / 8).toInt().coerceAtLeast(4096)
    ) {
        override fun sizeOf(key: Request, value: Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }

    private val lock = Any()
    private val inFlight = mutableMapOf<Request, Deferred<Bitmap?>>()
    private val prefetchJobs = mutableMapOf<Request, Job>()
    private val prefetchOnlyRequests = mutableSetOf<Request>()
    private val rootJob = SupervisorJob()
    private val visibleScope = CoroutineScope(rootJob + Dispatchers.IO.limitedParallelism(1))
    private val prefetchScope = CoroutineScope(rootJob + Dispatchers.IO.limitedParallelism(1))

    suspend fun load(uri: Uri, width: Int, height: Int): Bitmap? =
        load(Request(uri, width.coerceAtLeast(1), height.coerceAtLeast(1), thumbnail = false))

    suspend fun loadThumbnail(uri: Uri, width: Int, height: Int): Bitmap? =
        load(Request(uri, width.coerceAtLeast(1), height.coerceAtLeast(1), thumbnail = true))

    private suspend fun load(request: Request, isPrefetch: Boolean = false): Bitmap? {
        cache.get(request)?.takeUnless { it.isRecycled }?.let { return it }

        val deferred = synchronized(lock) {
            cache.get(request)?.takeUnless { it.isRecycled }?.let { return it }
            if (!isPrefetch) prefetchOnlyRequests.remove(request)
            inFlight[request] ?: run {
                if (isPrefetch) prefetchOnlyRequests.add(request)
                val requestScope = if (isPrefetch) prefetchScope else visibleScope
                requestScope.async {
                    val bitmap = decode(request)
                    if (!currentCoroutineContext().isActive) {
                        bitmap?.takeUnless { it.isRecycled }?.recycle()
                        currentCoroutineContext().ensureActive()
                    }
                    if (bitmap != null && !bitmap.isRecycled) {
                        cache.put(request, bitmap)
                    }
                    bitmap
                }.also { job ->
                    inFlight[request] = job
                    job.invokeOnCompletion {
                        synchronized(lock) {
                            if (inFlight[request] === job) inFlight.remove(request)
                            prefetchOnlyRequests.remove(request)
                        }
                    }
                }
            }
        }

        return deferred.await()
    }

    fun prefetch(uris: List<Uri>, positions: List<Int>, width: Int, height: Int) {
        val requests = positions
            .filter { it in uris.indices }
            .map { Request(uris[it], width.coerceAtLeast(1), height.coerceAtLeast(1), thumbnail = false) }
            .toSet()
        val jobsToCancel = mutableListOf<Job>()

        synchronized(lock) {
            val obsolete = prefetchJobs.keys.filter { it !in requests }
            obsolete.forEach { request ->
                prefetchJobs.remove(request)?.let(jobsToCancel::add)
                if (prefetchOnlyRequests.remove(request)) {
                    inFlight.remove(request)?.let(jobsToCancel::add)
                }
            }

            requests.forEach { request ->
                if (cache.get(request) == null &&
                    request !in inFlight &&
                    request !in prefetchJobs
                ) {
                    val job = prefetchScope.launch(start = CoroutineStart.LAZY) {
                        try {
                            load(request, isPrefetch = true)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e(tag, "Gallery prefetch failed for ${request.uri}", e)
                        } finally {
                            synchronized(lock) {
                                if (prefetchJobs[request] === coroutineContext[Job]) {
                                    prefetchJobs.remove(request)
                                }
                            }
                        }
                    }
                    prefetchJobs[request] = job
                    job.start()
                }
            }
        }

        jobsToCancel.forEach { it.cancel() }
    }

    fun invalidate(uri: Uri) {
        val jobsToCancel = mutableListOf<Job>()
        synchronized(lock) {
            cache.snapshot().keys.filter { it.uri == uri }.forEach { cache.remove(it) }
            jobsToCancel.addAll(inFlight.removeAllFor(uri))
            prefetchOnlyRequests.removeAll { it.uri == uri }
            prefetchJobs.keys.filter { it.uri == uri }.forEach { request ->
                prefetchJobs.remove(request)?.let(jobsToCancel::add)
            }
        }
        jobsToCancel.forEach { it.cancel() }
    }

    fun cancelPending() {
        val jobsToCancel = synchronized(lock) {
            val jobs = mutableListOf<Job>()
            jobs.addAll(inFlight.values)
            jobs.addAll(prefetchJobs.values)
            inFlight.clear()
            prefetchJobs.clear()
            prefetchOnlyRequests.clear()
            jobs.distinct()
        }
        jobsToCancel.forEach { it.cancel() }
    }

    fun release() {
        cancelPending()
        rootJob.cancel()
        cache.evictAll()
    }

    private fun decode(request: Request): Bitmap? {
        return try {
            val isVideo = isVideoUri(request.uri)
            if ((request.thumbnail || isVideo) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                return resolver.loadThumbnail(
                    request.uri,
                    Size(request.width, request.height),
                    null
                )
            }
            if (isVideo) {
                return decodeVideoFrame(request.uri)
            }

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val boundsStream = resolver.openInputStream(request.uri) ?: return null
            boundsStream.use { stream -> BitmapFactory.decodeStream(stream, null, bounds) }

            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds, request.width, request.height)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            resolver.openInputStream(request.uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, options)
            } ?: resolver.openFileDescriptor(request.uri, "r")?.use { pfd ->
                BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, options)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.e(tag, "OOM decoding gallery uri: ${request.uri}", e)
            null
        } catch (e: Exception) {
            Log.e(tag, "Exception decoding gallery uri: ${request.uri}", e)
            null
        }
    }

    private fun isVideoUri(uri: Uri): Boolean {
        val mime = resolver.getType(uri)
        if (mime?.startsWith("video/") == true) return true
        val path = uri.toString().lowercase()
        return path.contains("/video/") || path.endsWith(".mp4")
    }

    private fun decodeVideoFrame(uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(appContext, uri)
            retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (e: Exception) {
            Log.e(tag, "Failed to extract video frame for $uri", e)
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun calculateInSampleSize(
        options: BitmapFactory.Options,
        reqWidth: Int,
        reqHeight: Int
    ): Int {
        val height = options.outHeight
        val width = options.outWidth
        var sampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while (
                halfHeight / sampleSize >= reqHeight &&
                halfWidth / sampleSize >= reqWidth
            ) {
                sampleSize *= 2
            }
        }
        return sampleSize
    }

    private fun MutableMap<Request, Deferred<Bitmap?>>.removeAllFor(
        uri: Uri
    ): List<Deferred<Bitmap?>> {
        val matches = keys.filter { it.uri == uri }
        return matches.mapNotNull { remove(it) }
    }
}
