"""One archive per attempt. Never publish or search a previous attempt for packages."""
import argparse
import json
import os
from pathlib import Path
import plistlib
import re
import subprocess
import time

from ios_packages import verify_product, read_options, targets, local_path


def run(logs, name, command):
    start = time.monotonic()
    print(f"Starting {name}", flush=True)
    with (logs / (name + ".log")).open("xb") as log:
        result = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT)
    elapsed = round(time.monotonic() - start, 2)
    line = f"{name} exit={result.returncode} seconds={elapsed}"
    print(line, flush=True)
    with (logs / "timing.log").open("a") as timing:
        print(line, file=timing)
    if result.returncode:
        raise RuntimeError(f"{name} failed, see {name}.log")


def sync_versions(project, settings, version, code):
    paths = []
    for item in settings.values():
        path = local_path(project, item["INFOPLIST_FILE"])
        info = plistlib.loads(path.read_bytes())
        info.update(CFBundleShortVersionString=version, CFBundleVersion=code)
        paths.append((path, info))
    for path, info in paths:
        path.write_bytes(plistlib.dumps(info, sort_keys=False))


def main():
    parser = argparse.ArgumentParser()
    for name in ("project-path", "output-path", "export-options-dir", "derived-data-path", "config"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--build-number", required=True)
    parser.add_argument("--mode", choices=["AdHoc", "AppStore", "Both"], required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9]+(?:\.[0-9]+){0,2}", args.version) or not args.build_number.isdecimal():
        raise ValueError("Invalid iOS version or BUILD_ID")
    ios = json.loads(args.config.read_text())
    cfg = ios["build"]
    project = args.project_path.resolve(strict=True)
    out = args.output_path.resolve()
    out.mkdir(parents=True, exist_ok=True)
    logs = out / "logs"
    logs.mkdir(exist_ok=True)
    modes = ["AdHoc", "AppStore"] if args.mode == "Both" else [args.mode]
    for name in ("Archive", "AdHoc", "AppStore", "packages", "result.json"):
        if os.path.lexists(out / name):
            raise ValueError(f"Refusing existing output: {name}")
    (out / "Archive").mkdir()
    archive = out / "Archive" / "Unity.xcarchive"
    options = {mode: (args.export_options_dir / (mode + ".plist")).resolve(strict=True) for mode in modes}
    exports = {mode: read_options(path, mode, ios) for mode, path in options.items()}
    dd = args.derived_data_path.resolve()
    dd.mkdir(parents=True, exist_ok=True)
    os.chdir(project)
    workspace = local_path(project, cfg["workspace"])
    xcode_project = local_path(project, ios["xcodeProject"])
    base = ["xcodebuild", "-configuration", cfg["configuration"]]
    settings = targets(base, xcode_project, dd)
    if any(set(settings) != set(opt["provisioningProfiles"]) for opt in exports.values()):
        raise ValueError("Export options do not match all Xcode targets")
    sync_versions(project, settings, args.version, args.build_number)
    run(logs, "archive", base + ["archive", "-workspace", workspace, "-scheme", cfg["scheme"],
        "-destination", cfg["destination"], "-archivePath", archive, "-derivedDataPath", dd])
    verify_product(archive / "Products/Applications", ios, args.version, args.build_number,
                   {bid: s["PROVISIONING_PROFILE_SPECIFIER"] for bid, s in settings.items()}, "Archive")
    result = {"archive": str(archive), "version": args.version, "buildNumber": args.build_number, "ipas": {}}
    for mode, path in options.items():
        dest = out / mode
        run(logs, "export-" + mode, ["xcodebuild", "-exportArchive", "-archivePath", archive,
                                    "-exportPath", dest, "-exportOptionsPlist", path])
        ipa = dest / (ios["ipaBaseName"] + ".ipa")
        if list(dest.glob("*.ipa")) != [ipa] or ipa.is_symlink() or not ipa.is_file():
            raise ValueError(f"{mode}: missing or unexpected IPA")
        verify_product(ipa, ios, args.version, args.build_number, exports[mode]["provisioningProfiles"], mode)
        result["ipas"][mode] = str(ipa)
    with (out / "result.json").open("x") as stream:
        json.dump(result, stream, indent=2)
    print("Verified " + ", ".join(modes), flush=True)


if __name__ == "__main__":
    main()
