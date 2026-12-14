package com.tollwall.sdk

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import com.tollwall.sdk.internal.Core
import com.tollwall.sdk.internal.EventHub
import com.tollwall.sdk.internal.FileStore
import com.tollwall.sdk.internal.Log
import com.tollwall.sdk.internal.PaywallPresenter
import com.tollwall.sdk.internal.PaywallSession
import com.tollwall.sdk.internal.UrlConnectionHttpClient
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.Locale

/**
 * The TollWall SDK. Call [configure] once (in `Application.onCreate`), then wrap paid features
 * in [register]:
 *
 * ```kotlin
 * Tollwall.register(activity, "add_server", mapOf("server_count" to servers.size)) {
 *     saveServer() // runs when the customer may use the feature
 * }
 * ```
 *
 * Every method is safe to call from the main thread: disk and network work happens on a
 * background dispatcher. Methods called before [configure] do nothing, except [register], which
 * runs the feature (the SDK never locks a customer out because it is not ready).
 */
object Tollwall {

    /** The version of this SDK, sent to the API as `X-Tollwall-Sdk-Version`. */
    const val SDK_VERSION: String = BuildConfig.SDK_VERSION

    private const val TAG = "Tollwall"

    @Volatile
    private var core: Core? = null
    private val customerInfoState = MutableStateFlow<CustomerInfo?>(null)

    /**
     * The cached [CustomerInfo] of the current customer, updated whenever the SDK reads it from
     * the server. Null until the first read (or cache load) completes.
     */
    @JvmStatic
    val customerInfoFlow: StateFlow<CustomerInfo?> get() = customerInfoState

    /** Receives paywall and purchase events on the main thread. Held strongly: clear it when done. */
    @JvmStatic
    @Volatile
    var listener: TollwallListener? = null

    private val eventHub = EventHub()

    /**
     * Adds a listener for the SDK's analytics events, to forward them to your own analytics tool
     * (for Microsoft Clarity, use [ClarityAdapter]). The listener is called on the main thread,
     * after the SDK has handled the event; an exception it throws is caught and logged, and never
     * affects a paywall or a purchase. Can be called before [configure]. See [TollwallEvent] for
     * the event names and properties.
     *
     * @return a subscription; call [TollwallSubscription.cancel] to remove the listener.
     */
    @JvmStatic
    fun onEvent(listener: TollwallEventListener): TollwallSubscription = eventHub.add(listener)

    /** True once [configure] was called. */
    @JvmStatic
    val isConfigured: Boolean get() = core != null

    /**
     * Sets the SDK up. Returns immediately; cached data loads and refreshes in the background.
     *
     * @param context any context; only the application context is kept.
     * @param apiKey the project's public SDK key (`tw_pk_test_...` or `tw_pk_live_...`).
     * @param appUserId your id for the signed-in customer, or null to use an anonymous id
     * (`$tw_anon:<uuid>`) that is created once and persisted. With null, a customer set earlier
     * through [identify] stays current.
     * @param options optional settings.
     */
    @JvmStatic
    @JvmOverloads
    fun configure(
        context: Context,
        apiKey: String,
        appUserId: String? = null,
        options: TollwallOptions = TollwallOptions(),
    ) {
        synchronized(this) {
            val existing = core
            if (existing != null) {
                if (existing.apiKey != apiKey) {
                    android.util.Log.w(TAG, "configure() was already called with another key; ignored")
                } else if (appUserId != null) {
                    existing.identify(appUserId, emptyMap(), null)
                }
                return
            }
            val app = context.applicationContext
            appContext = app
            val log = Log(options.logLevel, ::writeLog)
            if (!apiKey.startsWith("tw_pk_")) {
                android.util.Log.e(TAG, "configure() needs a public key (tw_pk_...). Never ship a secret key in an app.")
            }
            val packageName = app.packageName
            val created = Core(
                apiKey = apiKey,
                options = options,
                store = FileStore { File(File(app.filesDir, "tollwall"), storageName(apiKey)) },
                http = UrlConnectionHttpClient(),
                clock = { System.currentTimeMillis() },
                io = Dispatchers.IO,
                main = Dispatchers.Main.immediate,
                deviceProvider = { deviceInfo(app) },
                clientHeaders = mapOf(
                    "X-Tollwall-Platform" to "android",
                    "X-Tollwall-App" to packageName,
                    "X-Tollwall-Sdk-Version" to SDK_VERSION,
                ),
                log = log,
                requestedUserId = appUserId,
                infoFlow = customerInfoState,
                listenerProvider = { listener },
                eventHub = eventHub,
            )
            core = created
            created.start()
        }
    }

