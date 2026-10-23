"""Fail-closed validation of concrete build/test reports; no third-party Python packages."""
from __future__ import annotations

import math
from pathlib import Path
import re
import xml.etree.ElementTree as ET
import zipfile

from audit_dependencies import PROFILES, audit
from release_utils import (CHECK_IDS, FEATURE_IDS, GateError, digest, read_json,
                           relative_report)

COVERAGE_LIMITS = {"core": {"line": .85, "branch": .75}, "critical": {"line": .95, "branch": .90}}
ASSERTIONS = {
    "api_compatibility": {"full_noop_equal", "kotlin_consumer", "java_consumer", "published_consumer"},
    "noop": {"no_full_dependency", "no_brotli_dependency", "no_manifest_components",
             "no_disk_writes", "no_notification", "network_equivalence", "r8_consumer"},
}
PERFORMANCE_CASES = {"large_request", "large_response", "compressed_expansion", "concurrency", "db_retention"}


def parse_xml(path):
    try:
        # Reports are local build artifacts. Never expand external entities.
        return ET.parse(path).getroot()
    except (ET.ParseError, OSError) as exc:
        raise GateError(f"Invalid XML report: {path}: {exc}") from exc


def junit(paths):
    count = 0
    names = set()
    for path in paths:
        root = parse_xml(path)
        if root.tag not in {"testsuite", "testsuites"}:
            raise GateError(f"Not a JUnit report: {path}")
        cases = list(root.iter("testcase"))
        if not cases:
            raise GateError(f"Zero executed tests: {path}")
        for suite in root.iter("testsuite"):
            for key in ("failures", "errors", "skipped", "disabled"):
                try:
                    if int(suite.get(key, "0")):
                        raise GateError(f"{path}: {key} is not zero")
                except ValueError as exc:
                    raise GateError(f"Malformed JUnit count: {path}") from exc
        if any(node.tag in {"failure", "error", "skipped"} for node in root.iter()):
            raise GateError(f"Failing/skipped tests in {path}; required release suites must execute")
        for case in cases:
            if not case.get("name"):
                raise GateError(f"Unnamed test in {path}")
            names.add(case.get("classname", "") + "." + case.get("name", ""))
        count += len(cases)
    if count == 0:
        raise GateError("At least one real executed test is required")
    return {"test_count": count, "test_names": sorted(names)}


def coverage(paths):
    result = {}
    classes = {}
    for scope in COVERAGE_LIMITS:
        matches = [p for p in paths if p.name == scope + ".xml"]
        if len(matches) != 1:
            raise GateError(f"Exactly one JaCoCo {scope}.xml report is required")
        root = parse_xml(matches[0])
        if root.tag != "report":
            raise GateError("Coverage must come from a JaCoCo XML report")
        classes[scope] = {node.get("name") for node in root.iter("class")}
        if not classes[scope]:
            raise GateError(f"Empty coverage scope: {scope}")
        counters = {node.get("type"): node for node in root.findall("counter")}
        ratios = {}
        for metric in ("LINE", "BRANCH"):
            if metric not in counters:
                raise GateError(f"Missing aggregate {metric} counter in {scope}")
            node = counters[metric]
            try:
                hit, missed = int(node.attrib["covered"]), int(node.attrib["missed"])
            except (KeyError, ValueError) as exc:
                raise GateError("Malformed JaCoCo counters") from exc
            if hit < 0 or missed < 0 or hit + missed <= 0:
                raise GateError("Empty/negative coverage denominator is not a pass")
            ratio = hit / (hit + missed)
            if ratio < COVERAGE_LIMITS[scope][metric.lower()]:
                raise GateError(f"{scope} {metric}: {ratio:.2%} is below policy")
            ratios[metric.lower()] = ratio
        result[scope] = ratios
    if not classes["critical"].issubset(classes["core"]):
        raise GateError("Critical coverage classes must also be in the non-UI core report")
    return {"coverage": result}


def kind_report(paths, kind, sha):
    found = []
    for path in paths:
        if path.suffix == ".json":
            value = read_json(path)
            if value.get("kind") == kind:
                found.append(value)
    if len(found) != 1:
        raise GateError(f"Exactly one structured report with kind={kind} is required")
    value = found[0]
    if value.get("schema_version") != 1 or value.get("source_commit") != sha or value.get("status") != "PASS":
        raise GateError(f"{kind}: invalid schema, stale commit, or failed status")
    return value


