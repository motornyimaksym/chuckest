#!/usr/bin/env python3
"""Authorize only a reviewed, merged PR into release; direct pushes cannot publish."""
from __future__ import annotations
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from release_utils import GateError, ROOT, git_commit

RELEASE_CODEOWNER_PATTERNS = (
    "/.github/CODEOWNERS",
    "/.github/workflows/**",
    "/.github/dependabot.yml",
    "/scripts/**",
    "/build.gradle.kts",
    "/settings.gradle.kts",
    "/gradle.properties",
    "/gradle/libs.versions.toml",
    "/gradle/wrapper/gradle-wrapper.properties",
)


def matching_merged_releases(pulls, sha, repository):
    return [pull for pull in pulls if pull.get("merged_at")
            and pull.get("merge_commit_sha") == sha
            and pull.get("base", {}).get("ref") == "release"
            and pull.get("base", {}).get("repo", {}).get("full_name") == repository]


def merged_release(pulls, sha, repository):
    return bool(matching_merged_releases(pulls, sha, repository))


def release_codeowners(codeowners_text):
    rules = {}
    for raw_line in codeowners_text.splitlines():
        line = raw_line.partition("#")[0].strip()
        parts = line.split()
        if len(parts) > 1:
            rules[parts[0]] = {candidate.casefold() for candidate in parts[1:]}
    if any(not rules.get(pattern) for pattern in RELEASE_CODEOWNER_PATTERNS):
        return set()
    codeowners = [
        {candidate[1:].casefold() for candidate in rules[pattern]
         if candidate.startswith("@") and "/" not in candidate}
        for pattern in RELEASE_CODEOWNER_PATTERNS
    ]
    return set.intersection(*codeowners)


def repository_owner_is_release_codeowner(codeowners_text, repository_owner):
    return repository_owner.casefold() in release_codeowners(codeowners_text)


def has_current_codeowner_approval(pull, reviews, codeowners):
    author = pull.get("user", {}).get("login", "").casefold()
    head_sha = pull.get("head", {}).get("sha", "").casefold()
    if not author or not head_sha:
        return False
    latest_reviews = {}
    for review in reviews:
        reviewer = review.get("user", {}).get("login", "").casefold()
        if reviewer in codeowners:
            latest_reviews[reviewer] = review
    return any(reviewer != author
               and review.get("state") == "APPROVED"
               and review.get("commit_id", "").casefold() == head_sha
               for reviewer, review in latest_reviews.items())


def flatten_review_pages(pages):
    if not isinstance(pages, list) or any(not isinstance(page, list) for page in pages):
        raise ValueError("Unexpected pull request review response")
    return [review for page in pages for review in page]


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
    pulls_result = subprocess.run(["gh", "api", "repos/" + repository + "/commits/" + sha + "/pulls"], capture_output=True, text=True)
    if pulls_result.returncode:
        raise GateError("Commit is not the recorded merge of a PR into release")
    pulls = json.loads(pulls_result.stdout)
    matching = matching_merged_releases(pulls, sha, repository)
    if not matching:
        raise GateError("Commit is not the recorded merge of a PR into release")
    repository_owner = repository.split("/", 1)[0]
    codeowners_path = ROOT / ".github/CODEOWNERS"
    codeowners_text = codeowners_path.read_text()
    codeowners = release_codeowners(codeowners_text)
    if not codeowners or not repository_owner_is_release_codeowner(codeowners_text, repository_owner):
        raise GateError("Repository owner must remain CODEOWNER for release-sensitive paths")
    approved_pull = None
    for pull in matching:
        number = pull.get("number")
        if not isinstance(number, int) or number < 1:
            continue
        reviews_result = subprocess.run(
            ["gh", "api", "--paginate", "--slurp", "repos/" + repository + "/pulls/" + str(number) + "/reviews"],
            capture_output=True, text=True)
        if reviews_result.returncode:
            raise GateError("Cannot retrieve reviews for the merged release PR")
        reviews = flatten_review_pages(json.loads(reviews_result.stdout))
        if has_current_codeowner_approval(pull, reviews, codeowners):
            approved_pull = pull
            break
    if approved_pull is None:
        raise GateError("Merged release PR lacks a current CODEOWNER approval on its latest commit")
    output = Path(os.environ["GITHUB_OUTPUT"])
    with output.open("a") as stream:
        stream.write("source-sha=" + sha + "\n")
    print("Verified CODEOWNER-approved release merge:", sha)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (GateError, OSError, ValueError, KeyError) as error:
        print("FAIL:", error, file=sys.stderr)
        sys.exit(1)
