package com.tollwall.sdk.internal

import com.tollwall.sdk.CustomerInfo
import com.tollwall.sdk.PaywallInfo
import com.tollwall.sdk.PaywallResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** What the paywall page should show as a message above its button. */
internal enum class SessionError { PURCHASE_FAILED, PURCHASE_PENDING, RESTORE_NONE }

/** The checkout state machine of one paywall presentation. */
internal sealed class PurchaseState {
    /** Nothing in flight. [error] is the outcome of the last attempt, if it failed. */
    data class Idle(val error: SessionError? = null) : PurchaseState()

    /** `POST /v1/sdk/checkout` is running. */
    data class Starting(val productIdentifier: String) : PurchaseState()

    /** Test store: waiting for the customer to confirm in the native sheet. */
    data class AwaitingTestConfirmation(val product: ProductDef, val token: String) : PurchaseState()

    /** Test store: `POST /v1/sdk/purchases/test` is running. */
    data class ConfirmingTest(val productIdentifier: String) : PurchaseState()

    /** Web checkout: the browser must be opened ([opened] false) or is open ([opened] true). */
    data class AwaitingBrowser(val productIdentifier: String, val url: String, val opened: Boolean) : PurchaseState()

    /** Web checkout: back from the browser, re-reading the customer until the entitlement shows. */
    data class Polling(val productIdentifier: String) : PurchaseState()

    /** `POST /v1/sdk/restore` is running. */
    object Restoring : PurchaseState()

    /** The customer is entitled; the paywall closes and the feature runs. */
    data class Completed(val result: PaywallResult) : PurchaseState()
}

/**
 * One paywall presentation: owns the feature callback and the checkout state, never an Activity.
 * The paywall screen attaches to it, renders [state] and forwards what the page asks for.
 */