def validate_publication(paths):
    poms = [path for path in paths if path.suffix == ".pom"]
    artifacts = set()
    groups_versions = set()
    for path in poms:
        root = parse_xml(path)
        ns = {"m": "http://maven.apache.org/POM/4.0.0"}
        name = root.findtext("m:artifactId", namespaces=ns)
        group = root.findtext("m:groupId", namespaces=ns)
        version = root.findtext("m:version", namespaces=ns)
        if name not in {"chuckest", "chuckest-no-op", "chuckest-brotli"} or not group or not version or name in artifacts:
            raise GateError("Unexpected or duplicate publication POM")
        artifacts.add(name)
        groups_versions.add((group, version))
        aar = path.with_suffix(".aar")
        sources = path.with_name(path.stem + "-sources.jar")
        if aar not in paths or sources not in paths:
            raise GateError(f"Missing AAR/sources pair for {name}")
        try:
            with zipfile.ZipFile(aar) as archive:
                entries = set(archive.namelist())
                if not {"AndroidManifest.xml", "classes.jar"}.issubset(entries):
                    raise GateError(f"Incomplete AAR: {aar}")
                if not archive.read("classes.jar"):
                    raise GateError(f"Empty classes.jar: {aar}")
                if archive.testzip():
                    raise GateError(f"Corrupt AAR: {aar}")
            with zipfile.ZipFile(sources) as archive:
                if not any(n.endswith((".kt", ".java")) for n in archive.namelist()) or archive.testzip():
                    raise GateError(f"No real sources/corrupt sources JAR: {sources}")
        except zipfile.BadZipFile as exc:
            raise GateError(f"Corrupt publication archive: {exc}") from exc
        allowed = {"com.squareup.okhttp3:okhttp", "org.jetbrains.kotlin:kotlin-stdlib"}
        if name == "chuckest-brotli":
            allowed |= {"org.brotli:dec", group + ":chuckest"}
        deps = root.findall("m:dependencies/m:dependency", ns)
        for dep in deps:
            key = dep.findtext("m:groupId", namespaces=ns) + ":" + dep.findtext("m:artifactId", namespaces=ns)
            if key not in allowed:
                raise GateError(f"Unexpected published runtime dependency in {name}: {key}")
    if artifacts != {"chuckest", "chuckest-no-op", "chuckest-brotli"} or len(groups_versions) != 1:
        raise GateError("All three publications with the same group/version are required")
    return {"artifacts": sorted(artifacts)}


