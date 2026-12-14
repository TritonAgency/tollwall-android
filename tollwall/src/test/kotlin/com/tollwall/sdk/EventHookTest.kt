package com.tollwall.sdk

import com.tollwall.sdk.internal.EventHub
import com.tollwall.sdk.internal.Log
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EventHookTest {

    private fun harnessTest(block: suspend Harness.(TestScope) -> Unit) = runTest {
        val harness = Harness(testScheduler)
        harness.block(this)
    }

    private fun Harness.record(): MutableList<TollwallEvent> {
        val received = ArrayList<TollwallEvent>()
        hub.add { received.add(it) }
        return received
    }

    @Test
    fun listenerReceivesTheSameEventsAsTheServer() = harnessTest { scope ->
        val received = record()
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        session.purchase("pro_lifetime")
        scope.advanceUntilIdle()
        session.confirmTestPurchase(simulate = true)
        scope.advanceUntilIdle()

        assertEquals(
            listOf("placement_registered", "paywall_open", "purchase_start", "entitlements_changed", "purchase_complete", "paywall_close"),
            received.map { it.name },
        )
        assertEquals(http.eventNames(), received.map { it.name }.filter { it != "entitlements_changed" })

        val open = received.first { it.name == "paywall_open" }.properties
        assertEquals("add_server", open["placement"])
        assertEquals("pw_nolh65ijvofabsno6wij", open["paywall_id"])
        assertEquals("var_a", open["variant_id"])
        assertEquals("test", open["environment"])
        assertFalse("product_identifier" in open)
        assertFalse("entitlements" in open)

        val complete = received.first { it.name == "purchase_complete" }.properties
        assertEquals("pro_lifetime", complete["product_identifier"])
        assertEquals("pro", complete["entitlements"])
        assertEquals("pro", received.first { it.name == "entitlements_changed" }.properties["entitlements"])

        // Flat values only, never the customer id or the placement params.
        for (event in received) {
            for ((key, value) in event.properties) {
                assertTrue(key, value is String || value is Number || value is Boolean)
                assertFalse(key, key == "app_user_id" || key == "params" || key == "user")
            }
        }
    }

    @Test
    fun throwingListenerIsIgnored() = harnessTest { scope ->
        hub.add { throw IllegalStateException("boom") }
        val received = record()
        val core = core()
        scope.advanceUntilIdle()
        register(core, "add_server", mapOf("server_count" to 1))
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
        assertEquals(listOf("placement_registered"), received.map { it.name })
    }

    @Test
    fun cancelStopsTheListener() = harnessTest { scope ->
        val received = ArrayList<String>()
        val subscription = hub.add { received.add(it.name) }
        val core = core()
        scope.advanceUntilIdle()
        register(core, "add_server", mapOf("server_count" to 1))
        scope.advanceUntilIdle()
        subscription.cancel()
        subscription.cancel() // twice is harmless
        register(core, "add_server", mapOf("server_count" to 1))
        scope.advanceUntilIdle()
        assertEquals(listOf("placement_registered"), received)
        assertTrue(hub.isEmpty)
    }

    @Test
    fun entitlementsChangedFiresOnChangeOnly() = harnessTest { scope ->
        val received = record()
        val core = core()
        scope.advanceUntilIdle() // first load: free, no event
        core.refreshCustomerSoon()
        scope.advanceUntilIdle() // same set again: no event
        assertTrue(received.isEmpty())

        http.customerBody = http.pro
        core.refreshCustomerSoon()
        scope.advanceUntilIdle()
        assertEquals(listOf("entitlements_changed"), received.map { it.name })
        assertEquals(mapOf("environment" to "test", "entitlements" to "pro"), received.single().properties)

        // A restart loads the cache: not a change.
        received.clear()
        val restarted = core()
        scope.advanceUntilIdle()
        assertTrue(received.isEmpty())

        http.customerBody = http.free
        restarted.refreshCustomerSoon()
        scope.advanceUntilIdle()
        assertEquals(listOf("entitlements_changed"), received.map { it.name })
        assertEquals("", received.single().properties["entitlements"])
        assertNull(received.single().properties["placement"])
    }

    @Test
    fun entitlementsChangedFiresOnUserSwitch() = harnessTest { scope ->
        val received = record()
        val core = core()
        scope.advanceUntilIdle() // first load: free, no event

        // Signing in to a customer with access is a change.
        http.customerBody = http.pro
        core.identify("user_b", emptyMap())
        scope.advanceUntilIdle()
        assertEquals(listOf("entitlements_changed"), received.map { it.name })
        assertEquals("pro", received.single().properties["entitlements"])

        // Another customer with the same access: no event.
        received.clear()
        core.identify("user_c", emptyMap())
        scope.advanceUntilIdle()
        assertTrue(received.isEmpty())

        // Signing out to a fresh anonymous customer without access is a change.
        http.customerBody = http.free
        core.reset()
        scope.advanceUntilIdle()
        assertEquals(listOf("entitlements_changed"), received.map { it.name })
        assertEquals("", received.single().properties["entitlements"])
    }

    @Test
    fun restoreCarriesTheEntitlements() = harnessTest { scope ->
        val received = record()
        val core = core()
        scope.advanceUntilIdle()
        http.customerBody = http.pro
        core.restore()
        scope.advanceUntilIdle()
        assertEquals(listOf("entitlements_changed", "restore"), received.map { it.name })
        assertEquals("pro", received.last().properties["entitlements"])
    }

    @Test
    fun environmentComesFromTheKey() {
        assertEquals("test", EventHub.environment("tw_pk_test_abc"))
        assertEquals("live", EventHub.environment("tw_pk_live_abc"))
        assertNull(EventHub.environment("something_else"))
    }

    @Test
    fun hubDispatchesInOrderAndSkipsFailures() {
        val hub = EventHub()
        val calls = ArrayList<String>()
        hub.add { calls.add("a:${it.name}") }
        hub.add { throw RuntimeException("boom") }
        hub.add { calls.add("c:${it.name}") }
        hub.dispatch(TollwallEvent("paywall_open", emptyMap()), Log.NONE)
        assertEquals(listOf("a:paywall_open", "c:paywall_open"), calls)
    }

    @Test
    fun clarityAdapterSetsTagsThenSendsTheEvent() {
        val calls = ArrayList<String>()
        val adapter = ClarityAdapter(
            sendCustomEvent = { calls.add("event:$it") },
            setCustomTag = { key, value -> calls.add("tag:$key=$value") },
        )
        adapter.onEvent(
            TollwallEvent(
                "purchase_complete",
                linkedMapOf("placement" to "add_server", "product_identifier" to "x".repeat(300), "count" to 2.0, "gated" to true),
            ),
        )
        assertEquals(
            listOf(
                "tag:tollwall_placement=add_server",
                "tag:tollwall_product_identifier=" + "x".repeat(255),
                "tag:tollwall_count=2",
                "tag:tollwall_gated=true",
                "event:tollwall_purchase_complete",
            ),
            calls,
        )
    }
}
