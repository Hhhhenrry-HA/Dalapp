// Official DSH Web pairing in two fresh Edge contexts and optionally a fresh Android emulator.
// Run: node tools/dsh-verify/browser-pairing.mjs <official lib/bin.js> [emulator-serial]
// DALAPP_MOBILE_PLUGIN: local unpacked Dalapp Mobile alpha.3 plugin.
// MOBILE_PLAYWRIGHT: local playwright-core; DALAPP_PAIRING_ARTIFACTS: optional PNG destination.
import assert from 'node:assert/strict'
import { execFileSync, spawn, spawnSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'

const cli = process.argv[2] && resolve(process.argv[2])
assert.ok(cli, 'Usage: node tools/dsh-verify/browser-pairing.mjs <official lib/bin.js> [emulator-serial]')
const serial = process.argv[3]
if (serial) assert.match(serial, /^emulator-\d+$/)
const plugin = process.env.DALAPP_MOBILE_PLUGIN && resolve(process.env.DALAPP_MOBILE_PLUGIN)
assert.ok(plugin, 'Set DALAPP_MOBILE_PLUGIN to the unpacked local plugin')
const manifest = path => JSON.parse(readFileSync(path, 'utf8'))
const dshPackage = manifest(join(dirname(cli), '..', 'package.json'))
assert.equal(dshPackage.name, '@deepseek-ai/dsh')
assert.equal(dshPackage.version, '0.3.0-rc.1')
const pluginPackage = manifest(join(plugin, 'package.json'))
assert.equal(pluginPackage.name, '@hhhhenrry/dsh-plugin-dalapp-mobile')
assert.equal(pluginPackage.version, '0.1.0-alpha.3')
const { chromium, devices } = createRequire(import.meta.url)(process.env.MOBILE_PLAYWRIGHT ?? 'playwright-core')

const root = mkdtempSync(join(tmpdir(), 'dalapp-pairing-home-'))
const home = join(root, 'home')
const env = Object.fromEntries(['PATH', 'SystemRoot', 'WINDIR', 'ComSpec', 'PATHEXT', 'LANG'].flatMap(key => (
  process.env[key] ? [[key, process.env[key]]] : []
)))
Object.assign(env, {
  HOME: home, USERPROFILE: home, APPDATA: home, LOCALAPPDATA: home, DSH_HOME: home,
  XDG_CONFIG_HOME: home, XDG_DATA_HOME: home, XDG_CACHE_HOME: home,
  TEMP: root, TMP: root, TMPDIR: root, NO_PROXY: '127.0.0.1', PAIRING_FIXTURE_KEY: 'local-only',
})
const labels = {
  account: 'Account menu', settings: 'Settings', remote: 'Remote connection', request: 'Request to pair',
  requests: 'Pairing requests', approve: 'Approve', preview: 'Continue',
}
const codeFormat = /^[23456789A-HJ-NP-Z]{4} [23456789A-HJ-NP-Z]{4}$/u
const timeout = 30_000
const composer = '[data-composer-input][contenteditable="true"]'
const button = (scope, name) => scope.getByRole('button', { name, exact: true })
let host, hostClosed, browser, startupError
let phase = 'install local plugin'
let startup = ''
let origin, evidence, passed = false
const screenshots = new Map()

function runCli(args) {
  const result = spawnSync(process.execPath, [cli, ...args], { cwd: root, env, stdio: 'ignore', timeout: 60_000 })
  assert.equal(result.status, 0, 'Local plugin installation failed or timed out')
}

async function startupLink() {
  const deadline = Date.now() + 90_000
  while (Date.now() < deadline && host.exitCode === null && host.signalCode === null && !startupError) {
    const match = startup.match(/http:\/\/127\.0\.0\.1:\d+\/\?token=[\w.-]+(?=\s)/u)
    if (match) return new URL(match[0])
    await delay(100)
  }
  throw new Error('Isolated DSH did not publish a loopback startup link')
}

async function makeContext(options) {
  const context = await browser.newContext({
    locale: 'en-US', colorScheme: 'light', reducedMotion: 'reduce', serviceWorkers: 'block', ...options,
  })
  await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort())
  await context.routeWebSocket('**/*', socket => {
    if (new URL(socket.url()).origin === origin.replace('http:', 'ws:')) socket.connectToServer()
    else socket.close()
  })
  assert.ok((await context.cookies()).length === 0, 'Context must start without cookies')
  return context
}

async function openApp(page, acknowledgePreview = false) {
  if (acknowledgePreview) await button(page.getByRole('dialog'), labels.preview).click()
  await page.locator(`[inert] ${composer}`).waitFor({ state: 'detached', timeout })
  await page.locator(composer).waitFor({ timeout })
}

async function rootStatus(context) {
  return (await context.request.head(`${origin}/`, { maxRedirects: 0, timeout })).status()
}

