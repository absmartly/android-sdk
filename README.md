# ABsmartly Android SDK

A/B Smartly - Android SDK

## Architecture

The A/B Smartly Android SDK is a **thin wrapper** around the [A/B Smartly Java SDK](https://github.com/absmartly/java-sdk). All core functionality -- including experiment evaluation, variant assignment, context management, event tracking, and HTTP client operations -- is delegated to the Java SDK.

The Android SDK provides Android-specific components:
- **SqliteAndroidLocalCache**: An Android-optimized local cache implementation using SQLite for persisting context data and publish events
- Android-specific dependency management, ProGuard/R8 consumer rules, and configuration

For the full core API reference, please refer to the [Java SDK documentation](https://github.com/absmartly/java-sdk).

## Compatibility

The A/B Smartly Android SDK is compatible with Android 7.0 and later (API level 24+). It is compiled against Android 16 (API level 36), its unit tests run under Robolectric on API levels 24, 34, 35 and 36, and apps that use it can target API level 36.

The SDK declares the `android.permission.INTERNET` permission in its own manifest, and the Android build merges it into your app's manifest, so you do not need to add it yourself.

## Installation

#### Gradle

To install the ABsmartly Android SDK, place the following in your `build.gradle` and replace `{VERSION}` with the latest SDK version available in MavenCentral.

```gradle
dependencies {
    implementation 'com.absmartly.sdk:android-sdk:{VERSION}'
}
```

The SDK brings in the Java SDK core as `com.absmartly.sdk:core-api`, the Java SDK build for Android API level 24 and later. Its asynchronous methods return the platform `java.util.concurrent.CompletableFuture`. Do not also depend on `com.absmartly.sdk:core-api-java6`: both artifacts contain the same classes, so the build fails with duplicate classes, and mixing versions fails at run time. If another dependency brings in `core-api-java6`, exclude it:

```gradle
configurations.all {
    exclude group: 'com.absmartly.sdk', module: 'core-api-java6'
}
```

#### HTTP Client

The SDK sends its requests with `AndroidHTTPClient`, which runs on the platform's `HttpURLConnection`. Apache HttpClient, which the Java SDK's `DefaultHTTPClient` uses, is not a dependency of the Android SDK. `AndroidHTTPClient` takes the same `DefaultHTTPClientConfig` as `DefaultHTTPClient` and sends the same requests, with the same retries, redirects and timeouts and the same response mapping; its Javadoc lists the transport-level differences.

With the Java SDK directly, pass an `AndroidHTTPClient`, or your own `HTTPClient` implementation, to `Client.create(clientConfig, httpClient)`. Do not call `Client.create(clientConfig)` or `ABSmartly.builder()`: they create a `DefaultHTTPClient`, which fails with `NoClassDefFoundError` because Apache HttpClient is not on the classpath. For the same reason, a ProGuard rule that keeps all of `com.absmartly.**` makes R8 report the missing Apache classes; keep `com.absmartly.android.**` and `com.absmartly.sdk.json.**` instead.

#### ProGuard / R8 Rules

The Android SDK ships with consumer ProGuard rules that are automatically applied when building your release APK. These rules ensure the JSON model classes used for serialization/deserialization are preserved, and silence warnings about an optional class of the logging library that is not on Android. If you encounter issues, verify the following rules are active:

```proguard
-keep class com.absmartly.sdk.json.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-dontwarn org.slf4j.impl.StaticLoggerBinder
```

#### Network Security

Use an `https://` endpoint. The SDK's `HttpURLConnection` follows your app's cleartext policy (`android:usesCleartextTraffic` or a network security configuration), but Android enforces that policy on a best-effort basis, so do not rely on it to stop an `http://` endpoint.

#### Auto Backup

The SDK stores cached context data and publish events in the SQLite database `absmartly.db` in your app's database directory. Android Auto Backup includes app databases by default, so this database, which holds unit identifiers, is backed up and restored to other devices unless you exclude it. To exclude it, add this rule to your backup configuration. Android 12 and later read `android:dataExtractionRules` (add the rule to both its `<cloud-backup>` and `<device-transfer>` sections) only for apps that target API level 31 or later; apps that target API level 30 or lower, and every app on Android 11 and earlier, use `android:fullBackupContent`. If your app sets both, add the rule to both. A `database` rule also covers the database's journal files.

```xml
<exclude domain="database" path="absmartly.db" />
```

## Getting Started

Please follow the [installation](#installation) instructions before trying the following code.

### Initialization

This example assumes an API Key, an Application, and an Environment have been created in the A/B Smartly web console.

#### Recommended: ABSmartlyAndroid Wrapper (Android Entry Point)

`ABSmartlyAndroid` is the recommended Android entry point. It creates the Java SDK and a `SqliteAndroidLocalCache` in a single step, so you don't need to configure each component separately. The cache is not used by the SDK automatically; access it with `getCache()`.

```java
import com.absmartly.android.sdk.ABSmartlyAndroid;

final ABSmartlyAndroid sdk = ABSmartlyAndroid.builder()
    .endpoint("https://your-company.absmartly.io/v1")
    .apiKey("YOUR-API-KEY")
    .application("android-app")
    .environment("production")
    .applicationVersion(BuildConfig.VERSION_NAME) // optional, e.g. "2.4.1"
    .context(getApplicationContext())
    .build();
```

Or using the static factory method:

```java
final ABSmartlyAndroid sdk = ABSmartlyAndroid.create(
    "https://your-company.absmartly.io/v1",
    "YOUR-API-KEY",
    "android-app",
    "production",
    getApplicationContext()
);
```

`ABSmartlyAndroid` delegates `createContext` and `createContextWith` to the underlying Java SDK, closes both the Java SDK and the cache in `close()`, and exposes `getCache()` to access the `SqliteAndroidLocalCache` directly. Call `getSdk()` to access the underlying `ABSmartly` Java SDK instance for advanced use cases.

`applicationVersion` is optional. It is sent as the `X-Application-Version` header when it is a whole number such as `42`; any other version, such as `2.4.1`, is sent as `0` there because the collector only accepts whole numbers. The SDK does not make it available to audience filters or assignment rules: to target on the app version, set an `app_version` attribute yourself (see [semver operators](#semver-operators)).

`ABSmartlyAndroid` identifies itself to the collector with `X-Agent: absmartly-android-sdk/<version>` (`ABSmartlyAndroid.AGENT`), so the backend can tell which SDK and version sent events. Contexts created with the Java SDK directly send the Java SDK's agent, `absmartly-java-sdk/<version>`, instead.

#### Advanced Configuration (Java SDK directly)

For advanced use cases where you need full control over the Client and configuration. Pass the HTTP client explicitly (see [HTTP Client](#http-client)):

```java
import com.absmartly.sdk.*;
import com.absmartly.android.sdk.AndroidHTTPClient;

final ClientConfig clientConfig = ClientConfig.create()
    .setEndpoint("https://your-company.absmartly.io/v1")
    .setAPIKey("YOUR-API-KEY")
    .setApplication("android-app")
    .setEnvironment("production");

final Client absmartlyClient = Client.create(clientConfig, AndroidHTTPClient.create());

final ABSmartlyConfig sdkConfig = ABSmartlyConfig.create()
    .setClient(absmartlyClient);

final ABSmartly sdk = ABSmartly.create(sdkConfig);
```

#### Initializing with SqliteAndroidLocalCache manually

If you are using the Java SDK directly, you can create the SQLite cache alongside it. `ABSmartlyConfig` has no cache setting, so the cache is not used by the SDK automatically: the `ContextDataProvider` and `ContextEventHandler` are still the defaults created from the `Client`. Read and write the cache yourself (see [SqliteAndroidLocalCache](#sqliteandroidlocalcache)), or plug it into your own `ContextDataProvider`/`ContextEventHandler` implementations via `setContextDataProvider()`/`setContextEventHandler()`.

```java
import com.absmartly.sdk.*;
import com.absmartly.android.sdk.AndroidHTTPClient;
import com.absmartly.android.sdk.cache.SqliteAndroidLocalCache;

final SqliteAndroidLocalCache cache = new SqliteAndroidLocalCache(getApplicationContext());

final ClientConfig clientConfig = ClientConfig.create()
    .setEndpoint("https://your-company.absmartly.io/v1")
    .setAPIKey("YOUR-API-KEY")
    .setApplication("android-app")
    .setEnvironment("production");

final Client absmartlyClient = Client.create(clientConfig, AndroidHTTPClient.create());

final ABSmartlyConfig sdkConfig = ABSmartlyConfig.create()
    .setClient(absmartlyClient);

final ABSmartly sdk = ABSmartly.create(sdkConfig);

// When you are done with the SDK, close both. ABSmartly.close() closes the Client;
// the cache is a SQLiteOpenHelper and must be closed separately. Close the cache in a
// finally block so it is released even if sdk.close() throws.
try {
    sdk.close();
} finally {
    cache.close();
}
```

`ABSmartlyAndroid` creates the Java SDK and the cache together and closes both in its `close()` (the cache is closed even if closing the Java SDK fails). It does not plug the cache into the SDK either: the SDK still uses its default `ContextDataProvider` and `ContextEventHandler`, so use `getCache()` to read and write cached data yourself.

#### Custom Security Provider

The SDK uses the platform's default security provider for HTTPS, which works on every supported Android version. To use a different provider, for example [Conscrypt](https://github.com/google/conscrypt) bundled with your app, pass it to the builder:

```java
import org.conscrypt.Conscrypt;

final ABSmartlyAndroid sdk = ABSmartlyAndroid.builder()
    .endpoint("https://your-company.absmartly.io/v1")
    .apiKey("YOUR-API-KEY")
    .application("android-app")
    .environment("production")
    .securityProvider(Conscrypt.newProvider())
    .context(getApplicationContext())
    .build();
```

With the Java SDK directly, create the *Client* instance as follows:

```java
import com.absmartly.sdk.*;
import com.absmartly.android.sdk.AndroidHTTPClient;
import org.conscrypt.Conscrypt;

final ClientConfig clientConfig = ClientConfig.create()
    .setEndpoint("https://your-company.absmartly.io/v1")
    .setAPIKey("YOUR-API-KEY")
    .setApplication("android-app")
    .setEnvironment("production");

final DefaultHTTPClientConfig httpClientConfig = DefaultHTTPClientConfig.create()
    .setSecurityProvider(Conscrypt.newProvider());

final AndroidHTTPClient httpClient = AndroidHTTPClient.create(httpClientConfig);

final Client absmartlyClient = Client.create(clientConfig, httpClient);

final ABSmartlyConfig sdkConfig = ABSmartlyConfig.create()
    .setClient(absmartlyClient);

final ABSmartly sdk = ABSmartly.create(sdkConfig);
```

**SDK Options**

| Config                  | Type                              | Required? |   Default   | Description                                                                                                                                                                   |
| :---------------------- | :-------------------------------- | :-------: | :---------: | :---------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| endpoint                | `String`                          |  &#9989;  | `null`      | The URL to your API endpoint. Most commonly `"https://your-company.absmartly.io/v1"`                                                                                          |
| apiKey                  | `String`                          |  &#9989;  | `null`      | Your API key, which can be found on the Web Console.                                                                                                                          |
| environment             | `String`                          |  &#9989;  | `null`      | The environment of the platform where the SDK is installed. Environments are created on the Web Console and should match the available environments in your infrastructure.   |
| application             | `String`                          |  &#9989;  | `null`      | The name of the application where the SDK is installed. Applications are created on the Web Console and should match the applications where your experiments will be running. |
| timeout                 | `int`                             |  &#10060; | `3000`      | HTTP connection timeout in milliseconds                                                                                                                                        |
| retries                 | `int`                             |  &#10060; | `5`         | Maximum number of retry attempts for failed HTTP requests                                                                                                                      |
| contextEventLogger      | `ContextEventLogger`              |  &#10060; | `null`      | Callback to handle SDK events (ready, exposure, goal, etc.)                                                                                                                   |
| contextDataProvider     | `ContextDataProvider`             |  &#10060; | auto        | Custom provider for context data (advanced usage)                                                                                                                             |
| contextEventHandler     | `ContextEventHandler`             |  &#10060; | auto        | Custom handler for publishing events (advanced usage)                                                                                                                         |
| variableParser          | `VariableParser`                  |  &#10060; | auto        | Custom parser for experiment variables (advanced usage)                                                                                                                       |
| audienceDeserializer    | `AudienceDeserializer`            |  &#10060; | auto        | Custom deserializer for audience data (advanced usage)                                                                                                                        |

## Creating a New Context

The examples in this README build maps with `HashMap` rather than `Map.of()`, which is a Java 9 API only available on Android 11 (API 30) and later, while this SDK supports API 24+.

### Synchronously

```java
final ContextConfig contextConfig = ContextConfig.create()
    .setUnit("device_id", "device-unique-id");

final Context context = sdk.createContext(contextConfig)
    .waitUntilReady();
```

### Asynchronously

On Android, context creation must happen off the main thread. Use the asynchronous API to avoid blocking the UI:

```java
final ContextConfig contextConfig = ContextConfig.create()
    .setUnit("device_id", "device-unique-id");

sdk.createContext(contextConfig)
    .waitUntilReadyAsync()
    .thenAccept(ctx -> {
        runOnUiThread(() -> {
            // safe to update UI here
        });
    });
```

### With Pre-fetched Data

Creating a context involves a round-trip to the A/B Smartly event collector. You can avoid repeating the round-trip by re-using data previously retrieved, for example from a server-side SDK:

```java
final ContextConfig contextConfig = ContextConfig.create()
    .setUnit("device_id", "device-unique-id");

final Context context = sdk.createContextWith(contextConfig, prefetchedContextData);
assert(context.isReady()); // no need to wait
```

### Refreshing the Context with Fresh Experiment Data

For long-running contexts, the context is usually created once when the application starts. However, any experiments started after the context was created will not be triggered. To mitigate this, use `setRefreshInterval()` on the context config.

```java
final ContextConfig contextConfig = ContextConfig.create()
    .setUnit("device_id", "device-unique-id")
    .setRefreshInterval(TimeUnit.HOURS.toMillis(4)); // every 4 hours
```

Alternatively, call `refresh()` manually:

```java
context.refresh();
```

### Setting Extra Units

You can add additional units to a context by calling `setUnit()` or `setUnits()`. For example, when a user logs in to your application, you may want to add a user-level unit to the context. Note that **you cannot override an already set unit type** as that would be a change of identity, and will throw an exception. In this case, you must create a new context instead.

```java
context.setUnit("db_user_id", "1000013");

final Map<String, String> units = new HashMap<>();
units.put("db_user_id", "1000013");
context.setUnits(units);
```

## Basic Usage

### Selecting a Treatment

```java
if (context.getTreatment("exp_test_experiment") == 0) {
    // user is in control group (variant 0)
} else {
    // user is in treatment group
}
```

### Treatment Variables

```java
final Object variable = context.getVariableValue("my_variable", "default");
```

### Peek at Treatment Variants

Although generally not recommended, it is sometimes necessary to peek at a treatment or variable without triggering an exposure. The SDK provides `peekTreatment()` for that purpose.

```java
if (context.peekTreatment("exp_test_experiment") == 0) {
    // user is in control group (variant 0)
} else {
    // user is in treatment group
}
```

#### Peeking at Variables

```java
final Object variable = context.peekVariableValue("my_variable", "default");
```

### Overriding Treatment Variants

During development, it is useful to force a treatment for an experiment. This can be achieved with `setOverride()` and/or `setOverrides()`. These methods can be called before the context is ready.

```java
context.setOverride("exp_test_experiment", 1);

final Map<String, Integer> overrides = new HashMap<>();
overrides.put("exp_test_experiment", 1);
overrides.put("exp_another_experiment", 0);
context.setOverrides(overrides);
```

## Advanced

### Context Attributes

Attributes can be set before the context is ready.

```java
context.setAttribute("user_agent", "Android/12");

final Map<String, Object> attributes = new HashMap<>();
attributes.put("customer_age", "new_customer");
context.setAttributes(attributes);
```

### System Attributes

Audience filters and assignment-rule conditions always see the configured `application` and `environment` as attributes, so an audience such as `environment == "production"` matches without any setup. An attribute you set yourself with the same name takes precedence, including one set after a treatment was read (the cached assignment is re-checked). These names are not real attributes: they are not published (the collector adds the application and environment to every event itself) and `getAttributes()` does not return them. The SDK does not provide `app_version`; an `app_version` attribute you set yourself is evaluated and published like any other attribute.

With `setIncludeSystemAttributes(true)`, every publish also carries these attributes:

| Attribute     | Value                                                    |
|:--------------|:---------------------------------------------------------|
| `sdk_name`    | `absmartly-android-sdk`                                  |
| `sdk_version` | The Android SDK version (`ABSmartlyAndroid.SDK_VERSION`) |

Their `setAt` is the time of the earliest exposure or goal in the publish. One is not sent when you set an attribute with the same name yourself. They are disabled by default.

```java
final ContextConfig contextConfig = ContextConfig.create()
    .setUnit("session_id", "5ebf06d8cb5d8137290c4abb64155584fbdb64d8")
    .setIncludeSystemAttributes(true);
```

### Assignment Rules

Experiments can carry ordered assignment rules, configured in the Web Console. The first rule whose conditions match the context's attributes (and whose environments, if any, include the configured environment) decides the variant, ahead of audience targeting, traffic allocation and custom assignments:

- an `assign` rule gives a fixed variant;
- a `split` rule randomizes the unit over the rule's own percentages.

Rule-assigned exposures are flagged `ruleOverride` so they can be excluded from analysis. `setOverride()` still wins over every rule. If the first matching rule's variant is out of range, or its split does not have one percentage per variant, normal assignment applies. Rule evaluation needs no SDK configuration; set the attributes the conditions refer to.

```java
context.setAttribute("country", "US");
final int treatment = context.getTreatment("exp_test_experiment"); // the matching rule's variant
```

### Holdouts

A holdout keeps a share of units out of a group of experiments, to measure their combined effect. Holdouts are configured in the Web Console and arrive with the context data; the SDK needs no configuration and has no holdout-specific methods.

- A unit that a holdout holds out of an experiment gets variant `0` from `getTreatment()` and the control variant's values from `getVariableValue()`, and the experiment queues no exposure of its own. Audience, traffic, full-on and custom assignments are not applied to it.
- A unit that is not held out is assigned normally.
- Either way, an exposing call (`getTreatment()` or `getVariableValue()`) on a covered experiment also queues an exposure for each of its holdouts, with the holdout's id and name and the arm the unit is in. Each holdout is exposed once per context and unit type, however many experiments it covers, and again only after a refresh changes the holdout's iteration. The `peek` methods queue nothing.
- An experiment covered by several holdouts is held out if any of them holds the unit out.
- A two-arm holdout holds units in arm 0 out of every experiment it covers. A three-arm holdout also holds units in arm 1 out of the experiments that are not full-on. The number of arms comes from the holdout's split.
- `setOverride()` and a matching assignment rule both take precedence over a holdout; the holdout's exposure is still queued.
- A holdout is resolved with the covered experiment's unit type, so set that unit on the context.

```java
// exp_checkout is covered by a holdout that holds this unit out.
context.getTreatment("exp_checkout");                       // 0, the control variant
context.getVariableValue("button.color", "blue");           // the control variant's value
context.publish();                                          // one exposure: the holdout's
```

### Switchback Experiments

Switchback experiments need no new API: `getTreatment`, `peekTreatment` and the variable methods return the variant for the current time period, and the SDK emits one exposure per period while time moves forward. A switchback is clustered by attribute: the experiment links one or more unit types to an attribute path, so set those units and attributes on the context. The first linked unit whose attribute holds a value serves the experiment, and that value is its cluster; linked units without a value are skipped. If no linked unit gives a value, the units that give one disagree, or the value is outside the experiment's allowed values, the context gets the control variant and records no exposure, unless an override (`setOverride()`) is set for the experiment: the override still applies and is exposed. Holdouts do not apply to switchbacks. Assignment rules do apply, ahead of the time schedule.

The cluster is read once per period, by the first `getTreatment`, `peekTreatment` or variable read of the experiment in that period, and later reads in the same period return the same variant. If you change a switchback's cluster attribute after a `peek` read and before the first exposing read in the same period, the exposure carries the variant of the earlier cluster, while the published attributes identify the new one, and the collector attributes the exposure to the new cluster. The JavaScript and Java SDKs behave the same way. Set the cluster attribute before the first read of the experiment in a period.

```java
final Map<String, Object> store = new HashMap<>();
store.put("region", "lisbon");

context.setUnit("store_id", "store-0042");
context.setAttribute("store", store);
final int treatment = context.getTreatment("exp_switchback_pricing");
```

The period is computed from the device clock, so a device whose clock is wrong is served the variant of the period its clock shows. See the Java SDK's [SWITCHBACK.md](https://github.com/absmartly/java-sdk/blob/v1.10.0/SWITCHBACK.md) for the serving rules.

### Semver Operators

Audience filters and rule conditions can compare versions with `semver_eq`, `semver_gt`, `semver_gte`, `semver_lt` and `semver_lte`, for example `app_version >= 2.4.0`. A leading `v` and build metadata are ignored, missing parts count as `0` (`1.2` equals `1.2.0`), and a pre-release ranks below its release (`2.4.0-beta.1 < 2.4.0`).

Comparison is permissive, matching the JavaScript and Java SDKs: a non-numeric part is compared as text and ranks above any number, so an `app_version` of `"unknown"` or `"1.x"` satisfies `semver_gte` against `"2.4.0"`. Only a missing value, a value that is not a string, number or boolean, or one with an empty version core (`""`, `"v"`, `"+build"`) never matches. Make sure the `app_version` attribute you set holds a real version when targeting on it:

```java
context.setAttribute("app_version", BuildConfig.VERSION_NAME);
```

### Tracking Goals

Goals are created in the A/B Smartly web console.

```java
final Map<String, Object> properties = new HashMap<>();
properties.put("item_count", 1);
properties.put("total_amount", 1999.99);
context.track("payment", properties);
```

### Publishing Pending Data

Sometimes it is necessary to ensure all events have been published to the A/B Smartly collector before proceeding. You can explicitly call `publish()` or `publishAsync()`.

```java
context.publish();
```

### Finalizing

The `close()` and `closeAsync()` methods will ensure all events have been published to the A/B Smartly collector, like `publish()`, and will also "seal" the context, throwing an error if any method that could generate an event is called.

`close()` blocks until pending events have been published, so only call it off the main thread. On the main thread (for example in `onDestroy()`), use `closeAsync()` and handle failures on the returned future:

```java
// Background thread
context.close();

// Main thread
context.closeAsync()
    .exceptionally(ex -> {
        Log.e("ABSmartly", "failed to close context", ex);
        return null;
    });
```

### Background Execution (Android 15 and later)

Android 15 and later block network requests from apps that are no longer in a valid process lifecycle, for example a few seconds after the app moves to the background. A publish that starts then fails. The SDK keeps the events of a failed publish in memory and sends them with the next publish, but they are lost if the process ends first. To send pending events while the app is still in the foreground, publish or close the context when your app leaves the foreground, for example in `onStop()`:

```java
@Override
protected void onStop() {
    super.onStop();
    if (absmartlyContext != null) {
        absmartlyContext.publishAsync()
            .exceptionally(ex -> {
                Log.e("ABSmartly", "failed to publish", ex);
                return null;
            });
    }
}
```

### Custom Event Logger

The SDK can be instantiated with an event logger used for all contexts. In addition, an event logger can be specified when creating a particular context in the `ContextConfig`.

```java
public class CustomEventLogger implements ContextEventLogger {
    @Override
    public void handleEvent(Context context, ContextEventLogger.EventType event, Object data) {
        switch (event) {
        case Exposure:
            final Exposure exposure = (Exposure) data;
            Log.d("ABSmartly", "exposed to experiment " + exposure.name);
            break;
        case Goal:
            final GoalAchievement goal = (GoalAchievement) data;
            Log.d("ABSmartly", "goal tracked: " + goal.name);
            break;
        case Error:
            Log.e("ABSmartly", "error: " + data);
            break;
        case Publish:
        case Ready:
        case Refresh:
        case Close:
            break;
        }
    }
}
```

Usage:

```java
// For all contexts, during SDK initialization
final ABSmartlyConfig sdkConfig = ABSmartlyConfig.create();
sdkConfig.setContextEventLogger(new CustomEventLogger());

// OR during a particular context initialization
final ContextConfig contextConfig = ContextConfig.create();
contextConfig.setEventLogger(new CustomEventLogger());
```

**Event Types**

| Event      | When                                                       | Data                                   |
| ---------- | ---------------------------------------------------------- | -------------------------------------- |
| `Error`    | `Context` receives an error                                | `Throwable` object                     |
| `Ready`    | `Context` turns ready                                      | `ContextData` used to initialize       |
| `Refresh`  | `Context.refresh()` method succeeds                        | `ContextData` used to refresh          |
| `Publish`  | `Context.publish()` method succeeds                        | `PublishEvent` sent to collector       |
| `Exposure` | `Context.getTreatment()` succeeds on first exposure        | `Exposure` enqueued for publishing     |
| `Goal`     | `Context.track()` method succeeds                          | `GoalAchievement` enqueued for publishing |
| `Close`    | `Context.close()` method succeeds the first time           | `null`                                 |

## Platform-Specific Examples

### Using with an Application Class

Initialize the SDK once in your `Application` subclass so it is available throughout the app lifecycle:

```java
import android.app.Application;
import com.absmartly.android.sdk.ABSmartlyAndroid;

public class MyApplication extends Application {

    private static ABSmartlyAndroid absmartly;

    @Override
    public void onCreate() {
        super.onCreate();

        absmartly = ABSmartlyAndroid.builder()
            .endpoint("https://your-company.absmartly.io/v1")
            .apiKey("YOUR-API-KEY")
            .application("android-app")
            .environment("production")
            .context(getApplicationContext())
            .build();
    }

    public static ABSmartlyAndroid getAbsmartly() {
        return absmartly;
    }
}
```

### Using with Activities

```java
import android.os.Bundle;
import android.content.SharedPreferences;
import android.util.Log;
import androidx.appcompat.app.AppCompatActivity;
import com.absmartly.android.sdk.ABSmartlyAndroid;
import com.absmartly.sdk.*;
import java.util.UUID;

public class MainActivity extends AppCompatActivity {

    private Context absmartlyContext;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ABSmartlyAndroid sdk = MyApplication.getAbsmartly();
        String deviceId = getOrCreateDeviceId();

        final ContextConfig contextConfig = ContextConfig.create()
            .setUnit("device_id", deviceId);

        absmartlyContext = sdk.createContext(contextConfig);

        absmartlyContext.waitUntilReadyAsync()
            .thenAccept(ctx -> {
                runOnUiThread(() -> {
                    // Readiness may complete while the Activity is being destroyed.
                    // onDestroy runs on the UI thread too, so this check cannot race with it.
                    if (!isDestroyed() && ctx == absmartlyContext) {
                        setupUI(ctx);
                    }
                });
            })
            .exceptionally(throwable -> {
                runOnUiThread(() -> {
                    if (!isDestroyed()) {
                        setupDefaultUI();
                    }
                });
                return null;
            });
    }

    private void setupUI(Context context) {
        int treatment = context.getTreatment("exp_button_color");

        if (treatment == 0) {
            setContentView(R.layout.activity_main_control);
        } else {
            setContentView(R.layout.activity_main_treatment);
        }
    }

    private void setupDefaultUI() {
        setContentView(R.layout.activity_main_control);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (absmartlyContext != null) {
            final Context closing = absmartlyContext;
            // Clear the field first so queued UI callbacks see the context is gone.
            absmartlyContext = null;
            // closeAsync() flushes pending events without blocking the UI thread.
            // Do not call close() here: it waits for the publish request to finish.
            closing.closeAsync()
                .exceptionally(ex -> {
                    Log.e("ABSmartly", "failed to close context", ex);
                    return null;
                });
        }
    }

    private String getOrCreateDeviceId() {
        SharedPreferences prefs = getSharedPreferences("absmartly", MODE_PRIVATE);
        String deviceId = prefs.getString("device_id", null);
        if (deviceId == null) {
            deviceId = UUID.randomUUID().toString();
            prefs.edit().putString("device_id", deviceId).apply();
        }
        return deviceId;
    }
}
```

### Using with Fragments

```java
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.content.SharedPreferences;
import android.util.Log;
import androidx.fragment.app.Fragment;
import com.absmartly.android.sdk.ABSmartlyAndroid;
import com.absmartly.sdk.*;
import java.util.UUID;

public class ProductFragment extends Fragment {

    private Context absmartlyContext;

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        ABSmartlyAndroid sdk = MyApplication.getAbsmartly();

        final ContextConfig contextConfig = ContextConfig.create()
            .setUnit("device_id", getDeviceId());

        final Context requested = sdk.createContext(contextConfig);
        absmartlyContext = requested;

        final View view = inflater.inflate(R.layout.fragment_product, container, false);

        requested.waitUntilReadyAsync()
            .thenAccept(ctx -> {
                // Post to this view rather than requireActivity(): the Fragment may
                // already be detached when readiness completes on a background thread.
                view.post(() -> {
                    // Skip if this view was destroyed (its context is closing) or
                    // replaced by a new view with its own context.
                    if (!isAdded() || getView() != view || absmartlyContext != requested) {
                        return;
                    }
                    int treatment = ctx.getTreatment("exp_product_layout");
                    if (treatment == 1) {
                        // apply treatment layout changes
                    }
                });
            });

        return view;
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        if (absmartlyContext != null) {
            final Context closing = absmartlyContext;
            // Clear the field first so queued UI callbacks see the context is gone.
            absmartlyContext = null;
            // closeAsync() flushes pending events without blocking the UI thread.
            // Do not call close() here: it waits for the publish request to finish.
            closing.closeAsync()
                .exceptionally(ex -> {
                    Log.e("ABSmartly", "failed to close context", ex);
                    return null;
                });
        }
    }

    private String getDeviceId() {
        SharedPreferences prefs = requireActivity()
            .getSharedPreferences("absmartly", android.content.Context.MODE_PRIVATE);
        String deviceId = prefs.getString("device_id", null);
        if (deviceId == null) {
            deviceId = UUID.randomUUID().toString();
            prefs.edit().putString("device_id", deviceId).apply();
        }
        return deviceId;
    }
}
```

### Lifecycle-Aware Readiness Cancellation

Cancel the readiness continuation when the Activity or Fragment is destroyed. This cancels the
`waitUntilReadyAsync()` future so its callback no longer runs after teardown; it does not abort
the underlying context-data request already in flight:

```java
import android.os.Bundle;
import android.util.Log;
import androidx.appcompat.app.AppCompatActivity;
import com.absmartly.android.sdk.ABSmartlyAndroid;
import com.absmartly.sdk.*;
import java.util.concurrent.CompletableFuture;

public class MainActivity extends AppCompatActivity {

    private CompletableFuture<Context> contextFuture;
    private Context absmartlyContext;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ABSmartlyAndroid sdk = MyApplication.getAbsmartly();

        final ContextConfig contextConfig = ContextConfig.create()
            .setUnit("device_id", getOrCreateDeviceId());

        absmartlyContext = sdk.createContext(contextConfig);
        contextFuture = absmartlyContext.waitUntilReadyAsync();

        contextFuture.thenAccept(ctx -> {
            runOnUiThread(() -> {
                // Cancelling an already-completed future cannot retract this queued
                // runnable, so recheck the lifecycle before touching the context.
                if (!isDestroyed() && ctx == absmartlyContext) {
                    setupUI(ctx);
                }
            });
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();

        if (contextFuture != null && !contextFuture.isDone()) {
            contextFuture.cancel(true);
        }

        if (absmartlyContext != null) {
            final Context closing = absmartlyContext;
            // Clear the field first so queued UI callbacks see the context is gone.
            absmartlyContext = null;
            // closeAsync() flushes pending events without blocking the UI thread.
            // Do not call close() here: it waits for the publish request to finish.
            closing.closeAsync()
                .exceptionally(ex -> {
                    Log.e("ABSmartly", "failed to close context", ex);
                    return null;
                });
        }
    }
}
```

## Cross-SDK Scenarios

`CrossSdkScenariosTest` replays the holdout scenarios (203-227), the assignment-rule, semver, audience re-evaluation, system-attribute and X-Agent scenarios (230-253 and 300-332) and the switchback scenarios (400-425) from [cross-sdk-tests](https://github.com/absmartly/cross-sdk-tests) against `ABSmartlyAndroid`. The switchback golden-vector scenarios (400-405) call the core's switchback assignment functions directly, as the Java wrapper does. The scenario files are vendored in `android-sdk/src/test/resources/cross-sdk/`, each with the cross-sdk-tests commit it was copied from, and CI checks them against that commit (`.github/scripts/check_cross_sdk_scenarios.py`).

## Android-Specific Components

### SqliteAndroidLocalCache

The Android SDK provides an Android-optimized local cache backed by SQLite for storing context data and pending publish events. Persistence is not automatic: you must integrate the cache into your own read/write and retry flow. Retrieval is destructive — `retrievePublishEvents()` deletes the stored events as it returns them, so if the process terminates after retrieval but before the events are published they are lost. Do not rely on this cache as a crash-safe delivery mechanism.

```java
import com.absmartly.android.sdk.cache.SqliteAndroidLocalCache;

SqliteAndroidLocalCache cache = new SqliteAndroidLocalCache(getApplicationContext());

// Store context data
cache.writeContextData(context.getData());

// Retrieve context data
ContextData cachedData = cache.getContextData();

// Store a publish event for later retry
cache.writePublishEvent(publishEvent);

// Retrieve and clear all pending publish events
List<PublishEvent> pendingEvents = cache.retrievePublishEvents();
```

`serializeEvent`, `deserializeEvent`, `serializeContext` and `deserializeContext` convert events and context data to and from the JSON stored in the database. A `null` value serializes to `"null"` and deserializes back to `null`; invalid JSON throws a `RuntimeException` whose cause is the Jackson exception. The cache reads skip a corrupted row instead of failing. A database error reaches the caller as the original `SQLiteException`.

The SQLite database is named `absmartly.db` and is automatically created in the application's default database directory.

## About A/B Smartly

**A/B Smartly** is the leading provider of state-of-the-art, on-premises, full-stack experimentation platforms for engineering and product teams that want to confidently deploy features as fast as they can develop them.
A/B Smartly's real-time analytics helps engineering and product teams ensure that new features will improve the customer experience without breaking or degrading performance and/or business metrics.

### Have a look at our growing list of clients and SDKs:
- [Java SDK](https://www.github.com/absmartly/java-sdk)
- [JavaScript SDK](https://www.github.com/absmartly/javascript-sdk)
- [PHP SDK](https://www.github.com/absmartly/php-sdk)
- [Swift SDK](https://www.github.com/absmartly/swift-sdk)
- [Vue2 SDK](https://www.github.com/absmartly/vue2-sdk)
- [Vue3 SDK](https://www.github.com/absmartly/vue3-sdk)
- [React SDK](https://www.github.com/absmartly/react-sdk)
- [Angular SDK](https://www.github.com/absmartly/angular-sdk)
- [Android SDK](https://www.github.com/absmartly/android-sdk) (this package)
- [Python3 SDK](https://www.github.com/absmartly/python3-sdk)
- [Go SDK](https://www.github.com/absmartly/go-sdk)
- [Ruby SDK](https://www.github.com/absmartly/ruby-sdk)
- [.NET SDK](https://www.github.com/absmartly/dotnet-sdk)
- [Dart SDK](https://www.github.com/absmartly/dart-sdk)
- [Flutter SDK](https://www.github.com/absmartly/flutter-sdk)
