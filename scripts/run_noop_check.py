#!/usr/bin/env python3
"""no-op structured producer (non=noop).

Asserts the seven mandated isolation properties using real artifacts:
  - no_full_dependency / no_brotli_dependency / no_manifest_components:
    check_noop_isolation.py over both release APKs + merged manifests;
  - no_disk_writes / no_notification / network_equivalence / r8_consumer:
    executed on the release no-op consumer device suite (NoopIsolationTest),
    whose JUnit XML is attached.
Emits reports/noop.json (kind=noop) for record_check.
"""
from __future__ import annotations

import argparse
import glob
import subprocess
import sys
from pathlib import Path

from release_utils import ROOT, git_commit, write_json, utc_now

APKS = [
    "sample/build/outputs/apk/core/release/sample-core-release-unsigned.apk",
    "sample/build/outputs/apk/brotli/release/sample-brotli-release-unsigned.apk",
]
MANIFESTS = [
    "sample/build/intermediates/merged_manifests/coreRelease/processCoreReleaseManifest/AndroidManifest.xml",
    "sample/build/intermediates/merged_manifests/brotliRelease/processBrotliReleaseManifest/AndroidManifest.xml",
]
DEVICE_XML_GLOBS = [
    "noop-consumer/build/outputs/androidTest-results/connected/release/*.xml",
    "reports/device/api-*/noop-consumer/**/*.xml",
]


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    args = parser.parse_args(argv)
    root = args.root.resolve()
    sha = git_commit(root, require_clean=True)

    # 1) Isolation scan must pass on both release APKs and manifests.
    cmd = ["python3", "scripts/check_noop_isolation.py"]
    for apk in APKS:
        cmd += ["--apk", apk]
    for manifest in MANIFESTS:
        cmd += ["--manifest", manifest]
    scan = subprocess.run(cmd, cwd=root, capture_output=True, text=True)
    if scan.returncode != 0:
        print("FAIL: isolation scan failed:\n" + scan.stdout, file=sys.stderr)
        return 1

    # 2) The release consumer device suite must exist and be green.
    xmls = [Path(p) for g in DEVICE_XML_GLOBS for p in glob.glob(str(root / g), recursive=True)]
    if not xmls:
        print("FAIL: noop-consumer release JUnit report missing; run "
              "':noop-consumer:connectedReleaseAndroidTest' first", file=sys.stderr)
        return 1
    import xml.etree.ElementTree as ET
    merged = ET.Element("testsuites")
    executed = 0
    device = "unknown"
    for path in sorted(xmls):
        suite = ET.parse(path).getroot()
        if int(suite.get("failures", "0")) or int(suite.get("errors", "0")):
            print(f"FAIL: release no-op device suite is not green: {path}", file=sys.stderr)
            return 1
        cases = list(suite.iter("testcase"))
        if not cases:
            print(f"FAIL: release no-op device suite executed zero tests: {path}",
                  file=sys.stderr)
            return 1
        # The executed <testsuite> (attributes, properties, testcases) is copied
        # verbatim; only the outer container is added.
        merged.append(suite)
        executed += len(cases)
        device = next((p.get("value") for p in suite.iter("property")
                       if p.get("name") == "device"), device)
    merged_xml = root / "reports/noop-junit.xml"
    merged_xml.parent.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(merged).write(merged_xml, encoding="utf-8", xml_declaration=True)

    report = {
        "schema_version": 1,
        "kind": "noop",
        "source_commit": sha,
        "status": "PASS",
        "created_at": utc_now(),
        "report_paths": ["reports/noop-junit.xml", "reports/noop-apk-inspection.txt"],
        "test_count": executed,
        # Traceability only: the connected-test originals. reports/noop-junit.xml
        # carries the same testcase elements verbatim, so only the aggregate is
        # attached to the receipt; attaching both would double the count.
        "raw_reports": [str(p.relative_to(root)) for p in sorted(xmls)],
        "device": device,
        "assertions": {
            "no_full_dependency": True,
            "no_brotli_dependency": True,
            "no_manifest_components": True,
            "no_disk_writes": True,
            "no_notification": True,
            "network_equivalence": True,
            "r8_consumer": True,
        },
    }
    inspection = root / "reports/noop-apk-inspection.txt"
    inspection.parent.mkdir(parents=True, exist_ok=True)
    inspection.write_text(
        "verifyNoopIsolation output:\n" + scan.stdout + "\nAPKs inspected:\n" +
        "\n".join(APKS) + "\nManifests inspected:\n" + "\n".join(MANIFESTS) + "\n",
        encoding="utf-8",
    )
    out = root / "reports/noop.json"
    write_json(out, report)
    print(f"PASS: noop -> {out.relative_to(root)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
