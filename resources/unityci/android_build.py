"""Run one Android build phase inside the pipeline's isolated workspace."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET


def checked_path(base, relative):
    path = (base / relative).resolve()
    if Path(relative).is_absolute() or not path.is_relative_to(base):
        raise ValueError(f"Path must stay inside {base}: {relative}")
    return path


def read_field(text, pattern, name):
    match = re.search(pattern, text, flags=re.MULTILINE)
    if not match:
        raise ValueError(f"Cannot read {name}")
    return match.group(1)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


class AndroidBuild:
    def __init__(self, args):
        self.request = json.loads(args.input.read_text(encoding="utf-8"))
        config = self.request["config"]
        self.android = config["android"]
        self.profile = self.android["profiles"][self.request["profile"]]
        self.project = checked_path(args.source.resolve(), config["source"]["projectPath"])
        self.output = args.output.resolve()
        self.logs = self.output / "logs"
        self.export = checked_path(self.project, self.android["exportPath"])
        if self.export == self.project:
            raise ValueError("android.exportPath must be a dedicated subdirectory")
        self.gradle = args.gradle.resolve()
        self.unity_version = read_field(
            (self.project / "ProjectSettings/ProjectVersion.txt").read_text(encoding="utf-8"),
            r"^m_EditorVersion: ([\w.]+)$", "Unity version"
        )
        self.editor = Path("/Applications/Unity/Hub/Editor") / self.unity_version
        self.unity = self.editor / "Unity.app/Contents/MacOS/Unity"
        self.android_player = self.editor / "PlaybackEngines/AndroidPlayer"
        self.sdk = self.android_player / "SDK"
        self.build_tools = self.sdk / "build-tools" / self.android["buildTools"]

    def capture(self, command, **kwargs):
        return subprocess.check_output(command, text=True, **kwargs).strip()

    def java_home(self):
        return Path(self.capture(["/usr/libexec/java_home", "-F", "-v", "17"]))

    def android_env(self, java_home):
        return {
            **os.environ,
            "JAVA_HOME": str(java_home),
            "ANDROID_HOME": str(self.sdk),
            "ANDROID_SDK_ROOT": str(self.sdk),
            "PATH": f"{java_home / 'bin'}{os.pathsep}{os.environ['PATH']}",
        }

    def expected_version(self):
        name = self.request["versionName"]
        code = self.request["versionCode"]
        if self.profile["override"]:
            if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.+_-]{0,79}", name):
                raise ValueError("This profile requires a valid VERSION_NAME")
            if not re.fullmatch(r"[1-9][0-9]{0,9}", code) or int(code) > 2100000000:
                raise ValueError("VERSION_CODE must be in 1..2100000000")
            return name, code
        if name or code:
            raise ValueError("Version overrides require a profile with override: true")
        settings = self.capture(
            ["git", "show", "HEAD:./ProjectSettings/ProjectSettings.asset"], cwd=self.project
        )
        return (
            read_field(settings, r"^[ ]+bundleVersion: (.+)$", "bundleVersion").strip("'\""),
            read_field(settings, r"^[ ]+AndroidBundleVersionCode: (\d+)$", "AndroidBundleVersionCode"),
        )

    def preflight(self):
        if self.export.exists():
            raise ValueError(f"Export directory already exists: {self.export}")
        self.expected_version()
        java_home = self.java_home()
        for path in (self.unity, self.gradle, self.build_tools / "aapt",
                     self.build_tools / "apksigner", java_home / "bin/jarsigner"):
            if not path.is_file() or not os.access(path, os.X_OK):
                raise ValueError(f"Missing executable: {path}")
        sdk_api = self.android["compileSdk"]
        if not (self.sdk / f"platforms/android-{sdk_api}/android.jar").is_file():
            raise ValueError(f"Missing Android SDK platform {sdk_api} in {self.sdk}")
        if not (self.android_player / "NDK/source.properties").is_file():
            raise ValueError(f"Missing Unity Android NDK in {self.android_player}")
        self.bundletool()
        tasks = self.android["gradleTasks"]
        if not tasks or any(not re.fullmatch(r"[:A-Za-z][:\w]*", task) for task in tasks):
            raise ValueError("android.gradleTasks must contain Gradle task names")
        if set(self.android["outputs"]) != {"apk", "aab"}:
            raise ValueError("Configure one output pattern each for apk and aab")
        for pattern in self.android["outputs"].values():
            checked_path(self.export, pattern)
        if self.android.get("symbolsPath"):
            checked_path(self.export, self.android["symbolsPath"])
        if self.android.get("librarySeed"):
            self.copy_library_seed()
        print(f"Unity {self.unity_version}; Android SDK {sdk_api}; JDK {java_home}", flush=True)

    def copy_library_seed(self):
        seed = self.android["librarySeed"]
        if seed["unityVersion"] != self.unity_version:
            raise ValueError("The configured Unity Library seed uses a different editor version")
        source = Path(seed["path"]).expanduser().resolve()
        if not (source / "ArtifactDB").is_file():
            raise ValueError(f"Missing Unity Library seed: {source}")
        destination = self.project / "Library"
        if destination.exists():
            raise ValueError(f"Library already exists in the build checkout: {destination}")
        subprocess.run(["/bin/cp", "-cRp", source, destination], check=True)

    def export_project(self):
        name, code = ("1.0.0", "1000")
        if self.profile["override"]:
            name, code = self.expected_version()
        self.logs.mkdir(parents=True, exist_ok=True)
        unity_log = self.logs / "unity.log"
        subprocess.run([
            self.unity, "-projectPath", self.project, "-nographics", "-batchmode", "-quit",
            "-buildTarget", "Android", "-executeMethod", self.android["unityMethod"],
            "-versionCode", code, "-versionName", name,
            "-envName", self.profile.get("appEnvironment", "Sandbox"),
            "-isCover", str(self.profile["override"]).lower(),
            "-isNetProductEnv", self.profile.get("networkEnvironment", "Sandbox"),
            "-logFile", unity_log,
        ], cwd=self.project, check=True)
        if not (self.export / "settings.gradle").is_file():
            raise ValueError(f"Unity did not export a Gradle project: {self.export}")

    def package_project(self):
        self.logs.mkdir(parents=True, exist_ok=True)
        log = self.logs / "gradle.log"
        environment = self.android_env(self.java_home())
        with log.open("w", encoding="utf-8") as stream:
            for task in self.android["gradleTasks"]:
                print(f"\n=== Gradle {task} ===", file=stream, flush=True)
                subprocess.run(
                    [self.gradle, "--no-daemon", "--stacktrace", task],
                    cwd=self.export, env=environment,
                    stdout=stream, stderr=subprocess.STDOUT, check=True,
                )

    def bundletool(self):
        tools = sorted((self.android_player / "Tools").glob("bundletool-all-*.jar"))
        if len(tools) != 1:
            raise ValueError(f"Expected one bundletool in {self.android_player / 'Tools'}")
        return tools[0]

    def apk_metadata(self, apk, java_home):
        subprocess.run([self.build_tools / "apksigner", "verify", apk],
                       env=self.android_env(java_home), check=True)
        badging = self.capture([self.build_tools / "aapt", "dump", "badging", apk])
        package = read_field(badging, r"^(package: .+)$", "APK package metadata")
        return tuple(
            read_field(package, rf"\b{field}='([^']*)'", f"APK {field}")
            for field in ("name", "versionName", "versionCode")
        )

    def aab_metadata(self, aab, java_home):
        result = self.capture([
            java_home / "bin/jarsigner", "-J-Duser.language=en", "-J-Duser.country=US",
            "-verify", aab,
        ], stderr=subprocess.STDOUT)
        if "jar verified." not in result.splitlines():
            raise ValueError(f"AAB signature was not verified: {result}")
        xml = self.capture([
            java_home / "bin/java", "-jar", self.bundletool(), "dump", "manifest", f"--bundle={aab}",
        ])
        attributes = ET.fromstring(xml).attrib
        android = "{http://schemas.android.com/apk/res/android}"
        return attributes["package"], attributes[android + "versionName"], attributes[android + "versionCode"]

    def collect(self):
        name, code = self.expected_version()
        expected = (self.android["packageId"], name, code)
        java_home = self.java_home()
        products = []
        for extension, inspect in (("apk", self.apk_metadata), ("aab", self.aab_metadata)):
            pattern = self.android["outputs"][extension]
            checked_path(self.export, pattern)
            matches = [
                path for path in self.export.glob(pattern)
                if path.is_file() and path.suffix == f".{extension}" and path.stat().st_size
            ]
            if len(matches) != 1:
                raise ValueError(f"Expected one nonempty {extension} for {pattern}, found {len(matches)}")
            path = checked_path(self.export, str(matches[0].relative_to(self.export)))
            actual = inspect(path, java_home)
            if actual != expected:
                raise ValueError(f"{path.name}: expected {expected}, got {actual}")
            products.append(path)

        self.output.mkdir(parents=True, exist_ok=True)
        archived = []
        for path in products:
            destination = self.output / path.name
            shutil.copy2(path, destination)
            archived.append(destination)
        if self.android.get("symbolsPath"):
            symbols = checked_path(self.export, self.android["symbolsPath"])
            if symbols.is_dir() and any(symbols.iterdir()):
                archive = shutil.make_archive(str(self.output / "symbols"), "zip", root_dir=symbols)
                archived.append(Path(archive))
        manifest = {
            "project": self.request["config"]["project"],
            "platform": "android",
            "profile": self.request["profile"],
            "sourceRef": self.request["ref"],
            "sourceCommit": self.request["commit"],
            "pipelineCommit": self.request["pipelineCommit"],
            "buildNumber": self.request["buildNumber"],
            "unityVersion": self.unity_version,
            "seededUnityLibrary": bool(self.android.get("librarySeed")),
            "gradleTool": self.android["gradleTool"],
            "packageId": expected[0],
            "versionName": name,
            "versionCode": int(code),
            "artifacts": [
                {"file": path.name, "bytes": path.stat().st_size, "sha256": sha256(path)}
                for path in archived
            ],
        }
        (self.output / "manifest.json").write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
        print(f"Verified APK and AAB for {expected[0]} {name} ({code})", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    phases = ("preflight", "export_project", "package_project", "collect")
    parser.add_argument("phase", choices=phases)
    for argument in ("--input", "--source", "--output", "--gradle"):
        parser.add_argument(argument, required=True, type=Path)
    args = parser.parse_args()
    try:
        build = AndroidBuild(args)
        getattr(build, args.phase)()
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError, ET.ParseError) as error:
        print(f"{args.phase}: {error}. Logs directory: {args.output / 'logs'}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
