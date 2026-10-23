"""Policy regressions for resolved runtime graphs, independent of Gradle/network."""
from __future__ import annotations

from contextlib import redirect_stderr, redirect_stdout
from copy import deepcopy
import hashlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parents[1] / "scripts"
sys.path.insert(0, str(SCRIPTS))

import audit_dependencies
from release_utils import GateError


# Representative Android resolution of the pinned OkHttp-only baseline. Keep this
# fixture self-contained: bootstrap CI must not rely on a pre-existing Gradle run.
BASELINE = {
    "com.squareup.okhttp3:okhttp": "4.12.0",
    "com.squareup.okio:okio": "3.6.0",
    "com.squareup.okio:okio-jvm": "3.6.0",
    "org.jetbrains.kotlin:kotlin-stdlib": "1.8.21",
    "org.jetbrains.kotlin:kotlin-stdlib-common": "1.9.10",
    "org.jetbrains.kotlin:kotlin-stdlib-jdk7": "1.8.21",
    "org.jetbrains.kotlin:kotlin-stdlib-jdk8": "1.8.21",
    "org.jetbrains:annotations": "13.0",
}
PROFILE_PROJECTS = {
    "baseline": [":baseline"],
    "chuckest": [":chuckest"],
    "noop": [":chuckest-no-op"],
    "brotli": [":chuckest-brotli", ":chuckest"],
    "sample-core-debug": [":sample", ":chuckest"],
    "sample-brotli-debug": [":sample", ":chuckest", ":chuckest-brotli"],
    "sample-core-release": [":sample", ":chuckest-no-op"],
    "sample-brotli-release": [":sample", ":chuckest-no-op"],
}


def resolved_module(coordinate, version):
    group, name = coordinate.split(":")
    return {"group": group, "name": name, "version": version}


def valid_graphs():
    result = {}
    for profile, projects in PROFILE_PROJECTS.items():
        dependencies = dict(BASELINE)
        if profile in {"brotli", "sample-brotli-debug"}:
            dependencies["org.brotli:dec"] = "0.1.2"
        result[profile] = {
            "schema_version": 1,
            "profile": profile,
            "configuration": profile + "RuntimeClasspath",
            "modules": [resolved_module(name, version) for name, version in dependencies.items()],
            "projects": list(projects),
        }
    return result


def set_version(graph, coordinate, version):
    group, name = coordinate.split(":")
    for row in graph["modules"]:
        if row["group"] == group and row["name"] == name:
            row["version"] = version
            return
    raise AssertionError(f"Fixture has no {coordinate}")


