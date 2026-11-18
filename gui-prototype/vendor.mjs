// Explicit source import tool, never run by Gradle or by the asset build.
// Usage: node vendor.mjs /path/to/opencode-9bbb8ce18c80f099e0e448775f59d965ead40a21
import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
const root = process.argv[2]
if (!root?.endsWith('opencode-9bbb8ce18c80f099e0e448775f59d965ead40a21')) throw Error('Expected pinned source tree')
const manifest = []
function copy(file, transform = x => x) {
  const original = fs.readFileSync(path.join(root, file), 'utf8')
  const result = transform(original)
  const dest = path.join('vendor', file)
  fs.mkdirSync(path.dirname(dest), { recursive: true })
  fs.writeFileSync(dest, result)
  manifest.push({ file, sha256: crypto.createHash('sha256').update(original).digest('hex'), modified: original !== result })
}
copy('LICENSE')
for (const name of ['plugin', 'core', 'internal', 'solid', 'reactive', 'registries', 'builtin', 'host', 'scope', 'modules']) copy(`packages/plugin/src/gui/${name}.ts`)
for (const name of ['renderer.tsx', 'indicator.tsx', 'catalog.ts', 'format.ts', 'i18n/en.ts']) copy(`packages/gui-plugins/src/context/${name}`)
copy('packages/gui-plugins/src/context/index.ts', source => source.replace(/    am:.*?(?=  \}\),)/s, ''))
copy('packages/gui-plugins/src/context/tab.tsx', source => {
  // Statistics-only source port. Preserve the upstream computations and Stat JSX verbatim.
  const stat = source.slice(source.indexOf('function Stat('), source.indexOf('function RawMessageContent('))
  const body = source.slice(source.indexOf('const emptyMessages:'), source.indexOf('  const exportSession ='))
    .replace('  const system = ctx.system\n', '').replace('  const layout = ctx.layout\n', '')
  return `import { createMemo, For, type JSX } from "solid-js"\nimport { useI18n } from "@opencode/ui/context/i18n"\nimport { lastAssistantWithUsage } from "@opencode/client/solid"\nimport { usePlugin, type MountedSession } from "@opencode/plugin/gui"\nimport type { SessionMessageInfo } from "@opencode/client/promise"\nimport { catalogModel, syncCatalog } from "./catalog"\nimport { createSessionContextFormatter } from "./format"\n\n${stat}${body}\n  return <div data-slot="session-usage-content" class="stats"><For each={stats}>{(stat) => <Stat label={ctx.t(stat.label)} value={stat.value()} />}</For></div>\n}\n\n${source.slice(source.indexOf('function same<T>'))}`
})
copy('packages/client/src/solid/usage.ts')
// Only UI components reached by the unchanged upstream indicator, plus their local graph.
const ui = JSON.parse(fs.readFileSync(path.join(root, 'packages/ui/package.json')))
const seen = new Set()
function resolve(file) {
  for (const ext of ['', '.ts', '.tsx', '.css']) if (fs.existsSync(path.join(root, file + ext))) return file + ext
  throw Error(`Cannot resolve ${file}`)
}
function uiFile(file) {
  file = resolve(file)
  if (seen.has(file)) return
  seen.add(file)
  copy(file)
  const source = fs.readFileSync(path.join(root, file), 'utf8')
  for (const match of source.matchAll(/(?:from\s+|import\s*)["']([^"']+)["']/g)) {
    const name = match[1]
    if (name.startsWith('.')) uiFile(path.join(path.dirname(file), name))
    else if (name.startsWith('@opencode/ui/')) {
      const key = './' + name.slice('@opencode/ui/'.length)
      let target = ui.exports[key]
      if (!target) for (const [pattern, value] of Object.entries(ui.exports)) {
        if (pattern.includes('*') && key.startsWith(pattern.split('*')[0])) {
          target = value.replace('*', key.slice(pattern.split('*')[0].length)); break
        }
      }
      if (!target) throw Error(name)
      uiFile(path.join('packages/ui', target))
    }
  }
}
for (const key of ['button', 'menu', 'tooltip', 'progress-circle', 'context/i18n']) {
  const target = ui.exports['./' + key] ?? './src/context/i18n.tsx'
  uiFile(path.join('packages/ui', target))
}
fs.writeFileSync('vendor/SOURCES.json', JSON.stringify({ repository: 'https://github.com/anomalyco/opencode', sha: '9bbb8ce18c80f099e0e448775f59d965ead40a21', files: manifest }, null, 2) + '\n')
console.log(`Imported ${manifest.length} pinned source files`)
