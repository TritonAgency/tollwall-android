package com.tollwall.sdk

import com.tollwall.sdk.internal.BridgeMessage
import com.tollwall.sdk.internal.CssColor
import com.tollwall.sdk.internal.IsoTime
import com.tollwall.sdk.internal.JsonUtil
import com.tollwall.sdk.internal.Log
import com.tollwall.sdk.internal.PaywallUrls
import com.tollwall.sdk.internal.ProductDef
import com.tollwall.sdk.internal.SdkConfig
import com.tollwall.sdk.internal.obj
import com.tollwall.sdk.internal.string
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parsing against responses captured from the live test environment. */
class ParsingTest {

    @Test
    fun config() {
        val config = SdkConfig.parse(TestFiles.read("live/config.json"))!!
        assertEquals("test", config.environment)
        assertEquals(setOf("add_server", "file_transfer"), config.placements.keys)
        val paywall = config.paywalls.values.single()
        assertTrue(paywall.gated)
        assertTrue(PaywallUrls.isOnHost(paywall.url, "pay.tollwall.com"))
        assertEquals(listOf("pro_monthly", "pro_yearly", "pro_lifetime"), config.products.keys.toList())
        val yearly = config.products.getValue("pro_yearly")
        assertEquals("Pro yearly", yearly.name)
        assertEquals("$19.99 / year", yearly.formattedPeriod)
        assertEquals(listOf("pro"), yearly.entitlements)
        assertEquals(listOf("test"), yearly.stores)
    }

    @Test
    fun configRejectsGarbage() {
        assertNull(SdkConfig.parse(null))
        assertNull(SdkConfig.parse("<html>"))
        assertNull(SdkConfig.parse("{\"error\":{}}"))
    }

    @Test
    fun customerWithoutPurchases() {
        val info = CustomerInfo.fromMap(JsonUtil.parseObject(TestFiles.read("live/customer_free.json")))!!
        assertTrue(info.appUserId.startsWith("\$tw_anon:"))
        assertEquals("test", info.environment)
        assertTrue(info.entitlements.isEmpty())
        assertTrue(info.activeEntitlements.isEmpty())
        assertTrue(info.purchases.isEmpty())
        @Suppress("DEPRECATION")
        assertNull(info.managementUrl)
        assertFalse(info.hasActiveSubscription)
        assertEquals(IsoTime.parse("2026-12-13T18:47:01.045Z"), info.asOf!!.time)
    }

    @Test
    fun customerWithLifetimePurchase() {
        val info = CustomerInfo.fromMap(JsonUtil.parseObject(TestFiles.read("live/customer_pro.json")))!!
        assertEquals(setOf("pro"), info.activeEntitlements)
        assertTrue(info.isActive("pro"))
        val pro = info.entitlements.getValue("pro")
        assertTrue(pro.active)
        assertEquals("pro_lifetime", pro.productIdentifier)
        assertEquals("test", pro.store)
        assertEquals("normal", pro.periodType)
        assertNull(pro.expiresAt)
        assertFalse(pro.willRenew)
        assertNotNull(pro.purchasedAt)
        val purchase = info.purchases.single()
        assertEquals("active", purchase.status)
        assertEquals("pro_lifetime", purchase.productIdentifier)
    }

    @Test
    fun playStoreProductId() {
        val withId = ProductDef.fromMap(mapOf("identifier" to "pro_monthly", "stores" to listOf("play_store"), "play_store_product_id" to "com.example.pro.monthly"))!!
        assertEquals("com.example.pro.monthly", withId.playStoreProductId)
        // Older API versions do not send the field.
        assertNull(ProductDef.fromMap(mapOf("identifier" to "pro_monthly"))!!.playStoreProductId)
        assertNull(ProductDef.fromMap(mapOf("identifier" to "pro_monthly", "play_store_product_id" to null))!!.playStoreProductId)
    }

