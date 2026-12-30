package org.opencardboardlink

import java.io.IOException

/**
 * Reads JSON without Android dependencies: objects become [Map], arrays [List] and numbers [Double]. For files from
 * outside, so whatever is wrong with one ends in an [IOException].
 */
class Json private constructor(private val text: String) {
    private var at = 0

    private fun fail(): Nothing = throw IOException("damaged JSON at $at")

    private fun space() { while (at < text.length && text[at] in " \t\r\n") at++ }

    private fun next(): Char { space(); return text.getOrNull(at) ?: fail() }

    private fun take(c: Char) { if (next() != c) fail(); at++ }

    private fun word(word: String, value: Any?): Any? { if (!text.startsWith(word, at)) fail(); at += word.length; return value }

    private fun value(depth: Int): Any? {
        if (depth > DEEPEST) fail()
        return when (next()) {
            '{' -> {
                val map = LinkedHashMap<String, Any?>()
                at++
                if (next() == '}') { at++; return map }
                while (true) {
                    if (next() != '"') fail()
                    val key = string()
                    take(':')
                    map[key] = value(depth + 1)
                    if (next() == ',') at++ else { take('}'); return map }
                }
                @Suppress("UNREACHABLE_CODE") map
            }
            '[' -> {
                val list = ArrayList<Any?>()
                at++
                if (next() == ']') { at++; return list }
                while (true) {
                    list.add(value(depth + 1))
                    if (next() == ',') at++ else { take(']'); return list }
                }
                @Suppress("UNREACHABLE_CODE") list
            }
            '"' -> string()
            't' -> word("true", true)
            'f' -> word("false", false)
            'n' -> word("null", null)
            else -> {
                val from = at
                while (at < text.length && text[at] in "+-.eE0123456789") at++
                text.substring(from, at).toDoubleOrNull() ?: fail()
            }
        }
    }

    private fun string(): String {
        at++
        val out = StringBuilder()
        while (true) {
            val c = text.getOrNull(at++) ?: fail()
            if (c == '"') return out.toString()
            if (c != '\\') { out.append(c); continue }
            when (val e = text.getOrNull(at++) ?: fail()) {
                'n' -> out.append('\n')
                't' -> out.append('\t')
                'r' -> out.append('\r')
                'b' -> out.append('\b')
                'f' -> out.append('\u000c')
                'u' -> {
                    if (at + 4 > text.length) fail()
                    out.append((text.substring(at, at + 4).toIntOrNull(16) ?: fail()).toChar())
                    at += 4
                }
                '"', '\\', '/' -> out.append(e)
                else -> fail()
            }
        }
    }

    companion object {
        private const val DEEPEST = 64

        fun parse(text: String): Any? {
            val json = Json(text.removePrefix("\uFEFF"))
            val value = json.value(0)
            json.space()
            if (json.at != text.removePrefix("\uFEFF").length) json.fail()
            return value
        }

        fun parseObject(text: String): Map<*, *> = parse(text) as? Map<*, *> ?: throw IOException("not a JSON object")
    }
}

/** What an object holds, or null if it is missing or something else. */
fun Map<*, *>.obj(key: String) = this[key] as? Map<*, *>
fun Map<*, *>.list(key: String) = this[key] as? List<*> ?: emptyList<Any?>()
fun Map<*, *>.objects(key: String) = list(key).map { it as? Map<*, *> ?: throw IOException("damaged $key") }
fun Map<*, *>.text(key: String) = this[key] as? String
fun Map<*, *>.number(key: String) = (this[key] as? Double)?.takeIf { !it.isNaN() && !it.isInfinite() }
fun Map<*, *>.int(key: String) = number(key)?.takeIf { it in -2e9..2e9 }?.toInt()
/** An array of exactly [size] numbers, or null. */
fun Map<*, *>.floats(key: String, size: Int): FloatArray? = (this[key] as? List<*>)?.takeIf { it.size == size }?.let { all ->
    FloatArray(size) { (all[it] as? Double ?: return null).toFloat().also { v -> if (v.isNaN() || v.isInfinite()) return null } }
}
