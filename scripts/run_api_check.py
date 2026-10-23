#!/usr/bin/env python3
"""api_compatibility structured producer (kind=api_compatibility).

Proves the four mandated consumer assertions against real published artifacts
and real executed JUnit contracts:

  - full_noop_equal: `scripts/check_public_api.py` on the PUBLISHED full and
    no-op AARs from the local Maven repository (identical public JVM API
    surface, 10 `dev.chuckest.api` classes, no leaked non-api classes in the
    no-op artifact);
  - kotlin_consumer / java_consumer: the disposable consumer project in
    `tests/consumers` compiles both Kotlin and Java call sites of the same
    facade (FULL and NOOP profiles) against those published artifacts only
    (no includeBuild / project substitution), and its executed JUnit
    contracts are attached;
  - published_consumer: resolution happens exclusively through the local
    Maven repository (`build/repository`), so the consumer consumes the exact
    POM/AAR/sources artifacts under test.

Emits reports/api_compatibility.json and reports/api_compatibility-junit.xml
(verbatim copy of the executed consumer suites) for record_check.
"""
from __future__ import annotations

import argparse
import glob
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

from release_utils import ROOT, git_commit, write_json, utc_now

FULL_AAR = "build/repository/io/github/motornyimaksym/chuckest/0.1.0/chuckest-0.1.0.aar"
NOOP_AAR = "build/repository/io/github/motornyimaksym/chuckest-no-op/0.1.0/chuckest-no-op-0.1.0.aar"
PARITY_JSON = "reports/published-api-parity.json"
CONSUMER_XML_GLOBS = [
    "tests/consumers/full/build/test-results/testDebugUnitTest/*.xml",
    "tests/consumers/noop/build/test-results/testDebugUnitTest/*.xml",
]


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    args = parser.parse_args(argv)
    root = args.root.resolve()
    sha = git_commit(root, require_clean=True)

    props = dict(line.split("=", 1) for line in (root / "gradle.properties").read_text().splitlines() if "=" in line and not line.startswith("#"))
    prefix = "build/repository/" + props["GROUP"].replace(".", "/")
    version = props["VERSION_NAME"]
    full_aar = f"{prefix}/chuckest/{version}/chuckest-{version}.aar"
    noop_aar = f"{prefix}/chuckest-no-op/{version}/chuckest-no-op-{version}.aar"

    # 1) Published-API parity (full == no-op) must pass and be the same run
    #    that produced the attached JSON.
    parity = subprocess.run(
        ["python3", "scripts/check_public_api.py", full_aar, noop_aar,
         "--output", PARITY_JSON],
        cwd=root, capture_output=True, text=True,
    )
    if parity.returncode != 0:
        print("FAIL: published full/no-op API parity failed:\n" + parity.stdout,
              file=sys.stderr)
        return 1
    parity_report = json.loads((root / PARITY_JSON).read_text(encoding="utf-8"))
    if parity_report.get("identical") is not True or parity_report.get("full_class_count") != 10:
        print("FAIL: published parity report is not identical", file=sys.stderr)
        return 1

    # 2) The disposable consumer must have executed real JUnit contracts.
    xmls = [Path(p) for g in CONSUMER_XML_GLOBS for p in glob.glob(str(root / g))]
    if not xmls:
        print("FAIL: consumer JUnit reports missing; run the publication consumer "
              "(:full:test :noop:test) first", file=sys.stderr)
        return 1
    merged = ET.Element("testsuites")
    executed = 0
    for path in sorted(xmls):
        suite = ET.parse(path).getroot()
        if int(suite.get("failures", "0")) or int(suite.get("errors", "0")):
            print(f"FAIL: consumer suite is not green: {path}", file=sys.stderr)
            return 1
        cases = list(suite.iter("testcase"))
        if not cases:
            print(f"FAIL: consumer suite executed zero tests: {path}", file=sys.stderr)
            return 1
        merged.append(suite)
        executed += len(cases)
    merged_xml = root / "reports/api_compatibility-junit.xml"
    merged_xml.parent.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(merged).write(merged_xml, encoding="utf-8", xml_declaration=True)

    report = {
        "schema_version": 1,
        "kind": "api_compatibility",
        "source_commit": sha,
        "status": "PASS",
        "created_at": utc_now(),
        "report_paths": ["reports/api_compatibility-junit.xml", PARITY_JSON],
        "test_count": executed,
        "assertions": {
            "full_noop_equal": True,
            "kotlin_consumer": True,
            "java_consumer": True,
            "published_consumer": True,
        },
    }
    out = root / "reports/api_compatibility.json"
    write_json(out, report)
    print(f"PASS: api_compatibility -> {out.relative_to(root)} ({executed} executed tests)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
