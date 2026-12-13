package com.tollwall.sample

import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.web.sugar.Web.onWebView
import androidx.test.espresso.web.webdriver.DriverAtoms.findElement
import androidx.test.espresso.web.webdriver.DriverAtoms.webClick
import androidx.test.espresso.web.webdriver.Locator
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tollwall.sdk.Tollwall
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End to end against the LIVE TollWall test environment (test store: no real charge):
 * fresh anonymous customer -> register `add_server` over the free limit -> hosted paywall in the
 * WebView -> tap the page's button -> native test purchase sheet -> Simulate purchase -> the
 * feature runs and the customer is entitled -> registering again runs the feature directly.
 */
@RunWith(AndroidJUnit4::class)
class PaywallEndToEndTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun purchaseThroughThePaywallUnlocksTheFeature() {
        closeSystemDialogs()
        // A brand-new anonymous customer, known to the server and not entitled.
        Tollwall.reset()
        eventually(60_000) {
            val info = runBlocking { Tollwall.customerInfo(forceRefresh = true) }
            assertTrue("anonymous customer expected", info.appUserId.startsWith("\$tw_anon:"))
            assertTrue("a new customer owns nothing", info.activeEntitlements.isEmpty())
        }
        assertFalse(Tollwall.hasEntitlement("pro"))
        compose.onNodeWithTag("add_server_runs").assertTextEquals("add_server ran: 0")

        // Over the free limit: the paywall appears instead of the feature.
        compose.onNodeWithTag("add_server").performClick()
        eventually(60_000) {
            onWebView().withElement(findElement(Locator.ID, "tw-cta")).perform(webClick())
        }

        // The SDK's native test purchase sheet.
        eventually(30_000) {
            onView(withText("Simulate purchase")).inRoot(isDialog()).perform(click())
        }

        // The paywall closes, the feature callback ran once, the customer is Pro.
        compose.waitUntil(60_000) { Tollwall.hasEntitlement("pro") }
        eventually(30_000) {
            compose.onNodeWithTag("add_server_runs").assertTextEquals("add_server ran: 1")
            compose.onNodeWithTag("status").assertTextEquals("Status: Pro")
        }

        // Entitled: the same placement now runs the feature with no paywall in between.
        compose.onNodeWithTag("add_server").performClick()
        eventually(15_000) {
            compose.onNodeWithTag("add_server_runs").assertTextEquals("add_server ran: 2")
        }
        compose.onNodeWithTag("file_transfer").performClick()
        eventually(15_000) {
            compose.onNodeWithTag("file_transfer_runs").assertTextEquals("file_transfer ran: 1")
        }
    }

    /** A slow CI emulator may pop a "not responding" dialog that takes the window focus. */
    private fun closeSystemDialogs() {
        try {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS").close()
        } catch (e: Throwable) {
            // best effort
        }
    }

    /** Retries [block] until it passes or [timeoutMillis] is over (network and WebView are slow). */
    private fun eventually(timeoutMillis: Long, block: () -> Unit) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (true) {
            try {
                block()
                return
            } catch (e: Throwable) {
                if (System.currentTimeMillis() > deadline) throw e
                closeSystemDialogs()
                Thread.sleep(500)
            }
        }
    }
}
