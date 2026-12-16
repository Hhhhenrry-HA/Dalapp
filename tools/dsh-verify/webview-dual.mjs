// Optional --dual exercise for the disposable Android fixture. The desktop
// reaches the host directly, only the test WebView goes through mobileLink.
import assert from 'node:assert/strict'
import { once } from 'node:events'
import { existsSync, readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { createServer, connect } from 'node:net'
import { join } from 'node:path'
import { Worker, isMainThread, parentPort, workerData } from 'node:worker_threads'

export async function mobileLink(port, timed = false) {
  const worker = new Worker(new URL(import.meta.url), { workerData: { port, timed } })
  const [listenPort] = await once(worker, 'message')
  async function switchLink(enabled) {
    worker.postMessage(enabled)
    const [value] = await once(worker, 'message')
    return value
  }
  return { port: listenPort, connected: () => switchLink('connected'), latency: ms => switchLink({ ms }), holdReplies: () => switchLink('holdReplies'),
    cut: () => switchLink(false), restore: () => switchLink(true), close: () => worker.terminate() }
}

// ADB calls in the main thread are synchronous. Forward traffic independently.
if (!isMainThread) {
  const { port, timed } = workerData
  const clients = new Map()
  let offline = false, holding = false, latency = 0
  // Delay the byte stream, not each packet serially. Preserve order even
  // when lowering latency between trials. No HTTP or WS payload parsing.
  function relay(source, dest) {
    let last = 0
    source.on('data', chunk => {
      const now = performance.now()
      last = Math.max(last, now + latency / 2)
      const write = () => {
        if (!dest.destroyed && !dest.write(chunk)) source.pause()
      }
      if (last <= now) write()
      else setTimeout(write, Math.ceil(last - now))
    })
    dest.on('drain', () => source.resume())
  }
  const server = createServer(client => {
    if (offline) return client.destroy()
    const upstream = connect(port, '127.0.0.1')
    clients.set(client, upstream)
    client.on('close', () => { clients.delete(client); upstream.destroy() })
    upstream.on('close', () => client.destroy())
    for (const socket of [client, upstream]) socket.on('error', () => socket.destroy())
    if (timed) {
      relay(client, upstream)
      relay(upstream, client)
    } else client.pipe(upstream).pipe(client)
    if (holding) upstream.pause()
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  parentPort.on('message', enabled => {
    if (enabled === 'connected') return parentPort.postMessage([...clients.values()].some(s => !s.destroyed && !s.connecting))
    if (typeof enabled === 'object') {
      latency = enabled.ms
      parentPort.postMessage(latency)
      return
    }
    // Simulate a lost response without reading or modifying any application data.
    holding = enabled === 'holdReplies'
    offline = !enabled
    for (const [client, upstream] of clients) {
      if (offline) client.destroy()
      else if (holding) upstream.pause()
    }
    parentPort.postMessage(enabled)
  })
  parentPort.postMessage(server.address().port)
}

function mobileState(point) {
  const card = document.querySelector('[data-approval-key]')
  const buttons = [...(card?.querySelectorAll('button:enabled') ?? [])]
  const approve = buttons.find(button => button.textContent.trim() === 'Allow once')
  const actions = buttons.filter(button => button === approve || button.textContent.trim() === 'Reject')
  const fullyVisible = actions.length === 2 && actions.every(button => {
    const rect = button.getBoundingClientRect()
    return rect.width >= 47 && rect.height >= 47 &&
      [rect.left + 1, rect.right - 1].every(x => button.contains(document.elementFromPoint(x, rect.y + rect.height / 2))) &&
      [rect.top + 1, rect.bottom - 1].every(y => button.contains(document.elementFromPoint(rect.x + rect.width / 2, y)))
  })
  const chat = document.querySelector('[data-conversation-region="chat"]')
  const messages = [...chat.querySelectorAll('[data-chat-flow-kind="assistant-step"] p')].map(el => el.innerText)
  const editor = document.querySelector('[data-composer-input][contenteditable="true"]')
  return {
    fullyVisible, detail: card?.textContent, approval: card?.dataset.approvalKey, allow: point(approve), labels: buttons.map(el => el.textContent),
    prompts: [...chat.querySelectorAll('[data-message-bubble]')].map(el => el.innerText), messages,
    height: visualViewport.height, draft: editor?.innerText.replaceAll('\u200b','').trim(), editor: point(editor),
    send: point(document.querySelector('[data-composer-card] button[aria-label="Send message"]:enabled')),
  }
}

export async function verifyDual({ web, until, screenshot, bounds, shell, input, key, events, mobile, link, artifacts, marker }) {
  const { chromium } = createRequire(import.meta.url)(process.env.MOBILE_PLAYWRIGHT ?? 'playwright-core')
  const browser = await chromium.launch({ channel: 'msedge', headless: true })
  const page = await browser.newPage({ locale: 'en-US', viewport: { width: 1440, height: 940 }, serviceWorkers: 'block' })
  const desktopShot = name => page.screenshot({ path: join(artifacts, `desktop-${name}.png`) })
  const observe = () => web.read(mobileState)
  const waitPhone = (description, test) => until(async () => {
    const state = await observe()
    return test(state) && state
  }, description)
  const area = await bounds()
  const tap = async ({ x, y, viewport }) => {
    const scale = (area.right - area.left) / viewport
    shell('input','tap',String(Math.round(area.left + x * scale)), String(Math.round(area.top + y * scale)))
  }
  const completed = n => until(async () => {
    const rows = await events()
    return rows.filter(e => e.type === 'turn/end' && e.data.reason.kind === 'completed').length === n && rows
  }, `host completed ${n} turns`)
  const writes = () => existsSync(marker) ? readFileSync(marker, 'utf8').trim().split(/\r?\n/) : []
  const approval = page.locator('[data-approval-key]')
  const reply = page.locator('[data-chat-flow-kind="assistant-step"] p')
  try {
    const origin = new URL(link).origin
    await page.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort())
    page.setDefaultTimeout(45000)
    await page.goto(link)
    // The Android login already acknowledged the shared preview notice.
    const row = page.getByText('MobileFixture', { exact: true }).first()
    const group = page.getByText('Ungrouped', { exact: true }).first()
    await row.or(group).first().waitFor()
    if (!await row.isVisible()) await group.click()
    await row.click()
    await reply.filter({hasText:'BEFORE_PHONE'}).first().waitFor()
    console.log('PASS: both clients opened the same seeded conversation')
    const request = async text => {
      await page.locator('[data-composer-input][contenteditable="true"]').fill(text)
      await page.locator('[data-composer-card]').getByRole('button', {name:'Send message',exact:true}).click()
      await approval.waitFor()
      const state = await waitPhone('matching approval on Android', s => s.approval && s.prompts.includes(text))
      assert.ok(await approval.isVisible())
      return state
    }
    const resolved = async n => {
      await approval.waitFor({state:'detached'})
      await completed(n + 1)
      await reply.filter({hasText:'Tool finished. Done.'}).nth(n - 1).waitFor()
      await waitPhone('Android received completed tool reply', s => !s.approval && s.messages.filter(t => t.includes('Tool finished. Done.')).length === n)
    }
    const first = await request('RUN_TOOL_ONE')
    assert.deepEqual(writes(), [])
    await bounds()
    screenshot('dual-approval')
    await desktopShot('approval')
    const current = await observe()
    assert.ok(current.fullyVisible, `Both approval buttons must fit and be tappable: ${current.labels}`)
    console.log('PASS: Android approval and rejection each expose their four edges and a full touch target')
    assert.equal(current.approval, first.approval)
    assert.ok(current.detail.includes(`echo dalapp-approval-test >> "${marker}"`), 'Expected only the isolated marker operation')
    await tap(current.allow)
    await resolved(1)
    assert.deepEqual(writes(), ['dalapp-approval-test'])
    console.log('PASS: Android allowed once, desktop cleared approval, exactly one write')
    const second = await request('RUN_TOOL_TWO')
    assert.notEqual(second.approval, first.approval)
    key(223)
    try {
      await until(() => shell('dumpsys','power').includes('mWakefulness=Asleep'), 'screen asleep')
      await approval.getByRole('button', {name:'Reject', exact:true}).click()
      await completed(3)
    } finally {
      key(224)
      shell('wm','dismiss-keyguard')
    }
    await resolved(2)
    assert.deepEqual(writes(), ['dalapp-approval-test'])
    screenshot('dual-rejected')
    console.log('PASS: repeat action required a new approval, desktop rejected while Android slept, Android cleared it without another write')
    const start = await waitPhone('empty editor', s => s.editor && !s.draft)
    await tap(start.editor)
    await input('SLOW')
    await waitPhone('typed on Android', s => s.draft === 'SLOW' && s.send && s.height < start.height - 100)
    if (shell('dumpsys', 'input_method').includes('mInputShown=true')) key(4)
    await mobile.cut()
    await waitPhone('offline before submission', s => s.draft === 'SLOW' && s.height >= start.height - 1)
    screenshot('dual-before-send')
    await mobile.restore()
    await until(mobile.connected, 'Android link restored before sending')
    const ready = await waitPhone('ready to send', s => s.draft === 'SLOW' && s.send && s.height >= start.height - 1)
    assert.equal((await events()).filter(e => e.type === 'user/message' && e.data.source.kind === 'user').length, 3)
    console.log('PASS: offline draft survived reconnection without a host prompt')
    await tap(ready.send)
    await reply.filter({hasText:'part3 '}).first().waitFor()
    await waitPhone('Android sees partial stream', s => s.messages.some(t => t.includes('part3')))
    await mobile.cut()
    screenshot('dual-offline')
    const rows = await completed(4)
    const full = Array.from({length:40}, (_, i) => `part${i+1}`).join(' ')
    await reply.filter({hasText:full}).first().waitFor()
    await desktopShot('complete')
    const offline = await observe()
    assert.ok(!offline.messages.some(t => t.includes('part40')), 'Android did not disconnect mid-stream')
    assert.ok(rows.some(e => e.type === 'assistant/message' && e.data.message.content.some(b => b.text?.trim() === full)))
    await mobile.restore()
    const restored = await waitPhone('full stream after restoring mobile link', s => s.messages.some(t => t.trim() === full))
    assert.equal(restored.messages.filter(t => t.trim() === full).length, 1)
    const prompts = (await events()).filter(e => e.type === 'user/message' && e.data.source.kind === 'user')
    for (const type of ['approval/asked', 'approval/decided', 'tool/result']) assert.equal(rows.filter(event => event.type === type).length, 2, type)
    assert.deepEqual(prompts.map(e => e.data.content[0].text), ['BEFORE_PHONE', 'RUN_TOOL_ONE', 'RUN_TOOL_TWO', 'SLOW'])
    assert.deepEqual(writes(), ['dalapp-approval-test'])
    screenshot('dual-restored')
    console.log('PASS: Android sent once, desktop completed all 40 parts offline, Android caught up without resending')
    await tap(restored.editor)
    await input('ACKCHECK')
    await waitPhone('unacknowledged-send draft', s => s.draft === 'ACKCHECK' && s.send && s.height < start.height - 100)
    key(4)
    const pending = await waitPhone('send ready', s => s.draft === 'ACKCHECK' && s.send && s.height >= start.height - 1)
    await mobile.holdReplies()
    await tap(pending.send)
    await completed(5)
    assert.ok(!(await observe()).messages.some(t => t.includes('ACKCHECK')))
    await mobile.cut()
    screenshot('dual-no-ack')
    await mobile.restore()
    const synced = await waitPhone('reconcile lost acknowledgement', s => s.messages.some(t => t.includes('ACKCHECK')))
    assert.equal(synced.prompts.filter(t => t === 'ACKCHECK').length, 1)
    assert.equal(synced.messages.filter(t => t.includes('ACKCHECK')).length, 1)
    assert.equal((await events()).filter(e => e.type === 'user/message' && e.data.source.kind === 'user').length, 5)
    screenshot('dual-ack-restored')
    console.log('PASS: response lost after host acceptance, one prompt and one reply after reconnect')
  } catch (error) {
    if (new URL(page.url()).search === '') await desktopShot('failure')
    console.log('Phone state:', await observe(), 'writes:', writes(), 'host events:', (await events()).map(e=>e.type))
    throw error
  } finally {
    await browser.close()
  }
}
