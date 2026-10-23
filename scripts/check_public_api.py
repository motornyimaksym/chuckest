#!/usr/bin/env python3
"""Compare the public JVM API surface of the full and no-op Chuckest AARs.

Reads ``classes.jar`` from each AAR, keeps the classes in the
``dev.chuckest.api`` package, dumps their public JVM signatures with
``javap`` and compares the two surfaces.

Normalization rules (narrow and documented):
- only members with ``public`` access are compared;
- Kotlin compiler-generated bridge and internal members (member name
  containing ``$``, e.g. ``writeTransactions$default``) are excluded from the
  comparison and listed in the report for review; the consumer compilation
  fixtures in ``sample`` cover default-argument and overload reachability;
- anonymous/local classes (simple name ending in a digit) are excluded from
  the class list;
- the no-op artifact must not contain any class outside ``dev.chuckest.api``
  (leakage check, F062/F063).

Exit code 0 when the surfaces are identical, 1 otherwise.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

API_PACKAGE = "dev.chuckest.api"
API_PREFIX = API_PACKAGE.replace(".", "/") + "/"
ANON_CLASS = re.compile(r"\$\d+$")
CLASS_LINE = re.compile(
    r"^(?P<modifiers>(?:public\s+|protected\s+|private\s+)?(?:final\s+|abstract\s+|strictfp\s+)*)"
    r"(?P<kind>class|interface|enum)\s+(?P<name>[\w.$]+)"
    r"(?:\s+extends\s+(?P<extends>[^{]+?))?"
    r"(?:\s+implements\s+(?P<implements>[^{]+?))?\s*\{\s*$"
)


def find_javap() -> str:
    candidate = shutil.which("javap")
    if candidate:
        return candidate
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = os.path.join(java_home, "bin", "javap")
        if os.path.isfile(candidate):
            return candidate
    for path in ("/usr/lib/jvm/java-17-openjdk-amd64/bin/javap", "/usr/bin/javap"):
        if os.path.isfile(path):
            return path
    print("FAIL: javap not found; install a JDK 17 toolchain", file=sys.stderr)
    raise SystemExit(1)


def extract_classes_jar(aar_path: str, work_dir: str, label: str) -> str:
    target = os.path.join(work_dir, label)
    os.makedirs(target, exist_ok=True)
    classes_jar = os.path.join(target, "classes.jar")
    with zipfile.ZipFile(aar_path) as aar:
        with aar.open("classes.jar") as source, open(classes_jar, "wb") as sink:
            shutil.copyfileobj(source, sink)
    return classes_jar


def list_classes(classes_jar: str) -> list[str]:
    with zipfile.ZipFile(classes_jar) as classes:
        return sorted(
            name[:-len(".class")].replace("/", ".")
            for name in classes.namelist()
            if name.endswith(".class") and not name.startswith("META-INF")
        )


def javap_dump(javap: str, classpath: str, fqcn: str) -> str:
    result = subprocess.run(
        [javap, "-p", "-classpath", classpath, fqcn],
        capture_output=True, text=True,
    )
    if result.returncode != 0:
        print(f"FAIL: javap failed for {fqcn}:\n{result.stderr}", file=sys.stderr)
        raise SystemExit(1)
    return result.stdout


def normalize_space(value: str | None) -> str:
    return " ".join(value.split()) if value else ""


def member_signature(line: str) -> str:
    return " ".join(line.split())


def member_access(line: str) -> str | None:
    stripped = line.strip()
    for access in ("public", "protected", "private"):
        if stripped.startswith(access + " "):
            return access
    return None


def member_name(signature: str) -> str:
    """Extract the method/field name from a normalized javap member line."""
    body = signature.strip()
    # Constructors and methods: name before the '(' of the parameter list.
    if "(" in body:
        head = body.split("(", 1)[0].rsplit(" ", 1)[-1]
        return head
    # Fields: name before the terminating ';'.
    return body.rstrip(";").rsplit(" ", 1)[-1]


def parse_class(dump: str, fqcn: str) -> tuple[dict, list[str], list[str]]:
    """Return (public surface header, compared public members, excluded compiler members)."""
    header = None
    members: list[str] = []
    excluded: list[str] = []
    for raw_line in dump.splitlines():
        match = CLASS_LINE.match(raw_line)
        if match:
            header = {
                "access": "public",
                "kind": match.group("kind"),
                "name": fqcn,
                "extends": normalize_space(match.group("extends")),
                "implements": normalize_space(match.group("implements")),
            }
            continue
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("Compiled from"):
            continue
        access = member_access(raw_line)
        if access is None or access != "public":
            continue
        signature = member_signature(raw_line)
        if "$" in member_name(signature):
            excluded.append(signature)
            continue
        members.append(signature)
    if header is None:
        print(f"FAIL: could not parse class header for {fqcn}", file=sys.stderr)
        raise SystemExit(1)
    members.sort()
    return header, members, excluded


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("full_aar")
    parser.add_argument("no_op_aar")
    parser.add_argument("--output", type=Path, default=None,
                        help="write the machine-readable parity report here")
    args = parser.parse_args(argv)

    javap = find_javap()

    with tempfile.TemporaryDirectory(prefix="chuckest-parity-") as work_dir:
        full_jar = extract_classes_jar(args.full_aar, work_dir, "full")
        noop_jar = extract_classes_jar(args.no_op_aar, work_dir, "noop")

        full_all = list_classes(full_jar)
        noop_all = list_classes(noop_jar)
        full_classes = [c for c in full_all
                        if c.startswith(API_PACKAGE + ".")
                        and not ANON_CLASS.search(c.split(".")[-1])]
        noop_classes = [c for c in noop_all
                        if c.startswith(API_PACKAGE + ".")
                        and not ANON_CLASS.search(c.split(".")[-1])]

        # Leakage: no-op must only contain public API classes.
        leaked = [c for c in noop_all
                  if not c.startswith(API_PACKAGE + ".")
                  and not ANON_CLASS.search(c.split(".")[-1])]

        surfaces = {}
        excluded_members: dict[str, list[str]] = {}
        for label, jar, classes in (("full", full_jar, full_classes),
                                    ("noop", noop_jar, noop_classes)):
            surfaces[label] = {}
            for fqcn in classes:
                dump = javap_dump(javap, jar, fqcn)
                header, members, excluded = parse_class(dump, fqcn)
                surfaces[label][fqcn] = {"header": header, "members": members}
                if excluded:
                    excluded_members[f"{label}:{fqcn}"] = excluded

        full_only = sorted(set(full_classes) - set(noop_classes))
        noop_only = sorted(set(noop_classes) - set(full_classes))
        differences: dict[str, dict[str, list[str]]] = {}
        for fqcn in sorted(set(full_classes) & set(noop_classes)):
            full_surface = surfaces["full"][fqcn]
            noop_surface = surfaces["noop"][fqcn]
            diff: dict[str, list[str]] = {}
            if full_surface["header"] != noop_surface["header"]:
                diff["header"] = [
                    json.dumps(full_surface["header"], ensure_ascii=False),
                    json.dumps(noop_surface["header"], ensure_ascii=False),
                ]
            if full_surface["members"] != noop_surface["members"]:
                diff["full_only_members"] = sorted(
                    set(full_surface["members"]) - set(noop_surface["members"]))
                diff["no_op_only_members"] = sorted(
                    set(noop_surface["members"]) - set(full_surface["members"]))
            if diff:
                differences[fqcn] = diff

        identical = not (full_only or noop_only or differences or leaked)

        report = {
            "schema_version": 1,
            "tool": "scripts/check_public_api.py",
            "full_aar": os.path.relpath(args.full_aar),
            "no_op_aar": os.path.relpath(args.no_op_aar),
            "javap": javap,
            "identical": identical,
            "full_class_count": len(full_classes),
            "no_op_class_count": len(noop_classes),
            "full_classes": full_classes,
            "no_op_classes": noop_classes,
            "full_only_classes": full_only,
            "no_op_only_classes": noop_only,
            "differences": differences,
            "no_op_leaked_classes": leaked,
            "excluded_compiler_members": excluded_members,
        }

    payload = json.dumps(report, indent=2, ensure_ascii=False) + "\n"
    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(payload, encoding="utf-8")

    if identical:
        print(f"PASS: public API surfaces identical "
              f"({len(full_classes)} classes in dev.chuckest.api).")
        return 0

    print(f"FAIL: public API surfaces differ ({len(full_classes)} full / "
          f"{len(noop_classes)} no-op classes).", file=sys.stderr)
    if full_only:
        print("- full-only classes: " + ", ".join(full_only), file=sys.stderr)
    if noop_only:
        print("- no-op-only classes: " + ", ".join(noop_only), file=sys.stderr)
    if leaked:
        print("- no-op leaked non-api classes: " + ", ".join(leaked), file=sys.stderr)
    for fqcn, diff in differences.items():
        for key, values in diff.items():
            for value in values:
                print(f"- {fqcn} {key}: {value}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