    @Test
    fun checkoutProduct() {
        val checkout = JsonUtil.parseObject(TestFiles.read("live/checkout_test.json"))!!
        assertEquals("test", checkout.string("store"))
        assertNotNull(checkout.string("token"))
        val product = ProductDef.fromMap(checkout.obj("product"))!!
        assertEquals("Pro lifetime", product.name)
        assertEquals("$39.99", product.formattedPeriod)
    }

    @Test
    fun isoTime() {
        assertEquals(0L, IsoTime.parse("1970-01-01T00:00:00.000Z"))
        assertEquals(1_000L, IsoTime.parse("1970-01-01T00:00:01Z"))
        assertNull(IsoTime.parse("soon"))
        assertNull(IsoTime.parse(null))
        assertEquals("1970-01-01T00:00:01.500Z", IsoTime.format(1_500L))
    }

    @Test
    fun paywallUrl() {
        val url = PaywallUrls.build("https://pay.tollwall.com/p/pw_1", "tw_pk_test_abc", "\$tw_anon:1-2", "add_server", "myapp://tollwall")
        assertEquals(
            "https://pay.tollwall.com/p/pw_1?pk=tw_pk_test_abc&user=%24tw_anon%3A1-2&embed=webview&placement=add_server&return_url=myapp%3A%2F%2Ftollwall",
            url,
        )
        assertFalse(PaywallUrls.build("https://pay.tollwall.com/p/pw_1", "k", "u", null, null).contains("return_url"))
    }

    @Test
    fun navigationLock() {
        assertTrue(PaywallUrls.isOnHost("https://pay.tollwall.com/p/pw_1?x=1", "pay.tollwall.com"))
        assertFalse(PaywallUrls.isOnHost("http://pay.tollwall.com/p/pw_1", "pay.tollwall.com"))
        assertFalse(PaywallUrls.isOnHost("https://pay.tollwall.com.evil.example/p", "pay.tollwall.com"))
        assertFalse(PaywallUrls.isOnHost("https://pay.tollwall.com@evil.example/p", "pay.tollwall.com"))
        assertFalse(PaywallUrls.isOnHost("https://evil.example/pay.tollwall.com", "pay.tollwall.com"))
        assertFalse(PaywallUrls.isOnHost("https://pay.tollwall.com:8443/p", "pay.tollwall.com"))
        assertFalse(PaywallUrls.isOnHost("javascript:alert(1)", "pay.tollwall.com"))
        assertFalse(PaywallUrls.isOnHost("file:///etc/hosts", "pay.tollwall.com"))
        assertTrue(PaywallUrls.isHttps("https://example.com/terms"))
        assertFalse(PaywallUrls.isHttps("intent://example.com#Intent;end"))
        assertFalse(PaywallUrls.isHttps("http://example.com"))
    }

    @Test
    fun returnDeepLink() {
        assertEquals("success", PaywallUrls.returnOutcome("myapp://tollwall?tollwall=success", "myapp://tollwall"))
        assertEquals("canceled", PaywallUrls.returnOutcome("myapp://tollwall/done?a=1&tollwall=canceled", "myapp://tollwall"))
        assertEquals("", PaywallUrls.returnOutcome("myapp://tollwall", "myapp://tollwall"))
        assertNull(PaywallUrls.returnOutcome("myapp://tollwallx?tollwall=success", "myapp://tollwall"))
        assertNull(PaywallUrls.returnOutcome("myapp://other", "myapp://tollwall"))
        assertNull(PaywallUrls.returnOutcome("myapp://tollwall?tollwall=success", null))
    }

