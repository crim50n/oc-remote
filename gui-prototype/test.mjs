// Focused DOM fixture: executes the exact checked-in production host/CJS plugin, not a UI substitute.
import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import { Window } from 'happy-dom'
const code = await fs.readFile('../app/src/main/assets/gui-prototype/host.js', 'utf8')
const snapshot = (input = 120) => ({
  sessionId: 'selected', title: 'Fixture session', connected: true,
  messages: [{ id: 'm1', type: 'assistant', time: { created: 1 }, model: { id: 'fixture', providerID: 'local' },
    tokens: { input, output: 20, reasoning: 0, cache: { read: 0, write: 0 } }, cost: 0.25 }],
  models: [{ id: 'fixture', providerID: 'local', context: 1000 }],
})
async function boot(epoch, withoutSearchMethods = false) {
  const window = new Window({ url: 'https://gui-prototype.ocremote.invalid/index.html' })
  window.document.body.innerHTML = '<p id="status">…</p><main id="root"></main>'
  window.console = console
  window.fetch = () => { throw Error('Unexpected JS network access') }
  window.XMLHttpRequest = class { constructor() { throw Error('Unexpected XHR') } }
  window.WebSocket = class { constructor() { throw Error('Unexpected socket') } }
  const originalFindLast = window.eval('Array.prototype.findLast')
  if (withoutSearchMethods) {
    window.eval('delete Array.prototype.findLast; delete Array.prototype.findLastIndex')
    assert.equal(window.eval('Array.prototype.findLast'), undefined)
    assert.equal(window.eval('Array.prototype.findLastIndex'), undefined)
  }
  window.eval(code)
  if (!withoutSearchMethods) assert.equal(window.eval('Array.prototype.findLast'), originalFindLast, 'native method retained')
  // The legacy fixture must use arrays from the WebView-like realm, not Node's intact prototypes.
  const local = data => window.eval(`JSON.parse(${JSON.stringify(JSON.stringify(data))})`)
  const api = window.OCPrototype
  assert.ok(api, 'production host initialized')
  const started = api.start(epoch, local(snapshot()))
  assert.equal(started, true, `real evaluatePluginBundle + setup succeeds (${api.failure()})`)
  await new Promise(r => setTimeout(r, 30))
  return { window, api, local, text: () => window.document.getElementById('root').textContent }
}
const { window, api, text } = await boot('generation-1')
assert.deepEqual({ ...api.inspect() }, { registrations: 2, aborted: false }, 'actual Slot and Panel registered')
assert.ok(window.document.querySelector('[data-consumer="slot"] button'), 'upstream SessionContextUsage rendered')
assert.ok(window.document.querySelector('[data-consumer="panel"] [data-slot="session-usage-content"]'), 'upstream lazy tab rendered through registry')
assert.ok(text().includes('140'), text())
assert.ok(text().includes('14%'), text())
assert.equal(api.update('generation-1', 1, snapshot(380)), true)
await new Promise(r => setTimeout(r, 20))
assert.ok(text().includes('400'), 'live input changed upstream token calculation')
assert.ok(text().includes('40%'), 'live catalog/usage calculation')
assert.equal(api.update('old-generation', 99, snapshot(1)), false)
assert.equal(api.update('generation-1', 1, snapshot(1)), false, 'replayed sequence rejected')
assert.equal(api.update('generation-1', 2, { ...snapshot(), sessionId: 'other' }), false)
assert.equal(api.update('generation-1', 2, { ...snapshot(), password: 'never' }), false)
const bad = snapshot(); bad.messages[0].tokens.cache.secret = 'never'
assert.equal(api.update('generation-1', 2, bad), false, 'nested whitelist')
assert.equal(api.update('generation-1', 2, { ...snapshot(380), title: '<img src="https://secret.invalid">' }), true)
assert.equal(window.document.querySelector('#root img'), null, 'untrusted title is text, not executable markup')
const button = window.document.querySelector('[data-consumer="slot"] button')
button.click()
assert.equal(window.document.querySelector('[data-consumer="panel"]'), null, 'genuine indicator toggles registered panel')
button.click()
await new Promise(r => setTimeout(r, 20))
assert.ok(window.document.querySelector('[data-consumer="panel"]'))
api.disable()
assert.equal(api.inspect().registrations, 0)
assert.equal(api.inspect().aborted, true)
assert.equal(api.update('generation-1', 3, snapshot()), false)
assert.equal(text(), '')
await new Promise(r => setTimeout(r, 250))
assert.equal(text(), '', 'idle/lazy completion cannot remount disabled plugin')
api.destroy()
assert.equal(api.start('generation-2', snapshot()), false, 'destroy terminal')
await window.happyDOM.close()
// Native reload destroys old WebView, creates a new realm and epoch.
const reloaded = await boot('generation-2')
assert.equal(reloaded.api.update('generation-1', 100, snapshot()), false)
reloaded.api.destroy()
assert.equal(reloaded.api.inspect().registrations, 0)
await reloaded.window.happyDOM.close()
// Execute the exact production assets with both newer Array methods missing *before initialization*.
const legacy = await boot('compat-generation', true)
assert.equal(legacy.api.inspect().registrations, 2)
assert.ok(legacy.window.document.querySelector('[data-consumer="slot"] button').textContent.includes('140'), 'compat upstream indicator')
assert.ok(legacy.window.document.querySelector('[data-slot="session-usage-content"]').textContent.includes('14%'), 'compat upstream lazy statistics tab')
assert.equal(legacy.api.update('compat-generation', 1, legacy.local(snapshot(380))), true)
await new Promise(r => setTimeout(r, 20))
assert.ok(legacy.window.document.querySelector('[data-consumer="slot"] button').textContent.includes('400'), 'compat live indicator')
assert.ok(legacy.text().includes('40%'), 'compat live statistics')
assert.equal(legacy.window.eval(`JSON.stringify((() => {
  const seen = [], values = [1, 2, 3], receiver = {};
  const found = values.findLastIndex(function (value, index, array) {
    if (index === 2) { array.push(4); delete array[1]; }
    seen.push([value ?? null, index, array === values, this === receiver]);
    return value === undefined;
  }, receiver);
  return { found, seen };
})())`), JSON.stringify({ found: 1, seen: [[3, 2, true, true], [null, 1, true, true]] }), 'holes, thisArg, length snapshot, mutation')
assert.equal(legacy.window.eval('Array.prototype.findLast.call({ 0: "first", 1: "last", length: 2.8 }, () => true)'), 'last', 'generic array-like and ToLength')
assert.equal(legacy.window.eval('[1, 2].findLast(() => false)'), undefined)
assert.equal(legacy.window.eval('[1, 2].findLastIndex(() => false)'), -1)
assert.equal(legacy.window.eval('Object.getOwnPropertyDescriptor(Array.prototype, "findLast").enumerable'), false)
assert.equal(legacy.window.eval('Array.prototype[Symbol.unscopables].findLastIndex'), true)
assert.throws(() => legacy.window.eval('Array.prototype.findLast.call(null, () => true)'), /receiver/)
assert.throws(() => legacy.window.eval('[1].findLastIndex(null)'), /predicate/)
legacy.api.destroy()
assert.equal(legacy.api.inspect().registrations, 0)
await legacy.window.happyDOM.close()
console.log('PASS: real upstream CJS evaluation, singleton SDK/Solid, setup, Slot+Panel renders, live stats, toggle, whitelist, sequence/session/generation guards, disable/idle/destroy/reload cleanup; missing findLast/findLastIndex production-runtime compatibility')

