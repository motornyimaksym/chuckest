# Changelog

## 0.1.0

- Harden shell exports, retention across restarts, collector IDs, bounded formatting/draining, and image previews.
- Keep captures outside backups and recover payloads only before active storage sessions.
- Stream bounded exports off the UI thread and contain storage failures.
- Add measured Android performance evidence and a gated Central release pipeline with a publication-free manual mode.
- Add an offline OkHttp demo and inspector screenshots.
- Highlight exact body-search matches when the payload has headers.
- Android HTTP inspector with bounded capture, local history, search, and image previews.
- Header redaction, retention, notifications, and cURL/text/HAR export.
- Matching release no-op API and optional Brotli decoding.
- No extra core/no-op runtime dependencies beyond the resolved OkHttp baseline.
