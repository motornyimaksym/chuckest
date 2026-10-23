# Resource limits and performance

Default body capture and decoded output are bounded to 250,000 bytes per body. The collector queue holds 256 tasks; overload can drop capture work without failing the network call. Image capture has a separate 1,000,000-byte limit, image previews are downsampled, and long display text is split into 500-character rows.

## Benchmark limits

The existing `scripts/run_performance.py` is a **host-side model**, not an Android benchmark. Capture values are calculated from configured limits; queue and retention timings use simulated delays. Its reports must not be presented as measured device overhead or comparative performance evidence.

| Scenario | Model limit |
| --- | --- |
| Request / response capture | 300,000 bytes |
| Decoded expansion ratio | 40× |
| Queue latency | 250 ms |
| Retention deletion | 5,000 ms |

Android stress tests exercise large bodies, concurrent calls, failure handling, and retention. Credible release performance claims additionally require measured baseline/core/Brotli/no-op workloads on the same device, including APK size, latency, CPU, and heap samples after warmup. No such measurements are published here.
