import assert from 'node:assert/strict'
import { composerState } from './webview-rich-markdown.mjs'

function operations(point) {
  const card = document.querySelector('[data-composer-card]')
  const toggle = card.querySelector('[data-dalapp-options]')
  const targets = toggle?.getAttribute('aria-expanded') === 'true'
    ? ['[data-slot="conversation.input.model"] button', '[data-slot="conversation.input.permission"] button']
    : ['button[aria-haspopup="listbox"]', '[data-dalapp-options]']
  return { height: visualViewport.height - card.getBoundingClientRect().top,
    add: point(card.querySelector('button[aria-haspopup="listbox"]')),
    adding: !!card.querySelector('[data-composer-overlay] [role="listbox"] [role="option"]')?.getClientRects().length,
    model: point(card.querySelector('[data-slot="conversation.input.model"] button[aria-haspopup="menu"]')),
    toggle: point(toggle), overflow: document.documentElement.scrollWidth - innerWidth,
    actions: targets.map(selector => {
      const el = card?.querySelector(selector)
      const box = el?.getBoundingClientRect()
      return el && point(el) && [Math.round(box.width), Math.round(box.height)]
    }) }
}

export async function verifyLayout({ web, until, screenshot, bounds, shell, input, key, landscapeIme }) {
  const before = shell('wm','size').match(/Override size: (\d+x\d+)/)?.[1] ?? 'reset'
  const density = Number(shell('wm','density').trim().split(' ').at(-1)) / 160
  const read = async () => (await web.read(composerState, 'Send message')) ?? web.read(composerState, '发送消息')
  const draft = 'layout'
  const keyboard = () => shell('dumpsys','input_method').includes('mInputShown=true')
  const check = state => {
    for (const rect of [state.editor, state.send]) assert.ok(rect.inside && rect.hit, JSON.stringify(state))
    assert.ok(state.send.right-state.send.left >= 47 && state.send.bottom-state.send.top >= 47)
  }
  try {
    for (const [name,w,h] of [['phone',360,800],['fold',700,800],['tablet',960,640],['landscape',800,360]]) {
      shell('wm','size',`${Math.round(w*density)}x${Math.round(h*density)}`)
      const view = await bounds()
      const state = await until(async () => {
        const s = await read()
        return s && Math.abs(s.layoutWidth-w)<3 && s.editor.hit && s.send.hit && s
      },`${name} editor`)
      screenshot(name)
      const controls = await web.read(operations)
      console.log(name, state.layoutWidth, state.visualHeight, JSON.stringify(controls))
      check(state)
      assert.ok(controls.height <= 72, `Bottom region too tall: ${controls.height}`)
      const tap = ({x,y,viewport}) => {
        const scale = (view.right-view.left)/viewport
        shell('input','tap',String(Math.round(view.left+x*scale)),String(Math.round(view.top+y*scale)))
      }
      const checkAdd = async (name, expectedDraft) => {
        tap((await web.read(operations)).add)
        await until(async () => (await web.read(operations)).adding, 'attachment menu open')
        await bounds()
        screenshot(name)
        assert.equal(keyboard(), false, 'Plus must not summon or keep the IME')
        assert.equal((await read()).draft, expectedDraft)
        key(4)
        await until(async () => !(await web.read(operations)).adding,'one Back closes plus')
        await bounds()
        assert.equal(keyboard(), false, 'Closing plus must not restore the IME')
      }
      if (name === 'phone') {
        assert.equal(keyboard(), false, 'Opening a conversation must not start typing')
        await checkAdd('plus-rest', '')
        tap(controls.toggle)
        await until(async () => {
          const s=await web.read(operations)
          return s.height>controls.height && s.actions.every(Boolean) && s
        },'model and permission in options')
        await bounds()
        const settled = await web.read(operations)
        assert.ok(settled.height>controls.height && settled.actions.every(Boolean), JSON.stringify(settled))
        console.log('expanded options', JSON.stringify(settled))
        await bounds()
        screenshot('remote-options')
        assert.equal(keyboard(), false, 'Options must not start typing')
        tap(settled.model)
        await until(() => web.read(() => !!document.querySelector('[data-model-menu]')?.getClientRects().length), 'model menu open')
        await bounds()
        screenshot('model-open')
        assert.equal(keyboard(), false, 'Browsing models must not start typing')
        key(4)
        await until(() => web.read(() => !document.querySelector('[data-model-menu]')?.getClientRects().length), 'one Back closes model menu')
        assert.equal(keyboard(), false, 'Dismissing a model menu must not start typing')
        tap(settled.toggle)
        await until(async () => (await web.read(operations)).height<=72,'options closed')
      }
      assert.ok(controls.overflow <= 1 && controls.actions.every(pair => pair && Math.min(...pair)>=47))
      if (name !== 'phone') assert.equal(state.draft,draft)
      if (name === 'phone' || (name === 'landscape' && landscapeIme)) {
        const scale = (view.right-view.left)/state.layoutWidth
        const {x,y} = state.editor.hit
        shell('input','tap',String(Math.round(view.left+x*scale)),String(Math.round(view.top+y*scale)))
        await until(keyboard,'IME visible')
        if (name === 'phone') await input(draft)
        const typed = await until(async () => {
          const s=await read()
          return s?.draft===draft && s.enabled && s.visualHeight<state.visualHeight && s
        }, 'enabled composer with keyboard')
        screenshot(`${name}-ime`)
        console.log(name,JSON.stringify(typed))
        check(typed)
        assert.ok((await web.read(operations)).actions.every(pair => pair && Math.min(...pair) >= 47), 'Tools must stay reachable with IME up')
        if (name === 'phone') {
          await checkAdd('plus-draft', draft)
          tap((await read()).editor.hit)
          await until(keyboard,'one tap resumes editing after plus')
        }
        key(4)
        await until(async () => !keyboard() && (await read())?.draft===draft,'retained draft')
      }
      if (name === 'phone') await checkWorkspace({ web, shell, screenshot, until, view, read, draft })
      console.log(`PASS: ${name} controls and draft`)
    }
  } finally { shell('wm','size',before) }
}

