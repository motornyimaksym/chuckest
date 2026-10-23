#!/usr/bin/env python3
"""Prepare/sign verified Maven artifacts; publishing requires explicit release-pipeline authorization."""
from __future__ import annotations

import argparse
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET
import zipfile

from release_utils import ROOT, GateError, digest, git_commit, read_json, utc_now, write_json

ARTIFACTS = {"chuckest", "chuckest-no-op", "chuckest-brotli"}
PORTAL_HOST = "central.sonatype.com"
MAX_BUNDLE_BYTES = 1024 * 1024 * 1024


def publication_files(repository, group, version):
    if not re.fullmatch(r"[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)*", group):
        raise GateError("Invalid Maven group")
    if not re.fullmatch(r"\d+\.\d+\.\d+(?:-(?:alpha|beta|rc)\.\d+)?", version):
        raise GateError("A fixed non-SNAPSHOT release version is required")
    repository = repository.resolve()
    result = []
    namespace = {"m": "http://maven.apache.org/POM/4.0.0"}
    for artifact in sorted(ARTIFACTS):
        directory = repository / group.replace(".", "/") / artifact / version
        stem = artifact + "-" + version
        pom = directory / (stem + ".pom")
        metadata = ET.parse(pom).getroot()
        actual = tuple(metadata.findtext("m:" + field, namespaces=namespace) for field in ("groupId", "artifactId", "version"))
        if actual != (group, artifact, version):
            raise GateError("Publication coordinates differ from release metadata")
        for suffix in (".pom", ".aar", "-sources.jar", "-javadoc.jar", ".module"):
            path = directory / (stem + suffix)
            if not path.is_file() or path.is_symlink() or not path.resolve().is_relative_to(repository) or path.stat().st_size == 0:
                raise GateError("Missing, empty or unsafe publication artifact: " + path.name)
            if suffix in (".aar", "-sources.jar", "-javadoc.jar"):
                with zipfile.ZipFile(path) as archive:
                    if archive.testzip():
                        raise GateError("Corrupt publication artifact")
            result.append(path)
    return result


class Signer:
    """Ephemeral GPG home; neither private keys nor passphrases enter argv/logs."""
    def __enter__(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="chuckest-signing-")
        self.home = Path(self.temporary.name)
        self.home.chmod(0o700)
        key = os.environ.get("SIGNING_KEY", "")
        if not key:
            self.temporary.cleanup()
            raise GateError("SIGNING_KEY is required for a signed release bundle")
        try:
            self.call(["--import"], key.encode())
            listing = self.call(["--with-colons", "--list-secret-keys"]).decode()
            self.fingerprint = next(line.split(":")[9] for line in listing.splitlines() if line.startswith("fpr:"))
            requested = os.environ.get("SIGNING_KEY_ID")
            if requested and not self.fingerprint.endswith(requested.upper()):
                raise GateError("Signing key does not match SIGNING_KEY_ID")
            return self
        except BaseException:
            self.__exit__()
            raise

    def call(self, args, data=None):
        result = subprocess.run(["gpg", "--batch", "--no-tty", "--homedir", str(self.home), *args], input=data, capture_output=True)
        if result.returncode:
            raise GateError("GPG operation failed; no signing material is logged")
        return result.stdout

    def sign(self, source, output):
        self.call(["--yes", "--pinentry-mode", "loopback", "--passphrase-fd", "0", "--armor", "--detach-sign",
                   "--local-user", self.fingerprint, "--output", str(output), str(source)],
                  (os.environ.get("SIGNING_PASSWORD", "") + "\n").encode())
        self.call(["--verify", str(output), str(source)])

    def __exit__(self, *args):
        subprocess.run(["gpgconf", "--homedir", str(self.home), "--kill", "gpg-agent"], capture_output=True)
        self.temporary.cleanup()


