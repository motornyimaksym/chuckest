# Contributing

Bug reports and focused pull requests are welcome. Include a small reproducer, Android and OkHttp versions, expected behavior, and the checks you ran. Use synthetic traffic; remove credentials and personal data from logs and screenshots.

## Build

Use JDK 17, Python 3.11+, and Android SDK 35. Set `ANDROID_HOME` or an untracked `local.properties`. The Gradle wrapper supplies Gradle 8.14.6.

```bash
python3 -m unittest discover -s tests -p 'test_*.py'
./gradlew :chuckest:testDebugUnitTest \
  :chuckest-no-op:testReleaseUnitTest :chuckest-brotli:testDebugUnitTest
./gradlew verifyRuntimeDependencies verifyPublicApiParity verifyNoopIsolation
```

The sample has `coreDebug` and `brotliDebug` inspector variants. Both release variants use the no-op artifact.

## Changes

Keep fixes focused and add behavior tests for stream handling, decoding, redaction, storage, or export changes. Preserve the full/no-op public API and the [runtime dependency contract](docs/DEPENDENCIES.md). Document changes to public behavior.

Use Android device tests for platform APIs and UI behavior; JVM Android stubs cannot verify them. See [testing](docs/TESTING.md) and [release checks](docs/RELEASE_EVIDENCE.md).

Contributions are licensed under the [Apache License 2.0](LICENSE).