// External CommonJS response, not the built-in source port. It must import the genuine host SDK.
const external = `
const { Plugin, Panel, Slot, usePlugin, usePanel } = require('@opencode/plugin/gui');
const { createEffect, onCleanup } = require('solid-js');
module.exports.default = Plugin.define({
  setup(ctx) {
    if (ctx.id !== 'fixture.external' || ctx.options.nested.flag !== true || ctx.options.array[1] !== null ||
        ctx.options['__proto__'].marker !== 'own-key' || !Object.isFrozen(ctx.options.nested)) throw Error('options contract');
    const session = ctx.sessions.current();
    if (ctx.screen.current() == null || session.id !== 'selected') throw Error('selected session contract');
    window.fixtureLifecycle = { cleanup: 0, aborted: false };
    ctx.signal.addEventListener('abort', () => window.fixtureLifecycle.aborted = true);
    onCleanup(() => window.fixtureLifecycle.cleanup++);
    ctx.add(Slot, { at: 'session.header', render(input) {
      if (usePlugin() !== ctx || input.session !== session || input.screen !== ctx.screen.current() || !input.active) throw Error('singleton/context');
      const el = document.createElement('strong');
      createEffect(() => el.textContent = ctx.options.label + ' / ' + input.session.server.data.session.get(input.session.id).title);
      return el;
    }});
    ctx.add(Panel, { id: 'main', region: 'side', list(input) {
      if (input.screen !== ctx.screen.current() || !input.open.includes('main')) throw Error('panel input');
      return [{ id: 'main', title: 'External panel', label(state) {
        if (!state.active || state.preview) throw Error('tab label'); return 'Actual registered tab';
      }}];
    }, render(props) {
      if (usePlugin() !== ctx || usePanel().placement() !== 'side' || props.screen !== ctx.screen.current()) throw Error('panel context');
      const el = document.createElement('article');
      createEffect(() => el.textContent = String(props.session.server.data.session.message.list(props.session.id)[0].tokens.input));
      return el;
    }});
  }
});`
const externalBundle = (source = external) => JSON.parse(JSON.stringify({
  id: 'fixture.external', revision: 'r1', code: source,
  options: JSON.parse('{"label":"</script><img src=https://secret.invalid>\\u2028quoted\\\"", "nested":{"flag":true},"array":[1,null],"__proto__":{"marker":"own-key"}}'),
}))
async function externalRealm(source = external, expected = true, reason) {
  const window = new Window({ url: 'https://gui-prototype.ocremote.invalid/index.html' })
  window.document.body.innerHTML = '<p id="status">Unsupported renderer; reload or select a compatible plugin.</p><main id="root"></main>'
  window.eval(code)
  const api = window.OCPrototype
  const bundle = externalBundle(source)
  // Same JSON.parse-of-JSON-string data boundary as native, never insert source into HTML or an object literal.
  const result = window.eval(`window.OCPrototype.start('external-epoch',JSON.parse(${JSON.stringify(JSON.stringify(snapshot()))}),JSON.parse(${JSON.stringify(JSON.stringify(bundle))}))`)
  assert.equal(result, expected, `external production loader (${api.failure()})`)
  if (reason) assert.equal(api.failure(), reason)
  if (!expected) {
    assert.equal(window.document.querySelector('#root').textContent, '', 'failed plugin publishes no partial UI')
    assert.equal(window.document.getElementById('status').hidden, false)
    assert.equal(api.update('external-epoch', 1, snapshot()), false)
  }
  return { window, api }
}
const remote = await externalRealm()
assert.equal(remote.api.inspect().registrations, 2)
assert.ok(remote.window.document.querySelector('[data-consumer="slot"] strong').textContent.includes('</script><img'))
assert.equal(remote.window.document.querySelector('#root img'), null)
assert.equal(remote.window.document.querySelector('article').textContent, '120')
assert.equal(remote.api.update('external-epoch', 1, { ...snapshot(900), title: 'Live changed title' }), true)
assert.ok(remote.window.document.querySelector('strong').textContent.includes('Live changed title'))
assert.equal(remote.window.document.querySelector('article').textContent, '900')
remote.api.disable()
assert.equal(remote.api.inspect().registrations, 0)
assert.equal(remote.window.fixtureLifecycle.cleanup, 1)
assert.equal(remote.window.fixtureLifecycle.aborted, true)
remote.api.destroy()
assert.equal(remote.window.fixtureLifecycle.cleanup, 1, 'idempotent owner teardown')
await remote.window.happyDOM.close()

