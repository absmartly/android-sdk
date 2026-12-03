# Changelog

## Unreleased

The Android SDK has never been published: `com.absmartly.sdk:android-sdk` is not on Maven Central and the repository has no tags. The version is taken from the release tag (`v<version>`, see `.github/workflows/publish.yml`). The intended first tag is `v1.0.0`. After it, a release that changes behaviour customers can see gets a new minor version, with its notes in a new section here; released sections are not rewritten.

The notes below compare this release with `main` before it, which built against `com.absmartly.sdk:core-api:1.6.0`. Anyone who built `main` themselves should read them.

### Core dependency

- This release depends on `com.absmartly.sdk:core-api:1.10.0`, the Java SDK build for Android API 24 and later. 1.9.0 is the core release of [absmartly/java-sdk#22](https://github.com/absmartly/java-sdk/pull/22); 1.10.0 adds switchback serving and is otherwise backwards compatible with 1.9.0 (see "Switchbacks" below).

### Platform and toolchain

- **`minSdk` is 24 (Android 7.0) instead of 21.** Who moves: apps whose `minSdk` is below 24 cannot use this release; raise your app's `minSdk` to 24.
- The SDK is compiled against and targets Android 16 (`compileSdk` and `targetSdk` 36, from 34). A library's `targetSdk` does not apply to your app, and the AAR does not require a minimum `compileSdk` from your app. Apps that use the SDK can target API 36, which Google Play requires for new apps and updates from 31 August 2026.
- The SDK's manifest declares `android.permission.INTERNET`, so the Android build merges it into your app's manifest. Apps no longer need to declare it themselves (declaring it as well is harmless).
- Built with Android Gradle Plugin 8.13.2 and Gradle 8.14.8 (from 8.2.2 and 8.5). Building the SDK itself needs JDK 17 or later, and JDK 21 to run its unit tests on Android 16. This does not affect apps that use the SDK.
- The unit tests run on Android 7.0, 14, 15 and 16 (API 24, 34, 35 and 36) under Robolectric 4.18.1, instead of on API 33 only. The cross-SDK scenarios are pinned to one cross-sdk-tests commit and include the assignment-rule and semver scenarios 324-332.

### Known issues

- From the core (`core-api` 1.10.0; the JavaScript SDK 1.14 behaves the same way): a switchback reads its cluster once per period, at the first read of the experiment, `peekTreatment` and `peekVariableValue` included. If the cluster attribute changes after a peek and before the first exposing read in the same period, the exposure records the earlier cluster's variant, but the publish carries the new attribute value, and the collector resolves the exposure to the new cluster. Who is affected: only apps that receive switchback experiments and change a switchback's cluster attribute between a peek and the first exposing read in a period. Set the cluster attribute before the first read of the experiment in a period. This will be fixed in the core.
- After you set an attribute, a context re-checks the audience and assignment rules of every cached assignment on each later read, not just once, until the assignment is rebuilt. Results are correct, but each such read rebuilds the attribute map and re-evaluates the audience: about 0.6–1 µs and about 1.9 KB allocated per read, instead of about 50–60 ns and no allocation with `core-api` 1.6.0 (HotSpot, one strict-audience experiment; not measured on ART). This is in the core (`core-api` 1.7.0 and later, including 1.10.0, and `core-api-java6` 1.9.0 and later) and will be fixed there; the Android SDK picks the fix up with the core release that has it.

### Dependencies

- The SDK depends on `com.absmartly.sdk:core-api` 1.10.0 (from 1.6.0) and exposes it as an `api` dependency. Since core-api 1.8.0, its asynchronous methods (`waitUntilReadyAsync`, `publishAsync`, `refreshAsync`, `closeAsync`, `HTTPClient`, `ContextDataProvider`, `ContextEventHandler`) use the platform `java.util.concurrent.CompletableFuture` and `java.util.function` types instead of the streamsupport backport (`java8.util.concurrent.CompletableFuture`, `java8.util.function`), and `net.sourceforge.streamsupport:streamsupport-minifuture` is no longer a dependency.
  - Who moves: code that names `java8.util.concurrent.CompletableFuture` or other `java8.util` types, for example a variable holding the result of `waitUntilReadyAsync()` or a custom `HTTPClient` or `ContextEventHandler`. Replace the `java8.util` imports with `java.util.concurrent.CompletableFuture` and `java.util.function`; the methods are the same. Code that only chains calls (`thenAccept`, `exceptionally`) is unaffected.
  - Who moves: apps that also declare `com.absmartly.sdk:core-api-java6`. It contains the same classes as `core-api`, so keep only one: remove it, or exclude it with `exclude group: 'com.absmartly.sdk', module: 'core-api-java6'`.
- `androidx.appcompat:appcompat`, `com.google.android.material:material` and `org.conscrypt:conscrypt-android` are no longer dependencies. The SDK never used them. Who moves: apps that used them only through this SDK must declare them themselves. The platform's security provider works on every supported Android version; to use Conscrypt anyway, add it and pass `Conscrypt.newProvider()` to `ABSmartlyAndroid.Builder.securityProvider`.
- The SDK classes are compiled for Java 8 (class version 52) instead of main's Java 6 setting, which the JDK 17 toolchain that Android Gradle Plugin 8 requires can no longer compile. They use no lambdas or other features that need desugaring, and Android builds dex Java 8 class files at every supported API level, so apps need no change.
- `jackson-databind` is 2.13.5, the last line that works below Android API 26 (2.14 and later call `Constructor.getParameterCount()`, which API 24 and 25 lack). `core-api` 1.10.0 itself brings 2.13.4.2.
- `androidx.annotation:annotation` 1.11.0 (from 1.7.1) is a compile-time dependency only. Its annotations are not read at run time, so it no longer reaches your app, and neither does the `kotlin-stdlib` it depends on (1.7.1 brought `kotlin-stdlib` 1.7.10 into apps). Who moves: apps that used `androidx.annotation` or `kotlin-stdlib` only through this SDK must declare them themselves.

### Added

- `ABSmartlyAndroid`, the Android entry point, with `create(...)` and `builder()`. It creates the core SDK and a `SqliteAndroidLocalCache`, and closes both, its HTTP transport and its scheduler in `close()`.
- `ABSmartlyAndroid.Builder.applicationVersion`, sent as the `X-Application-Version` header when it is a whole number (1 to 18 digits after trimming) and as `0` otherwise, because the collector only accepts whole numbers.
- `ABSmartlyAndroid.Builder.securityProvider` for Android 6.0 and earlier.
- Holdouts, from the core: an experiment covered by a holdout gives control values and records no exposure of its own for units the holdout holds out, and every exposing read records each covering holdout's exposure. Two-arm and three-arm holdouts are supported; overrides and matching assignment rules take precedence over a holdout. Payloads without holdouts behave and publish exactly as before. See "Holdouts" in the README.
- Custom assignment rules and the `semver_eq`, `semver_gt`, `semver_gte`, `semver_lt` and `semver_lte` operators, from the core.
- Consumer ProGuard/R8 rules for the JSON model classes and Jackson, and `-dontwarn` rules for `org.conscrypt.Conscrypt`, `org.ietf.jgss.**` and `org.slf4j.impl.StaticLoggerBinder`, optional dependencies of the HTTP client and of slf4j that are not on Android. Without them, a minified (R8) app build failed with "Missing class".
- **Switchbacks**, from the core (`core-api` 1.10.0). An experiment served with `randomizationType: "switchback"` is assigned per cluster and time period instead of per unit: `getTreatment`, `peekTreatment`, `getVariableValue` and `peekVariableValue` return the variant of the current period, and one exposure is recorded per period. The cluster is the value of the attribute path the experiment links to one of the context's units. There is no new method to call. Holdouts never apply to a switchback. See "Switchback Experiments" in the README.
  - Who is affected: only apps that receive switchback experiments. With `core-api` 1.9.0 and earlier, a switchback experiment got sticky per-unit assignment on its `unitType`; now units get the period's cluster variant and exposures follow the schedule.
  - `Experiment.equals` and `hashCode` also compare the switchback fields (`switchbackClusters` in its declared order), and `Experiment.toString` lists them. Two `Experiment`s that differ only in these fields were equal before.
  - With a switchback in the context data, reads consult the device clock once per call to find the current period.
- README sections on the Android 15+ background network restriction (publish or close the context when the app leaves the foreground), HTTPS endpoints, Auto Backup of `absmartly.db`, and a temporary packaging exclude for `META-INF/DEPENDENCIES`.

### Changed

- **Assignment can change for running experiments.** These come from the core and match the JavaScript SDK:
  - Audience filters and assignment-rule conditions always evaluate with the configured `application` and `environment`, whatever `ContextConfig.setIncludeSystemAttributes` says. An attribute you set with the same name takes precedence. Before, a condition on `application` or `environment` saw a missing value unless you set the attribute yourself, so with a strict audience (`audienceStrict`) a unit whose application or environment matched got variant 0; it is now assigned normally. A condition that matches a missing value, such as a `null` check, may stop matching. The SDK does not provide `app_version` to conditions; set it as an attribute to target on it.
  - Audiences are re-evaluated when you set an attribute after a treatment was read. A unit that now matches (or stops matching) a strict audience moves between variant 0 and its assigned variant and is exposed again; with a non-strict audience the variant is kept but the exposure is queued again with the new `audienceMismatch`.
  - Unit UIDs with supplementary characters (emoji and other code points outside the Basic Multilingual Plane), for example `😀user` or `👨‍👩‍👧`, are hashed as standard UTF-8, like the other SDKs. They may be assigned a different variant than with `core-api` 1.6.0. ASCII and other Basic Multilingual Plane UIDs are unaffected.
- **Publish payload.** Every exposure carries `ruleOverride` (`true` for a rule-assigned exposure, `false` otherwise), as in the JavaScript SDK. With `setIncludeSystemAttributes(true)`, each publish also carries `sdk_name` (`absmartly-android-sdk`) and `sdk_version`; the configured application and environment are not published (the collector adds them), and no `app_version` is published unless you set it.
- **Agent identity.** Requests carry `X-Agent: absmartly-android-sdk/<version>` instead of the core's `absmartly-java-sdk`. The collector stores this value in the exported `agent` column, so a filter on `agent = 'absmartly-java-sdk'` no longer matches Android traffic. Contexts created through the core `ABSmartly` class directly still send `absmartly-java-sdk/<version>`.
- **Lifecycle (from the core).** `refresh()` on a context whose initial fetch failed is a successful no-op instead of fetching again; create a new context to retry. If the publish during `close()` fails, the events are kept and the context stays open so `close()` can be retried. A publish that fails keeps its events for the next publish.
- `SqliteAndroidLocalCache` no longer implements `com.absmartly.sdk.cache.LocalCache`. That interface does not exist in any published core release, so `main` did not compile as declared.
- `SqliteAndroidLocalCache.retrievePublishEvents()` returns events in insertion order and deletes them in the same transaction; `writeContextData` replaces the stored context in one transaction instead of adding a row, and `getContextData()` returns the newest one. A row that cannot be parsed is skipped (and logged without its content) instead of failing the read. The public `serializeEvent`, `deserializeEvent`, `serializeContext` and `deserializeContext` keep their contract: `null` round-trips through `"null"`, invalid JSON throws a `RuntimeException` whose cause is the Jackson exception, and a database error reaches the caller as the original `SQLiteException`.

### Fixed

- From the core (`core-api` 1.10.0): concurrent first calls to `getTreatment` or `getVariableValue` for the same experiment could each record an exposure; now only one is recorded.
