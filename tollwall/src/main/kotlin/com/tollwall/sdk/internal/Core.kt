package com.tollwall.sdk.internal

import com.tollwall.sdk.CustomerInfo
import com.tollwall.sdk.PaywallInfo
import com.tollwall.sdk.TollwallEvent
import com.tollwall.sdk.TollwallException
import com.tollwall.sdk.TollwallListener
import com.tollwall.sdk.TollwallOptions
import com.tollwall.sdk.TollwallUserSignatureException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Starts the paywall UI for a session. Returns false when it cannot (the activity is gone). */
internal fun interface PaywallPresenter {
    fun present(sessionId: String): Boolean
}

internal class Decision(val evaluation: Evaluation, val paywall: PaywallDef?, val failedOpen: Boolean = false)

/**
 * The SDK engine. No Android types: storage, network, clock, dispatchers and the UI are injected,
 * so everything here runs in JVM unit tests.
 *
 * Threading: mutable state is guarded by [lock]; disk and network run on [scope] (the IO
 * dispatcher); listener calls and feature callbacks run on [main].
 */
internal class Core(
    val apiKey: String,
    val options: TollwallOptions,
    private val store: KeyValueStore,
    http: HttpClient,
    private val clock: () -> Long,
    io: CoroutineDispatcher,
    val main: CoroutineDispatcher,
    private val deviceProvider: () -> Map<String, Any?>,
    clientHeaders: Map<String, String>,
    val log: Log,
    private val requestedUserId: String?,
    private val infoFlow: MutableStateFlow<CustomerInfo?>,
    private val listenerProvider: () -> TollwallListener?,
    private val newUuid: () -> String = { UUID.randomUUID().toString() },
    private val eventHub: EventHub = EventHub(),
) {
    val scope = CoroutineScope(SupervisorJob() + io)
    val api = Api(http, options.apiBaseUrl, apiKey, clientHeaders, log)

    private val lock = Any()
    private val loaded = CompletableDeferred<Unit>()
    private val events = EventQueue(store, clock)
    private val sessions = ConcurrentHashMap<String, PaywallSession>()

    // Guarded by lock.
    private var identity = Identity("", "")
    private var config: SdkConfig? = null
    private var configEtag: String? = null
    private var configFetchedAt = 0L
    private var customerFetchedAt = 0L
    private var device: Map<String, Any?> = emptyMap()
    private var flushJob: Job? = null
    private var flushImmediate = false

    /** The active entitlements last seen for the current customer; null before its first load. */
    private var lastSeenEntitlements: Set<String>? = null

    @Volatile private var lastFlushFailureAt = 0L

    @Volatile private var warnedSignatureRequired = false

    private val configMutex = Mutex()
    private val customerMutex = Mutex()
    private val identityMutex = Mutex()
    private val flushMutex = Mutex()

    private class Identity(var appUserId: String, var anonymousId: String) {
        var aliasPending: String? = null

        /** The customer's user signature, from identify() or the app's provider. Null for anonymous ids. */
        var userSignature: String? = null
        var identifyPending: Boolean = false
        val attributes = LinkedHashMap<String, Any?>()
        val pendingAttributes = LinkedHashMap<String, Any?>()
    }

    /** Loads the caches from disk, then syncs with the server. Returns immediately. */
    fun start() {
        scope.launch {
            try {
                load()
            } catch (e: Exception) {
                log.warn(e) { "Could not load the cache" }
            } finally {
                loaded.complete(Unit)
            }
            log.info { "Configured with ${Log.redactKey(apiKey)}" }
            syncIdentity()
            refreshConfig(force = false)
            refreshCustomer(force = false)
            flushEvents()
        }
    }

    // ---------------------------------------------------------------- loading and persistence

    private fun load() {
        val deviceInfo = try {
            JsonUtil.normalizeMap(deviceProvider())
        } catch (e: Exception) {
            emptyMap()
        }
        val saved = JsonUtil.parseObject(store.read(FILE_IDENTITY))
        val loadedIdentity: Identity
        var switched = false
        val savedAnonymous = saved?.string("anonymous_id")
        if (saved != null && savedAnonymous != null) {
            loadedIdentity = Identity(saved.string("app_user_id") ?: savedAnonymous, savedAnonymous)
            loadedIdentity.aliasPending = saved.string("alias_pending")
            loadedIdentity.identifyPending = saved.bool("identify_pending")
            loadedIdentity.userSignature = saved.string("user_signature")
            saved.obj("attributes")?.let { loadedIdentity.attributes.putAll(it) }
            saved.obj("pending_attributes")?.let { loadedIdentity.pendingAttributes.putAll(it) }
        } else {
            val anonymous = ANONYMOUS_PREFIX + newUuid()
            loadedIdentity = Identity(anonymous, anonymous)
            switched = true
        }
        val requested = requestedUserId?.takeIf { isValidUserId(it) }
        if (requestedUserId != null && requested == null) log.error { "Ignoring an invalid appUserId" }
        if (requested != null && requested != loadedIdentity.appUserId) {
            switchUser(loadedIdentity, requested)
            switched = true
        }

        val savedConfig = JsonUtil.parseObject(store.read(FILE_CONFIG))
        val parsedConfig = SdkConfig.parse(savedConfig?.string("body"))

        var info: CustomerInfo? = null
        var infoAt = 0L
        if (!switched || requested == null) {
            val savedCustomer = JsonUtil.parseObject(store.read(FILE_CUSTOMER))
            if (savedCustomer?.string("app_user_id") == loadedIdentity.appUserId) {
                info = CustomerInfo.fromMap(JsonUtil.parseObject(savedCustomer.string("body")))
                infoAt = (savedCustomer["fetched_at"] as? Double)?.toLong() ?: 0L
            }
        }

        synchronized(lock) {
            device = deviceInfo
            identity = loadedIdentity
            if (parsedConfig != null) {
                config = parsedConfig
                configEtag = savedConfig?.string("etag")
                configFetchedAt = (savedConfig?.get("fetched_at") as? Double)?.toLong() ?: 0L
            }
            customerFetchedAt = if (info != null) infoAt else 0L
            infoFlow.value = info
            lastSeenEntitlements = info?.activeEntitlements
        }
        if (switched) persistIdentity()
    }

    /** Points [target] at another customer. An anonymous customer is aliased into a named one. */
    private fun switchUser(target: Identity, appUserId: String) {
        val wasAnonymous = target.appUserId == target.anonymousId
        val toAnonymous = appUserId.startsWith(ANONYMOUS_PREFIX)
        if (!wasAnonymous) {
            // Another named customer: nothing carries over.
            target.attributes.clear()
            target.pendingAttributes.clear()
        }
        target.aliasPending = if (wasAnonymous && !toAnonymous) target.anonymousId else null
        target.userSignature = null // a signature belongs to one customer id
        target.identifyPending = true
        target.appUserId = appUserId
    }

    private fun persistIdentity() {
        val snapshot = synchronized(lock) {
            mapOf(
                "app_user_id" to identity.appUserId,
                "anonymous_id" to identity.anonymousId,
                "alias_pending" to identity.aliasPending,
                "identify_pending" to identity.identifyPending,
                "user_signature" to identity.userSignature,
                "attributes" to LinkedHashMap(identity.attributes),
                "pending_attributes" to LinkedHashMap(identity.pendingAttributes),
            )
        }
        store.write(FILE_IDENTITY, JsonUtil.stringify(snapshot))
    }

    // ---------------------------------------------------------------- identity

    fun userId(): String = synchronized(lock) { identity.appUserId }

    /**
     * The signature to send for [userId]: none for anonymous ids, otherwise the one given to
     * identify() or, failing that, whatever the app's provider returns (asked once, then kept).
     */
    suspend fun signatureFor(userId: String): String? {
        if (userId.startsWith(ANONYMOUS_PREFIX)) return null
        synchronized(lock) {
            if (identity.appUserId != userId) return null
            identity.userSignature?.let { return it }
        }
        val provider = options.userSignatureProvider ?: return null
        val provided = try {
            provider(userId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn(e) { "The user signature provider threw" }
            null
        }
        if (provided.isNullOrBlank()) return null
        val stored = synchronized(lock) {
            if (identity.appUserId == userId) {
                identity.userSignature = provided
                true
            } else {
                false
            }
        }
        if (stored) persistIdentity()
        return provided
    }

    /**
     * True when the project requires signed ids and there is none for [userId]: the request would
     * only be refused, so it is not sent and the SDK keeps working from its cache.
     */
    private fun blockedWithoutSignature(userId: String, signature: String?): Boolean {
        if (signature != null || userId.startsWith(ANONYMOUS_PREFIX)) return false
        if (synchronized(lock) { config?.signedUserIdsRequired } != true) return false
        if (!warnedSignatureRequired) {
            warnedSignatureRequired = true
            log.warn {
                "This project requires signed user ids, and there is no user signature for the current customer. " +
                    "Pass userSignature to Tollwall.identify() or set TollwallOptions.userSignatureProvider " +
                    "(compute it on your server). Using cached entitlements until then."
            }
        }
        return true
    }

    /** A refused signature never touches the cache; a stale one from the provider is asked for again. */
    private fun noteSignatureError(userId: String, error: Throwable) {
        if (!Api.isSignatureError(error)) return
        val code = (error as ApiException).code
        log.warn { "User signature problem ($code): cached entitlements are kept" }
        if (code == Api.CODE_SIGNATURE_INVALID && options.userSignatureProvider != null) {
            val cleared = synchronized(lock) {
                if (identity.appUserId == userId && identity.userSignature != null) {
                    identity.userSignature = null
                    true
                } else {
                    false
                }
            }
            if (cleared) persistIdentity()
        }
    }

    private fun signatureRequired(): ApiException = ApiException(
        401, Api.CODE_SIGNATURE_REQUIRED, "A user signature is required for this customer",
    )

    fun identify(appUserId: String, attributes: Map<String, Any?>, userSignature: String? = null) {
        if (!isValidUserId(appUserId)) {
            log.error { "identify: invalid appUserId, ignored" }
            return
        }
        val cleaned = cleanAttributes(attributes)
        scope.launch {
            loaded.await()
            var switched = false
            synchronized(lock) {
                if (identity.appUserId != appUserId) {
                    switchUser(identity, appUserId)
                    switched = true
                    customerFetchedAt = 0L
                    infoFlow.value = null
                    // lastSeenEntitlements stays: the new customer's first load is compared with
                    // what the app last saw, so a switch that changes access fires entitlements_changed.
                }
                if (!userSignature.isNullOrBlank() && !appUserId.startsWith(ANONYMOUS_PREFIX)) {
                    if (identity.userSignature != userSignature) {
                        identity.userSignature = userSignature
                        identity.identifyPending = true // tell the server again, now with proof
                    }
                }
                mergeAttributesLocked(cleaned)
            }
            if (switched) store.remove(FILE_CUSTOMER)
            persistIdentity()
            syncIdentity()
            refreshCustomer(force = false)
        }
    }

    fun setAttributes(attributes: Map<String, Any?>) {
        val cleaned = cleanAttributes(attributes)
        if (cleaned.isEmpty()) return
        scope.launch {
            loaded.await()
            synchronized(lock) { mergeAttributesLocked(cleaned) }
            persistIdentity()
            syncIdentity()
        }
    }

    /** Forgets the current customer and starts a new anonymous one (log out). */
    fun reset() {
        scope.launch {
            loaded.await()
            synchronized(lock) {
                val anonymous = ANONYMOUS_PREFIX + newUuid()
                identity = Identity(anonymous, anonymous)
                customerFetchedAt = 0L
                infoFlow.value = null
                // lastSeenEntitlements stays (see identify): signing out of a paid account is a change.
            }
            store.remove(FILE_CUSTOMER)
            persistIdentity()
            refreshCustomer(force = true)
        }
    }

    private fun mergeAttributesLocked(attributes: Map<String, Any?>) {
        for ((key, value) in attributes) {
            if (value == null) identity.attributes.remove(key) else identity.attributes[key] = value
            identity.pendingAttributes[key] = value
        }
    }

    /** Attribute values are string, number, boolean or null (null deletes the key). */
    private fun cleanAttributes(attributes: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for ((key, value) in attributes) {
            if (key.isEmpty() || key.length > 40) {
                log.warn { "Attribute key dropped (1 to 40 characters allowed)" }
                continue
            }
            out[key] = when (val v = JsonUtil.normalize(value)) {
                null, is Boolean, is Double -> v
                is String -> v.take(500)
                else -> v.toString().take(500)
            }
        }
        return out
    }

    private suspend fun syncIdentity() = identityMutex.withLock {
        class Snapshot(val userId: String, val alias: String?, val identify: Boolean, val attributes: Map<String, Any?>)
        val snapshot = synchronized(lock) {
            Snapshot(identity.appUserId, identity.aliasPending, identity.identifyPending, LinkedHashMap(identity.pendingAttributes))
        }
        if (!snapshot.identify && snapshot.attributes.isEmpty()) return@withLock
        val signature = signatureFor(snapshot.userId)
        if (blockedWithoutSignature(snapshot.userId, signature)) return@withLock // stays pending
        var done = false
        var body: String? = null
        try {
            body = if (snapshot.identify) {
                api.identify(snapshot.userId, snapshot.alias, snapshot.attributes, signature)
            } else {
                api.setAttributes(snapshot.userId, snapshot.attributes, signature)
            }
            done = true
        } catch (e: IOException) {
            log.debug { "Identity sync postponed: offline" }
        } catch (e: ApiException) {
            if (Api.isSignatureError(e)) {
                noteSignatureError(snapshot.userId, e) // stays pending until a signature works
            } else {
                log.warn { "Identity sync rejected: ${e.code}" }
                done = e.status in 400..499 && e.status != 429 // a retry would be rejected again
            }
        }
        if (!done) return@withLock
        synchronized(lock) {
            if (identity.appUserId == snapshot.userId) {
                if (snapshot.identify) {
                    identity.identifyPending = false
                    identity.aliasPending = null
                }
                for ((key, value) in snapshot.attributes) {
                    if (identity.pendingAttributes.containsKey(key) && identity.pendingAttributes[key] == value) {
                        identity.pendingAttributes.remove(key)
                    }
                }
            }
        }
        persistIdentity()
        if (body != null) applyCustomer(snapshot.userId, body)
    }

    // ---------------------------------------------------------------- config

    fun product(identifier: String): ProductDef? = synchronized(lock) { config?.products?.get(identifier) }

    /** Revalidates the project configuration. Returns true when a usable config is in memory. */
    private suspend fun refreshConfig(force: Boolean): Boolean = configMutex.withLock {
        val (etag, fresh) = synchronized(lock) {
            val has = config != null
            Pair(if (has) configEtag else null, has && clock() - configFetchedAt < options.configStalenessMillis)
        }
        if (fresh && !force) return@withLock true
        try {
            when (val response = api.config(etag)) {
                is ConfigResponse.NotModified -> {
                    val body = JsonUtil.parseObject(store.read(FILE_CONFIG))?.string("body")
                    synchronized(lock) { configFetchedAt = clock() }
                    if (body != null) persistConfig(body, etag)
                }
                is ConfigResponse.Fresh -> {
                    val parsed = SdkConfig.parse(response.body)
                    if (parsed == null) {
                        log.warn { "The configuration could not be read" }
                    } else {
                        synchronized(lock) {
                            config = parsed
                            configEtag = response.etag
                            configFetchedAt = clock()
                        }
                        persistConfig(response.body, response.etag)
                    }
                }
            }
        } catch (e: IOException) {
            log.debug { "Configuration refresh failed: offline" }
        } catch (e: ApiException) {
            if (e.status == 401) log.error { "The API key ${Log.redactKey(apiKey)} was rejected" } else log.warn { "Configuration refresh failed: ${e.code}" }
        }
        synchronized(lock) { config != null }
    }

    private fun persistConfig(body: String, etag: String?) {
        store.write(FILE_CONFIG, JsonUtil.stringify(mapOf("etag" to etag, "fetched_at" to clock().toDouble(), "body" to body)))
    }

    // ---------------------------------------------------------------- customer

    /** Re-reads the customer when the cache is stale (or [force]). Returns the failure, if any. */
    private suspend fun refreshCustomer(force: Boolean): Exception? = customerMutex.withLock {
        val (userId, fresh) = synchronized(lock) {
            Pair(identity.appUserId, infoFlow.value != null && clock() - customerFetchedAt < options.customerInfoStalenessMillis)
        }
        if (fresh && !force) return@withLock null
        val signature = signatureFor(userId)
        if (blockedWithoutSignature(userId, signature)) return@withLock signatureRequired()
        try {
            applyCustomer(userId, api.customer(userId, signature))
            null
        } catch (e: IOException) {
            log.debug { "Customer refresh failed: offline" }
            e
        } catch (e: ApiException) {
            if (Api.isSignatureError(e)) noteSignatureError(userId, e) else log.warn { "Customer refresh failed: ${e.code}" }
            e
        }
    }

    /** One direct read for [userId], ignoring staleness. Null when it fails. */
    suspend fun fetchCustomer(userId: String): CustomerInfo? = try {
        applyCustomer(userId, api.customer(userId, signatureFor(userId)))
    } catch (e: IOException) {
        null
    } catch (e: ApiException) {
        noteSignatureError(userId, e)
        null
    }

    fun refreshCustomerSoon() {
        scope.launch { refreshCustomer(force = true) }
    }

    /**
     * Stores a CustomerInfo response for [userId] when that is still the current customer.
     * Returns the parsed object either way; null when the body is not a CustomerInfo.
     */
    fun applyCustomer(userId: String, body: String): CustomerInfo? {
        val info = CustomerInfo.fromMap(JsonUtil.parseObject(body), userId) ?: return null
        val changed: Boolean
        val entitlementsChanged: Boolean
        synchronized(lock) {
            if (identity.appUserId != userId) return info
            customerFetchedAt = clock()
            changed = infoFlow.value?.copy(asOf = null) != info.copy(asOf = null)
            infoFlow.value = info
            val previous = lastSeenEntitlements
            entitlementsChanged = previous != null && previous != info.activeEntitlements
            lastSeenEntitlements = info.activeEntitlements
        }
        store.write(
            FILE_CUSTOMER,
            JsonUtil.stringify(mapOf("app_user_id" to userId, "fetched_at" to clock().toDouble(), "body" to body)),
        )
        if (changed) notify { it.onCustomerInfoUpdated(info) }
        if (entitlementsChanged) emitEvent("entitlements_changed", null)
        return info
    }

    /**
     * Entitlements that grant access right now, from the cache. An entitlement the server reported
     * as active stays active until its cached expiry plus the offline grace; a fresh answer from
     * the server always replaces the cache, so the grace only matters while it is unreachable.
     */
    fun activeEntitlements(): Set<String> {
        val info = infoFlow.value ?: return emptySet()
        val now = clock()
        val out = LinkedHashSet<String>()
        for (identifier in info.activeEntitlements) {
            val expiresAt = info.entitlements[identifier]?.expiresAt?.time
            if (expiresAt == null || now < expiresAt + options.offlineGraceMillis) out.add(identifier)
        }
        return out
    }

    suspend fun customerInfo(forceRefresh: Boolean): CustomerInfo {
        val failure = scope.async {
            loaded.await()
            refreshCustomer(forceRefresh)
        }.await()
        infoFlow.value?.let { return it }
        throw toPublic(failure ?: IOException("No customer information"))
    }

    suspend fun restore(): CustomerInfo {
        val result = scope.async {
            loaded.await()
            val userId = userId()
            try {
                val info = applyCustomer(userId, api.restore(userId, signatureFor(userId)))
                    ?: throw ApiException(200, "internal", "Unexpected restore response")
                track("restore", null, null)
                notify { it.onRestoreCompleted(info) }
                Result.success(info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                noteSignatureError(userId, e)
                Result.failure(e)
            }
        }.await()
        return result.getOrElse { throw toPublic(it) }
    }

    /**
     * Mints a manage link for the current customer (`POST .../manage-session`). The link is
     * short-lived and binds to the first browser that opens it, so open it right away.
     */
    suspend fun manageSubscriptionsUrl(): String {
        val result = scope.async {
            loaded.await()
            val userId = userId()
            try {
                val url = api.manageSession(userId, signatureFor(userId)).string("url")
                if (url == null || !PaywallUrls.isHttps(url)) throw ApiException(201, "internal", "Manage session without a URL")
                Result.success(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                noteSignatureError(userId, e)
                Result.failure(e)
            }
        }.await()
        return result.getOrElse { throw toPublic(it) }
    }

    // ---------------------------------------------------------------- placements

    /** Evaluates [placement] for the current customer (spec section 4). Never throws. */
    suspend fun decide(placement: String, params: Map<String, Any?>): Decision {
        loaded.await()
        var hasConfig = synchronized(lock) { config != null }
        if (!hasConfig) {
            // First run: wait briefly for the configuration, then fail open.
            hasConfig = awaitWithTimeout { refreshConfig(force = false) } ?: synchronized(lock) { config != null }
            if (!hasConfig) {
                log.warn { "No configuration available: \"$placement\" is allowed" }
                return Decision(Evaluation(Outcome.ALLOW, null, null, null), null, failedOpen = true)
            }
        } else if (synchronized(lock) { clock() - configFetchedAt >= options.configStalenessMillis }) {
            scope.launch { refreshConfig(force = false) }
        }

        if (infoFlow.value == null) awaitWithTimeout { refreshCustomer(force = false) }
        var evaluation = evaluate(placement, params)
        val stale = synchronized(lock) { clock() - customerFetchedAt >= options.customerInfoStalenessMillis }
        if (stale) {
            if (evaluation.outcome == Outcome.PAYWALL) {
                // Before asking for money, make sure the customer did not buy elsewhere.
                awaitWithTimeout { refreshCustomer(force = false) }
                evaluation = evaluate(placement, params)
            } else {
                scope.launch { refreshCustomer(force = false) }
            }
        }
        val paywall = evaluation.paywallId?.let { id -> synchronized(lock) { config?.paywalls?.get(id) } }
        return Decision(evaluation, paywall)
    }

    private fun evaluate(placement: String, params: Map<String, Any?>): Evaluation {
        val active = activeEntitlements()
        return synchronized(lock) {
            Evaluator.evaluate(
                placement = config?.placements?.get(placement),
                activeEntitlements = active,
                params = params,
                user = LinkedHashMap(identity.attributes),
                device = device,
                appUserId = identity.appUserId,
            )
        }
    }

    /** Runs [block] on the SDK scope and waits for it at most the configured request timeout. */
    private suspend fun <T> awaitWithTimeout(block: suspend () -> T): T? {
        val deferred = scope.async { block() }
        return withTimeoutOrNull(options.requestTimeoutMillis) { deferred.await() }
    }

    /**
     * The gate. Decides for [placement] and either runs [feature] or presents the paywall, in
     * which case [feature] runs once the customer is entitled (or closes a paywall that is not
     * gated). [feature] is always called on the main dispatcher.
     */
    fun register(presenter: PaywallPresenter, placement: String, params: Map<String, Any?>, feature: () -> Unit) {
        val normalized = JsonUtil.normalizeMap(params)
        scope.launch(main) {
            val decision = try {
                decide(placement, normalized)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(e) { "Placement evaluation failed: \"$placement\" is allowed" }
                Decision(Evaluation(Outcome.ALLOW, null, null, null), null, failedOpen = true)
            }
            val evaluation = decision.evaluation
            val userId = userId()
            track(
                "placement_registered", userId,
                mapOf(
                    "placement" to placement, "rule_id" to evaluation.ruleId, "variant_id" to evaluation.variantId,
                    "paywall_id" to evaluation.paywallId, "params" to normalized.takeIf { it.isNotEmpty() },
                ),
            )
            log.info { "register(\"$placement\") -> ${evaluation.outcome}" }
            when (evaluation.outcome) {
                Outcome.ALLOW -> feature()
                Outcome.HOLDOUT -> {
                    track(
                        "holdout", userId,
                        mapOf("placement" to placement, "rule_id" to evaluation.ruleId, "variant_id" to evaluation.variantId),
                    )
                    feature()
                }
                Outcome.PAYWALL -> {
                    val paywall = decision.paywall
                    if (paywall == null || !PaywallUrls.isOnHost(paywall.url, options.paywallHost)) {
                        log.error { "Paywall ${evaluation.paywallId} is not usable: \"$placement\" is allowed" }
                        feature()
                        return@launch
                    }
                    present(presenter, placement, evaluation, paywall, userId, feature)
                }
            }
        }
    }

    private fun present(
        presenter: PaywallPresenter,
        placement: String,
        evaluation: Evaluation,
        paywall: PaywallDef,
        userId: String,
        feature: () -> Unit,
    ) {
        for (existing in sessions.values) {
            if (existing.everAttached) {
                log.info { "A paywall is already open: register(\"$placement\") ignored" }
                return
            }
            sessions.remove(existing.id) // never reached the screen
        }
        val session = PaywallSession(
            id = newUuid(),
            core = this,
            userId = userId,
            info = PaywallInfo(placement, paywall.id, evaluation.ruleId, evaluation.variantId, paywall.gated),
            paywall = paywall,
            url = PaywallUrls.build(paywall.url, apiKey, userId, placement, options.returnUrl),
            feature = feature,
        )
        sessions[session.id] = session
        val shown = try {
            presenter.present(session.id)
        } catch (e: Exception) {
            log.error(e) { "The paywall could not be started" }
            false
        }
        if (!shown) sessions.remove(session.id)
    }

    fun session(id: String?): PaywallSession? = if (id == null) null else sessions[id]

    fun activeSession(): PaywallSession? = sessions.values.firstOrNull { !it.finished }

    fun sessionFinished(session: PaywallSession) {
        sessions.remove(session.id)
        flushSoon(0)
    }

    /**
     * Handles the web checkout return deep link. Returns false when [url] is not the configured
     * return URL.
     */
    fun handleReturnUrl(url: String?): Boolean {
        val outcome = PaywallUrls.returnOutcome(url, options.returnUrl) ?: return false
        val session = activeSession()
        if (session != null) session.browserReturned(outcome.ifEmpty { null }) else refreshCustomerSoon()
        return true
    }

    // ---------------------------------------------------------------- events

    /** Queues an analytics event. Null fields are left out. */
    fun track(name: String, userId: String?, fields: Map<String, Any?>?) {
        val event = LinkedHashMap<String, Any?>()
        event["name"] = name
        event["at"] = IsoTime.format(clock())
        fields?.forEach { (key, value) -> if (value != null) event[key] = value }
        val params = event["params"]
        if (params != null && JsonUtil.stringify(params).toByteArray(Charsets.UTF_8).size > MAX_EVENT_PARAMS_BYTES) {
            log.debug { "Event \"$name\": params over 1 kB were left out" }
            event.remove("params")
        }
        emitEvent(name, fields)
        scope.launch {
            loaded.await()
            events.add(userId ?: userId(), event)
            val offline = clock() - lastFlushFailureAt < FLUSH_BACKOFF_MILLIS
            flushSoon(if (events.size() >= FLUSH_AT && !offline) 0 else FLUSH_DELAY_MILLIS)
        }
    }

    /** Schedules one flush; calls made while one is already waiting are folded into it. */
    fun flushSoon(delayMillis: Long) {
        synchronized(lock) {
            if (flushJob?.isActive == true) {
                if (delayMillis > 0 || flushImmediate) return
                flushJob?.cancel() // a delayed flush is waiting: replace it with an immediate one
            }
            flushImmediate = delayMillis <= 0
            flushJob = scope.launch {
                if (delayMillis > 0) delay(delayMillis)
                synchronized(lock) { flushImmediate = true } // running: nothing left to hurry up
                flushEvents()
                // Events that arrived while the last batch was on the wire get their own flush.
                val more = events.size() > 0 && clock() - lastFlushFailureAt >= FLUSH_BACKOFF_MILLIS
                synchronized(lock) { flushJob = null }
                if (more) flushSoon(FLUSH_DELAY_MILLIS)
            }
        }
    }

    private suspend fun flushEvents() = flushMutex.withLock {
        while (true) {
            val batch = events.peek() ?: break
            try {
                // Any 2xx is final, also a 202 that reports dropped events: those are never sent again.
                api.events(batch.userId, batch.entries.map { it.event }, signatureFor(batch.userId))
                events.remove(batch)
            } catch (e: IOException) {
                lastFlushFailureAt = clock()
                events.prune()
                break
            } catch (e: ApiException) {
                if (e.status in 400..499 && e.status != 429) {
                    log.warn { "Events rejected (${e.code}): dropped" }
                    events.remove(batch) // never retry a batch the server refuses
                } else {
                    lastFlushFailureAt = clock()
                    break
                }
            }
        }
    }

    fun pendingEventCount(): Int = events.size()

    /**
     * Hands an event to the app's event listeners (spec section 8.3) on the main dispatcher. Only
     * the flat, non-personal properties go out; `entitlements` is added where the spec asks.
     */
    fun emitEvent(name: String, fields: Map<String, Any?>?) {
        if (eventHub.isEmpty) return
        val properties = LinkedHashMap<String, Any>()
        for (key in EventHub.PROPERTY_KEYS) {
            when (val value = fields?.get(key)) {
                is String, is Number, is Boolean -> properties[key] = value
            }
        }
        EventHub.environment(apiKey)?.let { properties["environment"] = it }
        if (name in EVENTS_WITH_ENTITLEMENTS) properties["entitlements"] = activeEntitlements().sorted().joinToString(",")
        val event = TollwallEvent(name, properties)
        scope.launch(main) { eventHub.dispatch(event, log) }
    }

    // ---------------------------------------------------------------- listener

    fun listener(): TollwallListener? = listenerProvider()

    /** Calls the app's listener on the main dispatcher. A throwing listener is logged. */
    fun notify(call: (TollwallListener) -> Unit) {
        val listener = listenerProvider() ?: return
        scope.launch(main) {
            try {
                call(listener)
            } catch (e: Exception) {
                log.error(e) { "The listener threw" }
            }
        }
    }

    fun toPublic(error: Throwable): TollwallException = when (error) {
        is TollwallException -> error
        is ApiException -> if (Api.isSignatureError(error)) {
            TollwallUserSignatureException(
                error.code,
                if (error.code == Api.CODE_SIGNATURE_REQUIRED) {
                    "TollWall needs a user signature for this customer. Pass userSignature to Tollwall.identify() or set " +
                        "TollwallOptions.userSignatureProvider; compute it on your server, never in the app."
                } else {
                    "TollWall rejected the user signature of this customer. It must be hex(HMAC-SHA256(signing secret, " +
                        "appUserId)), computed on your server for exactly this id and environment."
                },
                error,
            )
        } else {
            TollwallException(error.code, error.message ?: "Request failed", error)
        }
        is IOException -> TollwallException("network", "TollWall could not be reached", error)
        else -> TollwallException("internal", error.message ?: "Unexpected error", error)
    }

    internal companion object {
        const val ANONYMOUS_PREFIX = "\$tw_anon:"
        const val FILE_IDENTITY = "identity.json"
        const val FILE_CONFIG = "config.json"
        const val FILE_CUSTOMER = "customer.json"
        const val FLUSH_AT = 20
        const val FLUSH_DELAY_MILLIS = 5_000L
        const val FLUSH_BACKOFF_MILLIS = 30_000L
        const val MAX_EVENT_PARAMS_BYTES = 1_000

        private val EVENTS_WITH_ENTITLEMENTS = setOf("entitlements_changed", "purchase_complete", "restore")

        private val RESERVED = setOf("null", "none", "unknown", "anonymous", "guest", "0", "-1")

        /** The spec's app_user_id rules, so a bad id fails here and not on every request. */
        fun isValidUserId(id: String): Boolean =
            id.isNotEmpty() && id.length <= 100 && id == id.trim() && !id.contains('/') &&
                id.none { it.isISOControl() } && id.lowercase() !in RESERVED
    }
}
