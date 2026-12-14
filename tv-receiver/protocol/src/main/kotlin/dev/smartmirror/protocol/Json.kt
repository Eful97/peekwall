package dev.smartmirror.protocol

/**
 * Minimal, dependency-free JSON model + parser/writer.
 *
 * Why not kotlinx.serialization or org.json? The signaling helpers must be
 * testable on a plain JVM (no Android SDK) and the TV app must not add a JSON
 * stack per flavor. 256 KiB frames of shallow JSON are well within the budget of
 * a recursive-descent parser, and one implementation means the parser exercised
 * by `:protocol:test` is exactly the parser running on the TV.
 */
sealed interface JsonValue {

    data class Obj(val fields: Map<String, JsonValue>) : JsonValue {
        operator fun get(name: String): JsonValue? = fields[name]
        fun string(name: String): String? = (fields[name] as? Str)?.value
        fun obj(name: String): Obj? = fields[name] as? Obj
        fun array(name: String): Arr? = fields[name] as? Arr
        fun boolean(name: String): Boolean? = (fields[name] as? Bool)?.value
        fun integral(name: String): Long? = (fields[name] as? Num)?.integralValue()
        fun has(name: String): Boolean = fields.containsKey(name)
    }

    data class Arr(val items: List<JsonValue>) : JsonValue

    data class Str(val value: String) : JsonValue

    /** Numbers keep their original literal so integers stay integers on the wire. */
    data class Num(val raw: String) : JsonValue {
        fun asDouble(): Double = raw.toDouble()

        /** Mirrors JS `Number.isInteger`: `1000` and `1000.0` both qualify. */
        fun isIntegral(): Boolean {
            val value = asDouble()
            return value.isFinite() && value % 1.0 == 0.0
        }

        fun integralValue(): Long? = if (isIntegral()) asDouble().toLong() else null
    }

    data class Bool(val value: Boolean) : JsonValue

    data object Null : JsonValue
}

class JsonException(message: String) : Exception(message)

fun jsonObject(vararg fields: Pair<String, JsonValue>): JsonValue.Obj =
    JsonValue.Obj(fields.toMap())

fun jsonString(value: String): JsonValue = JsonValue.Str(value)

fun jsonInt(value: Long): JsonValue = JsonValue.Num(value.toString())

fun jsonBool(value: Boolean): JsonValue = JsonValue.Bool(value)

fun jsonArray(items: List<JsonValue>): JsonValue = JsonValue.Arr(items)

fun jsonNull(): JsonValue = JsonValue.Null

/** Parses one complete JSON document; trailing non-whitespace is a syntax error. */
object Json {

    fun parse(text: String): JsonValue {
        val parser = Parser(text)
        val value = parser.parseDocument()
        return value
    }

    fun write(value: JsonValue): String = StringBuilder().also { writeTo(it, value) }.toString()

    private fun writeTo(out: StringBuilder, value: JsonValue) {
        when (value) {
            is JsonValue.Obj -> {
                out.append('{')
                var first = true
                for ((key, child) in value.fields) {
                    if (!first) out.append(',')
                    first = false
                    writeString(out, key)
                    out.append(':')
                    writeTo(out, child)
                }
                out.append('}')
            }

            is JsonValue.Arr -> {
                out.append('[')
                value.items.forEachIndexed { index, child ->
                    if (index > 0) out.append(',')
                    writeTo(out, child)
                }
                out.append(']')
            }

            is JsonValue.Str -> writeString(out, value.value)
            is JsonValue.Num -> out.append(value.raw)
            is JsonValue.Bool -> out.append(if (value.value) "true" else "false")
            JsonValue.Null -> out.append("null")
        }
    }