    @Test
    fun bridgeMessages() {
        assertEquals(BridgeMessage("ready", null, null), BridgeMessage.parse("""{"type":"ready","v":1}"""))
        assertEquals(
            BridgeMessage("purchase", "pro_yearly", null),
            BridgeMessage.parse("""{"type":"purchase","product_identifier":"pro_yearly","v":1}"""),
        )
        assertEquals(
            BridgeMessage("open_url", null, "https://example.com"),
            BridgeMessage.parse("""{"type":"open_url","url":"https://example.com","v":1}"""),
        )
        assertNull(BridgeMessage.parse("""{"type":"purchase","v":2}"""))
        assertNull(BridgeMessage.parse("""{"type":"eval","v":1}"""))
        assertNull(BridgeMessage.parse("not json"))
        assertNull(BridgeMessage.parse(null))
    }

    @Test
    fun keysAreRedacted() {
        val key = "tw_pk_test_xpliwtdj47ufubvmcujyziyns7zypjvs"
        val redacted = Log.redactKey(key)
        assertEquals("tw_pk_test_…pjvs", redacted)
        assertFalse(redacted.contains("xpliwtdj"))
    }

    @Test
    fun jsonRoundTrip() {
        val text = JsonUtil.stringify(mapOf("a" to 2.0, "b" to listOf(true, null, "x"), "c" to mapOf("d" to 1.5), "e" to null))
        val back = JsonUtil.parseObject(text)!!
        assertEquals(2.0, back["a"])
        assertEquals(listOf(true, null, "x"), back["b"])
        assertEquals(mapOf("d" to 1.5), back["c"])
        assertTrue(back.containsKey("e") && back["e"] == null)
        assertTrue(text.contains("\"a\":2") && !text.contains("2.0"))
    }

    @Test
    fun cssColors() {
        assertEquals(0xFFFFF9EC.toInt(), CssColor.parse("\"rgb(255, 249, 236)\""))
        assertEquals(0xFF12101F.toInt(), CssColor.parse("rgba(18, 16, 31, 1)"))
        assertNull(CssColor.parse("rgba(0, 0, 0, 0)"))
        assertNull(CssColor.parse("\"\""))
        assertNull(CssColor.parse(null))
        assertTrue(CssColor.isLight(0xFFFFF9EC.toInt()))
        assertFalse(CssColor.isLight(0xFF12101F.toInt()))
    }

    @Test
    fun emptyCustomerAtTheNewCustomerCap() {
        // With an id echoed back, and with nothing but empty collections.
        val echoed = CustomerInfo.fromMap(
            JsonUtil.parseObject("""{"app_user_id":"u_9","environment":"live","entitlements":{},"active_entitlements":[],"purchases":[]}"""),
        )!!
        assertTrue(echoed.activeEntitlements.isEmpty() && echoed.purchases.isEmpty())
        val bare = CustomerInfo.fromMap(JsonUtil.parseObject("""{"entitlements":{},"active_entitlements":[],"purchases":[]}"""), "u_9")!!
        assertEquals("u_9", bare.appUserId)
        assertTrue(bare.activeEntitlements.isEmpty())
        assertNull(CustomerInfo.fromMap(JsonUtil.parseObject("""{"error":{"code":"plan_limit","message":"x"}}"""), "u_9"))
    }

    @Test
    fun subscriptionsAreRecognized() {
        val body = TestFiles.read("live/customer_pro.json").replace("\"expires_at\":null", "\"expires_at\":\"2027-01-01T00:00:00.000Z\"")
        assertTrue(CustomerInfo.fromMap(JsonUtil.parseObject(body))!!.hasActiveSubscription)
        assertFalse(CustomerInfo.fromMap(JsonUtil.parseObject(TestFiles.read("live/customer_pro.json")))!!.hasActiveSubscription)
    }

    @Test
    fun configReportsRequiredSignatures() {
        val live = TestFiles.read("live/config.json")
        assertFalse(SdkConfig.parse(live)!!.signedUserIdsRequired)
        assertTrue(SdkConfig.parse(live.replace("\"environment\":\"test\"", "\"environment\":\"test\",\"signed_user_ids_required\":true"))!!.signedUserIdsRequired)
    }
}
