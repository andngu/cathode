package dev.cathode.launcher.data

import dev.cathode.launcher.model.LauncherFeedParser
import java.io.File
import java.io.IOException

/**
 * Pure-Kotlin bounded LRU cache keyed by arbitrary K with byte-budget eviction.
 * Thread-safe and JVM unit-testable (avoids android.util.LruCache unit-test stubs).
 */
class BoundedLruCache<K, V>(
    private val maxBytes: Long,
    private val sizeOf: (V) -> Long,
) {
    private val lock = Any()
    private val map = LinkedHashMap<K, V>(16, 0.75f, true)
    private var currentBytes: Long = 0L

    init {
        require(maxBytes >= 0L) { "maxBytes must be non-negative" }
    }

    fun get(key: K): V? = synchronized(lock) {
        map[key]
    }

    fun put(key: K, value: V) = synchronized(lock) {
        val entryBytes = sizeOf(value).coerceAtLeast(0L)
        val previous = map.remove(key)
        if (previous != null) {
            currentBytes -= sizeOf(previous).coerceAtLeast(0L)
        }
        if (entryBytes <= maxBytes) {
            map[key] = value
            currentBytes += entryBytes
        }
        trimLocked()
    }

    fun remove(key: K): V? = synchronized(lock) {
        val removed = map.remove(key) ?: return@synchronized null
        currentBytes -= sizeOf(removed).coerceAtLeast(0L)
        removed
    }

    fun clear() = synchronized(lock) {
        map.clear()
        currentBytes = 0L
    }

    fun sizeBytes(): Long = synchronized(lock) { currentBytes }

    fun entryCount(): Int = synchronized(lock) { map.size }

    private fun trimLocked() {
        val iter = map.entries.iterator()
        while (currentBytes > maxBytes && iter.hasNext()) {
            val evicted = iter.next().value
            currentBytes -= sizeOf(evicted).coerceAtLeast(0L)
            iter.remove()
        }
    }
}

/**
 * Atomic on-disk cache for the public launcher feed JSON and ETag.
 */
class DiskFeedCache(private val root: File) {
    private val feedFile = File(root, "feed.json")
    private val etagFile = File(root, "feed.etag")
    private val lock = Any()

    data class Entry(val json: String, val etag: String?)

    fun read(): Entry? = synchronized(lock) {
        if (!feedFile.isFile || feedFile.length() > FeedClient.MAX_FEED_BYTES) return@synchronized null
        val json = try {
            feedFile.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            return@synchronized null
        }
        val etag = try {
            if (etagFile.isFile && etagFile.length() <= FeedClient.MAX_ETAG_LENGTH) {
                etagFile.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
        } catch (_: IOException) {
            null
        }
        Entry(json = json, etag = etag)
    }

    fun write(json: String, etag: String?): Boolean = synchronized(lock) {
        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        if (jsonBytes.size > FeedClient.MAX_FEED_BYTES) return@synchronized false
        try {
            root.mkdirs()
            // A crash can leave a feed without its validator, never a validator for another feed.
            if (etagFile.exists() && !etagFile.delete()) return@synchronized false
            writeAtomic(feedFile, jsonBytes)
            if (etag != null && etag.length <= FeedClient.MAX_ETAG_LENGTH) {
                writeAtomic(etagFile, etag.toByteArray(Charsets.UTF_8))
            }
            true
        } catch (_: IOException) {
            // Disk full or cache directory reclaimed. Keep rendering the in-memory feed.
            false
        }
    }
}

/**
 * Bounded on-disk cache for resized JPEG artwork, keyed strictly by validated art_id.
 */
class DiskArtCache(
    private val root: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val lock = Any()

    fun get(artId: String): ByteArray? = synchronized(lock) {
        if (!LauncherFeedParser.ID_REGEX.matches(artId)) return@synchronized null
        val file = File(root, "$artId.jpg")
        if (!file.isFile || file.length() > FeedClient.MAX_ART_BYTES) return@synchronized null
        return@synchronized try {
            val bytes = file.readBytes()
            if (!FeedClient.isJpeg(bytes)) {
                file.delete()
                null
            } else {
                // Best-effort LRU bump.
                file.setLastModified(System.currentTimeMillis())
                bytes
            }
        } catch (_: IOException) {
            null
        }
    }

    fun contains(artId: String): Boolean = synchronized(lock) {
        if (!LauncherFeedParser.ID_REGEX.matches(artId)) return@synchronized false
        File(root, "$artId.jpg").isFile
    }

    fun put(artId: String, jpegBytes: ByteArray): Boolean = synchronized(lock) {
        if (!LauncherFeedParser.ID_REGEX.matches(artId)) return@synchronized false
        if (jpegBytes.size > FeedClient.MAX_ART_BYTES || !FeedClient.isJpeg(jpegBytes)) {
            return@synchronized false
        }
        root.mkdirs()
        try {
            writeAtomic(File(root, "$artId.jpg"), jpegBytes)
            enforceBoundsLocked()
            true
        } catch (_: IOException) {
            false
        }
    }

    fun prune(referencedIds: Set<String>) = synchronized(lock) {
        val files = root.listFiles() ?: return@synchronized
        for (file in files) {
            val name = file.name
            val isTmp = name.endsWith(".tmp")
            val id = name.removeSuffix(".jpg")
            if (isTmp || !name.endsWith(".jpg") || !LauncherFeedParser.ID_REGEX.matches(id) || id !in referencedIds) {
                file.delete()
            }
        }
        enforceBoundsLocked()
    }

    fun totalBytes(): Long = synchronized(lock) {
        root.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }

    fun entryCount(): Int = synchronized(lock) {
        root.listFiles()?.count { it.isFile && it.name.endsWith(".jpg") } ?: 0
    }

    private fun enforceBoundsLocked() {
        val files = (root.listFiles() ?: return)
            .filter { it.isFile && it.name.endsWith(".jpg") }
            .sortedWith(compareBy<File>({ it.lastModified() }, { it.name }))
            .toMutableList()
        var total = files.sumOf { it.length() }
        while ((total > maxBytes || files.size > maxEntries) && files.isNotEmpty()) {
            val oldest = files.removeAt(0)
            total -= oldest.length()
            oldest.delete()
        }
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 16L * 1024 * 1024
        const val DEFAULT_MAX_ENTRIES = 80
    }
}

private fun writeAtomic(target: File, bytes: ByteArray) {
    val tmp = File(target.parentFile, "${target.name}.tmp")
    tmp.outputStream().use { stream ->
        stream.write(bytes)
        stream.fd.sync()
    }
    if (!tmp.renameTo(target)) {
        tmp.delete()
        throw IOException("Failed to rename ${tmp.name} -> ${target.name}")
    }
}
