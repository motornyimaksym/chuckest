#!/usr/bin/env python3
"""release no-op isolation checker.

Scans release APKs (zip entries) and merged manifests, failing when any full
inspector implementation, UI, storage, export, notification or shortcut code
(or their manifest components/permissions) leaked into the release artifact.

Usage:
  python3 scripts/check_noop_isolation.py --apk path.apk [--apk ...] \
      --manifest path/AndroidManifest.xml [--manifest ...] [--negative]

--negative inverts the expectation (used by the self-test: the check must
FAIL when full-inspector content is present).
"""
from __future__ import annotations

import argparse
import sys
import zipfile
from pathlib import Path

# Full-inspector implementation packages must never appear in a release no-op.
BANNED_CLASS_PREFIXES = (
    "dev/chuckest/internal/ui/",
    "dev/chuckest/internal/storage/",
    "dev/chuckest/internal/export/",
    "dev/chuckest/internal/notification/",
    "dev/chuckest/internal/format/",
    "dev/chuckest/internal/image/",
    "dev/chuckest/internal/collection/",
    "dev/chuckest/internal/decoding/",
    "dev/chuckest/internal/search/",
    "dev/chuckest/internal/support/",
    "dev/chuckest/brotli/",
)

BANNED_MANIFEST_TOKENS = (
    "ExportProvider",
    "ClearTransactionsReceiver",
    "NotificationController",
    "ShortcutController",
    "chuckest.export.provider",
    "chuckest_transactions",
    "POST_NOTIFICATIONS",
    "com.chuckerteam.chucker.task",
)


def scan_apk(path: Path) -> list[str]:
    findings: list[str] = []
    try:
        with zipfile.ZipFile(path) as zf:
            for name in zf.namelist():
                if not name.endswith(".class"):
                    continue
                for banned in BANNED_CLASS_PREFIXES:
                    if name.startswith(banned):
                        findings.append(f"{path.name}: banned class {name}")
                        break
    except (zipfile.BadZipFile, OSError) as exc:
        findings.append(f"{path.name}: cannot read APK: {exc}")
    return findings


def scan_manifest(path: Path) -> list[str]:
    findings: list[str] = []
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError as exc:
        findings.append(f"{path.name}: cannot read manifest: {exc}")
        return findings
    for token in BANNED_MANIFEST_TOKENS:
        if token in text:
            findings.append(f"{path.name}: banned manifest token {token!r}")
    return findings


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", action="append", default=[], type=Path)
    parser.add_argument("--manifest", action="append", default=[], type=Path)
    parser.add_argument("--negative", action="store_true")
    args = parser.parse_args(argv)

    findings: list[str] = []
    for apk in args.apk:
        findings.extend(scan_apk(apk))
    for manifest in args.manifest:
        findings.extend(scan_manifest(manifest))

    if args.negative:
        # Self-test fixture: full-inspector content MUST be detected.
        if findings:
            print("PASS (negative fixture correctly rejected):")
            for f in findings:
                print(f"  - {f}")
            return 0
        print("FAIL: negative fixture expected findings, none found.")
        return 1

    if findings:
        print("FAIL: release no-op isolation violated:")
        for f in findings:
            print(f"  - {f}")
        return 1
    print("PASS: release no-op isolation clean "
          f"(apks={len(args.apk)}, manifests={len(args.manifest)}).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