async function capture(name, target, mask = []) {
  screenshots.set(name, await target.screenshot({ animations: 'disabled', mask, maskColor: '#555' }))
}

try {
  // Pairing needs no model calls. An inert local model choice avoids provider onboarding.
  const profile = join(home, 'profiles', 'web')
  mkdirSync(profile, { recursive: true })
  writeFileSync(join(profile, 'cordis.patch.yml'), `- id: llm-pi-ai
  config:
    providers:
      fixture:
        apiKeyEnv: PAIRING_FIXTURE_KEY
        api: openai-completions
        baseURL: http://127.0.0.1:0/v1
        models:
          - id: pairing-fixture
- id: agent-default-model
  name: '@deepseek-ai/dsh-agent-default-model'
  config: {provider: fixture, model: pairing-fixture}
`)
  runCli(['plugin', '--profile', 'web', 'add', plugin])
  phase = 'start isolated official Web host'
  host = spawn(process.execPath, [cli, 'web', '--host', '127.0.0.1', '--port', serial ? '47811' : '0', '--no-open'], {
    cwd: root, env, stdio: ['ignore', 'pipe', 'pipe'],
  })
  host.on('error', error => { startupError = error })
  hostClosed = new Promise(resolveClose => host.once('close', resolveClose))
  for (const stream of [host.stdout, host.stderr]) stream.on('data', bytes => { startup = (startup + bytes).slice(-65_536) })
  const link = await startupLink()
  origin = link.origin
  if (serial) assert.equal(link.port, '47811')
  else assert.ok(!['47811', '47920'].includes(link.port), 'Unexpected reserved verification port')
  console.log(`DSH ${dshPackage.version}; local mobile ${pluginPackage.version}; loopback port ${link.port}`)

  phase = 'launch fresh desktop and touch Edge contexts'
  browser = await chromium.launch({ channel: 'msedge', headless: true, env, args: ['--no-proxy-server'] })
  const desktop = await makeContext({ viewport: { width: 1280, height: 900 } })
  const { defaultBrowserType, userAgent, ...phoneDevice } = devices['Pixel 7']
  const touch = await makeContext({ ...phoneDevice, userAgent: `${userAgent} EdgA/${browser.version()}` })
  const owner = await desktop.newPage()
  const applicant = await touch.newPage()
  for (const page of [owner, applicant]) page.setDefaultTimeout(timeout)
  console.log(`Microsoft Edge ${browser.version()}; fresh desktop and Pixel 7 touch emulation`)

  phase = 'bootstrap only the desktop owner'
  await owner.goto(link.href)
  await openApp(owner, true)
  assert.equal(await rootStatus(desktop), 200)
  assert.equal(await owner.evaluate(() => navigator.maxTouchPoints), 0)
  phase = 'open desktop account menu'
  const sidebarOpener = owner.locator('[data-sidebar-opener]')
  if (await sidebarOpener.isVisible()) await sidebarOpener.click()
  await button(owner, labels.account).click({ timeout: 10_000 })
  phase = 'select Settings from the desktop account menu'
  await owner.getByRole('menuitem', { name: labels.settings, exact: true }).click()
  phase = 'open desktop Remote connection'
  const settings = owner.locator('[data-shortcut-modal="settings"]')
  await button(settings, labels.remote).click()
  const pending = settings.getByRole('region', { name: labels.requests, exact: true })
  await pending.waitFor()

  phase = 'request pairing from the unsigned touch Edge'
  const anonymous = await applicant.goto(`${origin}/`)
  assert.equal(anonymous?.status(), 401)
  assert.ok(await applicant.evaluate(() => navigator.maxTouchPoints > 0 && matchMedia('(pointer: coarse)').matches))
  const applicantPanel = applicant.locator('dsh-device-pairing')
  const applicantCode = applicantPanel.locator('code')
  const beforeApproval = applicant.waitForResponse(`${origin}/pairing/request`)
  const [request] = await Promise.all([beforeApproval, button(applicantPanel, labels.request).tap()])
  assert.equal(request.status(), 200)
  await applicantCode.waitFor()
  const code = (await applicantCode.innerText()).trim()
  assert.ok(codeFormat.test(code), 'Applicant must display a pairing code')
  const matchingCode = value => pending.locator('code').filter({ hasText: new RegExp(`^${value}$`, 'u') })
  const ownerCode = matchingCode(code)
  await ownerCode.waitFor()
  assert.equal(await ownerCode.count(), 1, 'The displayed code must identify a single request')
  assert.equal(await rootStatus(touch), 401, 'The requesting browser must remain anonymous before approval')
  assert.equal((await touch.cookies()).filter(cookie => cookie.httpOnly).length, 0, 'Applicant must not already hold a login cookie')
  await capture('01-touch-pairing-wait.png', applicantPanel, [applicantCode])
  // Crop to the approval card: the separate access-address card renders a live startup link.
  await capture('02-desktop-pairing-approval.png', pending, [ownerCode])
  console.log('PASS: touch requested pairing; desktop displayed the matching code; touch still received HTTP 401')

  phase = 'approve the matched request in the desktop UI and wait for automatic sign-in'
  async function approve(codeNode) {
    await codeNode.waitFor()
    const row = codeNode.locator('xpath=ancestor::div[.//button][1]')
    const approval = button(row, labels.approve)
    assert.equal(await approval.count(), 1)
    await approval.click()
    await codeNode.waitFor({ state: 'detached' })
  }
  await approve(ownerCode)
  await openApp(applicant)
  assert.ok(applicant.url() === `${origin}/`, 'Paired browser must land on the clean app URL')
  assert.equal(await rootStatus(touch), 200, 'Paired browser must authenticate at the clean origin')
  assert.ok((await touch.cookies(origin)).some(cookie => cookie.name.startsWith('dsh-remote-') && cookie.httpOnly),
    'Pairing must issue an HttpOnly Remote cookie')

  phase = 'reload the paired touch app and verify the mobile plugin'
  assert.equal((await applicant.reload())?.status(), 200)
  await openApp(applicant)
  await applicant.waitForFunction(width => (
    innerWidth === width && getComputedStyle(document.documentElement).getPropertyValue('--dalapp-mobile').trim() === '1'
  ), phoneDevice.viewport.width)
  await capture('03-touch-paired-app.png', applicant)
  console.log('PASS: desktop approved; touch signed in without a token URL or QR, received a Remote cookie, and stayed signed in on reload with Dalapp Mobile active')

  if (serial) {
    phase = 'pair Android WebView from a clean root URL'
    const { runNavigation } = await import('./webview-navigation.mjs')
    const adb = (...args) => execFileSync(process.env.ADB ?? 'adb', ['-s', serial, ...args], { encoding: 'utf8', timeout: 90_000 })
    assert.equal(adb('emu', 'avd', 'name').split(/\r?\n/)[0].trim(), 'dalapp_test')
    const until = async (test, description) => {
      const deadline = Date.now() + 90_000
      while (Date.now() < deadline && host.exitCode === null) {
        const result = await test()
        if (result) return result
        await delay(300)
      }
      throw Error(`Android timed out at ${description}`)
    }
    await runNavigation({ adb, until, link: link.href, regression: true, currentApk: process.env.DALAPP_CURRENT_APK,
      pair: async ({ tap, pkg }) => {
        const { openInspection } = await import('./webview-inspection.mjs')
        await tap(labels.request)
        const web = await openInspection({ adb, until, pkg, origin })
        try {
          const phoneCode = await until(async () => {
            const text = await web.read(() => document.querySelector('dsh-device-pairing code')?.innerText.trim())
            return codeFormat.test(text) && text
          }, 'Android pairing code')
          await approve(matchingCode(phoneCode))
        } finally {
          web.close()
        }
        console.log('PASS: desktop approved the code displayed by Android WebView')
      },
    })
  }
  phase = 'save sanitized screenshot evidence'
  evidence = process.env.DALAPP_PAIRING_ARTIFACTS
    ? resolve(process.env.DALAPP_PAIRING_ARTIFACTS)
    : mkdtempSync(join(tmpdir(), 'dalapp-pairing-evidence-'))
  mkdirSync(evidence, { recursive: true })
  for (const [name, image] of screenshots) writeFileSync(join(evidence, name), image, { flag: 'wx' })
  passed = true
} catch (error) {
  // Neither browser diagnostics nor host startup output should emit login URLs, codes or cookies.
  const safe = String(error.message).split('\n').slice(0, 15).join('\n')
    .replace(/([?&]token=)[^\s]+/gu, '$1[redacted]')
    .replace(/\b[23456789A-HJ-NP-Z]{4} [23456789A-HJ-NP-Z]{4}\b/gu, '[pairing code redacted]')
  console.error(`FAIL: ${phase}: ${safe}`)
  if (phase === 'start isolated official Web host') {
    const lines = startup.split(/\r?\n/u).filter(line => /\b(?:error|failed|EADDRINUSE)\b/iu.test(line) && !/https?:\/\//iu.test(line))
    console.error(`Host exit: ${host?.exitCode ?? 'not exited'}; ${lines.slice(-5).join('\n')}`)
  }
  process.exitCode = 1
} finally {
  try {
    await browser?.close()
  } finally {
    if (host?.pid && host.exitCode === null && host.signalCode === null) host.kill()
    await hostClosed
    rmSync(root, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 })
  }
  if (passed) console.log(`Masked screenshot evidence: ${evidence}\nClosed Edge and DSH; removed temporary DSH_HOME`)
}
