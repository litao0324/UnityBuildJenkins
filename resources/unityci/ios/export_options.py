"""Typed, per-mode export options. None removes an inherited optional key."""
import plistlib
import re

METHODS = {"AdHoc": "release-testing", "AppStore": "app-store-connect"}


def modes(mode):
    if mode == "Both":
        return list(METHODS)
    if mode not in METHODS:
        raise ValueError("Invalid export mode")
    return [mode]


def merge(base, patch):
    result = dict(base)
    for key, value in patch.items():
        if value is None:
            result.pop(key, None)
        elif isinstance(value, dict):
            result[key] = merge(result.get(key, {}), value)
        else:
            result[key] = value
    return result


def profiles(ios, mode):
    result = {}
    for target in ios["signing"]["targets"]:
        bid = target["bundleId"]
        name = target["profiles"][mode]
        if not re.fullmatch(r"[A-Za-z0-9.-]+", bid) or bid in result or not isinstance(name, str) or not name.strip():
            raise ValueError(f"Invalid or duplicate {mode} target: {bid}")
        result[bid] = name
    if ios["bundleId"] not in result:
        raise ValueError("Missing main application")
    return result


def validate(options, mode, ios):
    if (options.get("destination") != "export" or options.get("method") != METHODS[mode]
            or options.get("signingStyle") != "manual" or options.get("uploadSymbols", False) is not False
            or ios["bundleId"] not in options["provisioningProfiles"]):
        raise ValueError(f"Unsafe or incompatible {mode} export options")
    for key in ("manageAppVersionAndBuildNumber", "stripSwiftSymbols", "uploadSymbols"):
        if key in options and type(options[key]) is not bool:
            raise ValueError(f"{mode}: {key} must be boolean")
    if "signing" in ios:
        if (options.get("teamID") != ios["signing"]["teamId"]
                or options["provisioningProfiles"] != profiles(ios, mode)
                or options.get("signingCertificate") != certificate(ios, mode)):
            raise ValueError(f"{mode}: team, certificate or target profiles differ from job")
    return options


def certificate(ios, mode):
    cfg = ios["export"]
    value = cfg.get("overrides", {}).get(mode, {}).get("signingCertificate", cfg.get("signingCertificate"))
    if value != "Apple Distribution" and not re.fullmatch(r"[0-9A-F]{40}", value or ""):
        raise ValueError("Missing or invalid distribution certificate")
    return value


def generate(ios, mode):
    default = dict(ios["export"])
    overrides = default.pop("overrides", {})
    if not set(overrides).issubset(METHODS):
        raise ValueError("Unknown export override")
    method = default.pop("methods")[mode]
    result = merge(default, overrides.get(mode, {}))
    if set(result) - {"destination", "signingStyle", "signingCertificate", "uploadSymbols",
                      "manageAppVersionAndBuildNumber", "stripSwiftSymbols", "thinning"}:
        raise ValueError("Unknown export option")
    result.update(method=method, teamID=ios["signing"]["teamId"], provisioningProfiles=profiles(ios, mode))
    return validate(result, mode, ios)


def write_options(ios, mode, directory):
    directory.mkdir(parents=True, exist_ok=False)
    for kind in modes(mode):
        with (directory / (kind + ".plist")).open("xb") as stream:
            plistlib.dump(generate(ios, kind), stream)
