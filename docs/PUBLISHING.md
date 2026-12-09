# Building and publishing artifacts

Coordinates: `io.github.motornyimaksym:{chuckest,chuckest-no-op,chuckest-brotli}`.
The version comes from `VERSION_NAME` in `gradle.properties`.

The [GitHub release](https://github.com/motornyimaksym/chuckest/releases/tag/v0.1.0)
includes an unsigned Maven repository ZIP and a debug sample APK. To install
the libraries from that ZIP, extract it and configure the extracted directory
as a local Maven repository. Maven Central publication is pending.

## Local artifacts

```bash
./gradlew :chuckest:publishReleasePublicationToLocalRepository \
  :chuckest-no-op:publishReleasePublicationToLocalRepository \
  :chuckest-brotli:publishReleasePublicationToLocalRepository
./gradlew -p tests/consumers :full:testDebugUnitTest :noop:testDebugUnitTest
./gradlew -p tests/consumers -PconsumerKotlinVersion=2.2.21 :full:testDebugUnitTest :noop:testDebugUnitTest
```

Output: `build/repository/io/github/motornyimaksym/`. Each artifact includes an
AAR, POM, Gradle metadata, sources JAR, and generated Dokka Javadoc API
reference JAR. Dokka is a build plugin; it does not add a runtime dependency to
any published artifact.

Consumers can add this local repository alongside `google()` and `mavenCentral()`:

```kotlin
maven { url = uri("/absolute/path/to/chuckest/build/repository") }
```

Local Gradle publication is unsigned and network-free. There is no Maven PUT
publishing repository pointed at Central's download endpoint.

## Release pipeline

[Publish release artifacts](../.github/workflows/publish-release.yml) runs after
pushes to `release`. It verifies that the exact source SHA is the recorded merge
of a PR into that branch; direct pushes cannot publish.

Before any publisher credentials are exposed, the pipeline requires:

- Build, lint, unit tests, Kotlin/Java consumers, API parity, dependency audit,
  and minified no-op isolation.
- Actual API 21 and API 35 library/UI/no-op device suites.
- Matched Android performance measurements for all four release profiles.
- Coverage and all ten validated receipts on the same clean source SHA.

The publisher downloads the exact artifacts approved by that gate, revalidates
all hashes, signs those existing bytes with an ephemeral GPG home, and builds a
Central bundle. It does not rebuild artifacts after acceptance. Upload uses the
official [Central Publisher Portal API](https://central.sonatype.org/publish/publish-portal-api/),
then waits for validation, requests publication, and waits for completion.

Before credentials or release publication are configured, protect `main` and
`release` with required pull requests, at least one approving review, and
passing CI checks. CODEOWNERS covers
workflow files, publisher code, dependency policy, and publication metadata;
require CODEOWNERS review for those paths, dismiss stale approvals, and block
force pushes and deletion on both branches.

The publishing job references the `maven-central` GitHub Environment. Configure
it to allow deployments only from `release`, require maintainer approval, and
prevent the person who triggered a deployment from approving it.
Store `CENTRAL_RELEASE_SIGNING_KEY`, `CENTRAL_RELEASE_SIGNING_PASSWORD`,
`CENTRAL_RELEASE_USERNAME`, and `CENTRAL_RELEASE_PASSWORD` as secrets in that
environment only; remove old repository/organization-scoped publisher secrets.
The workflow reads these secrets only in the gated publish job. Manual
verification does not reference this environment or need publisher secrets.
Before publishing, the authorize job requires the latest review by a configured
CODEOWNER to be `APPROVED` on the exact latest PR head. If the PR author is the
only CODEOWNER, the release is rejected; add another trusted CODEOWNER before
authoring a release PR as that maintainer.

Central publication requires a GitHub plan and repository visibility that
support the branch and environment protections above. Configure those
protections before adding publisher secrets.

Required `maven-central` environment secrets:

| Secret | Value |
| --- | --- |
| `CENTRAL_RELEASE_USERNAME` | Central Portal publisher token username |
| `CENTRAL_RELEASE_PASSWORD` | Central Portal publisher token password |
| `CENTRAL_RELEASE_SIGNING_KEY` | Complete ASCII-armored private signing key |
| `CENTRAL_RELEASE_SIGNING_PASSWORD` | Signing key passphrase, empty only for an unencrypted key |

Configure a new, non-SNAPSHOT version before merging the release PR. Central
versions are immutable. No repository settings or secrets are created by this code.

## Verification without publishing

Manual dispatch of this workflow runs all checks and prepares an **unsigned**
validation bundle. The publisher job is unconditionally skipped for manual runs.
It requires no Central/signing secrets and performs no upload or publication.

The CLI also defaults to a network-free dry run:

```bash
python3 scripts/publish_central.py prepare --unsigned
python3 scripts/publish_central.py publish
```

These commands require complete release evidence first. Actual upload additionally
requires `--execute`, a signed bundle, and the verified release-pipeline context.
Do not invoke it locally as a validation step.

The workflow retains source/artifact provenance and deployment state. Upload is
not automatically retried: if a connection fails after upload, inspect Central
before retrying. After a deployment ID is recorded, resume from that state file
to avoid uploading another deployment. Credentials and private keys never enter
command arguments, bundles, or reports.
