# Security

Chuckest is a development tool that stores HTTP traffic in the host app's private storage. Headers, URLs, and bodies may contain sensitive data.

- Use `chuckest-no-op` in release builds.
- Configure header redaction before capture. No headers are redacted by default.
- Header redaction does not sanitize URLs or body contents.
- Review captures before copying or sharing them. Exported files may outlive the original transactions.
- Avoid production traffic and real credentials in issues, tests, screenshots, and logs.

Redaction affects stored and exported headers, not live network traffic. Body previews and decompression are bounded; partial or unsupported content is marked.

## Reporting vulnerabilities

Use [GitHub private vulnerability reporting](https://github.com/motornyimaksym/chuckest/security/advisories/new) when available. Do not post credentials or sensitive captures in a public issue. If private reporting is unavailable, open an issue requesting a private contact without disclosing exploit details.
