import json
import os
from pathlib import Path
import plistlib
import sys
import tempfile
import unittest
from unittest.mock import patch

import ios_build
import ios_packages


class BuildTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(os.chdir, Path.cwd())
        self.root = Path(tmp.name).resolve() / "with spaces"
        self.project = self.root / "proj.ios"
        self.out = self.root / "output"
        self.dd = self.root / "cache"
        self.config = self.root / "job.json"
        self.settings = {}
        for key in ("app", "push"):
            path = self.project / key / "Info.plist"
            path.parent.mkdir(parents=True)
            path.write_bytes(plistlib.dumps({"CFBundleVersion": "0", "CFBundleShortVersionString": "1.1.0"}))
            self.settings[key] = {"INFOPLIST_FILE": str(path), "PROVISIONING_PROFILE_SPECIFIER": key}
        for item in ("workspace", "project"):
            (self.project / item).mkdir()
        self.ios = dict(exportOptionsSource="project", build=dict(workspace="workspace", scheme="scheme", configuration="Release",
                                   destination="generic/platform=iOS"), ipaBaseName="Game", bundleId="app",
                        xcodeProject="project")
        self.config.write_text(json.dumps(self.ios))
        for mode, method in [("AdHoc", "release-testing"), ("AppStore", "app-store-connect")]:
            (self.root / (mode+".plist")).write_bytes(plistlib.dumps(dict(
                destination="export", method=method, signingStyle="manual",
                provisioningProfiles={"app": "app", "push": "push"})))
        self.commands = []
        self.fail = None

    def xcode(self, logs, name, command):
        self.commands.append((name, command[command.index("-archivePath")+1]))
        if self.fail == name:
            raise RuntimeError("simulated failure")
        if name == "archive":
            for target in self.settings.values():
                info = plistlib.loads(Path(target["INFOPLIST_FILE"]).read_bytes())
                self.assertEqual((info["CFBundleShortVersionString"], info["CFBundleVersion"]), ("2.0.7", "101"))
        else:
            dest = command[command.index("-exportPath")+1]
            dest.mkdir()
            (dest / "Game.ipa").write_bytes(b"test")
            if self.fail == "extra":
                (dest / "stale.ipa").touch()

    def build(self, mode):
        argv = ["build", "--config", str(self.config), "--project-path", str(self.project),
                "--output-path", str(self.out), "--export-options-dir", str(self.root),
                "--derived-data-path", str(self.dd), "--version", "2.0.7",
                "--build-number", "101", "--mode", mode]
        with patch.object(sys, "argv", argv), patch.object(ios_build, "targets", return_value=self.settings), \
             patch.object(ios_build, "verify_host"), patch.object(ios_build, "run", self.xcode), \
             patch.object(ios_build, "verify_product", return_value={"app":["uuid"]}) as verify:
            if self.fail == "uuid":
                verify.side_effect = [{"app":["current"]}, {"app":["old"]}]
            ios_build.main()
            self.assertEqual(verify.call_count, len(self.commands))

    def test_both(self):
        self.build("Both")
        self.assertEqual([name for name, _ in self.commands], ["archive", "export-AdHoc", "export-AppStore"])
        self.assertEqual(len({path for _, path in self.commands}), 1)
        self.assertEqual(set(json.loads((self.out / "result.json").read_text())["ipas"]), {"AdHoc","AppStore"})

    def test_adhoc(self):
        self.build("AdHoc")
        self.assertEqual([x[0] for x in self.commands], ["archive", "export-AdHoc"])

    def test_store(self):
        self.build("AppStore")
        self.assertEqual([x[0] for x in self.commands], ["archive", "export-AppStore"])

    def test_archive_failure(self):
        self.fail = "archive"
        with self.assertRaises(RuntimeError):
            self.build("Both")
        self.assertEqual(len(self.commands), 1)
        self.assertFalse((self.out / "result.json").exists())

    def test_export_failure_and_retry(self):
        self.fail = "export-AppStore"
        with self.assertRaises(RuntimeError):
            self.build("Both")
        self.assertFalse((self.out / "result.json").exists())
        with self.assertRaisesRegex(ValueError, "existing output"):
            self.build("Both")

    def test_extra(self):
        self.fail = "extra"
        with self.assertRaisesRegex(ValueError, "unexpected IPA"):
            self.build("AdHoc")

    def test_wrong_archive(self):
        self.fail = "uuid"
        with self.assertRaisesRegex(ValueError, "UUID"):
            self.build("Both")
        self.assertFalse((self.out / "result.json").exists())

    def test_extension_version_or_build_changed(self):
        payload = self.root / "Products"
        app = payload / "Game.app"
        ext = app / "PlugIns/Push.appex"
        ext.mkdir(parents=True)
        for path, bundle in [(app, "app"), (ext, "push")]:
            (path / "binary").touch()
            (path / "Info.plist").write_bytes(plistlib.dumps(dict(
                CFBundleIdentifier=bundle, CFBundleShortVersionString="2.0.7",
                CFBundleVersion="101", CFBundleExecutable="binary")))
        with patch("ios_packages.subprocess.run"), patch("ios_packages.verify_signature"), \
             patch("ios_packages.subprocess.check_output", return_value="UUID: " + "A"*36 + " (arm64)"):
            for field in ["CFBundleVersion", "CFBundleShortVersionString"]:
                original = plistlib.loads((ext / "Info.plist").read_bytes())
                (ext / "Info.plist").write_bytes(plistlib.dumps({**original, field:"0"}))
                with self.assertRaisesRegex(ValueError, "version for push"):
                    ios_packages.verify_product(payload, self.ios, "2.0.7", "101",
                                                {"app":"app", "push":"push"}, "Archive")
                (ext / "Info.plist").write_bytes(plistlib.dumps(original))

    def test_redaction(self):
        self.assertEqual(ios_build.safe_line(b"   export ANY=value"), b"")
        for value in [b"Authorization: value", b"https://user:value@host", b"password=value"]:
            self.assertNotIn(b"value", ios_build.safe_line(value))

    def test_missing_extension(self):
        del self.settings["push"]
        with self.assertRaisesRegex(ValueError, "targets"):
            self.build("AdHoc")
        self.assertFalse(self.commands)

    def test_upload_destination_rejected(self):
        path = self.root / "AppStore.plist"
        data = plistlib.loads(path.read_bytes())
        data["destination"] = "upload"
        path.write_bytes(plistlib.dumps(data))
        with self.assertRaisesRegex(ValueError, "Unsafe"):
            self.build("Both")
        self.assertFalse(self.commands)

    def test_bad_mode(self):
        with patch("sys.stderr"), self.assertRaises(SystemExit):
            self.build("Other")

    def test_path_escape(self):
        (self.project / "bad").symlink_to(self.config)
        with self.assertRaises(ValueError):
            ios_packages.local_path(self.project, "bad")

    def test_error_code_recorded(self):
        with self.assertRaises(RuntimeError):
            ios_build.run(self.root, "fake", ["sh", "-c", "exit 42"])
        self.assertIn("exit=42", (self.root / "timing.log").read_text())


if __name__ == "__main__":
    unittest.main()
