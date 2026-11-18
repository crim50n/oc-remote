# Limited WINDOW GUI plugin host

Session menu → **GUI plugin — Prototype** offers **Bundled Context** (a statistics-only upstream
source port) and **Server plugin** (explicit loading of compatible external CommonJS WINDOW
renderers). Both use the actual upstream evaluator, SDK contexts and registry consumers.
This is a deliberately limited renderer host, **not arbitrary full desktop plugin compatibility**.

For a server renderer: choose Server plugin → Refresh server plugin list → select an ID → Open
selected renderer. The list comes from directory-scoped `/api/plugin`; only active, non-builtin
entries advertising `features.gui` with an ID are offered. Open and Reload recheck that catalog,
then read `/api/plugin/gui?id=…` and its location envelope `data: {code, revision, options}`.
Merely opening the dialog, changing mode/selection, reconnecting or resuming never fetches code.
Reload always rereads the opaque revision and creates a fresh realm, even if the revision is equal.

## Reproduce

From `gui-prototype/`, with Node 22 and npm 10:

```sh
npm ci --ignore-scripts
npm run build
npm run build -- --check
npm test
```

From the repository root:

```sh
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest \
  --tests dev.minios.ocremote.data.api.GuiPluginApiTest \
  --tests 'dev.minios.ocremote.ui.screens.guiplugin.*'
```

All npm versions are exact, including Solid 1.9.17 and Effect 4.0.6 from upstream's catalog;
transitives/integrities are pinned in `package-lock.json`. Gradle **never invokes npm**, downloads
JavaScript, or depends on the upstream checkout. The generated offline assets are included under
`app/src/main/assets/gui-prototype/`. `BUILD.json` lists every esbuild production-graph input path
and SHA-256 hashes of generated payload assets; input contents are not hashed there, and the
manifest itself is not self-hashed. Original upstream hashes are in `vendor/SOURCES.json`.
`--check` recompiles and compares bytes without replacing those assets. `NOTICES.txt` embeds the
upstream MIT notice and licenses for every npm package actually included in the production graph.
Test-only happy-dom and Babel/esbuild are not shipped in Android.

## Exact upstream coverage and modifications

Source: <https://github.com/anomalyco/opencode/tree/9bbb8ce18c80f099e0e448775f59d965ead40a21>,
V2 2.2.5. `vendor/SOURCES.json` enumerates **35 source/license files**, original SHA-256 hashes,
and modification flags. **33 files are byte-identical, 2 are intentionally reduced:**

* `packages/gui-plugins/src/context/index.ts`: keep original `Plugin.define` and
  `builtinCatalog`, include English inline only; remove other lazy locale imports.
* `packages/gui-plugins/src/context/tab.tsx`: preserve upstream `Stat` (original lines 19–26),
  context/token/model/cost/message-count calculations and stats array (81–202), formatter and
  equality helper (334–342). Render the original `Stat`/`For` statistics, with a small local grid
  class. Remove raw-message viewer, system-prompt rendering, export, scroll persistence and their
  imports. Unused system-prompt memo remains source-derived but receives no text in this host.

Executed, unchanged upstream plugin source:

* `context/renderer.tsx`: real setup, `onCleanup(onIdle(...))`, lazy tab/preload,
  `ctx.add(Slot)` and `ctx.add(BuiltinPanel)`, tab label and panel JSX with `usePanel`.
* `context/indicator.tsx`: real `SessionContextUsage`, token/usage/cost calculation,
  upstream ProgressCircle, Button, Tooltip/Menu branches and layout toggle action.
* `context/catalog.ts`, `format.ts`, `i18n/en.ts`.
* `packages/client/src/solid/usage.ts`: actual `lastAssistantWithUsage`.

