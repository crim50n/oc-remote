#!/usr/bin/env python3
"""Run Kotlin adapters against disposable V1/V2 servers. Requires both CLI binaries.

Usage: python3 scripts/test-live-api.py --v1 /path/to/v1/opencode --v2 /path/to/v2/opencode
Extended local-only checks: add --extended-only (requires V1 1.19.5 / V2 2.2.5).
Android/free-model checks: add --emulator --model glm-5.3-flash-free (requires a running AVD).
"""
import argparse
import base64
import json
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
import tempfile
import time
import urllib.request
import urllib.error


def free_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--v1", required=True, type=Path)
    parser.add_argument("--v2", required=True, type=Path)
    parser.add_argument("--temporary-dir", type=Path, help="Existing parent directory for disposable fixtures")
    parser.add_argument("--all-tests", action="store_true", help="Run the full unit suite with live fixtures enabled")
    parser.add_argument("--extended-only", action="store_true", help="Run only local-only extended adapter checks (no model/provider calls)")
    parser.add_argument("--emulator", action="store_true", help="Run Android model/stream/abort/reconnect and client-MCP tests")
    parser.add_argument("--model", help="Explicit zero-cost OpenCode model ID for emulator tests (verified by the Android test)")
    parser.add_argument("--serial", default="emulator-5554", help="Disposable Android emulator serial")
    args = parser.parse_args()
    if args.emulator != bool(args.model):
        parser.error("--emulator and --model must be provided together")
    if args.emulator and args.all_tests:
        parser.error("--all-tests applies to unit tests, not --emulator")
    if args.extended_only and (args.all_tests or args.emulator):
        parser.error("--extended-only cannot be combined with --all-tests or --emulator")
    repo = Path(__file__).resolve().parents[1]
    processes = []
    fixtures = []
    reverse_ports = []
    test_env = os.environ.copy()
    with tempfile.TemporaryDirectory(prefix="oc-remote-live-", dir=args.temporary_dir) as temporary:
        try:
            for version, binary in (("V1", args.v1), ("V2", args.v2)):
                root = Path(temporary) / version
                project = root / "project"
                project.mkdir(parents=True)
                (project / "fixture.txt").write_text("OC Remote fixture\n")
                (project / ".oc-remote-api-fixture").write_text("disposable\n")
                # Git -C alone does not override inherited GIT_DIR/GIT_WORK_TREE or global hooks.
                git_env = {key: value for key, value in os.environ.items()
                           if key in ("PATH", "LANG", "LD_LIBRARY_PATH")}
                git_env.update(HOME=str(root / "home"), XDG_CONFIG_HOME=str(root / "config"),
                               GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull)
                git = ["git", "-c", "core.hooksPath=" + os.devnull]
                subprocess.run(git + ["init", "--template=", "-q", str(project)], env=git_env, check=True)
                subprocess.run(git + ["-C", str(project), "add", "fixture.txt", ".oc-remote-api-fixture"], env=git_env, check=True)
                subprocess.run(git + ["-C", str(project), "-c", "user.name=API Fixture",
                                "-c", "user.email=fixture@localhost", "commit", "-qm", "Fixture"], env=git_env, check=True)
                password = secrets.token_hex(24)
                if version == "V2":
                    config = root / "config" / "opencode"
                    config.mkdir(parents=True)
                    (config / "opencode.json").write_text(json.dumps({"experimental": {"schedules": True, "artifacts": True}}))
                port = free_port()
                env = {key: value for key, value in os.environ.items()
                       if key in ("PATH", "LANG", "LD_LIBRARY_PATH", "JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT")}
                if args.emulator:
                    env.update({key: value for key, value in os.environ.items()
                                if key.upper() in ("HTTPS_PROXY", "HTTP_PROXY", "ALL_PROXY", "NO_PROXY")})
                env.update(HOME=str(root / "home"), XDG_CONFIG_HOME=str(root / "config"),
                           XDG_DATA_HOME=str(root / "data"), XDG_CACHE_HOME=str(root / "cache"),
                           XDG_STATE_HOME=str(root / "state"), OPENCODE_PASSWORD=password,
                           OPENCODE_SERVER_PASSWORD=password, OPENCODE_DISABLE_MODELS_FETCH="1",
                           OPENCODE_CONFIG_PROJECT_DISABLE="1", OPENCODE_DISABLE_CLAUDE_CODE="1")
                if version == "V1":
                    env["OPENCODE_EXPERIMENTAL_WORKSPACES"] = "true"
                log = (root / "server.log").open("w")
                process = subprocess.Popen([str(binary.resolve()), "serve", "--hostname", "127.0.0.1",
                                            "--port", str(port)], cwd=project, env=env,
                                           stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
                processes.append((process, log))
                url = f"http://127.0.0.1:{port}"
                auth = "Basic " + base64.b64encode(("opencode:" + password).encode()).decode()
                health = "/global/health" if version == "V1" else "/api/info"
                for _ in range(120):
                    if process.poll() is not None:
                        raise RuntimeError(f"{version} fixture exited before readiness")
                    try:
                        with urllib.request.urlopen(urllib.request.Request(url + health, headers={"Authorization": auth}), timeout=1):
                            break
                    except (OSError, urllib.error.URLError):
                        time.sleep(0.5)
                else:
                    raise RuntimeError(f"{version} fixture readiness timed out")
                test_env.update({f"OC_LIVE_{version}_URL": url, f"OC_LIVE_{version}_AUTH": auth,
                                 f"OC_LIVE_{version}_PROJECT": str(project)})
                fixtures.append((version, url, port, password, project))
            if args.emulator:
                failures = []
                for version, url, port, password, project in fixtures:
                    subprocess.run(["adb", "-s", args.serial, "reverse", "--no-rebind", f"tcp:{port}", f"tcp:{port}"], check=True)
                    reverse_ports.append(port)
                    test_class = "dev.minios.ocremote.DisposableModelRoundTripTest"
                    if version == "V1":
                        test_class += "#streamingHistoryStopAndReconnect"
                    command = [str(repo / "gradlew"), ":app:connectedDebugAndroidTest",
                               "-Pandroid.testInstrumentationRunnerArguments.class=" + test_class,
                               "-Pandroid.testInstrumentationRunnerArguments.fixtureUrl=" + url,
                               "-Pandroid.testInstrumentationRunnerArguments.fixtureDirectory=" + str(project),
                               "-Pandroid.testInstrumentationRunnerArguments.fixturePassword=" + password,
                               "-Pandroid.testInstrumentationRunnerArguments.fixtureModel=" + args.model,
                               "--max-workers=2", "--no-parallel"]
                    # Do not include code-bearing command arguments in a CalledProcessError traceback.
                    result = subprocess.run(command, cwd=repo, env={**test_env, "ANDROID_SERIAL": args.serial})
                    print(f"{version} Android free-model fixture: {'PASS' if result.returncode == 0 else 'FAIL'}", flush=True)
                    failures.append(result.returncode)
                if any(failures):
                    raise SystemExit(1)
                return
            test_command = [str(repo / "gradlew"), ":app:testDebugUnitTest"]
            if not args.all_tests:
                if not args.extended_only:
                    test_command += ["--tests", "dev.minios.ocremote.data.api.LiveApiIntegrationTest"]
                test_command += ["--tests", "dev.minios.ocremote.data.api.LiveExtendedApiIntegrationTest"]
            subprocess.run(test_command + ["--max-workers=2", "--no-parallel"], cwd=repo, env=test_env, check=True)
        finally:
            for port in reverse_ports:
                subprocess.run(["adb", "-s", args.serial, "reverse", "--remove", f"tcp:{port}"], check=False)
            # The fixture owns its process group; never target another server's daemon.
            for process, log in reversed(processes):
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGTERM)
                    try:
                        process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        os.killpg(process.pid, signal.SIGKILL)
                        process.wait()
                log.close()


if __name__ == "__main__":
    main()
