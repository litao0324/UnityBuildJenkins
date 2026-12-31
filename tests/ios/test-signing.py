from datetime import datetime, timedelta
from hashlib import sha1
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "resources/unityci/ios"))
import signing


class SigningTest(unittest.TestCase):
    def setUp(self):
        self.key = sha1(b"fixture").hexdigest().upper()
        self.profile = dict(Name="dist", ExpirationDate=datetime.utcnow()+timedelta(days=60),
                            TeamIdentifier=["TEAM"], ApplicationIdentifierPrefix=["TEAM"],
                            DeveloperCertificates=[b"fixture"], Entitlements={
                                "application-identifier": "TEAM.app",
                                "com.apple.developer.team-identifier": "TEAM",
                                "get-task-allow": False})
        self.expired = dict(self.profile, ExpirationDate=datetime.utcnow()-timedelta(days=1))

    def choose(self, items, mode="AppStore", selector="Apple Distribution"):
        return signing.select(items, {self.key}, "TEAM", "app", mode, "dist", selector)

    def test_expired_duplicates(self):
        self.assertEqual(self.choose([self.profile, self.expired])[0], self.profile)
        for items in ([], [self.expired], [self.profile, self.profile]):
            with self.assertRaises(ValueError):
                self.choose(items)

    def test_wrong_signing(self):
        for item in [dict(TeamIdentifier=["OTHER"]), dict(DeveloperCertificates=[b"other"]),
                     dict(ProvisionsAllDevices=True), dict(ProvisionedDevices=["device"]),
                     dict(Entitlements={**self.profile["Entitlements"], "get-task-allow": True}),
                     dict(Entitlements={**self.profile["Entitlements"], "application-identifier": "TEAM.other"})]:
            with self.assertRaises(ValueError):
                self.choose([{**self.profile, **item}])
        with self.assertRaises(ValueError):
            self.choose([self.profile], selector="F"*40)
        with self.assertRaises(ValueError):
            signing.select([self.profile], set(), "TEAM", "app", "AppStore", "dist", self.key)

    def test_adhoc(self):
        with self.assertRaises(ValueError):
            self.choose([self.profile], mode="AdHoc")
        self.choose([dict(self.profile, ProvisionedDevices=["device"])], mode="AdHoc")

    def test_entitlements(self):
        signing.require_entitlements({"groups":["TEAM.app"]}, {"groups":["TEAM.*"]}, "app")
        with self.assertRaises(ValueError):
            signing.require_entitlements({"aps-environment":"production"}, {}, "app")

    def test_adhoc_requires_archive_material(self):
        cfg = {"signing":{"teamId":"TEAM", "targets":[{"bundleId":"app",
               "profiles":{"AppStore":"dist", "AdHoc":"adhoc"}}]}, "bundleId":"app",
               "export":{"signingCertificate":"Apple Distribution"}}
        with patch.object(signing, "installed", return_value=[
                dict(self.profile, Name="adhoc", ProvisionedDevices=["device"])]), \
             patch.object(signing, "identities", return_value={self.key}), patch("signing.subprocess.run"):
            with self.assertRaisesRegex(ValueError, "AppStore"):
                signing.verify_host(cfg, "AdHoc")


if __name__ == "__main__":
    unittest.main()
