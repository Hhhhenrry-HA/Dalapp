// Android 35 DocumentsUI + stock English DSH. CDP only observes; every action uses Android input.
import assert from 'node:assert/strict'
import { createHash, randomBytes } from 'node:crypto'

function composerState(point, names) {
  const card = document.querySelector('[data-composer-card]')
  const input = card?.querySelector('[data-composer-input][contenteditable="true"]')
  const chooser = card?.querySelector('input[type="file"]')
  if (!input || !chooser) return null
  const attach = card.querySelector('button[aria-label="Add files or run commands"]')
  const send = card.querySelector('button[aria-label="Send message"]')
  return {
    draft: input.innerText.replaceAll('\u200b', '').trim(),
    height: visualViewport.height, focused: input === document.activeElement,
    editor: point(input), attach: point(attach), multiple: chooser.multiple,
    send: send && !send.disabled && point(send),
    attachments: names.filter(name => [...card.querySelectorAll('[title]')].some(node => node.title === name && node.checkVisibility()) || card.innerText.includes(name)),
  }
}

function pickerTree(shell, packageName = 'com.android.documentsui') {
  return shell('-tt', 'uiautomator', 'dump', '/dev/tty').split('<node ').slice(1).flatMap(node => {
    const attributes = Object.fromEntries([...node.matchAll(/([\w-]+)="([^"]*)"/g)].map(([, name, value]) => [name, value]))
    const [left, top, right, bottom] = attributes.bounds?.match(/\d+/g)?.map(Number) ?? []
    return attributes.package === packageName && right > left && bottom > top ? [{
      text: attributes.text, description: attributes['content-desc'], id: attributes['resource-id'],
      xy: [Math.floor((left + right) / 2), Math.floor((top + bottom) / 2)].map(String),
    }] : []
  })
}

export async function verifyFiles({ web, until, screenshot, bounds, shell, input, events }) {
  const tag = randomBytes(4).toString('hex')
  const draft = `files${tag}`
  const directory = `AAAFiles${tag}`
  const path = `/sdcard/${directory}`
  const files = ['alpha', 'beta'].map(label => {
    const name = `${label}-${tag}.txt`
    const text = `${label}-${tag}-synthetic\n`
    return { name, text, bytes: Buffer.byteLength(text), attachmentId: `sha256:${createHash('sha256').update(text).digest('hex')}` }
  })
  const names = files.map(file => file.name)
  const state = () => web.read(composerState, names)
  const waitComposer = (description, match) => until(async () => {
    const current = await state()
    return current && match(current) && current
  }, description)
  const tapWeb = async ({ x, y, viewport }) => {
    const view = await bounds()
    const scale = (view.right - view.left) / viewport
    shell('input', 'tap', String(Math.round(view.left + x * scale)), String(Math.round(view.top + y * scale)))
  }
  const pickerNode = (description, predicate) => until(() => pickerTree(shell).find(predicate), description)
  const byText = text => pickerNode(`system file picker: ${text}`, node => node.text === text)
  const byId = id => pickerNode(`system file picker: ${id}`, node => node.id === `com.android.documentsui:id/${id}`)
  const tap = node => shell('input', 'tap', ...node.xy)
  const userEvents = rows => rows.filter(event => event.type === 'user/message' && event.data.source.kind === 'user')
  const before = userEvents(await events())
  assert.ok(before.length, 'The original fixture session must already contain its seed prompt')

  shell('mkdir', path)
  try {
    for (const { name, text } of files) shell('echo', text.trimEnd(), '>', `${path}/${name}`)
    const initial = await waitComposer('original composer usable for the file test', current => current.editor)
    assert.ok(initial.multiple, 'The WebView file input does not request multiple selection')
    const expectedDraft = initial.draft || draft
    if (!initial.draft) {
      await tapWeb(initial.editor)
      await waitComposer('file test draft editor focused', current => current.focused && current.height < initial.height - 100)
      await input(draft)
      await waitComposer('file test draft entered', current => current.draft === draft)
    }
    await tapWeb((await waitComposer('attachment button and unchanged draft', current => current.attach && current.draft === expectedDraft)).attach)
    const menu = await until(() => pickerTree(shell, 'com.henry.dalapp.debug').find(node => node.text === 'File'), 'file option after IME layout')
    const keyboard = () => shell('dumpsys','input_method').includes('mInputShown=true')
    assert.equal(keyboard(), false, 'File menu should replace the keyboard')
    screenshot?.('files-menu')
    tap(menu)
    const roots = await pickerNode('Android DocumentsUI navigation button', node => node.description === 'Show roots')
    tap(roots)
    tap(await byText(shell('getprop', 'ro.product.model').trim()))
    tap(await byText(directory))
    const first = await byText(names[0])
    shell('input', 'swipe', ...first.xy, ...first.xy, '700')
    await byId('action_menu_select')
    tap(await byText(names[1]))
    await byText('2 selected')
    screenshot?.('files-native-selection')
    tap(await byId('action_menu_select'))
    await until(() => pickerTree(shell).length === 0, 'DocumentsUI returned to the original WebView')
    screenshot?.('files-picker-return')
    const staged = await waitComposer('two selected files staged in the original WebView composer', current => current.attachments.length === files.length && current.send)
    assert.equal(staged.draft, expectedDraft, 'Selecting multiple files changed the draft text')
    assert.deepEqual(userEvents(await events()), before, 'Picking files sent a message before the user tapped Send')
    assert.equal(keyboard(), false, 'Returning from the picker must not start typing')
    screenshot?.('files-staged')
    await tapWeb(staged.send)
    const after = await until(async () => {
      const rows = await events()
      const sent = userEvents(rows).slice(before.length)
      if (sent.length !== 1) return sent.length > 1 && rows
      return rows.slice(rows.indexOf(sent[0]) + 1).some(event => event.type === 'turn/end' && event.data.reason.kind === 'completed') && rows
    }, 'file message received and processed by the original host session')
    const users = userEvents(after)
    assert.deepEqual(users.slice(0, before.length), before, 'The original conversation history changed')
    const sent = users.slice(before.length)
    assert.equal(sent.length, 1, 'One tap must produce exactly one new user message')
    const parts = sent[0].data.content
    assert.deepEqual(parts.filter(part => part.type === 'text').map(part => part.text), [expectedDraft])
    assert.deepEqual(parts.filter(part => part.type === 'file').map(({ attachment: { name, bytes, attachmentId } }) => ({ name, bytes, attachmentId }))
      .sort((a, b) => a.name.localeCompare(b.name)), files.map(({ name, bytes, attachmentId }) => ({ name, bytes, attachmentId })),
    'The original host message must include both exact synthetic files')
    await waitComposer('successful send cleared the draft and attachments', current => !current.draft && !current.attachments.length)
    screenshot?.('files-sent')
    console.log('PASS: selected two files in Android DocumentsUI, preserved draft until one Send, and verified both file names, sizes and SHA-256 IDs on the original host message')
  } finally {
    for (const name of names) shell('rm', '-f', `${path}/${name}`)
    shell('rmdir', path)
  }
}
