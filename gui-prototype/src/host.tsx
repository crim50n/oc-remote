import './compat'
import { catchError, createComponent, createMemo, createRoot, createSignal, For, getOwner, onCleanup, Show, useContext } from 'solid-js'
import { render } from 'solid-js/web'
import * as Solid from 'solid-js'
import * as Web from 'solid-js/web'
import * as Store from 'solid-js/store'
import * as Effect from 'effect'
import * as SDK from './sdk'
import * as Builtin from '../vendor/packages/plugin/src/gui/builtin'
import * as Usage from '../vendor/packages/client/src/solid/usage'
import { evaluatePluginBundle } from '../vendor/packages/plugin/src/gui/host'
import { LifetimeContext, PanelContext, PluginContext } from '../vendor/packages/plugin/src/gui/internal'

declare const __PLUGIN_CODE__: string
// Deliberately bounded renderer host. Every module is a genuine shared upstream singleton.
const modules = new Map<string, object>([
  ['solid-js', Solid], ['solid-js/web', Web], ['solid-js/store', Store], ['effect', Effect],
  ['@opencode/plugin/gui', SDK], ['@opencode/plugin/gui/builtin', Builtin], ['@opencode/client/solid', Usage],
])
type Bundle = { id: string; code: string; revision: string; options: Record<string, unknown> }
let checked: ReturnType<typeof evaluatePluginBundle>
let selected: Bundle | undefined
let failure: string | undefined
let mounting = false
function reject(reason: string): never {
  failure = reason
  if (!mounting) { disable(); fail() }
  throw Error('Unsupported or invalid GUI plugin') // Never surface arbitrary plugin exceptions/options.
}
// Missing APIs fail on access, rather than providing inert desktop/native success stubs.
function limited<T extends object>(value: T): T {
  return new Proxy(Object.freeze(value), { get(target, key, receiver) {
    if (typeof key === 'symbol' || Object.hasOwnProperty.call(target, key)) return Reflect.get(target, key, receiver)
    return reject('capability')
  } })
}
// Remote declarations cannot silently opt into unsupported presentation/lifecycle behavior.
// Check property presence, including non-enumerable/inherited fields, rather than truthiness.
function onlyFields(value: any, allowed: string[]): boolean {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return false
  for (let at = value; at !== null && at !== Object.prototype; at = Object.getPrototypeOf(at)) {
    if (Reflect.ownKeys(at).some(key => typeof key !== 'string' || !allowed.includes(key))) return false
  }
  return true
}
function validBundle(value: Bundle): boolean {
  if (!value || Object.keys(value).some(k => !['id', 'code', 'revision', 'options'].includes(k)) ||
    typeof value.id !== 'string' || !value.id || value.id.length > 256 ||
    typeof value.revision !== 'string' || !value.revision || value.revision.length > 256 ||
    typeof value.code !== 'string' || !value.code.trim() || new TextEncoder().encode(value.code).length > 1048576 ||
    !value.options || Array.isArray(value.options) || typeof value.options !== 'object' ||
    new TextEncoder().encode(JSON.stringify(value.options)).length > 32768) return false
  let nodes = 0
  const json = (v: any, depth: number): boolean => {
    if (++nodes > 2048 || depth > 16) return false
    if (v === null || typeof v === 'string' || typeof v === 'boolean') return true
    if (typeof v === 'number') return Number.isFinite(v)
    if (typeof v !== 'object') return false
    if (!Object.values(v).every(child => json(child, depth + 1))) return false
    Object.freeze(v)
    return true
  }
  return json(value.options, 0)
}

