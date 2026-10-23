# Android performance measurements

`python3 scripts/run_performance.py` builds and runs the `benchmark` app's matched
**release** variants on one connected Android device: baseline (OkHttp only),
core, FULL (explicit Brotli adapter), and no-op. Production dependency versions
are shared. AndroidX and MockWebServer are instrumentation-only dependencies.

Each profile has one warmup and at least three measured samples per workload:

| Workload | Operation | Acceptance budget |
| --- | --- | --- |
| `large_request` | Stream a 2 MiB upload; inspect actual persisted capture size | At most 300,000 captured bytes |
| `large_response` | Consume a 2 MiB response; inspect actual persisted capture size | At most 300,000 captured bytes |
| `compressed_expansion` | Consume an 8 MiB gzip response; inspect captured compressed bytes and decoded preview | Decoded/raw preview ratio at most 40 for this fixture |
| `concurrency` | Complete 100 HTTP calls on eight workers | Maximum measured call latency 250 ms |
| `db_retention` | Delete 50,000 expired synthetic rows through real collector retention | Completion at most 5,000 ms |

All profiles use the same gzip fixture for a comparable transport workload; FULL
also includes/registers Brotli, whose decoding behavior has separate contract tests.
The retention baseline uses the same schema, indexes, and synthetic rows with direct
SQLite deletion. Core/FULL trigger the library's real maintenance path.

Additional raw measurements include process CPU time, sampled Java/native heap,
workload completion, cold activity startup (`am start -W`), APK bytes and SHA-256.
Heap is sampled every 5 ms: observed peaks are measurements, not a proof of an
absolute allocation maximum. Workload completion is capped at 30 seconds and
observed Java/native heap growth at 64 MiB each. The HTTP fixture server and sampler
run in the test process in every profile; comparisons describe this matched workload,
not universal application overhead. Startup uses an identical minimal activity.

Reports contain all profiles, device fingerprint/API, release build type, exact
source commit, sample arrays, startup measurements, APK hashes, and executed JUnit
reports. They live in `reports/performance/`; `reports/performance.json` is derived
from those samples. The validator re-computes the summary and rejects modeled data,
dirty-source results, missing profiles, mismatched devices, stale artifacts, empty
instrumentation, and exceeded budgets.

```bash
python3 scripts/run_performance.py --samples 3
python3 scripts/record_release_checks.py performance
```

`--allow-dirty` is for development only. It always emits `UNVERIFIED` evidence,
which cannot satisfy the release gate. No sleeps or configured constants stand in
for measured work; short sleeps are used only for sampling/polling cadence.
