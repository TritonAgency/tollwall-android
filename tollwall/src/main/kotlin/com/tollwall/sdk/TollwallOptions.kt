package com.tollwall.sdk

/** How much the SDK writes to Logcat (tag `Tollwall`). API keys are never logged in full. */
enum class LogLevel {
    /** Nothing. */
    NONE,

    /** Failures only. */
    ERROR,

    /** Failures and recoverable problems. The default. */
    WARN,

    /** Plus lifecycle messages: configuration, decisions, purchases. */
    INFO,

    /** Plus every request (method, path and status; never headers or bodies). */
    DEBUG,
}

/**
 * Optional settings for [Tollwall.configure].
 *
 * @property logLevel verbosity of Logcat output.
 * @property returnUrl deep link the web checkout returns to, for example `"myapp://tollwall"`.
 * It must be under one of the project's allowed return URL prefixes. Leave null when the app has
 * no web (Stripe) checkout or no deep link; the SDK then re-reads the customer when the user
 * comes back from the browser.
 * @property customerInfoStalenessMillis how long a cached [CustomerInfo] is used without asking
 * the server again. Default 5 minutes.
 * @property configStalenessMillis how long the cached project configuration is used before it is
 * revalidated in the background. Default 5 minutes.
 * @property offlineGraceMillis how long past its cached expiry an entitlement stays active while
 * the server cannot be reached. Default 3 days.
 * @property requestTimeoutMillis upper bound for the network calls that `register` waits for
 * (first configuration, customer refresh before a paywall). When it passes, the SDK decides with
 * what it has. Default 5 seconds.
 * @property userSignatureProvider supplies the user signature of a signed-in customer when the SDK
 * has none yet (see [Tollwall.identify]). It is called off the main thread, only for ids that are
 * not anonymous, and its answer is remembered for that customer. Fetch the signature from **your
 * server**, which computes `hex(HMAC-SHA256(signing secret, appUserId))`; never compute it in the
 * app, because the signing secret must not ship inside one. Return null when none is available.
 * @property apiBaseUrl TollWall API origin. Only change it for a self-hosted or staging service.
 * @property paywallHost the only host the paywall WebView may navigate to.
 */
data class TollwallOptions(
    val logLevel: LogLevel = LogLevel.WARN,
    val returnUrl: String? = null,
    val customerInfoStalenessMillis: Long = 5 * 60 * 1000L,
    val configStalenessMillis: Long = 5 * 60 * 1000L,
    val offlineGraceMillis: Long = 3 * 24 * 60 * 60 * 1000L,
    val requestTimeoutMillis: Long = 5_000L,
    val userSignatureProvider: (suspend (appUserId: String) -> String?)? = null,
    val apiBaseUrl: String = "https://api.tollwall.com",
    val paywallHost: String = "pay.tollwall.com",
)