async function checkWorkspace({ web, shell, screenshot, until, view, read, draft }) {
  const locate = selector => web.read((point,css) => point(document.querySelector(css)),selector)
  const tap = async selector => {
    const {x,y,viewport} = await until(() => locate(selector),selector)
    const scale=(view.right-view.left)/viewport
    shell('input','tap',String(Math.round(view.left+x*scale)),String(Math.round(view.top+y*scale)))
  }
  const back = () => shell('input','swipe','1',String(view.y),String(Math.round(view.right*.55)),String(view.y),'320')
  assert.equal(shell('settings','get','secure','navigation_mode').trim(),'2','Use Android gesture navigation')
  await tap('[data-sidebar-right-expand]')
  await until(() => locate('[data-sidebar-right-toggle]'),'workspace guide')
  await tap('[data-sidebar-right-guide-entry="files"]')
  await until(() => web.read(() => document.querySelector('[data-files-page], [data-files-body]')?.getBoundingClientRect().width>0),'workspace files')
  shell('-tt','uiautomator','dump','/dev/tty')
  screenshot('workspace')
  back()
  await until(async () => !(await locate('[data-sidebar-right-open] [data-sidebar-right-toggle]')) && (await read())?.send.hit,'original chat after edge gesture')
  assert.equal((await read()).draft,draft)
  screenshot('workspace-back')
  back()
  const tree = shell('-tt','uiautomator','dump','/dev/tty')
  assert.ok(tree.includes('android.webkit.WebView') && tree.includes(draft))
  screenshot('root-back')
  console.log('PASS: workspace → chat → same remote draft via two Android edge gestures')
}
