#!/usr/bin/env python3
"""Create one receipt only after parsing actual reports for a clean Git commit."""
from __future__ import annotations

import argparse
from pathlib import Path
import sys

from evidence import validate_reports
from release_utils import (CHECK_IDS, GateError, ROOT, digest, git_commit,
                           relative_report, utc_now, write_json)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("check_id", choices=CHECK_IDS)
    parser.add_argument("--root", type=Path, default=ROOT)
    parser.add_argument("--report", action="append", required=True)
    parser.add_argument("--test-count", type=int, help="Optional cross-check, never a substitute for XML")
    args = parser.parse_args(argv)
    root = args.root.resolve()
    output = root / "reports/checks" / (args.check_id + ".json")
    output.unlink(missing_ok=True)
    try:
        sha = git_commit(root, require_clean=True)
        data = validate_reports(args.check_id, root, args.report, sha)
        if args.test_count is not None and data.get("test_count") != args.test_count:
            raise GateError("--test-count does not match executed tests in raw reports")
        receipt = {"schema_version": 1, "check_id": args.check_id, "status": "PASS",
                   "source_commit": sha, "created_at": utc_now(),
                   "report_paths": args.report,
                   "report_sha256": {p: digest(relative_report(root, p)) for p in args.report},
                   **data}
        write_json(output, receipt)
        print("PASS:", args.check_id, "->", output)
        return 0
    except (GateError, OSError, ValueError, TypeError) as exc:
        print("FAIL:", exc, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
