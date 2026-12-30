package dev.cathode.launcher.data

/**
 * Minimal strict RFC 8259 JSON parser with zero external dependencies.
 * Runs identically on Android and JVM unit tests (avoids org.json stub issues).
 */
internal sealed class JsonValue {
    data class Obj(val entries: Map<String, JsonValue>) : JsonValue() {
        operator fun get(key: String): JsonValue? = entries[key]
    }

    data class Arr(val items: List<JsonValue>) : JsonValue()
    data class Str(val value: String) : JsonValue()
    data class Num(val raw: String) : JsonValue() {
        fun toLongOrNull(): Long? = if (raw.contains('.') || raw.contains('e') || raw.contains('E')) {
            null
        } else {
            raw.toLongOrNull()
        }

        fun toIntOrNull(): Int? = toLongOrNull()?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
    }

    data class Bool(val value: Boolean) : JsonValue()
    data object Null : JsonValue()
}

internal object StrictJson {
    const val MAX_DEPTH = 16
    const val MAX_LENGTH = 512 * 1024

    fun parse(input: String, maxLength: Int = MAX_LENGTH, maxDepth: Int = MAX_DEPTH): JsonValue? {
        if (input.isEmpty() || input.length > maxLength) return null
        val parser = Parser(input, maxDepth)
        return try {
            val value = parser.parseValue(0)
            parser.skipWhitespace()
            if (parser.isAtEnd()) value else null
        } catch (_: ParseAbort) {
            null
        }
    }

    private class ParseAbort : RuntimeException()

    private class Parser(
        private val src: String,
        private val maxDepth: Int,
    ) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= src.length

        fun skipWhitespace() {
            while (pos < src.length) {
                when (src[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue(depth: Int): JsonValue {
            if (depth > maxDepth) abort()
            skipWhitespace()
            if (pos >= src.length) abort()
            return when (src[pos]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> JsonValue.Str(parseString())
                't' -> {
                    expectLiteral("true")
                    JsonValue.Bool(true)
                }
                'f' -> {
                    expectLiteral("false")
                    JsonValue.Bool(false)
                }
                'n' -> {
                    expectLiteral("null")
                    JsonValue.Null
                }
                '-', in '0'..'9' -> parseNumber()
                else -> abort()
            }
        }

        private fun parseObject(depth: Int): JsonValue.Obj {
            if (depth > maxDepth) abort()
            pos++ // '{'
            skipWhitespace()
            val map = LinkedHashMap<String, JsonValue>()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return JsonValue.Obj(map)
            }
            while (true) {
                skipWhitespace()
                if (pos >= src.length || src[pos] != '"') abort()
                val key = parseString()
                skipWhitespace()
                if (pos >= src.length || src[pos] != ':') abort()
                pos++ // ':'
                val value = parseValue(depth)
                map[key] = value
                skipWhitespace()
                if (pos >= src.length) abort()
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonValue.Obj(map)
                    }
                    else -> abort()
                }
            }
        }

        private fun parseArray(depth: Int): JsonValue.Arr {
            if (depth > maxDepth) abort()
            pos++ // '['
            skipWhitespace()
            val list = ArrayList<JsonValue>()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return JsonValue.Arr(list)
            }
            while (true) {
                list.add(parseValue(depth))
                skipWhitespace()
                if (pos >= src.length) abort()
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JsonValue.Arr(list)
                    }
                    else -> abort()
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c < ' ' -> abort()
                    c == '\\' -> {
                        if (pos >= src.length) abort()
                        val esc = src[pos++]
                        when (esc) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> sb.append(parseHex4())
                            else -> abort()
                        }
                    }
                    else -> sb.append(c)
                }
            }
            abort()
        }

        private fun parseHex4(): Char {
            if (pos + 4 > src.length) abort()
            var code = 0
            for (i in 0 until 4) {
                val digit = when (val c = src[pos++]) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> 10 + (c - 'a')
                    in 'A'..'F' -> 10 + (c - 'A')
                    else -> abort()
                }
                code = (code shl 4) or digit
            }
            return code.toChar()
        }

        private fun parseNumber(): JsonValue.Num {
            val start = pos
            if (src[pos] == '-') pos++
            if (pos >= src.length) abort()
            when (src[pos]) {
                '0' -> pos++
                in '1'..'9' -> {
                    pos++
                    while (pos < src.length && src[pos] in '0'..'9') pos++
                }
                else -> abort()
            }
            if (pos < src.length && src[pos] == '.') {
                pos++
                if (pos >= src.length || src[pos] !in '0'..'9') abort()
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                if (pos >= src.length || src[pos] !in '0'..'9') abort()
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            return JsonValue.Num(src.substring(start, pos))
        }

        private fun expectLiteral(literal: String) {
            if (!src.startsWith(literal, pos)) abort()
            pos += literal.length
        }

        private fun abort(): Nothing = throw ParseAbort()
    }
}
