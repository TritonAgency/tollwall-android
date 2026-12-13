package com.tollwall.sdk

import com.tollwall.sdk.internal.IsoTime
import com.tollwall.sdk.internal.bool
import com.tollwall.sdk.internal.list
import com.tollwall.sdk.internal.obj
import com.tollwall.sdk.internal.string
import com.tollwall.sdk.internal.strings
import java.util.Date

/**
 * What a customer owns right now, as TollWall reports it.
 *
 * @property appUserId the customer id this information belongs to.
 * @property environment `"test"` or `"live"`, decided by the API key.
 * @property entitlements every entitlement the customer has or had a source for, by identifier.
 * Check [EntitlementInfo.active], or use [activeEntitlements].
 * @property activeEntitlements identifiers of the entitlements that were active when the server
 * produced this object.
 * @property purchases the customer's purchases, newest state.
 * @property managementUrl always null. The API no longer returns a permanent manage link; use
 * [Tollwall.manageSubscriptionsUrl] or [Tollwall.openManageSubscriptions]. Removed in the next version.
 * @property asOf when the server produced this object.
 */
data class CustomerInfo(
    val appUserId: String,
    val environment: String,
    val entitlements: Map<String, EntitlementInfo>,
    val activeEntitlements: Set<String>,
    val purchases: List<PurchaseInfo>,
    val asOf: Date?,
    @Deprecated("Always null: use Tollwall.manageSubscriptionsUrl() or Tollwall.openManageSubscriptions(activity).")
    val managementUrl: String? = null,
) {
    /** True when an active entitlement comes from a subscription (it has an end of period). */
    val hasActiveSubscription: Boolean
        get() = entitlements.values.any { it.active && it.expiresAt != null && it.store != "granted" }

    /** True when [identifier] was active when the server produced this object. */
    fun isActive(identifier: String): Boolean = identifier in activeEntitlements

    internal companion object {
        /**
         * Builds a CustomerInfo from the parsed API response; null when it is not one. An empty
         * answer (the project's new-customer cap was reached) is simply a customer with nothing.
         */
        fun fromMap(map: Map<String, Any?>?, fallbackUserId: String? = null): CustomerInfo? {
            if (map == null || map.containsKey("error")) return null
            val appUserId = map.string("app_user_id") ?: fallbackUserId ?: return null
            val entitlements = LinkedHashMap<String, EntitlementInfo>()
            map.obj("entitlements")?.forEach { (identifier, raw) ->
                @Suppress("UNCHECKED_CAST")
                val e = raw as? Map<String, Any?> ?: return@forEach
                entitlements[identifier] = EntitlementInfo(
                    identifier = identifier,
                    active = e.bool("active"),
                    productIdentifier = e.string("product_identifier"),
                    store = e.string("store"),
                    periodType = e.string("period_type"),
                    purchasedAt = IsoTime.parse(e.string("purchased_at"))?.let { Date(it) },
                    expiresAt = IsoTime.parse(e.string("expires_at"))?.let { Date(it) },
                    willRenew = e.bool("will_renew"),
                )
            }
            val active = LinkedHashSet<String>()
            entitlements.values.filter { it.active }.mapTo(active) { it.identifier }
            active.addAll(map.strings("active_entitlements"))
            val purchases = map.list("purchases").mapNotNull { raw ->
                @Suppress("UNCHECKED_CAST")
                val p = raw as? Map<String, Any?> ?: return@mapNotNull null
                PurchaseInfo(
                    id = p.string("id") ?: return@mapNotNull null,
                    productIdentifier = p.string("product_identifier"),
                    store = p.string("store"),
                    status = p.string("status"),
                    periodType = p.string("period_type"),
                    purchasedAt = IsoTime.parse(p.string("purchased_at"))?.let { Date(it) },
                    expiresAt = IsoTime.parse(p.string("expires_at"))?.let { Date(it) },
                    willRenew = p.bool("will_renew"),
                )
            }
            return CustomerInfo(
                appUserId = appUserId,
                environment = map.string("environment") ?: "",
                entitlements = entitlements,
                activeEntitlements = active,
                purchases = purchases,
                asOf = IsoTime.parse(map.string("as_of"))?.let { Date(it) },
            )
        }
    }
}

/**
 * One entitlement of a customer.
 *
 * @property identifier the entitlement identifier, for example `"pro"`.
 * @property active whether the entitlement granted access when the server produced it.
 * @property productIdentifier the product that grants it; null for a granted entitlement.
 * @property store `"stripe"`, `"play_store"`, `"test"` or `"granted"`.
 * @property periodType `"normal"` or `"trial"`.
 * @property purchasedAt when the granting purchase was made.
 * @property expiresAt when access ends unless it renews; null for lifetime access.
 * @property willRenew whether the subscription renews at [expiresAt].
 */
data class EntitlementInfo(
    val identifier: String,
    val active: Boolean,
    val productIdentifier: String?,
    val store: String?,
    val periodType: String?,
    val purchasedAt: Date?,
    val expiresAt: Date?,
    val willRenew: Boolean,
)

/**
 * One purchase of a customer.
 *
 * @property id the TollWall purchase id (`pur_...`).
 * @property productIdentifier the purchased product.
 * @property store `"stripe"`, `"play_store"`, `"test"` or `"granted"`.
 * @property status `active`, `in_grace`, `canceled`, `expired`, `refunded` or `paused`.
 * @property periodType `"normal"` or `"trial"`.
 * @property purchasedAt when the purchase was made.
 * @property expiresAt end of the paid period; null for a one-time purchase.
 * @property willRenew whether the purchase renews at [expiresAt].
 */
data class PurchaseInfo(
    val id: String,
    val productIdentifier: String?,
    val store: String?,
    val status: String?,
    val periodType: String?,
    val purchasedAt: Date?,
    val expiresAt: Date?,
    val willRenew: Boolean,
)