SDK vendor files: `plugin.ts`, `core.ts`, `registries.ts`, `builtin.ts`, `internal.ts`,
`solid.ts`, `reactive.ts`, `host.ts`, `scope.ts`, `modules.ts`. The runtime uses actual upstream
`Plugin.define`, `Registry.define`, Slot/Panel tokens, PluginContext/PanelContext/LifetimeContext,
`usePlugin`, `usePanel`, `createKeyed`, `onIdle`, `builtinCatalog` and `evaluatePluginBundle`
(including Effect schema validation). The rest is tree-shaken; this is a runtime subset, not a
complete distributable TypeScript SDK. No replacement/fake `Plugin.define` exists.

UI vendor graph is only the indicator's Button, ProgressCircle, Tooltip, Menu and their
Icon/artwork/i18n/CSS dependencies, with genuine Kobalte components. All are unchanged.
The raw-message File/Markdown/Accordion/export graph is deliberately not imported.

`vendor.mjs <pinned-checkout>` is a separate, explicit provenance/import tool. It reproduces
the two reductions and imports only the reachable UI source graph. Normal builds need no checkout.

## Host/adapters and genuine execution path

1. `src/plugin.ts` joins upstream built-in declarations and renderer using **upstream**
   `Plugin.define`, then esbuild emits CommonJS. All SDK/Solid/client usage imports are external.
2. `src/host.tsx` provides a fixed module registry of shared singleton Solid/web/store, Effect,
   SDK subset and client usage modules. The build rejects accidentally embedded second copies.
3. **Upstream `evaluatePluginBundle`** evaluates/checks either the bundled source or the external
   response code. Every `main` entry (including a combined setup/main plugin), absent window setup,
   declared desktop OS and nonempty persistent-store declarations are rejected. The bundled
   wrapper joins upstream's separate declarations/window entries; external bundles are passed to
   the same evaluator as received, without rewriting or inventing exports.
4. Setup runs under a Solid owner and the upstream PluginContext. Host `ctx.add` accepts only
   Panel and `session.header` Slot registries and registers idempotent owner cleanup.
5. Real registry consumers render the upstream indicator, tab label and panel, supplying the
   **same** upstream contexts and one selected `MountedSession`-shaped snapshot adapter.
6. Native recompositions push monotonic snapshots; Solid signals update the actual upstream
   calculations/DOM. Indicator clicks toggle the registered panel.
7. `GuiPluginLifetime` invalidates native callback ownership and invokes idempotent teardown
   synchronously from ON_STOP, disable/reload, dismissal or disposal, independently of recomposition.
   Stop also increments a separate generation: stop/start before the next Compose frame still
   creates a new keyed WebView realm and UUID epoch. A delayed onRelease cannot destroy its
   replacement. Disable disposes the owner, withdraws registrations, aborts its signal and cancels
   upstream idle work; pending native callbacks check instance liveness.
   JS rejects wrong-epoch, wrong-session, replayed and post-disable/destroy updates.
8. `GuiPluginController` captures the selected session's exact directory/workspace and monotonic
   location/configuration revisions. They guard protocol negotiation, requests, publication and
   injection. Session/configuration ABA moves invalidate the capture. Close/reopen is required
   after a context/connection change; the directory has no editor or global/cwd fallback. Stop
   cancels reads, drops the bundle and synchronously retires the WebView; resume requires explicit
   Open/Reload for a server plugin. Mode/selection/refresh/disable also withdraw the current realm.

**Workspace-only boundary:** `@opencode/plugin/gui/builtin` is not publicly published upstream.
Here its functions/tokens are vendored from that exact source, shared by the host and bundle.
`BuiltinPanel` is consumed as the upstream public Panel registry (`id="panel"`). The local host
supplies one mobile panel placement, one open tab, toggle/open/state, and snapshot-only catalog
reads/sync promises for Bundled Context only. External renderers use a fixed side placement and
sync requests explicitly fail. It does not emulate the full app layout, client or desktop IPC system.

## External renderer contract (exact supported subset)

* Default CommonJS export must pass upstream `evaluatePluginBundle` and have a synchronous
  WINDOW `setup` returning **only `undefined` or a cleanup function**; async/thenable setup and
  every other return value (including `false`, `0`, `""` and `null`) fail. `Plugin.define` is the
  genuine identity-preserving SDK function, not a host imitation.
