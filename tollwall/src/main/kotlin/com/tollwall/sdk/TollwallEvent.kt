package com.tollwall.sdk

/**
 * An analytics event the SDK saw, for forwarding to your own analytics tool (see
 * [Tollwall.onEvent]).
 *
 * @property name the event type: `placement_registered`, `paywall_open`, `paywall_close`,
 * `paywall_decline`, `holdout`, `purchase_start`, `purchase_cancel`, `purchase_fail`,
 * `purchase_complete`, `restore` or `entitlements_changed`.
 * @property properties flat values ([String], [Number] or [Boolean]); a key is absent when its
 * value is unknown. Keys: `placement`, `paywall_id`, `variant_id`, `rule_id`,
 * `product_identifier`, `environment` (`test` or `live`) and, on `entitlements_changed`,
 * `purchase_complete` and `restore`, `entitlements` (the active entitlement ids, comma-separated).
 * Never contains the customer id or other personal data.
 */
data class TollwallEvent(
    val name: String,
    val properties: Map<String, Any>,
)

/** Receives [TollwallEvent]s. See [Tollwall.onEvent]. */
fun interface TollwallEventListener {
    /** Called on the main thread after the SDK has handled [event]. Exceptions are caught and logged. */
    fun onEvent(event: TollwallEvent)
}

/** Returned by [Tollwall.onEvent]. */
fun interface TollwallSubscription {
    /** Stops the listener from receiving events. Calling it again does nothing. */
    fun cancel()
}

/**
 * Sends TollWall events to Microsoft Clarity. TollWall does not depend on Clarity: pass the two
 * functions of the Clarity SDK your app already includes.
 *
 * ```kotlin
 * Tollwall.onEvent(
 *     ClarityAdapter(
 *         sendCustomEvent = { Clarity.sendCustomEvent(it) },
 *         setCustomTag = { key, value -> Clarity.setCustomTag(key, value) },
 *     ),
 * )
 * ```
 *
 * For each event it sets every property as the custom tag `tollwall_<key>` (the value as a
 * string, at most 255 characters), then sends the custom event `tollwall_<name>`.
 */
class ClarityAdapter(
    private val sendCustomEvent: (String) -> Unit,
    private val setCustomTag: (key: String, value: String) -> Unit,
) : TollwallEventListener {
    override fun onEvent(event: TollwallEvent) {
        for ((key, value) in event.properties) {
            setCustomTag(PREFIX + key, text(value).take(MAX_TAG_LENGTH))
        }
        sendCustomEvent(PREFIX + event.name)
    }

    private fun text(value: Any): String = when (value) {
        is Double -> if (value % 1.0 == 0.0 && kotlin.math.abs(value) < 1e15) value.toLong().toString() else value.toString()
        is Float -> text(value.toDouble())
        else -> value.toString()
    }

    private companion object {
        const val PREFIX = "tollwall_"
        const val MAX_TAG_LENGTH = 255
    }
}
