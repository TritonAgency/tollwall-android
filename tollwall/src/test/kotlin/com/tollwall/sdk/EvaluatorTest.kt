package com.tollwall.sdk

import com.tollwall.sdk.internal.Evaluator
import com.tollwall.sdk.internal.JsonUtil
import com.tollwall.sdk.internal.Outcome
import com.tollwall.sdk.internal.list
import com.tollwall.sdk.internal.obj
import com.tollwall.sdk.internal.string
import com.tollwall.sdk.internal.strings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Kotlin evaluator against the shared, language-neutral placement fixtures. */
class EvaluatorTest {

    @Test
    fun sharedFixtures() {
        val fixtures = JsonUtil.parseObject(TestFiles.read("fixtures/placements.json"))!!
        val cases = fixtures.list("cases")
        assertEquals(72, cases.size)
        val failures = ArrayList<String>()
        for (raw in cases) {
            @Suppress("UNCHECKED_CAST")
            val case = raw as Map<String, Any?>
            val expected = case.obj("expected")!!
            val actual = Evaluator.evaluate(
                placement = case.obj("placement"),
                activeEntitlements = case.strings("active_entitlements"),
                params = case.obj("params") ?: emptyMap(),
                user = case.obj("user") ?: emptyMap(),
                device = case.obj("device") ?: emptyMap(),
                appUserId = case.string("app_user_id")!!,
            )
            val got = listOf(actual.outcome.name.lowercase(), actual.ruleId, actual.variantId, actual.paywallId)
            val want = listOf(expected.string("outcome"), expected.string("rule_id"), expected.string("variant_id"), expected.string("paywall_id"))
            if (got != want) failures.add("${case.string("name")}: expected $want, got $got")
            val bucket = expected["bucket"] as? Double
            if (bucket != null && actual.ruleId != null) {
                val computed = Evaluator.bucketFor(case.string("app_user_id")!!, actual.ruleId!!)
                if (computed != bucket.toInt()) failures.add("${case.string("name")}: bucket $computed, expected ${bucket.toInt()}")
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun appValuesAreNormalizedBeforeEvaluation() {
        val placement = JsonUtil.parseObject(
            """{"name":"add_server","rules":[{"id":"rule_x","conditions":{"all":[{"attr":"params.server_count","op":"gte","value":2}]},
               "skip_if_entitled":["pro"],"variants":[{"id":"var_a","weight":100,"paywall_id":"pw_1"}]}]}""",
        )
        fun outcome(count: Any?, entitlements: List<String> = emptyList()) = Evaluator.evaluate(
            placement, entitlements, JsonUtil.normalizeMap(mapOf("server_count" to count)), emptyMap(), emptyMap(), "u_1",
        ).outcome
        assertEquals(Outcome.PAYWALL, outcome(2))
        assertEquals(Outcome.PAYWALL, outcome(3L))
        assertEquals(Outcome.PAYWALL, outcome(2.0f))
        assertEquals(Outcome.ALLOW, outcome(1))
        assertEquals(Outcome.ALLOW, outcome("2"))
        assertEquals(Outcome.ALLOW, outcome(null))
        assertEquals(Outcome.ALLOW, outcome(5, listOf("pro")))
    }

    @Test
    fun bucketIsBigEndianUint32Mod100() {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest("a:b".toByteArray())
        val expected = (java.math.BigInteger(1, digest.copyOfRange(0, 4)).mod(java.math.BigInteger.valueOf(100))).toInt()
        assertEquals(expected, Evaluator.bucketFor("a", "b"))
        assertTrue(Evaluator.bucketFor("user_29", "rule_partial") == 59)
    }
}
