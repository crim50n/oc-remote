# Bounded scrolling measurement harness

This standalone `com.android.test` module uses AndroidX Macrobenchmark
`FrameTimingMetric` and UIAutomator against the production APK. It does not
replace the screens, ViewModels, repositories, HTTP client, SSE reducer or image/
Markdown/code rendering. The Python fixture is a synthetic V2-shaped peer, not a
real OpenCode server; it cannot call a model, read a workspace or access an account.

## Integration

The module is intentionally **not included** in settings yet. Review/apply
`scrollbenchmark/integration.patch`. It adds the test plugin/module and a
non-debuggable, release-inherited, minified `benchmark` app build type, debug-key
signed under a new `.benchmark` application ID. The new
`app/src/benchmark/AndroidManifest.xml` enables shell profiling and disables backup
only for that build type. Ordinary debug/release behavior is unchanged.

The patch also teaches the existing merged-manifest identity verifier the new
suffix.
Do not disable Macrobenchmark's debuggable/profileable/emulator warnings to make a
physical performance run appear valid.

## Safety and prerequisites

- Operator-owned scheduling only: no build, installation, ADB or device operations
  are run by the fixture script itself.
- Use a dedicated test device/profile. Never enter or restore real servers,
  credentials or sync accounts in the benchmark app.
- APK IDs are strictly allowlisted: `dev.minios.ocremote.benchmark` (Full) and
  `dev.minios.ocremote.play.benchmark` (Play). The runner requires explicit
  `scrollTargetPackage` and `scrollAllowSyntheticDataClear=true`; it clears **only
  that isolated ID**, once per test before compilation warmup. Production
  and debug IDs cannot be selected.
- **Start with Play on a real phone.** Full Home automatically probes/connects to
  Termux if installed (`HomeViewModel.refreshLocalRuntimeObservation`). Full runs
  therefore refuse devices with `com.termux` installed. Do not bypass this guard.
  A clean emulator/profile without Termux can smoke-test Full.
- API 31+ is required for refresh-aware `frameOverrunMs`. Use API34 emulator for
  functional integration first, not credible performance numbers. Physical
  Samsung/Android17 UIAutomator compatibility must be demonstrated by a smoke
  run; bypassing Espresso avoids its known InputManager path but does not prove
  compatibility in advance.
- Unlock the device; use English locale, phone/portrait layout, font/display scale
  1.0 and a fixed theme. The selectors deliberately fail rather than silently
  measure a different screen. DeX/tablet/grouped-session configurations are not
  implemented in this first matrix.
- Use USB. Turn off non-loopback connectivity on the dedicated test device/profile
  for the run (airplane mode with Wi-Fi off is suitable), especially for Full's
  ordinary public update checker. Do not alter connectivity on a user's active
  device without their agreement. Loopback via `adb reverse` remains the fixture
  transport. Do not point any argument at a real server.
- Hold resolution, refresh-rate mode, animation scales, power/thermal state,
  charging policy, orientation and brightness constant. Keep system animations
  enabled for representative runs; record exact settings.

## Fixture and commands

Offline tests need only Python's standard library; they do not bind sockets:

```sh
python3 -B -m unittest discover -s scrollbenchmark/fixture -p 'test_*.py' -v
```

Start the fixture in a separate host terminal:

```sh
python3 -B scrollbenchmark/fixture/scroll_fixture.py --port 18765
```

It binds **only host `127.0.0.1`**, with no forwarding, filesystem access or
provider credentials. The port is fixed in the runner on purpose. For a selected
device, set up the matching device-loopback route:

```sh
adb -s "$SERIAL" reverse tcp:18765 tcp:18765
```

After reviewing/applying the integration patch, build-only gates (no device):

```sh
./gradlew :app:assemblePlayBenchmark :scrollbenchmark:assemblePlayBenchmark
./gradlew :app:verifyPlayBenchmarkDistribution
```

For the first supported-device smoke, use three measured iterations of one test:

```sh
ANDROID_SERIAL="$SERIAL" ./gradlew :scrollbenchmark:connectedPlayBenchmarkAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=dev.minios.ocremote.scrollbenchmark.ScrollBenchmark#sessions_short_idle \
  -Pandroid.testInstrumentationRunnerArguments.scrollTargetPackage=dev.minios.ocremote.play.benchmark \
  -Pandroid.testInstrumentationRunnerArguments.scrollAllowSyntheticDataClear=true \
  -Pandroid.testInstrumentationRunnerArguments.scrollIterations=3
```

Then run each method individually, first with three iterations, inspecting its
trace/UI before accepting it. The complete first baseline matrix is:

```sh
ANDROID_SERIAL="$SERIAL" ./gradlew :scrollbenchmark:connectedPlayBenchmarkAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=dev.minios.ocremote.scrollbenchmark.ScrollBenchmark \
  -Pandroid.testInstrumentationRunnerArguments.scrollTargetPackage=dev.minios.ocremote.play.benchmark \
  -Pandroid.testInstrumentationRunnerArguments.scrollAllowSyntheticDataClear=true \
  -Pandroid.testInstrumentationRunnerArguments.scrollIterations=10
```

For clean-device Full, substitute `FullBenchmark` tasks and
`dev.minios.ocremote.benchmark`. Do not compare Full and Play as before/after
versions of the same workload.

