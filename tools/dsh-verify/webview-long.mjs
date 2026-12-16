// Long-session probe: real Android swipes and taps on a session with deep history,
// then one long streamed code answer. Observation only; DSH handles every input.
import assert from 'node:assert/strict'
import { writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'

function startProbe() {
  const metrics = { loaf: [], tasks: [], scrolls: [], taps: [] }
  const controller = new AbortController()
  const options = { capture: true, passive: true, signal: controller.signal }
  const loaf = new PerformanceObserver(list => { for (const e of list.getEntries()) metrics.loaf.push({
    t: Math.round(e.startTime), d: Math.round(e.duration), block: Math.round(e.blockingDuration ?? 0),
    style: Math.round(e.styleAndLayoutStart ? e.startTime + e.duration - e.styleAndLayoutStart : 0),
    scripts: (e.scripts ?? []).filter(x => x.duration > 15).map(x => [x.invokerType, x.invoker?.slice(0, 50),
      (x.sourceURL || '').split('/').pop()?.slice(0, 40), Math.round(x.duration), Math.round(x.forcedStyleAndLayoutDuration ?? 0)]),
  }) })
  if (PerformanceObserver.supportedEntryTypes.includes('long-animation-frame')) loaf.observe({ type: 'long-animation-frame' })
  const tasks = new PerformanceObserver(list => metrics.tasks.push(...list.getEntries().map(e => Math.round(e.duration))))
  tasks.observe({ type: 'longtask' })
  // Scroll events fire at most once per rendered frame while scrolling.
  document.addEventListener('scroll', e => metrics.scrolls.push(Math.round(e.timeStamp)), options)
  let pending
  const toggle = () => document.querySelector('[data-dalapp-options]')
  document.addEventListener('pointerup', e => {
    if (e.target.closest('[data-dalapp-options]')) { pending = { start: e.timeStamp }; metrics.taps.push(pending) }
  }, options)
  const observer = new MutationObserver(() => {
    if (pending && pending.dom == null && toggle()?.getAttribute('aria-expanded') === 'true') {
      pending.dom = Math.round(performance.now() - pending.start)
      const tap = pending
      requestAnimationFrame(() => { tap.frame = Math.round(performance.now() - tap.start) })
      pending = null
    }
  })
  observer.observe(document.body, { subtree: true, attributes: true, attributeFilter: ['aria-expanded'] })
  window.__dalappLong = () => {
    controller.abort(); loaf.disconnect(); tasks.disconnect(); observer.disconnect()
    delete window.__dalappLong
    return metrics
  }
}

function chatState(point) {
  const chat = document.querySelector('[data-conversation-content][data-conversation-region="chat"]')
  const card = document.querySelector('[data-composer-card]')
  const editor = card?.querySelector('[data-composer-input]')
  const options = card?.querySelector('[data-dalapp-options]')
  const rows = chat?.querySelectorAll('[data-chat-flow-kind]').length ?? 0
  const scroller = [...(chat?.querySelectorAll('*') ?? [])].find(el => el.scrollHeight > el.clientHeight + 40 &&
    /(auto|scroll)/.test(getComputedStyle(el).overflowY))
  const r = scroller?.getBoundingClientRect()
  return {
    rows, nodes: chat?.getElementsByTagName('*').length ?? 0,
    top: scroller ? Math.round(scroller.scrollTop) : null,
    middle: r && { x: r.x + r.width / 2, y1: r.y + r.height * 0.3, y2: r.y + r.height * 0.8, viewport: innerWidth },
    editor: point(editor), draft: editor?.innerText.replaceAll('\u200b', '').trim(),
    send: point(card?.querySelector('button[aria-label="Send message"]:enabled')),
    options: point(options), open: options?.getAttribute('aria-expanded') === 'true',
    last: [...document.querySelectorAll('[data-chat-flow-kind="assistant-step"]')].at(-1)?.innerText.slice(-40),
  }
}

const summary = m => {
  const gaps = m.scrolls.slice(1).map((t, i) => t - m.scrolls[i]).filter(g => g < 500)
  const sorted = [...gaps].sort((a, b) => a - b)
  const pct = p => sorted.length ? sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * p))] : null
  const top = [...m.loaf].sort((a, b) => b.d - a.d).slice(0, 6)
  return {
    scrollEvents: m.scrolls.length, scrollGapP50: pct(0.5), scrollGapP95: pct(0.95), scrollGapsOver50: gaps.filter(g => g > 50).length,
    loafCount: m.loaf.length, loafTotal: m.loaf.reduce((a, e) => a + e.d, 0), loafMax: top[0]?.d ?? 0, longTasks: m.tasks.length,
    taps: m.taps, worstFrames: top,
  }
}

