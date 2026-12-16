import assert from 'node:assert/strict'
import { richChinese } from './rich-markdown-fixture.mjs'

function markdownState(point, chinese) {
  const chat = document.querySelector('[data-conversation-content][data-conversation-region="chat"]')
  const paragraph = [...(chat?.querySelectorAll('[data-chat-flow-kind="assistant-step"] p') ?? [])]
    .find(node => node.textContent.startsWith(chinese))
  const reply = paragraph?.closest('[data-chat-flow-kind="assistant-step"]')
  const table = reply?.querySelector('table')
  const code = reply?.querySelector('pre')
  if (!table || !code) return null
  const measure = element => ({ width: element.clientWidth, overflow: element.scrollWidth - element.clientWidth, left: element.scrollLeft })
  const outer = new Set([document.scrollingElement, chat])
  for (let node = reply.parentElement; node; node = node.parentElement) {
    const { overflowX, overflowY } = getComputedStyle(node)
    if (/(auto|scroll)/.test(`${overflowX} ${overflowY}`)) outer.add(node)
  }
  const range = document.createRange()
  range.selectNodeContents(paragraph)
  const lines = [...range.getClientRects()]
  const touchArea = element => {
    const rect = element.getBoundingClientRect()
    const left = Math.max(rect.left, 0), right = Math.min(rect.right, innerWidth)
    const top = Math.max(rect.top, 0), bottom = Math.min(rect.bottom, innerHeight)
    let gesture = null
    for (let y = top + 8; y < bottom - 4; y += 8) {
      if (right - left < 120) break
      const from = left + (right - left) * 0.8, to = left + (right - left) * 0.2
      if ([from, to].every(x => element.contains(document.elementFromPoint(x, y)))) {
        gesture = [from, to].map(x => ({ x, y, viewport: innerWidth }))
        break
      }
    }
    return { top: rect.top, gesture, inViewport: rect.left >= -1 && rect.right <= innerWidth + 1 }
  }
  const scrollRegion = start => {
    let element = start
    while (element !== reply && !/(auto|scroll)/.test(getComputedStyle(element).overflowX)) element = element.parentElement
    return { ...measure(element), ...touchArea(element), local: element !== reply }
  }
  const describe = node => [...node.attributes].filter(attribute => attribute.name.startsWith('data-') || attribute.name === 'class')
    .map(attribute => `${attribute.name}=${attribute.value}`).join(' ') || node.tagName
  const spills = element => {
    const { left, right } = element.getBoundingClientRect()
    return [...element.querySelectorAll('*')].flatMap(node => {
      const bounds = node.getBoundingClientRect()
      const outside = Math.max(left - bounds.left, bounds.right - right)
      if (!bounds.width || !bounds.height || outside <= 1) return []
      for (let parent = node.parentElement; parent !== element; parent = parent.parentElement) {
        if (getComputedStyle(parent).overflowX !== 'visible') return []
      }
      return [{ outside: Math.round(outside), node: describe(node), parent: describe(node.parentElement), markdown: reply.contains(node) }]
    }).sort((a, b) => b.outside - a.outside).slice(0, 6)
  }
  const wrap = reply.querySelector('[data-code-block-banner] button[aria-pressed]')
  const replyBounds = reply.getBoundingClientRect()
  return {
    viewport: innerWidth, height: innerHeight,
    lines: new Set(lines.map(line => line.top)).size,
    prose: { ...touchArea(paragraph), left: paragraph.getBoundingClientRect().left },
    proseInViewport: lines.every(line => line.left >= -1 && line.right <= innerWidth + 1),
    replyInViewport: replyBounds.left >= -1 && replyBounds.right <= innerWidth + 1,
    outer: [...outer].map(node => ({ ...measure(node), region: node.getAttribute('data-conversation-region') ?? node.tagName,
      overflowX: getComputedStyle(node).overflowX, document: node === document.scrollingElement,
      spills: node.scrollWidth > node.clientWidth + 1 ? spills(node) : [],
    })), table: scrollRegion(table), code: scrollRegion(code),
    wrap: { pressed: wrap?.getAttribute('aria-pressed'), hit: point(wrap), top: wrap?.getBoundingClientRect().top },
  }
}

export function composerState(point, label) {
  const card = document.querySelector('[data-composer-card]')
  const input = card?.querySelector('[data-composer-input][contenteditable="true"]')
  const send = [...(card?.querySelectorAll('button[aria-label]') ?? [])].find(button => button.getAttribute('aria-label') === label)
  if (!input || !send) return null
  const { offsetLeft, offsetTop, width, height } = visualViewport
  const inspect = element => {
    const { left, top, right, bottom } = element.getBoundingClientRect()
    return { left, top, right, bottom, hit: point(element),
      inside: left >= offsetLeft - 1 && top >= offsetTop - 1 && right <= offsetLeft + width + 1 && bottom <= offsetTop + height + 1 }
  }
  return { layoutWidth: innerWidth, visualHeight: height, focused: input.contains(document.activeElement),
    draft: input.innerText.replaceAll('\u200b', '').trim(), editor: inspect(input), send: inspect(send), enabled: !send.disabled }
}