internal class PaywallSession(
    val id: String,
    private val core: Core,
    val userId: String,
    val info: PaywallInfo,
    val paywall: PaywallDef,
    val url: String,
    private val feature: () -> Unit,
) {
    private val lock = Any()
    private val mutableState = MutableStateFlow<PurchaseState>(PurchaseState.Idle())
    val state: StateFlow<PurchaseState> = mutableState

    @Volatile var finished = false
        private set

    @Volatile var everAttached = false
        private set

    @Volatile private var attached = false
    @Volatile private var presented = false
    @Volatile private var returnHint: String? = null
    private var job: Job? = null

    /** Moves to [next] when the current state passes [expected]. Returns the previous state. */
    private inline fun <reified T : PurchaseState> move(next: (T) -> PurchaseState): T? = synchronized(lock) {
        val current = mutableState.value as? T ?: return null
        if (finished) return null
        mutableState.value = next(current)
        current
    }

    private fun set(next: PurchaseState) {
        synchronized(lock) { if (!finished) mutableState.value = next }
    }

    private fun eventFields(productIdentifier: String? = null): Map<String, Any?> = mapOf(
        "placement" to info.placement, "rule_id" to info.ruleId, "variant_id" to info.variantId,
        "paywall_id" to info.paywallId, "product_identifier" to productIdentifier,
    )

    // ---------------------------------------------------------------- screen lifecycle

    fun attach() {
        attached = true
        everAttached = true
    }

    /** The page loaded and is visible. */
    fun onPresented() {
        synchronized(lock) {
            if (presented || finished) return
            presented = true
        }
        core.track("paywall_open", userId, eventFields())
        core.notify { it.onPaywallPresented(info) }
    }

    /** The customer closed the paywall (close button, back, "Not now"). */
    fun dismiss() {
        val current = mutableState.value
        synchronized(lock) { job?.cancel() }
        val productIdentifier = when (current) {
            is PurchaseState.Starting -> current.productIdentifier
            is PurchaseState.AwaitingTestConfirmation -> current.product.identifier
            is PurchaseState.ConfirmingTest -> current.productIdentifier
            is PurchaseState.AwaitingBrowser -> current.productIdentifier
            is PurchaseState.Polling -> current.productIdentifier
            else -> null
        }
        if (productIdentifier != null && !finished) {
            core.track("purchase_cancel", userId, eventFields(productIdentifier))
            core.notify { it.onPurchaseCanceled(productIdentifier) }
            // A request may have reached the server before it was abandoned.
            if (current !is PurchaseState.AwaitingTestConfirmation) core.refreshCustomerSoon()
        }
        finish(PaywallResult.DISMISSED)
    }

    /** The paywall screen was destroyed for good without going through [dismiss]. */
    fun screenGone() {
        attached = false
        if (finished) return
        when (val current = mutableState.value) {
            // The app was brought forward by the checkout return link: keep going without a screen.
            is PurchaseState.AwaitingBrowser -> if (current.opened) browserReturned(null) else dismiss()
            is PurchaseState.Polling -> Unit
            else -> dismiss()
        }
    }

    private fun finish(result: PaywallResult) {
        synchronized(lock) {
            if (finished) return
            finished = true
        }
        if (presented) {
            if (result == PaywallResult.DISMISSED) core.track("paywall_decline", userId, eventFields())
            core.track("paywall_close", userId, eventFields())
        }
        core.sessionFinished(this)
        val runFeature = result != PaywallResult.DISMISSED || !paywall.gated
        core.scope.launch(core.main) {
            core.listener()?.let {
                try {
                    it.onPaywallDismissed(info, result)
                } catch (e: Exception) {
                    core.log.error(e) { "The listener threw" }
                }
            }
            if (runFeature) feature()
        }
    }

    // ---------------------------------------------------------------- purchase

    /** The page asked to buy [productIdentifier]. */
    fun purchase(productIdentifier: String?) {
        if (productIdentifier.isNullOrEmpty()) return
        move<PurchaseState.Idle> { PurchaseState.Starting(productIdentifier) } ?: return
        core.track("purchase_start", userId, eventFields(productIdentifier))
        core.notify { it.onPurchaseStarted(productIdentifier) }
        launch(productIdentifier) {
            val body = LinkedHashMap<String, Any?>()
            body["app_user_id"] = userId
            body["product_identifier"] = productIdentifier
            body["paywall_id"] = info.paywallId
            body["placement"] = info.placement
            if (info.variantId != null) body["variant_id"] = info.variantId
            if (core.options.returnUrl != null) body["return_url"] = core.options.returnUrl
            val checkout = core.api.checkout(body, core.signatureFor(userId))
            when (checkout.string("store")) {
                "test" -> {
                    val token = checkout.string("token") ?: throw ApiException(200, "internal", "Checkout without a token")
                    val described = ProductDef.fromMap(checkout.obj("product"))
                        ?: core.product(productIdentifier)
                        ?: ProductDef(productIdentifier, productIdentifier, null, null, null, emptyList(), emptyList())
                    val product = described.copy(identifier = productIdentifier)
                    set(PurchaseState.AwaitingTestConfirmation(product, token))
                }
                "stripe" -> {
                    val url = checkout.string("url")
                    if (url == null || !PaywallUrls.isHttps(url)) throw ApiException(200, "internal", "Checkout without a URL")
                    set(PurchaseState.AwaitingBrowser(productIdentifier, url, opened = false))
                }
                else -> throw ApiException(200, "store_unavailable", "This product cannot be bought here")
            }
        }
    }

    /** The customer answered the native test purchase sheet. */
    fun confirmTestPurchase(simulate: Boolean) {
        val previous = move<PurchaseState.AwaitingTestConfirmation> {
            PurchaseState.ConfirmingTest(it.product.identifier)
        } ?: return
        val productIdentifier = previous.product.identifier
        if (!simulate) {
            canceled(productIdentifier)
            // Tell the server, so the token is spent; the outcome does not matter to the customer.
            core.scope.launch {
                try {
                    core.api.testPurchase(userId, previous.token, "cancel", core.signatureFor(userId))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // ignored
                }
            }
            return
        }
        launch(productIdentifier) {
            val customer = core.applyCustomer(
                userId, core.api.testPurchase(userId, previous.token, "success", core.signatureFor(userId)),
            )
            if (customer == null || customer.activeEntitlements.isEmpty()) {
                throw ApiException(200, "internal", "The test purchase granted nothing")
            }
            complete(productIdentifier, customer, PaywallResult.PURCHASED)
        }
    }

    /** The screen opened the checkout URL in a browser. */
    fun browserOpened() {
        move<PurchaseState.AwaitingBrowser> { it.copy(opened = true) }
    }

    /** No browser could open the checkout URL. */
    fun browserFailed() {
        val previous = move<PurchaseState.AwaitingBrowser> { PurchaseState.Idle(SessionError.PURCHASE_FAILED) } ?: return
        failed(previous.productIdentifier, ApiException(0, "no_browser", "No browser to open the checkout"), setState = false)
    }

    /**
     * The customer came back from the browser. [hint] is the `tollwall` value of the return deep
     * link (`success` or `canceled`), or null when they just returned to the app.
     */
    fun browserReturned(hint: String?) {
        if (hint != null) returnHint = hint
        val previous = move<PurchaseState.AwaitingBrowser> {
            if (it.opened) PurchaseState.Polling(it.productIdentifier) else it
        } ?: return
        if (!previous.opened) return
        val productIdentifier = previous.productIdentifier
        launch(productIdentifier) {
            val wanted = core.product(productIdentifier)?.entitlements.orEmpty()
            for (wait in POLL_DELAYS_MILLIS) {
                delay(wait)
                val customer = core.fetchCustomer(userId)
                if (customer != null && isEntitled(customer, wanted)) {
                    complete(productIdentifier, customer, PaywallResult.PURCHASED)
                    return@launch
                }
                if (returnHint == "canceled") break
            }
            if (returnHint == "success") {
                // Paid, but the store has not confirmed yet. The entitlement arrives on a later read.
                failed(productIdentifier, ApiException(0, "purchase_pending", "The purchase is still processing"), SessionError.PURCHASE_PENDING)
            } else {
                canceled(productIdentifier)
            }
            if (!attached) finish(PaywallResult.DISMISSED)
        }
    }

    /** The page asked to restore purchases. */
    fun restore() {
        move<PurchaseState.Idle> { PurchaseState.Restoring } ?: return
        synchronized(lock) {
            job = core.scope.launch {
                try {
                    val customer = core.applyCustomer(userId, core.api.restore(userId, core.signatureFor(userId)))
                        ?: throw ApiException(200, "internal", "Unexpected restore response")
                    core.track("restore", userId, eventFields())
                    core.notify { it.onRestoreCompleted(customer) }
                    if (customer.activeEntitlements.isNotEmpty()) {
                        complete(null, customer, PaywallResult.RESTORED)
                    } else {
                        set(PurchaseState.Idle(SessionError.RESTORE_NONE))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    core.log.warn { "Restore failed: ${core.toPublic(e).code}" }
                    set(PurchaseState.Idle(SessionError.PURCHASE_FAILED))
                }
            }
        }
    }

    private fun launch(productIdentifier: String, block: suspend () -> Unit) {
        synchronized(lock) {
            job = core.scope.launch {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed(productIdentifier, e)
                }
            }
        }
    }

    private fun isEntitled(customer: CustomerInfo, wanted: List<String>): Boolean =
        if (wanted.isEmpty()) customer.activeEntitlements.isNotEmpty() else wanted.any { it in customer.activeEntitlements }

    private fun complete(productIdentifier: String?, customer: CustomerInfo, result: PaywallResult) {
        set(PurchaseState.Completed(result))
        if (productIdentifier != null) {
            core.track("purchase_complete", userId, eventFields(productIdentifier))
            core.notify { it.onPurchaseCompleted(productIdentifier, customer) }
        }
        finish(result)
    }

    private fun canceled(productIdentifier: String) {
        core.track("purchase_cancel", userId, eventFields(productIdentifier))
        core.notify { it.onPurchaseCanceled(productIdentifier) }
        set(PurchaseState.Idle())
    }

    private fun failed(
        productIdentifier: String,
        error: Exception,
        shown: SessionError = SessionError.PURCHASE_FAILED,
        setState: Boolean = true,
    ) {
        val public = core.toPublic(error)
        core.log.warn { "Purchase of $productIdentifier failed: ${public.code}" }
        core.track("purchase_fail", userId, eventFields(productIdentifier) + mapOf("params" to mapOf("code" to public.code)))
        core.notify { it.onPurchaseFailed(productIdentifier, public) }
        if (setState) set(PurchaseState.Idle(shown))
    }

    internal companion object {
        /** Backoff between customer reads after a web checkout: about 60 seconds in total. */
        val POLL_DELAYS_MILLIS = longArrayOf(0, 1_000, 1_500, 2_000, 3_000, 4_000, 5_000, 6_000, 8_000, 9_000, 10_000, 10_500)
    }
}
