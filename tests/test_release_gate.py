"""Regression tests for release blockers using synthetic reports in temporary roots."""
from __future__ import annotations

import copy
import json
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from audit_dependencies import OPTIONAL, PROFILES
from collect_release_evidence import collect
from evidence import coverage, junit, validate_receipt, validate_reports
from release_utils import CHECK_IDS, GateError, digest, relative_report, write_json
from release_gate import preflight, verify_aggregate

SHA = "a" * 40


class EvidenceTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def text(self, name, text):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        return name

    def json(self, name, data):
        write_json(self.root / name, data)
        return name

    def xml(self, name, inner="", count=1):
        cases = "".join(f'<testcase classname="Contracts" name="case{i}">{inner}</testcase>'
                        for i in range(count))
        return self.text(name, f'<testsuite tests="{count}">{cases}</testsuite>')

    def receipt(self, key, names):
        details = validate_reports(key, self.root, names, SHA)
        value = {"schema_version": 1, "check_id": key, "source_commit": SHA, "status": "PASS",
                 "report_paths": names, "report_sha256": {p: digest(self.root / p) for p in names},
                 **details}
        self.json("reports/checks/" + key + ".json", value)
        return value

    def jacoco(self, scope, line=(95, 5), branch=(95, 5), class_name="example/Stream"):
        return self.text("reports/coverage/" + scope + ".xml",
                         '<report name="scope"><package name="example"><class name="' + class_name +
                         '"/></package><counter type="LINE" covered="' + str(line[0]) +
                         '" missed="' + str(line[1]) + '"/><counter type="BRANCH" covered="' +
                         str(branch[0]) + '" missed="' + str(branch[1]) + '"/></report>')

    def structured(self, kind, raw, **fields):
        return self.json("reports/" + kind + ".json",
                         {"schema_version": 1, "kind": kind, "source_commit": SHA,
                          "status": "PASS", "report_paths": raw, **fields})

    def prepare_all(self):
        unit = [self.xml(module + "/build/tests/TEST-real.xml")
                for module in ("chuckest", "chuckest-no-op", "chuckest-brotli")]
        self.receipt("unit", unit)
        for key, api in (("device_min", 21), ("device_modern", 35)):
            self.receipt(key, [self.xml(f"reports/device/api-{api}/chuckest/TEST-device.xml")])
        self.receipt("coverage", [self.jacoco("core"), self.jacoco("critical")])
        raw = [self.xml("reports/contracts/TEST-contracts.xml")]
        parity = self.structured("parity", raw, profile="FULL",
                                 features=[{"id": f"F{i:03}", "status": "PASS",
                                            "tests": ["Contracts.case0"]} for i in range(1, 65)])
        self.receipt("parity", [parity, *raw])
        api = self.structured("api_compatibility", raw, assertions={
            k: True for k in ("full_noop_equal", "kotlin_consumer", "java_consumer", "published_consumer")})
        self.receipt("api_compatibility", [api, *raw])
        noop = self.structured("noop", raw, assertions={
            k: True for k in ("no_full_dependency", "no_brotli_dependency", "no_manifest_components",
                             "no_disk_writes", "no_notification", "network_equivalence", "r8_consumer")})
        self.receipt("noop", [noop, *raw])
        self.prepare_performance()
        graph_paths = []
        base = [
            {"group": "com.squareup.okhttp3", "name": "okhttp", "version": "4.12.0"},
            {"group": "com.squareup.okio", "name": "okio-jvm", "version": "3.6.0"},
            {"group": "org.jetbrains.kotlin", "name": "kotlin-stdlib", "version": "1.8.21"},
        ]
        for profile in PROFILES:
            rows = copy.deepcopy(base)
            if profile in OPTIONAL:
                rows.append({"group": "org.brotli", "name": "dec", "version": "0.1.2"})
            graph_paths.append(self.json("build/reports/dependencies/" + profile + ".json",
                                         {"schema_version": 1, "profile": profile,
                                          "modules": rows, "projects": []}))
        dep = self.structured("dependencies", graph_paths,
                              report_sha256={p: digest(self.root / p) for p in graph_paths})
        self.receipt("dependencies", [dep])
        published = []
        for name in ("chuckest", "chuckest-no-op", "chuckest-brotli"):
            prefix = "build/repository/" + name + "/1.0.0/" + name + "-1.0.0"
            pom = self.text(prefix + ".pom",
                            '<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>'
                            '<groupId>dev.test</groupId><artifactId>' + name +
                            '</artifactId><version>1.0.0</version></project>')
            with zipfile.ZipFile(self.root / (prefix + ".aar"), "w") as out:
                out.writestr("AndroidManifest.xml", "<manifest/>")
                out.writestr("classes.jar", b"synthetic archive-entry fixture")
            with zipfile.ZipFile(self.root / (prefix + "-sources.jar"), "w") as out:
                out.writestr("Example.kt", "class Example")
            published += [pom, prefix + ".aar", prefix + "-sources.jar"]
        self.receipt("publication", published)

    def prepare_performance(self):
        from run_performance import PROFILES as BENCHMARK_PROFILES, BUDGETS, summarize
        raw_paths = {}
        for profile in BENCHMARK_PROFILES:
            prefix = "reports/performance/" + profile
            xml = self.text(prefix + "/junit.xml", '<testsuite tests="1"><testcase classname="dev.chuckest.benchmark.PerformanceDeviceTest" name="measureMatchedWorkloads"/></testsuite>')
            apk = prefix + "/benchmark.apk"
            with zipfile.ZipFile(self.root / apk, "w") as out:
                out.writestr("classes.dex", "synthetic format fixture")
            case = dict(elapsed_ms=100.0, cpu_ms=20, java_heap_peak_bytes=1024, java_heap_delta_bytes=100,
                        native_heap_peak_bytes=1024, native_heap_delta_bytes=100, captured_request_bytes=250000,
                        captured_response_bytes=250000, decoded_response_bytes=250000, max_call_ms=10, transferred_bytes=1024)
            report = dict(schema_version=1, kind="android-performance-raw", measurement="android-device", source_commit=SHA,
                          profile=profile, source_dirty=False, build_type="release", api=35, device="synthetic-validator-fixture",
                          startup_ms=[10, 11, 12], samples_per_case=3, warmups=1,
                          apk_bytes=(self.root / apk).stat().st_size, apk_sha256=digest(self.root / apk), report_paths=[xml, apk],
                          cases={key: [dict(case, requests=100 if key == "concurrency" else 1) for _ in range(3)] for key in BUDGETS})
            raw_paths[profile] = self.json(prefix + ".json", report)
        summary = summarize(self.root, raw_paths, SHA)
        name = self.json("reports/performance.json", summary)
        names = [name, *summary["report_paths"]]
        self.receipt("performance", names)
        return names

    def test_modeled_performance_can_never_satisfy_release(self):
        raw = self.json("reports/model.json", {"measurement": "host-model"})
        report = self.structured("performance", [raw], cases=[])
        with self.assertRaises(GateError):
            validate_reports("performance", self.root, [report, raw], SHA)

    def test_changed_measured_sample_is_not_hidden_by_a_green_summary(self):
        names = self.prepare_performance()
        path = self.root / "reports/performance/core.json"
        value = json.loads(path.read_text())
        value["cases"]["large_request"][0]["captured_request_bytes"] = 999999
        write_json(path, value)
        with self.assertRaises(GateError):
            validate_reports("performance", self.root, names, SHA)

    def test_dirty_or_unmatched_benchmarks_do_not_pass(self):
        names = self.prepare_performance()
        path = self.root / "reports/performance/full.json"
        value = json.loads(path.read_text())
        value["source_dirty"] = True
        write_json(path, value)
        with self.assertRaises(GateError):
            validate_reports("performance", self.root, names, SHA)

    def test_complete_concrete_evidence_aggregates_and_revalidates(self):
        self.prepare_all()
        value = collect(self.root, SHA)
        self.assertEqual(set(value["checks"]), set(CHECK_IDS))
        verify_aggregate(self.root, value, SHA)

    def test_manual_pass_json_is_not_a_report(self):
        name = self.json("pass.json", {"status": "PASS"})
        with self.assertRaises(GateError):
            validate_reports("parity", self.root, [name], SHA)

    def test_zero_skipped_and_failed_tests_do_not_pass(self):
        for count, inner in ((0, ""), (1, "<skipped/>"), (1, "<failure/>"), (1, "<error/>")):
            with self.subTest(count=count, inner=inner):
                name = self.xml("TEST-invalid.xml", inner=inner, count=count)
                with self.assertRaises(GateError):
                    junit([self.root / name])

    def test_unit_receipt_requires_all_modules(self):
        name = self.xml("chuckest/build/TEST-one.xml")
        with self.assertRaises(GateError):
            self.receipt("unit", [name])

    def test_stale_commit_and_changed_report_are_rejected(self):
        name = self.xml("reports/device/api-21/chuckest/TEST-real.xml")
        receipt = self.receipt("device_min", [name])
        with self.assertRaises(GateError):
            validate_receipt(self.root, "device_min", receipt, "b" * 40)
        self.text(name, '<testsuite><testcase name="changed"/></testsuite>')
        with self.assertRaises(GateError):
            validate_receipt(self.root, "device_min", receipt, SHA)

    def test_coverage_cannot_use_zero_denominators_or_below_threshold(self):
        for metrics in ((0, 0), (84, 16)):
            with self.subTest(metrics=metrics):
                names = [self.jacoco("core", line=metrics), self.jacoco("critical")]
                with self.assertRaises(GateError):
                    coverage([self.root / p for p in names])

    def test_critical_coverage_must_be_within_core(self):
        names = [self.jacoco("core"), self.jacoco("critical", class_name="other/Excluded")]
        with self.assertRaises(GateError):
            coverage([self.root / p for p in names])

    def test_parity_must_reference_executed_test_names(self):
        raw = [self.xml("reports/TEST-contract.xml")]
        name = self.structured("parity", raw, profile="FULL",
                               features=[{"id": f"F{i:03}", "status": "PASS",
                                          "tests": ["Invented.test"]} for i in range(1, 65)])
        with self.assertRaises(GateError):
            validate_reports("parity", self.root, [name, *raw], SHA)

    def test_missing_one_receipt_blocks_collector(self):
        self.prepare_all()
        (self.root / "reports/checks/noop.json").unlink()
        with self.assertRaises(GateError):
            collect(self.root, SHA)

    def test_dependency_input_change_invalidates_receipt(self):
        self.prepare_all()
        path = self.root / "build/reports/dependencies/chuckest.json"
        value = json.loads(path.read_text())
        value["modules"].append({"group": "androidx.room", "name": "room-runtime", "version": "2.6.1"})
        write_json(path, value)
        with self.assertRaises(GateError):
            collect(self.root, SHA)

    def test_paths_cannot_escape_repository(self):
        for name in ("../outside.xml", "/tmp/outside.xml"):
            with self.subTest(name=name), self.assertRaises(GateError):
                relative_report(self.root, name)

    def gradle_props(self, version="1.0.0", url="https://github.com/example/repo"):
        self.text("gradle.properties", f"VERSION_NAME={version}\nPOM_URL={url}\n")

    def test_release_metadata_passes_without_development_journals(self):
        self.gradle_props()
        self.assertEqual(preflight(self.root), "1.0.0")

    def test_snapshot_or_invalid_version_blocks_preflight(self):
        for version in ("1.0.0-SNAPSHOT", "latest", "", "1.0"):
            with self.subTest(version=version):
                self.gradle_props(version=version)
                with self.assertRaises(GateError):
                    preflight(self.root)

    def test_missing_or_placeholder_repository_blocks_preflight(self):
        for url in ("", "https://github.com/REPLACE_OWNER/repo", "http://example.com"):
            with self.subTest(url=url):
                self.gradle_props(url=url)
                with self.assertRaises(GateError):
                    preflight(self.root)


if __name__ == "__main__":
    unittest.main()
