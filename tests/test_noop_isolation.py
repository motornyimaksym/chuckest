"""JVM-independent tests for scripts/check_noop_isolation.py."""
import io
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "scripts"))

import check_noop_isolation as checker  # noqa: E402


class NoopIsolationCheckerTest(unittest.TestCase):

    def make_apk(self, entries: dict[str, bytes]) -> Path:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        apk = Path(tmp.name) / "fixture.apk"
        with zipfile.ZipFile(apk, "w") as zf:
            for name, data in entries.items():
                zf.writestr(name, data)
        return apk

    def test_clean_apk_and_manifest_pass(self):
        apk = self.make_apk({
            "dev/chuckest/api/ChuckestInterceptor.class": b"\xca\xfe",
            "okhttp3/OkHttpClient.class": b"\xca\xfe",
        })
        with tempfile.TemporaryDirectory() as td:
            manifest = Path(td) / "AndroidManifest.xml"
            manifest.write_text("<manifest><application/></manifest>", encoding="utf-8")
            rc = checker.main(["--apk", str(apk), "--manifest", str(manifest)])
            self.assertEqual(0, rc)

    def test_full_inspector_class_is_detected(self):
        apk = self.make_apk({
            "dev/chuckest/internal/ui/TransactionListActivity.class": b"\xca\xfe",
        })
        rc = checker.main(["--apk", str(apk)])
        self.assertEqual(1, rc)

    def test_banned_manifest_token_is_detected(self):
        with tempfile.TemporaryDirectory() as td:
            manifest = Path(td) / "AndroidManifest.xml"
            manifest.write_text(
                '<manifest><application><provider android:name="dev.chuckest.internal.export.ExportProvider"/></application></manifest>',
                encoding="utf-8",
            )
            rc = checker.main(["--manifest", str(manifest)])
            self.assertEqual(1, rc)

    def test_negative_fixture_expects_findings(self):
        apk = self.make_apk({
            "dev/chuckest/internal/storage/TransactionStore.class": b"\xca\xfe",
        })
        rc = checker.main(["--apk", str(apk), "--negative"])
        self.assertEqual(0, rc)

    def test_negative_fixture_without_findings_fails(self):
        apk = self.make_apk({"okhttp3/OkHttpClient.class": b"\xca\xfe"})
        rc = checker.main(["--apk", str(apk), "--negative"])
        self.assertEqual(1, rc)

    def test_corrupt_apk_reports_failure(self):
        apk = self.make_apk({})
        apk.write_bytes(b"not a zip")
        rc = checker.main(["--apk", str(apk)])
        self.assertEqual(1, rc)


if __name__ == "__main__":
    unittest.main()
