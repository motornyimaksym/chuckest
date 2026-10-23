# Runtime dependencies

`chuckest` and `chuckest-no-op` add no external production modules or version upgrades beyond the resolved OkHttp-only baseline. This does not mean zero code size, memory use, or CPU overhead.

The baseline uses OkHttp **4.12.0** and its resolved transitives: Okio, Kotlin standard library, and annotations. The build requests Kotlin stdlib 1.8.21 without forcing resolution. Exact selected versions are compared against the baseline, not an expanded allowlist.

`chuckest-brotli` adds only **org.brotli:dec:0.1.2**. Registration is explicit; core and no-op do not load it.

Production code uses Android platform APIs and the existing OkHttp stack. AndroidX, Material, Room, Gson, coroutines, and Palette are not production dependencies. AndroidX test tooling, JUnit, and MockWebServer are test-only. Vendoring, shading, reflection, `compileOnly`, or downloads must not conceal runtime dependencies.

## Verification

```bash
./gradlew verifyRuntimeDependencies
```

This resolves eight fresh runtime graphs and rejects added modules, version changes, unresolved dependencies, and full/Brotli project leakage into release variants. Graphs are written to `build/reports/dependencies/`; the audit is `reports/dependency-audit.json`.

| Profile | Expected runtime graph |
| --- | --- |
| Baseline | Resolved OkHttp stack |
| Core / no-op / sample core debug | Same external modules and versions as baseline |
| Brotli / sample Brotli debug | Baseline plus `org.brotli:dec:0.1.2` |
| Both sample release variants | Baseline plus the no-op project only |

Build tooling is separate: JDK 17, Gradle 8.14.6, AGP 8.10.1, Kotlin plugin 2.4.21, compileSdk 35, and minSdk 21. See the [version catalog](../gradle/libs.versions.toml).

Published libraries retain the Kotlin 2.2 language and metadata target. CI verifies Kotlin/Java consumers using Kotlin plugins 2.4.21 and 2.2.21. Compiler upgrades do not change the requested runtime stdlib.
