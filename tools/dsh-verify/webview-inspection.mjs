// Observe the debuggable Android WebView without injecting app code or replacing touch input.
import assert from 'node:assert/strict'
import { once } from 'node:events'

export async function openInspection({ adb, until, pkg, origin }) {
  const pid = adb('shell', 'pidof', pkg).trim()
  assert.match(pid, /^\d+$/, 'Expected exactly one Dalapp debug process')
  const port = adb('forward', 'tcp:0', `localabstract:webview_devtools_remote_${pid}`).trim()
  assert.match(port, /^\d+$/, 'ADB did not allocate a WebView inspection port')
  const removeForward = () => adb('forward', '--remove', `tcp:${port}`)
  let socket
  try {
    const page = await until(async () => {
      const response = await fetch(`http://127.0.0.1:${port}/json/list`, { signal: AbortSignal.timeout(1500) })
        .catch(() => null) // WebView may not have opened its local DevTools socket yet.
      if (!response?.ok) return false
      return (await response.json()).find(target => target.type === 'page' && new URL(target.url).origin === origin)
    }, 'Dalapp debug WebView DevTools target')
    const url = new URL(page.webSocketDebuggerUrl)
    assert.equal(url.host, `127.0.0.1:${port}`)
    socket = new WebSocket(url)
    await once(socket, 'open', { signal: AbortSignal.timeout(5000) })
    let id = 0
    return {
      async read(probe, args = null) {
        const requestId = ++id
        const signal = AbortSignal.timeout(30000)
        const response = once(socket, 'message', { signal })
        socket.send(JSON.stringify({ id: requestId, method: 'Runtime.evaluate', params: {
          expression: `(${probe})(${hitPoint}, ${JSON.stringify(args)})`, returnByValue: true,
        } }))
        let reply = JSON.parse((await response)[0].data)
        while (reply.id !== requestId) reply = JSON.parse((await once(socket, 'message', { signal }))[0].data)
        assert.ok(!reply.error && !reply.result?.exceptionDetails, 'WebView inspection failed')
        return reply.result.result.value
      },
      close() { socket.close(); removeForward() },
    }
  } catch (error) {
    socket?.close()
    removeForward()
    throw error
  }
}

function hitPoint(element, rect = element?.getBoundingClientRect()) {
  if (!rect?.width || !rect.height) return null
  const x = rect.x + rect.width / 2, y = rect.y + rect.height / 2
  const target = document.elementFromPoint(x, y)
  return target && element.contains(target) ? { x, y, viewport: innerWidth } : null
}

export function readingState(point) {
  const chat = document.querySelector('[data-conversation-content][data-conversation-region="chat"]')
  const size = chat?.querySelector('button.dalapp-size')
  const reply = chat?.querySelector('[data-chat-flow-kind="assistant-step"] p')
  if (!reply || size?.disabled || !point(size)) return null
  return { label: size.getAttribute('aria-label'), pressed: size.getAttribute('aria-pressed'),
    font: Number.parseFloat(getComputedStyle(reply).fontSize), viewport: innerWidth }
}

export function replyMenuState(point) {
  const chat = document.querySelector('[data-conversation-content][data-conversation-region="chat"]')
  const completed = chat?.querySelector('[data-clock="end"]')
  const paragraph = chat?.querySelector('[data-chat-flow-kind="assistant-step"] p')
  const more = completed?.querySelector('button.dalapp-more')
  let reply = null
  if (completed && paragraph) {
    const text = document.createRange()
    text.selectNodeContents(paragraph)
    for (const rect of text.getClientRects()) {
      reply = point(paragraph, rect)
      if (reply) break
    }
  }
  const sheet = document.querySelector('dialog.dalapp-sheet[open]')
  return { reply, more: point(more),
    open: !!sheet?.checkVisibility({ checkVisibilityCSS: true }) }
}

export function modelMenuState(point) {
  const composer = document.querySelector('[data-composer-card]')
  const trigger = composer?.querySelector('[data-slot="conversation.input.model"] button[aria-haspopup="menu"]')
  const menu = document.querySelector('[data-model-menu]')
  const open = !!menu?.checkVisibility({ checkVisibilityCSS: true })
  return {
    trigger: point(trigger), open,
    models: open && point(menu.querySelector(':scope > button[role="menuitem"]:has([data-model-id])')),
    mock2: open && point(menu.querySelector('[role="menuitemradio"]:has([data-model-id="mock-2"])')),
    selected: trigger?.querySelector('[data-model-id]')?.getAttribute('data-model-id'),
  }
}

export function drawerState() {
  const drawer = document.querySelector('[data-sidebar-drawer]')
  const mask = drawer?.querySelector('[data-sidebar-mask]')
  if (!drawer) return null
  return { open: !drawer.hasAttribute('data-sidebar-collapsed') && !!mask?.getClientRects().length,
    settling: drawer.getAnimations({ subtree: true }).some(animation =>
      animation instanceof CSSTransition && animation.playState === 'running') }
}
