package dev.cathode.bridge.launcher

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

/**
 * On-disk launcher feed + artwork cache under `<filesDir>/launcher/`. Writes are atomic
 * (temp file + rename), serialized, and bounded. Reads of the current feed are served from memory.
 */
class LauncherFeedStore(private val root: File) {

    private val json = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = true }
    private val feedFile = File(root, "feed.json")
    private val artDir = File(root, "art")
    private val lock = Any()

    data class Snapshot(val feed: LauncherFeed?, val publicJson: String, val etag: String)

    private fun snapshot(feed: LauncherFeed?): Snapshot {
        val body = json.encodeToString((feed ?: LauncherFeed()).toPublic())
        val digest = MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_8))
        val tag = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        return Snapshot(feed, body, "\"$tag\"")
    }

    @Volatile
    private var cached = snapshot(loadFromDisk())

    fun current(): LauncherFeed? = cached.feed

    // Read once per request so a concurrent save cannot split the ETag from its body.
    fun currentSnapshot(): Snapshot = cached

    fun artFile(id: String): File? {
        if (!LauncherFeedValidator.ID_REGEX.matches(id)) return null
        val f = File(artDir, "$id.jpg")
        return f.takeIf { it.isFile }
    }

    @Throws(IOException::class)
    fun save(v: ValidatedFeed) = synchronized(lock) {
        artDir.mkdirs()
        for ((id, bytes) in v.artwork) {
            writeAtomic(File(artDir, "$id.jpg"), bytes)
        }
        writeAtomic(feedFile, json.encodeToString(v.feed).toByteArray(Charsets.UTF_8))
        cached = snapshot(v.feed)
        prune(v.feed)
    }

    private fun prune(feed: LauncherFeed) {
        val referenced = (feed.continueWatching + feed.upcomingCalendar).mapNotNull { it.artId }.toSet()
        val files = artDir.listFiles() ?: return
        for (f in files) {
            val name = f.name
            val isTmp = name.endsWith(".tmp")
            val id = name.removeSuffix(".jpg")
            if (isTmp || !LauncherFeedValidator.ID_REGEX.matches(id) || id !in referenced) f.delete()
        }
        // Hard cap on total cache size (oldest first) as a safety net.
        val remaining = (artDir.listFiles() ?: return).sortedBy { it.lastModified() }.toMutableList()
        var total = remaining.sumOf { it.length() }
        while (total > MAX_CACHE_BYTES && remaining.isNotEmpty()) {
            val f = remaining.removeAt(0)
            total -= f.length()
            f.delete()
        }
    }

    private fun loadFromDisk(): LauncherFeed? = try {
        if (feedFile.isFile && feedFile.length() <= LauncherFeedValidator.MAX_BODY_BYTES) {
            json.decodeFromString<LauncherFeed>(feedFile.readText(Charsets.UTF_8))
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.outputStream().use { it.write(bytes); it.fd.sync() }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("rename failed for ${target.name}")
        }
    }

    companion object {
        const val MAX_CACHE_BYTES = 24L * 1024 * 1024

        @Volatile
        var instance: LauncherFeedStore? = null
            private set

        fun init(filesDir: File): LauncherFeedStore = synchronized(this) {
            instance ?: LauncherFeedStore(File(filesDir, "launcher")).also { instance = it }
        }

        fun installForTest(store: LauncherFeedStore?) { instance = store }
    }
}
