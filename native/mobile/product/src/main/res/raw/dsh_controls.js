// DSH routes its command list through the focused editor. Keep that logical focus,
// but only ask Android for a keyboard when the user touches the editing surface.
const editorSelector = '[data-composer-input][contenteditable="true"]'
const addSelector = '[data-input-scroll] + div button[aria-haspopup="listbox"]'
const originalMode = new WeakMap()
function toolsMode(editor) {
  if (!editor || originalMode.has(editor)) return
  originalMode.set(editor, editor.getAttribute('inputmode'))
  editor.setAttribute('inputmode', 'none')
}
function typingMode(editor) {
  if (!editor || !originalMode.has(editor)) return
  const mode = originalMode.get(editor)
  if (mode === null) editor.removeAttribute('inputmode')
  else editor.setAttribute('inputmode', mode)
  originalMode.delete(editor)
}
// WebView may schedule the compatibility mouse sequence several frames after
// touch-up. Only the two reversible disclosures can take this shortcut. Leave
// text composition, scrolling, assistive clicks and all mutations to DSH.
function disclosureTaps(card, toggle) {
  let tap
  card.addEventListener('touchstart', e => {
    const target = e.target.closest('button')
    tap = null
    if (e.touches.length !== 1 || !target || (target !== toggle && !target.matches(addSelector))) return
    const { clientX, clientY, identifier } = e.touches[0]
    tap = { target, clientX, clientY, identifier, start: e.timeStamp }
  }, { passive: true })
  card.addEventListener('touchcancel', () => { tap = null }, { passive: true })
  card.addEventListener('touchend', e => {
    const t = tap
    tap = null
    if (!t || e.defaultPrevented || !e.cancelable || e.touches.length || e.timeStamp - t.start > 400) return
    const finger = e.changedTouches[0]
    if (finger.identifier !== t.identifier || Math.hypot(finger.clientX - t.clientX, finger.clientY - t.clientY) > 10) return
    if (t.target.disabled || card.querySelector('[data-composer-composing]') ||
        !t.target.contains(document.elementFromPoint(finger.clientX, finger.clientY))) return
    e.preventDefault()
    if (t.target === toggle) toggle.focus({ preventScroll: true })
    t.target.click()
  }, { passive: false })
}
// Never replace the editor, file picker, command callbacks or selection.
function attach(card) {
  if (card.querySelector('[data-dalapp-options]') || !card.querySelector('[data-input-scroll] + div input[type=file]')) return
  const button = document.createElement('button')
  button.type = 'button'
  button.dataset.dalappOptions = ''
  button.setAttribute('aria-label', label)
  button.setAttribute('aria-expanded', 'false')
  button.innerHTML = '<svg width="21" height="21" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true"><path d="M3 7h4m6 0h8M3 17h8m6 0h4"/><circle cx="10" cy="7" r="3"/><circle cx="14" cy="17" r="3"/></svg>'
  button.onclick = event => {
    event.stopPropagation()
    button.setAttribute('aria-expanded', String(button.getAttribute('aria-expanded') !== 'true'))
  }
  card.style.setProperty('--dalapp-hint', JSON.stringify(hint))
  card.style.setProperty('--dalapp-sending', JSON.stringify(sending))
  const collapse = () => button.setAttribute('aria-expanded', 'false')
  card.addEventListener('pointerdown', event => {
    if (event.target.closest('[data-input-scroll]')) {
      typingMode(card.querySelector(editorSelector))
      collapse()
    }
  }, true)
  // mousedown follows touch-up. Changing the viewport at pointerdown can move
  // the pressed button away from the finger and cancel its click.
  function onTool(event) {
    const target = event.target.closest('button')
    if (!target || target.disabled || target.closest('[data-input-scroll], [data-composer-overlay]')) return
    const editor = card.querySelector(editorSelector)
    if (!editor) return
    toolsMode(editor)
    if (!target.matches(addSelector)) return
    collapse()
    // Committing an IME candidate resets the command list. Let the browser
    // finish that edit before opening it, rather than reopening a dismissed menu.
    if (event.type === 'mousedown' && editor.hasAttribute('data-composer-composing')) {
      event.stopPropagation()
      editor.blur()
    }
  }
  card.addEventListener('mousedown', onTool, true)
  card.addEventListener('click', event => {
    if (event.detail === 0) { onTool(event); return }
    const add = event.target.closest(addSelector)
    if (!add || document.activeElement !== add) return
    event.stopPropagation()
    requestAnimationFrame(() => {
      if (add.isConnected && document.activeElement === add) add.click()
    })
  }, true)
  card.appendChild(button)
  disclosureTaps(card, button)
}
const selector = '[data-composer-card]'
document.querySelectorAll(selector).forEach(attach)
new MutationObserver(records => {
  for (const record of records) {
    if (!record.addedNodes.length || record.target.closest('[data-chat-flow-kind], [data-composer-input], [data-composer-overlay]')) continue
    for (const node of record.addedNodes) {
      if (node.nodeType !== Node.ELEMENT_NODE || !node.isConnected) continue
      if (node.matches(selector)) attach(node)
      else if (node.childElementCount && !node.matches('[data-chat-flow-kind]')) node.querySelectorAll(selector).forEach(attach)
    }
  }
}).observe(document.body, {childList: true, subtree: true})
