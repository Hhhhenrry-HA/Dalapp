// Passive instrumentation on a disposable WebView. Only Android input drives the UI.
import assert from 'node:assert/strict'
import { writeFileSync } from 'node:fs'
import { join } from 'node:path'

function startProbe() {
  const card = document.querySelector('[data-composer-card]')
  const toggle = card.querySelector('[data-dalapp-options]')
  const add = card.querySelector('button[aria-haspopup=listbox]')
  const editor = card.querySelector('[data-composer-input]')
  const controller = new AbortController()
  const metrics = { taps: [], tasks: [], frames: [], heights: [], timeline: [] }
  const mark = (what, extra) => metrics.timeline.push({ t: Math.round(performance.now()), what, ...extra })
  visualViewport.addEventListener('resize', () => { metrics.heights.push(Math.round(visualViewport.height)); mark('resize', { h: Math.round(visualViewport.height) }) }, { signal: controller.signal })
  const options = { capture: true, passive: true, signal: controller.signal }
  let pending, down, input, sent
  const list = () => !!card.querySelector('[data-composer-overlay] [role=listbox]')
  // Observe slow frames without forcing WebView to produce new frames while idle.
  const frames = new PerformanceObserver(entries => { for (const e of entries.getEntries()) {
    metrics.frames.push(Math.round(e.duration))
    if (e.duration > 150) mark('loaf', { start: Math.round(e.startTime), d: Math.round(e.duration), block: Math.round(e.blockingDuration ?? 0), render: Math.round(e.renderStart ? e.startTime + e.duration - e.renderStart : 0), style: Math.round(e.styleAndLayoutStart ? e.startTime + e.duration - e.styleAndLayoutStart : 0), scripts: (e.scripts ?? []).filter(x => x.duration > 20).map(x => [x.invokerType, x.invoker?.slice(0,60), (x.sourceURL||'').split('/').pop()?.slice(0,40), Math.round(x.duration), Math.round(x.forcedStyleAndLayoutDuration ?? 0)]) })
  } })
  if (PerformanceObserver.supportedEntryTypes.includes('long-animation-frame')) frames.observe({ type: 'long-animation-frame' })
  const long = new PerformanceObserver(entries => metrics.tasks.push(...entries.getEntries().map(e => Math.round(e.duration))))
  long.observe({ type: 'longtask' })
  document.addEventListener('pointerdown', e => { down = e.timeStamp; mark('down', { ev: Math.round(e.timeStamp), x: Math.round(e.clientX), y: Math.round(e.clientY), tag: e.target.closest('button')?.getAttribute('aria-label') ?? e.target.tagName }) }, options)
  for (const type of ['touchstart','touchend','touchcancel','mousedown','focusout','focusin','beforeinput','keydown','pointercancel']) document.addEventListener(type, e => mark(type, { ev: Math.round(e.timeStamp), tag: e.target?.tagName }), options)
  document.addEventListener('pointerup', e => {
    const button = e.target.closest('button')
    if (!button || !card.contains(button)) return
    const kind = button === toggle ? 'options' : button === add ? 'add' : 'send'
    const tap = { kind, start: e.timeStamp, downToUp: Math.round(e.timeStamp - down) }
    metrics.taps.push(tap)
    mark('up', { kind, ev: Math.round(e.timeStamp) })
    pending = tap
    if (kind === 'send') sent = tap
  }, options)
  document.addEventListener('click', e => {
    mark('click', { ev: Math.round(e.timeStamp), detail: e.detail })
    if (pending && pending.click == null) pending.click = Math.round(performance.now() - pending.start)
  }, options)
  document.addEventListener('input', e => {
    if (!editor.contains(e.target)) return
    input = e.timeStamp
    requestAnimationFrame(() => { metrics.inputFrame = Math.round(performance.now() - input) })
  }, options)
  let phase
  const observer = new MutationObserver(records => {
    const now = editor.isConnected ? editor.dataset.phase : 'detached'
    if (now !== phase) { mark('phase', { v: now }); phase = now }
    const elapsed = tap => Math.round(performance.now() - tap.start)
    const tap = pending
    if (tap && (tap.kind === 'options' ? toggle.getAttribute('aria-expanded') === 'true' :
      tap.kind === 'add' ? list() : card.querySelector('button[data-sending]') || ['adjudicating','submitting','sending'].includes(editor.dataset.phase))) {
      tap.dom = elapsed(tap)
      requestAnimationFrame(() => { tap.nextFrame = elapsed(tap) })
      pending = null
    }
    if (sent && sent.bubble == null && records.some(r => r.addedNodes.length) && document.querySelectorAll('[data-message-bubble]').length > metrics.initial) {
      sent.bubble = elapsed(sent)
      mark('bubble')
    }
  })
  metrics.initial = document.querySelectorAll('[data-message-bubble]').length
  observer.observe(document.body, { childList: true, subtree: true, attributes: true,
    attributeFilter: ['aria-expanded','contenteditable','disabled','data-sending','data-phase'] })
  window.__dalappMeasure = () => {
    controller.abort(); observer.disconnect(); long.disconnect(); frames.disconnect()
    delete window.__dalappMeasure
    return metrics
  }
}

