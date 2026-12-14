package com.tollwall.sdk

import com.tollwall.sdk.internal.Core
import com.tollwall.sdk.internal.HttpClient
import com.tollwall.sdk.internal.HttpRequest
import com.tollwall.sdk.internal.HttpResponse
import com.tollwall.sdk.internal.JsonUtil
import com.tollwall.sdk.internal.Log
import com.tollwall.sdk.internal.MemoryStore
import com.tollwall.sdk.internal.PaywallPresenter
import com.tollwall.sdk.internal.PaywallSession
import com.tollwall.sdk.internal.PurchaseState
import com.tollwall.sdk.internal.SessionError
import com.tollwall.sdk.internal.list
import com.tollwall.sdk.internal.string
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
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
import java.io.IOException
import java.net.URI

/** A scripted TollWall API. */
internal class FakeHttp : HttpClient {
    val free = TestFiles.read("live/customer_free.json")
    val pro = TestFiles.read("live/customer_pro.json")

    @Volatile var offline = false
    @Volatile var configBody = TestFiles.read("live/config.json")
    @Volatile var configEtag = "\"v1\""
    @Volatile var customerBody = free
    @Volatile var checkoutResponse = HttpResponse(200, emptyMap(), TestFiles.read("live/checkout_test.json"))

    /** Valid user signatures by customer id. A wrong signature is always refused. */
    @Volatile var signatures: Map<String, String> = emptyMap()

    /** The project setting "require signed user ids". */
    @Volatile var requireSignatures = false

    /** How the events route answers: 200, or 202 with dropped events (daily cap). */
    @Volatile var eventsStatus = 200

    /** When set, the customer becomes entitled after this many more customer reads. */
    @Volatile var proAfterReads = -1

    private val log = ArrayList<HttpRequest>()
    val requests: List<HttpRequest> get() = synchronized(log) { ArrayList(log) }

    fun count(method: String, pathPrefix: String): Int = requests.count { it.method == method && path(it).startsWith(pathPrefix) }
    fun bodies(pathPrefix: String): List<Map<String, Any?>> =
        requests.filter { path(it).startsWith(pathPrefix) }.mapNotNull { JsonUtil.parseObject(it.body) }

    /** Bodies of the event calls the server accepted. */
    val acceptedEvents = ArrayList<Map<String, Any?>>()
    fun eventNames(): List<String> = synchronized(log) { ArrayList(acceptedEvents) }
        .flatMap { it.list("events") }.map { (it as Map<*, *>)["name"] as String }

    private fun path(request: HttpRequest) = URI(request.url).rawPath.removePrefix("/v1/sdk")

    override fun execute(request: HttpRequest): HttpResponse {
        synchronized(log) { log.add(request) }
        if (offline) throw IOException("offline")
        if (request.headers["Authorization"] != "Bearer $KEY") return error(401, "unauthorized")
        val path = path(request)
        val body = JsonUtil.parseObject(request.body)
        val userId = body?.string("app_user_id")
            ?: Regex("^/customers/([^/]+)").find(path)?.let { java.net.URLDecoder.decode(it.groupValues[1], "UTF-8") }
        val named = userId != null && !userId.startsWith("\$tw_anon:")
        val signature = request.headers["X-Tollwall-User-Signature"]
        val trusted = !named || (signature != null && signature == signatures[userId])
        if (named && path != "/events") {
            if (signature != null && signature != signatures[userId]) return error(401, "invalid_user_signature")
            if (signature == null && requireSignatures) return error(401, "user_signature_required")
        }
        return when {
            path.endsWith("/manage-session") && request.method == "POST" ->
                if (trusted) {
                    HttpResponse(201, emptyMap(), "{\"url\":\"https://pay.tollwall.com/manage/ms_abc\",\"expires_at\":\"2026-12-13T21:00:00.000Z\"}")
                } else {
                    error(403, "user_signature_required")
                }
            path == "/config" ->
                if (request.headers["If-None-Match"] == configEtag) HttpResponse(304) else HttpResponse(200, mapOf("etag" to configEtag), configBody)
            path.startsWith("/customers/") && request.method == "GET" -> {
                if (proAfterReads == 0) customerBody = pro
                if (proAfterReads >= 0) proAfterReads--
                HttpResponse(200, emptyMap(), customerBody)
            }
            path.startsWith("/customers/") || path == "/identify" || path == "/restore" -> HttpResponse(200, emptyMap(), customerBody)
            path == "/checkout" -> checkoutResponse
            path == "/purchases/test" -> {
                if (body?.string("outcome") == "success") customerBody = pro
                HttpResponse(200, emptyMap(), customerBody)
            }
            path == "/events" -> {
                synchronized(log) { acceptedEvents.add(body ?: emptyMap()) }
                val count = body?.list("events")?.size ?: 0
                if (eventsStatus == 202) {
                    HttpResponse(202, emptyMap(), "{\"accepted\":0,\"dropped\":$count}")
                } else {
                    HttpResponse(200, emptyMap(), "{\"accepted\":$count}")
                }
            }
            else -> error(404, "not_found")
        }
    }

