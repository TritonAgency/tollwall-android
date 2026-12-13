package com.tollwall.sdk

/**
 * Describes a paywall presentation.
 *
 * @property placement the placement that was registered.
 * @property paywallId the paywall shown (`pw_...`).
 * @property ruleId the placement rule that matched.
 * @property variantId the variant the customer was bucketed into.
 * @property gated whether the feature stays locked when the paywall is dismissed.
 */
data class PaywallInfo(
    val placement: String,
    val paywallId: String,
    val ruleId: String?,
    val variantId: String?,
    val gated: Boolean,
)

/** How a paywall ended. */
enum class PaywallResult {
    /** A purchase gave the customer an entitlement. */
    PURCHASED,

    /** A restore gave the customer an entitlement. */
    RESTORED,

    /** The customer closed the paywall without buying. */
    DISMISSED,
}

/**
 * Receives SDK events. Every method has an empty default, so override only what you need.
 * All methods are called on the main thread.
 */
interface TollwallListener {
    /** The paywall page finished loading and is visible. */
    fun onPaywallPresented(paywall: PaywallInfo) {}

    /** The paywall closed. The feature callback runs right after when it is due. */
    fun onPaywallDismissed(paywall: PaywallInfo, result: PaywallResult) {}

    /** The customer tapped the purchase button for [productIdentifier]. */
    fun onPurchaseStarted(productIdentifier: String) {}

    /** A purchase of [productIdentifier] completed and granted an entitlement. */
    fun onPurchaseCompleted(productIdentifier: String, customerInfo: CustomerInfo) {}

    /** The customer backed out of buying [productIdentifier]. */
    fun onPurchaseCanceled(productIdentifier: String) {}

    /** Buying [productIdentifier] failed. */
    fun onPurchaseFailed(productIdentifier: String, error: TollwallException) {}

    /** A restore finished; check [CustomerInfo.activeEntitlements] for the outcome. */
    fun onRestoreCompleted(customerInfo: CustomerInfo) {}

    /** The cached [CustomerInfo] changed. */
    fun onCustomerInfoUpdated(customerInfo: CustomerInfo) {}
}

/**
 * An error from the SDK or the TollWall API.
 *
 * @property code the API error code (for example `product_not_found`), `network` when the
 * service could not be reached, or `not_configured` when [Tollwall.configure] was not called.
 * Signature problems arrive as the subclass [TollwallUserSignatureException].
 */
open class TollwallException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * TollWall refused a request because of the customer's user signature: it is missing where the
 * project requires one (`user_signature_required`) or it does not match (`invalid_user_signature`).
 *
 * The app must supply a signature for signed-in customers: pass `userSignature` to
 * [Tollwall.identify] or set [TollwallOptions.userSignatureProvider]. The signature is
 * `hex(HMAC-SHA256(signing secret, appUserId))` and must be computed on **your server**; the
 * signing secret must never ship inside an app. Cached entitlements stay in place when this
 * happens.
 */
class TollwallUserSignatureException(
    code: String,
    message: String,
    cause: Throwable? = null,
) : TollwallException(code, message, cause) {
    /** True when a signature was required but none was sent; false when the one sent was wrong. */
    val isMissing: Boolean get() = code == "user_signature_required"
}
