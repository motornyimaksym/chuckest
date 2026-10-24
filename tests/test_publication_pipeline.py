"""Publishing policy and bundle contracts; every network client is synthetic."""
from pathlib import Path
import io
import json
import os
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from publish_central import prepare_bundle, publication_files, publish_bundle, require_release_context, main
from release_context import merged_release, has_current_codeowner_approval, release_codeowners, repository_owner_is_release_codeowner
from release_utils import GateError, digest

SHA = "a" * 40

class PublicationPipelineTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.repo = self.root / "repository"
        self.bundle = self.root / "bundle.zip"
        self.group = "io.github.example"
        for artifact in ("chuckest", "chuckest-no-op", "chuckest-brotli"):
            folder = self.repo / "io/github/example" / artifact / "1.0.0"
            folder.mkdir(parents=True)
            base = folder / (artifact + "-1.0.0")
            Path(str(base) + ".pom").write_text('<project xmlns="http://maven.apache.org/POM/4.0.0"><groupId>io.github.example</groupId><artifactId>' + artifact + '</artifactId><version>1.0.0</version></project>')
            for suffix in (".aar", "-sources.jar", "-javadoc.jar"):
                with zipfile.ZipFile(str(base) + suffix, "w") as archive:
                    archive.writestr("fixture.txt", "synthetic format fixture")
            Path(str(base) + ".module").write_text("{}")

    def test_bundle_has_only_expected_coordinates_and_checksums(self):
        metadata = prepare_bundle(self.repo, self.bundle, self.group, "1.0.0", SHA)
        self.assertFalse(metadata["signed"])
        self.assertEqual(metadata["bundle_sha256"], digest(self.bundle))
        with zipfile.ZipFile(self.bundle) as archive:
            self.assertEqual(len(archive.namelist()), 45)
            self.assertTrue(all(n.startswith("io/github/example/") and ".." not in Path(n).parts for n in archive.namelist()))
            for path in metadata["artifact_sha256"]:
                self.assertIn(path + ".sha1", archive.namelist())
                self.assertIn(path + ".md5", archive.namelist())

    def test_real_gpg_signatures_cover_the_exact_prepared_artifacts(self):
        import subprocess
        from publish_central import Signer
        home = self.root / "fixture-gnupg"
        home.mkdir(mode=0o700)
        try:
            generated = subprocess.run(["gpg", "--batch", "--no-tty", "--homedir", str(home), "--pinentry-mode", "loopback", "--passphrase-fd", "0", "--quick-generate-key", "Chuckest fixture <fixture@example.invalid>", "ed25519", "sign", "1d"], input=b"\n", capture_output=True)
            self.assertEqual(generated.returncode, 0)
            exported = subprocess.run(["gpg", "--batch", "--homedir", str(home), "--pinentry-mode", "loopback", "--passphrase-fd", "0", "--armor", "--export-secret-keys", "fixture@example.invalid"], input=b"\n", capture_output=True)
            self.assertEqual(exported.returncode, 0)
            with patch.dict(os.environ, SIGNING_KEY=exported.stdout.decode(), SIGNING_PASSWORD="", SIGNING_KEY_ID=""):
                with Signer() as signer:
                    metadata = prepare_bundle(self.repo, self.bundle, self.group, "1.0.0", SHA, signer)
            self.assertTrue(metadata["signed"])
            with zipfile.ZipFile(self.bundle) as archive:
                signatures = [n for n in archive.namelist() if n.endswith(".asc")]
                self.assertEqual(len(signatures), 15)
                self.assertTrue(all(archive.read(n).startswith(b"-----BEGIN PGP SIGNATURE-----") for n in signatures))
        finally:
            subprocess.run(["gpgconf", "--homedir", str(home), "--kill", "gpg-agent"], capture_output=True)

    def test_snapshot_or_wrong_coordinates_are_rejected(self):
        for version in ("1.0.0-SNAPSHOT", "../1.0.0"):
            with self.assertRaises(GateError):
                publication_files(self.repo, self.group, version)

    def test_local_or_direct_push_context_cannot_publish(self):
        for environment in ({}, dict(GITHUB_ACTIONS="true", GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/main", GITHUB_SHA=SHA),
                            dict(GITHUB_ACTIONS="true", GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/release", GITHUB_SHA=SHA)):
            with self.assertRaises(GateError):
                require_release_context(SHA, environment)
        require_release_context(SHA, dict(GITHUB_ACTIONS="true", GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/release", GITHUB_SHA=SHA, CHUCKEST_MERGED_RELEASE_SHA=SHA))

    def test_release_context_requires_matching_merged_pr(self):
        pull = dict(merged_at="2026-10-23", merge_commit_sha=SHA, base=dict(ref="release", repo=dict(full_name="owner/repo")))
        self.assertTrue(merged_release([pull], SHA, "owner/repo"))
        self.assertFalse(merged_release([dict(pull, merged_at=None)], SHA, "owner/repo"))
        self.assertFalse(merged_release([pull], "b" * 40, "owner/repo"))
        self.assertFalse(merged_release([pull], SHA, "other/repo"))

    def test_release_context_requires_current_codeowner_approval(self):
        pull = dict(number=7, user=dict(login="contributor"), head=dict(sha=SHA))
        approval = dict(user=dict(login="owner"), state="APPROVED", commit_id=SHA)
        self.assertTrue(has_current_codeowner_approval(pull, [approval], {"owner"}))
        self.assertFalse(has_current_codeowner_approval(pull, [dict(approval, commit_id="b" * 40)], {"owner"}))
        self.assertFalse(has_current_codeowner_approval(pull, [approval, dict(approval, state="CHANGES_REQUESTED")], {"owner"}))
        self.assertFalse(has_current_codeowner_approval(dict(pull, user=dict(login="owner")), [approval], {"owner"}))
        self.assertFalse(has_current_codeowner_approval(pull, [approval], {"different-owner"}))

    def test_release_owner_must_own_all_sensitive_paths(self):
        codeowners = Path(__file__).resolve().parents[1].joinpath(".github/CODEOWNERS").read_text()
        self.assertEqual(release_codeowners(codeowners), {"motornyimaksym"})
        self.assertTrue(repository_owner_is_release_codeowner(codeowners, "motornyimaksym"))
        self.assertFalse(repository_owner_is_release_codeowner(codeowners, "other-owner"))

    def test_default_publish_command_is_network_free_dry_run(self):
        prepare_bundle(self.repo, self.bundle, self.group, "1.0.0", SHA)
        with patch("publish_central.git_commit", return_value=SHA), patch("publish_central.PortalClient", side_effect=AssertionError("network client must not be created")), patch("sys.stdout", new=io.StringIO()) as output:
            self.assertEqual(main(["publish", "--bundle", str(self.bundle)]), 0)
            self.assertIn("DRY RUN", output.getvalue())

    def test_upload_validation_publish_order_and_resumable_state(self):
        calls = []
        class Client:
            states = iter(["VALIDATING", "VALIDATED", "PUBLISHING", "PUBLISHED"])
            def upload(self, bundle, name): calls.append("upload"); return "synthetic-deployment-1234"
            def status(self, deployment): return next(self.states)
            def publish(self, deployment): calls.append("publish")
        metadata = prepare_bundle(self.repo, self.bundle, self.group, "1.0.0", SHA)
        state = self.root / "state.json"
        result = publish_bundle(Client(), self.bundle, metadata, state, sleep=lambda _: None)
        self.assertEqual(calls, ["upload", "publish"])
        self.assertEqual(result["state"], "PUBLISHED")
        class Resumed(Client):
            states = iter(["PUBLISHED"])
            def upload(self, bundle, name): raise AssertionError("must resume rather than upload again")
        publish_bundle(Resumed(), self.bundle, metadata, state, sleep=lambda _: None)
        self.assertEqual(calls, ["upload", "publish"])

    def test_failed_validation_never_requests_publication(self):
        class Client:
            def upload(self, bundle, name): return "synthetic-deployment-1234"
            def status(self, deployment): return "FAILED"
            def publish(self, deployment): raise AssertionError("invalid deployment must not publish")
        metadata = prepare_bundle(self.repo, self.bundle, self.group, "1.0.0", SHA)
        with self.assertRaises(GateError):
            publish_bundle(Client(), self.bundle, metadata, self.root / "state.json", sleep=lambda _: None)

if __name__ == "__main__":
    unittest.main()
