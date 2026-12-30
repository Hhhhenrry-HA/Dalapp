import { notice } from './view.js';
import { message } from './strings.js';
import { nonce } from './workspace.js';

// Each grant has its own navigation and drafts. No dialogue cache, file bytes,
// authority, or model credentials are stored in this origin's application data.
export function state(port) {
  let localError = false;
  function get(key, missing) {
    try {
      const value = localStorage.getItem(port.key + key);
      return value == null ? missing : JSON.parse(value);
    } catch {
      localError = true;
      notice(message(Error('local')));
      return missing;
    }
  }
  function put(key, value) {
    if (!port.active()) return;
    try {
      if (value == null) localStorage.removeItem(port.key + key);
      else localStorage.setItem(port.key + key, JSON.stringify(value));
    } catch {
      if (!localError) notice(message(Error('local')));
      localError = true;
    }
  }
  const desktop = get('layout', { section: 'chat', route: null, mode: 'chat' });
  const prefs = get('prefs', {
    theme: 'system',
    accent: 'ink',
    font: 'system',
    size: 'normal',
    density: 'normal',
    sendKey: 'enter',
    previews: true,
  });
  const scenes = new Map();
  const scene = (key) => {
    if (!scenes.has(key))
      scenes.set(key, get('scene.' + key, { text: '', mentions: [], scroll: 0, desk: {} }));
    return scenes.get(key);
  };
  function save(key) {
    put('layout', desktop);
    put('prefs', prefs);
    if (key && scenes.has(key)) put('scene.' + key, scene(key));
  }
  const receipts = { send: 'lookup', continue_work: 'lookup_work', commission: 'commission_receipt' };
  const queued = new Map(),
    busy = new Set();
  try {
    const prefix = port.key + 'sending.';
    for (const k of Object.keys(localStorage)) {
      if (!k.startsWith(prefix)) continue;
      const pending = get(k.slice(port.key.length), null);
      if (pending) queued.set(pending.key, pending);
    }
  } catch {
    notice(message(Error('local')));
  }
  function forget(key) {
    const pending = queued.get(key);
    queued.delete(key);
    if (pending) put('sending.' + pending.body.request, null);
  }
  function submitted(key) {
    const pending = queued.get(key);
    if (pending && pending.op !== 'commission') {
      const s = scene(key);
      if (s.text === pending.draft)
        Object.assign(s, { text: '', mentions: [], attachment: null, scroll: 0 });
      save(key);
    }
    forget(key);
  }
  async function send(key, op, data) {
    if (busy.has(key) || queued.has(key)) throw Error('pending');
    const body = { ...data, request: nonce() };
    const pending = { key, op, body, draft: scene(key).text };
    queued.set(key, pending);
    put('sending.' + body.request, pending);
    return dispatch(pending);
  }
  async function dispatch(pending) {
    const { key, op, body } = pending;
    busy.add(key);
    try {
      const value = await port.write(op, body);
      submitted(key);
      return value;
    } catch (e) {
      if (['network', 'storage', 'unconfirmed', 'version', 'format', 'retryable'].includes(e.message))
        throw Error('pending');
      forget(key);
      throw e;
    } finally {
      busy.delete(key);
    }
  }
  async function reconcile(key, retry = false) {
    const pending = queued.get(key);
    if (!pending || busy.has(key)) return;
    const { assistant, room, id, request } = pending.body;
    busy.add(key);
    try {
      const result = await port.read(receipts[pending.op], { assistant, room, id, request });
      submitted(key);
      return result;
    } catch (e) {
      if (e.message !== 'missing') throw e;
    } finally {
      busy.delete(key);
    }
    if (retry) return dispatch(pending);
  }
  return { desktop, prefs, scene, save, queued, busy, send, reconcile };
}
