<div align="center">

<img src="site/assets/logo.svg" width="88" height="88" alt="OC Remote app icon" />

# OC Remote

### Your coding agent. Wherever you are.

A native Android companion for [OpenCode](https://github.com/anomalyco/opencode).<br />
Chat with your agent, explore your workspace, and open a real terminal from your phone.

<p>
  <a href="https://github.com/crim50n/oc-remote/releases/latest"><img src="https://img.shields.io/github/v/release/crim50n/oc-remote?style=flat-square&amp;label=release&amp;color=2563eb" alt="Latest release" /></a>
  <a href="#get-started"><img src="https://img.shields.io/badge/Android-8.0%2B-34a853?style=flat-square&amp;logo=android&amp;logoColor=white" alt="Requires Android 8.0 or newer" /></a>
  <a href="https://github.com/crim50n/oc-remote/actions/workflows/release.yml"><img src="https://img.shields.io/github/actions/workflow/status/crim50n/oc-remote/release.yml?style=flat-square&amp;label=release%20build" alt="Release build status" /></a>
  <a href="#make-it-yours"><img src="https://img.shields.io/badge/languages-15-7c3aed?style=flat-square" alt="15 supported languages" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-64748b?style=flat-square" alt="Source code licensed under MIT" /></a>
</p>

<p>
  <a href="https://github.com/crim50n/oc-remote/releases/latest"><img src="https://img.shields.io/badge/Choose_an_APK-2563eb?style=for-the-badge&amp;logo=android&amp;logoColor=white" alt="Choose a Full APK on GitHub Releases" /></a>
  <a href="#get-started"><img src="https://img.shields.io/badge/Quick_Start-1e293b?style=for-the-badge" alt="Quick start guide" /></a>
  <a href="https://github.com/crim50n/oc-remote/issues"><img src="https://img.shields.io/badge/Report_an_Issue-1e293b?style=for-the-badge&amp;logo=github&amp;logoColor=white" alt="Report an issue on GitHub" /></a>
</p>

[Screenshots](#screenshots) · [Features](#features) · [Compatibility](#compatibility) · [Build](#build-from-source)

<sub>Unofficial community project. Not affiliated with the OpenCode team.</sub>

</div>

---

## Built for Mobile Work

| **Pick up the conversation** | **Stay close to your workspace** | **Keep control** |
| :--- | :--- | :--- |
| Native streaming chat, model and agent selection, attachments, and readable tool results. | Browse files, preview changes, switch projects, and work in a full interactive terminal. | Answer questions, approve permissions, stop runs, and reconnect without losing your place. |

Connect to your own remote servers, or run OpenCode on-device through **Termux** in the full build. Manage multiple connections and keep important sessions together in **Favorites**.

## Screenshots

<p align="center"><sub>Real app screens. Select an image to view it at full resolution. Appearance may vary by version and theme.</sub></p>

<table>
  <tr>
    <th width="33%">01 / Your servers</th>
    <th width="33%">02 / Native chat</th>
    <th width="33%">03 / Favorites</th>
  </tr>
  <tr>
    <td align="center"><a href="screenshots/01_home_and_servers.jpg"><img src="screenshots/01_home_and_servers.jpg" width="100%" alt="Home screen with local and remote OpenCode servers" /></a></td>
    <td align="center"><a href="screenshots/03_chat.jpg"><img src="screenshots/03_chat.jpg" width="100%" alt="Native chat with model, agent, and context controls" /></a></td>
    <td align="center"><a href="screenshots/02_favorites.jpg"><img src="screenshots/02_favorites.jpg" width="100%" alt="Cross-server Favorites with category filters" /></a></td>
  </tr>
  <tr>
    <td align="center"><sub>Remote connections and local runtime</sub></td>
    <td align="center"><sub>Your agent, without the desktop</sub></td>
    <td align="center"><sub>Important sessions, one place</sub></td>
  </tr>
</table>

<details>
<summary><strong>Explore six more screens: attachments, session actions, context, and settings</strong></summary>
<br />

<table>
  <tr>
    <th width="33%">Bring your files</th>
    <th width="33%">Act on a session</th>
    <th width="33%">Understand context</th>
  </tr>
  <tr>
    <td align="center"><a href="screenshots/04_attachments.jpg"><img src="screenshots/04_attachments.jpg" width="100%" loading="lazy" alt="Image, device file, and project file attachment options" /></a></td>
    <td align="center"><a href="screenshots/05_session_actions.jpg"><img src="screenshots/05_session_actions.jpg" width="100%" loading="lazy" alt="Session actions including terminal, review, sharing, and export" /></a></td>
    <td align="center"><a href="screenshots/06_context_usage.jpg"><img src="screenshots/06_context_usage.jpg" width="100%" loading="lazy" alt="Context window breakdown, token usage, and session cost" /></a></td>
  </tr>
  <tr>
    <td align="center"><sub>Images, documents, and project files</sub></td>
    <td align="center"><sub>Review, fork, export, and more</sub></td>
    <td align="center"><sub>Tokens, cache, and remaining capacity</sub></td>
  </tr>
  <tr>
    <th>Organize your sessions</th>
    <th>Make it yours</th>
    <th>Stay up to date</th>
  </tr>
  <tr>
    <td align="center"><a href="screenshots/07_category_editor.jpg"><img src="screenshots/07_category_editor.jpg" width="100%" loading="lazy" alt="Custom Favorites category editor with colors and icons" /></a></td>
    <td align="center"><a href="screenshots/08_settings.jpg"><img src="screenshots/08_settings.jpg" width="100%" loading="lazy" alt="Appearance, connection, and notification settings" /></a></td>
    <td align="center"><a href="screenshots/09_about_updates.jpg"><img src="screenshots/09_about_updates.jpg" width="100%" loading="lazy" alt="About screen with secure in-app update checks" /></a></td>
  </tr>
  <tr>
    <td align="center"><sub>Reusable categories and 32 icon choices</sub></td>
    <td align="center"><sub>Appearance and behavior, your way</sub></td>
    <td align="center"><sub>Verified updates inside the app</sub></td>
  </tr>
</table>

</details>

## Get Started

**You need:** Android **8.0+** and an OpenCode server reachable from your phone.

### 1. Install the app

[Open the latest GitHub release](https://github.com/crim50n/oc-remote/releases/latest) and expand **Assets**. Releases after 2.0.0 provide one standalone Full APK per architecture, named `oc-remote-<version>-<abi>.apk`. Install just one: `arm64-v8a` (64-bit ARM, most modern phones), `armeabi-v7a` (32-bit ARM), `x86_64` (64-bit Intel), or `x86` (32-bit Intel). If unsure, run `adb shell getprop ro.product.cpu.abilist` and choose the first listed ABI with an APK. Open the APK and, if prompted, allow installation from the browser or file manager you used.

**Upgrading from 2.0.0?** Its updater can show the new release but cannot pick an APK by ABI. In **About**, tap **View release** (or open GitHub Releases directly) and install the matching APK over the existing app; do not uninstall first. The published 2.0.0 release still has its original universal APK.

The new Full updater selects a compatible APK automatically when you check in **About** and opens the release page if it cannot find one. Automatic discovery also runs when you return to the app, subject to a 24-hour interval between completed checks; manual checks bypass the interval. **What's new** opens the release notes inside the app, with offline access after loading. After you request an in-app download, the app verifies its SHA-256, package, version, and signing certificate before opening Android's installer.

### Choose a distribution

Both distributions use the same app code and support native remote chat, files, terminal, and server tools, subject to server capabilities.

| | Full / GitHub | Google Play build |
| :--- | :--- | :--- |
| Application ID | `dev.minios.ocremote` | `dev.minios.ocremote.play` |
| Local runtime setup and control through Termux | Available | Not included; connect to an already running server |
| App updates | Verified GitHub APK installer | Store-managed; no GitHub APK updater or installer |
| GUI plugins | Bundled prototype and supported downloaded server bundles | Bundled prototype only |
| Battery settings | Direct exemption request where supported | Normal battery-settings list |
| Server transport | HTTPS or user-configured HTTP | HTTPS/WSS off-device; cleartext allowed only for loopback |

These are separate installations with separate app data. The Play AAB is a store-upload artifact, not a file to install directly; the Play APK is a separately signed test artifact. A Play Store listing and rollout require the maintainer's setup and review. See [distribution, signing, and testing](PLAY_DISTRIBUTION.md).

Full retains its existing features and release identity. Play restrictions also apply after restoring
settings: saved local-runtime, updater, or server-GUI preferences cannot enable those paths.

### 2. Start your server

On the computer hosting your project:

```bash
opencode serve --port 4096 --hostname 0.0.0.0
```

> [!IMPORTANT]
> `0.0.0.0` listens on all network interfaces. Use a trusted network or VPN, configure authentication, and do not expose an unauthenticated server to the public internet. Use HTTPS when connecting over an untrusted network.

### 3. Connect and work

Open OC Remote, tap **+**, and enter your server URL, for example `https://opencode.example.com`, along with the server's username and password if configured. Tap **Connect**, then **Sessions**. The full build also supports a trusted-LAN URL such as `http://192.168.0.10:4096`; the Play build requires HTTPS for that off-device connection.

Prefer to work entirely on your phone? In the full build, the **Local OpenCode** card guides you through setup and launch using Termux. The Play build can connect to a loopback server you set up separately, but does not install, update, or control its runtime.

For an existing installation, use **Manage local runtime → Update control scripts** to add the
current controller without reinstalling Debian or OpenCode. The new controller is distributed as
`scripts/opencode-local-runtime.sh` with its own checksum and installs `opencode-runtime` commands.
The legacy `opencode-local-setup.sh` and existing launchers remain unchanged for older clients.
Updating OpenCode within V1/V2 and switching between those branches remain separate, explicit actions.

When **Run server in background** is enabled, a new managed launch runs as a Termux task independently
of OC Remote. A server already running detached keeps running as-is; stop and start it once if you
want the Termux task. The first managed controller (`18f931b`) supports this launch mode, but
not the request-scoped Stop that OC Remote requires. If `opencode-runtime help` does not list
`--expected-request-id`, use **Update control scripts** before using the app's Stop action.
Managed controllers from `0989bda` onward already support both operations. No controller is
downloaded automatically during startup.

## Features

### Chat, Files, and Context

- **Native Material 3 chat:** streaming responses, GFM Markdown, syntax-highlighted code, tables, copy actions, and scroll behavior that respects manual scrolling.
- **Quotes and drafts:** select part of a reply to quote and comment on it. Share text, links or photos from Android into an existing draft, then review it before sending.
- **Reading mode:** translucent, blurred chat panels hide as you scroll toward newer messages and return on reverse scrolling or Back. Session activity remains visible, with optional hiding of Android system bars.
- **Background work:** open the activity badge or the chat menu to see subagents and commands together. Select a command to read its output or cancel it, or a subagent to open its chat. Completed commands stay in history.
- **Useful tool cards:** expandable results, selectable shell output, diffs, and a headers-only mode to reduce rendering memory.
- **Files within reach:** open file links from chat, browse folders in a list or three-column grid, search filenames, and preview text, Markdown, images, PDFs, and static HTML. Back from a chat file link returns to chat; folder navigation stays within the project.
- **Live file changes:** visible folder lists refresh periodically. Compatible V2 servers also watch opened files and offer refresh when they change. Editor text is preserved, with a warning before overwriting a remotely changed file.
- **V2 media references:** compatible servers can send attachment references instead of embedding bytes in message history. Images load on demand into a verified disk cache; referenced attachments can be downloaded with progress and SHA-256 verification.
- **File transfers:** download, open, and share files, including large APKs on compatible V1 servers. V2 adds streamed uploads and text editing; available actions depend on the server API.
- **Transfer status:** a shared bottom panel shows preparation, byte progress, completion and errors for files, session exports, saved chat images and app updates, with cancellation, retry and Open/Share/Install actions where applicable.
- **Project changes:** inspect working-tree and branch diffs, including deleted files, with colored additions/deletions, copying, line wrapping, and pinch zoom. V2 also supports committed-only comparisons, branch discovery, and an explicit review base (branch or ref).
- **Project settings:** edit the project name, icon override/color, and workspace startup command from the worktrees dialog. V2 adds canonical-directory editing and an archived-project list filter. Initialize Git on V1/V2 or Mercurial on V2.
- **V1 workspace patches:** preview/copy raw Git diffs, import/export UTF-8 patches through Android documents, and edit a draft before explicitly applying it. Patch size is limited to 2 MiB; larger previews are paged.
- **V1 server diagnostics:** inspect tool IDs, provider/model-specific tool schemas, and LSP/formatter status for a selected directory/workspace.
- **V2 integrations and sources:** add a well-known source on the server, discover its integrations, and connect using native key, OAuth, external or command methods.
- **V2 generation:** generate temporary text, images or typed decisions from Server settings. The chat menu also offers generation from session context without changing its history. Image references use Android documents; results can be saved or shared. Explicit model IDs are supported when the suggestion catalog differs from the server's base configuration.
- **V2 web search:** choose a directory and search provider, then browse paged results and open their links externally.
- **Voice assistant:** find sessions, send tasks, and ask about progress by voice. Minimize a call to a draggable orb or open its saved transcript. Explicitly started calls can continue offscreen with ongoing notification End/Mute controls; calls never restart recording after process death.
- **Linked voice coding:** choose the coding session that receives a task. GPT-Live delegation uses the voice credential for reasoning; the coding session keeps its own provider and credentials. Permission requests and form replies require on-screen confirmation.
- **Phone-key GPT-Live:** keep **App tools and typed messages** on to find, inspect, open, and message your OpenCode sessions. The Live service manages its embedded delegator; no separate reasoning key or configuration is needed in OC Remote. The provider must accept that embedded capability, and session operations use your saved OpenCode connection. Turn the option off only if you want voice and captions without app tools.
- **GUI plugin host:** the session menu includes bundled Context statistics in both distributions. Full also offers Server plugin mode: select an active plugin and explicitly load/reload a compatible read-only window bundle. The sandbox supports session-header slots and a limited side panel; desktop main-process APIs and unsupported modules are rejected.
- **V2 pairing:** paste a link from `opencode pair` in Add server, or enter its code with the server URL. Redeem it, then save the server with the returned credentials.
- **Attachments and Android sharing:** send images, PDFs, text, source code, and configuration files from your device or another app.
- **Model and agent controls:** searchable model picker, provider icons, variants, model visibility, and agent selection.
- **Context visibility:** token breakdowns, cache usage, remaining context capacity, and session cost.
- **Human-in-the-loop actions:** ordered permission and question prompts, retry controls, and Stop for active runs.
- **Saved permissions on V2:** review rules in Server settings, filter by project ID, edit action/resource patterns, and remove saved grants. Duplicate-rule conflicts keep the editor open for correction.
- **Native V2 forms:** answer typed numeric/boolean fields, constrained text and selections, conditional fields, and forms with defaults. External steps open in a browser and require explicit completion acknowledgement. Regex and supported format constraints are shown and validated by the server; unfamiliar form types retain the web-client fallback.
- **Skills and plugins:** browse skill descriptions, source paths and instructions on V1/V2; activate a skill and resume the current session on V2. Inspect V2 plugin status/features, check package updates and update a selected package from Server settings or the session menu.
- **Runtime MCP management:** add or replace remote HTTP servers and local commands on V1/V2 with headers/environment values. V2 adds runtime removal and resource/template catalogs. Operations follow the selected directory and do not rewrite the server configuration file.
- **MCP authorization:** authorize supported V2 integrations through their native method forms and browser steps, with automatic status checks or manual code/callback submission. V1 also supports manual callback completion.
- **Android MCP tools:** opt in to share the app version and foreground status with a V2 server while the app is visible. This client-hosted tool connection is separate from the server's configured MCP list and resource catalog.
- **V2 request queue:** view pending requests, cancel queued messages, or switch their delivery between queue and steer.

### A Real Terminal

Phone volume-key shortcuts follow Termux: hold **Volume Down** for Ctrl, or **Volume Up** for:

| Key | Action |
| --- | --- |
| W / A / S / D | Up / Left / Down / Right |
| P / N | Page Up / Page Down |
| T / I / E | Tab / Insert / Escape |
| 1–9 / 0 | F1–F9 / F10 |
| H / U / L | `~` / `_` / `\|` |
| B / F / X | Alt+B / Alt+F / Alt+X |
| . | Ctrl+\\ |
| Q / K | Show/hide extra keys (remembered per session) |
| V | Show Android volume controls |

Volume Down also supports Ctrl aliases: `2` → NUL, `3` → Escape, `4` → Ctrl+\\,
`5` → Ctrl+], `6` → Ctrl+^, `7` or `/` → Ctrl+_, and `8` → DEL.

Open an interactive **PTY terminal over WebSocket** without leaving the session.

The session menu's **Terminal** opens one workspace for ordinary workspace PTYs and compatible V2
session-owned persistent PTYs. V2's **New** action explicitly chooses Session or Workspace; V1 creates
a workspace terminal directly. Selecting a persistent terminal requests available input control
without taking it from another client; occupied terminals remain read-only observers. Closing the
viewer detaches this client; explicit removal requires confirmation. History and event logs are
secondary diagnostics, with event logs available through Experimental features.

Wide windows can dock the terminal beside chat with a draggable divider or expand it to the full
workspace. Physical keyboards use terminal escape sequences; Ctrl+Shift+C/V copy and paste,
Ctrl+wheel changes text size, and Shift keeps mouse selection/scrolling local when a TUI captures
the mouse. Extra keys can be toggled and default to hidden with a physical keyboard. Terminal
input honors bracketed-paste mode and requests no keyboard prediction or autocorrection.

| Input | Navigation | Recovery |
| :--- | :--- | :--- |
| Dedicated extra keys, Ctrl/Alt latching, volume-key modifiers, and `Ctrl+Alt+V` paste | Server-scoped terminal tabs, inertial scrollback, pinch zoom, and text selection | Viewport/keyboard-aware resizing, connection status, reconnect, and restart for exited tabs |

### Projects and Sessions

- **Multiple servers:** connect simultaneously, reorder remote cards, and cancel pending connections.
- **Session list:** filter by unread replies or work in progress. Sort by last activity, creation date, title, or unread first. Favorites keep their manual order. Use the list menu for server settings and the chat menu for MCP.
- **Project organization:** search titles, categories and paths, group sessions by project, and revisit recent directories. Collapsed projects show how many sessions have unread replies.
- **Cross-server Favorites:** reorder sessions, filter by custom categories, and keep offline favorites visible.
- **Session tabs:** switch between sessions across servers, pin and reorder tabs, close other tabs or tabs to the right, and restore from a saved history of the last 100 closed tabs. Wide windows use a browser-style strip with hover details and mouse context menus; narrow windows show session tabs in a fullscreen switcher. Ctrl+Tab / Ctrl+Shift+Tab switch tabs, Ctrl+W closes a tab, and Ctrl+Shift+T restores one when connected terminal input does not own focus. Closing tabs never deletes sessions or stops the agent.
- **Session actions:** search source prompts when forking, compact, review, rename, revert, delete, and export JSON. Copy the ID or ordinary server link of the displayed main/child session, or choose In app / External browser for Open in Web. Public Share/Unshare actions are retired.
- **Session archive:** archive a session from its menu and use the archive button in the server session list to browse archived conversations. V2 supports restoring sessions; the inspected V1 HTTP API supports archiving and archive listing, but not restoring. Older servers without the archive-list endpoint report it as unavailable.
- **Worktrees:** use the branch button in the server session list to choose a project, list/create/remove worktrees, or start a session in a checkout. V2 can refresh the server's worktree inventory and queue a session move to another listed project directory or worktree. Removal requires confirmation; V2 requests never force removal of local changes.
- **Worktree options:** V2 creation accepts an optional branch, source checkout and parent directory. V1 supports resetting a non-root worktree to the primary default branch, with confirmation that local and untracked changes will be discarded.
- **Fast history:** show the newest 10 messages first, load the configured history target in the background, and fetch older pages on demand.
- **Draft persistence:** preserve text, attachments, and confirmed file mentions across navigation and app restarts.
- **Read-only subagents:** inspect child-session history and context without unsafe prompt controls.

### Make It Yours

Wide windows use one browser-style tab strip without a duplicate session header. The active session
menu includes app settings and a saved full-width chat toggle. Short windows use a compact composer,
while dialogs and menus adapt to the visible area and keyboard.

In wide mode, settings, sync, diagnostics, release notes, and server/file screens also open as tabs.
The tab-search button sits at the left edge and opens a compact searchable popup rather than taking
over the screen. Page tabs use the same pinning, closing, and saved restoration history as sessions,
but the phone switcher and its history show sessions only. Desktop pages remain saved for wide mode.
The tab strip shrinks tabs to fit before enabling scrolling, and keeps the add button visible.

| Appearance | Interaction | Connections |
| :--- | :--- | :--- |
| Light, dark, system, and true-black AMOLED themes | Adjustable chat and terminal fonts, code wrapping, and compact messages | Reconnect policies, background WakeLock, and keep-screen-on controls |
| Material You dynamic colors on Android 12+ | Configurable haptic duration/amplitude and a test action | Expandable reply previews grouped by project, silent delivery, and inline replies when send confirmation is off |
| **15 languages** | Reasoning expansion, turn dividers, and send confirmation | Local runtime authentication, LAN binding, proxy, and startup settings |

OC Mint Mono is the default palette. Customize individual colors in the theme builder, preview light and dark modes, and export your palette.

Favorites, categories, and session tabs can each be disabled without deleting saved data. Power-related controls are grouped together in Settings. Toggle image compression from the session menu; resolution and quality remain in Settings. AMOLED uses black panels, file tiles, menus, and notification surfaces with contrasting borders.

**Settings → Notifications → Background notifications** controls how session alerts arrive:

- **Automatic** uses encrypted push on registered servers and keeps a live connection for the rest. The connection notification remains while any server needs it.
- **Push only** removes the need for a persistent background connection. Servers that cannot register will not deliver background alerts in this mode.
- **Persistent connection** uses live events without Google Play services.

Push requires a [configured build](push-relay/ANDROID.md), Google Play services, Android notification permission and a server with the experimental push API. Without build configuration, Automatic uses a persistent connection and Push only is unavailable. Replies still need direct access to your server. Voice calls, file transfers and local runtimes have their own background requirements.

**Settings → Advanced → Experimental features** is off by default. Enable it for additional
API-only interfaces such as schedules, artifacts, standalone generation/search,
advanced MCP and diagnostics. Server/version capability checks still apply. Turning it off
preserves open drafts, results and active operations; it cannot override Play's distribution limits.
Local-runtime preferences and controls are Full-only.

<details>
<summary><strong>All supported languages</strong></summary>

English · Russian · German · Spanish · French · Italian · Portuguese (Brazil) · Indonesian · Japanese · Korean · Chinese (Simplified) · Ukrainian · Turkish · Arabic · Polish

Translations are maintained with [Lokit](https://github.com/crim50n/oc-remote/blob/master/lokit.yaml).

</details>

### Sync and Reliability

**Settings sync** works through GitHub Gist, WebDAV, or an Android document provider. Preferences, ordered remote servers, categories, assignments, Favorites, and hidden models travel together. Independent changes merge automatically; overlapping changes offer local/remote choices that retain unrelated edits.

Connection settings save automatically after editing; the automatic-sync switch takes effect immediately.

Encrypted credential sync optionally includes server passwords and API keys saved on the device. Use the same separate passphrase on each device. Provider and MCP credentials managed by OpenCode, account sign-ins, sync transport credentials, and local-runtime configuration are not included. Stop sync on older versions and update all devices before syncing API keys: older versions cannot read snapshots that carry them. To change the passphrase for an existing encrypted key snapshot, sync with the current phrase first, then configure a new, empty destination.

With Gist or a document provider, turn off automatic sync and sync from one device at a time. Simultaneous writes can overwrite changes, including key deletions.

**Offline-aware screens** retain cached content in read-only mode and show connection status. History processing uses response limits and disk-backed handling; diagnostics provide privacy-sanitized logs with export controls. Provider authentication and MCP management are available according to server capabilities.

## Compatibility

OC Remote detects **OpenCode V1 or V2 per connection**.

| Server API | Availability |
| :--- | :--- |
| **V1** | Existing native chat, terminal, session, and server-management workflows |
| **V2** | Initial integration based on `@opencode/cli` **2.0.30**, with newer capabilities checked against **2.2.0** |

> [!NOTE]
> V2 server configuration controls support shell selection and reset; other configuration fields are read-only. Public session sharing is retired in the app; ordinary server links do not publish a session. Full's server GUI bundles must fit the host's supported read-only window API; this is not universal desktop-plugin compatibility. Unsupported forms offer a web-client fallback. Isolated V1 1.19.5/V2 2.2.5 API checks and Android 14 UI tests have passed; real-account OAuth, provider audio and parts of the device lifecycle matrix remain unverified.

Session logs may contain only a synchronized position when the server does not retain event payloads. The standard V2 2.2.5 CLI defaults to this behavior; it does not mean that chat history is missing.

[Known issues](KNOWN_ISSUES.md) · [Release history](https://github.com/crim50n/oc-remote/releases)

## Build from Source

Use **JDK 17** and Android SDK **36**, or open the project in **Android Studio**, sync Gradle, and select a `full` or `play` variant. The project uses AGP **8.10.1** and Gradle **8.11.1**; the full build targets API **34**, and Play targets API **36**. Both require Android **8.0+**.

```bash
# Build development APKs (debug keys; no release credentials needed)
./gradlew :app:assembleFullDebug :app:assemblePlayDebug

# Install either or both debug variants on a connected test device
adb install -r app/build/outputs/apk/full/debug/app-full-universal-debug.apk
adb install -r app/build/outputs/apk/play/debug/app-play-universal-debug.apk

# Run each variant's unit tests and lint
./gradlew :app:testFullDebugUnitTest :app:testPlayDebugUnitTest \
  :app:lintFullDebug :app:lintPlayDebug

# Release artifacts (configure independent signing first)
./gradlew :app:assembleFullRelease :app:bundlePlayRelease :app:assemblePlayRelease

# Local structural validation only; explicitly ignore Play upload-key configuration
./gradlew :app:verifyPlayReleaseNativeAlignment -PplayUnsigned=true
```

For exact release paths, signing inputs, CI smoke builds, and Play Console preparation, see [PLAY_DISTRIBUTION.md](PLAY_DISTRIBUTION.md).

## Feedback and Contributions

Found a bug? [Open an issue](https://github.com/crim50n/oc-remote/issues/new) with your OC Remote version, OpenCode version, Android version, and reproduction steps. Attach a sanitized diagnostic export when possible; never include passwords or API tokens.

Have an improvement in mind? [Browse open pull requests](https://github.com/crim50n/oc-remote/pulls) to avoid duplicate work, keep changes focused, and include tests for behavior changes.

---

<div align="center">

**OC Remote** · Native Android access to your OpenCode servers

[Download](https://github.com/crim50n/oc-remote/releases/latest) · [Report a bug](https://github.com/crim50n/oc-remote/issues) · [Back to top](#oc-remote)

<sub>Source code: <a href="LICENSE">MIT License</a>. The OC Remote name, logo, and app icon are subject to the <a href="TRADEMARKS.md">trademark and branding policy</a>; forks must use a distinct identity.</sub>

</div>
