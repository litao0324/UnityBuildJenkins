"""Inspect effective Release targets, export options and signed app bundles."""
import json
import plistlib
import re
from pathlib import Path
import subprocess
import tempfile

from export_options import validate
from signing import verify_signature, require_entitlements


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
    return validate(plistlib.loads(path.read_bytes()), mode, ios)


def verify_product(source, ios, version, number, profiles, mode, required=None):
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
        seen = {}
        for bundle in [app, *app.rglob("*.appex")]:
            info = plistlib.loads((bundle / "Info.plist").read_bytes())
            bid = info["CFBundleIdentifier"]
            if (bid not in profiles or bid in seen or (bundle == app) != (bid == ios["bundleId"]) or
                    info["CFBundleShortVersionString"] != version or info["CFBundleVersion"] != number):
                raise ValueError(f"{mode}: unexpected target or version for {bid}")
            binary = local_path(bundle, info["CFBundleExecutable"])
            raw = subprocess.check_output(["/usr/bin/dwarfdump", "--uuid", binary], text=True)
            seen[bid] = sorted(re.findall(r"UUID: ([0-9A-Fa-f-]{36}) ", raw))
            if not seen[bid]:
                raise ValueError(f"{mode}: missing executable UUID for {bid}")
            subprocess.run(["codesign", "--verify", "--deep", "--strict", bundle], check=True)
            signed = verify_signature(bundle, ios, bid, mode, profiles[bid])
            if required:
                require_entitlements(required[bid], signed, bid)
        if set(seen) != set(profiles):
            raise ValueError(f"{mode}: missing embedded targets")
        return seen
