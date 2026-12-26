package com.hinnka.mycasting.protocol.lelink

/**
 * Small dependency-free RFC 8259 reader/writer used by the Lelink discovery and media-push
 * endpoints. Keeping this code in the protocol package avoids Android's stub `org.json` in
 * JVM unit tests and keeps the hot path independent of reflection.
 */
internal object LelinkJson {

    class ParseException(message: String) : Exception(message)

    fun parseObject(text: String): Map<String, Any?> {
        val parser = Parser(text)
        val result = parser.parseRootObject()
        return result
    }

    fun stringify(value: Any?): String {
        val sb = StringBuilder(256)
        appendValue(sb, value)
        return sb.toString()
    }

    private fun appendValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> appendString(sb, value)
            is Boolean -> sb.append(if (value) "true" else "false")
            is Byte, is Short, is Int, is Long -> sb.append(value.toString())
            is Float -> sb.append(if (value.isFinite()) value.toString() else "null")
            is Double -> sb.append(if (value.isFinite()) value.toString() else "null")
            is Number -> sb.append(value.toString())
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((key, child) in value) {
                    if (key == null) continue
                    if (!first) sb.append(',')
                    first = false
                    appendString(sb, key.toString())
                    sb.append(':')
                    appendValue(sb, child)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (child in value) {
                    if (!first) sb.append(',')
                    first = false
                    appendValue(sb, child)
                }
                sb.append(']')
            }
            is Array<*> -> appendValue(sb, value.asList())
            else -> appendString(sb, value.toString())
        }
    }

    private fun appendString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format("\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val source: String) {
        private var pos = 0

        fun parseRootObject(): Map<String, Any?> {
            skipWhitespace()
            val obj = parseObject()
            skipWhitespace()
            if (pos != source.length) fail("Trailing characters at index $pos")
            return obj
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                map[key] = parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> fail("Expected ',' or '}' at index $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                skipWhitespace()
                list.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> fail("Expected ',' or ']' at index $pos")
                }
            }
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            val ch = peek() ?: fail("Unexpected end of JSON")
            return when (ch) {
                '"' -> parseString()
                '{' -> parseObject()
                '[' -> parseArray()
                't' -> {
                    expectLiteral("true")
                    true
                }
                'f' -> {
                    expectLiteral("false")
                    false
                }
                'n' -> {
                    expectLiteral("null")
                    null
                }
                '-', in '0'..'9' -> parseNumber()
                else -> fail("Unexpected token '$ch' at index $pos")
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < source.length) {
                val ch = source[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= source.length) fail("Unterminated escape in JSON string")
                        when (val esc = source[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > source.length) fail("Invalid unicode escape at index $pos")
                                val hex = source.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: fail("Invalid hex '\\u$hex'")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> fail("Invalid escape '\\$esc'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            fail("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            var hasDigits = false
            while (pos < source.length && source[pos] in '0'..'9') {
                pos++
                hasDigits = true
            }
            if (!hasDigits) fail("Invalid JSON number at index $start")
            var isFloat = false
            if (pos < source.length && source[pos] == '.') {
                isFloat = true
                pos++
                while (pos < source.length && source[pos] in '0'..'9') pos++
            }
            if (pos < source.length && (source[pos] == 'e' || source[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < source.length && (source[pos] == '+' || source[pos] == '-')) pos++
                while (pos < source.length && source[pos] in '0'..'9') pos++
            }
            val token = source.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull() ?: fail("Malformed number '$token'")
            } else {
                token.toLongOrNull() ?: fail("Malformed integer '$token'")
            }
        }

        private fun expect(expected: Char) {
            if (pos >= source.length || source[pos] != expected) {
                fail("Expected '$expected' at index $pos")
            }
            pos++
        }

        private fun expectLiteral(literal: String) {
            if (!source.startsWith(literal, pos)) fail("Expected '$literal' at index $pos")
            pos += literal.length
        }

        private fun skipWhitespace() {
            while (pos < source.length) {
                when (source[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        private fun peek(): Char? = if (pos < source.length) source[pos] else null

        private fun fail(message: String): Nothing = throw ParseException(message)
    }
}
