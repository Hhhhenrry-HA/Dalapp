import { decodeWebSession, decodeWebRead, decodeWebWrite, decodeWebShell } from './generated/web.js';
import type { LoginCode, WebSessions } from './generated/web.js';
import type { DeskPort, Shell, Read, Write } from './port.js';
import { $, h, closeModal, notice } from './view.js';
import { auth, code, message, pc } from './strings.js';

const version = document.querySelector<HTMLMetaElement>('meta[name="dalapp-ui"]')?.content ?? '';
const pause = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));
const prefix = 'dalapp.desk.';
let grantId = '',
  scope = '',
  locked = false,
  local = false;

function clearScenes(keep = '', remove = prefix) {
  try {
    for (const key of Object.keys(localStorage)) {
      if (key.startsWith(remove) && (!keep || !key.startsWith(keep))) localStorage.removeItem(key);
    }
  } catch {
    notice(message(Error('local')));
  }
}

function lock(reason: string) {
  if (locked) return;
  locked = true;
  closeModal();
  $('app').hidden = true;
  document.body.classList.remove('verifying');
  $('gate').hidden = false;
  if (!local && reason !== 'version') {
    if (scope) clearScenes('', scope);
    $('text').value = '';
    for (const id of ['messages', 'artifact', 'roster', 'attachment', 'prefContents'])
      $(id).replaceChildren();
  }
  promptLogin(message(Error(reason)), auth.reload, () => location.reload());
}

async function post(path: keyof WebSessions | 'use' | 'shell', body: object = {}): Promise<unknown> {
  if (locked) throw Error('expired');
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), path === 'shell' ? 180000 : 25000);
  let status: number, reply: unknown;
  try {
    const response = await fetch('/api/' + path, {
      method: 'POST',
      credentials: 'same-origin',
      redirect: 'error',
      cache: 'no-store',
      headers: { 'Content-Type': 'application/json', 'X-Dalapp-UI': version, 'X-Dalapp-Grant': grantId },
      body: JSON.stringify(body),
      signal: controller.signal,
    });
    status = response.status;
    if (response.ok) reply = await response.json();
  } catch {
    throw Error('network');
  } finally {
    clearTimeout(timer);
  }
  const hard = status === 401 ? 'expired' : status === 403 ? 'disabled' : status === 409 ? 'version' : '';
  if (hard || locked) {
    if (hard) lock(local ? 'version' : hard);
    throw Error(hard || 'expired');
  }
  if (status === 413) throw Error('budget');
  if (!reply) throw Error('network');
  if (typeof reply !== 'object') throw Error('format');
  if ('error' in reply && typeof reply.error === 'string') throw Error(reply.error);
  if (!('ok' in reply)) throw Error('format');
  return reply.ok;
}

function promptLogin(note: string, label: string, run: () => void) {
  $('login').innerHTML =
    '<p>' + h(note) + '</p><button class="button primary" id="authButton">' + h(label) + '</button>';
  $('authButton').onclick = run;
}
function draw({ qr, check }: LoginCode) {
  $('login').innerHTML =
    '<p>' + h(auth.wait) + '</p><canvas id="scan"></canvas><strong>' + h(check) + '</strong>';
  paintCode($('scan'), qr);
}
export function paintCode(canvas: HTMLCanvasElement, qr: string[]) {
  const scale = 6;
  canvas.width = canvas.height = (qr.length + 8) * scale;
  const ctx = canvas.getContext('2d');
  if (!ctx) throw Error('content');
  ctx.fillStyle = '#fff';
  ctx.fillRect(0, 0, canvas.width, canvas.height);
  ctx.fillStyle = '#000';
  qr.forEach((line, y) =>
    [...line].forEach((bit, x) => {
      if (bit === '1') ctx.fillRect((x + 4) * scale, (y + 4) * scale, scale, scale);
    }),
  );
}

// Only reads recover on their own. A write keeps its original identity until reconciled.
function checked<T>(decode: () => T): T {
  try { return decode(); } catch { throw Error('format'); }
}
async function requestSession<K extends keyof WebSessions>(op: K) {
  const response = await post(op);
  return checked(() => decodeWebSession(op, response));
}
const shell: Shell = async (op, ...args) => {
  const response = await post('shell', { ...args[0], op });
  return checked(() => decodeWebShell(op, response));
};
const write: Write = async (op, ...args) => {
  const response = await post('use', { ...args[0], op });
  return checked(() => decodeWebWrite(op, response));
};
const read: Read = async (op, ...args) => {
  const delays = [400, 1200];
  for (;;) {
    try {
      const response = await post('use', { ...args[0], op });
      return checked(() => decodeWebRead(op, response));
    } catch (e) {
      const delay = delays.shift();
      if (!delay || !['network', 'retryable', 'busy'].includes(code(e))) throw e;
      await pause(delay);
    }
  }
};
export function connect(): Promise<DeskPort> {
  return new Promise((resolve) => {
    async function login(start = false) {
      $('login').textContent = auth.checking;
      try {
        let session = await requestSession('session');
        if (!session?.grant && start) {
          draw(await requestSession('start'));
          do {
            await pause(1800);
            session = await requestSession('session');
          } while (session?.waiting);
        }
        if (!session?.grant) {
          if (!session?.waiting) clearScenes();
          promptLogin(start ? auth.ended : auth.intro, start ? auth.renew : auth.start, () => login(true));
          return;
        }
        if (!session.home) throw Error('format');
        const home = session.home;
        local = Boolean(session.desktop);
        grantId = session.grant.id;
        const key = prefix + session.home + '.' + grantId + '.';
        scope = key;
        clearScenes(key);
        $('login').replaceChildren();
        $('gate').hidden = true;
        $('app').hidden = false;
        // Before revealing a tab restored from background or browser history,
        // confirm that its cookie still belongs to this grant.
        let waiting = false,
          checking = false,
          resumeDialog = false;
        function cover() {
          if (locked || waiting) return;
          waiting = true;
          resumeDialog = $('dialog').open;
          if (resumeDialog) $('dialog').close();
          document.body.classList.add('verifying');
          $('gate').hidden = false;
          $('login').textContent = auth.checking;
        }
        async function verify() {
          if (locked || checking || document.hidden) return;
          checking = true;
          try {
            const current = await requestSession('session');
            if (current?.grant?.id !== grantId || current.home !== home)
              return lock(local ? 'version' : 'expired');
            if (waiting && !document.hidden) {
              waiting = false;
              $('gate').hidden = true;
              document.body.classList.remove('verifying');
              if (resumeDialog && $('dialogBody').childElementCount) $('dialog').showModal();
              window.dispatchEvent(new Event('dalapp-visible'));
            }
          } catch (e) {
            if (waiting && !locked) promptLogin(message(e), auth.retry, verify);
          } finally {
            checking = false;
          }
        }
        window.addEventListener('pagehide', cover);
        window.addEventListener('pageshow', (e) => {
          if (e.persisted) verify();
        });
        document.addEventListener('visibilitychange', () => {
          if (document.hidden) cover();
          else verify();
        });
        window.addEventListener('online', verify);
        // Also detect revocation after application reads have stopped on an error.
        setInterval(() => {
          if (!waiting) verify();
        }, 30000);
        resolve({
          grant: session.grant,
          host: session.desktop ? pc.here : location.host,
          shell: session.desktop ? shell : undefined,
          read,
          key,
          active: () => !locked,
          write,
          logout: async () => {
            await requestSession('logout');
            lock('expired');
            location.reload();
          },
        });
      } catch (e) {
        if (!locked) promptLogin(message(e), auth.retry, () => login());
      }
    }
    login();
  });
}