// WebView also enforces CSP, exact native asset interception and disabled file/storage/network.
// Hide browser persistence/network entry points before any external code runs; no inherited cookies/logs.
const unavailable = () => reject('capability')
for (const name of ['fetch', 'XMLHttpRequest', 'WebSocket', 'EventSource', 'WebTransport', 'Worker', 'SharedWorker',
  'RTCPeerConnection', 'webkitRTCPeerConnection', 'indexedDB', 'caches', 'localStorage', 'sessionStorage',
  'Notification', 'AudioContext', 'webkitAudioContext', 'SpeechRecognition', 'webkitSpeechRecognition']) {
  Object.defineProperty(window, name, { value: unavailable, writable: false, configurable: false })
}
Object.defineProperty(document, 'cookie', { get: unavailable, set: unavailable, configurable: false })
Object.defineProperty(Document.prototype, 'cookie', { get: unavailable, set: unavailable, configurable: false })
Object.defineProperty(navigator, 'sendBeacon', { value: unavailable, configurable: false })
for (const name of ['geolocation', 'mediaDevices', 'clipboard', 'permissions', 'bluetooth', 'usb', 'serial', 'hid',
  'credentials', 'storage', 'serviceWorker', 'wakeLock', 'share', 'vibrate']) {
  Object.defineProperty(navigator, name, { get: unavailable, configurable: false })
}
Object.defineProperty(window, 'console', { value: Object.freeze(Object.fromEntries(
  ['log', 'info', 'warn', 'error', 'debug', 'trace', 'dir', 'table', 'assert'].map(k => [k, () => {}]))), configurable: false })
type Snapshot = {
  sessionId: string; title: string; connected: boolean; revert?: string;
  messages: Array<any>; models: Array<any>;
}
// Native owns projection and limits. Defense-in-depth: reject unrecognized fields and malformed envelopes.
function valid(s: Snapshot): boolean {
  const keys = (value: object, allowed: string[]) => value && Object.keys(value).every(k => allowed.includes(k))
  const text = (value: unknown) => typeof value === 'string' && value.length <= 256
  const number = (value: unknown) => typeof value === 'number' && Number.isFinite(value) && value >= 0
  return !!s && keys(s, ['sessionId', 'title', 'connected', 'revert', 'messages', 'models']) &&
    text(s.sessionId) && !!s.sessionId && text(s.title) && typeof s.connected === 'boolean' &&
    (s.revert === undefined || text(s.revert)) && Array.isArray(s.messages) && s.messages.length <= 256 &&
    s.messages.every(m => keys(m, ['id', 'type', 'time', 'tokens', 'model', 'cost']) && text(m.id) &&
      ['user', 'assistant'].includes(m.type) && keys(m.time, ['created']) && number(m.time.created) &&
      (m.cost === undefined || number(m.cost)) &&
      (m.model === undefined || (keys(m.model, ['id', 'providerID']) && text(m.model.id) && text(m.model.providerID))) &&
      (m.tokens === undefined || (m.model !== undefined && keys(m.tokens, ['input', 'output', 'reasoning', 'cache']) &&
        ['input', 'output', 'reasoning'].every(k => number(m.tokens[k])) && keys(m.tokens.cache, ['read', 'write']) &&
        number(m.tokens.cache.read) && number(m.tokens.cache.write)))) &&
    Array.isArray(s.models) && s.models.length <= 256 && s.models.every(m =>
      keys(m, ['id', 'providerID', 'context', 'cost']) && text(m.id) && text(m.providerID) && number(m.context) &&
      (m.cost === undefined || (keys(m.cost, ['input', 'output', 'read', 'write']) &&
        ['input', 'output', 'read', 'write'].every(k => number(m.cost[k])))))
}
let dispose: (() => void) | undefined
let epoch: string | undefined
let sequence = -1
let sessionId: string | undefined
let publish: ((s: Snapshot) => void) | undefined
let inspect = () => ({ registrations: 0, aborted: true })
let destroyed = false
const root = document.getElementById('root')!
const status = document.getElementById('status')!
const fail = () => { root.replaceChildren(); document.body.replaceChildren(status, root); status.hidden = false }

