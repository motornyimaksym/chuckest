# Public API

The full and no-op artifacts expose matching `dev.chuckest.api` signatures.
`verifyPublicApiParity` compares the built AARs.

## Artifacts and packages

| Artifact | Public package | Role |
| --- | --- | --- |
| `io.github.motornyimaksym:chuckest` | `dev.chuckest.api` | Full inspector implementation |
| `io.github.motornyimaksym:chuckest-no-op` | `dev.chuckest.api` | Same surface, zero side effects |
| `io.github.motornyimaksym:chuckest-brotli` | `dev.chuckest.brotli` | Optional `BrotliDecoder` (`org.brotli:dec` only) |

- `dev.chuckest.internal.*` is not public API and is excluded from the
  parity comparison.
- No AndroidX, Gson, coroutines or other non-baseline types appear in the
  public signatures; OkHttp/Okio types are allowed (baseline).

## API surface

### `Chuckest` (object)

| Member | Meaning |
| --- | --- |
| `val isOp: Boolean` | `true` in full, `false` in no-op. |
| `fun getLaunchIntent(context: Context): Intent` | Intent targeting the inspector activity (`dev.chuckest.internal.ui.MainActivity`). No-op returns an empty intent; check `isOp` before launching. |
| `fun dismissNotifications(context: Context)` | Dismisses live HTTP activity notifications. |

### `ChuckestInterceptor` (`okhttp3.Interceptor`)

Construction: `ChuckestInterceptor(context)` (documented defaults) or
`ChuckestInterceptor.Builder(context).…build()`.

| Builder method | Contract |
| --- | --- |
| `collector(ChuckestCollector)` | Store/notify via a given collector instead of the default. |
| `maxContentLength(Long)` | Captured bytes per body; `0` = metadata only, negative fails fast (`IllegalArgumentException`). Default `DEFAULT_MAX_CONTENT_LENGTH = 250_000`. |
| `redactHeaders(Iterable<String>)` / `redactHeaders(vararg String)` | Header names redacted in persistence/UI/export (case-insensitive; stored value becomes `**`). Network headers are never mutated. |
| `alwaysReadResponseBody(Boolean)` | Opt-in drain on close, limited to 1 MiB and 100 ms (or the earlier caller deadline). Default `false`; reaching a budget marks the preview partial and may prevent connection reuse. |
| `addBodyDecoder(BodyDecoder)` | Custom display decoder, run in registration order (see Extension contracts). |
| `addContentEncodingDecoder(ContentEncodingDecoder)` | Explicit content-encoding decompressor registration; no auto-discovery. |
| `skipPaths(vararg String)` | Skip when the encoded path exactly matches a normalized entry. |
| `skipPaths(Regex)` | Skip when the regex **fully** matches the encoded path. |
| `skipDomains(vararg String)` | Skip on exact lower-cased host match; subdomains are not skipped. |
| `skipDomains(Regex)` | Skip when the regex fully matches the host. |
| `createShortcut(Boolean)` | Dynamic app shortcut on API 25+. Default `true`. |

Instance level: `redactHeader(vararg String)` extends the effective
redaction set for this interceptor instance.

Pass-through: `intercept` must return the chain response without altering
request/response bytes (F002 prerequisite); skipped requests leave no
capture artifacts (F018, F019).

### `ChuckestCollector`

| Member | Contract |
| --- | --- |
| `constructor(context, showNotification = true, retentionPeriod = ONE_WEEK)` | No capture side effects at construction. |
| `var showNotification: Boolean` | Visibility switch for the HTTP activity notification. |
| `fun writeTransactions(context, startTimestamp: Long?, exportFormat: ExportFormat = LOG): Uri?` | **Blocking** disk export of transactions with request date `>= startTimestamp` (`null` = all). Returns the exported content `Uri`, or `null` when no transactions match or the export failed. Exports are streamed with a 500-row/8-MiB budget; a partial file is explicitly marked in text or HAR metadata. Call from a background thread, never the main thread. |

### `BodyDecoder` (interface)

```kotlin
public interface BodyDecoder {
    @Throws(IOException::class)
    public fun decodeRequest(request: Request, body: ByteString): String?
    @Throws(IOException::class)
    public fun decodeResponse(response: Response, body: ByteString): String?
}
```

