import fs from 'node:fs/promises'
import path from 'node:path'
import crypto from 'node:crypto'
import { build, transform } from 'esbuild'
import { transformAsync } from '@babel/core'
const out = '../app/src/main/assets/gui-prototype'
const base = path.resolve('.')
const aliases = {
  '@opencode/plugin/gui': 'src/sdk.ts',
  '@opencode/plugin/gui/builtin': 'vendor/packages/plugin/src/gui/builtin.ts',
  '@opencode/client/solid': 'vendor/packages/client/src/solid/usage.ts',
  '@opencode/ui/button': 'vendor/packages/ui/src/actions/button/button.tsx',
  '@opencode/ui/menu': 'vendor/packages/ui/src/navigation/menu/menu.tsx',
  '@opencode/ui/tooltip': 'vendor/packages/ui/src/overlays/tooltip/tooltip.tsx',
  '@opencode/ui/progress-circle': 'vendor/packages/ui/src/feedback/progress-circle/progress-circle.tsx',
  '@opencode/ui/icon': 'vendor/packages/ui/src/icons/icon/icon.tsx',
  '@opencode/ui/context/i18n': 'vendor/packages/ui/src/context/i18n.tsx',
}
const solid = {
  name: 'solid', setup(builder) {
    builder.onLoad({ filter: /\.tsx$/ }, async ({ path: file }) => {
      const stripped = await transform(await fs.readFile(file, 'utf8'), { loader: 'tsx', jsx: 'preserve', target: 'esnext' })
      const result = await transformAsync(stripped.code, {
        filename: file, babelrc: false, configFile: false,
        presets: [['babel-preset-solid', { generate: 'dom', hydratable: false }]],
      })
      return { contents: result.code, loader: 'ts', resolveDir: path.dirname(file) }
    })
  },
}
const options = {
  bundle: true, write: false, minify: true, target: 'chrome90', conditions: ['browser'],
  plugins: [solid], legalComments: 'inline',
  alias: Object.fromEntries(Object.entries(aliases).map(([k, v]) => [k, path.join(base, v)])),
  define: { 'process.env.NODE_ENV': '"production"' }, metafile: true,
}
// All Solid imports and SDK contexts cross this boundary via one shared module registry.
const shared = ['solid-js', 'solid-js/web', 'solid-js/store', '@opencode/plugin/gui', '@opencode/plugin/gui/builtin', '@opencode/client/solid', 'effect']
const plugin = await build({ ...options,
  alias: Object.fromEntries(Object.entries(options.alias).filter(([name]) => !shared.includes(name))),
  entryPoints: ['src/plugin.ts'], outfile: 'context.cjs', format: 'cjs', external: shared })
if (Object.keys(plugin.metafile.inputs).some(f => f === 'src/sdk.ts' || f.includes('packages/plugin/src/gui/') || f.includes('node_modules/solid-js/'))) {
  throw Error('Plugin must use shared singleton SDK/Solid modules, not embed a second copy')
}
const code = plugin.outputFiles.find(f => f.path.endsWith('.cjs')).text
const host = await build({ ...options, entryPoints: ['src/host.tsx'], outfile: 'host.js', format: 'iife',
  banner: { js: '"use strict";' }, // Preserve ESM strict receiver semantics in the classic-script asset.
  define: { ...options.define, __PLUGIN_CODE__: JSON.stringify(code) } })
await fs.mkdir(out, { recursive: true })
const assets = new Map()
for (const f of host.outputFiles) assets.set(path.basename(f.path), f.contents)
assets.set('plugin.css', plugin.outputFiles.find(f => f.path.endsWith('.css'))?.contents ?? new Uint8Array())
assets.set('index.html', await fs.readFile('src/index.html'))
assets.set('layout.css', await fs.readFile('src/layout.css'))
// Include licenses from every package actually present in the production graph, not dev tooling.
const inputs = [...Object.keys(host.metafile.inputs), ...Object.keys(plugin.metafile.inputs)]
const packages = new Set(inputs.filter(f => f.startsWith('node_modules/')).map(f => {
  const p = f.split('/'); return p[1].startsWith('@') ? p.slice(0, 3).join('/') : p.slice(0, 2).join('/')
}))
let notices = `OpenCode context statistics prototype\nSource SHA 9bbb8ce18c80f099e0e448775f59d965ead40a21\n\n${await fs.readFile('vendor/LICENSE', 'utf8')}\n`
for (const pkg of [...packages].sort()) {
  const names = await fs.readdir(pkg)
  const license = names.find(n => /^licen[cs]e(?:\.md|\.txt)?$/i.test(n))
  if (!license) throw Error(`Missing license: ${pkg}`)
  notices += `\n--- ${pkg} ---\n${await fs.readFile(path.join(pkg, license), 'utf8')}\n`
}
assets.set('NOTICES.txt', Buffer.from(notices))
assets.set('BUILD.json', Buffer.from(JSON.stringify({
  source: '9bbb8ce18c80f099e0e448775f59d965ead40a21',
  assets: Object.fromEntries([...assets].map(([name, data]) => [name, crypto.createHash('sha256').update(data).digest('hex')])),
  productionInputs: [...new Set(inputs)].sort(),
}, null, 2) + '\n'))
for (const [name, contents] of assets) {
  if (process.argv.includes('--check')) {
    if (!Buffer.from(contents).equals(await fs.readFile(path.join(out, name)))) throw Error(`Stale generated asset: ${name}`)
  } else await fs.writeFile(path.join(out, name), contents)
}
console.log(`Built ${assets.size} offline assets; CJS plugin ${Buffer.byteLength(code)} bytes; host ${assets.get('host.js').length} bytes`)
