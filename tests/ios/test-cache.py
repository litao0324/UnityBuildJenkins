from pathlib import Path
import json
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "resources/unityci/ios"))
from ios_cache import check_space, report_archives, select_cache


class CacheTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.ios = {"bundleId":"game", "build":{"workspace":"game.xcworkspace","configuration":"Release"},
                    "reuseDerivedData":True}

    @patch("ios_cache.subprocess.check_output", return_value="Xcode A")
    def test_isolation_and_invalidation(self, version):
        def selected():
            return select_cache(self.root / "cache", self.ios, self.root, self.root / "7")
        a = selected()
        a.mkdir(parents=True)
        (a / "keep").touch()
        self.assertEqual(a, selected())
        version.return_value = "Xcode B"
        b = selected()
        self.assertNotEqual(a, b)
        self.ios["build"]["configuration"] = "Other"
        self.assertNotEqual(b, selected())
        c = selected()
        (self.root / "Podfile.lock").write_text("updated")
        self.assertNotEqual(c, selected())
        self.assertTrue((a / "keep").is_file())
        self.ios["reuseDerivedData"] = False
        self.assertTrue(selected().name.endswith("-7"))
        selected().symlink_to(a)
        with self.assertRaises(ValueError):
            selected()

    def test_report_only(self):
        for name in ["1", "2", "3", "other"]:
            folder = self.root / name
            archive = folder / "Archive/Unity.xcarchive"
            archive.mkdir(parents=True)
            if name != "2":
                (folder / "result.json").write_text(json.dumps({"archive":str(archive)}))
        (self.root / "4").symlink_to(self.root / "1")
        before = set(self.root.rglob("*"))
        self.assertEqual(report_archives(self.root / "3")["priorSuccessfulArchives"], [1])
        self.assertEqual(before, set(self.root.rglob("*")))

    def test_space(self):
        with self.assertRaises(RuntimeError):
            check_space(self.root, 10**9)


if __name__ == "__main__":
    unittest.main()
