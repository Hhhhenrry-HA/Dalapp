import type { DeskPort, DeskRoute } from './port.js';
import type { SendInput, SendGroupInput, ContinueWorkInput, CommissionInput, FileRef, DeliveredFile, EntryKey } from './generated/web.js';
import { isSendInput, isSendGroupInput, isContinueWorkInput, isCommissionInput, isFileRef, isDeliveredFile, isEntryKey } from './generated/web.js';

type Pending = {key: string; draft: string} & (
  | {op: 'send'; body: SendInput | SendGroupInput}
  | {op: 'commission'; body: CommissionInput}
  | {op: 'continue_work'; body: ContinueWorkInput}
);
type SendArgs =
  | ['send', Omit<SendInput, 'request'> | Omit<SendGroupInput, 'request'>]
  | ['commission', Omit<CommissionInput, 'request'>]
  | ['continue_work', Omit<ContinueWorkInput, 'request'>];

export interface Preferences {
  theme: string; accent: string; font: string; size: string; density: string;
  sendKey: string; previews: boolean;
}
export interface DraftFile { file: FileRef; snapshot?: boolean; text?: string }
export interface Delivery {
  file: DeliveredFile; assistant?: string | null; id?: number; room?: number;
  run?: number | null; position?: number; attachment?: string; post?: number;
}
export interface Workspace {
  tab?: 'doc' | 'files'; project?: string | null; path?: string; query?: string;
  offsets?: number[]; docScroll?: number; filesScroll?: number;
  product?: Delivery | null; entry?: EntryKey | null; edit?: string;
}
export interface Scene {
  text: string; mentions: string[]; scroll: number; desk: Workspace; attachment?: DraftFile | null;
}
interface Layout { section: string; route: DeskRoute | null; mode: string }
function record(x: unknown): x is Record<string, unknown> {
  return typeof x === 'object' && x !== null && !Array.isArray(x);
}
function string(x: unknown): x is string { return typeof x === 'string'; }
function integer(x: unknown): x is number { return typeof x === 'number' && Number.isSafeInteger(x); }
function isLayout(x: unknown): x is Layout {
  if (!record(x) || !string(x.section) || !string(x.mode)) return false;
  const r = x.route;
  return r === null || (record(r) && (integer(r.room)
    ? r.assistant === undefined && r.id === undefined
    : r.room === undefined && string(r.assistant) && (r.id === undefined || integer(r.id))));
}
function isPreferences(x: unknown): x is Preferences {
  return record(x) && ['theme','accent','font','size','density','sendKey'].every(key => string(x[key])) &&
    typeof x.previews === 'boolean';
}
function isScene(x: unknown): x is Scene {
  if (!record(x) || !string(x.text) || !Array.isArray(x.mentions) || !x.mentions.every(string) ||
      !Number.isFinite(x.scroll) || !record(x.desk)) return false;
  const a = x.attachment;
  if (a != null && !(record(a) && isFileRef(a.file) &&
    (a.snapshot === true || (a.snapshot === undefined && string(a.text))))) return false;
  const d = x.desk, p = d.product;
  return (d.tab === undefined || d.tab === 'files' || d.tab === 'doc') &&
    (d.project == null || string(d.project)) && (d.entry == null || isEntryKey(d.entry)) &&
    [d.path, d.query, d.edit].every(value => value === undefined || string(value)) &&
    [d.docScroll, d.filesScroll].every(value => value === undefined || Number.isFinite(value)) &&
    (d.offsets === undefined || (Array.isArray(d.offsets) && d.offsets.every(integer))) &&
    (p == null || (record(p) && isDeliveredFile(p.file) && (p.assistant == null || string(p.assistant)) &&
      (p.attachment === undefined || string(p.attachment)) && (p.run == null || integer(p.run)) &&
      [p.id, p.room, p.position, p.post].every(value => value === undefined || integer(value))));
}
function isPending(x: unknown): x is Pending {
  return record(x) && string(x.key) && string(x.draft) && (
    (x.op === 'send' && (isSendInput(x.body) || isSendGroupInput(x.body))) ||
    (x.op === 'commission' && isCommissionInput(x.body)) ||
    (x.op === 'continue_work' && isContinueWorkInput(x.body)));
}

import { notice } from './view.js';
import { message, code } from './strings.js';
import { nonce } from './workspace.js';

