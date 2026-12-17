#!/usr/bin/env python3
"""Fail-closed APK/AAB distribution checks; Android tools run only when invoked."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

ANDROID = "{http://schemas.android.com/apk/res/android}"
BUNDLETOOL_VERSION = "1.18.2"
# Digest published on the google/bundletool GitHub release asset, not a moving URL.
BUNDLETOOL_SHA256 = "378b5434cd1378bef6b2bc527b8c7f0ff2584b273830335bce54d6d0813c8584"
ANDROID_ABIS = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86": (1, 3), "x86_64": (2, 62)}
MAX_UPDATE_APK_BYTES = 250 * 1024 * 1024
PLAY_FORBIDDEN = {
    "android.permission.REQUEST_INSTALL_PACKAGES",
    "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
    "android.permission.QUERY_ALL_PACKAGES",
    "android.permission.MANAGE_EXTERNAL_STORAGE",
    "com.termux.permission.RUN_COMMAND",
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def run(*args):
    return subprocess.run(args, check=True, text=True, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, env={**os.environ, "LC_ALL": "C"}).stdout


def sha256(path):
    with Path(path).open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def fingerprint(value):
    value = value.replace(":", "").lower()
    require(re.fullmatch(r"[0-9a-f]{64}", value), "Expected a SHA-256 certificate fingerprint")
    return value


def download_bundletool(destination):
    path = Path(destination)
    require(not path.exists(), f"Refusing to overwrite {path}")
    url = (f"https://github.com/google/bundletool/releases/download/{BUNDLETOOL_VERSION}/"
           f"bundletool-all-{BUNDLETOOL_VERSION}.jar")
    try:
        with urllib.request.urlopen(url, timeout=120) as response, path.open("xb") as output:
            while chunk := response.read(1024 * 1024):
                output.write(chunk)
        require(sha256(path) == BUNDLETOOL_SHA256, "bundletool checksum mismatch")
    except Exception:
        path.unlink(missing_ok=True)
        raise
    print(f"Verified bundletool {BUNDLETOOL_VERSION}: {BUNDLETOOL_SHA256}")


def check_manifest(xml, flavor, debug, version, version_code, base=True, standalone=False):
    root = ET.fromstring(xml)
    package = "dev.minios.ocremote" + (".play" if flavor == "play" else "")
    package += ".debug" if debug else ""
    require(root.tag == "manifest", "Missing manifest root")
    require(root.get("package") == package, f"Manifest package must be {package}")
    if base:
        require(root.get(ANDROID + "versionName") == version, "Manifest versionName mismatch")
        require(root.get(ANDROID + "versionCode") == str(version_code), "Manifest versionCode mismatch")
        sdk = root.find("uses-sdk")
        require(sdk is not None, "Missing uses-sdk")
        require(sdk.get(ANDROID + "targetSdkVersion") == "36",
                "Manifest targetSdkVersion mismatch")
        require(sdk.get(ANDROID + "minSdkVersion") == "26", "Manifest minSdkVersion mismatch")
    application = root.find("application")
    require(application is not None, "Missing application")
    if standalone:
        split_flags = {root.get(ANDROID + "isSplitRequired"), application.get(ANDROID + "isSplitRequired")}
        require(not root.get("split") and not root.get("configForSplit") and
                split_flags <= {None, "false", "0", "0x0", "0x00000000"} and
                root.find("uses-split") is None, "APK must install standalone")
    if base:
        require((application.get(ANDROID + "debuggable") == "true") == debug,
                "Unexpected debuggable flag")
        providers = [p for p in application.findall("provider")
                     if p.get(ANDROID + "name") == "androidx.core.content.FileProvider"
                     or p.find("meta-data[@" + ANDROID + "name='android.support.FILE_PROVIDER_PATHS']")
                     is not None]
        expected = {package + ".fileprovider", package + ".chatcamera"}
        require(len(providers) == 2 and {p.get(ANDROID + "authorities") for p in providers} == expected,
                "Expected workspace and chat camera FileProvider authorities for the exact variant package")
        for provider in providers:
            require(provider.get(ANDROID + "exported") == "false", "FileProvider must not be exported")
            require(provider.get(ANDROID + "grantUriPermissions") == "true",
                    "FileProvider must grant URI permissions")
    if flavor == "play":
        permissions = {node.get(ANDROID + "name") for node in root
                       if node.tag.startswith("uses-permission")}
        require(not permissions.intersection(PLAY_FORBIDDEN),
                f"Forbidden Play permissions: {sorted(permissions.intersection(PLAY_FORBIDDEN))}")
        # Include package queries, permissions and intent actions, not just class names.
        for node in root.iter():
            require(not any("termux" in value.lower() for value in node.attrib.values()),
                    "Termux component/query/action remains in Play manifest")
        if base:
            services = [service for service in application.findall("service")
                        if service.get(ANDROID + "foregroundServiceType")]
            # SDK apkanalyzer and bundletool render compiled flags as hexadecimal,
            # whereas source/merged XML uses the symbolic Android flag name.
            require(any(is_data_sync(service.get(ANDROID + "foregroundServiceType"))
                        and service.get(ANDROID + "exported") == "false" for service in services),
                    "Expected the private dataSync connection service (runtime timeout tested separately)")
    return package


def is_data_sync(value):
    if value == "dataSync":
        return True
    if not value or not re.fullmatch(r"(?:0x[0-9a-fA-F]+|[0-9]+)", value):
        return False
    return int(value, 16 if value.startswith("0x") else 10) == 1


def check_elf(data, name, abi=None):
    require(len(data) >= 52 and data[:4] == b"\x7fELF", f"{name}: invalid ELF")
    elf_class, encoding = data[4], data[5]
    require(elf_class in (1, 2) and encoding == 1, f"{name}: unsupported Android ELF encoding/class")
    endian = "<"
    header_format = endian + ("HHIIIIIHHHHHH" if elf_class == 1 else "HHIQQQIHHHHHH")
    header = struct.unpack_from(header_format, data, 16)
    require(header[0] == 3 and header[2] == data[6] == 1, f"{name}: unsupported ELF type/version")
    machine = header[1]
    require(machine in ({3, 40} if elf_class == 1 else {62, 183}),
            f"{name}: unsupported Android ELF machine {machine}")
    if abi is not None:
        require(ANDROID_ABIS.get(abi) == (elf_class, machine), f"{name}: unsupported/mismatched ABI {abi}")
    phoff, phentsize, phnum = header[4], header[8], header[9]
    fmt = endian + ("IIIIIIII" if elf_class == 1 else "IIQQQQQQ")
    require(phnum not in (0, 0xffff) and phentsize == struct.calcsize(fmt),
            f"{name}: unsupported program-header table")
    require(phoff + phentsize * phnum <= len(data), f"{name}: truncated program headers")
    loads = 0
    for index in range(phnum):
        fields = struct.unpack_from(fmt, data, phoff + index * phentsize)
        if fields[0] != 1:  # PT_LOAD
            continue
        loads += 1
        if elf_class == 1:
            offset, vaddr, filesz, memsz, alignment = fields[1], fields[2], fields[4], fields[5], fields[7]
        else:
            offset, vaddr, filesz, memsz, alignment = fields[2], fields[3], fields[5], fields[6], fields[7]
        require(filesz <= memsz and offset + filesz <= len(data), f"{name}: invalid PT_LOAD extent")
        if elf_class == 2:
            require(alignment >= 16384 and alignment & (alignment - 1) == 0,
                    f"{name}: PT_LOAD alignment {alignment} does not support 16 KiB pages")
            require(offset % 16384 == vaddr % 16384, f"{name}: incongruent 16 KiB PT_LOAD")
    require(loads > 0, f"{name}: no PT_LOAD segments")
    return elf_class


def check_native_archive(path, apk, expected_abis=None):
    counts = {1: 0, 2: 0}
    abis = set()
    with zipfile.ZipFile(path) as archive:
        require(len(archive.namelist()) == len(set(archive.namelist())), "Duplicate ZIP entries")
        for entry in archive.infolist():
            if not entry.filename.endswith(".so"):
                continue
            require(re.fullmatch(r"lib/[^/]+/[^/]+\.so" if apk else r"[^/]+/lib/[^/]+/[^/]+\.so",
                                 entry.filename), f"Unexpected native library path: {entry.filename}")
            abi = entry.filename.split("/")[-2]
            elf_class = check_elf(archive.read(entry), entry.filename, abi)
            abis.add(abi)
            counts[elf_class] += 1
            if apk and elf_class == 2 and entry.compress_type == zipfile.ZIP_STORED:
                with Path(path).open("rb") as source:
                    source.seek(entry.header_offset)
                    local = source.read(30)
                require(local[:4] == b"PK\x03\x04", "Invalid local ZIP header")
                name_size, extra_size = struct.unpack_from("<HH", local, 26)
                offset = entry.header_offset + 30 + name_size + extra_size
                require(offset % 16384 == 0, f"{entry.filename}: ZIP offset not 16 KiB aligned")
    if expected_abis is not None:
        require(abis == expected_abis, f"Expected exactly native ABIs {sorted(expected_abis)}, got {sorted(abis)}")
    else:
        require(counts[2] > 0, "Expected 64-bit native libraries; native validation cannot be skipped")
    print(f"{path}: ABIs={','.join(sorted(abis))}; ELF64={counts[2]} (16 KiB checked), "
          f"ELF32={counts[1]} (structure checked)")


def verify_apk_signature(path, apksigner, expected):
    output = run(apksigner, "verify", "--verbose", "--print-certs", str(path))
    signers = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]+)", output)
    require(len(signers) == 1, "APK must have exactly one current signer")
    if expected:
        require(fingerprint(signers[0]) == fingerprint(expected), "APK signing certificate mismatch")
    print(f"{path}: APK signature verified ({signers[0]})")


def verify_bundle_signature(path, expected):
    with zipfile.ZipFile(path) as archive:
        blocks = [name for name in archive.namelist()
                  if re.fullmatch(r"META-INF/[^/]+\.(RSA|DSA|EC)", name, re.I)]
    require(len(blocks) == 1, "AAB must contain exactly one JAR signing block")
    output = run("jarsigner", "-J-Duser.language=en", "-J-Duser.country=US", "-verify", str(path))
    require("jar verified." in output, "AAB JAR signature did not verify")
    require("unsigned entries" not in output.lower(), "AAB contains unsigned entries")
    certificates = run("keytool", "-J-Duser.language=en", "-J-Duser.country=US",
                       "-printcert", "-jarfile", str(path))
    digests = re.findall(r"SHA256:\s*([0-9A-Fa-f:]+)", certificates)
    require(bool(digests) and fingerprint(digests[0]) == fingerprint(expected),
            "AAB upload signing certificate mismatch")
    print(f"{path}: JAR signature verified against upload certificate")


def check_bundle_config(text):
    config = json.loads(text)
    native = config.get("optimizations", {}).get("uncompressNativeLibraries", {})
    require(native.get("enabled") is True and native.get("alignment") == "PAGE_ALIGNMENT_16K",
            "AAB BundleConfig must enable native libraries with PAGE_ALIGNMENT_16K")


def verify_artifact(path, flavor, version, version_code, *, debug=False, signer_sha256=None, bundletool=None,
                    abi=None, apkanalyzer="apkanalyzer", apksigner="apksigner", zipalign="zipalign"):
    path = Path(path)
    require(path.is_file(), f"Missing exact artifact: {path}")
    require(debug or signer_sha256, "Release artifacts require --signer-sha256")
    full_release_apk = path.suffix == ".apk" and flavor == "full" and not debug
    require((abi in ANDROID_ABIS if full_release_apk else abi is None),
            "Expected --abi for a Full release APK only")
    if path.suffix == ".apk":
        if full_release_apk:
            require(0 < path.stat().st_size <= MAX_UPDATE_APK_BYTES, "Full APK exceeds update size limit")
        xml = run(apkanalyzer, "manifest", "print", str(path))
        check_manifest(xml, flavor, debug, version, version_code, standalone=True)
        verify_apk_signature(path, apksigner, signer_sha256)
        check_native_archive(path, apk=True, expected_abis={abi} if abi else ANDROID_ABIS.keys())
        # SDK 35+ supports -P; an old/unsupported zipalign fails instead of skipping.
        run(zipalign, "-c", "-P", "16", "-v", "4", str(path))
    else:
        require(path.suffix == ".aab", "Expected .apk or .aab")
        require(bool(bundletool), "AAB verification requires --bundletool")
        require(sha256(bundletool) == BUNDLETOOL_SHA256, "Untrusted bundletool bytes")
        tool = ("java", "-jar", bundletool)
        run(*tool, "validate", f"--bundle={path}")
        with zipfile.ZipFile(path) as archive:
            modules = sorted(name.split("/")[0] for name in archive.namelist()
                             if re.fullmatch(r"[^/]+/manifest/AndroidManifest.xml", name))
        require("base" in modules, "AAB is missing its base module manifest")
        for module in modules:
            xml = run(*tool, "dump", "manifest", f"--bundle={path}", f"--module={module}")
            check_manifest(xml, flavor, debug, version, version_code, base=module == "base")
        check_bundle_config(run(*tool, "dump", "config", f"--bundle={path}"))
        check_native_archive(path, apk=False, expected_abis=ANDROID_ABIS.keys())
        if signer_sha256:
            verify_bundle_signature(path, signer_sha256)
        else:
            require(debug, "Unsigned release bundles are not accepted")
            print("Debug bundle: upload-key signature check intentionally not requested")
    print(f"PASS {path}: {flavor}{'Debug' if debug else 'Release'} artifact checks ({path.stat().st_size} bytes)")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    download = commands.add_parser("bundletool")
    download.add_argument("destination")
    check = commands.add_parser("verify")
    check.add_argument("path")
    check.add_argument("--flavor", choices=("full", "play"), required=True)
    check.add_argument("--debug", action="store_true")
    check.add_argument("--version", required=True)
    check.add_argument("--version-code", type=int, required=True)
    check.add_argument("--abi", choices=ANDROID_ABIS)
    check.add_argument("--signer-sha256")
    check.add_argument("--bundletool")
    check.add_argument("--apkanalyzer", default="apkanalyzer")
    check.add_argument("--apksigner", default="apksigner")
    check.add_argument("--zipalign", default="zipalign")
    args = parser.parse_args()
    if args.command == "bundletool":
        download_bundletool(args.destination)
    else:
        options = vars(args)
        del options["command"]
        verify_artifact(**options)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, ET.ParseError, struct.error, zipfile.BadZipFile,
            subprocess.CalledProcessError) as error:
        print(f"::error::{error}", file=sys.stderr)
        if isinstance(error, subprocess.CalledProcessError):
            print(error.stderr, file=sys.stderr)
        sys.exit(1)