for (const [source, reason] of [
  [`require('unknown-secret-module'); ${external}`, 'module'],
  [`require('node:fs'); ${external}`, 'module'],
  [`require('electron'); ${external}`, 'module'],
  [`const {Plugin}=require('@opencode/plugin/gui'); module.exports=Plugin.define({main(){}})`, 'main'],
  [external.replace('setup(ctx) {', 'main(){}, setup(ctx) {'), 'main'],
  [external.replace("ctx.add(Panel,", "ctx.add(require('@opencode/plugin/gui').Command,"), 'registry'],
  [external.replace("at: 'session.header'", "at: 'window.bottom'"), 'registry'],
  [external.replace('setup(ctx) {', 'setup(ctx) { try { ctx.system.copy("secret"); } catch {}'), 'capability'],
  [external.replace('setup(ctx) {', 'setup(ctx) { document.cookie = "secret=value";'), 'capability'],
  [external.replace('setup(ctx) {', 'setup(ctx) { fetch("https://secret.invalid");'), 'capability'],
  [external.replace('setup(ctx) {', 'setup(ctx) { navigator.mediaDevices.getUserMedia({audio:true});'), 'capability'],
  [`const {Plugin}=require('@opencode/plugin/gui'); module.exports=Plugin.define({setup(){}})`, 'registry'],
  [external.replace('setup(ctx) {', 'stores: { prefs: { scope: "global", schema: require("effect").Schema.String } }, setup(ctx) {'), 'capability'],
  [external.replace('setup(ctx) {', 'os: ["linux"], setup(ctx) {'), 'capability'],
]) {
  const failed = await externalRealm(source, false, reason)
  assert.equal(failed.api.inspect().registrations, 0)
  failed.api.destroy()
  await failed.window.happyDOM.close()
}

