#!/usr/bin/env python3
"""Offline fixtures for CI gates. No Gradle, Android SDK, keytool or network required."""

import base64
from contextlib import redirect_stdout
import copy
import io
import json
import os
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET
import zipfile

sys.dont_write_bytecode = True
import ci_release as release
import ci_verify_android as verify

FIXTURE_PARENT = os.environ.get("RUNNER_TEMP", "/tmp/opencode")


def manifest(flavor="play", debug=False):
    package = "dev.minios.ocremote" + (".play" if flavor == "play" else "") + (".debug" if debug else "")
    return ET.fromstring(f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android"
        package="{package}" android:versionCode="32" android:versionName="1.15.0">
        <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36" />
        <application android:debuggable="{str(debug).lower()}">
          <provider android:name="androidx.core.content.FileProvider" android:authorities="{package}.fileprovider"
            android:exported="false" android:grantUriPermissions="true" />
          <provider android:name=".ui.screens.chat.ChatCameraFileProvider" android:authorities="{package}.chatcamera"
            android:exported="false" android:grantUriPermissions="true">
            <meta-data android:name="android.support.FILE_PROVIDER_PATHS" android:resource="@xml/chat_camera_paths" />
          </provider>
          <service android:name=".service.OpenCodeConnectionService" android:exported="false"
            android:foregroundServiceType="dataSync" />
        </application></manifest>''')


def elf(alignment=16384, vaddr=0, machine=183):
    ident = b"\x7fELF\x02\x01\x01" + bytes(9)
    header = struct.pack("<HHIQQQIHHHHHH", 3, machine, 1, 0, 64, 0, 0, 64, 56, 1, 0, 0, 0)
    load = struct.pack("<IIQQQQQQ", 1, 5, 0, vaddr, 0, 120, 120, alignment)
    return ident + header + load


def elf32(machine):
    ident = b"\x7fELF\x01\x01\x01" + bytes(9)
    header = struct.pack("<HHIIIIIHHHHHH", 3, machine, 1, 0, 52, 0, 0, 52, 32, 1, 0, 0, 0)
    load = struct.pack("<IIIIIIII", 1, 0, 0, 0, 84, 84, 5, 4096)
    return ident + header + load


class ManifestChecks(unittest.TestCase):
    def check(self, root, flavor="play", debug=False, base=True):
        return verify.check_manifest(ET.tostring(root), flavor, debug, "1.15.0", 32, base)

    def test_all_four_identities(self):
        for flavor in ("full", "play"):
            for debug in (True, False):
                self.check(manifest(flavor, debug), flavor, debug)

    def test_package_version_target_and_provider_mismatch(self):
        for selector, attribute, value in (
            (".", "package", "dev.minios.ocremote"),
            (".", verify.ANDROID + "versionCode", "31"),
            (".", verify.ANDROID + "versionName", "1.14.0"),
            ("uses-sdk", verify.ANDROID + "targetSdkVersion", "34"),
            ("application/provider", verify.ANDROID + "authorities", "dev.minios.ocremote.fileprovider"),
            ("application/provider", verify.ANDROID + "exported", "true"),
            ("application/provider[2]", verify.ANDROID + "grantUriPermissions", "false"),
            ("application", verify.ANDROID + "debuggable", "true"),
        ):
            root = manifest()
            root.find(selector).set(attribute, value)
            with self.subTest(attribute=attribute), self.assertRaises(ValueError):
                self.check(root)

    def test_standalone_apk_rejects_split_manifests(self):
        for attribute in ("split", "configForSplit"):
            root = manifest("full")
            root.set(attribute, "config.arm64_v8a")
            with self.assertRaisesRegex(ValueError, "standalone"):
                verify.check_manifest(ET.tostring(root), "full", False, "1.15.0", 32, standalone=True)
        root = manifest("full")
        root.find("application").set(verify.ANDROID + "isSplitRequired", "true")
        with self.assertRaisesRegex(ValueError, "standalone"):
            verify.check_manifest(ET.tostring(root), "full", False, "1.15.0", 32, standalone=True)

    def test_forbidden_permissions_including_sdk23_tag(self):
        for permission in verify.PLAY_FORBIDDEN:
            for tag in ("uses-permission", "uses-permission-sdk-23"):
                root = manifest()
                ET.SubElement(root, tag, {verify.ANDROID + "name": permission})
                with self.subTest(permission=permission, tag=tag), self.assertRaises(ValueError):
                    self.check(root)
                # Full retains its separately allowed capabilities.
                full = manifest("full")
                full.append(copy.deepcopy(root[-1]))
                self.check(full, "full")

    def test_compiled_foreground_service_flags(self):
        for value in ("dataSync", "0x1", "0x00000001", "1"):
            root = manifest()
            root.find("application/service").set(verify.ANDROID + "foregroundServiceType", value)
            with self.subTest(value=value):
                self.check(root)
        for value in ("0x0", "0x3", "2", "dataSync|mediaPlayback", "unknown", ""):
            root = manifest()
            root.find("application/service").set(verify.ANDROID + "foregroundServiceType", value)
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, "dataSync"):
                self.check(root)

    def test_termux_query_receiver_action_and_feature_module(self):
        for selector, tag, attribute in ((".", "queries", None),
                                         ("application", "receiver", ".data.repository.TermuxCommandReceiver"),
                                         ("application/service", "action", "com.termux.RUN_COMMAND")):
            root = manifest()
            node = ET.SubElement(root.find(selector), tag)
            if attribute:
                node.set(verify.ANDROID + "name", attribute)
            else:
                ET.SubElement(node, "package", {verify.ANDROID + "name": "com.termux"})
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                self.check(root)
            with self.assertRaises(ValueError):
                self.check(root, base=False)

    def test_permission_namespace_is_uri_based(self):
        root = manifest()
        ET.SubElement(root, "uses-permission", {
            verify.ANDROID + "name": "android.permission.REQUEST_INSTALL_PACKAGES"})
        xml = ET.tostring(root, encoding="unicode")
        # XML prefix is arbitrary; real Android attributes are namespace-qualified.
        xml = xml.replace("xmlns:ns0=", "xmlns:a=").replace("ns0:", "a:")
        with self.assertRaisesRegex(ValueError, "Forbidden Play permissions"):
            verify.check_manifest(xml, "play", False, "1.15.0", 32)


class NativeChecks(unittest.TestCase):
    def test_elf64_16kb_success_and_unsupported_failures(self):
        self.assertEqual(2, verify.check_elf(elf(), "arm64-v8a/libfixture.so"))
        for data in (elf(4096), elf(vaddr=4096), elf(machine=999), elf()[:90], b"not an ELF"):
            with self.subTest(size=len(data)), self.assertRaises((ValueError, struct.error)):
                verify.check_elf(data, "libfixture.so")
        with self.assertRaisesRegex(ValueError, "mismatched ABI"):
            verify.check_elf(elf(), "libfixture.so", "x86_64")

    def test_native_zip_alignment_and_empty_archive(self):
        with tempfile.TemporaryDirectory(dir=FIXTURE_PARENT) as directory:
            path = Path(directory) / "fixture.apk"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("lib/arm64-v8a/libfixture.so", elf())
            with self.assertRaisesRegex(ValueError, "ZIP offset"):
                verify.check_native_archive(path, apk=True)
            entry = zipfile.ZipInfo("lib/arm64-v8a/libfixture.so")
            padding = 16384 - 30 - len(entry.filename.encode())
            entry.extra = struct.pack("<HH", 0xcafe, padding - 4) + bytes(padding - 4)
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr(entry, elf())
            verify.check_native_archive(path, apk=True)
            # AAB archive member offsets themselves need not have APK page alignment.
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("base/lib/arm64-v8a/libfixture.so", elf())
            verify.check_native_archive(path, apk=False)
            with zipfile.ZipFile(path, "w"):
                pass
            with self.assertRaisesRegex(ValueError, "cannot be skipped"):
                verify.check_native_archive(path, apk=False)

    def test_exact_abi_allows_32_bit_without_allowing_mixed_or_wrong_archives(self):
        with tempfile.TemporaryDirectory(dir=FIXTURE_PARENT) as directory:
            path = Path(directory) / "fixture.apk"
            for abi, (elf_class, machine) in verify.ANDROID_ABIS.items():
                with self.subTest(abi=abi):
                    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
                        archive.writestr(f"lib/{abi}/libfixture.so",
                                         elf(machine=machine) if elf_class == 2 else elf32(machine))
                    verify.check_native_archive(path, apk=True, expected_abis={abi})
                    wrong_abi = "x86" if abi != "x86" else "arm64-v8a"
                    with self.assertRaisesRegex(ValueError, "Expected exactly native ABIs"):
                        verify.check_native_archive(path, apk=True, expected_abis={wrong_abi})
                    with zipfile.ZipFile(path, "a", compression=zipfile.ZIP_DEFLATED) as archive:
                        archive.writestr("lib/x86/libadditional.so" if abi != "x86" else "lib/armeabi-v7a/libadditional.so",
                                         elf32(3 if abi != "x86" else 40))
                    with self.assertRaisesRegex(ValueError, "Expected exactly native ABIs"):
                        verify.check_native_archive(path, apk=True, expected_abis={abi})

    def test_actual_bundletool_json_shape_and_bad_flags(self):
        config = {"optimizations": {"uncompressNativeLibraries": {
            "enabled": True, "alignment": "PAGE_ALIGNMENT_16K"}}}
        verify.check_bundle_config(json.dumps(config))
        for native in ({}, {"enabled": True, "alignment": "PAGE_ALIGNMENT_4K"},
                       {"enabled": False, "alignment": "PAGE_ALIGNMENT_16K"}):
            config["optimizations"]["uncompressNativeLibraries"] = native
            with self.assertRaises(ValueError):
                verify.check_bundle_config(json.dumps(config))


class SigningChecks(unittest.TestCase):
    def test_apk_identity_and_missing_multiple_signers(self):
        expected = "a" * 64
        for output, valid in ((f"Signer #1 certificate SHA-256 digest: {expected}", True),
                               (f"Signer #1 certificate SHA-256 digest: {'b' * 64}", False),
                               ("", False),
                               (f"Signer #1 certificate SHA-256 digest: {expected}\n"
                                f"Signer #2 certificate SHA-256 digest: {expected}", False)):
            with patch.object(verify, "run", return_value=output):
                if valid:
                    verify.verify_apk_signature("fixture.apk", "apksigner", expected)
                else:
                    with self.assertRaises(ValueError):
                        verify.verify_apk_signature("fixture.apk", "apksigner", expected)

    def test_bundle_unsigned_unverified_wrong_signer_and_valid(self):
        with tempfile.TemporaryDirectory(dir=FIXTURE_PARENT) as directory:
            path = Path(directory) / "fixture.aab"
            with zipfile.ZipFile(path, "w"):
                pass
            with self.assertRaisesRegex(ValueError, "signing block"):
                verify.verify_bundle_signature(path, "a" * 64)
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("META-INF/UPLOAD.RSA", b"mock signature")
            for verdict, digest, valid in (("jar verified.", "a" * 64, True),
                                           ("jar is unsigned.", "a" * 64, False),
                                           ("jar verified. unsigned entries", "a" * 64, False),
                                           ("jar verified.", "b" * 64, False)):
                with patch.object(verify, "run", side_effect=[verdict, f"SHA256: {digest}"]):
                    if valid:
                        verify.verify_bundle_signature(path, "a" * 64)
                    else:
                        with self.assertRaises(ValueError):
                            verify.verify_bundle_signature(path, "a" * 64)

    def test_missing_play_secret_fails_before_writing(self):
        names = ("KEYSTORE_BASE64", "KEYSTORE_ALIAS", "KEYSTORE_PASSWORD", "FULL_SIGNING_CERT_SHA256",
                 "PLAY_UPLOAD_KEYSTORE_BASE64", "OC_PLAY_STORE_PASSWORD", "OC_PLAY_KEY_ALIAS",
                 "OC_PLAY_KEY_PASSWORD", "PLAY_UPLOAD_CERT_SHA256")
        for missing in names:
            env = {name: "fixture" for name in names if name != missing}
            with self.subTest(missing=missing), patch.dict(os.environ, env, clear=True):
                with self.assertRaisesRegex(ValueError, "Missing required release signing input: " + missing):
                    release.prepare_signing(Path("unused"))

    def test_signing_separation_and_explicit_shared_key_opt_in(self):
        for shared, opt_in in ((False, False), (True, False), (True, True)):
            with tempfile.TemporaryDirectory(dir=FIXTURE_PARENT) as directory:
                root = Path(directory)
                full, play = "a" * 64, ("a" if shared else "b") * 64
                env = {"KEYSTORE_BASE64": base64.b64encode(b"full").decode(),
                       "KEYSTORE_ALIAS": "full", "KEYSTORE_PASSWORD": "password",
                       "FULL_SIGNING_CERT_SHA256": full,
                       "PLAY_UPLOAD_KEYSTORE_BASE64": base64.b64encode(b"play").decode(),
                       "OC_PLAY_STORE_PASSWORD": "play password", "OC_PLAY_KEY_ALIAS": "upload",
                       "OC_PLAY_KEY_PASSWORD": "play key password", "PLAY_UPLOAD_CERT_SHA256": play,
                       "RUNNER_TEMP": directory, "GITHUB_ENV": str(root / "github-env"),
                       "ALLOW_SHARED_PLAY_UPLOAD_CERTIFICATE": str(opt_in).lower()}
                with patch.dict(os.environ, env, clear=True), patch.object(
                        release, "certificate", side_effect=[full, play]):
                    if shared and not opt_in:
                        with self.assertRaisesRegex(ValueError, "must differ"):
                            release.prepare_signing(root)
                    else:
                        release.prepare_signing(root)
                        self.assertEqual(b"full", (root / "oc-remote-signing/full.keystore").read_bytes())
                        self.assertEqual(b"play", (root / "oc-remote-signing/play.keystore").read_bytes())
                        self.assertIn("OC_PLAY_STORE_FILE=", (root / "github-env").read_text())


class ReleaseMetadataChecks(unittest.TestCase):
    def test_metadata_guards_and_discovery_only_source(self):
        with tempfile.TemporaryDirectory(dir=FIXTURE_PARENT) as directory:
            root = Path(directory)
            (root / "app").mkdir()
            gradle = root / "app/build.gradle.kts"
            gradle.write_text('versionName = "2.0.1"\nversionCode = 34\n')
            source_feed = {"versionName": "2.0.1", "versionCode": 34,
                           "releaseUrl": "https://github.com/crim50n/oc-remote/releases/tag/v2.0.1"}
            (root / "update.json").write_text(json.dumps(source_feed))
            env = {"GITHUB_REPOSITORY": "crim50n/oc-remote", "GITHUB_REF_TYPE": "tag",
                   "GITHUB_REF_NAME": "v2.0.1", "GITHUB_EVENT_NAME": "push"}
            with patch.dict(os.environ, env, clear=True):
                release.validate_metadata(root, publish=True)
                with patch.dict(os.environ, {"GITHUB_REF_NAME": "v1.14.0"}):
                    with self.assertRaises(ValueError):
                        release.validate_metadata(root, publish=True)
                with patch.dict(os.environ, {"GITHUB_REF_TYPE": "branch", "GITHUB_REF_NAME": "feature",
                                             "GITHUB_EVENT_NAME": "workflow_dispatch"}):
                    with self.assertRaises(ValueError):
                        release.validate_metadata(root, publish=True)
                source_feed["packageName"] = "dev.minios.ocremote.play"
                (root / "update.json").write_text(json.dumps(source_feed))
                with self.assertRaisesRegex(ValueError, "only discovery fields"):
                    release.validate_metadata(root, publish=True)
                gradle.write_text('versionName = "2.0.0"\nversionCode = 33\n')
                with self.assertRaisesRegex(ValueError, "v2.0.0 stays unchanged"):
                    release.validate_metadata(root, publish=True)

    def test_stage_only_exact_verified_outputs_and_per_abi_hashes(self):
        with tempfile.TemporaryDirectory(dir=FIXTURE_PARENT) as directory:
            root = Path(directory)
            outputs = root / "app/build/outputs"
            full = outputs / "apk/full/release"
            full.mkdir(parents=True)
            (root / "app/build.gradle.kts").write_text('versionName = "2.0.1"\nversionCode = 34\n')
            abi_names = ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            env = {"GITHUB_REPOSITORY": "crim50n/oc-remote", "FULL_SIGNING_CERT_SHA256": "a" * 64,
                   "PLAY_UPLOAD_CERT_SHA256": "b" * 64}
            with patch.dict(os.environ, env, clear=True), patch.object(release, "verify_artifact") as verification:
                # Missing or universal files fail before verification or publishing.
                with self.assertRaisesRegex(ValueError, "exactly four"):
                    release.verify_and_stage(root, "bundletool.jar")
                for abi in abi_names:
                    (full / f"app-full-{abi}-release.apk").write_bytes(abi.encode())
                unexpected = full / "app-full-universal-release.apk"
                unexpected.touch()
                with self.assertRaisesRegex(ValueError, "no universal"):
                    release.verify_and_stage(root, "bundletool.jar")
                verification.assert_not_called()
                unexpected.unlink()
                for play in (outputs / "bundle/playRelease/app-play-release.aab",
                             outputs / "apk/play/release/app-play-universal-release.apk"):
                    play.parent.mkdir(parents=True)
                    play.write_bytes(b"Play")
                verification.side_effect = ValueError("bad signature")
                with self.assertRaisesRegex(ValueError, "bad signature"):
                    release.verify_and_stage(root, "bundletool.jar")
                staged = root / "release-artifacts"
                self.assertFalse(staged.exists())
                verification.reset_mock(side_effect=True)
                release.verify_and_stage(root, "bundletool.jar")
                self.assertEqual(6, verification.call_count)
                self.assertEqual(list(abi_names), [
                    call.kwargs["abi"] for call in verification.call_args_list if call.args[1] == "full"
                ])
                feed = json.loads((staged / "update.json").read_text())
                self.assertEqual({"versionName", "versionCode", "releaseUrl", "apkByAbi"}, feed.keys())
                self.assertEqual(set(abi_names), feed["apkByAbi"].keys())
                for abi, entry in feed["apkByAbi"].items():
                    name = f"oc-remote-2.0.1-{abi}.apk"
                    self.assertEqual(abi.encode(), (staged / name).read_bytes())
                    self.assertEqual(verify.sha256(staged / name), entry["sha256"])
                    self.assertEqual(f"https://github.com/crim50n/oc-remote/releases/download/v2.0.1/{name}",
                                     entry["apkUrl"])
                checksums = set((staged / "SHA256SUMS").read_text().splitlines())
                self.assertEqual(7, len(checksums))
                self.assertEqual({f"{verify.sha256(path)}  {path.name}"
                                  for path in staged.iterdir() if path.name != "SHA256SUMS"}, checksums)


if __name__ == "__main__":
    # Keep success output concise while preserving unittest failure diagnostics.
    with redirect_stdout(io.StringIO()):
        unittest.main(verbosity=2)