    /**
     * Switches to the signed-in customer [appUserId]. When the current customer is anonymous, its
     * purchases move to [appUserId] (the anonymous id becomes an alias). Works offline: the call
     * is repeated on the next start until the server accepts it.
     *
     * Public keys ship inside apps, so with a key alone the id is the only credential: use ids
     * that cannot be guessed, or sign them. A user signature is
     * `hex(HMAC-SHA256(signing secret, appUserId))`. **Compute it on your server** and hand it to
     * the app after sign-in; never compute it on the device, because the signing secret must not
     * ship inside an app. The SDK sends it as `X-Tollwall-User-Signature` with every request for
     * this customer. Projects can require signatures for all signed-in ids.
     *
     * @param attributes customer attributes to set at the same time (see [setAttributes]).
     * @param userSignature the signature your server computed for [appUserId], or null. See also
     * [TollwallOptions.userSignatureProvider].
     */
    @JvmStatic
    @JvmOverloads
    fun identify(appUserId: String, attributes: Map<String, Any?> = emptyMap(), userSignature: String? = null) {
        core?.identify(appUserId, attributes, userSignature) ?: notConfigured("identify")
    }

    /**
     * Sets customer attributes, readable as `user.<key>` in placement rules. Values are strings,
     * numbers or booleans; null deletes a key. Attributes merge with what was set before.
     */
    @JvmStatic
    fun setAttributes(attributes: Map<String, Any?>) {
        core?.setAttributes(attributes) ?: notConfigured("setAttributes")
    }

    /** Signs the customer out: forgets the current customer and starts a new anonymous one. */
    @JvmStatic
    fun reset() {
        core?.reset() ?: notConfigured("reset")
    }

    /**
     * The gate for a paid feature. Evaluates [placement] for the current customer and
     * - runs [feature] right away when no paywall applies (also when TollWall has never been
     *   reachable: the SDK fails open), or
     * - shows the paywall, and runs [feature] after a purchase or restore that grants an
     *   entitlement, or after the customer closes a paywall that is not gated.
     *
     * [feature] always runs on the main thread, at most once. It is held until the paywall closes,
     * so keep what it captures light. [activity] is only held weakly.
     *
     * @param activity the activity the paywall is opened from.
     * @param placement the placement name from the dashboard, for example `"add_server"`.
     * @param params values the placement rules can read as `params.<key>`.
     */
    @JvmStatic
    @JvmOverloads
    fun register(
        activity: Activity,
        placement: String,
        params: Map<String, Any?> = emptyMap(),
        feature: () -> Unit,
    ) {
        val current = core
        if (current == null) {
            notConfigured("register")
            activity.runOnUiThread { feature() }
            return
        }
        val reference = WeakReference(activity)
        val presenter = PaywallPresenter { sessionId ->
            val host = reference.get()
            if (host == null || host.isFinishing || host.isDestroyed) {
                false
            } else {
                host.startActivity(PaywallActivity.intent(host, sessionId))
                true
            }
        }
        current.register(presenter, placement, params, feature)
    }

    /**
     * The customer's [CustomerInfo]. Served from the cache while it is younger than five minutes
     * (see [TollwallOptions.customerInfoStalenessMillis]), otherwise read from the server. When
     * the server cannot be reached, the cached value is returned if there is one.
     *
     * @param forceRefresh ask the server even when the cache is fresh.
     * @throws TollwallException when there is no cached value and the server cannot be reached.
     */
    @JvmStatic
    suspend fun customerInfo(forceRefresh: Boolean = false): CustomerInfo =
        (core ?: throw TollwallException("not_configured", "Call Tollwall.configure() first")).customerInfo(forceRefresh)

    /**
     * Whether the customer has the entitlement [identifier] right now. Answers from the cache, so
     * it is safe on the main thread and works offline: an entitlement stays active until its
     * cached expiry plus a grace period (see [TollwallOptions.offlineGraceMillis]). Returns false
     * until the cache has loaded; observe [customerInfoFlow] to react when it does.
     */
    @JvmStatic
    fun hasEntitlement(identifier: String): Boolean = core?.activeEntitlements()?.contains(identifier) ?: false

