"""Offline shell lifecycle fixtures. No package downloads, sockets, Termux or Android.

Run: python3 -m unittest discover -s scripts/tests -p 'test_local_runtime_shell.py' -v
Each shell sources the production implementation and substitutes only the proot boundary,
guest paths and environment provisioning. official installers/curl are offline fixtures; npm is forbidden.
"""

import json
import hashlib
import os
from pathlib import Path
import shlex
import shutil
import signal
import subprocess
import tempfile
import time
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "opencode-local-runtime.sh"

DRIVER = r'''
source "$SCRIPT"
production_prepare="$(declare -f prepare_environment)"
GUEST_HOME="$SANDBOX/guest/root"
GUEST_BASE="$SANDBOX/guest/opt/oc-remote"
CONTROL_DIR="$INSTALL_DIR"
START_REGISTRATION_POLLS="${FIXTURE_REGISTRATION_POLLS:-100}"
rootfs_present() { [[ -e "$SANDBOX/rootfs" ]]; }
proot_exec() {
    local code="$1"
    [[ -z "${BROKEN_ROOTFS:-}" || "$code" != true ]] || return 8
    [[ -z "${FAIL_DISCOVERY:-}" || "$code" != *"for p in"* ]] || return 8
    if [[ -n "${VERIFY_DETECTION_LOCK:-}" && "$code" == *"timeout 20"* ]]; then
        if flock -n "$INSTALL_DIR/lifecycle.lock" true; then
            touch "$SANDBOX/detection-unlocked"
            return 99
        fi
        touch "$SANDBOX/detection-locked"
    fi
    code="${code//\/usr\/local\/bin\/opencode/$SANDBOX/guest/usr/local/bin/opencode}"
    code="${code//command -v opencode || true/true}"
    if [[ -n "${FIXTURE_MISSING_CONTROL_TOOLS:-}" ]]; then
        code='command() { if [[ "$1" == -v && "$2" == node ]]; then return 1; fi; builtin command "$@"; }; '"$code"
    fi
    local held="" rc=0
    if [[ -n "${HOLD_LAUNCH:-}" && "$code" == *"exec setsid /bin/bash"* ]]; then
        held="$HOLD_LAUNCH"
        touch "$SANDBOX/launch-held-$held"
        while [[ ! -f "$SANDBOX/launch-release-$held" ]]; do sleep 0.02; done
    fi
    /bin/bash -c "$code" || rc=$?
    [[ -z "$held" ]] || touch "$SANDBOX/launch-returned-$held"
    return "$rc"
}
prepare_environment() { touch "$SANDBOX/rootfs"; }
ensure_guest_tools() { touch "$SANDBOX/guest-tools-checked"; }
if [[ -n "${PREPARE_REAL:-}" ]]; then eval "$production_prepare"; fi
main "$@"
'''

OFFICIAL_INSTALLER = r"""#!/bin/bash
set -euo pipefail
[[ "$*" == "--no-modify-path" ]] || exit 97
printf '%s\n' "$HOME" >>"$SANDBOX/installer-homes"
if [[ -n "${INSTALLER_HOLD:-}" ]]; then
    touch "$SANDBOX/installer-entered"
    while [[ ! -f "$SANDBOX/installer-release" ]]; do sleep 0.02; done
fi
[[ -z "${INSTALLER_FAIL:-}" ]] || exit "$INSTALLER_FAIL"
version="${CANDIDATE_VERSION:-__DEFAULT_VERSION__}"
export FIXTURE_CANDIDATE_VERSION="$version"
mkdir -p "$HOME/.opencode/bin"
python3 - "$HOME/.opencode/bin/opencode" <<'PYCODE'
import os, pathlib, sys
version = os.environ["FIXTURE_CANDIDATE_VERSION"]
binary = pathlib.Path(sys.argv[1])
binary.write_text('#!/bin/bash\nif [[ "$1" == --version ]]; then printf "%s\\n" ' + repr(version) + '; exit; fi\n'
    + 'printf "%s\\n" "$HOME" "$XDG_DATA_HOME" "$OPENCODE_SERVER_PASSWORD" "$HTTP_PROXY" "$NO_PROXY" "$@" >"$SANDBOX/serve-observed.tmp.$$"\n'
    + 'mv "$SANDBOX/serve-observed.tmp.$$" "$SANDBOX/serve-observed"\n'
    + 'printf "%s|%s\\n" "$HOME" "$OPENCODE_SERVER_PASSWORD" >>"$SANDBOX/serve-starts"\n'
    + 'trap "exit 0" TERM INT HUP\nwhile :; do sleep 0.05; done\n')
binary.chmod(0o700)
PYCODE
"""

CURL_OFFICIAL = r"""#!/usr/bin/python3
import os, pathlib, sys
args = sys.argv[1:]
base = pathlib.Path(os.environ['SANDBOX'])
allowed = {
    'https://opencode.ai/install': '1.19.6',
    'https://opencode.ai/v2/install': '2.2.6',
}
urls = [x for x in args if x in allowed]
if len(urls) != 1:
    print('forbidden fixture curl URL', file=sys.stderr)
    sys.exit(99)
url = urls[0]
(base / 'installer-calls').open('a').write(url + '\n')
template = (base / 'official-installer-template.sh').read_text().replace('__DEFAULT_VERSION__', allowed[url])
if '-o' in args:
    destination = pathlib.Path(args[args.index('-o') + 1])
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(template)
    destination.chmod(0o700)
else:
    # Production now pipes the official installer directly to Bash.
    sys.stdout.write(template)
"""