class DependencyPolicyTests(unittest.TestCase):
    def test_exact_baseline_passes_with_brotli_only_in_opted_in_debug_profiles(self):
        graphs = valid_graphs()
        original = deepcopy(graphs)
        report = audit_dependencies.audit(graphs)
        self.assertEqual(report["status"], "PASS")
        self.assertEqual(set(report["profiles"]), set(PROFILE_PROJECTS))
        self.assertEqual(len(report["profiles"]), 8)
        self.assertEqual(report["baseline"], BASELINE)
        self.assertEqual(report["optional_addition"], {"org.brotli:dec": "0.1.2"})
        self.assertEqual(graphs, original)

    def test_runtime_androidx_addition_is_rejected_in_every_inspector_profile(self):
        for profile in PROFILE_PROJECTS.keys() - {"baseline"}:
            with self.subTest(profile=profile):
                graphs = valid_graphs()
                graphs[profile]["modules"].append(resolved_module("androidx.core:core", "1.15.0"))
                with self.assertRaises(GateError):
                    audit_dependencies.audit(graphs)

    def test_inspector_cannot_upgrade_host_okhttp_okio_or_kotlin(self):
        changes = {
            "com.squareup.okhttp3:okhttp": "5.0.0",
            "com.squareup.okio:okio-jvm": "3.9.0",
            "org.jetbrains.kotlin:kotlin-stdlib": "2.2.10",
        }
        for profile in PROFILE_PROJECTS.keys() - {"baseline"}:
            for coordinate, version in changes.items():
                with self.subTest(profile=profile, coordinate=coordinate):
                    graphs = valid_graphs()
                    set_version(graphs[profile], coordinate, version)
                    with self.assertRaises(GateError):
                        audit_dependencies.audit(graphs)

    def test_brotli_dependency_cannot_leak_into_core_noop_or_either_release_flavor(self):
        for profile in {"chuckest", "noop", "sample-core-debug", "sample-core-release", "sample-brotli-release"}:
            with self.subTest(profile=profile):
                graphs = valid_graphs()
                graphs[profile]["modules"].append(resolved_module("org.brotli:dec", "0.1.2"))
                with self.assertRaises(GateError):
                    audit_dependencies.audit(graphs)

    def test_optional_profiles_require_the_pinned_decoder_and_no_other_addition(self):
        for profile in ("brotli", "sample-brotli-debug"):
            with self.subTest(profile=profile, case="missing decoder"):
                graphs = valid_graphs()
                graphs[profile]["modules"] = [row for row in graphs[profile]["modules"]
                                                if row["group"] != "org.brotli"]
                with self.assertRaises(GateError):
                    audit_dependencies.audit(graphs)
            with self.subTest(profile=profile, case="changed decoder"):
                graphs = valid_graphs()
                set_version(graphs[profile], "org.brotli:dec", "0.1.1")
                with self.assertRaises(GateError):
                    audit_dependencies.audit(graphs)

    def test_noop_and_release_cannot_include_the_real_inspector_projects(self):
        for profile in ("noop", "sample-core-release", "sample-brotli-release"):
            for project in (":chuckest", ":chuckest-brotli"):
                with self.subTest(profile=profile, project=project):
                    graphs = valid_graphs()
                    graphs[profile]["projects"].append(project)
                    with self.assertRaises(GateError):
                        audit_dependencies.audit(graphs)

    def test_optional_project_cannot_leak_into_core_even_with_no_external_delta(self):
        for profile in ("chuckest", "sample-core-debug"):
            with self.subTest(profile=profile):
                graphs = valid_graphs()
                graphs[profile]["projects"].append(":chuckest-brotli")
                with self.assertRaises(GateError):
                    audit_dependencies.audit(graphs)

    def test_every_profile_is_required_and_an_extra_profile_is_not_silently_ignored(self):
        for profile in PROFILE_PROJECTS:
            with self.subTest(missing=profile):
                graphs = valid_graphs()
                del graphs[profile]
                with self.assertRaises(GateError):
                    audit_dependencies.audit(graphs)
        graphs = valid_graphs()
        graphs["unreviewed-profile"] = deepcopy(graphs["baseline"])
        with self.assertRaises(GateError):
            audit_dependencies.audit(graphs)

    def test_empty_or_truncated_module_graph_does_not_count_as_zero_dependencies(self):
        for profile in PROFILE_PROJECTS:
            for case in ("empty", "missing modules", "missing transitive"):
                with self.subTest(profile=profile, case=case):
                    graphs = valid_graphs()
                    if case == "empty":
                        graphs[profile]["modules"] = []
                    elif case == "missing modules":
                        del graphs[profile]["modules"]
                    else:
                        graphs[profile]["modules"] = [row for row in graphs[profile]["modules"]
                                                     if row["name"] != "okio-jvm"]
                    with self.assertRaises(GateError):
                        audit_dependencies.audit(graphs)

    def test_duplicate_or_incomplete_resolved_modules_are_rejected(self):
        graphs = valid_graphs()
        graphs["chuckest"]["modules"].append(deepcopy(graphs["chuckest"]["modules"][0]))
        with self.assertRaises(GateError):
            audit_dependencies.audit(graphs)
        for field in ("group", "name", "version"):
            for invalid in (None, "", 123):
                with self.subTest(field=field, invalid=invalid):
                    graphs = valid_graphs()
                    graphs["chuckest"]["modules"][0][field] = invalid
                    with self.assertRaises(GateError):
                        audit_dependencies.audit(graphs)

    def test_schema_and_profile_identity_must_match_each_file(self):
        for profile in PROFILE_PROJECTS:
            for field, value in (("schema_version", 2), ("profile", "wrong-profile")):
                with self.subTest(profile=profile, field=field):
                    graphs = valid_graphs()
                    graphs[profile][field] = value
                    with self.assertRaises(GateError):
                        audit_dependencies.audit(graphs)

    def test_polluted_baseline_cannot_legitimize_an_unwanted_dependency(self):
        pollutants = {
            "androidx.core:core": "1.15.0",
            "org.jetbrains.kotlin:kotlin-reflect": "1.8.21",
            "com.squareup.okhttp3:logging-interceptor": "4.12.0",
            "com.squareup.okio:okio-fakefilesystem": "3.6.0",
            "org.jetbrains:annotations-extra": "13.0",
            "org.brotli:dec": "0.1.2",
        }
        for coordinate, version in pollutants.items():
            with self.subTest(coordinate=coordinate):
                graphs = valid_graphs()
                for graph in graphs.values():
                    if not any(row["group"] + ":" + row["name"] == coordinate for row in graph["modules"]):
                        graph["modules"].append(resolved_module(coordinate, version))
                with self.assertRaises(GateError):
                    audit_dependencies.audit(graphs)

    def test_baseline_requires_pinned_okhttp_and_real_okio_and_kotlin_anchors(self):
        graphs = valid_graphs()
        for graph in graphs.values():
            set_version(graph, "com.squareup.okhttp3:okhttp", "5.0.0")
        with self.assertRaises(GateError):
            audit_dependencies.audit(graphs)
        for coordinate in ("com.squareup.okhttp3:okhttp", "com.squareup.okio:okio-jvm",
                           "org.jetbrains.kotlin:kotlin-stdlib"):
            with self.subTest(missing=coordinate):
                graphs = valid_graphs()
                for graph in graphs.values():
                    graph["modules"] = [row for row in graph["modules"]
                                        if row["group"] + ":" + row["name"] != coordinate]
                with self.assertRaises(GateError):
                    audit_dependencies.audit(graphs)

    def test_baseline_cannot_depend_on_an_inspector_project(self):
        for project in (":chuckest", ":chuckest-brotli", ":chuckest-no-op", ":sample"):
            with self.subTest(project=project):
                graphs = valid_graphs()
                graphs["baseline"]["projects"].append(project)
                with self.assertRaises(GateError):
                    audit_dependencies.audit(graphs)


class DependencyCliTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="inspector-dependencies-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.directory = self.root / "build" / "reports" / "dependencies"
        self.directory.mkdir(parents=True)
        self.output = self.root / "reports" / "dependency-audit.json"
        for profile, graph in valid_graphs().items():
            (self.directory / (profile + ".json")).write_text(json.dumps(graph), encoding="utf-8")

    def command(self):
        output, errors = io.StringIO(), io.StringIO()
        with redirect_stdout(output), redirect_stderr(errors):
            code = audit_dependencies.main(["--root", str(self.root)])
        return code, output.getvalue(), errors.getvalue()

    def test_success_report_names_and_hashes_all_eight_input_graphs(self):
        code, output, errors = self.command()
        self.assertEqual(code, 0, errors)
        self.assertIn("PASS", output)
        result = json.loads(self.output.read_text(encoding="utf-8"))
        self.assertEqual(result["schema_version"], 1)
        self.assertEqual(result["kind"], "dependencies")
        self.assertEqual(result["status"], "PASS")
        expected_paths = {f"build/reports/dependencies/{profile}.json" for profile in PROFILE_PROJECTS}
        self.assertEqual(set(result["report_paths"]), expected_paths)
        self.assertEqual(set(result["report_sha256"]), expected_paths)
        for path in expected_paths:
            self.assertEqual(result["report_sha256"][path],
                             hashlib.sha256((self.root / path).read_bytes()).hexdigest())
        # Graph audits can run before the project is a Git repository;
        # release evidence adds the separate clean, exact-commit requirement.
        self.assertIsNone(result["source_commit"])

    def test_missing_graph_removes_a_previous_pass_instead_of_leaving_stale_evidence(self):
        self.assertEqual(self.command()[0], 0)
        (self.directory / "sample-brotli-release.json").unlink()
        code, _, errors = self.command()
        self.assertEqual(code, 1)
        self.assertIn("sample-brotli-release.json", errors)
        self.assertFalse(self.output.exists())

    def test_invalid_json_removes_a_previous_pass(self):
        self.assertEqual(self.command()[0], 0)
        (self.directory / "chuckest.json").write_text("{truncated", encoding="utf-8")
        code, _, errors = self.command()
        self.assertEqual(code, 1)
        self.assertIn("Cannot read valid JSON", errors)
        self.assertFalse(self.output.exists())

    def test_policy_violation_removes_a_previous_pass(self):
        self.assertEqual(self.command()[0], 0)
        path = self.directory / "sample-core-release.json"
        graph = json.loads(path.read_text(encoding="utf-8"))
        graph["projects"].append(":chuckest")
        path.write_text(json.dumps(graph), encoding="utf-8")
        code, _, errors = self.command()
        self.assertEqual(code, 1)
        self.assertIn("leaked", errors)
        self.assertFalse(self.output.exists())


if __name__ == "__main__":
    unittest.main()
