# Full and Google Play distributions

OC Remote has one shared Kotlin app with two distribution flavors. **Full** is the existing
GitHub edition; **Play** is a separate app identity intended for Google Play distribution. Creating
a bundle or passing CI does not establish Play policy approval or publish a store listing.

## Choose a build

| Variant | Application ID | Target SDK | Exact output under `app/build/outputs/` |
| --- | --- | --- | --- |
| `fullDebug` | `dev.minios.ocremote.debug` | 36 | `apk/full/debug/app-full-universal-debug.apk` |
| `fullRelease` | `dev.minios.ocremote` | 36 | `apk/full/release/app-full-<abi>-release.apk` when signed (four APKs) |
| `playDebug` | `dev.minios.ocremote.play.debug` | 36 | `apk/play/debug/app-play-universal-debug.apk` |
| `playRelease` AAB | `dev.minios.ocremote.play` | 36 | `bundle/playRelease/app-play-release.aab` |
| `playRelease` test APK | `dev.minios.ocremote.play` | 36 | `apk/play/release/app-play-universal-release.apk` when signed |

All variants compile against SDK 36, require Android 8.0/API 26 or newer, and use JDK 17,
AGP 8.10.1 and the Gradle 8.11.1 wrapper. Debug variants use debug keys and can coexist with
the release apps. The shared version is **2.1.0 / 34**. Future releases must increment the shared version code and respect
the highest version code already uploaded for the Play package.

Full release APKs are installable on their own: `arm64-v8a`, `armeabi-v7a`, `x86`, and
`x86_64`. There is no universal Full release APK after 2.0.0. Both debug APKs and the
Play test APK remain universal; the Play AAB continues to delegate APK generation to Play.

### Capability differences

Both flavors retain the remote client: native chat, server-side terminals and file operations,
notifications, optional sync, and supported server tools. These still depend on the connected
OpenCode version and enabled server/provider features.

- Full includes Termux setup/bootstrap, runtime lifecycle controls and callbacks, verified GitHub
  APK updates, APK installer actions, and supported downloaded server GUI bundles.
  Its existing package/update identity and these features remain available independently of Play.
- Play omits those local runtime and installer paths, autonomous GitHub update checks, direct
  battery-exemption requests, and downloaded GUI execution. The bundled GUI prototype remains.
  Existing preferences do not re-enable the disabled capabilities.
- Play requires HTTPS/WSS for off-device connections, including LAN hosts. Only loopback
  connections may use cleartext. Configure TLS for a LAN server or use the full flavor for
  trusted-LAN HTTP. A separately provisioned loopback server can be added manually in Play;
  the app does not provision or manage it.
- Background connections are subject to Android restrictions. On newer Android versions the
  `dataSync` foreground-service time budget can expire; the app stops its connection service
  and requires an explicit user reconnection. This is not an unlimited keep-alive guarantee.

Full and Play have separate Android storage, preferences and credentials. Installing one does
not migrate the other's data. Export/import supported settings deliberately if needed, and
review exported secrets before moving them.

Settings → Advanced → Experimental features remains a shared, default-off app preference for
API-only interfaces. Restored settings, direct entrypoints and that switch cannot grant Play's
disabled runtime/updater/installer/downloaded-GUI capabilities. Saved preference data is retained;
Full continues to honor its supported controls. A manually added loopback connection in Play is
an ordinary remote-client connection, not permission to manage the local runtime.

## Signing

### Full APK

Keep the existing full release identity so current installations can update. The full flavor
reads `app/keystore/signing.properties`:

```properties
keystore=keystore/release.keystore
keystore.alias=YOUR_FULL_ALIAS
keystore.password=YOUR_FULL_STORE_AND_KEY_PASSWORD
```

The keystore path is relative to `app/` unless absolute. Full uses the same password for the
store and key. Keep keys and this file out of version control.

### Play upload key

Play never inherits full signing. Supply **all four** environment variables, or their Gradle
properties in a private user-level Gradle configuration. Environment values take precedence.