### `ContentEncodingDecoder` (interface)

```kotlin
public interface ContentEncodingDecoder {
    public val encoding: String
    @Throws(IOException::class)
    public fun decode(capturedInput: InputStream): InputStream
}
```

### `ExportFormat` (enum)

`LOG("log")`, `HAR("har")` — file extension used by exports.

### `RetentionManager`

```kotlin
public class RetentionManager(context: Context, val period: Period = Period.ONE_WEEK)
public enum class Period { ONE_HOUR, ONE_DAY, ONE_WEEK, FOREVER }
```

The maintenance pipeline consumes the period. `FOREVER` disables age-based deletion.

## Defaults (F001)

| Setting | Default |
| --- | --- |
| `maxContentLength` | `250_000` bytes |
| `alwaysReadResponseBody` | `false` |
| `createShortcut` | `true` |
| collector `showNotification` | `true` |
| retention period | `ONE_WEEK` |
| body/content-encoding decoders | none (built-in behavior only) |
| redaction names | none |
| skip rules | none |

## Threading

- `ChuckestInterceptor.intercept` runs on the OkHttp call thread; it must
  never block the caller beyond baseline capture overhead and must not turn
  capture failures into network failures (F012).
- `ChuckestCollector.writeTransactions` performs disk I/O and is blocking;
  it must be invoked off the main thread.
- Builder calls are plain object configuration and may be made on any
  thread before the interceptor is attached; the built interceptor is
  safe to publish to the call site.
- No public `Executor`/coroutine types are exposed.

## Extension contracts

### `BodyDecoder` — display decoding

- Receives the inspector-owned, immutable, size-bounded captured body
  (content encoding already resolved to raw bytes).
- Run in registration order **before** the built-in text decoder; the first
  non-null result wins.
- Returning `null` is not an error: the next decoder and the built-in
  fallback still run.
- Throwing `IOException` signals "not decodable here" and falls through to
  the next decoder; other exceptions are capture diagnostics and must not
  become network failures for the caller (F012, F016).
- Decoders must not perform I/O, network access or external fetches and
  must respect the capture budget.
- Custom display decoding is a different level from content-encoding
  decompression; do not implement both in one type.

### `ContentEncodingDecoder` — Content-Encoding decompression

- Knows exactly one `Content-Encoding` value (`encoding`, e.g. `"br"`).
- Wraps the captured input stream and returns the decompressed stream; the
  capture pipeline owns and closes the returned stream, applies the
  decoded-output budget and records truncation/failure (F014/F015, F024).
- Must never receive or close the caller's live network stream.
- Registration is explicit via the builder. No `ServiceLoader`, reflection
  or auto-discovery; the core has no dependency on any concrete decoder.
- Unknown or composed encodings produce an explicit unsupported state, not
  guessed decompression.

## Usage examples

### Core wiring (Kotlin)

```kotlin
val collector = ChuckestCollector(context)
val interceptor = ChuckestInterceptor.Builder(context)
    .collector(collector)
    .redactHeaders(listOf("Authorization"))
    .skipPaths("/health")
    .skipDomains(Regex(".*\\.internal\\.invalid"))
    .build()

val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
```

Compile-time fixtures for both languages: `sample/src/main/kotlin/dev/chuckest/sample/KotlinApiUsage.kt`
and `sample/src/main/java/dev/chuckest/sample/JavaApiUsage.java` (compiled
by every sample variant; debug links the full artifact, release the no-op).

### Explicit Brotli wiring (FULL)

```kotlin
val interceptor = ChuckestInterceptor.Builder(context)
    .addContentEncodingDecoder(BrotliDecoder()) // dev.chuckest.brotli
    .build()
```

`BrotliDecoder` lives in the optional `chuckest-brotli` artifact (only
extra module: `org.brotli:dec:0.1.2`). CORE without it reports
`br` as unsupported honestly and passes the caller's bytes through
unchanged; registering the decoder is always explicit — there is no
auto-discovery (F015). The release no-op flavor never links the Brotli
module.

## Compatibility

Update full and no-op signatures together. Parameter types, nullability, defaults,
exceptions, and empty-result behavior are public contracts. Keep internal storage,
UI, and executor types out of `dev.chuckest.api`.