// Each grant has its own navigation and drafts. No dialogue cache, file bytes,
// authority, or model credentials are stored in this origin's application data.
export function state(port: DeskPort) {
  let localError = false;
  function get<T>(key: string, missing: T, valid: (item: unknown) => item is T): T {
    try {
      const value = localStorage.getItem(port.key + key);
      if (value == null) return missing;
      const item: unknown = JSON.parse(value);
      if (!valid(item)) throw Error('local');
      return item;
    } catch {
      localError = true;
      notice(message(Error('local')));
      return missing;
    }
  }
  function put(key: string, value: object | null, report = true): boolean {
    if (!port.active()) return false;
    try {
      if (value == null) localStorage.removeItem(port.key + key);
      else localStorage.setItem(port.key + key, JSON.stringify(value));
    } catch {
      if (report && !localError) notice(message(Error('local')));
      if (report) localError = true;
      return false;
    }
    return true;
  }
  const desktop = get('layout', { section: 'chat', route: null, mode: 'chat' }, isLayout);
  const prefs = get('prefs', {
    theme: 'system',
    accent: 'ink',
    font: 'system',
    size: 'normal',
    density: 'normal',
    sendKey: 'enter',
    previews: true,
  }, isPreferences);
  const scenes = new Map<string, Scene>();
  function scene(key: string): Scene {
    const previous = scenes.get(key);
    if (previous) return previous;
    const current = get('scene.' + key, { text: '', mentions: [], scroll: 0, desk: {} }, isScene);
    scenes.set(key, current);
    return current;
  }
  function save(key: string) {
    put('layout', desktop);
    put('prefs', prefs);
    return !key || !scenes.has(key) || put('scene.' + key, scene(key));
  }
  const queued = new Map<string, Pending>(), busy = new Set<string>();
  try {
    const prefix = port.key + 'sending.';
    for (const k of Object.keys(localStorage)) {
      if (!k.startsWith(prefix)) continue;
      const pending = get(k.slice(port.key.length), null, isPending);
      if (pending) queued.set(pending.key, pending);
    }
  } catch {
    notice(message(Error('local')));
  }
  function forget(key: string) {
    const pending = queued.get(key);
    if (pending && !put('sending.' + pending.body.request, null)) return;
    queued.delete(key);
  }
  function submitted(key: string) {
    const pending = queued.get(key);
    if (pending && pending.op !== 'commission') {
      const s = scene(key);
      if (s.text === pending.draft)
        Object.assign(s, { text: '', mentions: [], attachment: null, scroll: 0 });
      // Keep the lookup receipt if a reopen could still show the old draft.
      if (!save(key)) return;
    }
    forget(key);
  }
  async function send(key: string, ...args: SendArgs) {
    if (busy.has(key) || queued.has(key)) throw Error('pending');
    const request = nonce();
    const common = { key, draft: scene(key).text };
    const [op, data] = args;
    const pending: Pending = op === 'commission' ? { ...common, op, body: { ...data, request } }
      : op === 'continue_work' ? { ...common, op, body: { ...data, request } }
      : { ...common, op, body: { ...data, request } };
    return dispatch(pending);
  }
  async function dispatch(pending: Pending) {
    const { key, op, body } = pending;
    if (!port.active()) throw Error('expired');
    // A failed retry must retain its existing receipt; a failed first save must
    // leave only the editable draft, never a phantom pending operation.
    if (!put('sending.' + body.request, pending, false)) throw Error('unsaved');
    queued.set(key, pending);
    busy.add(key);
    try {
      const value = op === 'commission' ? await port.write(op, body)
        : op === 'continue_work' ? await port.write(op, body)
        : 'room' in body ? await port.write('send_group', body)
        : await port.write('send', body);
      submitted(key);
      return value;
    } catch (e) {
      if (['network', 'storage', 'unconfirmed', 'version', 'format', 'retryable'].includes(code(e)))
        throw Error('pending');
      forget(key);
      throw e;
    } finally {
      busy.delete(key);
    }
  }
  async function reconcile(key: string, retry = false) {
    const pending = queued.get(key);
    if (!pending || busy.has(key)) return;
    const { body } = pending;
    const { request } = body;
    busy.add(key);
    try {
      const result = 'room' in body
        ? await port.read('lookup_group', { room: body.room, request })
        : 'id' in body
          ? await port.read('lookup_work', { assistant: body.assistant, id: body.id, request })
          : await port.read(pending.op === 'commission' ? 'commission_receipt' : 'lookup', { assistant: body.assistant, request });
      submitted(key);
      return result;
    } catch (e) {
      if (code(e) !== 'missing') throw e;
    } finally {
      busy.delete(key);
    }
    if (retry) return dispatch(pending);
    return undefined;
  }
  return { desktop, prefs, scene, save, queued, busy, send, reconcile };
}
