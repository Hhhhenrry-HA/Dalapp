// Rust owns the resident's wire types. Read only the explicitly exported
// subset of serde declarations. New syntax must be supported here or fail CI.
import {readFileSync} from 'node:fs'
import {resolve} from 'node:path'
import {identifier} from './types.mjs'

function split(body) {
  const stack = []
  const items = []
  let start = 0
  for (let i=0; i<body.length; ++i) {
    const char = body[i]
    if ('({[<'.includes(char)) stack.push(')}]>'['({[<'.indexOf(char)])
    if (')}]>'.includes(char) && stack.pop() !== char) throw Error('Unbalanced field ' + body)
    if (char === ',' && !stack.length) {
      items.push(body.slice(start,i).trim())
      start=i+1
    }
  }
  if (stack.length) throw Error('Unclosed field ' + body)
  if (body.slice(start).trim()) items.push(body.slice(start).trim())
  return items
}

const rename = (name, rule) => {
  if (!rule) return name
  if (rule === 'camelCase') return name.replace(/_([a-z])/g,(_,c)=>c.toUpperCase())
  if (!['snake_case','kebab-case'].includes(rule)) throw Error('Unhandled casing '+rule)
  return name.replace(/(?!^)[A-Z]/g, c=>(rule === 'snake_case' ? '_' : '-') + c).toLowerCase()
}

const q = JSON.stringify
const quote = s => String.fromCharCode(96) + identifier(s) + String.fromCharCode(96)
const unique = {
  Intent:'Command', 'channels::Cursor':'WireTaskCursor', 'chat::Cursor':'WireChatCursor',
  'inbox::Change':'WireInboxChange', 'outbox::Change':'WireOutboxChange', 'outbox::Delivery':'WireOutboxDelivery',
  Method:'HostMethod', Request:'HostRequest', Snapshot:'HostSnapshot'
}
const nameOf = key => unique[key.replace(/^(dalapp_kernel|crate)::/,'')] ?? 'Wire' + key.split('::').at(-1)
const wireType = {
  Temperature:['Double','number','double'],
  String:['String','string','content'], IpAddr:['String','string','content'], bool:['Boolean','boolean','boolean'],
  i64:['Long','number','long'], i32:['Int','number','int'], u16:['Int','number','int'], u8:['Int','number','int'],
  u32:['Long','number','long'], u64:['ULong','number','content.toULong()'], usize:['Int','number','int'],
  f32:['Float','number','float'], f64:['Double','number','double'],
}

