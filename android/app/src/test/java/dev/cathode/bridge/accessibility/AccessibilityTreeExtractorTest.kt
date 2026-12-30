package dev.cathode.bridge.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityTreeExtractorTest {
    @Test
    fun childReadsUseOneSuccessfulLookupAndRetryMissingOrRejectedBatches() {
        var ordinary = 0
        val fallback = { ordinary++; "direct" }
        with(AccessibilityTreeExtractor) {
            assertEquals("batch", readChild({ "batch" }, fallback))
            assertEquals(0, ordinary)
            assertEquals("direct", readChild({ null }, fallback))
            assertEquals("direct", readChild({ error("unsupported") }, fallback))
            assertEquals(2, ordinary)
            assertEquals(null, readChild<String>({ null }, { error("gone") }))
        }
    }

    @Test
    fun cyclesAreRejectedButRecycledSiblingsStillCountTowardsTheLimit() {
        val walk = AccessibilityTreeExtractor.WalkBudget()
        val root = Any()
        val reused = Any()
        assertTrue(walk.enter(root))
        repeat(AccessibilityTreeExtractor.MAX_NODES * 4 - 1) {
            assertFalse(walk.exhausted)
            assertTrue(walk.enter(reused))
            assertFalse(walk.enter(root))
            walk.leave(reused)
        }
        assertTrue(walk.exhausted)
        assertFalse(walk.enterLabel(root))
        assertTrue(walk.isActive(root))
        repeat(AccessibilityTreeExtractor.MAX_NODES * 4) {
            assertTrue(walk.enterLabel(reused))
            assertFalse(walk.enterLabel(reused))
            walk.leave(reused)
        }
        assertTrue(walk.labelsExhausted)
        assertFalse(walk.enterLabel(reused))
        assertFalse(walk.isActive(reused))
    }

    @Test
    fun includesFourDistinctOriginalSnippetsInTraversalOrder() {
        val label = AccessibilityTreeExtractor.DescendantLabel(2)
        label.visit(2, "Self")
        label.visit(3, "")
        label.visit(6, "First")
        label.visit(7, "Too deep")
        label.visit(4, "First")
        label.visit(4, "Second")
        label.visit(5, "Third")
        label.visit(3, "Fourth")
        label.visit(3, "Fifth")
        assertEquals("First • Second • Third • Fourth", label.value())
        assertFalse(label.accepts(3))
    }

    @Test
    fun nestedContainersUseTheirOwnDepthAndLengthLimits() {
        val outer = AccessibilityTreeExtractor.DescendantLabel(0)
        val inner = AccessibilityTreeExtractor.DescendantLabel(2)
        for (label in listOf(outer, inner)) {
            label.visit(3, "Episode")
            label.visit(5, "Details")
        }
        assertEquals("Episode", outer.value())
        assertEquals("Episode • Details", inner.value())
        inner.visit(4, "x".repeat(512))
        assertEquals(512, inner.value().length)
    }

    @Test
    fun cleanTextPreservesNormalStringsNormalizesWhitespaceAndTruncates() {
        assertEquals("", AccessibilityTreeExtractor.cleanText(null))
        assertEquals("", AccessibilityTreeExtractor.cleanText(""))
        assertEquals("", AccessibilityTreeExtractor.cleanText("   \t\n  "))
        assertEquals("Hello World", AccessibilityTreeExtractor.cleanText("Hello World"))
        assertEquals("Hello World", AccessibilityTreeExtractor.cleanText("  Hello   \t\n World  "))
        val longClean = "a".repeat(AccessibilityTreeExtractor.MAX_LABEL_LENGTH + 40)
        assertEquals(AccessibilityTreeExtractor.MAX_LABEL_LENGTH, AccessibilityTreeExtractor.cleanText(longClean).length)
        val longMessy = "  " + "word ".repeat(200)
        val cleaned = AccessibilityTreeExtractor.cleanText(longMessy)
        assertEquals(AccessibilityTreeExtractor.MAX_LABEL_LENGTH, cleaned.length)
        assertFalse(cleaned.startsWith(" "))
    }
}
