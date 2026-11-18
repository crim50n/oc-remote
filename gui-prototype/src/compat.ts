// Runtime compatibility, before host/SDK initialization. esbuild's chrome90 target lowers syntax,
// but cannot supply missing Array methods. Keep upstream source untouched.
function findFromEnd(receiver: unknown, predicate: unknown, thisArg: unknown, indexOnly: boolean) {
  if (receiver == null) throw new TypeError('Array search requires a receiver')
  const object = Object(receiver)
  const size = +object.length
  const length = Number.isNaN(size) || size <= 0 ? 0 : Math.min(Math.floor(size), Number.MAX_SAFE_INTEGER)
  if (typeof predicate !== 'function') throw new TypeError('Array search requires a predicate')
  // Visit holes as undefined; capture length once, as required by findLast/findLastIndex.
  for (let index = length - 1; index >= 0; index--) {
    const value = object[index]
    if (Reflect.apply(predicate, thisArg, [value, index, object])) return indexOnly ? index : value
  }
  return indexOnly ? -1 : undefined
}

const methods = {
  findLast(this: unknown, predicate: unknown, thisArg: unknown = undefined) {
    return findFromEnd(this, predicate, thisArg, false)
  },
  findLastIndex(this: unknown, predicate: unknown, thisArg: unknown = undefined) {
    return findFromEnd(this, predicate, thisArg, true)
  },
}
for (const name of ['findLast', 'findLastIndex'] as const) {
  if (typeof Array.prototype[name] === 'function') continue
  Object.defineProperty(Array.prototype, name, { value: methods[name], configurable: true, writable: true })
  if (!Array.prototype[Symbol.unscopables]) {
    Object.defineProperty(Array.prototype, Symbol.unscopables, { value: Object.create(null), configurable: true })
  }
  Array.prototype[Symbol.unscopables][name] = true
}
