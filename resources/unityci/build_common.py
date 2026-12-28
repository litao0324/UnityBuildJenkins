"""File and Unity cache helpers shared by the platform runners."""

import hashlib
from pathlib import Path
import re
import subprocess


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


def copy_library_seed(project, unity_version, seed):
    if seed["unityVersion"] != unity_version:
        raise ValueError("The configured Unity Library seed uses a different editor version")
    source = Path(seed["path"]).expanduser().resolve()
    if not (source / "ArtifactDB").is_file():
        raise ValueError(f"Missing Unity Library seed: {source}")
    destination = project / "Library"
    if destination.exists():
        raise ValueError(f"Library already exists in the build checkout: {destination}")
    subprocess.run(["/bin/cp", "-cRp", source, destination], check=True)
