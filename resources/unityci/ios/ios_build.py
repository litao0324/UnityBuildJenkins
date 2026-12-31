"""One archive per attempt. Never publish or search a previous attempt for packages."""
import argparse
import json
import os
from pathlib import Path
import plistlib
import re
import subprocess
import time

from signing import verify_host
from ios_cache import select_cache, check_space, report_archives
from export_options import modes, write_options
from ios_packages import verify_product, read_options, targets, local_path


def safe_line(line):
    if line.lstrip().startswith(b"export "):
        return b""
    if re.search(rb"(?i)password|credentials|authorization:|[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}|api[_-]?key|private[ _-]?key|secret|access[_-]?token|://[^/\s]+@", line):
        return b"[sensitive line omitted]\n"
    return line


def run(logs, name, command):
    start = time.monotonic()
    print(f"Starting {name}", flush=True)
    with (logs / (name + ".log")).open("xb") as log:
        with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as result:
            for line in result.stdout:
                log.write(safe_line(line))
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
    parser.add_argument("--cache-root", action="store_true", help="Select a versioned subdirectory of DerivedData")
    parser.add_argument("--isolated", action="store_true")
    parser.add_argument("--version", required=True)
    parser.add_argument("--build-number", required=True)
    parser.add_argument("--mode", choices=["AdHoc", "AppStore", "Both"], required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9]+(?:\.[0-9]+){0,2}", args.version) or not re.fullmatch(r"[0-9]+", args.build_number):
        raise ValueError("Invalid iOS version or BUILD_ID")
    ios = json.loads(args.config.read_text())
    cfg = ios["build"]
    project = args.project_path.resolve(strict=True)
    out = args.output_path.resolve()
    out.mkdir(parents=True, exist_ok=True)
    logs = out / "logs"
    logs.mkdir(exist_ok=True)
    check_space(out, ios.get("minimumFreeGiB", 1))
    requested = modes(args.mode)
    if ios["exportOptionsSource"] == "generated":
        write_options(ios, args.mode, args.export_options_dir)
    elif ios["exportOptionsSource"] != "project":
        raise ValueError("Invalid export options source")
    for name in ("Archive", "AdHoc", "AppStore", "packages", "result.json"):
        if os.path.lexists(out / name):
            raise ValueError(f"Refusing existing output: {name}")
    (out / "Archive").mkdir()
    archive = out / "Archive" / "Unity.xcarchive"
    options = {mode: (args.export_options_dir / (mode + ".plist")).resolve(strict=True) for mode in requested}
    exports = {mode: read_options(path, mode, ios) for mode, path in options.items()}
    if args.cache_root:
        dd = select_cache(args.derived_data_path, ios, project, out)
        with (logs / "archive-report.json").open("x") as stream:
            json.dump(report_archives(out), stream, indent=2)
    else:
        dd = args.derived_data_path.resolve()
    dd.mkdir(parents=True, exist_ok=True)
    os.chdir(project)
    workspace = local_path(project, cfg["workspace"])
    xcode_project = local_path(project, ios["xcodeProject"])
    if args.isolated:
        phases = (xcode_project / "project.pbxproj").read_text()
        if ("Jenkins isolated: skipping symbol upload" not in phases or
                re.search(r"(?i)shellScript = .*?(?:process_symbols\.sh|Crashlytics/run|upload-symbols)", phases)):
            raise ValueError("Isolated build still has active or unverified symbol upload phases")
    base = ["xcodebuild", "-configuration", cfg["configuration"]]
    settings = targets(base, xcode_project, dd)
    if any(set(settings) != set(opt["provisioningProfiles"]) for opt in exports.values()):
        raise ValueError("Export options do not match all Xcode targets")
    verify_host(ios, args.mode, settings, project)
    required = {}
    for bid, item in settings.items():
        path = item.get("CODE_SIGN_ENTITLEMENTS")
        ent = plistlib.loads(local_path(project, path).read_bytes()) if path else {}
        if ent.get("aps-environment") == "development":
            ent["aps-environment"] = "production"
        required[bid] = ent
    sync_versions(project, settings, args.version, args.build_number)
    run(logs, "archive", base + ["archive", "-workspace", workspace, "-scheme", cfg["scheme"],
        "-destination", cfg["destination"], "-archivePath", archive, "-derivedDataPath", dd])
    binaries = verify_product(archive / "Products/Applications", ios, args.version, args.build_number,
                              {bid: s["PROVISIONING_PROFILE_SPECIFIER"] for bid, s in settings.items()},
                              "Archive", required)
    result = {"archive": str(archive), "version": args.version, "buildNumber": args.build_number,
              "executableUUIDs": binaries, "ipas": {}}
    for mode, path in options.items():
        dest = out / mode
        run(logs, "export-" + mode, ["xcodebuild", "-exportArchive", "-archivePath", archive,
                                    "-exportPath", dest, "-exportOptionsPlist", path])
        ipa = dest / (ios["ipaBaseName"] + ".ipa")
        if list(dest.glob("*.ipa")) != [ipa] or ipa.is_symlink() or not ipa.is_file():
            raise ValueError(f"{mode}: missing or unexpected IPA")
        exported = verify_product(ipa, ios, args.version, args.build_number,
                                  exports[mode]["provisioningProfiles"], mode, required)
        if exported != binaries:
            raise ValueError(f"{mode}: executable UUIDs do not match the current archive")
        result["ipas"][mode] = str(ipa)
    with (out / "result.json").open("x") as stream:
        json.dump(result, stream, indent=2)
    print("Verified " + ", ".join(requested), flush=True)


if __name__ == "__main__":
    main()