    fun error(status: Int, code: String) = HttpResponse(status, emptyMap(), "{\"error\":{\"code\":\"$code\",\"message\":\"$code\"}}")

    companion object {
        const val KEY = "tw_pk_test_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}

internal class RecordingListener : TollwallListener {
    val calls = ArrayList<String>()
    override fun onPaywallPresented(paywall: PaywallInfo) { calls.add("presented") }
    override fun onPaywallDismissed(paywall: PaywallInfo, result: PaywallResult) { calls.add("dismissed:$result") }
    override fun onPurchaseStarted(productIdentifier: String) { calls.add("started:$productIdentifier") }
    override fun onPurchaseCompleted(productIdentifier: String, customerInfo: CustomerInfo) { calls.add("completed:$productIdentifier") }
    override fun onPurchaseCanceled(productIdentifier: String) { calls.add("canceled:$productIdentifier") }
    override fun onPurchaseFailed(productIdentifier: String, error: TollwallException) { calls.add("failed:${error.code}") }
    override fun onRestoreCompleted(customerInfo: CustomerInfo) { calls.add("restored") }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class Harness(scheduler: TestCoroutineScheduler) {
    val dispatcher = StandardTestDispatcher(scheduler)
    val store = MemoryStore()
    val http = FakeHttp()
    var now = 1_800_000_000_000L
    val flow = MutableStateFlow<CustomerInfo?>(null)
    val listener = RecordingListener()
    val hub = com.tollwall.sdk.internal.EventHub()
    var featureRuns = 0
    val presented = ArrayList<String>()
    private var uuid = 0

    fun core(userId: String? = null, options: TollwallOptions = TollwallOptions(returnUrl = "myapp://tollwall")): Core =
        Core(
            apiKey = FakeHttp.KEY, options = options, store = store, http = http, clock = { now },
            io = dispatcher, main = dispatcher, deviceProvider = { mapOf("platform" to "android", "country" to "US") },
            clientHeaders = mapOf("X-Tollwall-Platform" to "android"), log = Log.NONE, requestedUserId = userId,
            infoFlow = flow, listenerProvider = { listener }, newUuid = { "00000000-0000-4000-8000-" + (++uuid).toString().padStart(12, '0') },
            eventHub = hub,
        ).also { it.start() }

    val presenter = PaywallPresenter { presented.add(it); true }

    fun register(core: Core, placement: String, params: Map<String, Any?>) {
        core.register(presenter, placement, params) { featureRuns++ }
    }

    /** Registers add_server over the free limit and returns the session of the paywall. */
    fun TestScope.openPaywall(core: Core): PaywallSession {
        register(core, "add_server", mapOf("server_count" to 2))
        advanceUntilIdle()
        val session = core.session(presented.last())!!
        session.attach()
        session.onPresented()
        return session
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CoreTest {

    private fun harnessTest(block: suspend Harness.(TestScope) -> Unit) = runTest {
        val harness = Harness(testScheduler)
        harness.block(this)
    }

    // ------------------------------------------------------------ cache, staleness, offline

    @Test
    fun failsOpenWhenThereIsNoConfigAndNoNetwork() = harnessTest { scope ->
        http.offline = true
        val core = core()
        register(core, "add_server", mapOf("server_count" to 50))
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
        assertTrue(presented.isEmpty())
    }

    @Test
    fun decidesFromTheDiskCacheWhenOffline() = harnessTest { scope ->
        core()
        scope.advanceUntilIdle()
        assertEquals(1, http.count("GET", "/config"))

        http.offline = true
        val restarted = core()
        register(restarted, "add_server", mapOf("server_count" to 1))
        register(restarted, "file_transfer", mapOf("size_bytes" to 5L * 1024 * 1024, "direction" to "upload"))
        scope.advanceUntilIdle()
        assertEquals(2, featureRuns)
        assertTrue(presented.isEmpty())

        register(restarted, "file_transfer", mapOf("size_bytes" to 5L * 1024 * 1024 + 1, "direction" to "download"))
        scope.advanceUntilIdle()
        assertEquals(2, featureRuns)
        assertEquals(1, presented.size)
    }

    @Test
    fun unknownPlacementIsAllowed() = harnessTest { scope ->
        val core = core()
        register(core, "does_not_exist", emptyMap())
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
    }

    @Test
    fun configIsRevalidatedWithItsEtag() = harnessTest { scope ->
        core()
        scope.advanceUntilIdle()
        now += 10 * 60 * 1000L
        val restarted = core()
        scope.advanceUntilIdle()
        val revalidation = http.requests.last { it.url.endsWith("/config") }
        assertEquals("\"v1\"", revalidation.headers["If-None-Match"])
        // A 304 keeps the cached config usable.
        register(restarted, "add_server", mapOf("server_count" to 2))
        scope.advanceUntilIdle()
        assertEquals(1, presented.size)

        // Fresh again: a new instance inside the staleness window does not ask at all.
        val before = http.count("GET", "/config")
        core()
        scope.advanceUntilIdle()
        assertEquals(before, http.count("GET", "/config"))
    }

    @Test
    fun changedConfigReplacesTheCache() = harnessTest { scope ->
        core()
        scope.advanceUntilIdle()
        http.configEtag = "\"v2\""
        http.configBody = http.configBody.replace("\"value\":2}", "\"value\":10}")
        now += 10 * 60 * 1000L
        val restarted = core()
        scope.advanceUntilIdle()
        register(restarted, "add_server", mapOf("server_count" to 2))
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
    }

    @Test
    fun customerInfoIsCachedForFiveMinutes() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        assertEquals(1, http.count("GET", "/customers/"))
        core.customerInfo(forceRefresh = false)
        assertEquals(1, http.count("GET", "/customers/"))
        now += 4 * 60 * 1000L
        core.customerInfo(forceRefresh = false)
        assertEquals(1, http.count("GET", "/customers/"))
        now += 61 * 1000L
        core.customerInfo(forceRefresh = false)
        assertEquals(2, http.count("GET", "/customers/"))
        core.customerInfo(forceRefresh = true)
        assertEquals(3, http.count("GET", "/customers/"))
    }

    @Test
    fun customerInfoFallsBackToTheCacheOrThrows() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        http.offline = true
        assertNotNull(core.customerInfo(forceRefresh = true))

        val other = Harness(scope.testScheduler)
        other.http.offline = true
        val offlineCore = other.core()
        try {
            offlineCore.customerInfo(forceRefresh = false)
            fail("expected a TollwallException")
        } catch (e: TollwallException) {
            assertEquals("network", e.code)
        }
    }

    @Test
    fun entitlementSurvivesOfflineUntilExpiryPlusGrace() = harnessTest { scope ->
        val expires = com.tollwall.sdk.internal.IsoTime.format(now + 60 * 60 * 1000L)
        http.customerBody = http.pro.replace("\"expires_at\":null", "\"expires_at\":\"$expires\"")
        core()
        scope.advanceUntilIdle()

        http.offline = true
        val restarted = core()
        scope.advanceUntilIdle()
        assertTrue("pro" in restarted.activeEntitlements())

        now += 2 * DAY // expired a day and 23 hours ago, inside the 3-day grace
        assertTrue("pro" in restarted.activeEntitlements())
        register(restarted, "add_server", mapOf("server_count" to 9))
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
        assertTrue(presented.isEmpty())

        now += 2 * DAY // past expiry + grace
        assertFalse("pro" in restarted.activeEntitlements())
        register(restarted, "add_server", mapOf("server_count" to 9))
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
        assertEquals(1, presented.size)
    }

    @Test
    fun serverAnswerEndsTheGrace() = harnessTest { scope ->
        val expires = com.tollwall.sdk.internal.IsoTime.format(now + 60 * 60 * 1000L)
        http.customerBody = http.pro.replace("\"expires_at\":null", "\"expires_at\":\"$expires\"")
        val core = core()
        scope.advanceUntilIdle()
        now += DAY
        http.customerBody = http.free // the subscription lapsed
        register(core, "add_server", mapOf("server_count" to 9))
        scope.advanceUntilIdle()
        assertFalse("pro" in core.activeEntitlements())
    }

    @Test
    fun staleCustomerIsRefreshedBeforeAPaywall() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        http.customerBody = http.pro // bought on another device
        now += 6 * 60 * 1000L
        register(core, "add_server", mapOf("server_count" to 9))
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
        assertTrue(presented.isEmpty())
    }

    // ------------------------------------------------------------ identity

    @Test
    fun anonymousIdIsCreatedOnceAndPersisted() = harnessTest { scope ->
        val first = core()
        scope.advanceUntilIdle()
        val id = first.userId()
        assertTrue(id.startsWith("\$tw_anon:"))
        val second = core()
        scope.advanceUntilIdle()
        assertEquals(id, second.userId())
        assertTrue(http.requests.any { it.url.contains("/customers/%24tw_anon%3A") })
    }

    @Test
    fun identifyAliasesTheAnonymousCustomerOnce() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        val anonymous = core.userId()
        core.identify("user_1", mapOf("plan" to "team", "seats" to 3))
        scope.advanceUntilIdle()
        assertEquals("user_1", core.userId())
        val first = http.bodies("/identify").single()
        assertEquals("user_1", first.string("app_user_id"))
        assertEquals(anonymous, first.string("anonymous_id"))
        assertEquals(mapOf("plan" to "team", "seats" to 3.0), first["attributes"])

        core.identify("user_2", emptyMap())
        scope.advanceUntilIdle()
        val second = http.bodies("/identify").last()
        assertEquals("user_2", second.string("app_user_id"))
        assertNull(second["anonymous_id"]) // a named customer is never absorbed
        assertNull(second["attributes"])
    }

    @Test
    fun identifyIsRetriedAfterAnOfflineStart() = harnessTest { scope ->
        http.offline = true
        core(userId = "user_1")
        scope.advanceUntilIdle()
        assertEquals(1, http.count("POST", "/identify"))
        http.offline = false
        val restarted = core(userId = "user_1")
        scope.advanceUntilIdle()
        assertEquals(2, http.count("POST", "/identify"))
        assertEquals("user_1", restarted.userId())
        core(userId = "user_1")
        scope.advanceUntilIdle()
        assertEquals(2, http.count("POST", "/identify"))
    }

    @Test
    fun invalidUserIdsAreRejected() {
        for (bad in listOf("", " a", "a/b", "null", "Guest", "0", "x".repeat(101), "a\nb")) assertFalse(bad, Core.isValidUserId(bad))
        for (good in listOf("u_1", "\$tw_anon:1", "jane@example.com")) assertTrue(good, Core.isValidUserId(good))
    }

    @Test
    fun attributesFeedTheUserScopeAndAreSent() = harnessTest { scope ->
        http.configBody = http.configBody.replace("\"attr\":\"params.server_count\",\"op\":\"gte\",\"value\":2", "\"attr\":\"user.plan\",\"op\":\"eq\",\"value\":\"free\"")
        val core = core()
        scope.advanceUntilIdle()
        register(core, "add_server", emptyMap())
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
        core.setAttributes(mapOf("plan" to "free"))
        scope.advanceUntilIdle()
        assertEquals(mapOf("plan" to "free"), http.bodies("/customers/").last()["attributes"])
        register(core, "add_server", emptyMap())
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
        assertEquals(1, presented.size)
    }

    // ------------------------------------------------------------ checkout state machine

    @Test
    fun testStorePurchaseUnlocksTheFeature() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        assertTrue(session.url.startsWith("https://pay.tollwall.com/p/pw_nolh65ijvofabsno6wij?pk=${FakeHttp.KEY}&user=%24tw_anon%3A"))
        assertTrue(session.url.contains("&embed=webview&placement=add_server&return_url=myapp%3A%2F%2Ftollwall"))
        assertEquals(0, featureRuns)

        session.purchase("pro_lifetime")
        assertTrue(session.state.value is PurchaseState.Starting)
        session.purchase("pro_yearly") // a second tap while busy is ignored
        scope.advanceUntilIdle()
        val waiting = session.state.value as PurchaseState.AwaitingTestConfirmation
        assertEquals("Pro lifetime", waiting.product.name)
        assertEquals("$39.99", waiting.product.formattedPeriod)
        val checkout = http.bodies("/checkout").single()
        assertEquals("pro_lifetime", checkout.string("product_identifier"))
        assertEquals("pw_nolh65ijvofabsno6wij", checkout.string("paywall_id"))
        assertEquals("add_server", checkout.string("placement"))
        assertEquals("var_a", checkout.string("variant_id"))
        assertEquals("myapp://tollwall", checkout.string("return_url"))
        assertEquals(core.userId(), checkout.string("app_user_id"))

        session.confirmTestPurchase(simulate = true)
        scope.advanceUntilIdle()
        assertEquals(PurchaseState.Completed(PaywallResult.PURCHASED), session.state.value)
        assertEquals("success", http.bodies("/purchases/test").single().string("outcome"))
        assertEquals(1, featureRuns)
        assertTrue(session.finished)
        assertNull(core.activeSession())
        assertTrue("pro" in core.activeEntitlements())
        assertEquals(setOf("pro"), flow.value!!.activeEntitlements)
        assertEquals(listOf("presented", "started:pro_lifetime", "completed:pro_lifetime", "dismissed:PURCHASED"), listener.calls)
        assertEquals(
            listOf("placement_registered", "paywall_open", "purchase_start", "purchase_complete", "paywall_close"),
            http.eventNames(),
        )

        // Entitled now: the same placement runs the feature without a paywall.
        register(core, "add_server", mapOf("server_count" to 2))
        scope.advanceUntilIdle()
        assertEquals(2, featureRuns)
        assertEquals(1, presented.size)
    }

