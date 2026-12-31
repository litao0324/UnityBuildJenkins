import json
from pathlib import Path
import plistlib
import runpy
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "resources/unityci/ios"))
from export_options import generate, merge, write_options


def job(game):
    # CPS tests separately check the production YAML resolver, including null overrides.
    loader = """
        defaults = YAML.load_file('ios.yml')
        job = YAML.load_file("jobs/#{ARGV[0]}-ios.yml")['ios']
        puts JSON.generate(defaults.merge(job).merge('export'=>defaults['export'].merge(job['export'])))
    """
    return json.loads(subprocess.check_output(["ruby", "-ryaml", "-rjson", "-e", loader, game.lower()],
                                             cwd=ROOT / "resources/unityci/compatibility"))


class ExportTest(unittest.TestCase):
    def test_modes(self):
        cfg = job("ArrowOut")
        adhoc = generate(cfg, "AdHoc")
        store = generate(cfg, "AppStore")
        self.assertNotIn("manageAppVersionAndBuildNumber", adhoc)
        self.assertNotIn("uploadSymbols", adhoc)
        self.assertEqual(adhoc["thinning"], "<none>")
        self.assertIs(store["manageAppVersionAndBuildNumber"], True)
        self.assertIs(store["uploadSymbols"], False)
        self.assertNotIn("thinning", store)
        self.assertEqual(generate(cfg, "AdHoc"), adhoc)

    def test_fixed_certificates(self):
        for game in ("HexaSort", "Traffic"):
            cfg = job(game)
            for mode in ("AdHoc", "AppStore"):
                data = generate(cfg, mode)
                self.assertRegex(data["signingCertificate"], r"^[A-F0-9]{40}$")
                self.assertIs(data["manageAppVersionAndBuildNumber"], False)
                self.assertEqual(len(data["provisioningProfiles"]), 2)

    def test_pinned_plists(self):
        baseline = runpy.run_path(str(Path(__file__).with_name("check-baseline.py")))
        if not (baseline["JENKINS"] / "workspace/Traffic_iOS/.git").exists():
            self.skipTest("Historical game repositories unavailable")
        for game in baseline["BASELINES"]:
            cfg = job(game)
            for mode in ("AdHoc", "AppStore"):
                with self.subTest(game=game, mode=mode):
                    expected = plistlib.loads(baseline["source"](game, mode + ".plist"))
                    self.assertEqual(plistlib.dumps(generate(cfg, mode)), plistlib.dumps(expected))

    def test_invalid(self):
        for key, value in (("uploadSymbols", True), ("destination", "upload"),
                           ("stripSwiftSymbols", "false"), ("signingCertificate", "automatic")):
            cfg = job("Traffic")
            cfg["export"][key] = value
            with self.assertRaises(ValueError):
                generate(cfg, "AdHoc")
        cfg = job("Traffic")
        cfg["signing"]["targets"].append(cfg["signing"]["targets"][0])
        with self.assertRaises(ValueError):
            generate(cfg, "AdHoc")

    def test_merge(self):
        self.assertEqual(merge({"a": {"b": 1, "c": 2}, "d": [1, 2]},
                               {"a": {"b": None, "z": False}, "d": [3]}),
                         {"a": {"c": 2, "z": False}, "d": [3]})

    def test_fresh_output(self):
        cfg = job("Traffic")
        with tempfile.TemporaryDirectory() as temp:
            out = Path(temp) / "options"
            write_options(cfg, "AdHoc", out)
            self.assertEqual([p.name for p in out.iterdir()], ["AdHoc.plist"])
            with self.assertRaises(FileExistsError):
                write_options(cfg, "Both", out)


if __name__ == "__main__":
    unittest.main()
