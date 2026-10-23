#!/usr/bin/env python3
"""Authorize only a merged PR into release; direct branch pushes cannot publish."""
from __future__ import annotations
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from release_utils import GateError, ROOT, git_commit


def merged_release(pulls, sha, repository):
    return any(pull.get("merged_at") and pull.get("merge_commit_sha") == sha
               and pull.get("base", {}).get("ref") == "release"
               and pull.get("base", {}).get("repo", {}).get("full_name") == repository for pull in pulls)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verification-only", action="store_true")
    args = parser.parse_args()
    sha = git_commit(ROOT, require_clean=True)
    if args.verification_only:
        if os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("GITHUB_EVENT_NAME") != "workflow_dispatch" or os.environ.get("GITHUB_SHA") != sha:
            raise GateError("Verification-only mode requires an exact manually dispatched commit")
        with Path(os.environ["GITHUB_OUTPUT"]).open("a") as stream:
            stream.write("source-sha=" + sha + "\n")
        print("Verification only; publication is disabled")
        return 0
    if os.environ.get("GITHUB_REF") != "refs/heads/release" or os.environ.get("GITHUB_EVENT_NAME") != "push" or os.environ.get("GITHUB_SHA") != sha:
        raise GateError("Release publishing requires an exact release-branch push")
    repository = os.environ.get("GITHUB_REPOSITORY", "")
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
        raise GateError("Invalid GitHub repository")
    expected_url = "POM_URL=https://github.com/" + repository
    if expected_url not in (ROOT / "gradle.properties").read_text().splitlines():
        raise GateError("Repository does not own the configured publication metadata")
    result = subprocess.run(["gh", "api", "repos/" + repository + "/commits/" + sha + "/pulls"], capture_output=True, text=True)
    if result.returncode or not merged_release(json.loads(result.stdout), sha, repository):
        raise GateError("Commit is not the recorded merge of a PR into release")
    output = Path(os.environ["GITHUB_OUTPUT"])
    with output.open("a") as stream:
        stream.write("source-sha=" + sha + "\n")
    print("Verified merged release commit:", sha)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (GateError, OSError, ValueError, KeyError) as error:
        print("FAIL:", error, file=sys.stderr)
        sys.exit(1)
