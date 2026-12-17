// Android 35 dalapp_test, stock English DSH. UI labels drive taps only.
import assert from 'node:assert/strict'
import { resolve } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { drawerState, modelMenuState, openInspection, readingState, replyMenuState } from './webview-inspection.mjs'
import { richTitle } from './rich-markdown-fixture.mjs'

export async function runNavigation({ adb, until, link, regression, addons, oldApk, currentApk, screenshot, replyMenu, seedRich, exercise, pair, mobilePort = 47811 }) {
  const pkg = 'com.henry.dalapp.debug'
  const component = name => `${pkg}/com.henry.dalapp.${name}`
  const shell = (...args) => adb('shell', ...args)
  const key = code => shell('input', 'keyevent', String(code))
  const launch = () => shell('am','start','-W','-a','android.intent.action.MAIN','-c','android.intent.category.LAUNCHER','-n',component('MainActivity'))
  const install = path => assert.match(adb('install','-r',resolve(path)), /Success/)
  const apk = currentApk ?? 'app/build/outputs/apk/debug/app-debug.apk'
  const target = 'tcp:47811'
  const draft = 'draftcheck'
  const tree = () => adb('exec-out','uiautomator','dump','/dev/tty').split('<node ').slice(1).map(n => {
    const attributes = Object.fromEntries([...n.matchAll(/([\w-]+)="([^"]*)"/g)].map(m => [m[1],m[2]]))
    const [left,top,right,bottom] = attributes.bounds?.match(/\d+/g)?.map(Number) ?? []
    return { ...attributes, left, top, right, bottom, x: Math.floor((left+right)/2), y: Math.floor((top+bottom)/2) }
  })
  const click = node => shell('input','tap',String(node.x),String(node.y))
  const labels = {Continue:'继续','Open sidebar':'打开侧边栏',Ungrouped:'未分组','Send message':'发送消息'}
  const find = name => nodes => nodes.find(n => [n.text, n['content-desc']].some(value => value === name || (labels[name] && value === labels[name])))
  const wait = (name, select = find(name), timeout) => until(() => {
    const nodes = tree()
    const systemWait = nodes.find(n => n['resource-id'] === 'android:id/aerr_wait')
    if (systemWait) { click(systemWait); return false }
    return select(nodes)
  },name,timeout)
  const tap = async name => click(await wait(name))
  // Ordinary regressions may run without a catalog. If a Dalapp prompt does appear,
  // dismiss it before operating the official WebView, without requiring a prompt.
  const webTarget = (name, skip = '稍后再说') => wait(name, nodes => {
    const offer = find(skip)(nodes)
    if (offer) { click(offer); return false }
    return find(name)(nodes)
  })
  const webViewBounds = () => wait('Android WebView bounds', nodes => nodes.find(n => n.class === 'android.webkit.WebView' && n.right > n.left))
  const webViewCoordinates = async () => {
    const view = await webViewBounds()
    return ({ x, y, viewport }) => {
      const scale = (view.right - view.left) / viewport
      return [Math.round(view.left + x * scale), Math.round(view.top + y * scale)].map(String)
    }
  }
  const input = async text => {
    // Pace synthetic keystrokes on a cold software-rendered emulator. Never log the login URL.
    for (const piece of text.match(/.{1,8}/g)) {
      shell('input','text',`'${piece}'`)
      await delay(300)
    }
  }
  const remote = () => wait('original session', nodes => find('MyVPS')(nodes) && find('MobileFixture')(nodes) && find('Send message')(nodes))
  const local = () => wait('local chat', nodes => find('打开菜单')(nodes) && find('本机工作区')(nodes))
  const switchToLocal = async () => { await tap('更多操作'); await tap('本机'); await local() }
  const choose = async () => {
    await tap('打开菜单')
    // The upgrade fixture also drives older APKs with the previous device selector.
    const dsh = nodes => find('登录 DSH')(nodes) || find('切换 DSH 设备')(nodes)
    const entry = await wait('environment or device entry', nodes => dsh(nodes) || find('我的设备')(nodes) || find('执行环境')(nodes))
    click(entry)
    if (entry.text === '执行环境') {
      click(await wait('DSH in remote assistants', nodes => {
        const target = dsh(nodes)
        if (target && target.bottom > target.top) return target
        const page = nodes.find(n => n.scrollable === 'true' && n.bottom > n.top)
        if (page && find('本机助手')(nodes)) {
          const dy = Math.floor((page.bottom - page.top) * 0.3)
          shell('input','swipe',String(page.x),String(page.y + dy),String(page.x),String(page.y - dy),'350')
        }
        return false
      }))
    }
  }
  assert.match(link, /^http:\/\/127\.0\.0\.1:47811\/\?token=[\w.-]+$/)
  assert.ok(!adb('reverse','--list').includes(target), 'Dedicated reverse already occupied')
  adb('reverse','--no-rebind',target,`tcp:${mobilePort}`)
  let web
  try {
    if (regression) {
      assert.equal(shell('pm','list','packages',pkg).trim(), '', 'Use a fresh read-only emulator')
      install(oldApk ?? apk)
    }
    if ((oldApk && !addons) || !regression) shell('am','start','-W','-n',component('RemoteWebCheckActivity'))
    else {
      if (process.env.DALAPP_ZH) shell('cmd','locale','set-app-locales',pkg,'--user','0','--locales','zh-CN')
      launch()
      await local()
      if (exercise && screenshot) {
        screenshot('native-chat')
        await tap('聊天工具')
        await wait('选择模型')
        screenshot('native-options')
        const ime = () => shell('dumpsys','input_method').includes('mInputShown=true')
        assert.equal(ime(), false, 'Idle tools must not open keyboard')
        key(4)
        const editor = nodes => nodes.find(n => n.class === 'android.widget.EditText' && n.enabled === 'true')
        click(await wait('local composer',editor))
        await until(ime, 'explicit local typing')
        await input('localdraft')
        const draftVisible = nodes => editor(nodes)?.text === 'localdraft'
        await wait('local draft',draftVisible)
        await tap('聊天工具')
        await wait('选择模型')
        await until(() => !ime(),'opening local tools ends typing')
        await tap('选择模型')
        await wait('管理供应商')
        assert.equal(ime(), false, 'Local model browsing must not summon IME')
        screenshot('native-models')
        key(4)
        await wait('original local draft after closing models',draftVisible)
        assert.equal(ime(),false,'Local draft retained without reopening keyboard')
        console.log('PASS: native composer → tools → models → Back retains draft without IME')
      }
      await choose()
    }
    // First login can open the secure sheet directly. A shortcut still opens the device list.
    const entry = await wait('device list or login sheet', nodes =>
      find('设备地址或登录链接')(nodes) || find('添加 DSH 设备')(nodes) || find('添加设备')(nodes))
    if (entry.text !== '设备地址或登录链接') click(entry)
    click(await wait('device name', nodes => find('设备名称（可选）')(nodes) || find('设备名称')(nodes)))
    await input('MyVPS')
    await wait('MyVPS')
    key(4)
    await tap('设备地址或登录链接')
    const address = pair ? new URL(link).origin + '/' : link
    await input(address)
    await wait('complete login input', nodes => nodes.some(n => n.focused === 'true' && n.class === 'android.widget.EditText' && n.text.length === address.length))
    key(4)
    // With larger system fonts, the last field and submit button can be below the fold.
    const connectLabel = '保存并连接'
    const form = tree()
    if (!find(connectLabel)(form)) {
      const sheet = form.find(n => n.class === 'android.widget.ScrollView' && n.scrollable === 'true')
      if (sheet) {
        const offset = Math.floor((sheet.bottom - sheet.top) * 0.3)
        shell('input', 'swipe', String(sheet.x), String(sheet.y + offset), String(sheet.x), String(sheet.y - offset), '400')
      }
    }
    await tap(connectLabel)
    if (pair) {
      await pair({ tap, pkg })
      await webTarget('Open sidebar')
      console.log('PASS: automatic sign-in reached Android app')
      shell('am', 'force-stop', pkg)
      launch()
      await webTarget('Open sidebar')
      console.log('PASS: Android opened the paired app and remained signed in after a cold start')
      return
    }
    if (addons) {
      const { verifyAddons } = await import('./webview-addons.mjs')
      return await verifyAddons({ tap, wait, find, click, shell, launch, screenshot, until, pkg,
        upgrade: () => install(apk), ...addons })
    }
    const oldSkip = oldApk ? '暂时跳过' : '稍后再说'
    await webTarget('Continue', oldSkip)
    screenshot?.('preview-notice')
    // UIAutomator can expose offscreen WebView buttons with empty bounds. Scroll the
    // notice using a real Android gesture and only tap a target inside the WebView.
    const preview = await wait('visible preview action', nodes => {
      const action = find('Continue')(nodes)
      const view = nodes.find(node => node.class === 'android.webkit.WebView')
      if (!action || !view) return false
      if (action.bottom > action.top && action.y > view.top && action.y < view.bottom) return action
      const offset = Math.floor((view.bottom - view.top) * 0.32)
      shell('input','swipe',String(view.x),String(view.y + offset),String(view.x),String(view.y - offset),'400')
      return false
    })
    screenshot?.('preview-action')
    click(preview)
    click(await webTarget('Open sidebar', oldSkip))
    const group = await wait('seeded session or its group', nodes => find('MobileFixture')(nodes) || find('Ungrouped')(nodes))
    if (!find('MobileFixture')([group])) { click(group); await tap('MobileFixture') }
    else click(group)
    await remote()
    console.log('PASS: saved device and opened original session')
    if (!regression) return
    if (oldApk) {
      install(apk)
      launch()
      await wait('upgraded device and original session', nodes => {
        const offer = find('稍后再说')(nodes)
        if (offer) { click(offer); return false }
        return find('MyVPS')(nodes) && find('MobileFixture')(nodes) && find('Send message')(nodes)
      })
      console.log('PASS: upgrade preserved device and session')
    }
    if (exercise) {
      const inspect = await openInspection({ adb, until, pkg, origin: new URL(link).origin })
      try {
        return await exercise({ web: inspect, until, screenshot, bounds: webViewBounds, shell, input, key })
      } catch (error) {
        screenshot('exercise-failure')
        throw error
      } finally {
        inspect.close()
      }
    }
    if (screenshot) {
      web = await openInspection({ adb, until, pkg, origin: new URL(link).origin })
      const reading = pressed => until(async () => {
        const state = await web.read(readingState)
        return state?.pressed === pressed && state
      }, `visible mobile reading action (pressed=${pressed})`)
      const normal = await reading('false')
      assert.ok(normal.label && normal.font >= 16, 'Expected an accessible reading action and legible mobile reply')
      screenshot('font-normal')
      await tap(normal.label)
      const large = await reading('true')
      assert.ok(large.font > normal.font, 'The reading action did not enlarge the reply')
      screenshot('font-large')
      await tap(large.label)
      const restored = await reading('false')
      assert.equal(restored.font, normal.font, 'Turning off large reading did not restore the reply size')
      console.log(`PASS: WebView ${normal.viewport} CSS px, reading action toggled ${normal.font} → ${large.font} → ${restored.font} px`)
      if (replyMenu) {
        const coordinates = await webViewCoordinates()
        const menu = open => until(async () => (await web.read(replyMenuState)).open === open, `WebView reply menu ${open ? 'open' : 'closed'}`)
        const verifyBack = async name => {
          await menu(true)
          screenshot(`reply-menu-${name}`)
          key(4)
          await menu(false)
          await remote()
        }
        await menu(false)
        const reply = coordinates(await until(async () => (await web.read(replyMenuState)).reply, 'visible completed reply text'))
        shell('input','swipe',...reply,...reply,'700')
        await verifyBack('long-press')
        const more = coordinates(await until(async () => (await web.read(replyMenuState)).more, 'visible reply overflow button'))
        shell('input','tap',...more)
        await verifyBack('more')
        console.log('PASS: ADB 700ms long press and overflow opened the WebView reply menu; Android Back closed it and retained the session')
      }
    }
    const editor = await wait('DSH composer', nodes => nodes.find(n => n.class === 'android.widget.EditText' && n.enabled === 'true'))
    click(editor)
    await wait('composer focused', nodes => nodes.some(n => n.class === 'android.widget.EditText' && n.focused === 'true') && shell('dumpsys','input_method').includes('mInputShown=true'))
    for (const ch of draft) await input(ch)
    const hasDraft = nodes => nodes.some(n => n.class === 'android.widget.EditText' && n.text.replaceAll('\u200b', '') === draft)
    await wait('draft entered', hasDraft)
    key(4)
    await wait('keyboard closed', nodes => hasDraft(nodes) && !shell('dumpsys','input_method').includes('mInputShown=true'))
    if (web) {
      if (replyMenu) {
        const coordinates = await webViewCoordinates()
        const model = (name, select) => until(async () => select(await web.read(modelMenuState)), name)
        const tapModel = async (name, item) => shell('input','tap',...coordinates(await model(name, state => state[item])))
        await tap('模型、权限与用量')
        await model('initial mock-1 selection', state => state.selected === 'mock-1')
        await tapModel('model menu trigger','trigger')
        await tapModel('model provider submenu','models')
        await model('mock-2 model option', state => state.mock2)
        screenshot('model-menu')
        await tapModel('mock-2 model option','mock2')
        const selected = await model('mock-2 selected', state => state.selected === 'mock-2' && state)
        if (!selected.open) await tapModel('reopen selected model menu','trigger')
        await model('model menu open before Android Back', state => state.open)
        key(4)
        await model('model menu closed with mock-2 retained', state => !state.open && state.selected === 'mock-2')
        await remote()
        await wait('model switch and Back retained draft', hasDraft)
        screenshot('model-back-draft')
        key(4)
        await remote()
        console.log('PASS: selected mock-2 via the WebView model submenu; Android Back closed only the menu and retained selection, session and draft')
      }
      const drawer = open => until(async () => {
        const state = await web.read(drawerState)
        return state?.open === open && !state.settling
      }, `WebView drawer ${open ? 'open' : 'closed'}`)
      await drawer(false)
      await tap('Open sidebar')
      await drawer(true)
      screenshot('drawer-open')
      key(4)
      await drawer(false)
      await remote()
      await wait('drawer Back retained draft', hasDraft)
      screenshot('drawer-back-draft')
      console.log('PASS: Android Back closed the WebView drawer before leaving the session and retained the draft')
      web.close()
      web = undefined
    }
    await switchToLocal()
    await choose()
    await tap('MyVPS')
    await remote()
    await wait('draft retained', hasDraft)
    console.log('PASS: remote → local → saved device retained the draft')
    shell('am','force-stop',pkg)
    launch()
    await remote()
    console.log('PASS: launcher cold start restored device and original session')
    if (seedRich) {
      const { verifyRichMarkdown } = await import('./webview-rich-markdown.mjs')
      const inspect = () => openInspection({ adb, until, pkg, origin: new URL(link).origin })
      const richSession = () => wait('rich session', nodes => find('MyVPS')(nodes) && find(richTitle)(nodes) && find('Send message')(nodes))
      await seedRich()
      await tap('Open sidebar')
      const row = await wait('rich session or its group', nodes => find(richTitle)(nodes) || find('Ungrouped')(nodes))
      if (find(richTitle)([row])) click(row)
      else { click(row); await tap(richTitle) }
      await richSession()
      web = await inspect()
      await verifyRichMarkdown({ web, until, screenshot, bounds: webViewBounds, shell, input, key,
        keyboardShown: () => shell('dumpsys','input_method').includes('mInputShown=true'), sendLabel: 'Send message',
        leaveAndReturn: async () => {
          web.close()
          web = undefined
          await switchToLocal()
          await choose()
          await tap('MyVPS')
          await richSession()
          web = await inspect()
          return web
        },
      })
    }
  } finally {
    try { web?.close() } finally {
      if (regression) adb('reverse','--remove',target)
    }
  }
}
