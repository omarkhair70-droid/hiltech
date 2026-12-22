import hashlib
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import package_native_release as release


SETTINGS = {
    "HILTECH_PROD_API_URL": "https://api.hiltech.example.com",
    "HILTECH_PROD_OIDC_ISSUER": "https://identity.hiltech.example.com/realms/hiltech",
    "HILTECH_PROD_OIDC_CLIENT_ID": "hiltech-native",
    "HILTECH_PROD_APPROVED_COMMIT": "a" * 40,
}


class NativeReleaseTest(unittest.TestCase):
    @patch.dict(os.environ, SETTINGS, clear=True)
    def test_gradle_receives_approved_native_settings(self):
        self.assertEqual(release.build_properties("1.2.3", 123), [
            "-Philtech.apiBaseUrl=https://api.hiltech.example.com",
            "-Philtech.oidcIssuerUri=https://identity.hiltech.example.com/realms/hiltech",
            "-Philtech.oidcClientId=hiltech-native",
            "-Philtech.releaseVersion=1.2.3",
            "-Philtech.releaseVersionCode=123",
        ])
        with self.assertRaises(ValueError):
            release.build_properties("256.1.2", 123)
        with self.assertRaises(ValueError):
            release.build_properties("1.2.3", 0)
        os.environ["HILTECH_PROD_API_URL"] = "https://api.hiltech.invalid"
        with self.assertRaises(ValueError):
            release.build_properties("1.2.3", 123)

    @patch.dict(os.environ, SETTINGS, clear=True)
    @patch("package_native_release.run")
    def test_signing_requires_clean_approved_source(self, command):
        approved = SETTINGS["HILTECH_PROD_APPROVED_COMMIT"]
        command.side_effect = [approved, "?? unexpected-source.kt"]
        with self.assertRaises(ValueError):
            release.source_commit()
        command.side_effect = ["b" * 40]
        with self.assertRaises(ValueError):
            release.source_commit()
        command.side_effect = [approved, ""]
        self.assertEqual(release.source_commit(), approved)

    def test_signer_requires_exactly_the_approved_certificate(self):
        release.require_signer(["a" * 64], "a" * 64)
        for observed in ([], ["b" * 64], ["a" * 64, "b" * 64]):
            with self.subTest(observed=observed), self.assertRaises(ValueError):
                release.require_signer(observed, "a" * 64)

    @patch.dict(os.environ, SETTINGS, clear=True)
    @patch("package_native_release.source_commit", return_value=SETTINGS["HILTECH_PROD_APPROVED_COMMIT"])
    @patch("package_native_release.package_android")
    def test_verified_bytes_and_source_manifest_are_written_together(self, sign, _source):
        def verified_fixture(staged, properties):
            self.assertIn("-Philtech.releaseVersionCode=123", properties)
            staged.write_bytes(b"verified test fixture")
            return "a" * 64

        sign.side_effect = verified_fixture
        with TemporaryDirectory() as directory:
            output = Path(directory) / "release"
            with patch("sys.argv", ["package", "android", "--version", "1.2.3",
                                    "--android-version-code", "123", "--output", str(output)]):
                sign.side_effect = ValueError("Signing failed")
                self.assertEqual(release.main(), 1)
                self.assertFalse(output.exists())
                sign.side_effect = verified_fixture
                self.assertEqual(release.main(), 0)
            manifest = json.loads((output / "release-manifest.json").read_text(encoding="utf-8"))
            package = (output / manifest["filename"]).read_bytes()
            self.assertEqual(manifest["commit"], SETTINGS["HILTECH_PROD_APPROVED_COMMIT"])
            self.assertEqual(manifest["sha256"], hashlib.sha256(package).hexdigest())
