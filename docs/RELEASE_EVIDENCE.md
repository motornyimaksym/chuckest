# Release checks

Evidence tools use Python 3.11+ and the standard library. Receipts require a clean Git commit and refer to actual raw reports by SHA-256. Missing, empty, stale, changed, failed, or skipped reports are rejected. Do not edit receipt status, source SHA, counts, or hashes manually.

Generated reports stay outside Git. CI retains diagnostic artifacts; preserve complete release evidence separately when publishing.

| Check ID | Required inputs |
| --- | --- |
| `unit` | Nonzero successful JUnit XML from all three libraries |
| `device_min` | Device JUnit XML under `reports/device/api-21/` |
| `device_modern` | Device JUnit XML under `reports/device/api-35/` |
| `dependencies` | Fresh dependency audit and all eight hashed runtime graphs |
| `coverage` | JaCoCo `core.xml` and `critical.xml`; line/branch thresholds 85/75% and 95/90% |
| `parity` | FULL report mapping all 64 contracts to executed tests, plus every referenced raw report |
| `api_compatibility` | Published full/no-op API comparison and Kotlin/Java consumer JUnit reports |
| `noop` | Release APK/manifest inspection and minified no-op device JUnit reports |
| `performance` | Five scenarios with at least three samples and explicit budgets; see limitation below |
| `publication` | Actual POM, AAR, and sources JAR for all three artifacts |

Build and run the suites in [TESTING.md](TESTING.md), then use the structured producers `run_parity.py`, `run_api_check.py`, and `run_noop_check.py`. Producers require their underlying reports; they do not run the suites themselves. `run_parity.py` reads local device outputs, so run it before replacing those outputs with another device run.

```bash
python3 scripts/record_check.py CHECK_ID --report path/to/report --report path/to/raw
python3 scripts/collect_release_evidence.py
python3 scripts/release_gate.py
```

Attach each raw path listed by a structured report with a separate `--report`. `--test-count` optionally cross-checks XML counts. Device runs must be archived under separate API directories before switching devices. Coverage outputs live in `chuckest/build/reports/coverage/`.

`release_gate.py --preflight` checks version and repository metadata only. The full gate requires all ten receipts on the current clean SHA, revalidates raw files, and checks aggregate coverage. Contract coverage is enforced from executed tests, independently of development journals.

## Performance limitation

The bundled performance producer uses a host-side model with simulated timings. Its output alone is insufficient for measured Android performance acceptance, even if the machine validator accepts its schema. Replace it with real device measurements before claiming release performance validation. See [PERFORMANCE.md](PERFORMANCE.md).
