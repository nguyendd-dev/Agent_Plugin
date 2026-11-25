package com.agentmonitor.plugin.model

import java.time.Instant

/**
 * Lightweight, zero-dependency RFC-8259 JSON parser and serializer for Agent Squad Monitor payloads.
 */
object JsonCodec {

    fun parseAgentEvent(jsonText: String): AgentEvent {
        val obj = parseObject(jsonText)
        val rawRole = obj.string("role")
        val role = AgentRole.fromWire(rawRole)
        val rawId = obj.string("agentId").ifBlank { role.wireName }
        val rawName = obj.string("agentName").ifBlank { role.displayName }
        val status = AgentStatus.fromWire(obj.string("status").ifBlank { "RUNNING" })
        val currentTask = obj.string("currentTask")
        val toolName = obj.string("toolName")
        val filePath = obj.string("filePath")
        val message = obj.string("message")
        val conversationId = obj.string("conversationId")
        val timestamp = parseTimestamp(obj["timestamp"])

        return AgentEvent(
            agentId = rawId,
            agentName = rawName,
            role = role,
            status = status,
            currentTask = currentTask,
            toolName = toolName,
            filePath = filePath,
            message = message,
            conversationId = conversationId,
            timestamp = timestamp,
        )
    }

    fun toJsonObject(fields: Map<String, Any?>): String {
        val sb = StringBuilder("{")
        var first = true
        for ((key, value) in fields) {
            if (!first) sb.append(',')
            first = false
            appendString(sb, key)
            sb.append(':')
            appendValue(sb, value)
        }
        sb.append('}')
        return sb.toString()
    }

    private fun appendValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean, is Int, is Long, is Double, is Float -> sb.append(value.toString())
            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                sb.append(toJsonObject(value as Map<String, Any?>))
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    appendValue(sb, item)
                }
                sb.append(']')
            }
            else -> appendString(sb, value.toString())
        }
    }

    private fun appendString(sb: StringBuilder, text: String) {
        sb.append('"')
        for (ch in text) {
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

    private fun Map<String, Any?>.string(key: String): String {
        val v = this[key] ?: return ""
        return v.toString().trim()
    }

    private fun parseTimestamp(raw: Any?): Long {
        when (raw) {
            null -> return System.currentTimeMillis()
            is Number -> {
                val n = raw.toLong()
                // Convert epoch seconds to milliseconds if needed
                return if (n in 1_000_000_000L..9_999_999_999L) n * 1000L else n
            }
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return System.currentTimeMillis()
                trimmed.toLongOrNull()?.let { n ->
                    return if (n in 1_000_000_000L..9_999_999_999L) n * 1000L else n
                }
                return try {
                    Instant.parse(trimmed).toEpochMilli()
                } catch (_: Exception) {
                    System.currentTimeMillis()
                }
            }
            else -> return System.currentTimeMillis()
        }
    }

    fun parseObject(input: String): Map<String, Any?> {
        val parser = Parser(input)
        val result = parser.parseValue()
        if (result !is Map<*, *>) {
            throw IllegalArgumentException("Expected a JSON object at root")
        }
        @Suppress("UNCHECKED_CAST")
        return result as Map<String, Any?>
    }

    private class Parser(private val src: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= src.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (val c = src[pos]) {
                '{' -> parseMap()
                '[' -> parseList()
                '"' -> parseString()
                't', 'f' -> parseBoolean()
                'n' -> parseNull()
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected character '$c' at index $pos")
            }
        }

        private fun parseMap(): Map<String, Any?> {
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
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                when (val next = peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at index $pos, got '$next'")
                }
            }
        }

        private fun parseList(): List<Any?> {
            expect('[')
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                when (val next = peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at index $pos, got '$next'")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Unterminated escape at end of JSON")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) {
                                    throw IllegalArgumentException("Invalid unicode escape at index $pos")
                                }
                                val hex = src.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseBoolean(): Boolean {
            return when {
                src.startsWith("true", pos) -> {
                    pos += 4
                    true
                }
                src.startsWith("false", pos) -> {
                    pos += 5
                    false
                }
                else -> throw IllegalArgumentException("Invalid boolean token at index $pos")
            }
        }

        private fun parseNull(): Any? {
            if (src.startsWith("null", pos)) {
                pos += 4
                return null
            }
            throw IllegalArgumentException("Invalid null token at index $pos")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloating = false
            if (pos < src.length && src[pos] == '.') {
                isFloating = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloating = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloating) {
                token.toDouble()
            } else {
                token.toLongOrNull() ?: token.toDouble()
            }
        }

        private fun skipWhitespace() {
            // Skip UTF-8 BOM if present at start
            if (pos == 0 && src.isNotEmpty() && src[0] == '\uFEFF') {
                pos++
            }
            while (pos < src.length && src[pos].isWhitespace()) {
                pos++
            }
        }

        private fun peek(): Char? = if (pos < src.length) src[pos] else null

        private fun expect(expected: Char) {
            skipWhitespace()
            if (pos >= src.length || src[pos] != expected) {
                throw IllegalArgumentException("Expected '$expected' at index $pos")
            }
            pos++
        }
    }
}