    private fun writeString(out: StringBuilder, value: String) {
        out.append('"')
        for (char in value) {
            when (char) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (char < ' ') {
                        out.append("\\u")
                        out.append(char.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(char)
                    }
                }
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        private var index = 0
        private var depth = 0

        fun parseDocument(): JsonValue {
            skipWhitespace()
            val value = parseValue()
            skipWhitespace()
            if (index != text.length) fail("Unexpected trailing content at offset $index")
            return value
        }

        private fun parseValue(): JsonValue {
            if (index >= text.length) fail("Unexpected end of input")
            return when (val char = text[index]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> JsonValue.Str(parseString())
                't' -> parseLiteral("true", JsonValue.Bool(true))
                'f' -> parseLiteral("false", JsonValue.Bool(false))
                'n' -> parseLiteral("null", JsonValue.Null)
                '-', in '0'..'9' -> parseNumber()
                else -> fail("Unexpected character '$char' at offset $index")
            }
        }

        private fun parseObject(): JsonValue.Obj {
            enter()
            expect('{')
            val fields = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (peek() == '}') {
                index++
                leave()
                return JsonValue.Obj(fields)
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("Expected a string key at offset $index")
                val key = parseString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                fields[key] = parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    '}' -> {
                        index++
                        leave()
                        return JsonValue.Obj(fields)
                    }

                    else -> fail("Expected ',' or '}' at offset $index")
                }
            }
        }

        private fun parseArray(): JsonValue.Arr {
            enter()
            expect('[')
            val items = ArrayList<JsonValue>()
            skipWhitespace()
            if (peek() == ']') {
                index++
                leave()
                return JsonValue.Arr(items)
            }
            while (true) {
                skipWhitespace()
                items.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    ']' -> {
                        index++
                        leave()
                        return JsonValue.Arr(items)
                    }

                    else -> fail("Expected ',' or ']' at offset $index")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val builder = StringBuilder()
            while (true) {
                if (index >= text.length) fail("Unterminated string")
                when (val char = text[index]) {
                    '"' -> {
                        index++
                        return builder.toString()
                    }

                    '\\' -> {
                        index++
                        if (index >= text.length) fail("Unterminated escape")
                        when (val escape = text[index]) {
                            '"' -> builder.append('"')
                            '\\' -> builder.append('\\')
                            '/' -> builder.append('/')
                            'b' -> builder.append('\b')
                            'f' -> builder.append('\u000C')
                            'n' -> builder.append('\n')
                            'r' -> builder.append('\r')
                            't' -> builder.append('\t')
                            'u' -> {
                                if (index + 4 >= text.length) fail("Truncated \\u escape")
                                val hex = text.substring(index + 1, index + 5)
                                val code = hex.toIntOrNull(16) ?: fail("Invalid \\u escape '$hex'")
                                builder.append(code.toChar())
                                index += 4
                            }

                            else -> fail("Invalid escape '\\$escape'")
                        }
                        index++
                    }

                    else -> {
                        if (char < ' ') fail("Unescaped control character in string")
                        builder.append(char)
                        index++
                    }
                }
            }
        }

        private fun parseNumber(): JsonValue.Num {
            val start = index
            if (peek() == '-') index++
            if (peek() == '0') {
                index++
            } else if (peek() in '1'..'9') {
                while (peek() in '0'..'9') index++
            } else {
                fail("Invalid number at offset $start")
            }
            if (peek() == '.') {
                index++
                if (peek() !in '0'..'9') fail("Invalid fraction at offset $index")
                while (peek() in '0'..'9') index++
            }
            if (peek() == 'e' || peek() == 'E') {
                index++
                if (peek() == '+' || peek() == '-') index++
                if (peek() !in '0'..'9') fail("Invalid exponent at offset $index")
                while (peek() in '0'..'9') index++
            }
            return JsonValue.Num(text.substring(start, index))
        }

        private fun parseLiteral(literal: String, value: JsonValue): JsonValue {
            if (!text.startsWith(literal, index)) fail("Invalid literal at offset $index")
            index += literal.length
            return value
        }

        private fun enter() {
            if (++depth > MAX_DEPTH) fail("JSON nested deeper than $MAX_DEPTH levels")
        }

        private fun leave() {
            depth--
        }

        private fun skipWhitespace() {
            while (index < text.length && text[index].let { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) {
                index++
            }
        }

        private fun peek(): Char = if (index < text.length) text[index] else '\u0000'

        private fun expect(char: Char) {
            if (peek() != char) fail("Expected '$char' at offset $index")
            index++
        }

        private fun fail(message: String): Nothing = throw JsonException(message)
    }

    private const val MAX_DEPTH = 64
}