* Shared require allowlist: `solid-js`, `solid-js/web`, `solid-js/store`, `effect`,
  `@opencode/plugin/gui`, `@opencode/plugin/gui/builtin`, `@opencode/client/solid`.
  SDK runtime exports are genuine vendored core/registry/Solid/reactive exports. The last module
  contains **usage helpers only**, not the full client package. All other module names fail;
  there are no inert Electron/Node placeholders, dynamic package resolution or remote imports.
* `ctx.id` is exactly the selected server plugin ID (SDK `host.ts` Entry contract), never `context`.
  `ctx.options` is exactly the JSON object from the GUI response (SDK `core.ts` BaseContext and
  PluginOptions contract), recursively frozen. That SDK declares **no per-option schema or
  permission grant**: the host neither invents one nor interprets options as credentials/native
  commands. Built-in options are `{}`. Arbitrary JSON keys, arrays, nulls and own `__proto__` keys
  retain their data semantics. Options may contain server-configured secrets and are intentionally
  given only to the chosen plugin; native client credentials are never merged into them.
* `ctx.signal`, Solid `onCleanup`/returned setup cleanup, `usePlugin` and `usePanel` share actual
  upstream owners/contexts. `ctx.t` supplies inline English literal messages (no interpolation).
* Synchronous setup must register UI. `ctx.add` accepts genuine shared `Slot` tokens at
  `session.header` (ordered) and **at most one** `Panel`/`BuiltinPanel`, with `id: "main"`,
  `region: "side"`, `list` and `render`: these four are the **only allowed Panel fields**.
  A list returns zero or one tab whose only allowed fields are `id: "main"`, string `title`
  and optional function `label` (or `undefined`). Extra fields are rejected by presence, including
  falsy/undefined, non-enumerable and inherited declarations. In particular Panel `wide`,
  `transient`, `mobile` (including drawer views) and lifecycle callbacks are unsupported;
  PanelTab `pinned`, `draggable`, `closable`, `transient`, `fallback`, `missing`, `tabbable`,
  `file`, `group` and `hidden` are unsupported. This strict allowlist applies to remote renderers;
  Bundled Context retains its own upstream presentation hints. Reactive registration accessors/list
  reads and live render effects are supported. Slot input includes session/screen/active/compact;
  label input includes active/preview;
  Panel input includes session/screen/tab. Advanced normalize/close/restore/focus/enter hooks,
  file/group/hidden tabs and other registries fail, rather than being silently implemented as stubs.
* `ctx.sessions.current/list` expose only the selected snapshot session; `ctx.screen.current`
  is the same non-null screen passed to registries, whose file/comment/composer APIs reject access.
  Session supports id/key/visit and a snapshot server with id/connected/data. Paths, directory,
  project/local/background and the rest of MountedSession are **not provided**; reads fail. This is
  a deliberately partial SDK-shaped adapter, not a complete MountedSession/client implementation.
* Snapshot `server.data.session.get/message.list/cost` and
  `server.data.location.provider.list/model.list` read the native projection described below.
  These are bounded loaded-window statistics, not authoritative history or location catalogs.
  Catalog/default/sync/network operations are unavailable to external renderers. `ctx.layout`
  supports only open/toggle/state for `${ctx.id}:main` on that same selected session, without open
  options. `usePanel` exposes side placement, visible/present and open IDs; sidebar/animation APIs
  are unavailable. `ctx.desktop` is undefined per the web SDK contract; main/provide/use, stores,
  native permissions and all other host API properties explicitly fail on access.

Failure poisons the current load even if the plugin catches an unsupported-capability exception.
Registry rendering is staged before publication; setup/evaluation/render errors clear the whole
published contribution root, dispose registrations and abort the lifetime. Later reactive errors
also withdraw the entire UI. Errors use bounded host categories, never raw plugin exception text.

## Snapshot/network boundary

