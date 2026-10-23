#!/usr/bin/env python3
"""Compare resolved main-runtime graphs against a separate OkHttp baseline."""
from __future__ import annotations

import argparse
from pathlib import Path
import sys

from release_utils import GateError, ROOT, digest, git_commit, read_json, utc_now, write_json

PROFILES = (
    "baseline", "chuckest", "noop", "brotli", "sample-core-debug",
    "sample-brotli-debug", "sample-core-release", "sample-brotli-release",
)
OPTIONAL = {"brotli", "sample-brotli-debug"}
BASELINE_MODULES = {
    "com.squareup.okhttp3:okhttp", "com.squareup.okio:okio", "com.squareup.okio:okio-jvm",
    "org.jetbrains.kotlin:kotlin-stdlib", "org.jetbrains.kotlin:kotlin-stdlib-common",
    "org.jetbrains.kotlin:kotlin-stdlib-jdk7", "org.jetbrains.kotlin:kotlin-stdlib-jdk8",
    "org.jetbrains:annotations",
}
BASELINE_ANCHORS = {"com.squareup.okhttp3:okhttp", "com.squareup.okio:okio-jvm", "org.jetbrains.kotlin:kotlin-stdlib"}


def modules(graph):
    rows = graph.get("modules", [])
    if not rows:
        raise GateError("Missing/empty module graph cannot establish a baseline")
    result = {}
    for row in rows:
        if not all(isinstance(row.get(key), str) and row[key] for key in ("group", "name", "version")):
            raise GateError("Incomplete resolved module")
        key = row["group"] + ":" + row["name"]
        if key in result:
            raise GateError(f"Duplicate resolved module: {key}")
        result[key] = row["version"]
    return result


def audit(graphs):
    if set(graphs) != set(PROFILES):
        raise GateError("Every baseline, full, no-op and sample runtime graph is required")
    baseline = modules(graphs["baseline"])
    if baseline.get("com.squareup.okhttp3:okhttp") != "4.12.0":
        raise GateError("Baseline OkHttp differs from the pinned 4.12.0 contract; update policy and test together")
    if not set(baseline).issubset(BASELINE_MODULES) or not BASELINE_ANCHORS.issubset(baseline):
        raise GateError("The baseline itself contains non-OkHttp runtime dependencies")
    for profile, graph in graphs.items():
        if graph.get("schema_version") != 1 or graph.get("profile") != profile:
            raise GateError(f"Invalid graph schema/profile: {profile}")
        expected = dict(baseline)
        if profile in OPTIONAL:
            expected["org.brotli:dec"] = "0.1.2"
        actual = modules(graph)
        if actual != expected:
            extra = {k: v for k, v in actual.items() if expected.get(k) != v}
            missing = {k: v for k, v in expected.items() if k not in actual}
            raise GateError(f"{profile}: additional/changed={extra}; missing={missing}")
        projects = set(graph.get("projects", []))
        if profile == "baseline" and projects - {":baseline"}:
            raise GateError("Baseline must not include inspector projects")
        if profile in {"noop", "sample-core-release", "sample-brotli-release"}:
            if projects.intersection({":chuckest", ":chuckest-brotli"}):
                raise GateError(f"{profile}: full inspector/plugin leaked into no-op runtime")
        if profile in {"chuckest", "sample-core-debug"} and ":chuckest-brotli" in projects:
            raise GateError("Optional plugin leaked into the core profile")
    return {"status": "PASS", "profiles": list(PROFILES), "baseline": baseline,
            "optional_addition": {"org.brotli:dec": "0.1.2"}}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    parser.add_argument("--graphs", default="build/reports/dependencies")
    parser.add_argument("--output", default="reports/dependency-audit.json")
    args = parser.parse_args(argv)
    root = args.root.resolve()
    output = root / args.output
    output.unlink(missing_ok=True)
    try:
        directory = root / args.graphs
        graphs = {profile: read_json(directory / (profile + ".json")) for profile in PROFILES}
        result = audit(graphs)
        paths = [(directory / (name + ".json")).relative_to(root).as_posix() for name in PROFILES]
        result.update({"schema_version": 1, "kind": "dependencies",
                       "source_commit": git_commit(root, required=False), "created_at": utc_now(),
                       "report_paths": paths, "report_sha256": {p: digest(root / p) for p in paths}})
        write_json(output, result)
        print("PASS: all 8 main-runtime profiles match their allowed baseline.")
        print("Report:", output)
        return 0
    except (GateError, OSError, ValueError) as exc:
        print("FAIL:", exc, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
