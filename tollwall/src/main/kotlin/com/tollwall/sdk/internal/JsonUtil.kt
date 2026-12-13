package com.tollwall.sdk.internal

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * JSON at the edges only. Everything inside the SDK works on plain Kotlin values:
 * `Map<String, Any?>`, `List<Any?>`, `String`, `Double`, `Boolean` and `null`.
 */
internal object JsonUtil {

    /** Parses a JSON document into plain Kotlin values. Throws on malformed input. */
    fun parse(text: String): Any? = toPlain(JSONTokener(text).nextValue())

    /** Parses a JSON object; returns null when the text is not a JSON object. */
    fun parseObject(text: String?): Map<String, Any?>? {
        if (text.isNullOrBlank()) return null
        return try {
            @Suppress("UNCHECKED_CAST")
            parse(text) as? Map<String, Any?>
        } catch (e: Exception) {
            null
        }
    }

    fun toPlain(value: Any?): Any? = when (value) {
        null -> null
        JSONObject.NULL -> null
        is JSONObject -> {
            val out = LinkedHashMap<String, Any?>()
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                out[key] = toPlain(value.opt(key))
            }
            out
        }
        is JSONArray -> List(value.length()) { toPlain(value.opt(it)) }
        is Boolean -> value
        is Number -> value.toDouble()
        is String -> value
        else -> value.toString()
    }

    /**
     * Normalizes values given by the app (placement params, attributes) to the same plain
     * model that parsed JSON uses, so the evaluator sees one representation.
     */
    fun normalize(value: Any?): Any? = when (value) {
        null -> null
        is Boolean -> value
        is Number -> value.toDouble().takeIf { !it.isNaN() && !it.isInfinite() }
        is CharSequence -> value.toString()
        is Char -> value.toString()
        is Enum<*> -> value.name
        is Map<*, *> -> {
            val out = LinkedHashMap<String, Any?>()
            for ((k, v) in value) if (k != null) out[k.toString()] = normalize(v)
            out
        }
        is Iterable<*> -> value.map { normalize(it) }
        is Array<*> -> value.map { normalize(it) }
        is IntArray -> value.map { it.toDouble() }
        is LongArray -> value.map { it.toDouble() }
        is DoubleArray -> value.map { it }
        is FloatArray -> value.map { it.toDouble() }
        is BooleanArray -> value.map { it }
        else -> value.toString()
    }

    fun normalizeMap(value: Map<String, Any?>?): Map<String, Any?> {
        if (value == null) return emptyMap()
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in value) out[k] = normalize(v)
        return out
    }

    /** Serializes plain Kotlin values to JSON text. */
    fun stringify(value: Any?): String = when (val json = toJson(value)) {
        is JSONObject -> json.toString()
        is JSONArray -> json.toString()
        JSONObject.NULL -> "null"
        is String -> JSONObject.quote(json)
        else -> json.toString()
    }

    /** [text] as a JSON (and JavaScript) string literal. */
    fun quote(text: String): String = JSONObject.quote(text)

    private fun toJson(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is Map<*, *> -> {
            val obj = JSONObject()
            for ((k, v) in value) if (k != null) obj.put(k.toString(), toJson(v))
            obj
        }
        is Iterable<*> -> {
            val arr = JSONArray()
            for (v in value) arr.put(toJson(v))
            arr
        }
        is Boolean -> value
        is Double -> if (value.isNaN() || value.isInfinite()) {
            JSONObject.NULL
        } else if (value == Math.floor(value) && Math.abs(value) < 9.007199254740992E15) {
            value.toLong() // 2.0 is written as 2
        } else {
            value
        }
        is Number -> value
        is String -> value
        else -> value.toString()
    }
}

/** ISO-8601 UTC timestamps as the API writes them (`2026-12-13T18:47:14.020Z`). */
internal object IsoTime {
    private fun format(pattern: String): SimpleDateFormat =
        SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }

    fun parse(text: String?): Long? {
        if (text.isNullOrEmpty()) return null
        val pattern = if (text.contains('.')) "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'" else "yyyy-MM-dd'T'HH:mm:ss'Z'"
        return try {
            format(pattern).parse(text)?.time
        } catch (e: Exception) {
            null
        }
    }

    fun format(millis: Long): String = format("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").format(Date(millis))
}

internal fun Map<String, Any?>.string(key: String): String? = this[key] as? String

internal fun Map<String, Any?>.bool(key: String): Boolean = this[key] == true

@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.obj(key: String): Map<String, Any?>? = this[key] as? Map<String, Any?>

internal fun Map<String, Any?>.list(key: String): List<Any?> = this[key] as? List<Any?> ?: emptyList()

internal fun Map<String, Any?>.strings(key: String): List<String> = list(key).filterIsInstance<String>()
