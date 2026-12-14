package com.tollwall.sdk.internal

import com.tollwall.sdk.TollwallEvent
import com.tollwall.sdk.TollwallEventListener
import com.tollwall.sdk.TollwallSubscription
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The app's event listeners (spec section 8.3). Lives outside [Core] so listeners added before
 * configure() still receive events.
 */
internal class EventHub {
    private val listeners = CopyOnWriteArrayList<TollwallEventListener>()

    val isEmpty: Boolean get() = listeners.isEmpty()

    fun add(listener: TollwallEventListener): TollwallSubscription {
        // A wrapper per call, so adding the same listener twice gives two independent subscriptions.
        val entry = TollwallEventListener { listener.onEvent(it) }
        listeners.add(entry)
        return TollwallSubscription { listeners.remove(entry) }
    }

    /** Calls every listener in order. A throwing listener is logged and skipped (fail open). */
    fun dispatch(event: TollwallEvent, log: Log) {
        for (listener in listeners) {
            try {
                listener.onEvent(event)
            } catch (e: Exception) {
                log.error(e) { "An event listener threw on \"${event.name}\"" }
            }
        }
    }

    internal companion object {
        /** The properties of spec section 8.3; anything else in an event (params, ids) stays out. */
        val PROPERTY_KEYS = listOf("placement", "paywall_id", "variant_id", "rule_id", "product_identifier")

        /** `test` or `live` from a public key, null for anything else. */
        fun environment(apiKey: String): String? = when {
            apiKey.startsWith("tw_pk_test_") -> "test"
            apiKey.startsWith("tw_pk_live_") -> "live"
            else -> null
        }
    }
}