| Environment variable | Gradle property | Meaning |
| --- | --- | --- |
| `OC_PLAY_STORE_FILE` | `playStoreFile` | Upload keystore path; prefer an absolute path |
| `OC_PLAY_STORE_PASSWORD` | `playStorePassword` | Store password |
| `OC_PLAY_KEY_ALIAS` | `playKeyAlias` | Upload key alias |
| `OC_PLAY_KEY_PASSWORD` | `playKeyPassword` | Key password |

With none supplied, local Play release builds are **unsigned**. With only some supplied,
Gradle fails. Unsigned APK output has the `-unsigned.apk` suffix; an AAB's filename does not
indicate whether it is signed. An unsigned bundle is for inspection, not a signed upload.
Debug builds require no release key. Never put passwords in committed files or command-line
`-P` arguments that may enter shell history or process listings.

With credentials configured:

```bash
./gradlew :app:assembleFullRelease :app:bundlePlayRelease :app:assemblePlayRelease
```

For local inspection without using any Play upload key, explicitly disable Play signing:

```bash
./gradlew :app:verifyPlayReleaseNativeAlignment -PplayUnsigned=true
```

This builds/checks the minified `playRelease` AAB and its native packaging. It ignores Play
upload-key environment/properties, affects no Full signing configuration, and produces an
unsigned inspection bundle. The CI release verifier deliberately rejects unsigned release bundles.

Enroll the Play app in **Play App Signing** and register the intended upload certificate in
Play Console. The upload key signs the AAB; Google signs delivered APKs with the app-signing
key. The CI-produced Play test APK uses the upload key and may **not** update a Play-installed
copy with a different signing certificate. Use a Play internal testing track to test actual
store upgrades; preserve/export data before intentionally replacing a differently signed install.

## GitHub Actions

`release.yml` runs on version tags (`v*`) and manual dispatch. Manual **smoke** is the default:
it calls the same workflow as pull requests, builds both debug APKs and a Play debug AAB,
runs both variants' unit tests/lint, verifies artifacts and retains debug-only downloads.
It has no release secrets and does not create a release.

Tag runs and manual **release** build and validate **both** signed release distributions,
including the Play test APK. Manual release is restricted to `master`; tags must match the
Gradle version. The root `update.json` contains only discovery fields and must match the shared
version and GitHub release URL. Full-only tags `v2.0.0` and `v2.1.0` are excluded from this workflow.
Configure the GitHub **release** environment with branch/tag restrictions and any desired
review protection, then supply these secrets and variables there (or at repository level):

| Kind | Name | Purpose |
| --- | --- | --- |
| Secret | `KEYSTORE_BASE64` | Existing full keystore, unwrapped Base64 |
| Secret | `KEYSTORE_ALIAS` | Existing full key alias |
| Secret | `KEYSTORE_PASSWORD` | Full store/key password |
| Secret | `PLAY_UPLOAD_KEYSTORE_BASE64` | Separate Play upload keystore, unwrapped Base64 |
| Secret | `PLAY_UPLOAD_STORE_PASSWORD` | Play upload store password |
| Secret | `PLAY_UPLOAD_KEY_ALIAS` | Play upload alias |
| Secret | `PLAY_UPLOAD_KEY_PASSWORD` | Play upload key password |
| Variable | `FULL_SIGNING_CERT_SHA256` | Expected full certificate SHA-256 |
| Variable | `PLAY_UPLOAD_CERT_SHA256` | Expected Play upload certificate SHA-256 |

Fingerprints accept plain hex or colon-separated hex. Inspect each key locally with
`keytool -list -v -keystore /absolute/path/to/key.jks -alias YOUR_ALIAS` and copy its SHA-256
certificate fingerprint. CI compares each keystore with the configured identity, each APK
with its expected signer, and the AAB's verified JAR signer with the upload certificate.
Missing Play credentials fail the release before building; CI does not fall back to a full
key or publish an unsigned bundle as signed. Matching full/upload certificates are rejected
unless an operator deliberately sets `ALLOW_SHARED_PLAY_UPLOAD_CERTIFICATE=true`; even then
the separate Play secrets must be explicitly populated.

After all gates pass, the workflow retains both distributions (including the Play AAB
and Play test APK) in a CI artifact and creates/updates the GitHub
release with these exact assets:

