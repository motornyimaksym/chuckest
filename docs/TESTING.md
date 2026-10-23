# Testing

Use JDK 17, Android SDK 35, and Python 3.11+. All fixtures must be synthetic or have documented redistribution rights. Never capture production traffic for tests.

## Local checks

```bash
python3 -m unittest discover -s tests -p 'test_*.py'
./gradlew :chuckest:testDebugUnitTest \
  :chuckest-no-op:testReleaseUnitTest :chuckest-brotli:testDebugUnitTest
./gradlew :chuckest:lintDebug :chuckest-no-op:lintRelease :chuckest-brotli:lintDebug
./gradlew verifyRuntimeDependencies verifyPublicApiParity verifyNoopIsolation
```

Unit tests cover stream ownership, capture limits, decoding, redaction, formatting, exports, and failure handling. Python tests cover dependency audits, APK isolation, and release evidence validation.

## Android devices

Run on API 21 and API 35, one connected device at a time:

```bash
./gradlew --no-parallel :chuckest:connectedDebugAndroidTest \
  :sample:connectedCoreDebugAndroidTest :sample:connectedBrotliDebugAndroidTest \
  :noop-consumer:connectedReleaseAndroidTest
```

Device suites cover SQLite, formatting with platform APIs, image decoding, exports, UI navigation, search, notifications, lifecycle, and the minified release no-op consumer. Reports live under each module's `build/outputs/androidTest-results/`. The manual Android device workflow runs this matrix on GitHub Actions.

Compile success, Android JVM stubs, empty suites, skipped cases, and `NO-SOURCE` do not establish functional correctness. Manual TalkBack and native-speaker translation review remain separate from automated checks.

## Coverage and compatibility

```bash
./gradlew :chuckest:jacocoCoreReport :chuckest:jacocoCriticalReport
```

These tasks require a connected device and combine unit and instrumented execution data. Outputs are `chuckest/build/reports/coverage/core.xml` and `critical.xml`. Required line/branch coverage is 85%/75% for core and 95%/90% for critical logic.

`verifyPublicApiParity` compares full/no-op AAR signatures. [Publication consumers](../tests/consumers) compile Kotlin and Java against actual locally published artifacts. See [publishing](PUBLISHING.md).

The 64 behavioral contract mappings are maintained in `scripts/run_parity.py`. Its report requires the referenced tests to have actually executed, including Brotli and device suites. [Release evidence](RELEASE_EVIDENCE.md) describes the complete gate.
