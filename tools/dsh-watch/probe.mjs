import { spawn } from 'node:child_process'
import { readFileSync } from 'node:fs'
import assert from 'node:assert/strict'
import { setTimeout as delay } from 'node:timers/promises'

const cwd = process.env.RUNNER_TEMP
const {plugins} = JSON.parse(readFileSync(`${cwd}/feed/catalog-v2.json`, 'utf8'))
const origin = 'http://127.0.0.1:47931'
const child = spawn('dsh', ['--profile','web','--no-open','--host','127.0.0.1','--port','47931'], {cwd, stdio:['ignore','pipe','pipe']})
let log = ''
for (const stream of [child.stdout,child.stderr]) stream.on('data', data => {log = (log + data).slice(-65536)})
try {
  for (let i=0; i<180 && !log.includes(`${origin}/?token=`) && child.exitCode===null; i++) await delay(500)
  const link = log.match(/http:\/\/127\.0\.0\.1:47931\/\?token=[\w.-]+/)?.[0]
  if (!link) throw Error(`DSH startup failed, exit ${child.exitCode}`)
  const login = await fetch(link, {redirect:'manual'})
  const cookie = login.headers.get('set-cookie')?.split(';')[0]
  assert.ok(cookie, 'DSH login failed')
  const method = 'pluginManager/listBundles'
  const response = await fetch(`${origin}/api/${method}`, {method:'POST',redirect:'error', headers:{cookie,origin,'content-type':'application/json'},body:JSON.stringify({type:'client-request',rpcId:crypto.randomUUID(),method,payload:{args:{}}})})
  const {result} = await response.json()
  assert.ok(result?.ok, 'Plugin inventory unavailable')
  const page = await fetch(origin,{headers:{cookie},redirect:'error'})
  assert.ok(page.ok, `Web page HTTP ${page.status}`)
  const html = await page.text()
  let code = ''
  for (const [,path] of html.matchAll(/<link[^>]*rel="preload"[^>]*href="([^"]+)"/g)) {
    const url = new URL(path.replaceAll('&amp;','&'),origin)
    assert.equal(url.origin,origin)
    const js = await fetch(url,{headers:{cookie},redirect:'error'})
    assert.ok(js.ok, `Web preload HTTP ${js.status}`)
    code += await js.text()
  }
  for (const p of plugins) {
    const row = result.value.find(item => item.name === p.name)
    assert.ok(row?.installed && row.enabled && !row.error && row.version===p.version, `Plugin unavailable: ${p.name}`)
    assert.ok(code.includes(p.name), `Client module missing: ${p.name}`)
    console.log('Verified', p.name, p.version)
  }
} finally {
  child.kill('SIGTERM')
  setTimeout(() => child.kill('SIGKILL'),5000).unref()
}