// The remote subset rejects unsupported declarations by presence, even when falsy or undefined.
// A valid Slot is registered before each invalid Panel/tab; rejection must withdraw that Slot too.
async function rejectedContract(source, reason, label) {
  const failed = await externalRealm(source, false, reason)
  assert.equal(failed.api.inspect().registrations, 0, `${label}: no partial registrations`)
  assert.equal(failed.api.inspect().aborted, true, `${label}: signal aborted`)
  assert.equal(failed.window.fixtureLifecycle.cleanup, 1, `${label}: owner disposed`)
  assert.equal(failed.window.document.querySelector('#root').childElementCount, 0, `${label}: no partial DOM`)
  failed.api.destroy()
  assert.equal(failed.window.fixtureLifecycle.cleanup, 1, `${label}: cleanup remains idempotent`)
  await failed.window.happyDOM.close()
}
for (const field of ['wide', 'transient', 'mobile', 'normalize', 'close', 'closed', 'restore', 'focus', 'enter', 'unknown']) {
  for (const value of ['false', 'undefined']) {
    await rejectedContract(external.replace("region: 'side', list(input)", `region: 'side', ${field}: ${value}, list(input)`),
      'registry', `Panel ${field}=${value}`)
  }
}
await rejectedContract(external.replace("region: 'side', list(input)",
  "region: 'side', mobile: {title:'Drawer',order:0,kind:'drawer'}, list(input)"), 'registry', 'Panel mobile drawer')
for (const field of ['pinned', 'draggable', 'closable', 'transient', 'fallback', 'missing', 'tabbable', 'group', 'file', 'hidden', 'unknown']) {
  for (const value of ['false', 'undefined']) {
    await rejectedContract(external.replace("title: 'External panel', label(state)", `title: 'External panel', ${field}: ${value}, label(state)`),
      'registry', `PanelTab ${field}=${value}`)
  }
}
await rejectedContract(external.replace("return [{ id: 'main'", "return [Object.defineProperty({ id: 'main'")
  .replace('      }}];', "      }}, 'pinned', {value:undefined})];"), 'registry', 'PanelTab non-enumerable field')
await rejectedContract(external.replace("return [{ id: 'main', title: 'External panel', label(state)",
  "return [{ __proto__: {hidden:false}, id: 'main', title: 'External panel', label(state)"),
  'registry', 'PanelTab inherited unsupported field')
await rejectedContract(external.replace("ctx.add(Panel, { id: 'main'", "ctx.add(Panel, Object.defineProperty({ id: 'main'")
  .replace('    }});\n  }\n});', "    }}, 'wide', {value:undefined}));\n  }\n});"), 'registry', 'Panel non-enumerable field')
for (const value of ['false', '0', "''", 'null']) {
  await rejectedContract(external.replace('  }\n});', `    return ${value};\n  }\n});`), 'runtime', `setup return ${value}`)
}
const withCleanup = await externalRealm(external.replace('  }\n});',
  '    return () => { window.fixtureReturnedCleanup = (window.fixtureReturnedCleanup ?? 0) + 1 };\n  }\n});'))
withCleanup.api.destroy()
assert.equal(withCleanup.window.fixtureReturnedCleanup, 1, 'function setup return remains supported')
await withCleanup.window.happyDOM.close()
console.log('PASS: strict remote Panel/PanelTab field allowlists, falsy/undefined declarations, invalid falsy setup returns, no partial DOM/registrations and cleanup/abort; returned function cleanup supported')

const broken = await externalRealm(external.replace('String(props.session.server.data.session.message.list(props.session.id)[0].tokens.input)',
  '(() => { const n = props.session.server.data.session.message.list(props.session.id)[0].tokens.input; if(n > 500) ctx.system.copy("secret"); return String(n) })()'))
broken.api.update('external-epoch', 1, snapshot(900))
assert.equal(broken.window.document.querySelector('#root').textContent, '', 'late capability failure withdraws all contributions')
assert.equal(broken.api.inspect().registrations, 0)
assert.equal(broken.window.fixtureLifecycle.aborted, true)
broken.api.destroy()
await broken.window.happyDOM.close()
console.log('PASS: external production CJS loader, genuine Plugin.define/SDK singleton, id/options/context, Panel+Slot, live snapshots, cleanup, unknown/Node/Electron/main/registry/capability/store/OS failures without partial UI')
