package com.tollwall.sdk.internal

import java.io.IOException
import java.net.URLEncoder

/** A non-2xx answer from the API: `{ "error": { "code", "message" } }`. */
internal class ApiException(val status: Int, val code: String, message: String) : Exception(message)

internal sealed class ConfigResponse {
    object NotModified : ConfigResponse()
    class Fresh(val body: String, val etag: String?) : ConfigResponse()
}

/** The SDK API (`/v1/sdk/` + path). Blocking; call it off the main thread. */
internal class Api(
    private val http: HttpClient,
    baseUrl: String,
    private val apiKey: String,
    private val clientHeaders: Map<String, String>,
    private val log: Log,
) {
    private val base = baseUrl.trimEnd('/') + "/v1/sdk"

    @Throws(IOException::class, ApiException::class)
    fun config(etag: String?): ConfigResponse {
        val extra = if (etag != null) mapOf("If-None-Match" to etag) else emptyMap()
        val response = send("GET", "/config", null, extra, allow304 = true)
        if (response.status == 304) return ConfigResponse.NotModified
        return ConfigResponse.Fresh(response.body, response.headers["etag"])
    }

    fun customer(appUserId: String, signature: String?): String =
        send("GET", "/customers/" + encodePath(appUserId), null, signature = signature).body

    /** Mints a short-lived manage link: `201 { url, expires_at }`. */
    fun manageSession(appUserId: String, signature: String?): Map<String, Any?> =
        JsonUtil.parseObject(
            send("POST", "/customers/" + encodePath(appUserId) + "/manage-session", emptyMap(), signature = signature).body,
        ) ?: throw ApiException(201, "internal", "Unexpected manage-session response")

    fun identify(appUserId: String, anonymousId: String?, attributes: Map<String, Any?>?, signature: String?): String {
        val body = LinkedHashMap<String, Any?>()
        body["app_user_id"] = appUserId
        if (anonymousId != null) body["anonymous_id"] = anonymousId
        if (!attributes.isNullOrEmpty()) body["attributes"] = attributes
        return send("POST", "/identify", body, signature = signature).body
    }

    fun setAttributes(appUserId: String, attributes: Map<String, Any?>, signature: String?): String =
        send("POST", "/customers/" + encodePath(appUserId) + "/attributes", mapOf("attributes" to attributes), signature = signature).body

    fun checkout(body: Map<String, Any?>, signature: String?): Map<String, Any?> =
        JsonUtil.parseObject(send("POST", "/checkout", body, signature = signature).body)
            ?: throw ApiException(200, "internal", "Unexpected checkout response")

    fun testPurchase(appUserId: String, token: String, outcome: String, signature: String?): String =
        send(
            "POST", "/purchases/test",
            mapOf("app_user_id" to appUserId, "token" to token, "outcome" to outcome), signature = signature,
        ).body

    fun restore(appUserId: String, signature: String?): String =
        send("POST", "/restore", mapOf("app_user_id" to appUserId), signature = signature).body

    /**
     * Sends analytics events. Any 2xx is final: a `202 { accepted, dropped }` means the project's
     * daily cap dropped some of them, and dropped events must not be sent again.
     */
    fun events(appUserId: String, events: List<Map<String, Any?>>, signature: String?) {
        send("POST", "/events", mapOf("app_user_id" to appUserId, "events" to events), signature = signature)
    }

    private fun send(
        method: String,
        path: String,
        body: Map<String, Any?>?,
        extraHeaders: Map<String, String> = emptyMap(),
        allow304: Boolean = false,
        signature: String? = null,
    ): HttpResponse {
        val headers = LinkedHashMap<String, String>()
        headers["Authorization"] = "Bearer $apiKey"
        headers["Accept"] = "application/json"
        headers.putAll(clientHeaders)
        headers.putAll(extraHeaders)
        // Proof from the app's own server that this customer id is theirs. Never logged.
        if (!signature.isNullOrEmpty()) headers[USER_SIGNATURE_HEADER] = signature
        if (body != null) headers["Content-Type"] = "application/json"
        val response = try {
            http.execute(HttpRequest(method, base + path, headers, body?.let { JsonUtil.stringify(it) }))
        } catch (e: IOException) {
            log.debug { "$method ${logPath(path)} failed: ${e.javaClass.simpleName}" }
            throw e
        }
        log.debug { "$method ${logPath(path)} -> ${response.status}" }
        if (response.status in 200..299 || (allow304 && response.status == 304)) return response
        val error = JsonUtil.parseObject(response.body)?.obj("error")
        throw ApiException(
            response.status,
            error?.string("code") ?: "http_${response.status}",
            error?.string("message") ?: "Request failed (${response.status})",
        )
    }

    /** Customer ids stay out of the log. */
    private fun logPath(path: String): String =
        if (path.startsWith("/customers/")) {
            "/customers/…" + path.substringAfterLast('/', "").let { if (it == "attributes" || it == "manage-session") "/$it" else "" }
        } else {
            path
        }

    internal companion object {
        const val USER_SIGNATURE_HEADER = "X-Tollwall-User-Signature"
        const val CODE_SIGNATURE_REQUIRED = "user_signature_required"
        const val CODE_SIGNATURE_INVALID = "invalid_user_signature"

        fun isSignatureError(error: Throwable?): Boolean =
            error is ApiException && (error.code == CODE_SIGNATURE_REQUIRED || error.code == CODE_SIGNATURE_INVALID)

        fun encodePath(segment: String): String = URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
    }
}
