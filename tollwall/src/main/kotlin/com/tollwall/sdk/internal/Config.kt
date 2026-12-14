package com.tollwall.sdk.internal

import java.net.URI
import java.net.URLEncoder

internal data class PaywallDef(val id: String, val identifier: String?, val gated: Boolean, val url: String)

internal data class ProductDef(
    val identifier: String,
    val name: String,
    val type: String?,
    val formattedPrice: String?,
    val formattedPeriod: String?,
    val entitlements: List<String>,
    val stores: List<String>,
    /** The Google Play product id (`play_store_product_id`), for Play Billing; null when not set. */
    val playStoreProductId: String? = null,
) {
    companion object {
        /** A product as `/v1/sdk/config` and `/v1/sdk/checkout` describe it. */
        fun fromMap(map: Map<String, Any?>?): ProductDef? {
            val identifier = map?.string("identifier") ?: return null
            val price = map.obj("price")
            return ProductDef(
                identifier = identifier,
                name = map.string("name") ?: identifier,
                type = map.string("type"),
                formattedPrice = price?.string("formatted"),
                formattedPeriod = price?.string("formatted_period"),
                entitlements = map.strings("entitlements"),
                stores = map.strings("stores"),
                playStoreProductId = map.string("play_store_product_id"),
            )
        }
    }
}

/** The parsed `/v1/sdk/config` document. Placements stay raw: the evaluator reads them as-is. */
internal class SdkConfig(raw: Map<String, Any?>) {
    val environment: String? = raw.string("environment")

    /** The project refuses signed-in (not anonymous) customer ids that carry no user signature. */
    val signedUserIdsRequired: Boolean = raw.bool("signed_user_ids_required")
    val placements: Map<String, Map<String, Any?>>
    val paywalls: Map<String, PaywallDef>
    val products: Map<String, ProductDef>

    init {
        val placementMap = LinkedHashMap<String, Map<String, Any?>>()
        for (item in raw.list("placements")) {
            @Suppress("UNCHECKED_CAST")
            val placement = item as? Map<String, Any?> ?: continue
            val name = placement.string("name") ?: continue
            placementMap[name] = placement
        }
        placements = placementMap

        val paywallMap = LinkedHashMap<String, PaywallDef>()
        for (item in raw.list("paywalls")) {
            @Suppress("UNCHECKED_CAST")
            val paywall = item as? Map<String, Any?> ?: continue
            val id = paywall.string("id") ?: continue
            val url = paywall.string("url") ?: continue
            paywallMap[id] = PaywallDef(id, paywall.string("identifier"), paywall.bool("gated"), url)
        }
        paywalls = paywallMap

        val productMap = LinkedHashMap<String, ProductDef>()
        for (item in raw.list("products")) {
            @Suppress("UNCHECKED_CAST")
            val product = ProductDef.fromMap(item as? Map<String, Any?>) ?: continue
            productMap[product.identifier] = product
        }
        products = productMap
    }

    companion object {
        fun parse(text: String?): SdkConfig? {
            val map = JsonUtil.parseObject(text) ?: return null
            if (map["placements"] !is List<*>) return null
            return SdkConfig(map)
        }
    }
}

internal object PaywallUrls {
    /** The hosted paywall URL with the query the page expects (spec section 5). */
    fun build(base: String, apiKey: String, appUserId: String, placement: String?, returnUrl: String?): String {
        val query = StringBuilder()
        fun add(name: String, value: String?) {
            if (value.isNullOrEmpty()) return
            if (query.isNotEmpty()) query.append('&')
            query.append(name).append('=').append(URLEncoder.encode(value, "UTF-8").replace("+", "%20"))
        }
        add("pk", apiKey)
        add("user", appUserId)
        add("embed", "webview")
        add("placement", placement)
        add("return_url", returnUrl)
        return base + (if (base.contains('?')) "&" else "?") + query
    }

    /** True for an https URL on exactly [host] (default port). */
    fun isOnHost(url: String?, host: String): Boolean {
        if (url == null) return false
        return try {
            val uri = URI(url)
            "https".equals(uri.scheme, ignoreCase = true) &&
                host.equals(uri.host, ignoreCase = true) &&
                (uri.port == -1 || uri.port == 443) &&
                uri.userInfo == null
        } catch (e: Exception) {
            false
        }
    }

    fun isHttps(url: String?): Boolean {
        if (url == null) return false
        return try {
            val uri = URI(url)
            "https".equals(uri.scheme, ignoreCase = true) && !uri.host.isNullOrEmpty()
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Whether [url] is the checkout return deep link [returnUrl] (same prefix on a boundary).
     * Returns the `tollwall` query value (`success`, `canceled`), "" when it has none, or null
     * when the URL is not ours.
     */
    fun returnOutcome(url: String?, returnUrl: String?): String? {
        if (url.isNullOrEmpty() || returnUrl.isNullOrEmpty()) return null
        if (!url.startsWith(returnUrl)) return null
        val rest = url.substring(returnUrl.length)
        if (rest.isNotEmpty() && rest[0] !in "?/#&") return null
        val query = url.substringAfter('?', "").substringBefore('#')
        for (pair in query.split('&')) {
            val name = pair.substringBefore('=')
            if (name == "tollwall") return pair.substringAfter('=', "")
        }
        return ""
    }
}

/** A message from the paywall page: `{ "v": 1, "type": ..., "product_identifier"?, "url"? }`. */
internal data class BridgeMessage(val type: String, val productIdentifier: String?, val url: String?) {
    companion object {
        private val TYPES = setOf("ready", "purchase", "restore", "close", "open_url")

        fun parse(json: String?): BridgeMessage? {
            if (json == null || json.length > 8192) return null
            val map = JsonUtil.parseObject(json) ?: return null
            if (map["v"] != 1.0) return null
            val type = map.string("type") ?: return null
            if (type !in TYPES) return null
            return BridgeMessage(type, map.string("product_identifier"), map.string("url"))
        }
    }
}

internal object CssColor {
    private val RGB = Regex("""rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*(?:,\s*([0-9.]+)\s*)?\)""")

    /**
     * Parses a computed CSS color (`rgb(255, 249, 236)`, `rgba(0, 0, 0, 0.5)`) to an opaque ARGB
     * int. Null for anything else, and for a fully transparent color.
     */
    fun parse(css: String?): Int? {
        val match = RGB.find(css ?: return null) ?: return null
        val (r, g, b) = match.groupValues.subList(1, 4).map { it.toInt() }
        if (r > 255 || g > 255 || b > 255) return null
        val alpha = match.groupValues[4]
        if (alpha.isNotEmpty() && (alpha.toDoubleOrNull() ?: 0.0) <= 0.0) return null
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** True when dark text reads better on [argb] (so the system bar icons should be dark). */
    fun isLight(argb: Int): Boolean {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (0.299 * r + 0.587 * g + 0.114 * b) >= 150
    }
}
