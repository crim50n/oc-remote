#!/usr/bin/env python3
"""Release metadata and isolated signing preparation for GitHub Actions."""

import argparse
import base64
import json
import os
from pathlib import Path
import re
import subprocess
import sys

from ci_verify_android import fingerprint, require, sha256


def metadata(root):
    text = (root / "app/build.gradle.kts").read_text()
    names = re.findall(r'^\s*versionName\s*=\s*"([0-9]+\.[0-9]+\.[0-9]+)"\s*$', text, re.M)
    codes = re.findall(r"^\s*versionCode\s*=\s*([0-9]+)\s*$", text, re.M)
    require(len(names) == len(codes) == 1, "Expected exactly one shared versionName/versionCode")
    return names[0], int(codes[0])


def validate_metadata(root, publish):
    version, code = metadata(root)
    if publish:
        repository = os.environ["GITHUB_REPOSITORY"]
        ref_type, ref = os.environ["GITHUB_REF_TYPE"], os.environ["GITHUB_REF_NAME"]
        require(ref_type == "tag" and ref == f"v{version}" or
                os.environ["GITHUB_EVENT_NAME"] == "workflow_dispatch" and
                ref_type == "branch" and ref == "master",
                "Release requires the matching version tag or manual dispatch from master")
        manifest = json.loads((root / "update.json").read_text())
        require(manifest.get("versionName") == version and manifest.get("versionCode") == code,
                "Source update.json must match the shared Gradle version")
        require(manifest.get("releaseUrl") == f"https://github.com/{repository}/releases/tag/v{version}",
                "Source update.json releaseUrl mismatch")
        if "packageName" in manifest:
            require(manifest["packageName"] == "dev.minios.ocremote", "Update feed must remain full-only")
    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with open(output, "a") as stream:
            stream.write(f"name={version}\ncode={code}\n")
    print(f"Shared version: {version} ({code})")


def properties_escape(value):
    # Java Properties.load(InputStream) uses ISO-8859-1 and backslash escapes.
    encoded = value.encode("utf-16-be")
    return "".join(f"\\u{unit:04x}" for unit in
                   [int.from_bytes(encoded[i:i + 2], "big") for i in range(0, len(encoded), 2)])


def env_secret(name):
    value = os.environ.get(name, "")
    require(bool(value), f"Missing required release signing input: {name}")
    return value


def certificate(path, alias, password_env):
    # Passwords are referenced by environment, never included in process arguments or logs.
    result = subprocess.run(["keytool", "-exportcert", "-keystore", str(path), "-alias", alias,
                             "-storepass:env", password_env], check=True,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    import hashlib
    return hashlib.sha256(result.stdout).hexdigest()


def prepare_signing(root):
    names = ("KEYSTORE_BASE64", "KEYSTORE_ALIAS", "KEYSTORE_PASSWORD", "FULL_SIGNING_CERT_SHA256",
             "PLAY_UPLOAD_KEYSTORE_BASE64", "OC_PLAY_STORE_PASSWORD", "OC_PLAY_KEY_ALIAS",
             "OC_PLAY_KEY_PASSWORD", "PLAY_UPLOAD_CERT_SHA256")
    values = {name: env_secret(name) for name in names}
    full_expected = fingerprint(values["FULL_SIGNING_CERT_SHA256"])
    play_expected = fingerprint(values["PLAY_UPLOAD_CERT_SHA256"])
    require(full_expected != play_expected or
            os.environ.get("ALLOW_SHARED_PLAY_UPLOAD_CERTIFICATE") == "true",
            "Full and Play certificates must differ unless ALLOW_SHARED_PLAY_UPLOAD_CERTIFICATE=true")
    directory = Path(os.environ["RUNNER_TEMP"]) / "oc-remote-signing"
    directory.mkdir(mode=0o700)  # Refuse stale signing inputs rather than reuse them.
    properties = root / "app/keystore/signing.properties"
    require(not properties.exists(), "Refusing to overwrite existing full signing.properties")
    for flavor, encoded, alias, password, expected in (
        ("full", "KEYSTORE_BASE64", "KEYSTORE_ALIAS", "KEYSTORE_PASSWORD", full_expected),
        ("play", "PLAY_UPLOAD_KEYSTORE_BASE64", "OC_PLAY_KEY_ALIAS", "OC_PLAY_STORE_PASSWORD", play_expected),
    ):
        path = directory / f"{flavor}.keystore"
        with path.open("xb") as stream:
            os.chmod(path, 0o600)
            stream.write(base64.b64decode(values[encoded], validate=True))
        require(certificate(path, values[alias], password) == expected,
                f"{flavor} keystore certificate does not match configured SHA-256 identity")
    properties.parent.mkdir(parents=True, exist_ok=True)
    props = {"keystore": str(directory / "full.keystore"), "keystore.alias": values["KEYSTORE_ALIAS"],
             "keystore.password": values["KEYSTORE_PASSWORD"]}
    with properties.open("x") as stream:
        os.chmod(properties, 0o600)
        for name, value in props.items():
            stream.write(f"{name}={properties_escape(value)}\n")
    with open(os.environ["GITHUB_ENV"], "a") as stream:
        stream.write(f"OC_PLAY_STORE_FILE={directory / 'play.keystore'}\n")
    print("Independent full/upload keystores prepared; configured certificate identities verified")


def write_feed(root):
    version, code = metadata(root)
    repository = os.environ["GITHUB_REPOSITORY"]
    name = f"oc-remote-{version}.apk"
    apk = root / "release-artifacts" / name
    require(apk.is_file(), "Missing staged full APK; refusing to use another flavor")
    feed = {"versionName": version, "versionCode": code,
            "releaseUrl": f"https://github.com/{repository}/releases/tag/v{version}",
            "packageName": "dev.minios.ocremote",
            "apkUrl": f"https://github.com/{repository}/releases/download/v{version}/{name}",
            "sha256": sha256(apk)}
    with (root / "release-artifacts/update.json").open("w") as stream:
        json.dump(feed, stream, indent=2)
        stream.write("\n")
    print("Generated full-only update.json from the verified staged full APK")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("metadata", "signing", "feed"))
    parser.add_argument("--publish", action="store_true")
    parser.add_argument("--root", type=Path, default=Path.cwd())
    args = parser.parse_args()
    if args.command == "metadata":
        validate_metadata(args.root, args.publish)
    elif args.command == "signing":
        prepare_signing(args.root)
    else:
        write_feed(args.root)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, KeyError, subprocess.CalledProcessError) as error:
        # Do not dump subprocess output or secret-bearing property values on signing failures.
        print(f"::error::{error if not isinstance(error, subprocess.CalledProcessError) else 'Keystore access failed'}",
              file=sys.stderr)
        sys.exit(1)