function state(point) {
  const card = document.querySelector('[data-composer-card]')
  const edit = card.querySelector('[data-composer-input]')
  const options = card.querySelector('[data-dalapp-options]')
  return { editor: point(edit), draft: edit.innerText.replaceAll('\u200b','').trim(),
    send: point(card.querySelector('button[aria-label="Send message"]:enabled')),
    options: point(options), open: options.getAttribute('aria-expanded') === 'true',
    add: point(card.querySelector('button[aria-haspopup=listbox]')),
    list: !!card.querySelector('[data-composer-overlay] [role=listbox]'),
    last: [...document.querySelectorAll('[data-chat-flow-kind="assistant-step"] p')].at(-1)?.innerText }
}

export async function measure({ web, mobile, artifacts, events, until, bounds, shell, key, input, screenshot }) {
  const view = await bounds()
  const tap = ({ x, y, viewport }) => {
    const ratio = (view.right-view.left)/viewport
    shell('input','tap',String(Math.round(view.left+x*ratio)),String(Math.round(view.top+y*ratio)))
  }
  const ready = (test, what) => until(async () => { const s = await web.read(state); return test(s) && s },what)
  const rows = []
  for (const ms of [0, 150, 300]) {
    await mobile.latency(ms)
    await web.read(startProbe)
    for (let i = 0; i < 3; i++) {
      tap((await ready(s => s.add && !s.open && !s.list,'rest')).add)
      await ready(s => s.list,'plus opened')
      // Wait for a displayed menu before pressing Back, not just its DOM mount.
      await web.read(() => { requestAnimationFrame(() => requestAnimationFrame(() => { window.__dalappPainted = true })) })
      await until(() => web.read(() => { const done = window.__dalappPainted; delete window.__dalappPainted; return done }), 'menu frame')
      key(4)
      tap((await ready(s => s.options && !s.list,'plus closed')).options)
      const expanded = await ready(s => s.open && s.options,'options open')
      tap(expanded.options)
    }
    const text = `perf${ms}`
    if (process.env.DALAPP_SHEET_OFF) await web.read(() => { document.getElementById('dalapp-android-style').disabled = true })
    tap((await ready(s => !s.open && s.editor,'edit')).editor)
    await until(() => shell('dumpsys','input_method').includes('mInputShown=true'),'keyboard')
    await input(text)
    const composed = await ready(s => s.draft === text && s.send, 'sendable draft')
    tap(composed.send)
    try { await ready(s => s.last?.endsWith(text) && !s.draft,'reply on phone') } catch (error) {
      const m = await web.read(() => window.__dalappMeasure?.())
      const at = composed.send
      console.log('SENDFAIL tapped', JSON.stringify(at), 'timeline', JSON.stringify(m?.timeline.slice(-40)), 'taps', JSON.stringify(m?.taps.slice(-2)))
      console.log('SENDFAIL now', JSON.stringify(await web.read(state)))
      throw error
    }
    if (process.env.DALAPP_SHEET_OFF) await web.read(() => { document.getElementById('dalapp-android-style').disabled = false })
    await until(async () => (await events()).filter(e => e.type === 'turn/end').length === rows.length+2,'host completed once')
    assert.equal(shell('dumpsys','input_method').includes('mInputShown=true'),false,'keyboard after submission')
    const { frames, taps, tasks, inputFrame, heights, timeline } = await web.read(() => window.__dalappMeasure())
    const sendAt = taps.find(t => t.kind === 'send')?.start ?? 0
    const row = { addedRtt: ms, inputFrame, heights, slowFrames: frames, tasks, sendTimeline: timeline.filter(x => x.t >= sendAt - 400).map(x => ({ ...x, t: x.t - Math.round(sendAt) })), taps: taps.filter(t=>t.dom!=null || t.kind==='send') }
    assert.ok(row.taps.some(t=>t.kind==='send'))
    rows.push(row)
    console.log('PERF',JSON.stringify(row))
    writeFileSync(join(artifacts,'measure.json'),JSON.stringify(rows,null,2))
    screenshot(`perf-${ms}`)
  }
}
