"""Select DerivedData without deleting old directories. Report archive candidates only."""
import hashlib
import json
import shutil
import subprocess


def cache_key(ios, project, toolchain):
    digest = hashlib.sha256(json.dumps([ios["bundleId"], ios["build"], toolchain,
                                       ios.get("cacheRevision", 0)], sort_keys=True).encode())
    for filename in ("Podfile.lock", ios["build"]["workspace"] + "/xcshareddata/swiftpm/Package.resolved"):
        path = project / filename
        if path.is_file():
            digest.update(path.read_bytes())
    return digest.hexdigest()[:20]


def select_cache(root, ios, project, out):
    if root.is_symlink():
        raise ValueError("DerivedData root may not be a symbolic link")
    version = subprocess.check_output(["xcodebuild", "-version"], text=True).strip()
    name = cache_key(ios, project, version)
    if not ios.get("reuseDerivedData", False):
        name += "-" + out.name
    path = root / name
    if path.is_symlink():
        raise ValueError("DerivedData directory may not be a symbolic link")
    print(f"DerivedData {name}, existing={path.is_dir()}, {version}", flush=True)
    return path


def check_space(out, minimum):
    free = shutil.disk_usage(out).free
    if type(minimum) is not int or minimum < 0:
        raise ValueError("Invalid minimumFreeGiB")
    print(f"Available space {free // 2**30} GiB", flush=True)
    if free < minimum * 2**30:
        raise RuntimeError("Insufficient disk space. No files removed.")


def report_archives(out):
    # Only successful, explicitly marked attempts qualify. Never follow directory links.
    candidates = []
    for sibling in out.parent.iterdir():
        if sibling == out or sibling.is_symlink() or not sibling.is_dir() or not sibling.name.isdecimal():
            continue
        marker = sibling / "result.json"
        archive = sibling / "Archive" / "Unity.xcarchive"
        if marker.is_symlink() or not marker.is_file() or archive.is_symlink() or archive.parent.is_symlink():
            continue
        try:
            record = json.loads(marker.read_text())
            if archive.is_dir() and record.get("archive") == str(archive):
                candidates.append(int(sibling.name))
        except (ValueError, OSError, AttributeError):
            continue
    return {"policy": "report-only", "priorSuccessfulArchives": sorted(candidates, reverse=True)}
