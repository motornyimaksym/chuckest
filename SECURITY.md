# Security

Chuckest is a development tool that stores HTTP traffic in the host app's private storage. Headers, URLs, and bodies may contain sensitive data.

- Use `chuckest-no-op` in release builds.
- Configure header redaction before capture. No headers are redacted by default.
- Header redaction does not sanitize URLs or body contents.
- Review captures before copying or sharing them. Exported files may outlive the original transactions.
- Avoid production traffic and real credentials in issues, tests, screenshots, and logs.

Redaction affects stored and exported headers, not live network traffic. Body previews and decompression are bounded; partial or unsupported content is marked.

Capture databases and raw payloads are stored under `noBackupFilesDir`; host-app
backup settings cannot include them. Upgrading from legacy storage discards the
old diagnostic database/payloads so backup-eligible copies do not remain on disk.
Backups already created outside the app cannot be recalled by this migration.

Retention cleanup runs when capture/storage is active; an inactive app cannot
promise timed physical deletion. Exports stay in backup-excluded cache with an
8-MiB file, 32-MiB total, and eight-file budget. Old shared URIs can expire when
the cache is pruned. Review partial-export markers before relying on an export.

## Repository security checks

GitHub Actions runs the checksum-pinned Gitleaks CLI on pull requests and
pushes, scanning the full Git history with `.gitleaks.toml` and redacting any
findings from logs. Dependabot alerts and reviewed update pull requests cover
Gradle libraries, the Gradle wrapper, and GitHub Actions; updates are never
auto-merged. Dependency graph submission runs on `main` and `release`.

## Reporting vulnerabilities

Use [GitHub private vulnerability reporting](https://github.com/motornyimaksym/chuckest/security/advisories/new) when available. Do not post credentials or sensitive captures in a public issue. If private reporting is unavailable, open an issue requesting a private contact without disclosing exploit details.
