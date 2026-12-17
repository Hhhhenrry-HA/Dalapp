// A loopback catalog for the throwaway 47811 host. Both the emulator and DSH download real release files.
import assert from 'node:assert/strict'
import { existsSync, readFileSync } from 'node:fs'
import { createServer } from 'node:http'
import { join } from 'node:path'
import { once } from 'node:events'

export async function startCatalog(adb, folder) {
  const port = 'tcp:47812'
  assert.ok(!adb('reverse', '--list').includes(port))
  const files = new Map([['/catalog.json',readFileSync(join(folder,'catalog.json'))]])
  const ranges = join(folder, 'catalog-v2.json')
  if (existsSync(ranges)) files.set('/catalog-v2.json', readFileSync(ranges))
  const { plugins } = JSON.parse(files.get('/catalog-v2.json') ?? files.get('/catalog.json'))
  assert.equal(plugins.length, 6)
  for (const {file} of plugins) {
    assert.match(file, /^[a-zA-Z0-9._-]+\.tgz$/)
    files.set('/'+file,readFileSync(join(folder,file)))
  }
  let reads = 0
  const server = createServer((req,res)=>{
    const file = files.get(req.url)
    if (file && (req.url === '/catalog.json' || req.url === '/catalog-v2.json')) reads++
    if (file) console.log('catalog',req.headers['user-agent']?.split('/')[0],req.url.slice(0,34))
    if (!file) { res.writeHead(404); res.end(); return }
    res.writeHead(200,{'Content-Type':req.url.endsWith('.json')?'application/json':'application/octet-stream','Content-Length':file.length})
    res.end(file)
  })
  server.listen(47812,'127.0.0.1')
  await once(server,'listening')
  try { adb('reverse','--no-rebind',port,port) } catch (e) { server.close();throw e }
  return {
    plugins,
    get reads() { return reads },
    close() { server.close();server.closeAllConnections();adb('reverse','--remove',port) },
  }
}

export async function verifyAddons({ tap, wait, find, click, shell, launch, upgrade, screenshot, until,
  pkg, catalog, getBundles, disableBundle }) {
  const accept = '准备并进入'
  const defer = '稍后再说'
  const core = ['dalapp-mobile', 'workspace', 'regenerate', 'compaction-model'].map(slug => `@hhhhenrry/dsh-plugin-${slug}`)
  const known = new Map(catalog.plugins.map(p => [p.name, p.version]))
  assert.ok(core.every(name => known.has(name)), 'Fixture catalog must contain the four core plugin packages')
  const workspace = core[1]
  const state = async () => {
    // DSH can reset a read connection during client reload. Never retry plugin writes.
    const bundles = await getBundles().catch(error => {
      if (!['ECONNRESET', 'UND_ERR_SOCKET'].includes(error.cause?.code)) throw error
      return getBundles()
    })
    return bundles.filter(p => p.installed && known.has(p.name))
  }
  const isPrepared = (rows, workspaceEnabled = true) => rows.length === core.length && core.every(name =>
    rows.some(p => p.name === name && p.version === known.get(name) && !p.error &&
      p.enabled === (name !== workspace || workspaceEnabled)))
  const assertNoOffer = nodes => assert.ok(!find(accept)(nodes) && !find(defer)(nodes),
    'The maintenance authorization unexpectedly reappeared')
  const stop = () => shell('am', 'force-stop', pkg)
  const assertChatWithoutOffer = async () => {
    const reads = catalog.reads
    launch()
    await until(() => catalog.reads > reads, 'reconnected Dalapp checked the remote catalog')
    await wait('original chat available without a repeated offer', nodes => {
      assertNoOffer(nodes)
      return find('Open sidebar')(nodes)
    })
    await tap('更多操作')
    const service = await wait('remote device actions are usable without another authorization', nodes => {
      assertNoOffer(nodes)
      return find('可选功能')(nodes) && find('Dalapp 服务')(nodes)
    })
    click(service)
    const back = await wait('remote service inventory reconciled after restart', nodes => {
      assertNoOffer(nodes)
      return !nodes.some(n => n.class === 'android.widget.ProgressBar') && find('返回对话')(nodes)
    })
    click(back)
    await wait('Open sidebar')
  }
  try {
    await tap('暂时跳过')
    await tap('Continue')
    await wait('Open sidebar')
    assert.deepEqual(await state(), [], 'The previous APK must leave all six plugins uninstalled')
    // Upgrade in place: no uninstall, relogin, or device re-entry before the new offer appears.
    stop()
    upgrade()
    launch()
    await wait(accept)
    screenshot?.('upgrade-authorization')
    assert.deepEqual(await state(), [], 'No server write is allowed before the owner consents')
    await tap(accept)
    await until(async () => isPrepared(await state()), 'four core plugins enabled and no optional plugins installed', 10 * 60_000)
    // An inventory row can become visible before Dalapp has reconciled the final install.
    const screen = await wait('Dalapp finished preparation', nodes => {
      if (nodes.some(n => n.class === 'android.widget.ProgressBar')) return false
      const sidebar = find('Open sidebar')(nodes)
      const back = find('返回对话')(nodes)
      return (sidebar || back) && { back: sidebar ? null : back }
    }, 180_000)
    screenshot?.('upgrade-core-ready')
    if (screen.back) click(screen.back)
    await wait('Open sidebar')
    console.log('PASS: old device offered maintenance after in-place upgrade; all four core plugins installed and neither optional plugin installed')

    stop()
    await assertChatWithoutOffer()
    assert.ok(isPrepared(await state()), 'The prepared state must survive cold start')
    console.log('PASS: cold start restores the device without repeating the authorization')

    stop()
    await disableBundle(workspace)
    await until(async () => isPrepared(await state(), false), 'server inventory records workspace as disabled')
    await assertChatWithoutOffer()
    assert.ok(isPrepared(await state(), false), 'Reconnecting must not re-enable the intentionally disabled workspace')
    console.log('PASS: workspace stayed disabled through a cold reconnect')
  } catch (error) {
    screenshot?.('upgrade-failure')
    try { console.log('Inventory:', (await state()).map(p => [p.name, p.version, p.enabled, p.error?.code])) }
    catch (cause) { console.log('Could not read inventory:', cause.message) }
    throw error
  }
}
