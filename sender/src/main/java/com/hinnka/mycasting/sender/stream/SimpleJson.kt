package com.hinnka.mycasting.sender.stream

/**
 * Lightweight, dependency-free pure-Kotlin JSON parser and writer for the LAN Mirror protocol.
 *
 * Avoids `org.json.JSONObject` stubs in Android JVM unit tests while conforming to RFC 8259
 * for JSON objects with string, integer, boolean, null, and nested/ignored values.
 */
object SimpleJson {

    fun parseObject(input: String): Map<String, Any?>? {
        val parser = Parser(input)
        val result = parser.parseRootObject() ?: return null
        return result
    }

    fun buildObject(entries: List<Pair<String, Any?>>): String {
        val sb = StringBuilder(128)
        sb.append('{')
        var first = true
        for ((key, value) in entries) {
            if (value == null) continue
            if (!first) sb.append(',')
            first = false
            appendEscapedString(sb, key)
            sb.append(':')
            when (value) {
                is String -> appendEscapedString(sb, value)
                is Boolean -> sb.append(if (value) "true" else "false")
                is Int -> sb.append(value)
                is Long -> sb.append(value)
                is Double -> sb.append(value)
                is Float -> sb.append(value)
                else -> appendEscapedString(sb, value.toString())
            }
        }
        sb.append('}')
        return sb.toString()
    }

    private fun appendEscapedString(sb: StringBuilder, value: String) {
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

    private class Parser(private val text: String) {
        private var pos = 0

        fun parseRootObject(): Map<String, Any?>? {
            skipWhitespace()
            val obj = parseObject() ?: return null
            skipWhitespace()
            return if (pos == text.length) obj else null
        }

        private fun parseObject(): Map<String, Any?>? {
            if (!consume('{')) return null
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (pos < text.length) {
                skipWhitespace()
                val key = parseString() ?: return null
                skipWhitespace()
                if (!consume(':')) return null
                skipWhitespace()
                val value = parseValue()
                if (value === INVALID) return null
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun parseArray(): List<Any?>? {
            if (!consume('[')) return null
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (pos < text.length) {
                skipWhitespace()
                val value = parseValue()
                if (value === INVALID) return null
                list.add(value)
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun parseValue(): Any? {
            return when (peek()) {
                '"' -> parseString() ?: INVALID
                '{' -> parseObject() ?: INVALID
                '[' -> parseArray() ?: INVALID
                't' -> if (consumeLiteral("true")) true else INVALID
                'f' -> if (consumeLiteral("false")) false else INVALID
                'n' -> if (consumeLiteral("null")) null else INVALID
                '-', in '0'..'9' -> parseNumber() ?: INVALID
                else -> INVALID
            }
        }

        private fun parseString(): String? {
            if (!consume('"')) return null
            val sb = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) return null
                        when (val esc = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) return null
                                val hex = text.substring(pos, pos + 4)
                                val codePoint = hex.toIntOrNull(16) ?: return null
                                sb.append(codePoint.toChar())
                                pos += 4
                            }
                            else -> return null
                        }
                    }
                    else -> {
                        if (ch.code < 0x20) return null
                        sb.append(ch)
                    }
                }
            }
            return null
        }

        private fun parseNumber(): Number? {
            val start = pos
            if (peek() == '-') pos++
            var hasDigits = false
            while (pos < text.length && text[pos] in '0'..'9') {
                pos++
                hasDigits = true
            }
            if (!hasDigits) return null
            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                pos++
                var fracDigits = false
                while (pos < text.length && text[pos] in '0'..'9') {
                    pos++
                    fracDigits = true
                }
                if (!fracDigits) return null
            }
            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                pos++
                if (peek() == '+' || peek() == '-') pos++
                var expDigits = false
                while (pos < text.length && text[pos] in '0'..'9') {
                    pos++
                    expDigits = true
                }
                if (!expDigits) return null
            }
            val token = text.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull()
            } else {
                token.toLongOrNull()
            }
        }

        private fun skipWhitespace() {
            while (pos < text.length) {
                when (text[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        private fun peek(): Char? = if (pos < text.length) text[pos] else null

        private fun consume(expected: Char): Boolean {
            if (pos < text.length && text[pos] == expected) {
                pos++
                return true
            }
            return false
        }

        private fun consumeLiteral(literal: String): Boolean {
            if (text.regionMatches(pos, literal, 0, literal.length)) {
                pos += literal.length
                return true
            }
            return false
        }
    }

    private val INVALID = Any()
}

internal fun Map<String, Any?>.optString(key: String, default: String = ""): String {
    return (this[key] as? String) ?: default
}

internal fun Map<String, Any?>.optInt(key: String, default: Int = 0): Int {
    return when (val v = this[key]) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull() ?: default
        else -> default
    }
}

internal fun Map<String, Any?>.optBoolean(key: String, default: Boolean = false): Boolean {
    return when (val v = this[key]) {
        is Boolean -> v
        is String -> v.equals("true", ignoreCase = true)
        else -> default
    }
}