function disable() {
  publish = undefined
  const cleanup = dispose
  dispose = undefined
  try { cleanup?.() } catch { failure ??= 'runtime' }
  finally { root.replaceChildren() }
}
function mount(initial: Snapshot) {
  disable()
  const staging = document.createElement('div')
  createRoot(end => catchError(() => {
    // Retain teardown even if synchronous setup/render throws before createRoot returns.
    dispose = end
    const controller = new AbortController()
    onCleanup(() => controller.abort())
    const [snapshot, setSnapshot] = createSignal(initial)
    const [contributions, setContributions] = createSignal<Array<{ token: string; read: () => any }>>([])
    const [opened, setOpened] = createSignal(true)
    publish = s => setSnapshot(s)
    const data = {
      session: {
        get: (id: string) => id === sessionId ? { title: snapshot().title, revert: snapshot().revert ? { messageID: snapshot().revert } : undefined, time: {} } : undefined,
        message: { list: (id: string) => id === sessionId ? snapshot().messages : [] },
        cost: (id: string) => id === sessionId ? snapshot().messages.reduce((sum, m) => sum + (m.cost ?? 0), 0) : 0,
      },
      location: {
        // No fetch: catalogs are the same selected-session immutable native projection.
        syncInfo: async () => {}, default: () => undefined,
        provider: { sync: async () => {}, list: () => [...new Set(snapshot().models.map(m => m.providerID))].map(id => ({ id, name: id })) },
        model: { sync: async () => {}, list: () => snapshot().models.map(m => ({ ...m, name: m.id, limit: { context: m.context },
          cost: m.cost ? [{ input: m.cost.input, output: m.cost.output, cache: { read: m.cost.read, write: m.cost.write } }] : [],
        })) },
      },
    }
    const sessionValue = { id: sessionId, key: 'selected-session', visit: Object.freeze({}),
      server: limited({ id: 'snapshot', get connected() { return snapshot().connected }, data }) }
    const session = selected ? limited(sessionValue) : sessionValue
    const screen = limited({}) // Non-null per SDK; file/comment/composer are explicitly unavailable.
    const unsupported = () => reject('capability')
    const layoutTarget = (key: string, ref: unknown) => {
      if (selected && (key !== `${selected.id}:main` || ref !== session)) unsupported()
    }
    if (selected) {
      data.location.syncInfo = unsupported
      data.location.default = unsupported
      data.location.provider.sync = unsupported
      data.location.model.sync = unsupported
    }
    const ctx = limited({
      id: selected?.id ?? 'context', options: selected?.options ?? Object.freeze({}), signal: controller.signal, desktop: undefined,
      t: (key: string, args?: unknown) => { if (args !== undefined) unsupported(); return checked.definition.i18n?.en[key] ?? key },
      onCleanup, main: unsupported, provide: unsupported, use: unsupported,
      sessions: limited({ current: () => session, list: () => [session] }),
      screen: limited({ current: () => screen }),
      layout: limited({
        toggle: (key: string, ref: unknown) => { layoutTarget(key, ref); setOpened(v => !v) },
        open: (key: string, ref: unknown, options?: unknown) => { layoutTarget(key, ref); if (options !== undefined) unsupported(); setOpened(true) },
        state: (key: string, ref: unknown) => { layoutTarget(key, ref); return opened() ? 'visible' : 'closed' },
      }),
      add(token: { kind: string; id: string }, item: any) {
        if (!getOwner()) throw Error('Registration requires Solid owner')
        const lifetime = useContext(LifetimeContext)
        if (controller.signal.aborted || lifetime?.ended) return () => {}
        if (token !== SDK.Slot && token !== SDK.Panel && token !== Builtin.BuiltinPanel) reject('registry')
        if (selected && token.id === 'panel' && Solid.untrack(contributions).some(row => row.token === 'panel')) reject('registry')
        const source = typeof item === 'function' ? createMemo(item) : () => item
        const read = () => {
          const value = source()
          if (!value || typeof value.render !== 'function') reject('registry')
          if (token.id === 'slot' && value.at !== 'session.header') reject('registry')
          if (token.id === 'panel' && (value.region !== 'side' || typeof value.list !== 'function' ||
            (selected && (value.id !== 'main' || !onlyFields(value, ['id', 'region', 'list', 'render']))))) reject('registry')
          return value
        }
        read()
        const entry = { token: token.id, read }
        setContributions(rows => [...rows, entry])
        let removed = false
        const remove = () => {
          if (removed) return
          removed = true
          setContributions(rows => rows.filter(row => row !== entry))
        }
        onCleanup(remove)
        return remove
      },
    })
    inspect = () => ({ registrations: contributions().length, aborted: controller.signal.aborted })
    const frame = limited({ placement: () => selected ? 'side' : 'mobile', visible: opened, present: opened, open: () => ['main'] })
    // Setup and all registry consumers share the *upstream* PluginContext and PanelContext instances.
    createComponent(PluginContext.Provider, { value: ctx as never, get children() {
      const cleanup = Solid.untrack(() => checked.setup?.(ctx as never))
      if (cleanup !== undefined && typeof cleanup !== 'function') throw Error('Setup must return undefined or a cleanup function')
      if (typeof cleanup === 'function') onCleanup(cleanup)
      if (failure) reject(failure)
      onCleanup(render(() => <>
        <header data-consumer="slot"><For each={contributions().filter(r => r.token === SDK.Slot.id)
          .sort((a, b) => (a.read().order ?? 0) - (b.read().order ?? 0))}>{entry =>
          <Show when={entry.read()} keyed>{slot => slot.render({ session, screen, active: true, compact: false })}</Show>
        }</For></header>
        <Show when={opened()}><For each={contributions().filter(r => r.token === SDK.Panel.id)}>{entry =>
          <Show when={entry.read()} keyed>{panel => {
          const tabs = createMemo(() => {
            const listed = panel.list({ session, screen, open: ['main'] })
            if (!Array.isArray(listed) || listed.length > 16 || selected && (listed.length > 1 || listed.some(tab =>
              !onlyFields(tab, ['id', 'title', 'label']) || tab.id !== 'main' || typeof tab.title !== 'string' ||
              tab.label !== undefined && typeof tab.label !== 'function'))) reject('registry')
            return listed
          })
          return <For each={tabs()}>{tab => <section data-consumer="panel">
            <div class="tab">{tab.label ? tab.label({ session, active: true, preview: false }) : tab.title}</div>
            <PanelContext.Provider value={frame as never}>{panel.render({ session, screen, tab })}</PanelContext.Provider>
          </section>}</For>
        }}</Show>}</For></Show>
      </>, staging))
      return undefined
    } })
    return end
  }, () => { failure ??= 'runtime'; if (!mounting) { disable(); fail() } }))
  if (failure) reject(failure)
  if (selected && inspect().registrations === 0) reject('registry')
  root.replaceChildren(staging)
}
// One-way native push only; no addJavascriptInterface, host IPC, credentials, URLs or native call dispatcher.
const api = {
  start(generation: string, initial: Snapshot, bundle?: Bundle) {
    if (destroyed || epoch !== undefined || typeof generation !== 'string' || !valid(initial)) return false
    epoch = generation; sessionId = initial.sessionId; sequence = 0
    mounting = true
    try {
      if (bundle !== undefined && !validBundle(bundle)) reject('envelope')
      selected = bundle
      checked = evaluatePluginBundle(bundle?.code ?? __PLUGIN_CODE__, {
        process: 'window', require(name) {
          const module = modules.get(name)
          if (!module) reject('module')
          return module
        },
      })
      if (checked.main || !checked.setup) reject('main')
      if (checked.definition.os || Object.keys(checked.definition.stores ?? {}).length) reject('capability')
      mount(initial)
      status.hidden = true
      return true
    } catch { failure ??= 'runtime'; disable(); fail(); return false }
    finally { mounting = false }
  },
  update(generation: string, nextSequence: number, next: Snapshot) {
    if (destroyed || generation !== epoch || !publish || !Number.isSafeInteger(nextSequence) || nextSequence <= sequence || !valid(next) || next.sessionId !== sessionId) return false
    sequence = nextSequence
    try { publish(next); return !failure && !!publish } catch { failure ??= 'runtime'; disable(); fail(); return false }
  },
  disable,
  destroy() { disable(); destroyed = true; epoch = undefined; sessionId = undefined; selected = undefined },
  failure: () => failure,
  inspect: () => inspect(),
}
Object.defineProperty(window, 'OCPrototype', { value: Object.freeze(api) })
window.addEventListener('pagehide', () => api.destroy(), { once: true })
window.addEventListener('error', event => { event.preventDefault(); failure ??= 'runtime'; disable(); fail() })
window.addEventListener('unhandledrejection', event => { event.preventDefault(); failure ??= 'runtime'; disable(); fail() })
