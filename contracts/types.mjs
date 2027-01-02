// Type and field names are validated before any source is emitted.
const simple = {
  string: ['String', 'String', 'string', "typeof $ === 'string'"],
  bool: ['bool', 'Boolean', 'boolean', "typeof $ === 'boolean'"],
  u8: ['u8', 'UByte', 'number', 'integer($) && $ >= 0 && $ <= 255'],
  i64: ['i64', 'Long', 'number', 'integer($)'],
  u64: ['u64', 'ULong', 'number', 'integer($) && $ >= 0'],
  i32: ['i32', 'Int', 'number', 'integer($) && $ >= -2147483648 && $ <= 2147483647'],
  u32: ['u32', 'UInt', 'number', 'integer($) && $ >= 0 && $ <= 4294967295'],
  f64: ['f64', 'Double', 'number', "typeof $ === 'number' && Number.isFinite($)"],
  null: ['()', 'Nothing?', 'null', '$ === null'],
  json: ['serde_json::Value', 'JsonElement', 'JsonValue', 'isJsonValue($)']
}
export function pascal(name) {
  const result = name.split(/[-_]/g).map(x => x.charAt(0).toUpperCase() + x.slice(1)).join('')
  if (!/^[A-Z][A-Za-z0-9]*$/.test(result) || result === 'Self') throw Error('Invalid variant: ' + name)
  return result
}
export function identifier(key) {
  if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(key) || key === '__proto__') throw Error('Invalid field: ' + key)
  return key
}
export function compile(schema) {
  const types = { Empty: {}, ...schema.types }
  function resolve(key) {
    if (key.endsWith('?')) {
      const t = resolve(key.slice(0, -1))
      return {rs: 'Option<' + t.rs + '>', kt: t.kt + '?', ts: t.ts + ' | null',
        test: x => '(' + x + ' === null || (' + t.test(x) + '))'}
    }
    const array = key.endsWith('[]')
    if (array || (key.startsWith('map<') && key.endsWith('>'))) {
      const t = resolve(array ? key.slice(0, -2) : key.slice(4,-1))
      return {
        rs: array ? 'Vec<' + t.rs + '>' : 'std::collections::BTreeMap<String, ' + t.rs + '>',
        kt: array ? 'kotlin.collections.List<' + t.kt + '>' : 'kotlin.collections.Map<String, ' + t.kt + '>',
        ts: array ? 'Array<' + t.ts + '>' : 'Record<string, ' + t.ts + '>',
        test: x => (array ? 'list' : 'dictionary') + '(' + x + ', item => ' + t.test('item') + ')'
      }
    }
    if (Object.hasOwn(simple,key)) {
      const [rs, kt, ts, check] = simple[key]
      return {rs,kt,ts,test: x => check.replaceAll('$', () => x)}
    }
    if (!Object.hasOwn(types,key)) throw Error('Unknown type: ' + key)
    return {rs:key,kt:key,ts:key,test: x => 'is' + key + '(' + x + ')'}
  }
  const definitions = Object.entries(types).map(([name, def]) => {
    if (!/^[A-Z][A-Za-z0-9]*$/.test(name)) throw Error('Invalid type: ' + name)
    if (Array.isArray(def)) {
      if (!def.length || new Set(def.map(pascal)).size !== def.length) throw Error('Invalid enum ' + name)
      return {name, values:def}
    }
    if (typeof def === 'string') return {name, alias:resolve(def)}
    const fields = Object.entries(def).map(([field, wire]) => {
      const optional = field.endsWith('?')
      const key = identifier(optional ? field.slice(0,-1) : field)
      const nullable = wire.endsWith('?')
      return {key, optional, nullable, type:resolve(wire)}
    })
    if (new Set(fields.map(f=>f.key)).size !== fields.length) throw Error('Duplicate field in ' + name)
    return {name,fields}
  })
  const operations = Object.entries(schema.operations ?? {}).map(([key,op])=>{
    const variant = pascal(key)
    identifier(op.mode)
    if (!definitions.find(d => d.name === op.input)?.fields) throw Error('Expected record input: ' + key)
    return {key, variant, mode:op.mode, input:resolve(op.input), output:resolve(op.output)}
  })
  if (new Set(operations.map(o=>o.variant)).size !== operations.length) throw Error('Duplicate operation')
  return {definitions,operations}
}