The fixture handles real production REST pagination and holds a production SSE
connection. Unknown GETs are recorded and return 404; production mutations are
405, never proxied. Reserved `/__benchmark/*` controls configure only synthetic
memory. The runner uses Add Server → Save → Connect → Sessions; chat uses the
actual session row and the public Settings picker for 200 initial messages. No
production test backdoor or fixture Activity is necessary.

## Implemented matrix

| Test method | Fixture data | Measured activity |
|---|---|---|
| `sessions_short_idle` | 20 sessions, one project | 2 down / 2 up scrolls |
| `sessions_long_idle` | 1,000 sessions, 100-item REST pages | 4 down / 4 up |
| `chat_short_text_idle` | 12 messages / 6 turns | 2 older / 2 newer |
| `chat_long_text_idle` | 200 messages / 100 turns | 4 older / 4 newer |
| `chat_short_mixed_idle` | 12 messages, fenced Kotlin, lists, 2 PNGs | 2 older / 2 newer |
| `chat_long_mixed_idle` | 200 messages, fenced Kotlin, lists, 20 PNGs | 4 older / 4 newer |
| `chat_long_mixed_streaming_scroll` | Same long mixed history + bounded 10 Hz text SSE | 4 older / 4 newer while updating |
| `chat_long_mixed_streaming_follow` | Same history/replay | 8 seconds at bottom, production follow behavior |

Each gesture is UIAutomator logical scrolling, 60% of the scrollable viewport at
1,500 px/s, stopping at an edge. Long and short cases have intentionally different
gesture counts; compare **the same method** between builds, not their aggregate
times. The fixed generated PNG is 640×360, delivered as a data URI, not a remote
download. This covers production cache/Coil/image layout, not network image latency,
video playback or full-screen media viewers.

Setup is excluded: process relaunch, public navigation/settings, session/history
delivery checks, a visible chat-tail marker, a real movement preflight, edge
restoration, then one second of settling. The fixture delivery counters prove
responses were served, not that every offscreen message was composed. The
configured 200-message history is the bound, not arbitrary full-history coverage.

Data is cleared once before each test establishes compilation state, **not**
inside iteration setup (which could invalidate warmed ART/profile state). Setup
reuses only the synthetic saved server configuration, force-stops/relaunches the
target and resets fixture memory for every warmup/measured iteration.

Compilation is pinned to `Partial`, baseline-profile use disabled, with three
compilation warmups for every test. This avoids silently depending on an absent
baseline profile. It is a reproducible warmed ART state, not proof of Play's
install-time compilation state. App data starts fresh per test; disk/image caches
then warm during the compilation warmups and initial viewport/preflight. This
matrix measures steady scrolling, **not** a cold-image-cache workload.

Streaming starts via a test-process control request inside the trace. The runner
waits for a visible `stream-000` marker; delivery cannot be replaced by a fake
local state update. The replay is capped at 120 chunks / approximately 12 seconds.
Every measured/warmup workload rejects a replay that ends before it finishes.
Control round-trips and the final 500 ms settling window are included, so the
trace is not an exclusively gesture-only CPU window. No external model is called.

## Collection and interpretation

1. Record source commit **and dirty diff**, APK SHA256, variant, package/version,
   minification/profileable/debuggable flags, dependency versions, device build,
   refresh-rate mode, density/font scale, animation scales and compilation mode.
   Verify actual installed APK identity, not a stale APK path.
2. Run the full matrix at least three separate times per build, cooling to the same
   thermal condition. Keep fixture script/data digest and all above settings
   unchanged. Use alternating before/after batches when testing a later change.
3. Archive Macrobenchmark JSON, instrumentation logs and all Perfetto traces under
   `scrollbenchmark/build/outputs/connected_android_test_additional_output/`
   (variant/device subdirectories depend on AGP). Also retain the runner's
   `scrollEvidence` JSON paths printed in instrumentation status; pull those files
   before uninstalling the separate test APK.
4. Evidence JSON includes fixture digest, scenario/counts, per-iteration
   request/delivery/stream counters including compilation warmups, compilation
   policy, package and device fingerprint. Unexpected routes or session reloads
   during measured scrolling invalidate the test. Do not accept a failed setup,
   empty/screen-wrong trace, keyguard, notification dialog, sustained thermal
   throttling or ended replay as a baseline.
5. Report `frameDurationCpuMs` and API31+ `frameOverrunMs`, including returned
   p50/p90/p95/p99, run-to-run spread and available sample counts. Positive frame
   overrun means missed platform deadline; do not assume every device has a
   16.67 ms budget. CPU duration alone is not end-to-end presentation/GPU latency.
6. Inspect at least one typical and one worst trace per scenario for the actual
   app's FrameTimeline, main/RenderThread slices, GC, scheduling and production
   gesture/stream intervals. Trace attribution is necessary before blaming
   grouping, sorting, Markdown, images or autoscroll.

Remove port forwarding after collection:

```sh
adb -s "$SERIAL" reverse --remove tcp:18765
```

Stop the host fixture with Ctrl-C. The runner force-stops the benchmark target
after each test; its synthetic saved configuration remains until the next test's initial clear
or an owner-authorized clear/uninstall of that **benchmark ID only**.
