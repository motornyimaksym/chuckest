#!/usr/bin/env python3
"""Run matched Android release workloads and collect measured performance evidence."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import statistics
import subprocess
import sys
import xml.etree.ElementTree as ET

from release_utils import ROOT, GateError, digest, git_commit, read_json, utc_now, write_json

PROFILES = ("baseline", "core", "full", "noop")
BUDGETS = {
    "large_request": ("captured_request_bytes", "bytes", 300_000),
    "large_response": ("captured_response_bytes", "bytes", 300_000),
    "compressed_expansion": ("decoded_expansion_ratio", "ratio", 40.0),
    "concurrency": ("max_call_ms", "ms", 250.0),
    "db_retention": ("elapsed_ms", "ms", 5_000.0),
}


def command(args, root, log=None):
    result = subprocess.run(args, cwd=root, capture_output=True, text=True)
    if log:
        log.parent.mkdir(parents=True, exist_ok=True)
        log.write_text(result.stdout + result.stderr)
    if result.returncode:
        raise GateError(f"Command failed ({result.returncode}): {args[0]}; " + (f"see {log}" if log else (result.stdout + result.stderr)[-1200:]))
    return result.stdout


def summarize(root, raw_paths, sha, dirty=False):
    raw = {profile: read_json(root / path) for profile, path in raw_paths.items()}
    if set(raw) != set(PROFILES):
        raise GateError("All four matched profiles are required")
    environments = {(r.get("api"), r.get("device"), r.get("build_type")) for r in raw.values()}
    if len(environments) != 1 or next(iter(environments))[2] != "release":
        raise GateError("Profiles must use the same device/API and release build")
    cases = []
    comparisons = {}
    for scenario, (metric, unit, limit) in BUDGETS.items():
        values = []
        comparisons[scenario] = {}
        for profile, report in raw.items():
            if (report.get("measurement") != "android-device" or report.get("source_commit") != sha
                    or report.get("profile") != profile or report.get("warmups", 0) < 1):
                raise GateError("Missing device provenance or wrong source commit")
            samples = report.get("cases", {}).get(scenario, [])
            if len(samples) < 3:
                raise GateError("At least three measured samples are required per case/profile")
            measured = []
            for sample in samples:
                if scenario == "compressed_expansion":
                    value = sample["decoded_response_bytes"] / max(1, sample["captured_response_bytes"])
                else:
                    value = sample[metric]
                if profile in {"core", "full"}:
                    values.append(value)
                    if scenario in {"large_request", "large_response"} and value <= 0:
                        raise GateError("The measured capture is absent")
                measured.append(sample["elapsed_ms"])
            comparisons[scenario][profile] = {
                "median_elapsed_ms": statistics.median(measured),
                "max_cpu_ms": max(s["cpu_ms"] for s in samples),
                "max_java_heap_delta_bytes": max(s["java_heap_delta_bytes"] for s in samples),
                "max_native_heap_delta_bytes": max(s["native_heap_delta_bytes"] for s in samples),
            }
        for profile in ("core", "full", "noop"):
            comparisons[scenario][profile]["elapsed_overhead_ms"] = (
                comparisons[scenario][profile]["median_elapsed_ms"] - comparisons[scenario]["baseline"]["median_elapsed_ms"])
        cases.append({"id": scenario, "metric": metric, "unit": unit, "limit": limit,
                      "value": max(values), "samples": min(len(raw[p]["cases"][scenario]) for p in ("core", "full")),
                      "budget_reference": "docs/PERFORMANCE.md"})
    paths = list(raw_paths.values())
    for report in raw.values():
        paths += report["report_paths"]
    paths = sorted(set(paths))
    return {"schema_version": 1, "kind": "performance", "measurement": "android-device", "source_commit": sha,
            "source_dirty": dirty, "status": "PASS" if all(row["value"] <= row["limit"] for row in cases) and not dirty else "UNVERIFIED",
            "created_at": utc_now(), "profiles": list(PROFILES), "cases": cases, "comparisons": comparisons,
            "report_paths": paths}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    parser.add_argument("--samples", type=int, default=3)
    parser.add_argument("--allow-dirty", action="store_true", help="Local development only; results cannot satisfy the release gate")
    args = parser.parse_args(argv)
    root = args.root.resolve()
    if args.samples < 3:
        parser.error("--samples must be >= 3")
    sha = git_commit(root, require_clean=not args.allow_dirty)
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        raise GateError("ANDROID_HOME is required")
    adb = str(Path(sdk) / "platform-tools/adb")
    devices = command([adb, "devices"], root)
    if len(re.findall(r"\tdevice$", devices, re.M)) != 1:
        raise GateError("Connect exactly one Android device")
    api = command([adb, "shell", "getprop", "ro.build.version.sdk"], root).strip()
    raw_paths = {}
    base = Path("reports/performance") / ("api-" + api)
    for profile in PROFILES:
        variant = profile.capitalize() + "Release"
        log = root / base / (profile + "-gradle.log")
        gradle = [str(root / "gradlew"), "--no-daemon", "--no-parallel", "-PbenchmarkCommit=" + sha, "-PbenchmarkSamples=" + str(args.samples), "-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true"]
        command(gradle + [":benchmark:assemble" + variant, ":benchmark:assemble" + variant + "AndroidTest"], root, log)
        apk = Path(f"benchmark/build/outputs/apk/{profile}/release/benchmark-{profile}-release.apk")
        test_apks = list((root / f"benchmark/build/outputs/apk/androidTest/{profile}/release").glob("*.apk"))
        if len(test_apks) != 1:
            raise GateError("Benchmark test APK is missing or ambiguous")
        package = "dev.chuckest.benchmark." + profile
        command([adb, "install", "-r", str(root / apk)], root)
        command([adb, "install", "-r", str(test_apks[0])], root)
        startup = []
        for iteration in range(args.samples + 1):
            command([adb, "shell", "am", "force-stop", package], root)
            out = command([adb, "shell", "am", "start", "-W", "-n", package + "/dev.chuckest.benchmark.BenchmarkActivity"], root)
            found = re.search(r"^TotalTime:\s*(\d+)", out, re.M)
            if not found or "Status: ok" not in out:
                raise GateError("Startup measurement failed")
            if iteration:
                startup.append(int(found.group(1)))
        command([adb, "shell", "am", "force-stop", package], root)
        remote = f"/sdcard/Android/data/{package}/files/performance.json"
        command([adb, "shell", "rm", "-f", remote], root)
        command(gradle + [":benchmark:connected" + variant + "AndroidTest", "-Pandroid.testInstrumentationRunnerArguments.class=dev.chuckest.benchmark.PerformanceDeviceTest"], root, log)
        output = root / base / (profile + ".json")
        command([adb, "pull", remote, str(output)], root)
        value = read_json(output)
        junit_paths = list((root / "benchmark/build/outputs/androidTest-results/connected/release/flavors" / profile).rglob("*.xml"))
        if not junit_paths:
            raise GateError("Measured profile has no instrumentation XML")
        destination = root / base / profile
        destination.mkdir(parents=True, exist_ok=True)
        reports = []
        import shutil
        for index, source in enumerate(junit_paths):
            target = destination / f"junit-{index}.xml"
            shutil.copy2(source, target)
            reports.append(target.relative_to(root).as_posix())
        target_apk = destination / "benchmark.apk"
        shutil.copy2(root / apk, target_apk)
        reports.append(target_apk.relative_to(root).as_posix())
        value.update(startup_ms=startup, apk_bytes=target_apk.stat().st_size, apk_sha256=digest(target_apk), report_paths=reports,
                     source_dirty=args.allow_dirty)
        write_json(output, value)
        raw_paths[profile] = output.relative_to(root).as_posix()
        print(f"Measured {profile} on API {api}", flush=True)
    summary = summarize(root, raw_paths, sha, args.allow_dirty)
    write_json(root / "reports/performance.json", summary)
    if summary["status"] != "PASS" and not args.allow_dirty:
        raise GateError("Measured performance budget exceeded")
    print("Performance evidence:", summary["status"])
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (GateError, OSError, ValueError, KeyError) as error:
        print("FAIL:", error, file=sys.stderr)
        sys.exit(1)
