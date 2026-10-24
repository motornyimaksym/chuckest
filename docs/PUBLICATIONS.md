# Chuckest publications

**Chuckest — All the Chuck. Less to carry.**

Each publication includes a generated Dokka Javadoc reference for its public
Kotlin API. The `chuckest` and `chuckest-no-op` references document matching
surfaces; `chuckest-brotli` documents the optional Brotli extension.

## Artifacts

| Coordinate | Purpose |
| --- | --- |
| `io.github.motornyimaksym:chuckest:<version>` (aar) | Full inspector: interceptor, collector, storage, UI, export, notifications. |
| `io.github.motornyimaksym:chuckest-no-op:<version>` (aar) | Release integration with the identical public API and no inspector behaviour. |
| `io.github.motornyimaksym:chuckest-brotli:<version>` (aar) | Optional Brotli decoding; explicitly adds `org.brotli:dec`. |

Typical wiring:

```kotlin
debugImplementation("io.github.motornyimaksym:chuckest:0.1.0")
debugImplementation("io.github.motornyimaksym:chuckest-brotli:0.1.0") // optional
releaseImplementation("io.github.motornyimaksym:chuckest-no-op:0.1.0")
```

Register Brotli explicitly — there is no auto-discovery:

```kotlin
ChuckestInterceptor.Builder(context)
    .collector(collector)
    .addContentEncodingDecoder(BrotliDecoder())
    .build()
```

## Dependency policy

`chuckest` and `chuckest-no-op` add **zero** external production modules and no
version upgrades beyond the resolved OkHttp baseline (`okhttp 4.12.0` plus the
Kotlin stdlib it already requires). Only `chuckest-brotli` adds a dependency:
`org.brotli:dec:0.1.2`. No AndroidX, Material, Room, Gson, coroutines or
Palette in production code, and nothing is hidden through shading,
`compileOnly`, reflection, or dynamic downloads.

## Where to read more

- Project repository and documentation: <https://github.com/motornyimaksym/chuckest>
  (see `README.md`, `docs/DEPENDENCIES.md`, `docs/PUBLIC_API.md`).
- Sources artifact of the same coordinate contains the readable Kotlin sources.
- API reference is generated from KDoc by Dokka and packaged as `javadoc.jar`.
- Licensed under Apache License, Version 2.0.
