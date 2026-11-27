package com.boxlog.app.storage

/**
 * 极简 JSON 序列化 / 反序列化工具（无第三方依赖，JVM 与 Android 行为完全一致）。
 *
 * 仅支持 BoxLog 元数据所需子集：对象、数组、字符串、整数/小数、布尔、null。
 */
object MiniJson {

    // ------------------------------------------------------------ 序列化

    fun stringify(value: Any?): String = buildString { writeValue(this, value, 0) }

    private fun writeValue(sb: StringBuilder, value: Any?, depth: Int) {
        when (value) {
            null -> sb.append("null")
            is String -> writeString(sb, value)
            is Boolean -> sb.append(value)
            is Int, is Long, is Short, is Byte -> sb.append(value)
            is Float -> sb.append(trimFloat(value.toDouble()))
            is Double -> sb.append(trimFloat(value))
            is Map<*, *> -> {
                sb.append('{')
                if (value.isNotEmpty()) {
                    sb.append('\n')
                    value.entries.forEachIndexed { index, (k, v) ->
                        indent(sb, depth + 1)
                        writeString(sb, k.toString())
                        sb.append(": ")
                        writeValue(sb, v, depth + 1)
                        if (index != value.size - 1) sb.append(',')
                        sb.append('\n')
                    }
                    indent(sb, depth)
                }
                sb.append('}')
            }

            is Iterable<*> -> {
                val list = value.toList()
                sb.append('[')
                if (list.isNotEmpty()) {
                    sb.append('\n')
                    list.forEachIndexed { index, item ->
                        indent(sb, depth + 1)
                        writeValue(sb, item, depth + 1)
                        if (index != list.size - 1) sb.append(',')
                        sb.append('\n')
                    }
                    indent(sb, depth)
                }
                sb.append(']')
            }

            else -> writeString(sb, value.toString())
        }
    }

    private fun trimFloat(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()

    private fun indent(sb: StringBuilder, depth: Int) {
        repeat(depth) { sb.append("  ") }
    }

    private fun writeString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') {
                    sb.append("\\u").append(String.format("%04x", c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    // ------------------------------------------------------------ 反序列化

    fun parse(text: String): Any? {
        val parser = Parser(text)
        parser.skipWhitespace()
        val value = parser.readValue()
        parser.skipWhitespace()
        return value
    }

    private class Parser(private val src: String) {
        private var pos = 0

        fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        fun readValue(): Any? {
            skipWhitespace()
            require(pos < src.length) { "Unexpected end of JSON" }
            return when (val c = src[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't', 'f' -> readBoolean()
                'n' -> readNull()
                else -> {
                    require(c == '-' || c.isDigit()) { "Unexpected char '$c' at $pos" }
                    readNumber()
                }
            }
        }

        private fun readObject(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = readString()
                skipWhitespace()
                expect(':')
                map[key] = readValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }

                    else -> error("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun readArray(): List<Any?> {
            expect('[')
            val list = mutableListOf<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(readValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }

                    else -> error("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun readString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                when (val c = src[pos++]) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(pos < src.length) { "Bad escape" }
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
                                require(pos + 4 <= src.length) { "Bad unicode escape" }
                                sb.append(src.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }

                            else -> error("Bad escape '\\$esc'")
                        }
                    }

                    else -> sb.append(c)
                }
            }
            error("Unterminated string")
        }

        private fun readNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            while (pos < src.length && (src[pos].isDigit() || src[pos] in ".eE+-")) pos++
            val raw = src.substring(start, pos)
            return if (raw.contains('.') || raw.contains('e') || raw.contains('E')) {
                raw.toDouble()
            } else {
                raw.toLong()
            }
        }

        private fun readBoolean(): Boolean = when {
            src.startsWith("true", pos) -> {
                pos += 4
                true
            }

            src.startsWith("false", pos) -> {
                pos += 5
                false
            }

            else -> error("Bad literal at $pos")
        }

        private fun readNull(): Any? {
            require(src.startsWith("null", pos)) { "Bad literal at $pos" }
            pos += 4
            return null
        }

        private fun peek(): Char = src[pos]

        private fun expect(c: Char) {
            require(pos < src.length && src[pos] == c) { "Expected '$c' at $pos" }
            pos++
        }
    }
}
