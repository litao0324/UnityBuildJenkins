"""Read-only checks against the pinned historical Jenkins jobs and desktop IPAs."""
from pathlib import Path
import os
import plistlib
import re
import subprocess
import xml.etree.ElementTree as ET
import zipfile

HOME = Path.home()
JENKINS = Path(os.environ.get("JENKINS_HOME", HOME / ".jenkins"))
BASELINES = {
    "ArrowOut": ("141", "b158a79bb6263a2b386584a79b0fd7719cc914de", "ArrowCrush", 1),
    "Traffic": ("15088", "22ba793d109684c7315986fe6fd8cd9d20a27d55", "TrafficParking", 2),
    "HexaSort": ("1735", "3ab80884c269d89e09a5d35e3880687745d3db44", "DreamHex", 2),
}


def source(game, filename):
    revision = BASELINES[game][1]
    root = JENKINS / "workspace" / (game + "_iOS")
    return subprocess.check_output(["git", "-C", str(root), "show", f"{revision}:{game}/{filename}"])


def inspect_ipa(path, options, version, number, mode):
    targets = {}
    with zipfile.ZipFile(path) as ipa:
        for name in ipa.namelist():
            if not re.fullmatch(r"Payload/[^/]+\.app/(PlugIns/[^/]+\.appex/)?Info\.plist", name):
                continue
            info = plistlib.loads(ipa.read(name))
            bundle = info["CFBundleIdentifier"]
            profile = ipa.read(name[:-len("Info.plist")] + "embedded.mobileprovision")
            # Read historical metadata only. Live signing validation is a separate gate.
            data = plistlib.loads(profile[profile.index(b"<?xml"):profile.index(b"</plist>") + 8])
            assert bundle not in targets and data["Name"] == options["provisioningProfiles"][bundle]
            assert options["teamID"] in data["TeamIdentifier"]
            assert ("ProvisionedDevices" in data) == (mode == "AdHoc")
            targets[bundle] = (info["CFBundleShortVersionString"], info["CFBundleVersion"])
            if "/PlugIns/" not in name:
                assert targets[bundle] == (version, number)
            print(" ", mode, bundle, *targets[bundle], info["DTXcodeBuild"])
    assert targets.keys() == options["provisioningProfiles"].keys()
    return sum(value != (version, number) for value in targets.values())


def check(game):
    number, revision, basename, archives = BASELINES[game]
    build = JENKINS / "jobs" / (game + "_iOS") / "builds" / number
    job = ET.parse(build / "build.xml")
    log = (build / "log").read_bytes()
    assert job.findtext("result") == "SUCCESS"
    assert b"Checking out Revision " + revision.encode() in log
    assert log.count(b"** ARCHIVE SUCCEEDED **") == archives
    assert log.count(b"** EXPORT SUCCEEDED **") == 2
    assert source(game, "AutoBuild.sh")
    settings = source(game, "ProjectSettings/ProjectSettings.asset").decode()
    version = re.search(r"(?m)^  bundleVersion: (.+)$", settings)[1].strip()
    environment = source(game, "Assets/Editor/Env.txt").decode().strip()
    print(game, number, revision, version, environment, job.findtext("duration"), "ms")
    mismatches = 0
    for mode in ("AdHoc", "AppStore"):
        folder = HOME / "Desktop" / ("Auto" + game) / mode
        prefix = basename if game == "ArrowOut" else game
        filename = f"{prefix}-{version}-{number}-{number}-release.ipa" if mode == "AdHoc" else basename + ".ipa"
        options = plistlib.loads(source(game, mode + ".plist"))
        mismatches += inspect_ipa(folder / filename, options, version, number, mode)
    return mismatches


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("Run without -O to enable baseline checks")
    total = sum(check(game) for game in BASELINES)
    print("Historical extension version mismatches:", total, "of 6")
