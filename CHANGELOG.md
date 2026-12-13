# Changelog

All notable changes to the TollWall Android SDK. Versions follow [Semantic Versioning](https://semver.org).

## Unreleased

- Sample app: readable status bar icons (`enableEdgeToEdge`). No library change.
- Docs: "Verified on device" section and emulator screenshots (Android 16 / API 36, WebView 133).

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
