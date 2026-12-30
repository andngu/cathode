package dev.cathode.launcher.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.cathode.launcher.model.LauncherFeed
import dev.cathode.launcher.model.LauncherFeedParser
import java.io.File
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stale-while-revalidate feed coordinator backed by:
 * - In-memory latest parsed feed snapshot (instant onResume)
 * - Atomic on-disk feed JSON + ETag cache
 * - Bounded in-memory Bitmap LRU cache + bounded on-disk JPEG artwork cache
 * - Background loopback-only HttpURLConnection client (127.0.0.1:8766)
 */
class FeedRepository(
    context: Context,
    private val client: FeedClient = FeedClient(),
) {
    private val cacheRoot = File(context.applicationContext.cacheDir, "launcher_feed")
    private val feedCache = DiskFeedCache(File(cacheRoot, "meta"))
    private val artCache = DiskArtCache(File(cacheRoot, "art"))
    private val bitmapCache = BoundedLruCache<String, Bitmap>(
        maxBytes = MAX_BITMAP_CACHE_BYTES,
        sizeOf = { bmp -> bmp.allocationByteCount.toLong() },
    )

    private val feedExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "cathode-feed-sync").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    private val artExecutor: ExecutorService = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "cathode-art-loader").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 2
        }
    }

    private val inFlightRefresh = AtomicBoolean(false)
    private val inFlightArt: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val diskChecked = AtomicBoolean(false)

    @Volatile
    private var shutdownFlag = false

    @Volatile
    private var currentFeed: LauncherFeed? = null

    @Volatile
    private var currentEtag: String? = null

    /** Instant in-memory snapshot for fast onResume() painting with zero I/O on the main thread. */
    fun memoryFeed(): LauncherFeed? = currentFeed

    /** Returns an already-decoded bitmap from memory without doing any I/O. */
    fun memoryBitmap(artId: String?): Bitmap? {
        if (artId == null || !LauncherFeedParser.ID_REGEX.matches(artId)) return null
        return bitmapCache.get(artId)
    }

    /**
     * Loads the cached feed from disk (once per process lifecycle), delivers it immediately
     * if present, then revalidates against 127.0.0.1:8766 in the background.
     */
    @Synchronized
    fun refreshAsync(
        onFeed: (LauncherFeed) -> Unit,
        onArtwork: (artId: String, bitmap: Bitmap) -> Unit,
    ) {
        if (shutdownFlag || !inFlightRefresh.compareAndSet(false, true)) return
        feedExecutor.execute {
            try {
                if (shutdownFlag) return@execute

                // Step 1: Hydrate stale disk cache before any network call.
                if (diskChecked.compareAndSet(false, true) && currentFeed == null) {
                    val cached = feedCache.read()
                    if (cached != null) {
                        val parsed = LauncherFeedParser.parse(cached.json)
                        if (parsed != null) {
                            currentFeed = parsed
                            currentEtag = cached.etag
                            if (!shutdownFlag) {
                                onFeed(parsed)
                                scheduleArtwork(parsed, onArtwork)
                            }
                        }
                    }
                } else {
                    currentFeed?.let { scheduleArtwork(it, onArtwork) }
                }

                // Step 2: Revalidate from Bridge loopback listener using ETag.
                when (val result = client.fetchFeed(currentEtag)) {
                    is FeedClient.FeedResult.NotModified -> {
                        currentFeed?.let { scheduleArtwork(it, onArtwork) }
                    }
                    is FeedClient.FeedResult.Ok -> {
                        val parsed = LauncherFeedParser.parse(result.json) ?: return@execute
                        val previous = currentFeed
                        currentFeed = parsed
                        currentEtag = result.etag
                        feedCache.write(result.json, result.etag)
                        artCache.prune(parsed.referencedArtIds())
                        if (!shutdownFlag) {
                            if (previous != parsed) {
                                onFeed(parsed)
                            }
                            scheduleArtwork(parsed, onArtwork)
                        }
                    }
                    is FeedClient.FeedResult.Error -> {
                        // Keep stale cached feed silently when Bridge is stopped or unavailable.
                    }
                }
            } finally {
                inFlightRefresh.set(false)
            }
        }
    }

    @Synchronized
    private fun scheduleArtwork(
        feed: LauncherFeed,
        onArtwork: (artId: String, bitmap: Bitmap) -> Unit,
    ) {
        val artIds = feed.referencedArtIds()
        for (artId in artIds) {
            if (shutdownFlag) return
            if (bitmapCache.get(artId) != null) continue
            if (!inFlightArt.add(artId)) continue
            artExecutor.execute {
                try {
                    if (shutdownFlag) return@execute
                    val bmp = loadOrFetchBitmap(artId) ?: return@execute
                    bitmapCache.put(artId, bmp)
                    if (!shutdownFlag) {
                        onArtwork(artId, bmp)
                    }
                } finally {
                    inFlightArt.remove(artId)
                }
            }
        }
    }

    private fun loadOrFetchBitmap(artId: String): Bitmap? {
        artCache.get(artId)?.let { cachedBytes ->
            decodeBounded(cachedBytes)?.let { return it }
        }
        return when (val result = client.fetchArtwork(artId)) {
            is FeedClient.ArtResult.Ok -> {
                artCache.put(artId, result.jpegBytes)
                decodeBounded(result.jpegBytes)
            }
            else -> null
        }
    }

    @Synchronized
    fun shutdown() {
        shutdownFlag = true
        feedExecutor.shutdownNow()
        artExecutor.shutdownNow()
    }

    companion object {
        const val MAX_BITMAP_CACHE_BYTES = 8L * 1024 * 1024
        const val MAX_DECODE_WIDTH = 640
        const val MAX_DECODE_HEIGHT = 360

        // A tall or wide image must also fit the cache when only one dimension exceeds the limit.
        internal fun sampleForArtwork(width: Int, height: Int): Int {
            var sample = 1
            while (width.toLong() > MAX_DECODE_WIDTH.toLong() * sample ||
                height.toLong() > MAX_DECODE_HEIGHT.toLong() * sample
            ) {
                sample *= 2
            }
            return sample
        }

        fun decodeBounded(jpegBytes: ByteArray): Bitmap? {
            if (!FeedClient.isJpeg(jpegBytes)) return null
            val bounds = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val sampleSize = sampleForArtwork(bounds.outWidth, bounds.outHeight)

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            return try {
                BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }
}
