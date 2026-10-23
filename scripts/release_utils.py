"""Shared, standard-library-only release evidence utilities."""
from __future__ import annotations

import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

FEATURE_IDS = tuple(f"F{i:03d}" for i in range(1, 65))
CHECK_IDS = (
    "unit", "device_min", "device_modern", "parity", "coverage",
    "dependencies", "api_compatibility", "noop", "performance", "publication",
)
ROOT = Path(__file__).resolve().parents[1]


class GateError(ValueError):
    """A required invariant or proof is missing."""


def utc_now():
    return dt.datetime.now(dt.timezone.utc).replace(microsecond=0).isoformat()


def atomic_write(path: Path, text: str):
    path.parent.mkdir(parents=True, exist_ok=True)
    temp_path = None
    try:
        with tempfile.NamedTemporaryFile("w", encoding="utf-8", newline="\n",
                                         dir=path.parent, prefix="." + path.name + ".",
                                         delete=False) as out:
            temp_path = Path(out.name)
            out.write(text)
            out.flush()
            os.fsync(out.fileno())
        os.replace(temp_path, path)
        temp_path = None
        if os.name == "posix":
            descriptor = os.open(path.parent, os.O_RDONLY)
            try:
                os.fsync(descriptor)
            finally:
                os.close(descriptor)
    finally:
        if temp_path is not None:
            temp_path.unlink(missing_ok=True)


def write_json(path: Path, value):
    atomic_write(path, json.dumps(value, ensure_ascii=False, indent=2) + "\n")


def read_json(path: Path):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise GateError(f"Cannot read valid JSON: {path}: {exc}") from exc


def git_commit(root: Path, require_clean=False, required=True):
    def run(*args):
        return subprocess.run(["git", "-C", str(root), *args], text=True,
                              capture_output=True, check=False)
    top = run("rev-parse", "--show-toplevel")
    if top.returncode != 0 or Path(top.stdout.strip()).resolve() != root.resolve():
        if required:
            raise GateError("Initialize/commit this project as its own Git repository before release evidence")
        return None
    result = run("rev-parse", "HEAD")
    sha = result.stdout.strip()
    if result.returncode or not re.fullmatch(r"[0-9a-f]{40}", sha):
        if required:
            raise GateError("A real Git HEAD commit is required")
        return None
    if require_clean:
        status = run("status", "--porcelain", "--untracked-files=normal")
        if status.returncode or status.stdout.strip():
            raise GateError("Commit or safely preserve source changes before collecting evidence for HEAD")
    return sha


def relative_report(root: Path, relative):
    path = Path(relative)
    if path.is_absolute() or ".." in path.parts:
        raise GateError(f"Report must be a repository-relative path: {relative}")
    resolved = (root / path).resolve()
    if not resolved.is_relative_to(root.resolve()) or not resolved.is_file():
        raise GateError(f"Report is absent or outside repository: {relative}")
    if resolved.stat().st_size == 0:
        raise GateError(f"Report is empty: {relative}")
    return resolved


def digest(path: Path):
    hasher = hashlib.sha256()
    with path.open("rb") as src:
        for chunk in iter(lambda: src.read(1024 * 1024), b""):
            hasher.update(chunk)
    return hasher.hexdigest()
