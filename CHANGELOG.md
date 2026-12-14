# Changelog

All notable changes to the TollWall Android SDK. Versions follow [Semantic Versioning](https://semver.org).

## 0.3.1

- `entitlements_changed` now also fires when `identify` or `reset` switches to a customer whose
  active entitlements differ from what the app last saw (SPEC §8.3), like the web and Flutter SDKs.
- The `entitlements` property lists the ids sorted, so the same set always reads the same.

## 0.3.0

- **Event hook**: `Tollwall.onEvent(listener)` returns a `TollwallSubscription`. The listener gets
  each analytics event as a `TollwallEvent(name, properties)` on the main thread, so apps can
  forward TollWall events to their own analytics. Exceptions in listeners are caught. New
  client-only event `entitlements_changed`. See "Use your own analytics" in the README.
- **Microsoft Clarity**: `ClarityAdapter(sendCustomEvent, setCustomTag)` sends events as
  `tollwall_<name>` with `tollwall_<key>` custom tags. No Clarity dependency.

## 0.2.1

- Reads each product's `play_store_product_id` from the configuration (null when the project has not
  set one or the API is older), ready for Google Play Billing. No behavior change.

## 0.2.0

Follows the API's security review. Source compatible with 0.1.0 apart from the deprecation.

- **Manage links**: `Tollwall.manageSubscriptionsUrl()` and `Tollwall.openManageSubscriptions(activity)`
  mint a short-lived link (`POST /v1/sdk/customers/:id/manage-session`) and open it in a Custom Tab.
- **Deprecated**: `CustomerInfo.managementUrl` is always null (the API no longer returns it) and
  will be removed in the next version. New: `CustomerInfo.hasActiveSubscription`.
- **Signed user ids**: `Tollwall.identify(appUserId, attributes, userSignature)` and
  `TollwallOptions.userSignatureProvider`; the signature is sent as `X-Tollwall-User-Signature`
  with every request for a signed-in customer. It must be computed on your server.
  `TollwallUserSignatureException` for `user_signature_required` / `invalid_user_signature`;
  cached entitlements are kept. With `signed_user_ids_required` and no signature the SDK warns
  once and works from its cache.
- **Events**: a `202 { accepted, dropped }` answer is final (dropped events are never retried);
  params over 1 kB are left out; batches stay under 128 kB.
- An empty CustomerInfo (project at its new-customer cap) is a customer without entitlements.
- Paywall screen: the page background now runs edge to edge under the system bars (the page gets
  the insets as padding), and the test purchase sheet runs under the navigation bar.
- Sample app: "Manage subscription" button, readable status bar icons.

## 0.1.0

First release.

- `Tollwall.configure`, `identify`, `setAttributes`, `reset`.
- `Tollwall.register`: on-device placement evaluation (shared fixtures), fail-open when TollWall
  was never reachable, offline decisions from the disk cache.
- Hosted paywall in a hardened WebView (`PaywallActivity`) with native loading and error states.
- Purchases: built-in test store (native "Test purchase" sheet) and Stripe web checkout in a
  Custom Tab with a return deep link.
- `customerInfo`, `customerInfoFlow`, `hasEntitlement`, `restore`, `handleDeepLink`, `TollwallListener`.
- Analytics events, batched and persisted.
- Not included yet: Google Play Billing.
