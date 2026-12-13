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
    implementation("com.github.TritonAgency:tollwall-android:v0.1.0")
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
| `identify(appUserId, attributes = emptyMap())` | Switches to a signed-in customer. An anonymous customer's purchases move to it. Retried until the server accepts it. |
| `setAttributes(map)` | Customer attributes (`user.<key>` in placement rules). String, number or boolean; `null` deletes a key. |
| `reset()` | Signs out: forgets the customer and starts a new anonymous one. |
| `register(activity, placement, params = emptyMap()) { feature }` | The gate. Runs `feature` or shows the paywall (see below). `feature` runs on the main thread, at most once. |
| `suspend customerInfo(forceRefresh = false): CustomerInfo` | The customer's entitlements and purchases. Cached for 5 minutes; falls back to the cache when offline. |
| `customerInfoFlow: StateFlow<CustomerInfo?>` | The cached `CustomerInfo`, updated on every read from the server. |
| `hasEntitlement(identifier): Boolean` | From the cache. Stays true offline until the cached expiry plus a 3-day grace. |
| `suspend restore(): CustomerInfo` | Re-reads the customer's purchases from the stores. |
| `handleDeepLink(intent): Boolean` | Handles the web checkout return link. |
| `listener: TollwallListener?` | Paywall presented / dismissed, purchase started / completed / canceled / failed, restore, customer info updated. Called on the main thread. |
| `isConfigured`, `SDK_VERSION` | |

`TollwallOptions`: `logLevel` (default `WARN`), `returnUrl`, `customerInfoStalenessMillis` (5 min),
`configStalenessMillis` (5 min), `offlineGraceMillis` (3 days), `requestTimeoutMillis` (5 s),
`apiBaseUrl`, `paywallHost`.

`CustomerInfo`: `appUserId`, `environment`, `entitlements` (by identifier: `active`,
`productIdentifier`, `store`, `periodType`, `purchasedAt`, `expiresAt`, `willRenew`),
`activeEntitlements`, `purchases`, `managementUrl`, `asOf`.

Errors from the suspend functions are `TollwallException(code, message)`: an API error code such
as `product_not_found`, `network` when the service cannot be reached, or `not_configured`.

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
  are batched, persisted and sent in the background. The queue is bounded (200 events, 7 days).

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
- **Not included yet**: Google Play Billing.

## Sample app

`sample/` is a small Compose app with two gated buttons, wired to a public test key (test store
only). `./gradlew :sample:installDebug` runs it; `sample/src/androidTest` holds the emulator
end-to-end test that buys through the paywall against the live test environment.

## Development

```sh
./gradlew :tollwall:testDebugUnitTest :tollwall:lintRelease :tollwall:assembleRelease
./gradlew :sample:connectedDebugAndroidTest   # needs an emulator and network access
```

## License

[MIT](LICENSE). Copyright (c) 2026 Triton Agency.
