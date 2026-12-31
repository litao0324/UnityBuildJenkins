"""Inspect effective Release targets, export options and signed app bundles."""
import json
import plistlib
from pathlib import Path
import subprocess
import tempfile


def local_path(root, value):
    path = (root / value).resolve(strict=True)
    if root.resolve() not in path.parents:
        raise ValueError("Xcode path outside project")
    return path


def targets(base, project, dd):
    raw = subprocess.check_output(base + ["-project", project, "-sdk", "iphoneos", "-alltargets",
        "-clonedSourcePackagesDirPath", dd / "SourcePackages", "-showBuildSettings", "-json"])
    result = {}
    for entry in json.loads(raw):
        s = entry["buildSettings"]
        if s.get("PRODUCT_TYPE") not in ("com.apple.product-type.application", "com.apple.product-type.app-extension"):
            continue
        bid = s["PRODUCT_BUNDLE_IDENTIFIER"]
        if bid in result and result[bid]["TARGET_NAME"] != s["TARGET_NAME"]:
            raise ValueError("Duplicate Xcode bundle ID: " + bid)
        result[bid] = s
    if not result:
        raise ValueError("No application targets")
    return result


def read_options(path, mode, ios):
    opts = plistlib.loads(path.read_bytes())
    method = {"AdHoc": "release-testing", "AppStore": "app-store-connect"}[mode]
    if (opts.get("destination") != "export" or opts.get("method") != method or
            opts.get("signingStyle") != "manual" or opts.get("uploadSymbols", False) is not False or
            ios["bundleId"] not in opts["provisioningProfiles"]):
        raise ValueError(f"Unsafe or incompatible {mode} export options")
    return opts


def verify_product(source, ios, version, number, profiles, mode):
    with tempfile.TemporaryDirectory(prefix="ios-check-") as tmp:
        if mode == "Archive":
            payload = source
        else:
            subprocess.run(["ditto", "-x", "-k", source, tmp], check=True)
            payload = Path(tmp) / "Payload"
        apps = list(payload.glob("*.app"))
        if len(apps) != 1:
            raise ValueError(f"{mode}: expected exactly one application")
        app = apps[0]
        seen = set()
        for bundle in [app, *app.rglob("*.appex")]:
            info = plistlib.loads((bundle / "Info.plist").read_bytes())
            bid = info["CFBundleIdentifier"]
            if (bid not in profiles or bid in seen or (bundle == app) != (bid == ios["bundleId"]) or
                    info["CFBundleShortVersionString"] != version or info["CFBundleVersion"] != number):
                raise ValueError(f"{mode}: unexpected target or version for {bid}")
            seen.add(bid)
            subprocess.run(["codesign", "--verify", "--deep", "--strict", bundle], check=True)
            profile = plistlib.loads(subprocess.check_output(["security", "cms", "-D", "-i",
                                                              bundle / "embedded.mobileprovision"]))
            if (profile["Name"] != profiles[bid] or ("ProvisionedDevices" in profile) != (mode == "AdHoc")
                    or profile.get("ProvisionsAllDevices") or profile["Entitlements"].get("get-task-allow")
                    or not profile["Entitlements"]["application-identifier"].endswith("." + bid)):
                raise ValueError(f"{mode}: unexpected embedded profile for {bid}")
        if seen != set(profiles):
            raise ValueError(f"{mode}: missing embedded targets")
