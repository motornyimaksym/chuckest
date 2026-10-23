#!/usr/bin/env python3
"""Produce receipts from checks actually run by the release workflows."""
from pathlib import Path
import argparse
import subprocess
import sys
from release_utils import ROOT, GateError, read_json


def run(script, *args):
    subprocess.run([sys.executable, str(ROOT / "scripts" / script), *args], cwd=ROOT, check=True)


def record(name, paths):
    paths = sorted(set(str(p.relative_to(ROOT)) if p.is_absolute() else p.as_posix() for p in paths))
    if not paths:
        raise GateError("No actual reports for " + name)
    args = [name]
    for path in paths:
        args += ["--report", path]
    run("record_check.py", *args)


def structured(name, producer):
    run(producer)
    path = ROOT / "reports" / (name + ".json")
    value = read_json(path)
    record(name, [path, *(ROOT / p for p in value["report_paths"])])


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("group", choices=("build", "gate", "performance"))
    args = parser.parse_args(argv)
    if args.group == "performance":
        path = ROOT / "reports/performance.json"
        record("performance", [path, *(ROOT / p for p in read_json(path)["report_paths"])])
        return
    if args.group == "build":
        paths = []
        for module, variant in (("chuckest", "testDebugUnitTest"), ("chuckest-no-op", "testReleaseUnitTest"), ("chuckest-brotli", "testDebugUnitTest")):
            paths += list((ROOT / module / "build/test-results" / variant).glob("TEST-*.xml"))
        record("unit", paths)
        record("dependencies", [ROOT / "reports/dependency-audit.json"])
        structured("api_compatibility", "run_api_check.py")
        publications = []
        for pom in (ROOT / "build/repository").rglob("*.pom"):
            publications += [pom, pom.with_suffix(".aar"), pom.with_name(pom.stem + "-sources.jar"),
                             pom.with_name(pom.stem + "-javadoc.jar"), pom.with_suffix(".module")]
        record("publication", publications)
    else:
        structured("parity", "run_parity.py")
        structured("noop", "run_noop_check.py")
        record("coverage", list((ROOT / "chuckest/build/reports/coverage").glob("*.xml")))


if __name__ == "__main__":
    main()