def prepare_bundle(repository, bundle, group, version, sha, signer=None):
    files = publication_files(repository, group, version)
    bundle.parent.mkdir(parents=True, exist_ok=True)
    originals = {}
    with tempfile.TemporaryDirectory(prefix="chuckest-bundle-") as directory:
        with zipfile.ZipFile(bundle, "w", zipfile.ZIP_DEFLATED) as archive:
            for path in files:
                relative = path.relative_to(repository.resolve()).as_posix()
                originals[relative] = digest(path)
                archive.write(path, relative)
                content = path.read_bytes()
                for algorithm in ("md5", "sha1"):
                    archive.writestr(relative + "." + algorithm, hashlib.new(algorithm, content).hexdigest())
                if signer:
                    signature = Path(directory) / (path.name + ".asc")
                    signer.sign(path, signature)
                    archive.write(signature, relative + ".asc")
    if bundle.stat().st_size > MAX_BUNDLE_BYTES:
        bundle.unlink()
        raise GateError("Central bundle exceeds 1 GiB")
    value = {"schema_version": 1, "source_commit": sha, "group": group, "version": version,
             "signed": signer is not None, "prepared_at": utc_now(), "bundle_sha256": digest(bundle),
             "artifact_sha256": originals}
    write_json(bundle.with_suffix(".json"), value)
    return value


def require_release_context(sha, environment):
    if (environment.get("GITHUB_ACTIONS") != "true" or environment.get("GITHUB_EVENT_NAME") != "push"
            or environment.get("GITHUB_REF") != "refs/heads/release"
            or environment.get("GITHUB_SHA") != sha or environment.get("CHUCKEST_MERGED_RELEASE_SHA") != sha):
        raise GateError("Publishing is allowed only for a verified merged release-branch commit in GitHub Actions")


class PortalClient:
    def __init__(self, username, password):
        if not username or not password:
            raise GateError("Maven Central credentials are required")
        self.authorization = "Bearer " + base64.b64encode((username + ":" + password).encode()).decode()

    def request(self, method, path, content=b"", content_type="application/json"):
        if not path.startswith("/api/v1/publisher/"):
            raise GateError("Unexpected Central API path")
        connection = http.client.HTTPSConnection(PORTAL_HOST, timeout=30)
        try:
            connection.request(method, path, body=content,
                               headers={"Authorization": self.authorization, "Content-Type": content_type})
            response = connection.getresponse()
            payload = response.read(65_537)
            if response.status not in (200, 201, 202, 204) or len(payload) > 65_536:
                raise GateError(f"Central API rejected request (HTTP {response.status}); credentials are not logged")
            return payload
        finally:
            connection.close()

    def upload(self, bundle, name):
        from urllib.parse import urlencode
        boundary = "chuckest-" + uuid.uuid4().hex
        prefix = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"bundle\"; filename=\"bundle.zip\"\r\n"
                  "Content-Type: application/octet-stream\r\n\r\n").encode()
        suffix = f"\r\n--{boundary}--\r\n".encode()
        connection = http.client.HTTPSConnection(PORTAL_HOST, timeout=30)
        try:
            path = "/api/v1/publisher/upload?" + urlencode({"name": name, "publishingType": "USER_MANAGED"})
            connection.putrequest("POST", path)
            connection.putheader("Authorization", self.authorization)
            connection.putheader("Content-Type", "multipart/form-data; boundary=" + boundary)
            connection.putheader("Content-Length", str(len(prefix) + bundle.stat().st_size + len(suffix)))
            connection.endheaders()
            connection.send(prefix)
            deadline = time.monotonic() + 300
            with bundle.open("rb") as stream:
                for chunk in iter(lambda: stream.read(64 * 1024), b""):
                    if time.monotonic() > deadline:
                        raise GateError("Bundle upload timed out; inspect Central before retrying")
                    connection.send(chunk)
            connection.send(suffix)
            response = connection.getresponse()
            value = response.read(1024).decode().strip().strip('"')
            if response.status not in (200, 201) or not re.fullmatch(r"[A-Za-z0-9-]{8,128}", value):
                raise GateError("Central upload failed; inspect deployments before retrying")
            return value
        finally:
            connection.close()

    def status(self, deployment):
        return json.loads(self.request("POST", "/api/v1/publisher/status?id=" + deployment))["deploymentState"]

    def publish(self, deployment):
        self.request("POST", "/api/v1/publisher/deployment/" + deployment)


