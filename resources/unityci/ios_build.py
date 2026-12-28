"""Export, sign, and archive an iOS build in an isolated Jenkins workspace."""

import argparse
import json
import os
from pathlib import Path
import plistlib
import re
import shutil
import subprocess
import sys

from build_common import checked_path, copy_library_seed, read_field, sha256


class IOSBuild:
    def __init__(self, args):
        self.request = json.loads(args.input.read_text(encoding="utf-8"))
        config = self.request["config"]
        self.ios = config["ios"]
        self.profile = self.request.get("profileOptions", self.ios["profiles"][self.request["profile"]])
        self.exports = {
            name: self.ios["profiles"][name]
            for name in self.request.get("exportProfiles", [self.request["profile"]])
        }
        self.project = checked_path(args.source.resolve(), config["source"]["projectPath"])
        self.output = args.output.resolve()
        self.logs = self.output / "logs"
        self.work = self.output.parent / "ios-work"
        self.archive = self.work / "product.xcarchive"
        self.ipa_dir = self.work / "exported"
        self.export = checked_path(self.project, self.ios["exportPath"])
        if self.export == self.project:
            raise ValueError("ios.exportPath must be a dedicated subdirectory")
        self.workspace = checked_path(self.export, self.ios["workspace"])
        self.info_plist = checked_path(self.export, self.ios["infoPlist"])
        self.pod = Path(self.ios["podPath"])
        self.unity_version = read_field(
            (self.project / "ProjectSettings/ProjectVersion.txt").read_text(encoding="utf-8"),
            r"^m_EditorVersion: ([\w.]+)$", "Unity version",
        )
        self.editor = Path("/Applications/Unity/Hub/Editor") / self.unity_version
        self.unity = self.editor / "Unity.app/Contents/MacOS/Unity"

    def expected_version(self):
        settings = subprocess.check_output(
            ["git", "show", "HEAD:./ProjectSettings/ProjectSettings.asset"],
            cwd=self.project, text=True,
        )
        name = self.request["versionName"]
        code = self.request["versionCode"]
        if self.profile["override"]:
            if not name:
                raise ValueError("Version override needs VERSION_NAME")
        else:
            if name:
                raise ValueError("VERSION_NAME requires a profile with override: true")
            name = read_field(settings, r"^  bundleVersion: (.+)$", "bundleVersion").strip("'\"")
        if not code:
            section = read_field(settings, r"^  buildNumber:[ \t]*\n((?: {4}[^\n]*\n)+)", "buildNumber")
            code = read_field(section, r"^    iPhone: ([0-9]+)$", "iOS build number")
        if not re.fullmatch(r"[0-9]+(?:\.[0-9]+){0,2}", name):
            raise ValueError("iOS VERSION_NAME must contain up to three numeric components")
        if not re.fullmatch(r"[1-9][0-9]{0,9}", code) or int(code) > 2147483647:
            raise ValueError("iOS VERSION_CODE must fit the positive integer expected by Unity")
        return name, code

    def run_logged(self, command, log_name, cwd, **kwargs):
        self.logs.mkdir(parents=True, exist_ok=True)
        with (self.logs / log_name).open("w", encoding="utf-8") as stream:
            subprocess.run(command, cwd=cwd, stdout=stream, stderr=subprocess.STDOUT, check=True, **kwargs)

    def preflight(self):
        if self.export.exists():
            raise ValueError(f"Export directory already exists: {self.export}")
        self.expected_version()
        for executable in (self.unity, self.pod, Path("/usr/bin/xcodebuild")):
            if not executable.is_file() or not os.access(executable, os.X_OK):
                raise ValueError(f"Missing executable: {executable}")
        if not (self.editor / "PlaybackEngines/iOSSupport").is_dir():
            raise ValueError(f"Missing iOS Build Support for Unity {self.unity_version}")
        self.work.mkdir(parents=True, exist_ok=True)
        for name, profile in self.exports.items():
            source = checked_path(self.project, profile["exportOptions"])
            options = plistlib.loads(source.read_bytes())
            if options.get("destination", "export") != "export":
                raise ValueError(f"{source.name} must export locally")
            if options.get("method") != profile["exportMethod"]:
                raise ValueError(f"{source.name} has a different export method")
            # Keep Xcode's export consistent with the archive without changing the project's plist.
            options["manageAppVersionAndBuildNumber"] = False
            (self.work / f"ExportOptions-{name}.plist").write_bytes(plistlib.dumps(options, sort_keys=False))
        if self.ios.get("librarySeed"):
            copy_library_seed(self.project, self.unity_version, self.ios["librarySeed"])
        methods = ", ".join(profile["exportMethod"] for profile in self.exports.values())
        print(f"Unity {self.unity_version}; Xcode export methods {methods}", flush=True)

    def export_project(self):
        name, code = self.expected_version()
        self.logs.mkdir(parents=True, exist_ok=True)
        subprocess.run([
            self.unity, "-projectPath", self.project, "-nographics", "-batchmode", "-quit",
            "-buildTarget", "iOS", "-executeMethod", self.ios["unityMethod"],
            "-versionCode", code, "-versionName", name,
            "-envName", self.profile.get("appEnvironment", "Sandbox"),
            "-isCover", str(self.profile["override"]).lower(),
            "-isNetProductEnv", self.profile.get("networkEnvironment", "Sandbox"),
            "-logFile", self.logs / "unity.log",
        ], cwd=self.project, check=True)
        if not self.info_plist.is_file() or not (self.export / "Podfile").is_file():
            raise ValueError(f"Unity did not export the expected iOS project: {self.export}")
        info = plistlib.loads(self.info_plist.read_bytes())
        info.update(CFBundleShortVersionString=name, CFBundleVersion=code)
        self.info_plist.write_bytes(plistlib.dumps(info, sort_keys=False))

    def package_project(self):
        self.work.mkdir(parents=True, exist_ok=True)
        self.run_logged([self.pod, "install"], "cocoapods.log", self.export,
                        env={**os.environ, "LANG": "en_US.UTF-8", "LC_ALL": "en_US.UTF-8"})
        if not self.workspace.is_dir():
            raise ValueError(f"CocoaPods did not create {self.workspace}")
        self.run_logged([
            "/usr/bin/xcodebuild", "archive", "-workspace", self.workspace,
            "-scheme", self.ios["scheme"], "-configuration", self.ios["configuration"],
            "-destination", "generic/platform=iOS", "-archivePath", self.archive,
            "-derivedDataPath", self.work / "DerivedData",
        ], "xcode-archive.log", self.export)
        self.ipa_dir.mkdir(parents=True, exist_ok=True)
        for name in self.exports:
            self.run_logged([
                "/usr/bin/xcodebuild", "-exportArchive", "-archivePath", self.archive,
                "-exportPath", self.ipa_dir / name, "-exportOptionsPlist", self.work / f"ExportOptions-{name}.plist",
            ], f"xcode-export-{name}.log", self.export)

    def verify_ipa(self, profile, expected):
        ipas = [path for path in (self.ipa_dir / profile).glob("*.ipa") if path.is_file() and path.stat().st_size]
        if len(ipas) != 1:
            raise ValueError(f"Expected one nonempty IPA for {profile}, found {len(ipas)}")
        unpacked = self.work / f"verify-{profile}"
        self.run_logged(["/usr/bin/ditto", "-x", "-k", ipas[0], unpacked], f"ipa-unpack-{profile}.log", self.work)
        apps = [path for path in (unpacked / "Payload").glob("*.app") if path.is_dir()]
        if len(apps) != 1:
            raise ValueError(f"Expected one app inside the IPA, found {len(apps)}")
        self.run_logged([
            "/usr/bin/codesign", "--verify", "--deep", "--strict", "--verbose=2", apps[0],
        ], f"codesign-{profile}.log", self.work)
        info = plistlib.loads((apps[0] / "Info.plist").read_bytes())
        actual = tuple(str(info[key]) for key in (
            "CFBundleIdentifier", "CFBundleShortVersionString", "CFBundleVersion",
        ))
        if actual != expected:
            raise ValueError(f"IPA metadata mismatch: expected {expected}, found {actual}")
        return ipas[0]

    def collect(self):
        name, code = self.expected_version()
        expected = (self.ios["bundleId"], name, code)
        packages = [(self.verify_ipa(key, expected), value["exportMethod"]) for key, value in self.exports.items()]
        self.output.mkdir(parents=True, exist_ok=True)
        archived = []
        for path, method in packages:
            destination = self.output / (f"{path.stem}-{method}.ipa" if len(packages) > 1 else path.name)
            shutil.copy2(path, destination)
            archived.append((destination, method))
        symbols = self.archive / "dSYMs"
        if symbols.is_dir() and any(symbols.iterdir()):
            zip_path = self.output / "symbols.zip"
            subprocess.run(["/usr/bin/ditto", "-c", "-k", "--keepParent", symbols, zip_path], check=True)
            archived.append((zip_path, None))
        manifest = {
            "project": self.request["config"]["project"],
            "platform": "ios",
            "profile": self.request["profile"],
            "exportMethod": self.profile["exportMethod"],
            "exportMethods": [method for _, method in packages],
            "sourceRef": self.request["ref"],
            "sourceCommit": self.request["commit"],
            "pipelineCommit": self.request["pipelineCommit"],
            "buildNumber": self.request["buildNumber"],
            "unityVersion": self.unity_version,
            "seededUnityLibrary": bool(self.ios.get("librarySeed")),
            "xcodeVersion": subprocess.check_output(["/usr/bin/xcodebuild", "-version"], text=True).strip(),
            "bundleId": expected[0],
            "versionName": name,
            "versionCode": int(code),
            "appEnvironmentOverride": self.profile.get("appEnvironment") if self.profile["override"] else None,
            "networkEnvironmentOverride": self.profile.get("networkEnvironment") if self.profile["override"] else None,
            "artifacts": [
                {"file": path.name, "bytes": path.stat().st_size, "sha256": sha256(path),
                 **({"exportMethod": method} if method else {})}
                for path, method in archived
            ],
        }
        (self.output / "manifest.json").write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8",
        )
        print(f"Verified IPA for {expected[0]} {name} ({code})", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=("preflight", "export_project", "package_project", "collect"))
    for argument in ("--input", "--source", "--output"):
        parser.add_argument(argument, required=True, type=Path)
    args = parser.parse_args()
    try:
        getattr(IOSBuild(args), args.phase)()
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        print(f"{args.phase}: {error}. Logs directory: {args.output / 'logs'}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
