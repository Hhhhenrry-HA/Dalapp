// Disposable Phase 1 fixture. Run from Dalapp with a fresh read-only emulator.
// node tools/dsh-verify/webview-fixture.mjs <official bin.js> <emulator-serial> [--regression] [--addons | --reply-menu --rich-markdown | --dual --files | --perf | --layout [--landscape-ime]]
// --regression --addons: DALAPP_PREVIOUS_APK (addons-7069931), DALAPP_CATALOG_DIR (dist/dalapp).
// DALAPP_MOBILE_PLUGIN: local built plugin directory (adds Android WebView checks in regression).
// DALAPP_WEBVIEW_ARTIFACTS: directory for PNG evidence (defaults to a temporary directory).
// DALAPP_CURRENT_APK: signed APK under test, required for --regression.
import { spawn, execFileSync } from 'node:child_process'
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { once } from 'node:events'
import { setTimeout as delay } from 'node:timers/promises'
import assert from 'node:assert/strict'
import { richPrompt, richTitle } from './rich-markdown-fixture.mjs'

const [, , bin, serial] = process.argv
assert.ok(bin && /^emulator-\d+$/.test(serial), 'Specify DSH bin.js and emulator serial')
const adbCommand = (args, encoding) => execFileSync(process.env.ADB ?? 'adb', ['-s', serial, ...args], { encoding, timeout:90000 })
const adb = (...args) => adbCommand(args, 'utf8')
assert.equal(adb('emu','avd','name').split(/\r?\n/)[0].trim(), 'dalapp_test')
assert.equal(adb('shell','getprop','sys.boot_completed').trim(), '1')
const addons = process.argv.includes('--addons')
const oldApk = process.env.DALAPP_PREVIOUS_APK
const currentApk = process.env.DALAPP_CURRENT_APK
const regression = process.argv.includes('--regression')
const replyMenu = process.argv.includes('--reply-menu')
const richMarkdown = process.argv.includes('--rich-markdown')
const plugin = process.env.DALAPP_MOBILE_PLUGIN
const layout = process.argv.includes('--layout')
const firstModel = layout ? 'gemini-3.1-pro-preview-long' : 'mock-1'
const dual = process.argv.includes('--dual')
const files = process.argv.includes('--files')
const perf = process.argv.includes('--perf')
const long = process.argv.includes('--long')
if (long) assert.ok(regression && !perf && !addons && !dual && !files && !layout && !richMarkdown && !replyMenu)
if (perf) assert.ok(regression && !addons && !dual && !files && !layout && !richMarkdown && !replyMenu)
assert.ok(!(dual || files || layout) || !(replyMenu || richMarkdown), 'Run message and draft-preserving regressions separately')
assert.ok(!(dual || files || layout) || regression, 'WebView exercises require --regression')
assert.ok(!replyMenu || (plugin && regression), '--reply-menu requires DALAPP_MOBILE_PLUGIN and --regression')
assert.ok(!richMarkdown || (plugin && regression), '--rich-markdown requires DALAPP_MOBILE_PLUGIN and --regression')
if (addons) {
  assert.ok(regression && !plugin && !layout && !dual && !files && !replyMenu && !richMarkdown,
    '--addons must run alone with --regression and no preinstalled plugins')
  assert.ok(oldApk && process.env.DALAPP_CATALOG_DIR,
    '--addons requires DALAPP_PREVIOUS_APK (previous addons-7069931 APK) and DALAPP_CATALOG_DIR')
  assert.ok(currentApk, 'Specify DALAPP_CURRENT_APK for the upgrade')
  assert.notEqual(resolve(oldApk), resolve(currentApk),
    'The upgrade requires two different APKs')
}
const artifacts = (perf || long || addons || plugin || layout || dual || files) && regression && (process.env.DALAPP_WEBVIEW_ARTIFACTS
  ? resolve(process.env.DALAPP_WEBVIEW_ARTIFACTS)
  : mkdtempSync(join(tmpdir(), 'dalapp-webview-evidence-')))