def validate_reports(check_id, root, report_names, sha):
    if check_id not in CHECK_IDS or not report_names or len(set(report_names)) != len(report_names):
        raise GateError("Unknown check or empty/duplicate report list")
    paths = [relative_report(root, name) for name in report_names]
    if check_id in {"unit", "device_min", "device_modern"}:
        data = junit(paths)
        if check_id == "unit":
            for module in ("chuckest", "chuckest-no-op", "chuckest-brotli"):
                if not any(module in path.relative_to(root).parts for path in paths):
                    raise GateError(f"Unit evidence is missing module {module}")
        else:
            api = "api-21" if check_id == "device_min" else "api-35"
            if not all(api in path.relative_to(root).parts for path in paths):
                raise GateError(f"Device evidence must be namespaced under {api}")
        return data
    if check_id == "coverage":
        return coverage(paths)
    if check_id == "publication":
        return validate_publication(paths)
    report = kind_report(paths, check_id, sha)
    if check_id == "dependencies":
        names = report.get("report_paths", [])
        hashes = report.get("report_sha256", {})
        if len(names) != len(PROFILES) or set(hashes) != set(names):
            raise GateError("Dependency audit needs all hashed input graphs")
        graphs = {}
        for name in names:
            path = relative_report(root, name)
            if digest(path) != hashes[name]:
                raise GateError("Dependency graph changed after audit")
            value = read_json(path)
            if value.get("profile") in graphs:
                raise GateError("Duplicate graph profile")
            graphs[value.get("profile")] = value
        audit(graphs)
        return {"profiles": list(PROFILES)}
    attached = set(report_names)
    underlying = report.get("report_paths", [])
    if not underlying or not set(underlying).issubset(attached):
        raise GateError(f"{check_id}: attach every raw report listed by the structured producer")
    raw = [relative_report(root, name) for name in underlying]
    if check_id == "parity":
        data = junit([path for path in raw if path.suffix == ".xml"])
        names = set(data["test_names"])
        features = report.get("features", [])
        if report.get("profile") != "FULL" or sorted(row.get("id", "") for row in features) != list(FEATURE_IDS):
            raise GateError("Parity must cover FULL and F001..F064 exactly once")
        for feature in features:
            tests = feature.get("tests", [])
            if feature.get("status") != "PASS" or not tests or not set(tests).issubset(names):
                raise GateError(f"Missing executed contract tests for {feature.get('id')}")
        return {"feature_count": len(features), "test_count": data["test_count"]}
    if check_id in ASSERTIONS:
        values = report.get("assertions", {})
        if not ASSERTIONS[check_id].issubset(values) or any(values[k] is not True for k in ASSERTIONS[check_id]):
            raise GateError(f"{check_id}: required assertions did not pass")
        data = junit([path for path in raw if path.suffix == ".xml"])
        return {"assertion_count": len(ASSERTIONS[check_id]), "test_count": data["test_count"]}
    if check_id == "performance":
        from run_performance import PROFILES as BENCHMARK_PROFILES, BUDGETS, summarize
        if report.get("measurement") != "android-device" or report.get("source_dirty") is not False:
            raise GateError("Performance acceptance requires clean-source Android measurements, not modeled data")
        profiles = {}
        required_metrics = {"elapsed_ms", "cpu_ms", "java_heap_peak_bytes", "java_heap_delta_bytes", "native_heap_peak_bytes", "native_heap_delta_bytes", "captured_request_bytes", "captured_response_bytes", "decoded_response_bytes", "max_call_ms", "transferred_bytes"}
        for path in raw:
            if path.suffix != ".json":
                continue
            value = read_json(path)
            if value.get("kind") != "android-performance-raw":
                continue
            profile = value.get("profile")
            if profile not in BENCHMARK_PROFILES or profile in profiles:
                raise GateError("Duplicate or unexpected measured profile")
            if value.get("source_dirty") is not False or value.get("api") not in {21, 35} or not value.get("device"):
                raise GateError("Missing benchmark device/source provenance")
            startup = value.get("startup_ms", [])
            if len(startup) < 3 or not all(isinstance(x, (int, float)) and not isinstance(x, bool) and math.isfinite(x) and x >= 0 for x in startup):
                raise GateError("Measured startup samples are required")
            if set(value.get("cases", {})) != PERFORMANCE_CASES:
                raise GateError("All measured workload cases are required")
            for scenario, samples in value["cases"].items():
                if len(samples) < 3:
                    raise GateError("At least three device samples are required")
                for sample in samples:
                    if not required_metrics.issubset(sample) or not all(isinstance(sample[k], (int, float)) and not isinstance(sample[k], bool) and math.isfinite(sample[k]) and sample[k] >= 0 for k in required_metrics):
                        raise GateError("Invalid measured sample")
                    if sample.get("requests") != (100 if scenario == "concurrency" else 1) or sample["transferred_bytes"] <= 0:
                        raise GateError("The actual HTTP workload was not completed")
                    if sample["elapsed_ms"] > 30_000 or max(sample["java_heap_delta_bytes"], sample["native_heap_delta_bytes"]) > 64 * 1024 * 1024:
                        raise GateError("Workload completion or heap budget exceeded")
            names = value.get("report_paths", [])
            if not names or not set(names).issubset(attached):
                raise GateError("Attach each benchmark APK and executed JUnit report")
            apk = [relative_report(root, name) for name in names if name.endswith(".apk")]
            if len(apk) != 1 or digest(apk[0]) != value.get("apk_sha256") or apk[0].stat().st_size != value.get("apk_bytes"):
                raise GateError("Measured APK differs from benchmark provenance")
            with zipfile.ZipFile(apk[0]) as archive:
                if "classes.dex" not in archive.namelist() or archive.testzip():
                    raise GateError("Benchmark APK is invalid")
            tests = junit([relative_report(root, name) for name in names if name.endswith(".xml")])
            if not any("PerformanceDeviceTest.measureMatchedWorkloads" in name for name in tests["test_names"]):
                raise GateError("Benchmark instrumentation did not execute")
            profiles[profile] = path.relative_to(root).as_posix()
        expected = summarize(root, profiles, sha)
        if report.get("cases") != expected["cases"] or report.get("comparisons") != expected["comparisons"]:
            raise GateError("Performance summary differs from measured raw samples")
        if any(row["value"] > row["limit"] for row in expected["cases"]):
            raise GateError("Measured performance limit exceeded")
        return {"case_count": len(BUDGETS), "profile_count": len(profiles)}
    raise GateError(f"Unsupported check: {check_id}")


def validate_receipt(root: Path, check_id: str, receipt: dict, sha: str):
    if (receipt.get("schema_version") != 1 or receipt.get("check_id") != check_id
            or receipt.get("source_commit") != sha or receipt.get("status") != "PASS"):
        raise GateError(f"{check_id}: receipt is absent, failed, malformed or from another commit")
    names = receipt.get("report_paths", [])
    hashes = receipt.get("report_sha256", {})
    if not names or set(names) != set(hashes):
        raise GateError(f"{check_id}: every report needs a digest")
    for name in names:
        if digest(relative_report(root, name)) != hashes[name]:
            raise GateError(f"{check_id}: report changed after receipt creation: {name}")
    derived = validate_reports(check_id, root, names, sha)
    for key, value in derived.items():
        if receipt.get(key) != value:
            raise GateError(f"{check_id}: receipt {key} differs from parsed raw evidence")
    return derived