function fieldType(raw, names) {
  const name=raw.trim().replace(/^(?:serde_json|std::collections)::/,'').replace(/^&'\w+ str$/, 'String')
  let match = /^(Vec|BTreeSet|Option|BTreeMap)<([\s\S]+)>$/.exec(name)
  if (match) {
    if (match[1] === 'BTreeMap') {
      const [key, value] = split(match[2])
      if (key !== 'String') {
        const type = nameOf(key)
        if (!names.has(type)) throw Error('Unregistered map key '+key)
        names.mapKeys.add(type)
        const item = fieldType(value, names)
        return {
          kt:'Map<'+type+', '+item.kt+'>',ts:'Partial<Record<'+type+', '+item.ts+'>>',
          read:v=>v+'.jsonObject.entries.associate { '+type+'.read(JsonPrimitive(it.key)) to '+item.read('it.value')+' }',
          encode:v=>'JsonObject('+v+'.entries.associate { it.key.key to '+item.encode('it.value')+' })'
        }
      }
    }
    const item = fieldType(match[2].replace(/^String,\s*/,''),names)
    if (match[1] === 'Option') return {
      kt:item.kt+'?', ts:item.ts+' | null', optional:true,
      read:v=>v+'?.takeUnless { it === JsonNull }?.let { '+item.read('it')+' }',
      encode:v=>v+'?.let { '+item.encode('it')+' } ?: JsonNull'
    }
    if (match[1] === 'Vec' || match[1] === 'BTreeSet') return {
      kt:'List<'+item.kt+'>',ts:'Array<'+item.ts+'>',
      read:v=>v+'.jsonArray.map { '+item.read('it')+' }',
      encode:v=>'JsonArray('+v+'.map { '+item.encode('it')+' })'
    }
    if (!/^String,\s*/.test(match[2])) throw Error('Non-string map key '+name)
    return {
      kt:'Map<String, '+item.kt+'>',ts:'Record<string, '+item.ts+'>',
      read:v=>v+'.jsonObject.mapValues { '+item.read('it.value')+' }',
      encode:v=>'JsonObject('+v+'.mapValues { '+item.encode('it.value')+' })'
    }
  }
  if (name.startsWith('(') && name.endsWith(')')) {
    const [l,r,...extra]=split(name.slice(1,-1)).map(t=>fieldType(t,names))
    if (!r || extra.length) throw Error('Unsupported tuple '+name)
    return {
      kt:'Pair<'+l.kt+', '+r.kt+'>',ts:'['+l.ts+', '+r.ts+']',
      read:v=>v+'.jsonArray.let { pair -> require(pair.size == 2); '+l.read('pair[0]')+' to '+r.read('pair[1]')+' }',
      encode:v=>'JsonArray(listOf('+l.encode(v+'.first')+', '+r.encode(v+'.second')+'))'
    }
  }
  if (name.startsWith('web::')) {
    const type = identifier(name.slice(5))
    if (!names.has(name)) throw Error('Unknown web record ' + type)
    const kt = 'com.henry.dalapp.contract.web.' + type
    return {kt, ts:'import("./web.js").'+type,
      read:v=>'Json.decodeFromJsonElement<'+kt+'>('+v+')',
      encode:v=>'Json.encodeToJsonElement('+v+')'}
  }
  if (name==='Value') return {kt:'JsonElement',ts:'JsonValue',read:v=>v,encode:v=>v}
  if (wireType[name]) {
    const [kt,ts,parse]=wireType[name]
    return {kt,ts,read:v=>v+'.jsonPrimitive.'+parse,
      encode:v=>'JsonPrimitive('+v+')'}
  }
  const key=nameOf(name)
  if (!names.has(key)) throw Error('Unregistered wire type ' + name)
  return {kt:key,ts:key,read:v=>key+'.read('+v+')',encode:v=>v+'.wire()'}
}

function declaration(name, type, raw, names, output, records) {
  const match = new RegExp('((?:#\\[[^\\]]*\\]\\s*)*)(?:pub(?:\\([^)]*\\))?\\s+)?(struct|enum)\\s+'+type+"(?:<'\\w+>)?\\s*\\{([\\s\\S]*?)\\n\\}").exec(raw)
  if (!match || !match[1].includes(output?'Serialize':'Deserialize')) throw Error('Missing serde declaration '+type)
  const [,attrs,shape,body]=match
  const tag=attrs.match(/\btag\s*=\s*"([^"]+)"/)?.[1]
  const casing=attrs.match(/rename_all\s*=\s*"([^"]+)"/)?.[1]
  const fieldCase=shape==='struct' ? casing : attrs.match(/rename_all_fields\s*=\s*"([^"]+)"/)?.[1]
  const fields = text => split(text).flatMap(line=>{
    if (output && /^#\[serde\(skip\)\]\s+/.test(line)) return []
    // A required nullable field still serializes as the same Option on output.
    if (output) line = line.replace(/^#\[serde\(deserialize_with = "Deserialize::deserialize"\)\]\s+/, '')
    const flattened = /^#\[serde\(flatten\)\]\s*(?:pub\s+)?\w+\s*:\s*([\w:]+)$/.exec(line)
    if (flattened) {
      const fields=records.get(nameOf(flattened[1]))
      if (!fields) throw Error('Declare flattened record first: '+line)
      return fields
    }
    const field = /^(?:#\[serde\((default(?:,\s*skip_serializing_if\s*=\s*"[^"]+")?|skip_serializing_if\s*=\s*"[^"]+")\)\]\s*)?(?:pub(?:\([^)]*\))?\s+)?(?:r#)?(\w+)\s*:\s*([\s\S]+)$/.exec(line)
    if (!field) throw Error('Unsupported field '+name+' '+line)
    const [,fallback,key,rawType]=field
    const t=fieldType(rawType,names)
    const omit=output ? !!fallback?.includes('skip_serializing_if') : !!fallback?.startsWith('default') || /\bserde\(default\)/.test(attrs)
    return {key,wire:rename(key,fieldCase),t,omit}
  })
  if (shape==='struct') {
    const record=fields(body)
    if (new Set(record.map(f=>f.wire)).size!==record.length) throw Error('Duplicate field in '+name)
    records.set(name,record)
    return {name,fields:record}
  }
  const variants=split(body).map(line=>{
    // Both product hosts and Android use the resident's default Gemini feature.
    if (type === 'Protocol') line=line.replace(/^#\[cfg\(feature = "gemini"\)\]\s*/,'')
    line=line.replace(/^#\[default\]\s*/,'')
    // `other` only affects decoding in Rust; the output has a normal unit case.
    if (output) line=line.replace(/^#\[serde\(other\)\]\s*(\w+)$/, '$1')
    const v=/^(\w+)(?:\s*=\s*\d+|\s*\{([\s\S]*)\}|\(([^)]+)\))?$/.exec(line)
    if (!v) throw Error('Unsupported variant '+name+' '+line)
    const [,variant,record,tuple]=v
    const data=tuple ? [{key:'value',t:fieldType(tuple,names)}] : fields(record ?? '')
    return {variant, key:rename(variant,casing), fields:data,tuple:!!tuple}
  })
  return {name,variants,tag}
}

function recordTs(fields,tag,key) {
  const entries = tag ? [tag+': '+q(key)] : []
  for (const f of fields) entries.push(f.wire+(f.omit || f.t.optional ? '?' : '')+': '+f.t.ts)
  return '{ '+entries.join('; ')+' }'
}

function tsType({name,fields,tag,variants}) {
  const open='export type '+name+' = '
  if (fields) return open+recordTs(fields)
  return open+variants.map(v=>{
    if (tag) return recordTs(v.fields,tag,v.key)
    if (!v.fields.length) return q(v.key)
    const body=v.tuple ? v.fields[0].t.ts : recordTs(v.fields)
    return '{ '+q(v.key)+': '+body+' }'
  }).join('\n  | ')
}

const signature = fields => fields.length===0 ? '' : '('+fields.map(({key,t,omit})=>
  'val '+quote(key)+': '+t.kt+(omit && !t.optional ? '?' : '')+(omit || t.optional ? ' = null' : '')
).join(', ')+')'
function write(fields, tag, key) {
  const entries=tag ? ['put('+q(tag)+', '+q(key)+')'] : []
  for (const f of fields) {
    const value=quote(f.key)
    entries.push(f.omit ? value+'?.let { put('+q(f.wire)+', '+f.t.encode('it')+') }'
      : 'put('+q(f.wire)+', '+f.t.encode(value)+')')
  }
  return 'buildJsonObject { '+entries.join('; ')+' }'
}
function read(name,fields,from) {
  if (!fields.length) return name
  return name+'('+fields.map(f=>{
    const prop=from+'['+q(f.wire)+']'
    if (f.t.optional) return f.t.read(prop)
    if (f.omit) return prop+'?.let { '+f.t.read('it')+' }'
    return f.t.read(from+'.getValue('+q(f.wire)+')')
  }).join(', ')+')'
}

// A routing document or pasted subscription can contain credentials even when
// no field is called `password`. Never let a generated data-class dump reveal it.
const opaque = new Set(['WireDshDeviceReply', 'WireDshCommand', 'WireNetworkAction',
  'WireTransportRoute', 'WireWebGateway', 'WireWebResourceHeader', 'WireResponse', 'WireHostReply',
  'WirePhoneCard', 'WireHistoryContent', 'WireCommissionView',
  'WireShellHistoryDetails', 'WireShellHistoryOutput', 'WireToolCall', 'WireMessage', 'WireTranslation',
  'WireWebMetadata', 'WireReviewDetail', 'WireReviewSummary', 'WireReviewView', 'WireLetter', 'WireUserMessage', 'WireOutgoing', 'WireAttempt'])
const secrets = new Set(['api_key','secret','token','credential','password','private_key','private','qr','letter','code'])
const redact = (name,fields) => opaque.has(name) || (name === 'Command' && fields.some(f=>f.key==='reply')) || fields.some(f=>secrets.has(f.key))

function ktType({name,fields,variants,tag}) {
  if (fields) return 'internal data class '+name+signature(fields)+' {\n'+
    (redact(name,fields)?'    override fun toString() = '+q(name)+'\n':'')+
    '    fun wire(): JsonObject = '+write(fields)+'\n'+
    '    companion object { fun read(raw: JsonElement): '+name+' = raw.jsonObject.let { row -> '+read(name,fields,'row')+' } }\n}'
  if (!tag && variants.every(v=>!v.fields.length)) {
    return 'internal enum class '+name+'(val key: String) {\n'+variants.map(v=>'    '+v.variant+'('+q(v.key)+')').join(',\n')+
      ';\n    fun wire() = JsonPrimitive(key)\n    companion object { fun read(raw: JsonElement) = entries.first { it.key == raw.jsonPrimitive.content } }\n}'
  }
  let kt = 'internal sealed interface '+name+' {\n    fun wire(): '+(tag?'JsonObject':'JsonElement')+'\n'
  if (!tag) kt+='    val wireName: String\n'
  const cases=[]
  for (const v of variants) {
    const constructor=v.fields.length?'data class ':'data object '
    kt+='    '+constructor+v.variant+signature(v.fields)+' : '+name+' {\n'
    let encode,decode
    if (tag) {
      encode=write(v.fields,tag,v.key)
      decode=read(v.variant,v.fields,'row')
    } else if (!v.fields.length) {
      encode='JsonPrimitive('+q(v.key)+')'
      decode=v.variant
    } else {
      const nested='raw.jsonObject.getValue('+q(v.key)+')'
      encode='buildJsonObject { put('+q(v.key)+', '+(v.tuple ? v.fields[0].t.encode('value') : write(v.fields))+') }'
      decode=v.tuple?v.variant+'('+v.fields[0].t.read(nested)+')':read(v.variant,v.fields,nested+'.jsonObject')
    }
    if (!tag) kt+='        override val wireName get() = '+q(v.key)+'\n'
    if (v.fields.length && redact(name,v.fields)) kt+='        override fun toString() = '+q(v.variant)+'\n'
    kt+='        override fun wire() = '+encode+'\n    }\n'
    cases.push('                '+q(v.key)+' -> '+decode)
  }
  kt+='    companion object {\n        fun read(raw: JsonElement): '+name+' {\n'
  if (tag) kt+='            val row = raw.jsonObject\n'
  kt+='            return when ('+(tag?'row.getValue('+q(tag)+').jsonPrimitive.content':'if (raw is JsonPrimitive) raw.content else raw.jsonObject.keys.single()')+') {\n'
  return kt+cases.join('\n')+'\n                else -> throw IllegalArgumentException("Invalid '+name+'")\n            }\n        }\n    }\n}'
}

// Bind only the identity of the displayed operation. Payload and action must
// match the resident command exactly, including optional approval evidence.
function reviewCommands(docs) {
  const commands = docs.find(d=>d.name==='Command')
  const review = docs.find(d=>d.name==='WireReviewIntent')
  const identity = commands.variants.find(v=>v.variant==='InspectReview').fields
  const params = identity.map(f=>quote(f.key)+': '+f.t.kt).join(', ')
  const cases = review.variants.map(v=>{
    const command = commands.variants.find(c=>c.key===v.key)
    const expected = [...identity,...v.fields]
    if (!command || command.fields.length!==expected.length || expected.some(field=>
      !command.fields.some(f=>f.key===field.key && f.wire===field.wire && f.t.kt===field.t.kt && (field.t.optional || !!f.omit===!!field.omit)))) {
      throw Error('Review payload does not match command '+v.key)
    }
    const args = expected.map(f=>quote(f.key)+' = '+quote(f.key)).join(', ')
    return '    '+(v.fields.length?'is ':'')+review.name+'.'+v.variant+' -> Command.'+command.variant+'('+args+')'
  })
  return '\n\ninternal fun WireReviewIntent.bindReview('+params+'): Command = when (this) {\n'+cases.join('\n')+'\n}'
}

export function resident(root, files) {
  const inputs=[]
  for (const [file, exports] of Object.entries(files)) {
    const raw=readFileSync(resolve(root,'native',file),'utf8').replaceAll('\r\n','\n').replace(/\/\/[^\n]*/g,'')
    for (const entry of exports) {
      const output=typeof entry==='object'
      const type=output ? entry.output : entry
      let key=type
      if (file==='adapters/src/image.rs' && type==='Profile') key='ImageProfile'
      if (['Change','Cursor'].includes(type) || (file==='kernel/src/outbox.rs' && type==='Delivery')) {
        key=file.split('/')[2].replace('.rs','')+'::'+type
      }
      inputs.push([nameOf(key),type,raw,output])
    }
  }
  const names=new Set(inputs.map(([name])=>name))
  if (names.size!==inputs.length) throw Error('Duplicate wire type')
  for (const type of Object.keys(JSON.parse(readFileSync(resolve(root,'contracts/web.json'),'utf8')).types)) names.add('web::'+type)
  const records=new Map()
  names.mapKeys = new Set()
  const docs=inputs.map(([n,t,r,out])=>declaration(n,t,r,names,out,records))
  for (const key of names.mapKeys) {
    const doc = docs.find(d=>d.name === key)
    if (!doc || doc.tag || !doc.variants?.every(v=>!v.fields.length)) throw Error('Expected unit enum map key '+key)
  }
  const kt = 'package com.henry.dalapp.contract.resident\n\nimport kotlinx.serialization.json.*\n\n'
  return {
    kotlin:kt+docs.filter(d=>d.name!=='Command').map(ktType).join('\n\n'),
    commands:kt+ktType(docs.find(d=>d.name==='Command'))+reviewCommands(docs),
    ts:"import type {JsonValue} from './web.js'\n\n"+docs.map(tsType).join('\n\n'),
  }
}
