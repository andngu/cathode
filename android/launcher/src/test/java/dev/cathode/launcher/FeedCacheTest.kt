package dev.cathode.launcher

import dev.cathode.launcher.data.FeedRepository
import dev.cathode.launcher.data.BoundedLruCache
import dev.cathode.launcher.data.DiskArtCache
import dev.cathode.launcher.data.DiskFeedCache
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FeedCacheTest {
    @Test
    fun artworkSamplingBoundsEitherDimension() {
        assertEquals(1, FeedRepository.sampleForArtwork(320, 180))
        assertEquals(2, FeedRepository.sampleForArtwork(641, 100))
        assertEquals(4, FeedRepository.sampleForArtwork(100, 1440))
    }


    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun fakeJpeg(payloadSize: Int, tag: Byte): ByteArray {
        val bytes = ByteArray(payloadSize.coerceAtLeast(5))
        bytes[0] = 0xFF.toByte()
        bytes[1] = 0xD8.toByte()
        bytes[2] = 0xFF.toByte()
        bytes[3] = 0xE0.toByte()
        for (i in 4 until bytes.size) bytes[i] = tag
        return bytes
    }

    @Test
    fun boundedLruEvictsLeastRecentlyUsedAndIgnoresOversizedEntry() {
        val cache = BoundedLruCache<String, ByteArray>(maxBytes = 10L) { it.size.toLong() }

        cache.put("a", ByteArray(4))
        cache.put("b", ByteArray(4))
        // Touch "a" so "b" becomes least recently used.
        assertNotNull(cache.get("a"))
        cache.put("c", ByteArray(4))

        assertNotNull(cache.get("a"))
        assertNull(cache.get("b"))
        assertNotNull(cache.get("c"))
        assertEquals(8L, cache.sizeBytes())
        assertEquals(2, cache.entryCount())

        // Single item larger than maxBytes is not stored.
        cache.put("huge", ByteArray(11))
        assertNull(cache.get("huge"))
        assertEquals(8L, cache.sizeBytes())

        // Updating existing key adjusts accounted size properly.
        cache.put("a", ByteArray(2))
        assertEquals(6L, cache.sizeBytes())

        cache.remove("c")
        assertEquals(2L, cache.sizeBytes())
    }

    @Test
    fun unavailableCacheDirectoryDoesNotCrashRefresh() {
        val cache = DiskFeedCache(tempFolder.newFile("blocked"))
        assertFalse(cache.write("{}", null))
        assertNull(cache.read())
    }

    @Test
    fun diskFeedCacheWritesReadsAndClearsEtagAtomically() {
        val cache = DiskFeedCache(tempFolder.newFolder("feed"))
        assertNull(cache.read())

        cache.write("""{"version":1}""", "\"etag-42\"")
        val first = cache.read()
        assertNotNull(first)
        assertEquals("""{"version":1}""", first!!.json)
        assertEquals("\"etag-42\"", first.etag)

        cache.write("""{"version":2}""", null)
        val second = cache.read()
        assertNotNull(second)
        assertEquals("""{"version":2}""", second!!.json)
        assertNull(second.etag)
    }

    @Test
    fun diskArtCacheValidatesPrunesAndEnforcesBounds() {
        val dir = tempFolder.newFolder("art")
        val cache = DiskArtCache(dir, maxBytes = 25L, maxEntries = 2)

        assertFalse(cache.put("../bad", fakeJpeg(8, 1)))
        assertFalse(cache.put("not_jpeg", byteArrayOf(1, 2, 3, 4, 5)))

        val j1 = fakeJpeg(10, 1)
        val j2 = fakeJpeg(10, 2)
        val j3 = fakeJpeg(10, 3)

        assertTrue(cache.put("art1", j1))
        File(dir, "art1.jpg").setLastModified(1000L)
        assertTrue(cache.put("art2", j2))
        File(dir, "art2.jpg").setLastModified(2000L)
        assertTrue(cache.put("art3", j3))

        // maxEntries = 2 evicts oldest ("art1")
        assertFalse(cache.contains("art1"))
        assertTrue(cache.contains("art2"))
        assertTrue(cache.contains("art3"))
        assertArrayEquals(j2, cache.get("art2"))

        // Leftover temp files and unreferenced entries are pruned.
        File(dir, "stale.tmp").writeText("partial")
        cache.prune(referencedIds = setOf("art3"))
        assertFalse(cache.contains("art2"))
        assertTrue(cache.contains("art3"))
        assertFalse(File(dir, "stale.tmp").exists())
        assertEquals(1, cache.entryCount())
        assertEquals(10L, cache.totalBytes())
    }
}
