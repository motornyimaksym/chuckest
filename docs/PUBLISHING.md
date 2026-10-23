# Building artifacts

The publication version is `0.1.0`, with group `io.github.motornyimaksym`. Maven Central publication is pending.

## Local Maven repository

```bash
./gradlew :chuckest:publishReleasePublicationToLocalRepository \
  :chuckest-no-op:publishReleasePublicationToLocalRepository \
  :chuckest-brotli:publishReleasePublicationToLocalRepository
```

Artifacts are written to `build/repository/io/github/motornyimaksym/`. Each publication includes an AAR, POM, Gradle module metadata, sources JAR, and documentation JAR. The documentation JAR links to project documentation; it is not generated API reference.

For an app consuming this local build, add the repository alongside `google()` and `mavenCentral()` in its dependency repositories:

```kotlin
maven { url = uri("/absolute/path/to/chuckest/build/repository") }
```

Use the dependencies shown in the [README](../README.md). To test the actual published Kotlin and Java API:

```bash
./gradlew -p tests/consumers :full:testDebugUnitTest :noop:testDebugUnitTest
./gradlew -p tests/consumers -PconsumerKotlinVersion=2.2.21 :full:testDebugUnitTest :noop:testDebugUnitTest
python3 scripts/run_api_check.py
```

The Python producer requires a clean commit. The consumers resolve Chuckest exclusively from the local repository.

## External releases

Before publishing, run the [release checks](RELEASE_EVIDENCE.md), verify POM coordinates, inspect packaged artifacts, and resolve the documented performance evidence limitation. Keep credentials and signing keys outside the repository, in local Gradle configuration or CI secrets.

The build reads `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`, `SIGNING_KEY`, and `SIGNING_PASSWORD`, or corresponding Gradle properties. Building locally does not upload artifacts or create a GitHub release.