The Android projector explicitly selects session ID/title, connection flag, revert message ID,
up to 256 loaded message IDs/types/timestamps/token counts/costs/model refs, and only those models'
IDs/context limits/cost scalars from the already-loaded native catalog. It never serializes full
DTOs, provider keys/env/options/headers, server URLs/passwords, message content/parts, paths,
error bodies, model variants, another session or child-session history. IDs/title are capped at
256 UTF-16 units. Nonfinite/negative numeric values are normalized. JS independently validates
the nested whitelist and bounds. The title is intentional user data, inserted as text by Solid.

There is **no JavaScript-to-native bridge** and no native method dispatcher. Native pushes JSON
through `evaluateJavascript` to a closed, frozen receiver; JS has no credentials or REST client.
Only four exact asset paths are served; every other
request gets a local 403 with no network fallback. WebView blocks network/file/content/storage,
navigation/new windows, and mixed content. CSP denies connect/frame/form/object/image/font
loads. Bundled Context retains `https://gui-prototype.ocremote.invalid`; every server runtime has
a fresh random `https://gui-<UUID>.invalid` origin. Its HTML response additionally carries **CSP
`sandbox allow-scripts` as an HTTP response header**, without allow-same-origin: the document has
an opaque security origin, no inherited cookies/storage or native permissions, including child
realms. Browser network/storage/native-permission entry points also explicitly reject calls;
console output and arbitrary exception text are suppressed. No WebChrome permission/file handler
or native request dispatcher is installed. CSP/WebView enforcement needs Android engine validation;
happy-dom does not prove browser security-header enforcement.

`unsafe-eval` is necessary for the real upstream CJS evaluator. Code is fetched by native only;
neither it nor options enter HTML, script URLs, assets, saved state, logs or a persistent cache.
Native injects bounded JSON via `JSON.parse(<JSON string literal>)`, escaping U+2028/U+2029, into
the frozen one-way receiver. This preserves quotes, `</script>` and own `__proto__` as data.
Limits: catalog 512 KiB HTTP / 256 rows; bundle envelope 2 MiB HTTP; code 1 MiB UTF-8;
options 32 KiB UTF-8 serialized JSON / 2048 nodes / depth 16; ID 256 UTF-16 units, revision
256 UTF-8 bytes. Whole-response parser additionally limits depth 24, 8192 retained nodes,
1,200,000 retained characters and individual literal length 1 Mi characters, including skipped
structure guards. Invalid UTF-8, duplicates, malformed types, missing envelopes and oversized
values are rejected with detached, payload-free errors. Bounds are rejection limits, never truncation.

The server plugin's code executes JavaScript and DOM in its own WebView; it can render its own
options. This is not a CPU/memory-quota VM, a proof against hostile WebView-engine exploits, or a
way to run arbitrary desktop dependencies. Android network/storage/CSP isolation is the security
boundary, not the shared-module allowlist or a claim that `new Function` lexically hides globals.

## Explicitly unsupported / fidelity limits

* Arbitrary full desktop plugin compatibility, plugin installation/update and automatic execution.
* Electron/Node, main hooks, IPC/contracts, native filesystem/process/shell, browser embeds,
  command/composer/menu/settings registries, persistent stores, full desktop panels/drag/layout.
* Raw messages/system prompt, Markdown/File renderers, session export/save and scroll restoration.
* Complete history/child-family cost, session-created time and exact upstream normalized
  compaction events (Android's flattened history lacks those records). Values are statistics of
  the cached, selected-session window, not authoritative full context/accounting. Missing models
  have unknown limits; missing cost metadata uses an empty cost tier list. No catalog fetch runs.
  Usage for incomplete native assistant records without a model ref is omitted rather than invented.
* Non-English plugin copy (the native Prototype shell is localized via Lokit).

`main` bundles and unknown modules/registries fail explicitly; native capabilities have no
fallback implementations. Enabling here is ephemeral and independent of server plugin settings.
The complete upstream Context plugin is still unsupported: the bundled statistics-only source
port remains available and retains its original fixtures.
