import { pascal } from './types.mjs'

const q = JSON.stringify
const declaration = '#[derive(Clone, Debug, serde::Serialize, serde::Deserialize)]'
const rustKeywords = new Set('as async await break const continue crate dyn else enum extern false fn for gen if impl in let loop match mod move mut pub ref return self static struct super trait true type unsafe use where while yield try abstract become box do final macro override priv typeof unsized virtual'.split(' '))

export function rust({definitions,operations}) {
  let code = ''
  for (const {name,fields,values,alias} of definitions) {
    if (alias) { code += 'pub type ' + name + ' = ' + alias.rs + ';\n\n'; continue }
    code += declaration + '\n'
    if (values) {
      code += 'pub enum ' + name + ' {\n'
      for (const v of values) code += '    #[serde(rename = ' + q(v) + ')]\n    ' + pascal(v) + ',\n'
    } else {
      code += '#[serde(deny_unknown_fields)]\npub struct ' + name + ' {\n'
      for (const f of fields) {
        const key = rustKeywords.has(f.key) ? 'r#' + f.key : f.key
        if (f.optional) code += '    #[serde(default, skip_serializing_if = "Option::is_none")]\n'
        if (!f.optional && f.nullable) code += '    #[serde(deserialize_with = "serde::Deserialize::deserialize")]\n'
        const ty = f.optional && !f.nullable ? 'Option<' + f.type.rs + '>' : f.type.rs
        code += '    pub ' + key + ': ' + ty + ',\n'
      }
    }
    code += '}\n\n'
  }
  if (!operations.length) return code
  code += '#[derive(Copy, Clone, Debug, PartialEq, Eq, serde::Serialize, serde::Deserialize)]\npub enum Operation {\n'
  const variant = op => '    #[serde(rename = ' + q(op.key) + ')]\n    ' + op.variant
  for (const op of operations) code += variant(op) + ',\n'
  code += '}\n\n' + declaration + '\n#[serde(tag = "op")]\npub enum Request {\n'
  for (const op of operations) code += variant(op) + '(' + op.input.rs + '),\n'
  code += '}\n\nimpl Request {\n    pub fn operation(&self) -> Operation {\n        match self {\n'
  for (const op of operations) code += '            Self::' + op.variant + '(_) => Operation::' + op.variant + ',\n'
  code += '        }\n    }\n}\n\nimpl Operation {\n'
  for (const [method,field] of [['mode','mode'],['name','key']]) {
    code += "    pub fn " + method + "(self) -> &'static str {\n        match self {\n"
    for (const op of operations) code += '            Self::' + op.variant + ' => ' + q(op[field]) + ',\n'
    code += '        }\n    }\n'
  }
  code += '    pub fn check_output(self, value: &serde_json::Value) -> Result<(), serde_json::Error> {\n        match self {\n'
  for (const op of operations) code += '            Self::' + op.variant + ' => <' + op.output.rs + ' as serde::Deserialize>::deserialize(value).map(drop),\n'
  return code + '        }\n    }\n}\n'
}

export function kotlin({definitions,operations},ns) {
  let code = 'package com.henry.dalapp.contract.' + ns + '\n\nimport kotlinx.serialization.SerialName\nimport kotlinx.serialization.Serializable\nimport kotlinx.serialization.json.JsonElement\n\n'
  for (const {name,fields,values,alias} of definitions) {
    if (alias) { code += 'internal typealias ' + name + ' = ' + alias.kt + '\n\n'; continue }
    code += '@Serializable\n'
    if (values) {
      code += 'internal enum class ' + name + ' {\n'
      for (const v of values) code += '    @SerialName(' + q(v) + ') ' + pascal(v) + ',\n'
      code += '}\n\n'
    } else if (fields.length === 0) code += 'internal class ' + name + '\n\n'
    else {
      code += 'internal data class ' + name + '(\n'
      for (const f of fields) {
        const ty = f.type.kt + (f.optional && !f.nullable ? '?' : '')
        code += '    val ' + String.fromCharCode(96) + f.key + String.fromCharCode(96) + ': ' + ty + (f.optional ? ' = null' : '') + ',\n'
      }
      code += ')\n\n'
    }
  }
  if (operations.length) {
    code += 'internal sealed class Operation<I, O>(val name: String) {\n'
    for (const op of operations) code += '    object ' + op.variant + ' : Operation<' + op.input.kt + ', ' + op.output.kt + '>(' + q(op.key) + ')\n'
    code += '}\n'
  }
  return code
}

export function typescript({definitions,operations},ns) {
  let code = `export type JsonValue = null | boolean | number | string | JsonValue[] | { [key: string]: JsonValue }
function record(x: unknown): x is Record<string, unknown> {
  return typeof x === 'object' && x !== null && !Array.isArray(x)
}
function integer(x: unknown): x is number { return typeof x === 'number' && Number.isSafeInteger(x) }
function list(x: unknown, check: (item: unknown) => boolean): boolean {
  return Array.isArray(x) && x.every(check)
}
function dictionary(x: unknown, check: (item: unknown) => boolean): boolean {
  return record(x) && Object.values(x).every(check)
}
export function isJsonValue(x: unknown): x is JsonValue {
  return x === null || typeof x === 'string' || typeof x === 'boolean' ||
    (typeof x === 'number' && Number.isFinite(x)) || list(x,isJsonValue) || dictionary(x,isJsonValue)
}

`
  for (const {name,fields,values,alias} of definitions) {
    let test
    if (alias) {
      code += 'export type ' + name + ' = ' + alias.ts + '\n'
      test = alias.test('value')
    } else if (values) {
      code += 'export type ' + name + ' = ' + values.map(v=>q(v)).join(' | ') + '\n'
      test = values.map(v=>'value === ' + q(v)).join(' || ')
    } else {
      code += 'export type ' + name + ' = ' + (fields.length ? '{\n' + fields.map(f=>'  ' + q(f.key) + (f.optional?'?':'') + ': ' + f.type.ts).join('\n') + '\n}' : 'Record<string, never>') + '\n'
      test = 'record(value) && ' + (fields.length ?
        'Object.keys(value).every(key => ' + q(fields.map(f=>f.key)) + '.includes(key))' :
        'Object.keys(value).length === 0')
      for (const f of fields) {
        const prop = 'value[' + q(f.key) + ']'
        test += ' &&\n    (' + (f.optional ? '!Object.hasOwn(value,' + q(f.key) + ') || ' : '') + f.type.test(prop) + ')'
      }
    }
    code += 'export function is' + name + '(value: unknown): value is ' + name + ' {\n  return ' + test + '\n}\n\n'
  }
  for (const mode of new Set(operations.map(o=>o.mode))) {
    const name = pascal(ns) + pascal(mode)
    const table = mode === 'shell' ? name : name + 's'
    const ops = operations.filter(o=>o.mode===mode)
    code += 'export type ' + table + ' = {\n'
    for (const op of ops) code += '  ' + q(op.key) + ': {input: ' + op.input.ts + '; output: ' + op.output.ts + '}\n'
    code += '}\n'
    const result = table + "[O]['output']"
    code += 'export function decode' + name + '<O extends keyof ' + table + '>(op: O, value: unknown): ' + result + ' {\n  switch (op) {\n'
    for (const op of ops) code += '    case ' + q(op.key) + ': if (' + op.output.test('value') + ') return value as ' + result + '; break\n'
    code += "  }\n  throw new TypeError('invalid response: ' + op)\n}\n"
  }
  return code
}
