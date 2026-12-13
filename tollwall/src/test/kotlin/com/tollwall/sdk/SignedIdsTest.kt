package com.tollwall.sdk

import com.tollwall.sdk.internal.PurchaseState
import com.tollwall.sdk.internal.list
import com.tollwall.sdk.internal.string
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Signed user ids, manage sessions, event caps: the 0.2.0 contract, against the scripted API. */
@OptIn(ExperimentalCoroutinesApi::class)
class SignedIdsTest {

    private fun harnessTest(block: suspend Harness.(TestScope) -> Unit) = runTest {
        val harness = Harness(testScheduler)
        harness.block(this)
    }

    private val header = "X-Tollwall-User-Signature"
    private val signed = "\"environment\":\"test\",\"signed_user_ids_required\":true"

    // ------------------------------------------------------------ manage sessions

    @Test
    fun manageUrlForAnAnonymousCustomer() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        assertEquals("https://pay.tollwall.com/manage/ms_abc", core.manageSubscriptionsUrl())
        val request = http.requests.last()
        assertEquals("POST", request.method)
        assertTrue(request.url.contains("/v1/sdk/customers/%24tw_anon%3A"))
        assertTrue(request.url.endsWith("/manage-session"))
        assertNull(request.headers[header])
    }

    @Test
    fun manageUrlNeedsASignatureForASignedInCustomer() = harnessTest { scope ->
        val core = core(userId = "user_1")
        scope.advanceUntilIdle()
        try {
            core.manageSubscriptionsUrl()
            fail("expected a TollwallUserSignatureException")
        } catch (e: TollwallUserSignatureException) {
            assertEquals("user_signature_required", e.code)
            assertTrue(e.isMissing)
            assertTrue(e.message!!.contains("your server"))
        }

        http.signatures = mapOf("user_1" to "abc123")
        core.identify("user_1", emptyMap(), "abc123")
        scope.advanceUntilIdle()
        assertEquals("https://pay.tollwall.com/manage/ms_abc", core.manageSubscriptionsUrl())
        assertEquals("abc123", http.requests.last().headers[header])
    }

    @Test
    fun manageUrlFailsCleanlyOffline() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        http.offline = true
        try {
            core.manageSubscriptionsUrl()
            fail("expected a TollwallException")
        } catch (e: TollwallException) {
            assertEquals("network", e.code)
        }
    }

    // ------------------------------------------------------------ signatures

    @Test
    fun signatureFromIdentifyIsSentWithEveryRequestForThatCustomer() = harnessTest { scope ->
        http.signatures = mapOf("user_1" to "sig_1")
        val core = core()
        scope.advanceUntilIdle()
        assertTrue("anonymous requests carry no signature", http.requests.none { it.headers.containsKey(header) })
        val before = http.requests.size

        core.identify("user_1", emptyMap(), "sig_1")
        scope.advanceUntilIdle()
        core.customerInfo(forceRefresh = true)
        core.restore()
        val session = scope.openPaywall(core)
        session.purchase("pro_yearly")
        scope.advanceUntilIdle()
        session.confirmTestPurchase(simulate = true)
        scope.advanceUntilIdle()

        val after = http.requests.drop(before).filterNot { it.url.endsWith("/config") }
        val paths = after.map { it.url.substringAfter("/v1/sdk") }.toSet()
        for (expected in listOf("/identify", "/customers/user_1", "/restore", "/checkout", "/purchases/test", "/events")) {
            assertTrue("$expected was called", expected in paths)
        }
        for (request in after) assertEquals(request.url, "sig_1", request.headers[header])
        assertEquals(1, featureRuns)

        // It survives a restart, and a sign-out forgets it.
        val restarted = core(userId = "user_1")
        scope.advanceUntilIdle()
        restarted.customerInfo(forceRefresh = true)
        assertEquals("sig_1", http.requests.last().headers[header])
        restarted.reset()
        scope.advanceUntilIdle()
        assertNull(http.requests.last { it.url.contains("/customers/") }.headers[header])
    }

    @Test
    fun providerSuppliesTheSignatureOnce() = harnessTest { scope ->
        http.signatures = mapOf("user_1" to "from_server")
        http.requireSignatures = true
        var asked = 0
        val core = core(
            userId = "user_1",
            options = TollwallOptions(userSignatureProvider = { id -> asked++; if (id == "user_1") "from_server" else null }),
        )
        scope.advanceUntilIdle()
        core.customerInfo(forceRefresh = true)
        assertEquals(1, asked)
        assertEquals("from_server", http.requests.last().headers[header])
        assertEquals("user_1", core.userId())
        assertNotNull(flow.value)
    }

    @Test
    fun anonymousCustomersNeverAskTheProvider() = harnessTest { scope ->
        var asked = 0
        val core = core(options = TollwallOptions(userSignatureProvider = { asked++; "x" }))
        scope.advanceUntilIdle()
        core.customerInfo(forceRefresh = true)
        core.manageSubscriptionsUrl()
        assertEquals(0, asked)
        assertTrue(http.requests.none { it.headers.containsKey(header) })
    }

    @Test
    fun rejectedSignatureKeepsCachedEntitlements() = harnessTest { scope ->
        http.signatures = mapOf("user_1" to "good")
        http.customerBody = http.pro
        val core = core()
        scope.advanceUntilIdle()
        core.identify("user_1", emptyMap(), "good")
        scope.advanceUntilIdle()
        assertTrue("pro" in core.activeEntitlements())

        // The server rotates the signing secret: the stored signature is now wrong.
        http.signatures = mapOf("user_1" to "rotated")
        now += 10 * 60 * 1000L
        val info = core.customerInfo(forceRefresh = true) // falls back to the cache
        assertEquals(setOf("pro"), info.activeEntitlements)
        assertTrue("pro" in core.activeEntitlements())
        register(core, "add_server", mapOf("server_count" to 9))
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
        assertTrue(presented.isEmpty())
        try {
            core.restore()
            fail("expected a TollwallUserSignatureException")
        } catch (e: TollwallUserSignatureException) {
            assertEquals("invalid_user_signature", e.code)
            assertFalse(e.isMissing)
        }
        assertTrue("pro" in core.activeEntitlements())
    }

    @Test
    fun withoutACacheASignatureErrorIsTyped() = harnessTest { scope ->
        http.requireSignatures = true
        val core = core(userId = "user_1")
        scope.advanceUntilIdle()
        try {
            core.customerInfo(forceRefresh = false)
            fail("expected a TollwallUserSignatureException")
        } catch (e: TollwallUserSignatureException) {
            assertEquals("user_signature_required", e.code)
        }
        // The identify stays pending and goes through once a signature is there.
        http.signatures = mapOf("user_1" to "late")
        core.identify("user_1", emptyMap(), "late")
        scope.advanceUntilIdle()
        assertEquals("late", http.requests.last { it.url.endsWith("/identify") }.headers[header])
        assertNotNull(core.customerInfo(forceRefresh = false))
    }

    @Test
    fun requiredSignaturesWithoutOneUseTheCacheAndSendNothing() = harnessTest { scope ->
        http.configBody = http.configBody.replace("\"environment\":\"test\"", signed)
        http.requireSignatures = true
        http.signatures = mapOf("user_1" to "good")
        http.customerBody = http.pro
        val first = core()
        scope.advanceUntilIdle()
        first.identify("user_1", emptyMap(), "good")
        scope.advanceUntilIdle()
        assertTrue("pro" in first.activeEntitlements())

        // Next start: the app has no signature at hand. Simulate by dropping it from storage.
        val saved = store.read("identity.json")!!
        store.write("identity.json", saved.replace("\"user_signature\":\"good\"", "\"user_signature\":null"))
        now += 10 * 60 * 1000L
        val before = http.requests.count { it.url.contains("/customers/") || it.url.endsWith("/identify") }
        val restarted = core()
        scope.advanceUntilIdle()
        assertEquals("user_1", restarted.userId())
        assertTrue("pro" in restarted.activeEntitlements())
        register(restarted, "add_server", mapOf("server_count" to 9))
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
        assertEquals(before, http.requests.count { it.url.contains("/customers/") || it.url.endsWith("/identify") })
        assertEquals(setOf("pro"), restarted.customerInfo(forceRefresh = true).activeEntitlements)
    }

    @Test
    fun firstLaunchStillFailsOpenWhenSignaturesAreRequired() = harnessTest { scope ->
        http.offline = true
        http.requireSignatures = true
        val core = core(userId = "user_1")
        register(core, "add_server", mapOf("server_count" to 50))
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
    }

    @Test
    fun switchingCustomersDropsTheSignature() = harnessTest { scope ->
        http.signatures = mapOf("user_1" to "sig_1")
        val core = core()
        scope.advanceUntilIdle()
        core.identify("user_1", emptyMap(), "sig_1")
        scope.advanceUntilIdle()
        core.identify("user_2", emptyMap())
        scope.advanceUntilIdle()
        val second = http.requests.last { it.url.endsWith("/identify") }
        assertEquals("user_2", com.tollwall.sdk.internal.JsonUtil.parseObject(second.body)!!.string("app_user_id"))
        assertNull(second.headers[header])
    }

    // ------------------------------------------------------------ caps

    @Test
    fun droppedEventsAreNeverRetried() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        http.eventsStatus = 202
        repeat(3) { core.track("paywall_open", null, null) }
        scope.advanceUntilIdle()
        assertEquals(0, core.pendingEventCount())
        val calls = http.count("POST", "/events")
        http.eventsStatus = 200
        core.track("paywall_close", null, null)
        scope.advanceUntilIdle()
        assertEquals(calls + 1, http.count("POST", "/events"))
        assertEquals(1, http.acceptedEvents.last().list("events").size)
    }

    @Test
    fun oversizedParamsAreLeftOutAndBatchesStaySmall() = harnessTest { scope ->
        http.offline = true
        val core = core()
        scope.advanceUntilIdle()
        core.track("placement_registered", null, mapOf("placement" to "p", "params" to mapOf("blob" to "x".repeat(2_000))))
        core.track("placement_registered", null, mapOf("placement" to "q", "params" to mapOf("n" to 2.0)))
        scope.advanceUntilIdle()
        http.offline = false
        now += 60_000L
        core.track("paywall_open", null, null)
        scope.advanceUntilIdle()
        @Suppress("UNCHECKED_CAST")
        val sent = http.acceptedEvents.flatMap { it.list("events") } as List<Map<String, Any?>>
        assertEquals(3, sent.size)
        assertNull(sent[0]["params"])
        assertEquals(mapOf("n" to 2.0), sent[1]["params"])
        for (request in http.requests.filter { it.url.endsWith("/events") }) {
            assertTrue(request.body!!.toByteArray().size < 128 * 1024)
        }

        // The byte bound splits what the count bound would allow.
        val queue = com.tollwall.sdk.internal.EventQueue(com.tollwall.sdk.internal.MemoryStore(), { 0L })
        repeat(10) { queue.add("u", mapOf("name" to "e$it", "pad" to "y".repeat(900))) }
        assertEquals(10, queue.peek(50, 100_000)!!.entries.size)
        assertEquals(3, queue.peek(50, 3_000)!!.entries.size)
        assertEquals(1, queue.peek(50, 10)!!.entries.size)
    }

    @Test
    fun emptyCustomerAtTheCapMeansNoEntitlements() = harnessTest { scope ->
        http.customerBody = "{\"entitlements\":{},\"active_entitlements\":[],\"purchases\":[]}"
        val core = core()
        scope.advanceUntilIdle()
        val info = core.customerInfo(forceRefresh = false)
        assertEquals(core.userId(), info.appUserId)
        assertTrue(info.activeEntitlements.isEmpty())
        register(core, "add_server", mapOf("server_count" to 2))
        scope.advanceUntilIdle()
        assertEquals(1, presented.size)
        assertTrue(core.session(presented.single())!!.state.value is PurchaseState.Idle)
    }
}
