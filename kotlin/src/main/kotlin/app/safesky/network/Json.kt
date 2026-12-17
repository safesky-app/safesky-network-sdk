package app.safesky.network

/**
 * A small JSON reader and writer: the Java standard library has none, and the library has no dependency.
 *
 * The reader gives `Map<String, Any?>` (insertion order kept), `List<Any?>`, `String`, `Boolean`, `null`,
 * `Long` for integers and `Double` for numbers with a fraction or an exponent. The writer is compact (no
 * spaces) and writes ASCII only, as Python's `json.dumps(..., separators=(",", ":"))` does.
 */
internal object Json {

    fun parse(text: String): Any? = Parser(text).document()

    fun write(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    /** An integral double as a Long (written without a decimal part), any other value unchanged. */
    fun integral(value: Double?): Any? {
        if (value == null) return null
        if (value.isFinite() && value == Math.floor(value) && Math.abs(value) < 9.0e18) return value.toLong()
        return value
    }

    /**
     * A double as Python's `repr` writes it: the shortest digits that read back as the same value, a decimal
     * part always (`50.0`), and the exponent form below 1e-4 or from 1e16 (`1e-05`, `1.5e+16`).
     */
    fun formatDouble(d: Double): String {
        require(d.isFinite()) { "not a finite number: $d" }
        if (d == 0.0) return if (1.0 / d < 0) "-0.0" else "0.0"
        val s = java.lang.Double.toString(Math.abs(d))
        val e = s.indexOf('E')
        val mantissa = if (e >= 0) s.substring(0, e) else s
        val exponent = if (e >= 0) s.substring(e + 1).toInt() else 0
        val dot = mantissa.indexOf('.')
        val whole = if (dot >= 0) mantissa.substring(0, dot) else mantissa
        val fraction = if (dot >= 0) mantissa.substring(dot + 1) else ""
        var digits = whole + fraction
        var point = whole.length + exponent // the decimal point comes after this many digits
        val lead = digits.indexOfFirst { it != '0' }
        digits = digits.substring(lead).trimEnd('0')
        point -= lead
        val scientific = point - 1
        val body = when {
            scientific < -4 || scientific >= 16 -> {
                val m = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
                val sign = if (scientific < 0) "-" else "+"
                m + "e" + sign + Math.abs(scientific).toString().padStart(2, '0')
            }
            point <= 0 -> "0." + "0".repeat(-point) + digits
            point >= digits.length -> digits + "0".repeat(point - digits.length) + ".0"
            else -> digits.substring(0, point) + "." + digits.substring(point)
        }
        return if (d < 0) "-$body" else body
    }

    private fun write(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> string(out, value)
            is Boolean -> out.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> out.append(value.toString())
            is Double -> out.append(formatDouble(value))
            is Float -> out.append(formatDouble(value.toDouble()))
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for (entry in value.entries) {
                    if (!first) out.append(',')
                    first = false
                    string(out, entry.key.toString())
                    out.append(':')
                    write(out, entry.value)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    write(out, item)
                }
                out.append(']')
            }
            is Array<*> -> write(out, value.asList())
            else -> throw IllegalArgumentException("cannot write ${value.javaClass.name} as JSON")
        }
    }

    private const val HEX = "0123456789abcdef"

    private fun string(out: StringBuilder, s: String) {
        out.append('"')
        for (c in s) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000c' -> out.append("\\f")
                else -> if (c.code < 0x20 || c.code > 0x7e) {
                    val code = c.code
                    out.append("\\u")
                        .append(HEX[(code shr 12) and 0xf]).append(HEX[(code shr 8) and 0xf])
                        .append(HEX[(code shr 4) and 0xf]).append(HEX[code and 0xf])
                } else {
                    out.append(c)
                }
            }
        }
        out.append('"')
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun document(): Any? {
            val value = value()
            space()
            if (i != s.length) fail("unexpected text after the value")
            return value
        }

        private fun fail(what: String): Nothing = throw IllegalArgumentException("invalid JSON at $i: $what")

        private fun space() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        private fun value(): Any? {
            space()
            if (i >= s.length) fail("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> array()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c in '0'..'9') number() else fail("unexpected '$c'")
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            if (!s.startsWith(word, i)) fail("expected $word")
            i += word.length
            return result
        }

        private fun obj(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            i++
            space()
            if (i < s.length && s[i] == '}') { i++; return map }
            while (true) {
                space()
                if (i >= s.length || s[i] != '"') fail("expected a key")
                val key = string()
                space()
                if (i >= s.length || s[i] != ':') fail("expected ':'")
                i++
                map[key] = value()
                space()
                if (i >= s.length) fail("unexpected end")
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return map
                    else -> { i--; fail("expected ',' or '}'") }
                }
            }
        }

        private fun array(): List<Any?> {
            val list = ArrayList<Any?>()
            i++
            space()
            if (i < s.length && s[i] == ']') { i++; return list }
            while (true) {
                list.add(value())
                space()
                if (i >= s.length) fail("unexpected end")
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return list
                    else -> { i--; fail("expected ',' or ']'") }
                }
            }
        }

        private fun string(): String {
            val out = StringBuilder()
            i++ // opening quote
            while (true) {
                if (i >= s.length) fail("unterminated string")
                val c = s[i++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> {
                        if (i >= s.length) fail("unterminated escape")
                        when (val e = s[i++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000c')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail("short unicode escape")
                                val code = s.substring(i, i + 4).toIntOrNull(16) ?: fail("bad unicode escape")
                                out.append(code.toChar())
                                i += 4
                            }
                            else -> fail("bad escape '\\$e'")
                        }
                    }
                    c.code < 0x20 -> fail("control character in a string")
                    else -> out.append(c)
                }
            }
        }

        private fun number(): Any {
            val start = i
            if (s[i] == '-') i++
            var decimal = false
            while (i < s.length) {
                val c = s[i]
                if (c in '0'..'9') {
                    i++
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    decimal = true
                    i++
                } else {
                    break
                }
            }
            val text = s.substring(start, i)
            if (text == "-" || text.isEmpty()) fail("bad number")
            return try {
                if (decimal) text.toDouble() else text.toLongOrNull() ?: text.toDouble()
            } catch (e: NumberFormatException) {
                fail("bad number '$text'")
            }
        }
    }
}
