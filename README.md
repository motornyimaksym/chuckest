# Chuckest

**All the Chuck. Less to carry.**

An Android HTTP inspector for OkHttp. Browse requests and responses on your device, search bodies, preview images, and share captures—without a desktop proxy.

Chuckest adds **no extra runtime dependencies or version upgrades beyond the resolved OkHttp baseline**. Brotli support is a separate, optional artifact.

## Features

- Request and response history with headers, timing, status, TLS, and size details.
- Bounded body capture, JSON/XML formatting, text search, and image previews.
- Header redaction, URL filters, configurable retention, notifications, and an app shortcut.
- cURL, text, and HAR export.
- A matching no-op API for release builds.

## Try the sample

Install the debug APK from [GitHub Releases](https://github.com/motornyimaksym/chuckest/releases/tag/v0.1.0) or run `./gradlew :sample:installCoreDebug` with an Android device or emulator connected.
Open **Chuckest sample**, tap **Generate demo traffic**, then **Open inspector**.
The [sample activity](sample/src/main/kotlin/dev/chuckest/sample/MainActivity.kt) uses an OkHttp interceptor to provide three synthetic responses offline.

| Transaction history | Redacted request header | JSON body search | HTTP error details |
| --- | --- | --- | --- |
| [![Captured 200, 404, and 503 responses](docs/screenshots/history.png)](docs/screenshots/history.png) | [![Authorization value masked in the Request tab](docs/screenshots/redaction.png)](docs/screenshots/redaction.png) | [![Two matches for shipped in a JSON response](docs/screenshots/body-search.png)](docs/screenshots/body-search.png) | [![503 Service Unavailable and transaction metadata](docs/screenshots/error.png)](docs/screenshots/error.png) |

## Setup

Requires Android 5.0+ (API 21). The tested OkHttp baseline is **4.12.0**.

Download and extract `chuckest-0.1.0-local-maven.zip` from [GitHub Releases](https://github.com/motornyimaksym/chuckest/releases/tag/v0.1.0). Add the extracted directory beside `google()` and `mavenCentral()` in your Gradle repositories:

```kotlin
maven { url = uri("/absolute/path/to/extracted/chuckest-repository") }
```

Then add:

```kotlin
dependencies {
    debugImplementation("io.github.motornyimaksym:chuckest:0.1.0")
    releaseImplementation("io.github.motornyimaksym:chuckest-no-op:0.1.0")
}
```

Use the full and no-op artifacts in separate build variants.

```kotlin
import dev.chuckest.api.ChuckestInterceptor
import okhttp3.OkHttpClient

val client = OkHttpClient.Builder()
    .addInterceptor(
        ChuckestInterceptor.Builder(context)
            .redactHeaders("Authorization", "Cookie", "Set-Cookie")
            .build()
    )
    .build()
```

Open the inspector from its notification or app shortcut, or from your debug UI:

```kotlin
import dev.chuckest.api.Chuckest

if (Chuckest.isOp) {
    context.startActivity(Chuckest.getLaunchIntent(context))
}
```

On Android 13+, notifications require the host app to request notification permission. Capture works without it.

## Optional Brotli

Add to debug builds only:

```kotlin
debugImplementation("io.github.motornyimaksym:chuckest-brotli:0.1.0")
```

Register explicitly:

```kotlin
import dev.chuckest.brotli.BrotliDecoder

val interceptor = ChuckestInterceptor.Builder(context)
    .addContentEncodingDecoder(BrotliDecoder())
    .build()
```

This adds `org.brotli:dec:0.1.2`. Core supports identity and gzip; unregistered encodings are shown as unsupported.

## Capture and privacy

Capture defaults to **250,000 bytes per body** and **one week** of retention. Partial and truncated bodies are marked. One-shot and duplex request bodies are not captured; response draining is opt-in.

Header redaction applies to stored data, the inspector, and exports. It does not redact secrets inside bodies or URLs. Use synthetic traffic, configure redaction, and ship the no-op artifact in release builds. See [security guidance](SECURITY.md).

## Documentation

[API](docs/PUBLIC_API.md) · [Brotli](docs/BROTLI.md) · [Dependencies](docs/DEPENDENCIES.md) · [Contributing](CONTRIBUTING.md)

## License

[Apache 2.0](LICENSE). Inspired by [Chuck](https://github.com/jgilfelt/chuck) and [Chucker](https://github.com/ChuckerTeam/chucker); an independent project. See [NOTICE](NOTICE).
