#!/usr/bin/env python3
"""Aggregate every required receipt after rechecking reports, hashes and Git commit."""
from __future__ import annotations

import argparse
from pathlib import Path
import sys

from evidence import validate_receipt
from release_utils import CHECK_IDS, GateError, ROOT, git_commit, read_json, utc_now, write_json


def collect(root, sha):
    checks = {}
    for key in CHECK_IDS:
        receipt = read_json(root / "reports/checks" / (key + ".json"))
        validate_receipt(root, key, receipt, sha)
        checks[key] = receipt
    return {"schema_version": 1, "source_commit": sha, "created_at": utc_now(),
            "checks": checks, "coverage": checks["coverage"]["coverage"]}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    args = parser.parse_args(argv)
    root = args.root.resolve()
    output = root / "reports/release-evidence.json"
    output.unlink(missing_ok=True)
    try:
        result = collect(root, git_commit(root, require_clean=True))
        write_json(output, result)
        print("PASS: all 10 checks have concrete evidence for the current commit.")
        return 0
    except (GateError, OSError, ValueError, TypeError) as exc:
        print("FAIL:", exc, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