- `oc-remote-<version>-<abi>.apk` — four standalone Full APKs, all with the original package and signing identity.
- `update.json` — **Full only**: release/version and `apkByAbi`, with each APK’s exact URL and SHA-256.
- `SHA256SUMS` — checksums for the four Full APKs and the generated feed.

The source-root feed is not rewritten by CI. Existing release tags are never moved.
There is **no Play publishing step, service-account credential, or automatic store rollout**.

The published 2.0.0 updater only accepts `oc-remote-<version>.apk` for an in-app download.
Future feeds leave its old top-level APK/package/checksum fields absent, so it can still
show the release and open it in a browser, but must not be sent an APK for any single ABI
under the old name. Install the matching Full APK once over 2.0.0 without uninstalling;
the new updater chooses the best available APK in Android’s supported ABI order on
subsequent updates. Devices without a compatible asset only get the link to the release.

### Artifact and native-library gates

`scripts/ci_verify_android.py` checks the packaged output, not just the source manifest:

- APK manifests via Android SDK `apkanalyzer`; every AAB module manifest via bundletool.
- Exact package ID, version, min/target SDK and debug flag; variant-specific FileProvider
  authority, private export state and URI grants.
- Play absence of install, direct battery-exemption, all-packages, all-files and Termux
  permissions; no Termux component/action/package query. Its private `dataSync` foreground
  service remains declared; timeout/lifecycle behavior requires separate app/device tests.
- APK signature verification; release signer pinning; AAB validation and verified JAR upload
  signature. Debug AABs are explicitly exempt from upload-key identity checks.
- Each Full release APK must be standalone and contain native libraries only for its named ABI.
  The verifier checks ARM/x86 32-bit ELF structure and AArch64/x86-64 `PT_LOAD`
  alignment/congruence of at least 16 KiB. Universal APKs and Play bundles must contain all four ABIs.
- Uncompressed 64-bit APK library offsets plus SDK Build Tools **36.0.0**
  `zipalign -c -P 16 -v 4`. AAB `uncompressNativeLibraries` must be enabled with
  `PAGE_ALIGNMENT_16K`. AAB ZIP entry offsets themselves are not APK page-alignment evidence.

The workflow downloads **bundletool 1.18.2** only from its versioned Google GitHub release and
checks SHA-256 `378b5434cd1378bef6b2bc527b8c7f0ff2584b273830335bce54d6d0813c8584`
before executing it. Failure to understand a tool's output is a failed gate. The helper's
offline regression fixtures can be run with `python3 scripts/ci_android_selftest.py`.

For example, verify the exact debug APK with installed SDK tools (SDK Build Tools 35+ is needed
for `zipalign -P`; CI explicitly uses 36.0.0):

```bash
python3 scripts/ci_verify_android.py verify \
  app/build/outputs/apk/play/debug/app-play-universal-debug.apk \
  --flavor play --debug --version 2.1.0 --version-code 34 \
  --apkanalyzer "$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer" \
  --apksigner "$ANDROID_HOME/build-tools/36.0.0/apksigner" \
  --zipalign "$ANDROID_HOME/build-tools/36.0.0/zipalign"
```

Use the matching shared version from `python3 scripts/ci_release.py metadata`. For an AAB, supply
`--bundletool /absolute/path/to/verified-bundletool.jar`. For a Full release APK, supply the matching
`--abi`. Release verification also requires `--signer-sha256` with the expected Full or Play
upload certificate, depending on the flavor. There is no unsigned-release acceptance
option. Build the smoke bundle with `./gradlew :app:bundlePlayDebug`, then verify its exact
`app/build/outputs/bundle/playDebug/app-play-debug.aab` path with `--flavor play --debug`.

Unit tests in `app/src/test` run for both flavors, including protocol/state, preference retention,
quoting and restored-capability guards. `testFull` contains executable runtime/bootstrap,
GitHub-update and downloaded-GUI positive workflows. `testPlay` exercises denial before network,
preferences, package manager, filesystem or installer effects, plus transport downgrade rejection.
Live/provider fixtures have explicit external prerequisites and are not ordinary offline passes.

These checks establish finite packaging/signing facts, not 16 KiB runtime compatibility or
Play approval. If a dependency fails alignment checks, replace/rebuild that dependency;
do not disable the gate or treat ZIP realignment as a fix for ELF load segments.
