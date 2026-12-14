# TollWall Android SDK

Paywalls and entitlements for Android apps, powered by [TollWall](https://tollwall.com).
You define products, paywalls and placements in the TollWall dashboard; the app wraps each paid
feature in one call and TollWall decides whether to show a paywall, takes the purchase and
answers "what does this customer own right now".

- Kotlin, minSdk 24, no Play Services needed
- Decides on-device from a cached configuration: instant, and it works offline
- Fails open: if TollWall was never reachable, the feature runs
- Hosted paywall in a hardened WebView, edge to edge, follows the system dark mode
- Built-in test store for development, Stripe web checkout in a Custom Tab
- MIT licensed

## Install

The SDK is published through [JitPack](https://jitpack.io/#TritonAgency/tollwall-android).

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") { content { includeGroup("com.github.TritonAgency") } }
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.github.TritonAgency:tollwall-android:v0.3.1")
}
```

## Quickstart

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Tollwall.configure(
            context = this,
            apiKey = "tw_pk_test_...",           // the project's public SDK key
            appUserId = null,                    // null = anonymous customer, created once and persisted
            options = TollwallOptions(returnUrl = "myapp://tollwall"),
        )
    }
}
```

Gate a feature. The lambda is the feature; it runs when the customer may use it:

```kotlin
Tollwall.register(activity, "add_server", mapOf("server_count" to servers.size)) {
    saveServer()
}
```

Show the customer's status:

```kotlin
val info by Tollwall.customerInfoFlow.collectAsState()
val isPro = info?.activeEntitlements?.contains("pro") == true

if (Tollwall.hasEntitlement("pro")) { /* from the cache, safe on the main thread */ }
```

Sign in, sign out, restore:

```kotlin
Tollwall.identify("user_123", mapOf("plan" to "team"))   // the anonymous customer is aliased
Tollwall.reset()                                         // sign out: a new anonymous customer
val info = Tollwall.restore()                            // suspend
```

Let the customer manage or cancel a subscription:

```kotlin
Tollwall.openManageSubscriptions(activity) { error -> /* TollwallException, main thread */ }
val url = Tollwall.manageSubscriptionsUrl()   // suspend; valid 10 minutes, open it right away
```

### Customer ids and user signatures

A public key ships inside the app, so anyone can extract it: with a key alone, the `appUserId` is
the only credential. Whoever knows a customer's id can read that customer's entitlements. Use ids
that cannot be guessed, or sign them.

- Anonymous ids (`$tw_anon:<uuid>`, made by the SDK) are unguessable and need nothing.
- Do not use emails, usernames or sequential numbers as `appUserId` unless you sign them.
- A **user signature** is `hex(HMAC-SHA256(signing secret, appUserId))`. **Your server** computes
  it (the signing secret comes from the TollWall dashboard) and hands it to the app after sign-in.
  Never compute it on the device: the signing secret must never ship inside an app.

```kotlin
Tollwall.identify("user_123", userSignature = signatureFromYourServer)

// or let the SDK ask when it needs one (called off the main thread, result remembered):
TollwallOptions(userSignatureProvider = { appUserId -> myApi.tollwallSignature(appUserId) })
```

The SDK sends the signature as `X-Tollwall-User-Signature` with every request for that customer.
A project can require signatures for all signed-in ids. When a signature is missing or wrong, the
SDK keeps working from its cache (cached entitlements are never wiped), logs one clear warning,
and the suspend functions throw `TollwallUserSignatureException`. A manage link for a signed-in
customer always needs a valid signature.

### Return deep link (web checkout)

When a product is sold through Stripe, checkout opens in a Custom Tab and returns to your app
through a deep link. Add the link as an allowed return URL prefix in the TollWall dashboard, pass
it as `TollwallOptions.returnUrl`, and declare the SDK's receiver for it:

```xml
<activity android:name="com.tollwall.sdk.TollwallReturnActivity" android:exported="true">
    <intent-filter>
        <action android:name="android.intent.action.VIEW" />
        <category android:name="android.intent.category.DEFAULT" />
        <category android:name="android.intent.category.BROWSABLE" />
        <data android:scheme="myapp" android:host="tollwall" />
    </intent-filter>
</activity>
```

If one of your own activities receives the link instead, pass its intent on:
`Tollwall.handleDeepLink(intent)` (returns `true` when the link was TollWall's).

Without a return URL the SDK still works: it re-reads the customer when the user comes back from
the browser.

## API reference

Everything is on the `Tollwall` object and safe to call from the main thread.

| Call | What it does |
|---|---|
| `configure(context, apiKey, appUserId = null, options = TollwallOptions())` | Sets the SDK up. Returns at once; caches load and refresh in the background. |
| `identify(appUserId, attributes = emptyMap(), userSignature = null)` | Switches to a signed-in customer. An anonymous customer's purchases move to it. Retried until the server accepts it. |
| `setAttributes(map)` | Customer attributes (`user.<key>` in placement rules). String, number or boolean; `null` deletes a key. |
| `reset()` | Signs out: forgets the customer and starts a new anonymous one. |
| `register(activity, placement, params = emptyMap()) { feature }` | The gate. Runs `feature` or shows the paywall (see below). `feature` runs on the main thread, at most once. |
| `suspend customerInfo(forceRefresh = false): CustomerInfo` | The customer's entitlements and purchases. Cached for 5 minutes; falls back to the cache when offline. |
| `customerInfoFlow: StateFlow<CustomerInfo?>` | The cached `CustomerInfo`, updated on every read from the server. |
| `hasEntitlement(identifier): Boolean` | From the cache. Stays true offline until the cached expiry plus a 3-day grace. |
| `suspend restore(): CustomerInfo` | Re-reads the customer's purchases from the stores. |
| `suspend manageSubscriptionsUrl(): String` | A fresh, short-lived link to the customer's subscription page. |
| `openManageSubscriptions(activity, onError = null)` | Fetches that link and opens it in a Custom Tab. |
| `handleDeepLink(intent): Boolean` | Handles the web checkout return link. |
| `onEvent(listener): TollwallSubscription` | Analytics events for your own tools (see [Use your own analytics](#use-your-own-analytics)). |
| `listener: TollwallListener?` | Paywall presented / dismissed, purchase started / completed / canceled / failed, restore, customer info updated. Called on the main thread. |
| `isConfigured`, `SDK_VERSION` | |

`TollwallOptions`: `logLevel` (default `WARN`), `returnUrl`, `customerInfoStalenessMillis` (5 min),
`configStalenessMillis` (5 min), `offlineGraceMillis` (3 days), `requestTimeoutMillis` (5 s),
`userSignatureProvider`, `apiBaseUrl`, `paywallHost`.

`CustomerInfo`: `appUserId`, `environment`, `entitlements` (by identifier: `active`,
`productIdentifier`, `store`, `periodType`, `purchasedAt`, `expiresAt`, `willRenew`),
`activeEntitlements`, `purchases`, `hasActiveSubscription`, `asOf`. (`managementUrl` is deprecated
and always null: the API no longer hands out permanent manage links; use `manageSubscriptionsUrl()`.)

Errors from the suspend functions are `TollwallException(code, message)`: an API error code such
as `product_not_found`, `network` when the service cannot be reached, or `not_configured`.
`TollwallUserSignatureException` (codes `user_signature_required`, `invalid_user_signature`) is the
subclass for signature problems.

### What `register` decides

1. The placement is evaluated on the device against the cached project configuration, the
   customer's active entitlements, `params`, the customer attributes and the device
   (`platform`, `app_version`, `sdk_version`, `locale`, `country`). The algorithm is the same in
   every TollWall SDK and is tested against shared fixtures.
2. No matching rule, an unknown placement or a holdout: the feature runs.
3. A matching rule with a paywall: the paywall opens. A purchase or restore that grants an
   entitlement closes it and runs the feature. Closing it runs the feature only when the paywall
   is not gated.
4. No configuration at all (first start with no network): the feature runs. The SDK never locks
   a customer out because TollWall cannot be reached.
5. The paywall page fails to load: a native error state offers "Try again" and "Not now". It
   never grants a gated feature and never traps the customer.

When the cached customer is older than five minutes and the decision would be a paywall, the SDK
re-reads the customer first (bounded by `requestTimeoutMillis`), so someone who bought on another
device is not asked again.

## Paywall and purchase sequence

```
app                     SDK                         pay.tollwall.com        api.tollwall.com
 |  register(placement)  |                                 |                       |
 |---------------------->| evaluate (cached config)        |                       |
 |                       | PaywallActivity: WebView loads  |                       |
 |                       |-------- GET /p/<paywall>?pk&user&embed=webview&placement ------->|
 |                       |<------- TollwallAndroid.postMessage({type:"ready"}) ----|        |
 |                       |<------- {type:"purchase", product_identifier} ----------|        |
 |                       |-------- POST /v1/sdk/checkout ----------------------------------->|
 |                       |   store "test":   native "Test purchase" sheet                   |
 |                       |-------- POST /v1/sdk/purchases/test ----------------------------->|
 |                       |   store "stripe": Custom Tab -> Stripe -> return deep link       |
 |                       |-------- GET /v1/sdk/customers/<id> (poll, up to ~60 s) ---------->|
 |                       | entitlement active: close the paywall                            |
 |<---- feature() -------|                                                                  |
```

- The page talks to the SDK through `window.TollwallAndroid.postMessage(json)` with
  `ready`, `purchase`, `restore`, `close` and `open_url`; the SDK answers with
  `window.tollwall.receive({ type: "state", purchasing, error })`.
- Test keys (`tw_pk_test_...`) buy through the built-in test store: a native sheet, clearly
  labeled TEST, with "Simulate purchase" and "Cancel". No real charge is ever made.
- WebView hardening: JavaScript on (the page is one inline script), file and content access off,
  mixed content blocked, navigation locked to `https://pay.tollwall.com`; other links and
  `open_url` open outside the app, https only.
- Analytics events (`placement_registered`, `paywall_open`, `paywall_close`, `paywall_decline`,
  `holdout`, `purchase_start`, `purchase_cancel`, `purchase_fail`, `purchase_complete`, `restore`)
  are batched, persisted and sent in the background. The queue is bounded (200 events, 7 days),
  event params over 1 kB are left out, and events the server drops at a project's daily cap are
  never sent again.

## Use your own analytics

`Tollwall.onEvent` hands you every analytics event the SDK sees, so you can forward it to any tool
from the app itself. It can be called before `configure`, and returns a subscription to cancel.

```kotlin
val subscription = Tollwall.onEvent { event ->
    myAnalytics.track("tollwall_${event.name}", event.properties)
}
// later: subscription.cancel()
```

- Called on the main thread, after the SDK has handled the event. An exception in your listener is
  caught and logged; it never blocks a paywall or a purchase.
- `event.name`: the events above plus `entitlements_changed` (the customer's active entitlements
  changed since the SDK last saw them; not sent for a customer's first load).
- `event.properties`: flat strings, numbers and booleans, absent when unknown: `placement`,
  `paywall_id`, `variant_id`, `rule_id`, `product_identifier`, `environment` (`test` or `live`),
  and `entitlements` (active ids, comma-separated) on `entitlements_changed`, `purchase_complete`
  and `restore`. No customer id or other personal data.

**Microsoft Clarity**: pass the two functions of the Clarity SDK your app already includes.
TollWall does not depend on Clarity.

```kotlin
Tollwall.onEvent(
    ClarityAdapter(
        sendCustomEvent = { Clarity.sendCustomEvent(it) },
        setCustomTag = { key, value -> Clarity.setCustomTag(key, value) },
    ),
)
```

For each event it sets every property as the custom tag `tollwall_<key>` (at most 255 characters),
then sends the custom event `tollwall_<name>`, for example `tollwall_purchase_complete`.

Server-side destinations such as Umami are forwarded by TollWall's servers and need nothing in the app.

## Good to know

- **Networking** uses `HttpURLConnection`: a handful of small JSON calls do not justify adding
  OkHttp to every app that embeds the SDK.
- **Dependencies**: `kotlinx-coroutines-android`, `androidx.browser` (Custom Tabs), `androidx.core`.
- **Storage**: `files/tollwall/` in the app's private storage (configuration with its ETag, the
  customer, the anonymous id, queued events). One directory per API key.
- **Logging**: tag `Tollwall`, level from `TollwallOptions.logLevel`. API keys are logged as
  prefix plus the last 4 characters only.
- **R8 / ProGuard**: consumer rules ship with the library; nothing to add.
- **Dark mode**: the paywall follows the system setting in apps that target API 33 or higher.
- **Not included yet**: Google Play Billing. The configuration already carries each product's Google
  Play product id (`play_store_product_id`), which the SDK reads for it.

## Sample app

`sample/` is a small Compose app with two gated buttons, wired to a public test key (test store
only). `./gradlew :sample:installDebug` runs it; `sample/src/androidTest` holds the emulator
end-to-end test that buys through the paywall against the live test environment.

## Verified on device

Exercised by hand (adb-driven) on an emulator running Android 16 (API 36) with the system
WebView 133.0.6943.137, 1080x2400, against the live test environment. Screenshots are in
[`docs/screenshots/device/`](docs/screenshots/device/).

Version 0.2.0:

- Fresh anonymous customer: `add_server` opens the paywall; the page background runs edge to
  edge under the status and navigation bars, the content stays clear of them; light and dark.
- Plan, button, native test purchase sheet (runs under the navigation bar, padded by its inset),
  "Simulate purchase": the paywall closes, the feature runs, the customer is entitled.
- Sheet "Cancel" returns to the paywall; back closes the paywall without running the feature.
- `openManageSubscriptions` for the anonymous customer who bought a test subscription:
  `manage-session` answers 201 and the page opens in a Custom Tab with the subscription and its
  cancel button.
- Events: every `POST /v1/sdk/events` answered 200.

Version 0.1.0 (unchanged code paths):

- First launch with the network off (no cached configuration): `register` fails open and runs the feature.
- After killing and relaunching the app: still entitled from the cache, no paywall.
- Airplane mode, relaunch: still entitled, both placements run, no crash.
- After clearing the app data: a new anonymous customer is gated again.
- Paywall opened with the network off (configuration cached): native error state; "Try again"
  loads the page once the network is back; "Not now" closes without running the feature.

Not exercised on a device: Stripe checkout in a Custom Tab and the return deep link (the demo
project has no Stripe key), the restore button of the page, and signed user ids (unit tests only).

![Paywall, light](docs/screenshots/device/03-paywall-light.png)
![Paywall, dark](docs/screenshots/device/04-paywall-dark.png)
![Test purchase sheet](docs/screenshots/device/05-test-purchase-sheet.png)
![Manage subscription](docs/screenshots/device/11-manage-subscription.png)

## Development

```sh
./gradlew :tollwall:testDebugUnitTest :tollwall:lintRelease :tollwall:assembleRelease
./gradlew :sample:connectedDebugAndroidTest   # needs an emulator and network access
```

## License

[MIT](LICENSE). Copyright (c) 2026 Triton Agency.
