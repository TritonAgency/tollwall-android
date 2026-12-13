package com.tollwall.sdk.internal

import java.security.MessageDigest

internal enum class Outcome { ALLOW, HOLDOUT, PAYWALL }

internal data class Evaluation(
    val outcome: Outcome,
    val ruleId: String?,
    val variantId: String?,
    val paywallId: String?,
)

/**
 * Placement evaluation, identical in every TollWall SDK (system spec section 4) and checked
 * against the shared fixtures. Pure: plain values in, a decision out.
 *
 * Values are the plain model of [JsonUtil]: numbers are `Double`, objects are `Map`, lists are
 * `List`, and `null` means missing.
 */
internal object Evaluator {

    private val ALLOW = Evaluation(Outcome.ALLOW, null, null, null)

    fun evaluate(
        placement: Map<String, Any?>?,
        activeEntitlements: Collection<String>,
        params: Map<String, Any?>,
        user: Map<String, Any?>,
        device: Map<String, Any?>,
        appUserId: String,
    ): Evaluation {
        if (placement == null || placement["paused"] == true) return ALLOW
        val scope = mapOf<String, Any?>("params" to params, "user" to user, "device" to device)
        val active = activeEntitlements.toSet()
        for (rawRule in placement.list("rules")) {
            @Suppress("UNCHECKED_CAST")
            val rule = rawRule as? Map<String, Any?> ?: continue
            if (rule["paused"] == true) continue
            if (rule.list("skip_if_entitled").any { it is String && it in active }) continue
            if (!matchConditions(rule["conditions"], scope)) continue
            // The first matching rule wins, whatever its variants say.
            val ruleId = rule["id"] as? String ?: "undefined"
            val bucket = bucketFor(appUserId, ruleId)
            var cumulative = 0.0
            for (rawVariant in rule.list("variants")) {
                @Suppress("UNCHECKED_CAST")
                val variant = rawVariant as? Map<String, Any?> ?: continue
                cumulative += weightOf(variant["weight"])
                if (bucket < cumulative) {
                    val variantId = variant["id"] as? String
                    val paywallId = variant["paywall_id"] as? String
                        ?: return Evaluation(Outcome.HOLDOUT, ruleId, variantId, null)
                    return Evaluation(Outcome.PAYWALL, ruleId, variantId, paywallId)
                }
            }
            return Evaluation(Outcome.ALLOW, ruleId, null, null) // weights short of 100, or no variants
        }
        return ALLOW
    }

    /** First 4 bytes of SHA-256("<app_user_id>:<rule_id>") as a big-endian uint32, mod 100. */
    fun bucketFor(appUserId: String, ruleId: String): Int {
        val digest = MessageDigest.getInstance("SHA-256").digest("$appUserId:$ruleId".toByteArray(Charsets.UTF_8))
        val value = ((digest[0].toLong() and 0xff) shl 24) or
            ((digest[1].toLong() and 0xff) shl 16) or
            ((digest[2].toLong() and 0xff) shl 8) or
            (digest[3].toLong() and 0xff)
        return (value % 100).toInt()
    }

    private fun weightOf(raw: Any?): Double = when (raw) {
        is Double -> if (raw.isNaN()) 0.0 else raw
        is String -> raw.trim().toDoubleOrNull() ?: 0.0
        is Boolean -> if (raw) 1.0 else 0.0
        else -> 0.0
    }

    /** Dotted path into { params, user, device }. `null` means missing. */
    fun resolveAttr(scope: Map<String, Any?>, path: String): Any? {
        var current: Any? = scope
        for (segment in path.split('.')) {
            val map = current as? Map<*, *> ?: return null
            if (!map.containsKey(segment)) return null
            current = map[segment]
        }
        return current
    }

    /** Strict: same JSON type and same value. "2" never equals 2. */
    private fun eq(a: Any?, b: Any?): Boolean = when {
        a is String && b is String -> a == b
        a is Double && b is Double -> a.toDouble() == b.toDouble()
        a is Boolean && b is Boolean -> a == b
        else -> false
    }

    private fun compare(a: Any?, b: Any?): Int? = when {
        a is Double && b is Double -> {
            val x: Double = a
            val y: Double = b
            if (x < y) -1 else if (x > y) 1 else 0
        }
        // String.compareTo orders by UTF-16 code unit, as the spec requires.
        a is String && b is String -> a.compareTo(b).let { if (it < 0) -1 else if (it > 0) 1 else 0 }
        else -> null
    }

    fun matchCondition(rawCondition: Any?, scope: Map<String, Any?>): Boolean {
        @Suppress("UNCHECKED_CAST")
        val condition = rawCondition as? Map<String, Any?> ?: return false
        val attr = condition["attr"] as? String ?: return false
        val actual = resolveAttr(scope, attr)
        val missing = actual == null
        val value = condition["value"]
        return when (condition["op"]) {
            "exists" -> if (value == false) missing else !missing
            "neq" -> missing || !eq(actual, value)
            "eq" -> !missing && eq(actual, value)
            "gt", "gte", "lt", "lte" -> {
                if (missing) return false
                val c = compare(actual, value) ?: return false
                when (condition["op"]) {
                    "gt" -> c > 0
                    "gte" -> c >= 0
                    "lt" -> c < 0
                    else -> c <= 0
                }
            }
            "in" -> !missing && value is List<*> && value.any { eq(actual, it) }
            "contains" -> when {
                missing -> false
                actual is String -> value is String && actual.contains(value)
                actual is List<*> -> actual.any { eq(it, value) }
                else -> false
            }
            else -> false // an unknown operator never matches
        }
    }

    fun matchConditions(rawConditions: Any?, scope: Map<String, Any?>): Boolean {
        @Suppress("UNCHECKED_CAST")
        val conditions = rawConditions as? Map<String, Any?> ?: return true
        val all = conditions["all"] as? List<*> ?: emptyList<Any?>()
        val any = conditions["any"] as? List<*> ?: emptyList<Any?>()
        if (!all.all { matchCondition(it, scope) }) return false
        if (any.isNotEmpty() && any.none { matchCondition(it, scope) }) return false
        return true
    }
}
