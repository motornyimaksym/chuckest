# TLS test fixture

`test-keystore.p12` contains a self-signed localhost certificate and its public,
test-only private key. `InterceptorModesTest` uses it for local TLS tests.

- Alias: `chuckest-test`
- Store and key password: `password`
- Certificate subject and issuer: `CN=localhost`
- SHA-256 certificate fingerprint: `08:34:BA:34:05:2A:07:74:77:FB:ED:C6:D4:58:A2:D2:BE:7E:55:9A:B4:99:11:96:68:B7:45:43:09:42:EE:C6`

This fixture grants no access to any service. Never use it for application signing,
production TLS, or authentication. The Gitleaks exception applies only to this
fixture path and the PKCS #12 file rule.