if (artifacts) mkdirSync(artifacts, { recursive: true })
const screenshot = artifacts ? name => {
  const image = adbCommand(['exec-out','screencap','-p'])
  assert.equal(image.subarray(0,8).toString('hex'), '89504e470d0a1a0a', 'Invalid PNG from emulator')
  writeFileSync(join(artifacts,`${name}.png`), image)
} : undefined
const root = mkdtempSync(join(tmpdir(),'dalapp-phase1-'))
const home = join(root,'home')
const profile = join(home,'profiles/web')
const port = 47811
const origin = `http://127.0.0.1:${port}`
const env = Object.fromEntries(['PATH', 'SystemRoot', 'WINDIR', 'ComSpec', 'PATHEXT', 'LANG'].flatMap(key => (
  process.env[key] ? [[key, process.env[key]]] : []
)))
Object.assign(env, {
  HOME:home, USERPROFILE:home, APPDATA:home, LOCALAPPDATA:home, DSH_HOME:home,
  XDG_CONFIG_HOME:home, XDG_DATA_HOME:home, XDG_CACHE_HOME:home,
  TEMP:root, TMP:root, TMPDIR:root, NO_PROXY:'127.0.0.1,localhost',
  MOCK_PORT:'47920', MOCK_API_KEY:'local-only', MOCK_OUTSIDE_FILE:join(root,'approval.txt').replaceAll('\\','/'),
})
let catalog, mock, host, startup = ''
try {
  if (addons) {
    const { startCatalog } = await import('./webview-addons.mjs')
    catalog = await startCatalog(adb,process.env.DALAPP_CATALOG_DIR)
  }
  mkdirSync(profile,{recursive:true})
  writeFileSync(join(profile,'cordis.patch.yml'),`- id: llm-pi-ai
  config:
    providers:
      mock:
        apiKeyEnv: MOCK_API_KEY
        api: openai-completions
        baseURL: http://127.0.0.1:${env.MOCK_PORT}/v1
        models:
${(replyMenu ? ['mock-1', 'mock-2'] : [firstModel]).map(id => `          - id: ${id}${layout ? '\n            reasoning: true' : ''}`).join('\n')}
- id: agent-default-model
  name: '@deepseek-ai/dsh-agent-default-model'
  config: {provider: mock, model: ${firstModel}}
`)
  const opts = {cwd:root,env,stdio:['ignore','pipe','pipe']}
  if (plugin) {
    execFileSync(process.execPath,[resolve(bin),'plugin','--profile','web','add',resolve(plugin)],{...opts,timeout:30000})
    console.log('Installed local mobile plugin in temporary web profile:', resolve(plugin))
  }
  mock = spawn(process.execPath,[resolve('tools/dsh-verify/mock-llm.mjs')],opts)
  let mockLog = ''
  mock.stdout.on('data', chunk=>{ mockLog = (mockLog + chunk).slice(-4000); if (!long || !/LONGTURN|WORKTURN|tool call/.test(String(chunk))) console.log(String(chunk).split(' tools=')[0].slice(0,90)) })
  mock.stderr.on('data', chunk=>process.stderr.write(chunk))
  host = spawn(process.execPath,[resolve(bin),'web','--host','127.0.0.1','--port',String(port),'--no-open'],opts)
  for (const stream of [host.stdout,host.stderr]) stream.on('data', chunk=>{ if(startup.length<32000) startup+=chunk })
  async function until(test, description, timeout = 90000) {
    const deadline = Date.now() + timeout
    while(Date.now()<deadline && host.exitCode===null && mock.exitCode===null){
      const result=await test()
      if(result) return result
      await delay(300)
    }
    throw Error(`Failed: ${description}`)
  }
  const link=await until(()=>startup.match(/http:\/\/127\.0\.0\.1:47811\/\?token=[\w.-]+/)?.[0],'isolated startup')
  const response=await fetch(link,{redirect:'manual'})
  const cookie=response.headers.get('set-cookie')?.split(';')[0]
  assert.ok(cookie,'Fixture sign-in failed')
  async function rpc(method,request){
    const args = method.startsWith('pluginManager/') ? request ?? {} : method === 'session/list' ? {_request:{}} : {request}
    const res=await fetch(`${origin}/api/${method}`,{method:'POST',headers:{cookie,origin,'content-type':'application/json'},body:JSON.stringify({type:'client-request',rpcId:crypto.randomUUID(),method,payload:{args}})})
    const {result}=await res.json()
    assert.ok(result?.ok,method)
    return result.value
  }
  const events = async sessionId => (await rpc('session/page', { address: { kind: 'session', sessionId }, maxMessages: 40 })).records.map(r => r.event)
  async function seed(title, text) {
    const { sessionId } = await rpc('session/create', {})
    await rpc('session/rename', { sessionId, title })
    await rpc('session/prompt', { sessionId, requestId: crypto.randomUUID(), mode: 'queue', content: [{ type: 'text', text }] })
    await until(async () => (await events(sessionId)).some(e => e.type === 'turn/end' && e.data.reason.kind === 'completed'), `${title} seed exchange`)
    return sessionId
  }
  const sessionId = await seed('MobileFixture', layout ? '你好，写一个故事' : 'BEFORE_PHONE')
  if (long) {
    // History large enough that pages are loaded on scroll, like a real working session.
    // Queue all turns; the host runs them in order. Wait until the last one completed.
    const kind = process.env.DALAPP_LONG_KIND === 'work' ? 'WORKTURN' : 'LONGTURN'
    if (kind === 'WORKTURN') writeFileSync(join(root, 'README.md'), 'Notes\nThe mobile layout keeps the composer reachable.\nLine three\nLine four\nLine five\n')
    const turns = Number(process.env.DALAPP_LONG_TURNS ?? 40)
    for (let i = 1; i < turns; i++) await rpc('session/prompt', { sessionId, requestId: crypto.randomUUID(), mode: 'queue', content: [{ type: 'text', text: `${kind} ${i}` }] })
    await until(async () => mockLog.includes(`${kind} ${turns - 1}"`) && (await events(sessionId)).at(-1)?.type === 'turn/end', 'long history', 240000)
  }
  console.log('Seed exchange ready',root)
  let richSessionId
  const seedRich = richMarkdown ? async () => { richSessionId = await seed(richTitle, richPrompt) } : undefined
  const { runNavigation } = await import('./webview-navigation.mjs')
  const mobile = dual || perf ? await (await import('./webview-dual.mjs')).mobileLink(port, perf) : undefined
  const currentEvents = () => events(sessionId)
  const exercise = dual || files || layout || perf || long ? async phone => {
    if (long) {
      const { measureLong } = await import('./webview-long.mjs')
      await measureLong({ ...phone, artifacts, events: currentEvents })
    }
    if (perf) {
      const { measure } = await import('./webview-perf.mjs')
      await measure({ ...phone, mobile, artifacts, events: currentEvents })
    }
    if (layout) {
      const { verifyLayout } = await import('./webview-layout.mjs')
      await verifyLayout({ ...phone, landscapeIme: process.argv.includes('--landscape-ime') })
    }
    if (dual) {
      const { verifyDual } = await import('./webview-dual.mjs')
      await verifyDual({ ...phone, mobile, link, artifacts, events: currentEvents, marker: env.MOCK_OUTSIDE_FILE })
    }
    if (files) {
      const { verifyFiles } = await import('./webview-files.mjs')
      await verifyFiles({ ...phone, events: currentEvents })
    }
  } : undefined
  try {
    await runNavigation({ adb, until, link, regression, oldApk, currentApk, screenshot, replyMenu, seedRich,
      exercise, mobilePort: mobile?.port, addons: catalog && {
        catalog,
        getBundles: () => rpc('pluginManager/listBundles'),
        disableBundle: name => rpc('pluginManager/setBundleEnabled', { name, enabled: false }),
      },
    })
  } finally {
    await mobile?.close()
  }
  // --long seeds its own history for measurement; prompt counts belong to the other regressions.
  if (regression && !long) {
    assert.equal((await rpc('session/list')).items.length, richMarkdown ? 2 : 1)
    for (const id of richMarkdown ? [sessionId, richSessionId] : [sessionId]) {
      const expected = id === sessionId ? 1 + (dual ? 4 : 0) + Number(files) + (perf ? 3 : 0) : 1
      assert.equal((await events(id)).filter(e => e.type === 'user/message' && e.data.source.kind === 'user').length, expected)
    }
    console.log('PASS: expected prompt count in each fixture session on the host')
  }
  let previous=''
  while(!regression && host.exitCode===null){
    const rows=await events(sessionId)
    const summary=rows.filter(e=>['user/message','turn/end','assistant/message'].includes(e.type)).flatMap(e=>{
      if(e.type==='user/message')return e.data.source.kind==='user'?[e.data.content.map(b=>b.type==='text'?b.text.slice(0,24):b.type).join('+')]:[]
      return [e.type==='turn/end'?e.data.reason.kind:e.data.message.content.at(-1)?.text?.slice(-30)]
    })
    if(JSON.stringify(summary)!==previous){
      previous=JSON.stringify(summary)
      console.log('Original session',previous)
      assert.equal((await rpc('session/list')).items.length,1)
    }
    await delay(1800)
  }
} catch (error) {
  if (startup) console.error(startup.replace(/([?&]token=)[^\s]+/g,'$1[redacted]').slice(-3000))
  throw error
} finally {
  catalog?.close()
  await Promise.all([mock,host].map(async child => {
    if (child?.pid && child.exitCode===null && child.signalCode===null) {
      const done=once(child,'exit')
      child.kill()
      await done
    }
  }))
  rmSync(root,{recursive:true,force:true,maxRetries:3})
  if (artifacts) console.log('Android screenshots:', artifacts)
}