    @Test
    fun cancelingTheTestSheetKeepsThePaywallAndTheGate() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        session.purchase("pro_yearly")
        scope.advanceUntilIdle()
        session.confirmTestPurchase(simulate = false)
        scope.advanceUntilIdle()
        assertEquals(PurchaseState.Idle(), session.state.value)
        assertFalse(session.finished)
        assertEquals("cancel", http.bodies("/purchases/test").single().string("outcome"))

        session.dismiss()
        scope.advanceUntilIdle()
        assertEquals(0, featureRuns) // gated
        assertEquals(listOf("presented", "started:pro_yearly", "canceled:pro_yearly", "dismissed:DISMISSED"), listener.calls)
        assertEquals(
            listOf("placement_registered", "paywall_open", "purchase_start", "purchase_cancel", "paywall_decline", "paywall_close"),
            http.eventNames(),
        )
    }

    @Test
    fun dismissingAPaywallThatIsNotGatedRunsTheFeature() = harnessTest { scope ->
        http.configBody = http.configBody.replace("\"gated\":true", "\"gated\":false")
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        session.dismiss()
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
    }

    @Test
    fun aPaywallThatNeverLoadedGrantsNothingAndSendsNoViewEvents() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        register(core, "add_server", mapOf("server_count" to 2))
        scope.advanceUntilIdle()
        val session = core.session(presented.single())!!
        session.attach()
        session.dismiss() // "Not now" on the error state
        scope.advanceUntilIdle()
        assertEquals(0, featureRuns)
        assertEquals(listOf("placement_registered"), http.eventNames())
        assertEquals(listOf("dismissed:DISMISSED"), listener.calls)
    }

    @Test
    fun checkoutErrorReturnsToIdleWithAMessage() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        http.checkoutResponse = http.error(404, "product_not_found")
        session.purchase("nope")
        scope.advanceUntilIdle()
        assertEquals(PurchaseState.Idle(SessionError.PURCHASE_FAILED), session.state.value)
        assertTrue("failed:product_not_found" in listener.calls)

        http.offline = true
        session.purchase("pro_yearly")
        scope.advanceUntilIdle()
        assertEquals(PurchaseState.Idle(SessionError.PURCHASE_FAILED), session.state.value)
        assertTrue("failed:network" in listener.calls)
        assertEquals(0, featureRuns)
    }

    private fun stripeCheckout(http: FakeHttp, url: String = "https://checkout.stripe.com/c/pay/cs_test_1") {
        http.checkoutResponse = HttpResponse(200, emptyMap(), "{\"store\":\"stripe\",\"url\":\"$url\",\"checkout_id\":\"chk_1\"}")
    }

    @Test
    fun webCheckoutPollsUntilTheEntitlementAppears() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        stripeCheckout(http)
        session.purchase("pro_yearly")
        scope.advanceUntilIdle()
        val waiting = session.state.value as PurchaseState.AwaitingBrowser
        assertEquals("https://checkout.stripe.com/c/pay/cs_test_1", waiting.url)
        assertFalse(waiting.opened)

        session.browserReturned(null) // not opened yet: ignored
        assertTrue(session.state.value is PurchaseState.AwaitingBrowser)
        session.browserOpened()

        http.proAfterReads = 3 // the webhook lands a few seconds later
        val readsBefore = http.count("GET", "/customers/")
        assertFalse(core.handleReturnUrl("otherapp://tollwall?tollwall=success"))
        assertTrue(core.handleReturnUrl("myapp://tollwall?tollwall=success"))
        assertTrue(session.state.value is PurchaseState.Polling)
        scope.advanceUntilIdle()
        assertEquals(PurchaseState.Completed(PaywallResult.PURCHASED), session.state.value)
        assertEquals(4, http.count("GET", "/customers/") - readsBefore)
        assertEquals(1, featureRuns)
        assertTrue("completed:pro_yearly" in listener.calls)
    }

    @Test
    fun webCheckoutCanceledByTheReturnLink() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        stripeCheckout(http)
        session.purchase("pro_yearly")
        scope.advanceUntilIdle()
        session.browserOpened()
        val readsBefore = http.count("GET", "/customers/")
        assertTrue(core.handleReturnUrl("myapp://tollwall?tollwall=canceled"))
        scope.advanceUntilIdle()
        assertEquals(PurchaseState.Idle(), session.state.value)
        assertEquals(1, http.count("GET", "/customers/") - readsBefore)
        assertFalse(session.finished)
        assertEquals(0, featureRuns)
        assertTrue("canceled:pro_yearly" in listener.calls)
    }

    @Test
    fun webCheckoutGivesUpAfterAboutAMinute() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        stripeCheckout(http)
        session.purchase("pro_yearly")
        scope.advanceUntilIdle()
        session.browserOpened()
        val readsBefore = http.count("GET", "/customers/")
        val startedAt = scope.testScheduler.currentTime
        session.browserReturned(null) // the customer closed the tab
        scope.advanceUntilIdle()
        assertEquals(PurchaseState.Idle(), session.state.value)
        assertEquals(PaywallSession.POLL_DELAYS_MILLIS.size, http.count("GET", "/customers/") - readsBefore)
        assertEquals(60_000L, PaywallSession.POLL_DELAYS_MILLIS.sum())
        assertTrue(scope.testScheduler.currentTime - startedAt >= 60_000L)
        assertEquals(0, featureRuns)
    }

    @Test
    fun paidButUnconfirmedCheckoutShowsPending() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        stripeCheckout(http)
        session.purchase("pro_yearly")
        scope.advanceUntilIdle()
        session.browserOpened()
        session.browserReturned("success")
        scope.advanceUntilIdle()
        assertEquals(PurchaseState.Idle(SessionError.PURCHASE_PENDING), session.state.value)
        assertEquals(0, featureRuns)
    }

    @Test
    fun closingWhilePollingCancelsThePurchase() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        stripeCheckout(http)
        session.purchase("pro_yearly")
        scope.advanceUntilIdle()
        session.browserOpened()
        session.browserReturned(null)
        session.dismiss()
        scope.advanceUntilIdle()
        assertTrue(session.finished)
        assertEquals(0, featureRuns)
        assertTrue("canceled:pro_yearly" in listener.calls)
        assertTrue("dismissed:DISMISSED" in listener.calls)
    }

    @Test
    fun pollingContinuesWhenTheScreenWasClearedByTheReturnLink() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        stripeCheckout(http)
        session.purchase("pro_yearly")
        scope.advanceUntilIdle()
        session.browserOpened()
        http.proAfterReads = 2
        session.screenGone()
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
        assertTrue(session.finished)
    }

    @Test
    fun aCheckoutUrlThatIsNotHttpsIsRefused() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        stripeCheckout(http, url = "intent://evil#Intent;end")
        session.purchase("pro_yearly")
        scope.advanceUntilIdle()
        assertEquals(PurchaseState.Idle(SessionError.PURCHASE_FAILED), session.state.value)
    }

    @Test
    fun restoreFromThePaywall() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        val session = scope.openPaywall(core)
        session.restore()
        scope.advanceUntilIdle()
        assertEquals(PurchaseState.Idle(SessionError.RESTORE_NONE), session.state.value)
        assertEquals(0, featureRuns)

        http.customerBody = http.pro
        session.restore()
        scope.advanceUntilIdle()
        assertEquals(PurchaseState.Completed(PaywallResult.RESTORED), session.state.value)
        assertEquals(1, featureRuns)
        assertTrue("dismissed:RESTORED" in listener.calls)
        assertEquals(2, http.eventNames().count { it == "restore" })
    }

    @Test
    fun restoreApi() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        http.customerBody = http.pro
        val info = core.restore()
        assertEquals(setOf("pro"), info.activeEntitlements)
        assertTrue("pro" in core.activeEntitlements())
        http.offline = true
        try {
            core.restore()
            fail("expected a TollwallException")
        } catch (e: TollwallException) {
            assertEquals("network", e.code)
        }
    }

    @Test
    fun secondRegisterWhileAPaywallIsOpenIsIgnored() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        scope.openPaywall(core)
        register(core, "add_server", mapOf("server_count" to 2))
        scope.advanceUntilIdle()
        assertEquals(1, presented.size)
        assertEquals(0, featureRuns)
    }

    @Test
    fun holdoutRunsTheFeatureAndIsReported() = harnessTest { scope ->
        http.configBody = http.configBody.replace("\"weight\":100,\"paywall_id\":\"pw_nolh65ijvofabsno6wij\"", "\"weight\":100,\"paywall_id\":null")
        val core = core()
        scope.advanceUntilIdle()
        register(core, "add_server", mapOf("server_count" to 2))
        scope.advanceUntilIdle()
        assertEquals(1, featureRuns)
        assertTrue(presented.isEmpty())
        assertEquals(listOf("placement_registered", "holdout"), http.eventNames())
    }

    @Test
    fun aGonePresenterDropsTheSession() = harnessTest { scope ->
        val core = core()
        scope.advanceUntilIdle()
        core.register({ false }, "add_server", mapOf("server_count" to 2)) { featureRuns++ }
        scope.advanceUntilIdle()
        assertNull(core.activeSession())
        assertEquals(0, featureRuns)
    }

    // ------------------------------------------------------------ events

    @Test
    fun eventsAreBatchedBoundedAndSurviveARestart() = harnessTest { scope ->
        http.offline = true
        val core = core()
        scope.advanceUntilIdle()
        repeat(260) { core.track("placement_registered", null, mapOf("placement" to "p$it")) }
        scope.advanceUntilIdle()
        assertEquals(200, core.pendingEventCount()) // the oldest 60 were dropped
        assertEquals(0, http.eventNames().size)

        http.offline = false
        val restarted = core()
        scope.advanceUntilIdle()
        assertEquals(0, restarted.pendingEventCount())
        val batches = synchronized(http) { ArrayList(http.acceptedEvents) }
        assertTrue(http.count("POST", "/events") < 30) // offline: no request per event
        assertEquals(listOf(50, 50, 50, 50), batches.map { it.list("events").size })
        @Suppress("UNCHECKED_CAST")
        val first = batches.first().list("events").first() as Map<String, Any?>
        assertEquals("p60", first.string("placement"))
        assertNotNull(com.tollwall.sdk.internal.IsoTime.parse(first.string("at")))
    }

    @Test
    fun oldEventsAreDroppedWhenOfflineTooLong() = harnessTest { scope ->
        http.offline = true
        val core = core()
        scope.advanceUntilIdle()
        core.track("paywall_open", null, null)
        scope.advanceUntilIdle()
        assertEquals(1, core.pendingEventCount())
        now += 8 * DAY
        core.track("paywall_close", null, null)
        scope.advanceUntilIdle()
        assertEquals(1, core.pendingEventCount())
    }

    @Test
    fun rejectedEventsAreNotRetriedForever() = harnessTest { scope ->
        val core = Harness(scope.testScheduler).let { h ->
            h.core().also { scope.advanceUntilIdle() }
        }
        // A key the server refuses: every call is a 401.
        val other = Harness(scope.testScheduler)
        val refused = Core(
            apiKey = "tw_pk_test_wrong", options = TollwallOptions(), store = other.store, http = other.http, clock = { other.now },
            io = other.dispatcher, main = other.dispatcher, deviceProvider = { emptyMap() }, clientHeaders = emptyMap(),
            log = Log.NONE, requestedUserId = null, infoFlow = other.flow, listenerProvider = { null },
        ).also { it.start() }
        refused.track("paywall_open", null, null)
        scope.advanceUntilIdle()
        assertEquals(0, refused.pendingEventCount())
        assertNotNull(core)
    }

    private companion object {
        const val DAY = 24 * 60 * 60 * 1000L
    }
}