export async function verifyRichMarkdown({ web, until, screenshot, bounds, shell, input, key, keyboardShown, leaveAndReturn, sendLabel }) {
  const read = () => web.read(markdownState, richChinese)
  const layout = await until(read, 'rich fixture renders Chinese prose, table and fenced code')
  screenshot('rich-markdown')
  const unscrolled = state => {
    const leaking = state.outer.filter(region => Math.abs(region.left) > 1 ||
      (region.overflow > 1 && (region.document || /^(auto|scroll)$/.test(region.overflowX) || region.spills.some(item => item.markdown))))
    assert.ok(!leaking.length && state.replyInViewport && state.proseInViewport,
      `Markdown escaped the WebView or caused page-level horizontal scrolling: ${JSON.stringify({ leaking, reply: state.replyInViewport, prose: state.proseInViewport })}`)
  }
  console.log(`Rich layout on ${layout.viewport}px WebView: ${JSON.stringify(layout.outer)}`)
  unscrolled(layout)
  assert.ok(layout.lines > 1, 'Chinese prose did not wrap inside the WebView')
  const native = await bounds()
  const pixel = ({ x, y, viewport }) => {
    const scale = (native.right - native.left) / viewport
    return [Math.round(native.left + x * scale), Math.round(native.top + y * scale)].map(String)
  }
  const swipe = (from, to) => shell('input', 'swipe', ...pixel(from), ...pixel(to), '400')
  const reveal = async (kind, target) => {
    let state = await read()
    for (let step = 0; !state[kind][target] && step < 6; step++) {
      const { height, viewport } = state
      const above = state[kind].top < height / 2
      // The lower prose is below the table and code scrollers on first load.
      const x = viewport * 0.43
      const y = height * (above ? 0.73 : 0.82)
      swipe({ x, y, viewport }, { x, y: y + height * (above ? 0.15 : -0.28), viewport })
      await bounds()
      state = await read()
    }
    assert.ok(state[kind][target], `Could not expose ${kind} ${target}: ${JSON.stringify(state[kind])}`)
    return state
  }
  const beforeProseSwipe = await reveal('prose', 'gesture')
  swipe(...beforeProseSwipe.prose.gesture)
  const afterProseSwipe = await read()
  unscrolled(afterProseSwipe)
  assert.ok(Math.abs(afterProseSwipe.prose.left - beforeProseSwipe.prose.left) <= 1,
    'A horizontal Android swipe moved the Chinese prose')
  assert.equal(layout.wrap.pressed, 'true', 'The default code wrapping preference must stay on')
  assert.ok(layout.code.overflow <= 1, `Wrapped code overflowed: ${JSON.stringify(layout.code)}`)
  const setWrap = async enabled => {
    const { wrap } = await reveal('wrap', 'hit')
    shell('input', 'tap', ...pixel(wrap.hit))
    return until(async () => {
      const next = await read()
      return next.wrap.pressed === String(enabled) && (enabled ? next.code.overflow <= 1 : next.code.overflow > 30) && next
    }, `${enabled ? 'restoring' : 'disabling'} code wrapping changes horizontal overflow`)
  }
  for (const [kind, other] of [['table', 'code'], ['code', 'table']]) {
    if (kind === 'code') await setWrap(false)
    const state = await reveal(kind, 'gesture')
    assert.ok(state[kind].local && state[kind].inViewport && state[kind].overflow > 30,
      `${kind} must overflow only inside its own scroll area: ${JSON.stringify(state[kind])}`)
    screenshot(`rich-${kind}-before`)
    swipe(...state[kind].gesture)
    const scrolled = await until(async () => {
      const next = await read()
      return next[kind].left > state[kind].left + 8 && next
    }, `horizontal Android swipe moves the ${kind}`)
    assert.equal(scrolled[other].left, state[other].left, `Swiping ${kind} moved ${other}`)
    unscrolled(scrolled)
    screenshot(`rich-${kind}-scrolled`)
  }
  unscrolled(await setWrap(true))
  screenshot('rich-code-wrapped-again')
  console.log('PASS: Chinese prose wrapped; Android swipes scrolled the table and unwrapped code independently without horizontal WebView or chat scroll; original code wrapping was restored')

  const composer = () => web.read(composerState, sendLabel)
  const closed = await until(async () => {
    const state = await composer()
    return state?.editor.hit && state
  }, 'rich session composer touch target')
  shell('input', 'tap', ...pixel(closed.editor.hit))
  await until(async () => (await composer())?.focused && keyboardShown(), 'Android IME shown in the rich session')
  const draft = 'richdraftcheck'
  await input(draft)
  const typed = await until(async () => {
    const state = await composer()
    return state?.draft === draft && state.enabled && keyboardShown() && state
  }, 'rich session draft entered with Android IME shown')
  screenshot('rich-keyboard-draft')
  const resized = await bounds()
  const nativeBox = ({ bottom, top }) => {
    const scale = (resized.right - resized.left) / typed.layoutWidth
    return top >= -1 && resized.top + bottom * scale <= resized.bottom + 2
  }
  assert.ok(typed.visualHeight < closed.visualHeight, `Android IME did not reduce the visual viewport: ${closed.visualHeight} → ${typed.visualHeight}`)
  for (const [label, rect] of [['Input', typed.editor], ['Send button', typed.send]]) {
    assert.ok(rect.inside && rect.hit && nativeBox(rect), `${label} is not inside the visible WebView above the Android IME: ${JSON.stringify({ rect, resized })}`)
  }
  key(4)
  await until(async () => !keyboardShown() && (await composer())?.draft === draft, 'closing the Android IME retained the rich session draft')
  web = await leaveAndReturn()
  await until(async () => (await composer())?.draft === draft, 'returning to the rich session retained its draft')
  screenshot('rich-retained-draft')
  console.log(`PASS: Android IME reduced WebView visual height ${closed.visualHeight} → ${typed.visualHeight} CSS px; input and enabled Send stayed in view, and the draft survived returning`)
}