export async function measureLong({ web, artifacts, events, until, bounds, shell, input, screenshot }) {
  const view = await bounds()
  const px = ({ x, y, viewport }) => {
    const ratio = (view.right - view.left) / viewport
    return [Math.round(view.left + x * ratio), Math.round(view.top + y * ratio)]
  }
  const tap = p => shell('input', 'tap', ...px(p).map(String))
  const read = () => web.read(chatState)
  const ready = (test, what, timeout) => until(async () => { const s = await read(); return test(s) && s }, what, timeout)
  const results = {}
  const phase = async (name, body) => {
    await web.read(startProbe)
    await body()
    await delay(800)
    const m = await web.read(() => window.__dalappLong())
    const s = await read()
    results[name] = { rows: s.rows, nodes: s.nodes, ...summary(m) }
    console.log('LONG', name, JSON.stringify({ ...results[name], worstFrames: results[name].worstFrames.slice(0, 3) }))
  }
  if (process.env.DALAPP_SHEET_OFF) await web.read(() => { document.getElementById('dalapp-android-style').disabled = true })
  if (process.env.DALAPP_NO_HAS) await web.read(() => {
    const sheet = document.getElementById('dalapp-android-style')
    const css = new CSSStyleSheet(); css.replaceSync(sheet.textContent)
    sheet.textContent = [...css.cssRules].map(r => r.cssText).filter(t => !t.includes(':has(')).join('\n')
  })
  if (process.env.DALAPP_CONTAIN) await web.read(css => {
    const style = document.createElement('style'); style.id = 'dalapp-contain-experiment'; style.textContent = css; document.head.appendChild(style)
  }, process.env.DALAPP_CONTAIN)
  const initial = await ready(s => s.middle && s.rows > 0, 'long session visible')
  console.log('LONG initial rows', initial.rows, 'nodes', initial.nodes)
  const swipe = async (up, n) => {
    for (let i = 0; i < n; i++) {
      const s = await read()
      const [x, y1] = px({ x: s.middle.x, y: s.middle.y1, viewport: s.middle.viewport })
      const [, y2] = px({ x: s.middle.x, y: s.middle.y2, viewport: s.middle.viewport })
      shell('input', 'swipe', String(x), String(up ? y1 : y2), String(x), String(up ? y2 : y1), '180')
      await delay(500)
    }
  }
  const optionsTaps = async () => {
    for (let i = 0; i < 3; i++) {
      tap((await ready(s => s.options && !s.open, 'options rest')).options)
      const open = await ready(s => s.open && s.options, 'options open')
      tap(open.options)
      await ready(s => !s.open, 'options closed')
    }
  }
  await phase('freshTaps', optionsTaps)
  await phase('scrollHistory', () => swipe(true, 14))
  await phase('scrollBack', () => swipe(false, 18))
  // Second pass over the same rows: separates first-render cost from steady scrolling.
  await phase('scrollHistory2', () => swipe(true, 14))
  await phase('scrollBack2', () => swipe(false, 18))
  await phase('deepTaps', optionsTaps)
  await phase('streamCode', async () => {
    const text = 'STREAM_CODE'
    tap((await ready(s => !s.open && s.editor, 'editor')).editor)
    await until(() => shell('dumpsys', 'input_method').includes('mInputShown=true'), 'keyboard')
    await input(text)
    tap((await ready(s => s.draft === text && s.send, 'sendable')).send)
    await ready(s => s.last?.includes('Done streaming'), 'stream complete', 120000)
  })
  screenshot('long-end')
  writeFileSync(join(artifacts, 'long.json'), JSON.stringify(results, null, 2))
}