    /**
     * Asks the stores again for the customer's purchases and returns the updated [CustomerInfo].
     *
     * @throws TollwallException when the server cannot be reached or refuses the request.
     */
    @JvmStatic
    suspend fun restore(): CustomerInfo =
        (core ?: throw TollwallException("not_configured", "Call Tollwall.configure() first")).restore()

    /**
     * A fresh link to the page where the customer manages or cancels subscriptions. The link is
     * valid for ten minutes and binds to the first browser that opens it: open it right away (or
     * use [openManageSubscriptions]) and do not store or share it.
     *
     * Works for anonymous customers and for signed-in customers with a user signature.
     *
     * @throws TollwallUserSignatureException when the customer is signed in and no valid user
     * signature was supplied (see [identify]).
     * @throws TollwallException when the server cannot be reached or refuses the request.
     */
    @JvmStatic
    suspend fun manageSubscriptionsUrl(): String =
        (core ?: throw TollwallException("not_configured", "Call Tollwall.configure() first")).manageSubscriptionsUrl()

    /**
     * Opens the customer's subscription page in a Custom Tab (see [manageSubscriptionsUrl]).
     * Returns at once; the link is fetched in the background.
     *
     * @param activity the activity to open the page from. Only held weakly.
     * @param onError called on the main thread when the link could not be made or opened, for
     * example with a [TollwallUserSignatureException].
     */
    @JvmStatic
    @JvmOverloads
    fun openManageSubscriptions(activity: Activity, onError: ((TollwallException) -> Unit)? = null) {
        val current = core
        if (current == null) {
            notConfigured("openManageSubscriptions")
            onError?.invoke(TollwallException("not_configured", "Call Tollwall.configure() first"))
            return
        }
        val reference = WeakReference(activity)
        current.scope.launch(current.main) {
            try {
                val url = current.manageSubscriptionsUrl()
                val host = reference.get()
                if (host != null && !host.isFinishing && !host.isDestroyed) {
                    CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(host, Uri.parse(url))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TollwallException) {
                onError?.invoke(e)
            } catch (e: Exception) {
                onError?.invoke(TollwallException("internal", e.message ?: "The page could not be opened", e))
            }
        }
    }

    /**
     * Handles the deep link a web checkout returns to (see [TollwallOptions.returnUrl]). Call it
     * with the intent of the activity that receives the link, or declare
     * [TollwallReturnActivity] for the link and let it do this.
     *
     * @return true when the intent was a TollWall return link and has been handled.
     */
    @JvmStatic
    fun handleDeepLink(intent: Intent?): Boolean {
        val current = core ?: return false
        val url = intent?.dataString ?: return false
        if (!current.handleReturnUrl(url)) return false
        // The browser tab sits on top of the paywall: bring the paywall back to the front.
        val session = current.activeSession()
        val app = appContext
        if (session != null && app != null) {
            try {
                app.startActivity(
                    PaywallActivity.intent(app, session.id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Could not return to the paywall", e)
            }
        }
        return true
    }

    @Volatile
    private var appContext: Context? = null

    internal fun session(id: String?): PaywallSession? = core?.session(id)

    internal fun options(): TollwallOptions? = core?.options

    private fun notConfigured(method: String) {
        android.util.Log.e(TAG, "$method() was called before Tollwall.configure()")
    }

    private fun writeLog(level: LogLevel, message: String, error: Throwable?) {
        when (level) {
            LogLevel.ERROR -> android.util.Log.e(TAG, message, error)
            LogLevel.WARN -> android.util.Log.w(TAG, message, error)
            LogLevel.INFO -> android.util.Log.i(TAG, message)
            else -> android.util.Log.d(TAG, message)
        }
    }

    /** One cache directory per key, so test and live data never mix. The key is not in the name. */
    private fun storageName(apiKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(apiKey.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /** The `device` scope of placement rules. Runs on the SDK's background dispatcher. */
    private fun deviceInfo(context: Context): Map<String, Any?> {
        val appVersion = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        } catch (e: Exception) {
            null
        }
        val locale = Locale.getDefault()
        return mapOf(
            "platform" to "android",
            "app_version" to appVersion,
            "sdk_version" to SDK_VERSION,
            "locale" to locale.toLanguageTag(),
            "country" to locale.country.takeIf { it.isNotEmpty() },
            "os_version" to Build.VERSION.RELEASE,
        )
    }
}
