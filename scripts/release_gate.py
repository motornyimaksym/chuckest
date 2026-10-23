#!/usr/bin/env python3
"""Reject release unless source and fresh raw evidence all agree."""
from __future__ import annotations

import argparse
from pathlib import Path
import re
import sys

from evidence import validate_receipt
from release_utils import CHECK_IDS, GateError, ROOT, git_commit, read_json


def preflight(root):
    props = {}
    for line in (root / "gradle.properties").read_text().splitlines():
        if line.strip() and not line.lstrip().startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            props[key.strip()] = value.strip()
    version = props.get("VERSION_NAME", "")
    if not re.fullmatch(r"\d+\.\d+\.\d+(?:-(?:alpha|beta|rc)\.\d+)?", version):
        raise GateError("Release VERSION_NAME must be a fixed non-SNAPSHOT semantic version")
    if "REPLACE_" in props.get("POM_URL", "") or not props.get("POM_URL", "").startswith("https://github.com/"):
        raise GateError("Set POM_URL to the project repository")
    return version


def verify_aggregate(root, aggregate, sha):
    if aggregate.get("schema_version") != 1 or aggregate.get("source_commit") != sha:
        raise GateError("Release aggregate is missing or belongs to another commit")
    checks = aggregate.get("checks", {})
    if set(checks) != set(CHECK_IDS):
        raise GateError("All 10 required checks must exist; no missing evidence may pass")
    for key in CHECK_IDS:
        validate_receipt(root, key, checks[key], sha)
    if aggregate.get("coverage") != checks["coverage"].get("coverage"):
        raise GateError("Aggregate coverage differs from its raw report receipt")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--preflight", action="store_true", help="Check release metadata before expensive CI tests")
    args = parser.parse_args(argv)
    root = args.root.resolve()
    try:
        version = preflight(root)
        sha = git_commit(root, require_clean=True)
        if not args.preflight:
            verify_aggregate(root, read_json(root / "reports/release-evidence.json"), sha)
        label = "PREFLIGHT" if args.preflight else "RELEASE"
        print(f"PASS {label}: {version} at {sha}")
        return 0
    except (GateError, OSError, ValueError, TypeError) as exc:
        print("FAIL:", exc, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
