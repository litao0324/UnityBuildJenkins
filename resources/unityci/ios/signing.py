"""Read-only distribution identity, profile and entitlement checks for iOS."""
from datetime import datetime, timedelta
from fnmatch import fnmatchcase
from hashlib import sha1
from pathlib import Path
import plistlib
import re
import subprocess
import tempfile

from export_options import certificate, modes, profiles


def decode(path):
    return plistlib.loads(subprocess.check_output(["security", "cms", "-D", "-i", path],
                                                 stderr=subprocess.PIPE))


def installed(names):
    found = {}
    for base in ("Developer/Xcode/UserData", "MobileDevice"):
        folder = Path.home() / "Library" / base / "Provisioning Profiles"
        for path in folder.glob("*.mobileprovision"):
            # Avoid invoking security for unrelated installed profiles.
            data = path.read_bytes()
            if not any(name.encode() in data for name in names):
                continue
            try:
                item = decode(path)
            except (subprocess.CalledProcessError, plistlib.InvalidFileException):
                continue
            if item["Name"] in names:
                found[item["UUID"]] = item
    return list(found.values())


def identities():
    raw = subprocess.check_output(["security", "find-identity", "-v", "-p", "codesigning"], text=True)
    return set(re.findall(r'\b([0-9A-F]{40}) "Apple Distribution:', raw))


def compatible(profile, team, bid, mode):
    ent = profile["Entitlements"]
    return (profile["ExpirationDate"] > datetime.utcnow() and team in profile["TeamIdentifier"]
            and ent.get("com.apple.developer.team-identifier") == team
            and ent.get("application-identifier") in [p + "." + bid for p in profile["ApplicationIdentifierPrefix"]]
            and not ent.get("get-task-allow") and not profile.get("ProvisionsAllDevices")
            and bool(profile.get("ProvisionedDevices")) == (mode == "AdHoc"))


def matching_certificates(profile, selector, valid):
    allowed = {sha1(der).hexdigest().upper() for der in profile["DeveloperCertificates"]}
    return allowed & valid if selector == "Apple Distribution" else allowed & valid & {selector}


def select(items, valid, team, bid, mode, name, selector):
    possible = [(p, matching_certificates(p, selector, valid)) for p in items
                if p["Name"] == name and compatible(p, team, bid, mode)]
    choices = [(p, c) for p, c in possible if c]
    if len(choices) != 1:
        raise ValueError(f"{mode} {bid} {name}: {len(choices)} usable profiles. Check expiration, "
                         "team, application ID, distribution method and matching private key.")
    return choices[0]


def require_entitlements(requested, allowed, bid):
    for key, value in requested.items():
        rule = allowed.get(key)
        if isinstance(value, list) and isinstance(rule, list):
            if all(any(fnmatchcase(entry, pattern) for pattern in rule) for entry in value):
                continue
        elif isinstance(value, str) and isinstance(rule, str) and fnmatchcase(value, rule):
            continue
        elif type(value) is type(rule) and value == rule:
            continue
        raise ValueError(f"{bid}: entitlement {key} is not authorized")


def verify_host(ios, mode, settings=None, project=None):
    team = ios["signing"]["teamId"]
    # All three Release configurations sign Archive with App Store profiles.
    needed = sorted(set(modes(mode)) | {"AppStore"})
    names = {name for kind in needed for name in profiles(ios, kind).values()}
    items, valid = installed(names), identities()
    warning = ios.get("signingWarningDays", 30)
    if type(warning) is not int or warning < 0:
        raise ValueError("Invalid signingWarningDays")
    if settings is not None and set(settings) != set(profiles(ios, "AppStore")):
        raise ValueError("Unexpected or missing application/extension")
    for kind in needed:
        common = valid.copy()
        for bid, name in profiles(ios, kind).items():
            profile, keys = select(items, valid, team, bid, kind, name, certificate(ios, kind))
            common &= keys
            expires = profile["ExpirationDate"]
            if expires <= datetime.utcnow() + timedelta(days=warning):
                print(f"WARNING: {kind} {bid} profile expires {expires.date()}")
            for der in profile["DeveloperCertificates"]:
                if sha1(der).hexdigest().upper() in keys:
                    check = subprocess.run(["/usr/bin/openssl", "x509", "-inform", "DER", "-noout",
                                            "-checkend", str(warning * 86400)], input=der, stdout=subprocess.DEVNULL)
                    if check.returncode:
                        print(f"WARNING: {kind} {bid} certificate expires within {warning} days")
            if settings is not None:
                s = settings[bid]
                if (s.get("DEVELOPMENT_TEAM") != team or s.get("CODE_SIGN_STYLE") != "Manual"
                        or s.get("CODE_SIGN_IDENTITY") != "Apple Distribution"
                        or s.get("PROVISIONING_PROFILE_SPECIFIER") != profiles(ios, "AppStore")[bid]):
                    raise ValueError(f"{bid}: unexpected Release signing settings")
                if s.get("CODE_SIGN_ENTITLEMENTS"):
                    path = (project / s["CODE_SIGN_ENTITLEMENTS"]).resolve(strict=True)
                    if project not in path.parents:
                        raise ValueError("Entitlements outside export")
                    requested = plistlib.loads(path.read_bytes())
                    # Xcode normalizes push to production for the distribution signature.
                    if requested.get("aps-environment") == "development":
                        requested["aps-environment"] = "production"
                    require_entitlements(requested, profile["Entitlements"], bid)
            print(f"{kind} {bid}: verified, expires {expires.date()}")
        if not common:
            raise ValueError(f"{kind}: no common distribution identity for all targets")


def verify_signature(bundle, ios, bid, mode, name):
    kind = "AppStore" if mode == "Archive" else mode
    profile = decode(bundle / "embedded.mobileprovision")
    if profile["Name"] != name or not compatible(profile, ios["signing"]["teamId"], bid, kind):
        raise ValueError(f"{mode}: invalid embedded profile for {bid}")
    signed = plistlib.loads(subprocess.check_output(["codesign", "-d", "--entitlements", "-", "--xml", bundle],
                                                  stderr=subprocess.PIPE))
    permit = profile["Entitlements"]
    if (signed.get("application-identifier") != permit["application-identifier"]
            or signed.get("com.apple.developer.team-identifier") != ios["signing"]["teamId"]
            or signed.get("get-task-allow") or signed.get("aps-environment", "production") != "production"):
        raise ValueError(f"{mode}: invalid signed entitlements for {bid}")
    require_entitlements(signed, permit, bid)
    with tempfile.TemporaryDirectory() as tmp:
        subprocess.run(["codesign", "-d", "--extract-certificates=" + tmp + "/cert", bundle],
                       check=True, stderr=subprocess.PIPE)
        actual = sha1((Path(tmp) / "cert0").read_bytes()).hexdigest().upper()
    if not matching_certificates(profile, certificate(ios, kind), {actual}):
        raise ValueError(f"{mode}: unexpected signing certificate for {bid}")
    return signed
