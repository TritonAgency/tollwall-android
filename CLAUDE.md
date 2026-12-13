# tollwall-android: notes for agents

The Android SDK for TollWall. The contract is the TollWall system spec (sections 4 and 5: SDK API,
placement evaluation, hosted paywalls and the page bridge). If the SDK and the spec disagree, the
spec wins; never change a JSON field name, an event name or the placement algorithm here alone.

## Layout

- `tollwall/`: the library (`com.tollwall.sdk`, minSdk 24, Java 17).
  - `Tollwall.kt`: the public facade (an `object`). Keep the public API small; document every
    public symbol with KDoc.
  - `PaywallActivity.kt`: the paywall screen (WebView, loading and error states, test purchase
    sheet). It renders a `PaywallSession` and holds no state of its own.
  - `internal/`: everything else, with no Android imports, so it runs in JVM unit tests:
    `Core` (engine: cache, identity, decisions, events), `PaywallSession` (checkout state machine),
    `Evaluator` (placement evaluation), `Api` + `Http` (network), `Store` (disk), `Config` (models,
    URL rules, bridge messages), `JsonUtil`.
- `sample/`: a Compose app on a public test key, plus the emulator end-to-end test.
- `tollwall/src/test/resources/fixtures/placements.json`: the shared placement fixtures, copied
  verbatim from the API repo. Never edit them here; copy a new version and note the source commit
  in `fixtures/SOURCE`.

## Rules

- `internal/` stays free of `android.*` imports. Android pieces are injected (`KeyValueStore`,
  `HttpClient`, dispatchers, clock).
- Inside the SDK, JSON is plain Kotlin values (`Map`, `List`, `String`, `Double`, `Boolean`, null).
  `org.json` is used only in `JsonUtil`.
- Fail open: when there is no cached config and no network, `register` runs the feature. A paywall
  that fails to load never grants a gated feature and never traps the customer.
- No work on the main thread, no Activity references held strongly, no secrets or full API keys in
  logs (`Log.redactKey`).
- WebView: JavaScript on, file and content access off, no mixed content, navigation locked to the
  paywall host, `open_url` https only. Do not loosen these.
- Dependencies stay minimal: coroutines, `androidx.browser`, `androidx.core`.
- US English. No AI attribution in commits or PRs. Never push to `main`; PR and squash merge.

## Commands

```sh
./gradlew :tollwall:testDebugUnitTest :tollwall:lintRelease :tollwall:assembleRelease
./gradlew :sample:connectedDebugAndroidTest   # needs an emulator and network
```

Release: bump `tollwall.version` in `gradle.properties`, update `CHANGELOG.md`, merge, tag
`vX.Y.Z`, then open `https://jitpack.io/#TritonAgency/tollwall-android` and check the build log.