def publish_bundle(client, bundle, metadata, state_path, timeout=1800, sleep=time.sleep):
    if state_path.exists():
        state = read_json(state_path)
        if state.get("bundle_sha256") != metadata["bundle_sha256"]:
            raise GateError("Deployment state belongs to another bundle")
        deployment = state["deployment_id"]
        if not re.fullmatch(r"[A-Za-z0-9-]{8,128}", deployment):
            raise GateError("Invalid saved deployment ID")
    else:
        deployment = client.upload(bundle, "Chuckest-" + metadata["version"] + "-" + metadata["source_commit"][:12])
        state = {"deployment_id": deployment, "source_commit": metadata["source_commit"], "bundle_sha256": metadata["bundle_sha256"]}
        write_json(state_path, state)
    deadline = time.monotonic() + timeout
    requested = False
    while time.monotonic() < deadline:
        status = client.status(deployment)
        state.update(state=status, updated_at=utc_now())
        write_json(state_path, state)
        if status == "PUBLISHED":
            return state
        if status == "FAILED":
            raise GateError("Central validation failed; inspect the recorded deployment")
        if status == "VALIDATED" and not requested:
            client.publish(deployment)
            requested = True
        sleep(10)
    raise GateError("Central deployment timed out; resume from the saved deployment state, do not re-upload")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="action", required=True)
    prepare = sub.add_parser("prepare")
    prepare.add_argument("--repository", type=Path, default=ROOT / "build/repository")
    prepare.add_argument("--bundle", type=Path, default=ROOT / "dist/central-bundle.zip")
    prepare.add_argument("--unsigned", action="store_true", help="Validation only; this bundle cannot be published")
    publish = sub.add_parser("publish")
    publish.add_argument("--bundle", type=Path, default=ROOT / "dist/central-bundle.zip")
    publish.add_argument("--state", type=Path, default=ROOT / "reports/central-deployment.json")
    publish.add_argument("--execute", action="store_true", help="Actually upload and publish; restricted to the release pipeline")
    args = parser.parse_args(argv)
    sha = git_commit(ROOT, require_clean=True)
    if args.action == "prepare":
        from release_gate import preflight, verify_aggregate
        version = preflight(ROOT)
        verify_aggregate(ROOT, read_json(ROOT / "reports/release-evidence.json"), sha)
        props = dict(line.split("=", 1) for line in (ROOT / "gradle.properties").read_text().splitlines() if "=" in line and not line.startswith("#"))
        if args.unsigned:
            prepare_bundle(args.repository.resolve(), args.bundle, props["GROUP"], version, sha)
        else:
            with Signer() as signer:
                prepare_bundle(args.repository.resolve(), args.bundle, props["GROUP"], version, sha, signer)
        print("Prepared verified bundle:", args.bundle.name)
        return 0
    metadata = read_json(args.bundle.with_suffix(".json"))
    if metadata.get("source_commit") != sha or digest(args.bundle) != metadata.get("bundle_sha256"):
        raise GateError("Bundle differs from its source/provenance")
    if not args.execute:
        print("DRY RUN: bundle checked; no upload or publication performed")
        return 0
    require_release_context(sha, os.environ)
    if metadata.get("signed") is not True:
        raise GateError("An unsigned bundle cannot be published")
    from release_gate import verify_aggregate
    verify_aggregate(ROOT, read_json(ROOT / "reports/release-evidence.json"), sha)
    client = PortalClient(os.environ.get("MAVEN_CENTRAL_USERNAME"), os.environ.get("MAVEN_CENTRAL_PASSWORD"))
    publish_bundle(client, args.bundle, metadata, args.state)
    print("Central deployment published; see the deployment state report")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (GateError, OSError, ValueError, KeyError, StopIteration, ET.ParseError) as error:
        print("FAIL:", error, file=sys.stderr)
        sys.exit(1)