class LifecycleTests(unittest.TestCase):
    def test_real_rootfs_presence_accepts_proot_four_and_five_storage(self):
        legacy = self.prefix / "var/lib/proot-distro/installed-rootfs/opencode-debian"
        modern = self.prefix / "var/lib/proot-distro/containers/opencode-debian/rootfs"
        for path in [legacy, modern]:
            path.mkdir(parents=True)
            result = subprocess.run(["bash", "-c", 'source "$SCRIPT"; rootfs_present'], env=self.env,
                                    capture_output=True, timeout=5)
            self.assertEqual(result.returncode, 0)
            path.rmdir()

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="oc-shell-fixture-")
        self.root = Path(self.temporary.name)
        self.home = self.root / "home"
        self.install = self.home / "opencode-local"
        self.prefix = self.root / "termux"
        self.guest = self.root / "guest/root"
        self.bin = self.root / "bin"
        for directory in [self.install, self.prefix / "bin", self.guest, self.bin, self.root / "tmp"]:
            directory.mkdir(parents=True)
        self.env = dict(os.environ, HOME=str(self.home), PREFIX=str(self.prefix),
                        TERMUX_VERSION="fixture", SANDBOX=str(self.root), SCRIPT=str(SCRIPT),
                        TMPDIR=str(self.root / "tmp"),
                        PATH=f"{self.bin}:/usr/bin:/bin", HTTP_PROXY="", HTTPS_PROXY="", ALL_PROXY="")
        (self.root / "official-installer-template.sh").write_text(OFFICIAL_INSTALLER)
        self.stub("curl", CURL_OFFICIAL)
        self.stub("npm", '#!/bin/bash\ntouch "$SANDBOX/npm-was-invoked"\nexit 99\n')
        self.stub("ss", '#!/bin/bash\n[[ -z "${SS_FAIL:-}" ]] || exit 1\n'
                  '[[ -z "${SS_WARNING:-}" ]] || printf "Cannot open netlink socket\\n" >&2\n'
                  '[[ -z "${CONFLICT:-}" ]] || printf "LISTEN 0 1 127.0.0.1:4096\\n"\nexit 0\n')
        self.stub("proot-distro", '#!/bin/bash\nexit 98\n')
        # Never open real sockets in these fixtures, including ss's Android fallback.
        self.stub("node", '#!/bin/bash\nprintf "%s\\n" "${NODE_PROBE_RESULT:-stopped}"\n')
        # Fail if any fixture unexpectedly crosses the provisioning/network boundary.
        for name in ["apt-get", "pkg", "pkill"]:
            self.stub(name, '#!/bin/bash\nprintf "forbidden fixture command\\n" >&2\nexit 99\n')
        self.running = []

    def tearDown(self):
        # Only fixture-owned supervisors, using the production verified stop operation.
        if (self.install / "owner").exists():
            self.run_cli("stop", check=False)
        for process in self.running:
            try:
                process.communicate(timeout=5)
            except subprocess.TimeoutExpired:
                process.terminate()
                process.communicate(timeout=5)
        self.temporary.cleanup()

    def stub(self, name, text):
        path = self.bin / name
        path.write_text(text)
        path.chmod(0o700)
        return path

    def run_cli(self, *args, check=True, env=None):
        result = subprocess.run(["/bin/bash", "-c", DRIVER, "fixture", *args],
                                env=dict(self.env, **(env or {})), text=True,
                                capture_output=True, timeout=25, start_new_session=True)
        if check:
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        return result

    def popen(self, *args, env=None):
        process = subprocess.Popen(["/bin/bash", "-c", DRIVER, "fixture", *args],
                                   env=dict(self.env, **(env or {})), text=True,
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
        self.running.append(process)
        return process

    def wait_file(self, filename):
        path = self.root / filename
        for _ in range(150):
            if path.exists(): return path
            time.sleep(.02)
        self.fail(f"fixture did not create {path}")

    def snapshot(self, **env):
        return json.loads(self.run_cli("status", "--json", env=env).stdout)

    def wait_started(self):
        for _ in range(100):
            snapshot = self.snapshot()
            if snapshot["running"] == "owned" and not snapshot["busy"]:
                return
            time.sleep(.02)
        self.fail("runtime did not finish ownership handshake and release lifecycle lock")

    def active(self):
        # No OC Remote release pointer or saved binary: observe the real installed file.
        binary = self.guest / ".opencode/bin/opencode"
        return hashlib.sha256(binary.read_bytes()).hexdigest() if binary.exists() else None

    def metadata(self):
        status = self.snapshot()
        return dict(channel=status["channel"], version=status["version"],
                    profile=status["profile"], executable=str(self.guest / ".opencode/bin/opencode"))

    def legacy(self, version="1.19.5"):
        (self.root / "rootfs").touch()
        path = self.guest / ".opencode/bin/opencode"
        path.parent.mkdir(parents=True)
        path.write_text(f'#!/bin/bash\nprintf "%s\\n" {shlex.quote(version)}\n')
        path.chmod(0o700)
        for relative in [".local/share/opencode/auth.json", ".config/opencode/opencode.json",
                         ".local/state/opencode/history", "projects/demo/README"]:
            target = self.guest / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text("original sentinel")
        return path

    def assert_legacy_data(self):
        for relative in [".local/share/opencode/auth.json", ".config/opencode/opencode.json",
                         ".local/state/opencode/history", "projects/demo/README"]:
            self.assertEqual((self.guest / relative).read_text(), "original sentinel")

    def test_fresh_install_v1_and_wrappers(self):
        self.run_cli("install", "--channel", "v1")
        self.assertEqual(self.metadata()["channel"], "v1")
        self.assertEqual(self.metadata()["profile"], "legacy-v1")
        self.assertIn("https://opencode.ai/install", (self.root / "installer-calls").read_text())
        self.assertEqual(self.snapshot()["integrity"], "ok")
        for name in ["runtime", "runtime-start", "runtime-stop", "runtime-status", "serve"]:
            subprocess.run(["bash", "-n", self.install / f"{name}.sh"], check=True)
        self.assertEqual((self.install / "env").stat().st_mode & 0o777, 0o600)

    def test_explicit_old_controller_upgrade_preserves_binary_launchers_and_profile(self):
        binary = self.legacy("1.19.3")
        original = binary.read_bytes()
        sentinels = {}
        for name in ["setup.sh", "start.sh", "stop.sh", "status.sh", "env"]:
            path = self.install / name
            path.write_text(f"# original {name}\n")
            sentinels[path] = path.read_bytes()
        self.run_cli("upgrade-control")
        self.assertTrue((self.install / "runtime.sh").is_file())
        self.assertEqual(binary.read_bytes(), original)
        for path, content in sentinels.items():
            self.assertEqual(path.read_bytes(), content)
        self.assertFalse((self.install / "active").exists())
        self.assertFalse((self.root / "installer-calls").exists())
        self.assert_legacy_data()

    def test_old_controller_upgrade_prepares_only_supervisor_tools_when_missing(self):
        self.legacy("1.19.3")
        self.stub("apt-get", '#!/bin/bash\nprintf "%s\\n" "$*" >>"$SANDBOX/control-apt-calls"\n')
        self.run_cli("upgrade-control", env={"FIXTURE_MISSING_CONTROL_TOOLS": "1"})
        calls = (self.root / "control-apt-calls").read_text()
        self.assertIn("update -qq", calls)
        self.assertIn("install -y -qq --no-install-recommends nodejs util-linux iproute2", calls)
        self.assertNotIn("npm", calls)
        self.assertTrue((self.install / "runtime.sh").exists())
        self.assertFalse((self.root / "installer-calls").exists())
        self.assert_legacy_data()

    def test_upgraded_legacy_runtime_starts_with_correlated_owner_and_original_profile(self):
        binary = self.legacy("1.19.3")
        binary.write_text('#!/bin/bash\nif [[ "$1" == --version ]]; then printf "1.19.3\\n"; exit; fi\n'
                          'printf "%s\\n" "$HOME" "$@" >"$SANDBOX/legacy-served"\n'
                          'trap "exit 0" TERM INT HUP\nwhile :; do sleep 0.05; done\n')
        original = binary.read_bytes()
        self.run_cli("upgrade-control")
        result = self.run_cli("start", "--expected-channel", "v1", "--request-id", "legacy-upgraded", "--json", "--detach")
        receipt = json.loads(result.stdout)
        self.assertEqual(receipt["result"], "started")
        self.assertEqual(receipt["owner"]["requestId"], "legacy-upgraded")
        self.assertEqual(receipt["owner"]["profile"], "legacy-v1")
        self.assertEqual(self.snapshot()["owner"], receipt["owner"])
        self.assertEqual(self.wait_file("legacy-served").read_text().splitlines()[0], str(self.guest))
        self.run_cli("stop")
        self.assertEqual(self.snapshot()["running"], "stopped")
        self.assertEqual(binary.read_bytes(), original)
        self.assert_legacy_data()

    def test_failed_upgrade_dependencies_preserve_old_install_without_publishing_controller(self):
        self.legacy("1.19.3")
        self.run_cli("upgrade-control", check=False, env={"FIXTURE_MISSING_CONTROL_TOOLS": "1"})
        self.assertFalse((self.install / "runtime.sh").exists())
        self.assertFalse((self.root / "installer-calls").exists())
        self.assert_legacy_data()

    def test_after_upgrade_failed_discovery_or_missing_binary_never_becomes_missing(self):
        binary = self.legacy("1.19.3")
        self.run_cli("upgrade-control")
        failed = self.snapshot(FAIL_DISCOVERY="1")
        self.assertTrue(failed["installed"])
        self.assertEqual(failed["source"], "unknown")
        self.assertEqual(failed["integrity"], "probe-failed")
        self.assertIsNone(failed["channel"])
        binary.unlink()
        incomplete = self.snapshot()
        self.assertTrue(incomplete["installed"])
        self.assertEqual(incomplete["integrity"], "incomplete")
        self.assertIsNone(incomplete["channel"])
        rejected = self.run_cli("install", "--channel", "v1", check=False)
        self.assertNotEqual(rejected.returncode, 0)
        self.assertFalse((self.root / "installer-calls").exists())
        self.assert_legacy_data()

    def test_controller_only_wrappers_do_not_invent_an_existing_environment(self):
        self.run_cli("upgrade-control")
        snapshot = self.snapshot()
        self.assertFalse(snapshot["installed"])
        self.assertEqual(snapshot["source"], "missing")
        self.run_cli("install", "--channel", "v1")
        self.assertEqual(self.snapshot()["integrity"], "ok")

    def test_stop_request_scope_rejects_delayed_command_for_replaced_owner(self):
        self.run_cli("install", "--channel", "v1")
        self.run_cli("start", "--request-id", "old-stop-target", "--json", "--detach")
        self.run_cli("stop", "--expected-request-id", "old-stop-target")
        self.run_cli("start", "--request-id", "new-stop-target", "--json", "--detach")
        original = self.snapshot()["owner"]
        rejected = self.run_cli("stop", "--expected-request-id", "old-stop-target", check=False)
        self.assertNotEqual(rejected.returncode, 0)
        self.assertEqual(self.snapshot()["owner"], original)
        self.run_cli("stop", "--expected-request-id", "new-stop-target")
        self.assertEqual(self.snapshot()["running"], "stopped")

    def test_controller_refresh_preserves_old_runtime_and_supports_both_status_protocols(self):
        binary = self.legacy("1.19.3")
        original = binary.read_bytes()
        (self.install / "setup.sh").write_text("# legacy controller without JSON status\n")
        for name in ["start", "stop", "status"]:
            (self.install / f"{name}.sh").write_text(f"# old {name} stays intact\n")
        (self.install / "env").write_text("# keep auth and proxy settings\n")
        self.run_cli("refresh-runtime")
        self.assertEqual((self.install / "setup.sh").read_text(), "# legacy controller without JSON status\n")
        for name in ["start", "stop", "status"]:
            self.assertEqual((self.install / f"{name}.sh").read_text(), f"# old {name} stays intact\n")
        self.assertIn('start "$@"', (self.install / "runtime-start.sh").read_text())
        self.assertEqual(self.run_cli("status").stdout.strip(), "stopped")
        snapshot = json.loads(self.run_cli("status", "--json").stdout)
        self.assertEqual(snapshot["version"], "1.19.3")
        self.assertEqual(snapshot["source"], "legacy")
        self.assertEqual(snapshot["channel"], "v1")
        self.assertEqual(binary.read_bytes(), original)
        self.assertEqual((self.install / "env").read_text(), "# keep auth and proxy settings\n")
        self.assertFalse((self.root / "installer-calls").exists())
        self.assertFalse((self.root / "guest-tools-checked").exists())
        self.assert_legacy_data()
        for name in ["runtime", "runtime-start", "runtime-stop", "runtime-status", "serve"]:
            subprocess.run(["bash", "-n", self.install / f"{name}.sh"], check=True)
        self.assertEqual((self.install / "env").stat().st_mode & 0o777, 0o600)

    def test_fresh_install_v2(self):
        self.run_cli("install", "--channel", "v2")
        self.assertEqual(self.metadata()["channel"], "v2")
        self.assertIn("https://opencode.ai/v2/install", (self.root / "installer-calls").read_text())
        self.assertFalse((self.root / "npm-was-invoked").exists())

    def test_official_installer_is_shared_by_both_install_and_update_without_npm(self):
        self.run_cli("install", "--channel", "v1")
        self.run_cli("update", "--expected-channel", "v1", env={"CANDIDATE_VERSION": "1.20.0"})
        self.run_cli("upgrade-v2", "--expected-channel", "v1", "--yes")
        self.run_cli("update", "--expected-channel", "v2", env={"CANDIDATE_VERSION": "2.2.7"})
        urls = (self.root / "installer-calls").read_text().splitlines()
        self.assertEqual(urls, [
            "https://opencode.ai/install",
            "https://opencode.ai/install",
            "https://opencode.ai/v2/install",
            "https://opencode.ai/v2/install",
        ])
        self.assertFalse((self.root / "npm-was-invoked").exists())
        homes = (self.root / "installer-homes").read_text().splitlines()
        self.assertEqual(len(homes), 4)
        for home in homes:
            self.assertEqual(home, str(self.guest))
        self.assertEqual(self.snapshot()["version"], "2.2.7")
        self.assertEqual(self.metadata()["profile"], "legacy-v2")

    def test_stdin_entrypoint_help_and_missing_choice(self):
        for arguments, expected in [(["help"], 0), (["install"], 2)]:
            result = subprocess.run(["/bin/bash", "-s", "--", *arguments],
                                    input=SCRIPT.read_text(), env=self.env,
                                    text=True, capture_output=True, timeout=5, start_new_session=True)
            self.assertEqual(result.returncode, expected, result.stderr)

    def test_stdin_install_preserves_selected_channel_in_bootstrap(self):
        # The downloaded fixture records positional arguments instead of installing anything.
        bootstrap = self.root / "bootstrap.sh"
        bootstrap.write_text('#!/bin/bash\nprintf "%s\\n" "$@" >"$SANDBOX/bootstrap-args"\n')
        checksum = hashlib.sha256(bootstrap.read_bytes()).hexdigest()
        self.stub("curl", f'''#!/bin/bash
if [[ "$*" == *sha256* ]]; then printf '%s  opencode-local-runtime.sh\\n' {checksum}; exit; fi
while [[ "$1" != -o ]]; do shift; done
cp "$SANDBOX/bootstrap.sh" "$2"
''')
        result = subprocess.run(["/bin/bash", "-s", "--", "install", "--channel", "v2"],
                                input=SCRIPT.read_text(), env=self.env,
                                text=True, capture_output=True, timeout=5, start_new_session=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.root / "bootstrap-args").read_text().splitlines(),
                         ["install", "--channel", "v2"])

    def test_choice_required_without_tty(self):
        result = self.run_cli("install", check=False)
        self.assertEqual(result.returncode, 2)
        self.assertFalse((self.root / "installer-calls").exists())

    def test_same_major_update_retains_previous(self):
        self.run_cli("install", "--channel", "v1")
        before = self.active()
        self.run_cli("update", env={"CANDIDATE_VERSION": "1.20.0"})
        self.assertEqual(self.metadata()["version"], "1.20.0")
        self.assertNotEqual(self.active(), before)
        self.assertEqual(self.metadata()["profile"], "legacy-v1")
        self.assertFalse((self.install / "previous").exists())
        self.assertFalse((self.install / "active").exists())
        self.assertFalse((self.install / "releases").exists())

    def test_update_rejects_channel_flag(self):
        self.assertEqual(self.run_cli("update", "--channel", "v2", check=False).returncode, 2)

    def test_expected_channel_argument_validation(self):
        for command in ["update", "start", "upgrade-v2"]:
            for arguments in [("--expected-channel",), ("--expected-channel", ""),
                              ("--expected-channel", "v3"), ("--expected-channel", "--yes"),
                              ("--expected-channel", "v1", "--expected-channel", "v2")]:
                with self.subTest(command=command, arguments=arguments):
                    self.assertEqual(self.run_cli(command, *arguments, check=False).returncode, 2)
        for command in ["install", "switch", "stop", "status", "doctor", "refresh-runtime", "uninstall"]:
            with self.subTest(command=command):
                self.assertEqual(self.run_cli(command, "--expected-channel", "v1", check=False).returncode, 2)
        self.assertFalse((self.root / "installer-calls").exists())
        self.assertFalse((self.root / "serve-observed").exists())

    def test_stale_android_status_after_switch_rejects_update_and_start_without_effects(self):
        self.run_cli("install", "--channel", "v1")
        observed = self.snapshot()["channel"]
        self.run_cli("upgrade-v2", "--expected-channel", "v1", "--yes")
        active = self.active()
        calls = (self.root / "installer-calls").read_bytes()
        (self.root / "guest-tools-checked").unlink()
        with (self.install / "env").open("a") as stream:
            stream.write('\ntouch "$SANDBOX/env-sourced"\n')
        for command in ["update", "start"]:
            result = self.run_cli(command, "--expected-channel", observed, check=False)
            self.assertEqual(result.returncode, 1, result.stderr)
            self.assertIn("Expected channel v1, but installed channel is v2", result.stderr)
            self.assertEqual(self.active(), active)
            self.assertEqual((self.root / "installer-calls").read_bytes(), calls)
            self.assertFalse((self.root / "guest-tools-checked").exists())
            self.assertFalse((self.root / "env-sourced").exists())
            self.assertFalse((self.root / "serve-observed").exists())
            self.assertFalse((self.install / "owner").exists())

    def test_expected_channel_mismatch_does_not_stop_owned_new_major(self):
        self.run_cli("install", "--channel", "v1")
        observed = self.snapshot()["channel"]
        self.run_cli("upgrade-v2", "--expected-channel", "v1", "--yes")
        process = self.popen("start", "--expected-channel", "v2", "--hostname", "127.0.0.1")
        self.wait_file("serve-observed")
        self.wait_started()
        owner = (self.install / "owner").read_bytes()
        active = self.active()
        npm_calls = (self.root / "installer-calls").read_bytes()
        for command in ["update", "start"]:
            self.assertEqual(self.run_cli(command, "--expected-channel", observed, check=False).returncode, 1)
            self.assertEqual((self.install / "owner").read_bytes(), owner)
            self.assertEqual(self.active(), active)
            self.assertEqual((self.root / "installer-calls").read_bytes(), npm_calls)
            self.assertEqual(self.snapshot()["running"], "owned")
            self.assertIsNone(process.poll())
        self.run_cli("stop")
        process.communicate(timeout=10)

    def test_expected_channel_update_and_start_detect_under_real_lifecycle_lock(self):
        self.run_cli("install", "--channel", "v2")
        self.run_cli("update", "--expected-channel", "v2", env={"VERIFY_DETECTION_LOCK": "1"})
        self.assertTrue((self.root / "detection-locked").exists())
        (self.root / "detection-locked").unlink()
        process = self.popen("start", "--expected-channel", "v2", env={"VERIFY_DETECTION_LOCK": "1"})
        self.wait_file("serve-observed")
        self.wait_started()
        self.assertTrue((self.root / "detection-locked").exists())
        self.assertFalse((self.root / "detection-unlocked").exists())
        self.run_cli("stop")
        process.communicate(timeout=10)

    def test_expected_channel_accepts_legacy_and_rejects_unknown_or_mismatched_integrity(self):
        self.legacy()
        self.run_cli("update", "--expected-channel", "v1")
        self.assertEqual(self.metadata()["profile"], "legacy-v1")
        self.assert_legacy_data()
        npm_calls = (self.root / "installer-calls").read_bytes()
        binary = Path(self.metadata()["executable"])
        for version in ["2.2.5", "custom nightly"]:
            binary.write_text(f'#!/bin/bash\nprintf "%s\\n" {shlex.quote(version)}\n')
            for command in ["update", "start"]:
                self.assertEqual(self.run_cli(command, "--expected-channel", "v1", check=False).returncode, 1)
            self.assertEqual((self.root / "installer-calls").read_bytes(), npm_calls)
            self.assertFalse((self.root / "serve-observed").exists())
            self.assert_legacy_data()

    def test_companion_checksum_matches_script_and_existing_basename_convention(self):
        digest = hashlib.sha256(SCRIPT.read_bytes()).hexdigest()
        self.assertEqual(SCRIPT.with_suffix(".sha256").read_text(), f"{digest}  {SCRIPT.name}\n")

    def test_explicit_upgrade_keeps_legacy_profile_and_rejects_return_to_v1(self):
        self.legacy()
        self.run_cli("upgrade-v2", "--expected-channel", "v1", "--yes")
        self.assertEqual(self.metadata()["channel"], "v2")
        self.assertEqual(self.metadata()["profile"], "legacy-v2")
        self.assertFalse((self.install / "previous").exists())
        self.assert_legacy_data()
        owner = self.start_ack("upgraded-legacy", "v2")["owner"]
        self.assertEqual(owner["profile"], "legacy-v2")
        self.assertEqual(self.snapshot()["owner"], owner)
        active = self.active()
        calls = (self.root / "installer-calls").read_bytes()
        for args in [("switch", "--channel", "v1", "--yes"),
                     ("install", "--channel", "v1"),
                     ("upgrade-v2", "--expected-channel", "v1", "--yes")]:
            self.assertNotEqual(self.run_cli(*args, check=False).returncode, 0)
            self.assertEqual(self.active(), active)
            self.assertEqual((self.root / "installer-calls").read_bytes(), calls)
            self.assertEqual(self.snapshot()["owner"], owner)
            self.assert_legacy_data()
        self.run_cli("stop")

    def test_switch_cancel_leaves_everything_untouched(self):
        self.legacy()
        result = self.run_cli("upgrade-v2", "--expected-channel", "v1", check=False)
        self.assertEqual(result.returncode, 3)
        self.assertFalse((self.install / "active").exists())
        self.assertFalse((self.root / "installer-calls").exists())
        self.assert_legacy_data()

    def test_install_adopts_legacy_without_installing(self):
        binary = self.legacy()
        before = binary.read_bytes()
        self.run_cli("install", "--channel", "v1")
        self.assertEqual(self.metadata()["executable"], str(binary))
        self.assertEqual(self.snapshot()["profileIsolated"], False)
        self.assertNotEqual(binary.read_bytes(), before)
        self.assertIn("https://opencode.ai/install", (self.root / "installer-calls").read_text())
        self.assert_legacy_data()

    def test_install_different_major_requires_switch(self):
        self.legacy()
        self.assertEqual(self.run_cli("install", "--channel", "v2", check=False).returncode, 1)
        self.assertFalse((self.install / "active").exists())
        self.assert_legacy_data()

    def test_unhealthy_existing_rootfs_is_never_reinstalled(self):
        self.legacy()
        self.stub("uname", '#!/bin/bash\necho aarch64\n')
        self.stub("df", '#!/bin/bash\nprintf "Filesystem Blocks Used Available Capacity Mount\\nfixture 1000000 0 1000000 0%% /\\n"\n')
        self.stub("dpkg", '#!/bin/bash\nexit 0\n')
        self.assertEqual(self.run_cli("install", "--channel", "v1", check=False,
                                      env={"PREPARE_REAL": "1", "BROKEN_ROOTFS": "1"}).returncode, 1)
        self.assertTrue((self.root / "rootfs").exists())
        self.assertFalse((self.root / "installer-calls").exists())
        self.assert_legacy_data()

    def test_unknown_legacy_version_blocks_all_replacements(self):
        self.legacy("nightly custom build")
        status = self.snapshot()
        self.assertEqual(status["source"], "unknown")
        self.assertIsNone(status["channel"])
        for args in [("update",), ("upgrade-v2", "--expected-channel", "v1", "--yes"),
                     ("install", "--channel", "v1")]:
            self.assertEqual(self.run_cli(*args, check=False).returncode, 1)
        self.assertFalse((self.root / "installer-calls").exists())
        self.assert_legacy_data()

    def test_package_install_failure_rolls_back(self):
        self.run_cli("install", "--channel", "v1")
        before = self.active()
        self.assertEqual(self.run_cli("update", env={"INSTALLER_FAIL": "7"}, check=False).returncode, 1)
        self.assertEqual(self.active(), before)
        self.assertEqual(self.snapshot()["version"], "1.19.6")

    def test_wrong_major_and_unrecognized_candidate_roll_back(self):
        binary = self.legacy("1.19.5")
        for version in ["2.2.5", "1.20.0-beta.1", "1.19.7\n2.2.5", "99.1.0"]:
            with self.subTest(version=version):
                result = self.run_cli("update", env={"CANDIDATE_VERSION": version}, check=False)
                self.assertEqual(result.returncode, 1)
                self.assertFalse((self.install / "previous").exists())
                binary.write_text('#!/bin/bash\necho 1.19.5\n')
                binary.chmod(0o700)

    def test_switch_validation_failure_keeps_legacy(self):
        self.legacy()
        self.assertEqual(self.run_cli("upgrade-v2", "--expected-channel", "v1", "--yes",
                                      env={"CANDIDATE_VERSION": "1.19.5"}, check=False).returncode, 1)
        self.assertFalse((self.install / "active").exists())
        self.assert_legacy_data()

    def test_atomic_publication_failure_keeps_active(self):
        self.run_cli("install", "--channel", "v1")
        before = self.active()
        self.assertFalse((self.install / "active").exists())
        self.run_cli("update", env={"CANDIDATE_VERSION": "1.20.0"})
        self.assertNotEqual(self.active(), before)
        self.assertFalse((self.install / "active").exists())

    def test_wrapper_failure_does_not_publish_candidate(self):
        self.run_cli("install", "--channel", "v1")
        before = self.active()
        self.stub("mv", '#!/bin/bash\n[[ "${*: -1}" != "$HOME/opencode-local/runtime-start.sh" ]] || exit 6\nexec /usr/bin/mv "$@"\n')
        self.assertEqual(self.run_cli("update", check=False).returncode, 1)
        self.assertEqual(self.active(), before)

    def test_detect_metadata_binary_mismatch(self):
        self.run_cli("install", "--channel", "v1")
        Path(self.metadata()["executable"]).write_text('#!/bin/bash\necho 2.2.5\n')
        self.assertEqual(self.snapshot()["channel"], "v2")
        self.assertEqual(self.run_cli("update", "--expected-channel", "v1", check=False).returncode, 1)

    def test_legacy_update_preserves_original_binary_and_profile(self):
        binary = self.legacy()
        before = binary.read_bytes()
        self.run_cli("update")
        self.assertEqual(self.metadata()["profile"], "legacy-v1")
        self.assertNotEqual(binary.read_bytes(), before)
        self.assert_legacy_data()

    def test_unknown_listener_blocks_start_stop_and_publication(self):
        self.run_cli("install", "--channel", "v1")
        before = self.active()
        self.assertEqual(self.snapshot(CONFLICT="1")["running"], "unknown")
        for args in [("start",), ("stop",)]:
            self.assertEqual(self.run_cli(*args, env={"CONFLICT": "1"}, check=False).returncode, 1)
        self.run_cli("update", env={"CONFLICT": "1", "CANDIDATE_VERSION": "1.20.0"})
        self.assertNotEqual(self.active(), before)

    def test_unreadable_listener_inventory_fails_closed(self):
        self.legacy()
        self.assertEqual(self.snapshot(SS_FAIL="1", NODE_PROBE_RESULT="unknown")["running"], "unknown")
        self.assertEqual(self.run_cli("stop", env={"SS_FAIL": "1", "NODE_PROBE_RESULT": "unknown"}, check=False).returncode, 1)
        self.assertEqual(self.snapshot(SS_WARNING="1", NODE_PROBE_RESULT="unknown")["running"], "unknown")

    def test_android_listener_probe_fallback_uses_stubbed_exclusive_bind(self):
        self.legacy()
        self.assertEqual(self.snapshot(SS_FAIL="1")["running"], "stopped")
        self.assertEqual(self.snapshot(SS_WARNING="1")["running"], "stopped")

    def test_listener_fallback_program_with_socket_api_mock(self):
        node = shutil.which("node", path="/usr/bin:/bin")
        if node is None:
            self.skipTest("Node is unavailable for the socket-free probe-program fixture")
        program = SCRIPT.read_text().split("node --eval '\n", 1)[1].split("' 2>/dev/null", 1)[0]
        harness = r'''
const vm = require("node:vm");
const source = require("node:fs").readFileSync(0, "utf8");
for (const scenario of ["free", "ipv4-only", "busy", "denied", "ipv4-busy"]) {
    const calls = [], output = [], done = {};
    const net = {createServer() {
        let failure;
        return {
            once(event, callback) { if (event !== "error") throw Error(event); failure = callback; },
            close(callback) { callback(); },
            listen(options, callback) {
                calls.push(options);
                const code = scenario.startsWith("ipv4") && options.host === "::" ? "EAFNOSUPPORT"
                    : scenario.endsWith("busy") ? "EADDRINUSE" : scenario === "denied" ? "EACCES" : null;
                if (code) failure({code}); else callback();
            },
        };
    }};
    try {
        vm.runInNewContext(source, {
            require(name) { if (name !== "node:net") throw Error(name); return net; },
            process: {env: {PORT:"4096"}, exit(code) { if (code !== 0) throw Error(code); throw done; }},
            console: {log(value) { output.push(value); }},
            setTimeout() { return {unref() {}}; },
        });
    } catch (error) { if (error !== done) throw error; }
    console.log(JSON.stringify({scenario, output, calls}));
}
'''
        result = subprocess.run([node, "--eval", harness], input=program, text=True,
                                capture_output=True, timeout=5)
        self.assertEqual(result.returncode, 0, result.stderr)
        cases = [json.loads(line) for line in result.stdout.splitlines()]
        self.assertEqual([case["output"] for case in cases],
                         [["stopped"], ["stopped"], ["unknown"], ["unknown"], ["unknown"]])
        self.assertEqual([call["host"] for call in cases[1]["calls"]], ["::", "0.0.0.0"])
        for case in cases:
            for call in case["calls"]:
                self.assertEqual(call["port"], 4096)
                self.assertTrue(call["exclusive"])
                self.assertFalse(call["ipv6Only"])

    def test_legacy_version_probe_does_not_initialize_user_home(self):
        binary = self.legacy()
        binary.write_text('#!/bin/bash\ntouch "$HOME/PROBE_SEEN"\necho 1.19.5\n')
        self.assertEqual(self.snapshot()["channel"], "v1")
        self.assertFalse((self.guest / "PROBE_SEEN").exists())
        self.assertFalse((self.home / "PROBE_SEEN").exists())
        self.assert_legacy_data()

    def test_concurrent_mutation_rejected_and_busy_snapshot(self):
        self.run_cli("install", "--channel", "v1")
        pending = self.popen("update", env={"INSTALLER_HOLD": "1"})
        self.wait_file("installer-entered")
        self.assertTrue(self.snapshot()["busy"])
        self.assertEqual(self.run_cli("update", check=False).returncode, 4)
        self.assertEqual(self.run_cli("start", check=False).returncode, 4)
        (self.root / "installer-release").touch()
        output = pending.communicate(timeout=10)
        self.assertEqual(pending.returncode, 0, output)
        self.assertFalse(self.snapshot()["busy"])

    def test_cancelled_staging_keeps_active_and_releases_lock(self):
        self.run_cli("install", "--channel", "v1")
        before = self.active()
        pending = self.popen("update", env={"INSTALLER_HOLD": "1"})
        self.wait_file("installer-entered")
        # Terminate this fixture's isolated command group, never a name-selected process.
        os.killpg(pending.pid, signal.SIGTERM)
        pending.communicate(timeout=10)
        self.assertEqual(self.active(), before)
        self.assertFalse(self.snapshot()["busy"])

    def test_secure_bind_requires_password(self):
        self.run_cli("install", "--channel", "v2")
        self.assertEqual(self.run_cli("start", "--hostname", "0.0.0.0", check=False).returncode, 1)
        self.assertFalse((self.install / "owner").exists())

    def test_owned_start_stop_and_quoted_secret_proxy_profile(self):
        self.run_cli("install", "--channel", "v2")
        secret = 'p"ass;$(touch SHOULD_NOT_EXIST)'
        proxy = 'http://name:p"ass@example.invalid:8080'
        process = self.popen("start", "--hostname", "0.0.0.0", "--server-password", secret,
                             "--proxy", proxy, "--no-proxy", "localhost,127.0.0.1")
        observed = self.wait_file("serve-observed").read_text().splitlines()
        self.wait_started()
        self.assertEqual(observed[0], str(self.guest))
        self.assertEqual(observed[2:5], [secret, proxy, "localhost,127.0.0.1"])
        self.assertFalse((self.guest / "SHOULD_NOT_EXIST").exists())
        self.assertEqual(self.snapshot()["running"], "owned")
        self.assertFalse(self.snapshot()["busy"])
        snapshot = self.run_cli("doctor", "--json").stdout
        self.assertNotIn(secret, snapshot)
        self.assertNotIn(proxy, snapshot)
        self.run_cli("stop")
        process.communicate(timeout=10)
        self.assertEqual(self.snapshot()["running"], "stopped")

    def test_update_stops_only_owned_runtime_after_validation(self):
        self.run_cli("install", "--channel", "v1")
        process = self.popen("start")
        self.wait_file("serve-observed")
        self.wait_started()
        before = self.active()
        self.run_cli("update", env={"INSTALLER_FAIL": "7"}, check=False)
        self.assertEqual(self.active(), before)
        self.assertEqual(self.snapshot()["running"], "owned")
        self.run_cli("update", env={"CANDIDATE_VERSION": "1.20.0"})
        self.assertIsNone(process.poll(), "Installer must not terminate existing server")
        self.assertEqual(self.metadata()["version"], "1.20.0")
        self.run_cli("stop")
        process.communicate(timeout=10)

    def test_foreground_cancellation_stops_its_owned_launch(self):
        self.run_cli("install", "--channel", "v2")
        process = self.popen("start")
        self.wait_file("serve-observed")
        self.assertEqual(self.snapshot()["running"], "owned")
        process.terminate()
        process.communicate(timeout=10)
        self.assertEqual(process.returncode, 143)
        self.assertEqual(self.snapshot()["running"], "stopped")

    def start_ack(self, request, channel="v1", **options):
        return json.loads(self.run_cli("start", "--expected-channel", channel, "--request-id", request,
                                      "--json", "--detach", *options.get("arguments", ())).stdout)

    def test_start_acknowledgement_and_status_correlate_exact_owned_request(self):
        self.run_cli("install", "--channel", "v1")
        acknowledgement = self.start_ack("android-request-1")
        self.assertEqual(acknowledgement["result"], "started")
        self.assertEqual(acknowledgement["requestId"], "android-request-1")
        self.assertEqual(acknowledgement["owner"]["phase"], "running")
        self.wait_file("serve-observed")
        snapshot = self.snapshot()
        self.assertEqual(snapshot["owner"], acknowledgement["owner"])
        self.assertEqual(snapshot["owner"]["channel"], "v1")
        self.assertEqual(snapshot["owner"]["profile"], "legacy-v1")
        self.assertFalse(snapshot["busy"])
        attempt = self.install / "attempts/android-request-1"
        self.assertFalse((attempt / "env").exists())
        self.assertEqual((attempt / "state").read_text(), "running\n")
        self.run_cli("stop")
        self.assertEqual((attempt / "state").read_text(), "revoked\n")
        self.assertIsNone(self.snapshot()["owner"])
        reused = self.run_cli("start", "--request-id", "android-request-1", "--json", "--detach", check=False)
        self.assertEqual(reused.returncode, 1)
        self.assertEqual(json.loads(reused.stdout)["owner"], None)
        self.assertEqual((attempt / "state").read_text(), "revoked\n")

    def test_request_id_validation_and_scopes(self):
        for request in ["../escape", ".", "a/b", "-first", "_first", "two words", "line\nbreak", "a" * 65]:
            with self.subTest(request=request):
                self.assertEqual(self.run_cli("start", "--request-id", request, check=False).returncode, 2)
        for arguments in [("--request-id",), ("--request-id", ""),
                          ("--request-id", "same", "--request-id", "same"), ("--detach",)]:
            self.assertEqual(self.run_cli("start", *arguments, check=False).returncode, 2)
        for command in ["install", "update", "switch", "status", "doctor", "stop"]:
            for arguments in [("--request-id", "request"), ("--detach",)]:
                self.assertEqual(self.run_cli(command, *arguments, check=False).returncode, 2)
        self.assertFalse((self.install / "attempts").exists())

    def test_timed_out_delayed_guest_is_revoked_before_retry_and_cannot_read_retry_credentials(self):
        self.run_cli("install", "--channel", "v2")
        first = self.popen("start", "--expected-channel", "v2", "--request-id", "delayed-A", "--json", "--detach",
                           "--server-password", "secret-A", env={"HOLD_LAUNCH": "A", "FIXTURE_REGISTRATION_POLLS": "6"})
        self.wait_file("launch-held-A")
        try:
            stdout, stderr = first.communicate(timeout=6)
            self.assertEqual(first.returncode, 1, stderr)
            result = json.loads(stdout)
            self.assertEqual((result["result"], result["requestId"], result["owner"]), ("revoked", "delayed-A", None))
            attempt = self.install / "attempts/delayed-A"
            self.assertEqual((attempt / "state").read_text(), "revoked\n")
            self.assertFalse((attempt / "env").exists())
            self.assertFalse((attempt / "owner").exists())
            self.assertFalse((self.install / "owner").exists())
            self.assertFalse(self.snapshot()["busy"])
            self.assertFalse((self.guest / ".oc-remote/profiles/v2").exists())
            acknowledgement = self.start_ack("retry-B", "v2", arguments=("--server-password", "secret-B"))
            self.wait_file("serve-observed")
            owner = acknowledgement["owner"]
            self.assertEqual(owner["requestId"], "retry-B")
            (self.root / "launch-release-A").touch()
            self.wait_file("launch-returned-A")
            self.assertEqual(self.snapshot()["owner"], owner)
            self.assertEqual((attempt / "state").read_text(), "revoked\n")
            self.assertFalse((attempt / "owner").exists())
            self.assertEqual((self.root / "serve-observed").read_text().splitlines()[2], "secret-B")
            starts = (self.root / "serve-starts").read_text().splitlines()
            self.assertEqual(len(starts), 1)
            self.assertTrue(starts[0].endswith("|secret-B"))
            self.run_cli("stop")
            self.assertIsNone(self.snapshot()["owner"])
        finally:
            (self.root / "launch-release-A").touch()

    def test_cancelled_delayed_registration_has_terminal_state_and_cannot_start_on_resume(self):
        self.run_cli("install", "--channel", "v1")
        process = self.popen("start", "--request-id", "cancelled", "--json", env={"HOLD_LAUNCH": "cancel"})
        self.wait_file("launch-held-cancel")
        try:
            process.terminate()
            stdout, stderr = process.communicate(timeout=6)
            self.assertEqual(process.returncode, 143, stderr)
            self.assertEqual(json.loads(stdout)["result"], "revoked")
            self.assertFalse(self.snapshot()["busy"])
            (self.root / "launch-release-cancel").touch()
            self.wait_file("launch-returned-cancel")
            self.assertEqual((self.install / "attempts/cancelled/state").read_text(), "revoked\n")
            self.assertFalse((self.install / "owner").exists())
            self.assertFalse((self.root / "serve-observed").exists())
        finally:
            (self.root / "launch-release-cancel").touch()

    def test_delayed_registration_refuses_owner_collision_without_overwriting_slot(self):
        self.run_cli("install", "--channel", "v1")
        process = self.popen("start", "--request-id", "collision", "--json", "--detach", env={"HOLD_LAUNCH": "collision"})
        self.wait_file("launch-held-collision")
        foreign = b"foreign-owner-sentinel\n"
        try:
            (self.install / "owner").write_bytes(foreign)
            (self.root / "launch-release-collision").touch()
            stdout, stderr = process.communicate(timeout=6)
            self.assertEqual(process.returncode, 1, stderr)
            self.assertEqual(json.loads(stdout)["result"], "failed")
            self.assertEqual((self.install / "owner").read_bytes(), foreign)
            self.assertFalse((self.install / "attempts/collision/owner").exists())
            self.assertFalse((self.root / "serve-observed").exists())
            self.assertFalse((self.guest / ".oc-remote/profiles/v1").exists())
        finally:
            (self.root / "launch-release-collision").touch()
            (self.install / "owner").unlink(missing_ok=True)

    def test_timeout_during_gated_registration_holds_lifecycle_until_exact_attempt_is_stopped(self):
        self.run_cli("install", "--channel", "v1")
        self.stub("mkdir", """#!/bin/bash
        if [[ "$HOLD_PROFILE_SETUP" == 1 && "$*" == *"/guest/root"* ]]; then
            touch "$SANDBOX/registration-gate-held"
            while [[ ! -f "$SANDBOX/registration-gate-release" ]]; do sleep 0.02; done
        fi
        exec /usr/bin/mkdir "$@"
        """)
        process = self.popen("start", "--request-id", "gated", "--json", "--detach",
                             env={"HOLD_PROFILE_SETUP": "1", "FIXTURE_REGISTRATION_POLLS": "4"})
        self.wait_file("registration-gate-held")
        try:
            time.sleep(.8)
            self.assertIsNone(process.poll(), "timeout must not release lock before terminal revocation")
            self.assertTrue(self.snapshot()["busy"])
            self.assertEqual(self.run_cli("start", "--request-id", "blocked-retry", check=False).returncode, 4)
            (self.root / "registration-gate-release").touch()
            stdout, stderr = process.communicate(timeout=8)
            self.assertEqual(process.returncode, 1, stderr)
            self.assertEqual(json.loads(stdout)["result"], "revoked")
            attempt = self.install / "attempts/gated"
            self.assertEqual((attempt / "state").read_text(), "revoked\n")
            self.assertFalse((attempt / "acknowledged").exists())
            self.assertFalse((attempt / "env").exists())
            self.assertIsNone(self.snapshot()["owner"])
            self.assertFalse(self.snapshot()["busy"])
        finally:
            (self.root / "registration-gate-release").touch()

    def test_parent_killed_before_delayed_guest_cannot_create_unacknowledged_orphan(self):
        self.run_cli("install", "--channel", "v1")
        process = self.popen("start", "--request-id", "killed-parent", "--json", "--detach",
                             env={"HOLD_LAUNCH": "killed"})
        self.wait_file("launch-held-killed")
        try:
            process.kill()
            process.communicate(timeout=5)
            # Inherited flock fails closed while the blocked guest has not returned.
            self.assertEqual(self.run_cli("start", "--request-id", "retry-too-early", check=False).returncode, 4)
            (self.root / "launch-release-killed").touch()
            self.wait_file("launch-returned-killed")
            self.assertEqual((self.install / "attempts/killed-parent/state").read_text(), "failed\n")
            self.assertFalse((self.root / "serve-observed").exists())
            self.assertIsNone(self.snapshot()["owner"])
            self.assertFalse(self.snapshot()["busy"])
            self.start_ack("retry-after-dead-parent")
            self.run_cli("stop")
        finally:
            (self.root / "launch-release-killed").touch()

    def test_signal_at_ack_publication_revokes_before_result_and_never_strands_server(self):
        self.run_cli("install", "--channel", "v1")
        self.stub("mv", '''#!/bin/bash
exec_target="${*: -1}"
/usr/bin/mv "$@" || exit
if [[ "$exec_target" == *"/acknowledged" ]]; then
    touch "$SANDBOX/ack-publication-held"
    while [[ ! -f "$SANDBOX/ack-publication-release" ]]; do sleep 0.02; done
fi
''')
        process = self.popen("start", "--request-id", "ack-cancel", "--json", "--detach")
        self.wait_file("ack-publication-held")
        try:
            process.terminate()
            (self.root / "ack-publication-release").touch()
            stdout, stderr = process.communicate(timeout=8)
            self.assertEqual(process.returncode, 143, stderr)
            self.assertEqual(json.loads(stdout)["result"], "revoked")
            self.assertEqual((self.install / "attempts/ack-cancel/state").read_text(), "revoked\n")
            self.assertIsNone(self.snapshot()["owner"])
        finally:
            (self.root / "ack-publication-release").touch()

    def test_foreground_cancellation_can_revoke_own_attempt_during_package_staging(self):
        self.run_cli("install", "--channel", "v1")
        server = self.popen("start", "--request-id", "cancel-during-update")
        self.wait_file("serve-observed")
        self.wait_started()
        update = self.popen("update", env={"INSTALLER_HOLD": "1", "CANDIDATE_VERSION": "1.20.0"})
        self.wait_file("installer-entered")
        try:
            server.terminate()
            stdout, stderr = server.communicate(timeout=8)
            self.assertEqual(server.returncode, 143, stderr)
            self.assertEqual((self.install / "attempts/cancel-during-update/state").read_text(), "revoked\n")
            self.assertIsNone(self.snapshot()["owner"])
            (self.root / "installer-release").touch()
            update.communicate(timeout=8)
            self.assertEqual(update.returncode, 0)
        finally:
            (self.root / "installer-release").touch()

    def test_foreground_json_ack_is_single_record_while_process_lifetime_is_preserved(self):
        self.run_cli("install", "--channel", "v1")
        process = self.popen("start", "--request-id", "foreground-json", "--json")
        self.wait_file("serve-observed")
        self.wait_started()
        status = self.snapshot()
        self.assertEqual(status["owner"]["requestId"], "foreground-json")
        self.assertEqual((self.install / "attempts/foreground-json/acknowledged").read_text(), "acknowledged\n")
        self.assertIsNone(process.poll())
        duplicate = self.run_cli("start", "--request-id", "duplicate-start", "--json", check=False)
        self.assertNotEqual(duplicate.returncode, 0)
        stale_stop = self.run_cli("stop", "--expected-request-id", "older-launch", check=False)
        self.assertNotEqual(stale_stop.returncode, 0)
        self.assertEqual(self.snapshot()["owner"], status["owner"])
        self.assertIsNone(process.poll())
        self.run_cli("stop", "--expected-request-id", "foreground-json")
        stdout, stderr = process.communicate(timeout=5)
        acknowledgement = json.loads(stdout)
        self.assertEqual(acknowledgement["requestId"], "foreground-json")
        self.assertEqual(acknowledgement["result"], "started")
        self.assertEqual(acknowledgement["owner"], status["owner"])
        self.assertIsNone(self.snapshot()["owner"])
        self.assertNotIn("OPENCODE_SERVER_PASSWORD", stdout)

    def test_attached_command_exits_with_serve_and_does_not_restart_it(self):
        binary = self.legacy()
        binary.write_text('''#!/bin/bash
if [[ "$1" == --version ]]; then printf '1.19.5\\n'; exit; fi
printf 'serve\\n' >>"$SANDBOX/serve-starts"
while [[ ! -f "$SANDBOX/release-serve" ]]; do sleep 0.05; done
exit 7
''')
        process = self.popen("start", "--request-id", "natural-exit", "--json")
        self.wait_started()
        self.assertEqual(self.snapshot()["owner"]["requestId"], "natural-exit")
        self.assertIsNone(process.poll())
        (self.root / "release-serve").touch()
        stdout, stderr = process.communicate(timeout=5)
        self.assertEqual(process.returncode, 7, stderr)
        self.assertEqual(json.loads(stdout)["result"], "started")
        self.assertEqual(self.snapshot()["running"], "stopped")
        self.assertEqual((self.install / "attempts/natural-exit/state").read_text(), "exited\n")
        self.assertEqual((self.root / "serve-starts").read_text(), "serve\n")

    def test_published_v115_argv_still_works_with_fresh_managed_compatibility_wrappers(self):
        self.run_cli("install", "--channel", "v1")
        for name in ("start", "stop", "status"):
            self.assertEqual(os.readlink(self.install / f"{name}.sh"), f"runtime-{name}.sh")
        self.assertEqual(os.readlink(self.prefix / "bin/opencode-local"), "opencode-runtime")

        # Exercise the generated launchers, substituting only their eventual Termux/PRoot
        # boundary. Invoking a wrapper with /bin/bash substitutes the host for its Termux shebang.
        self.stub("bash", '''#!/bin/bash
[[ "$1" == "$HOME/opencode-local/runtime.sh" ]] || exit 98
shift
exec /bin/bash -c "$FIXTURE_DRIVER" fixture "$@"
''')
        env = dict(self.env, FIXTURE_DRIVER=DRIVER)
        default_bypass = "localhost,127.0.0.1,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16"
        for host, flags, expected_user, expected_password, expected_proxy, bypass in [
                ("127.0.0.1", [], "", "", "", default_bypass),
                ("0.0.0.0", ["--server-password", "legacy-password", "--server-username", "legacy-user",
                             "--proxy", "http://proxy.example.invalid:3128"],
                 "legacy-user", "legacy-password", "http://proxy.example.invalid:3128", "localhost,127.0.0.1")]:
            with self.subTest(host=host):
                (self.root / "serve-observed").unlink(missing_ok=True)
                # v1.15.0 sends hostname first, optional password/user/proxy then normalized no-proxy.
                proc = subprocess.Popen(
                    ["/bin/bash", self.install / "start.sh", "--hostname", host, *flags, "--no-proxy", bypass],
                    env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True,
                )
                self.running.append(proc)
                observed = self.wait_file("serve-observed").read_text().splitlines()
                self.wait_started()
                self.assertEqual(observed[2:5], [expected_password, expected_proxy, bypass])
                self.assertEqual(observed[5:], ["serve", "--hostname", host, "--port", "4096"])
                owner = self.snapshot()["owner"]
                secret_env = Path(f"/proc/{owner['pid']}/task/{owner['pid']}/children").read_text().split()
                self.assertTrue(secret_env)
                if expected_user:
                    child = Path(f"/proc/{secret_env[0]}/environ").read_bytes().split(b"\0")
                    self.assertIn(f"OPENCODE_SERVER_USERNAME={expected_user}".encode(), child)
                self.assertIsNone(proc.poll())
                status = subprocess.run(["/bin/bash", self.install / "status.sh"], env=env,
                                        capture_output=True, text=True, check=True, timeout=5)
                self.assertEqual(status.stdout.strip(), "running")
                # Only the historical APK's isolated zero-argument wrapper is under test here.
                subprocess.run(["/bin/bash", self.install / "stop.sh"], env=env,
                               capture_output=True, text=True, check=True, timeout=5)
                proc.communicate(timeout=5)
                status = subprocess.run(["/bin/bash", self.install / "status.sh"], env=env,
                                        capture_output=True, text=True, check=True, timeout=5)
                self.assertEqual(status.stdout.strip(), "stopped")

    def test_v2_uses_the_same_managed_profile_and_never_offers_a_return_to_v1(self):
        self.run_cli("install", "--channel", "v1", env={"CANDIDATE_VERSION": "1.20.0"})
        self.start_ack("used-v1")
        self.wait_file("serve-observed")
        target = self.guest
        (target / "auth-sentinel").write_text("retain auth/data")
        self.run_cli("upgrade-v2", "--expected-channel", "v1", "--yes")
        self.assertEqual(self.metadata()["profile"], "legacy-v2")
        # Replacing the file does not stop an existing process; restart explicitly.
        self.assertEqual(self.snapshot()["running"], "owned")
        self.run_cli("stop")
        owner = self.start_ack("current-v2", "v2")["owner"]
        self.assertEqual(owner["profile"], "legacy-v2")
        self.assertFalse((self.guest / ".oc-remote/profiles/v2").exists())
        self.assertEqual((target / "auth-sentinel").read_text(), "retain auth/data")
        active = self.active()
        for version in ["1.19.0", "1.20.0", "1.20.1"]:
            result = self.run_cli("switch", "--channel", "v1", "--yes",
                                  env={"CANDIDATE_VERSION": version}, check=False)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(self.active(), active)
            self.assertEqual(self.snapshot()["owner"], owner)
        self.run_cli("stop")
        self.run_cli("update", "--expected-channel", "v2", env={"CANDIDATE_VERSION": "2.2.6"})
        self.assertEqual(self.metadata()["profile"], "legacy-v2")
        self.assertEqual((self.install / "profile-versions/legacy-v2").read_text(), "2.2.6\n")

    def test_v2_floor_is_recovered_from_active_descriptor_without_highwater_file(self):
        self.legacy("1.20.0")
        self.run_cli("upgrade-v2", "--expected-channel", "v1", "--yes")
        watermark = self.install / "profile-versions/legacy-v1"
        self.assertEqual(watermark.read_text(), "2.2.6\n")
        watermark.unlink()
        result = self.run_cli("update", "--expected-channel", "v2",
                              env={"CANDIDATE_VERSION": "2.2.4"}, check=False)
        self.assertEqual(result.returncode, 1)
        self.assertIn("profile downgrade", result.stderr)
        self.assertEqual(self.metadata()["version"], "2.2.4")
        self.assert_legacy_data()

    def test_v2_highwater_blocks_a_manually_restored_v1_binary_before_profile_access(self):
        self.run_cli("install", "--channel", "v1")
        binary = self.guest / ".opencode/bin/opencode"
        old = binary.read_bytes()
        self.run_cli("upgrade-v2", "--expected-channel", "v1", "--yes")
        self.assertEqual((self.install / "profile-versions/legacy-v1").read_text(), "2.2.6\n")
        binary.write_bytes(old)
        result = self.run_cli("start", "--request-id", "old-binary", "--json", "--detach", check=False)
        self.assertEqual(result.returncode, 1)
        self.assertIn("profile downgrade", result.stderr)
        self.assertFalse((self.install / "attempts/old-binary").exists())
        self.assertFalse((self.root / "serve-observed").exists())

    def test_failed_v2_publication_does_not_poison_the_working_v1_profile(self):
        self.run_cli("install", "--channel", "v1")
        old = self.active()
        floor = (self.install / "profile-versions/legacy-v1").read_bytes()
        self.assertEqual(self.run_cli("upgrade-v2", "--expected-channel", "v1", "--yes",
                                      env={"INSTALLER_FAIL": "7"}, check=False).returncode, 1)
        self.assertEqual(self.active(), old)
        self.assertEqual((self.install / "profile-versions/legacy-v1").read_bytes(), floor)
        self.assertEqual(self.start_ack("v1-after-failed-upgrade")["owner"]["channel"], "v1")

    def test_stable_version_comparison_does_not_overflow_or_sort_prereleases(self):
        for left, right, expected in [
            ("1.20.0", "1.19.99", 0), ("1.9.99", "1.10.0", 1), ("1.20.0", "1.20.0", 0),
            ("1.20.1", "1.20.0", 0), ("1.999999999999999999999999999999.0", "1.20.0", 0),
            ("1.1.999999999999999999999999999999", "1.1.999999999999999999999999999998", 0),
            ("1.20.0-beta.1", "1.19.0", 1), ("1.20.0+build", "1.19.0", 1), ("1.020.0", "1.19.0", 1),
        ]:
            with self.subTest(left=left, right=right):
                result = subprocess.run(["bash", "-c", 'source "$SCRIPT"; version_at_least "$1" "$2"', "fixture", left, right],
                                        env=self.env, text=True, capture_output=True, timeout=5)
                self.assertEqual(result.returncode, expected, result.stderr)

    def test_pid_identity_mismatch_does_not_kill_process(self):
        self.legacy()
        unrelated = subprocess.Popen(["sleep", "30"], start_new_session=True)
        try:
            (self.install / "owner").write_text(f"{unrelated.pid} 1 wrong-boot wrong-hash\n")
            self.assertEqual(self.run_cli("stop", check=False).returncode, 1)
            self.assertIsNone(unrelated.poll())
        finally:
            (self.install / "owner").unlink()
            unrelated.terminate()
            unrelated.wait(timeout=5)

    def test_retired_reinstall_does_not_remove_data(self):
        self.legacy()
        for command in ["reinstall", "reinstall-opencode"]:
            self.assertNotEqual(self.run_cli(command, check=False).returncode, 0)
        self.assert_legacy_data()


if __name__ == "__main__":
    unittest.main()
