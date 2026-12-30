package dev.cathode.launcher

import dev.cathode.launcher.data.JsonValue
import dev.cathode.launcher.data.StrictJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StrictJsonTest {

    @Test
    fun parsesNestedObjectArraysEscapesAndPrimitives() {
        val raw = """
            {
              "str": "hello \"world\"\nline2\u0020ok\/",
              "int": 42,
              "neg": -7,
              "float": 3.14,
              "boolTrue": true,
              "boolFalse": false,
              "nil": null,
              "arr": [1, {"nested": "yes"}, []]
            }
        """.trimIndent()

        val root = StrictJson.parse(raw) as? JsonValue.Obj
        assertNotNull(root)
        root!!

        assertEquals("hello \"world\"\nline2 ok/", (root["str"] as JsonValue.Str).value)
        assertEquals(42, (root["int"] as JsonValue.Num).toIntOrNull())
        assertEquals(-7L, (root["neg"] as JsonValue.Num).toLongOrNull())
        assertNull((root["float"] as JsonValue.Num).toLongOrNull())
        assertEquals(true, (root["boolTrue"] as JsonValue.Bool).value)
        assertEquals(false, (root["boolFalse"] as JsonValue.Bool).value)
        assertTrue(root["nil"] is JsonValue.Null)

        val arr = root["arr"] as JsonValue.Arr
        assertEquals(3, arr.items.size)
        assertEquals("yes", ((arr.items[1] as JsonValue.Obj)["nested"] as JsonValue.Str).value)
    }

    @Test
    fun rejectsMalformedTrailingGarbageControlCharsAndLimits() {
        assertNull(StrictJson.parse(""))
        assertNull(StrictJson.parse("{"))
        assertNull(StrictJson.parse("{\"a\": 1,}"))
        assertNull(StrictJson.parse("[1, 2,]"))
        assertNull(StrictJson.parse("{\"a\": 1} extra"))
        assertNull(StrictJson.parse("{a: 1}"))
        assertNull(StrictJson.parse("\"raw\nnewline\""))
        assertNull(StrictJson.parse("\"\\x41\""))
        assertNull(StrictJson.parse("01"))
        assertNull(StrictJson.parse("1."))

        val tooDeep = "[".repeat(StrictJson.MAX_DEPTH + 2) + "]".repeat(StrictJson.MAX_DEPTH + 2)
        assertNull(StrictJson.parse(tooDeep))

        assertNull(StrictJson.parse("{\"a\":\"12345\"}", maxLength = 5))
    }
}
