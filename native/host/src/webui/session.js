import { $, h, closeModal, notice } from './view.js';
import { auth, message, pc } from './strings.js';

const version = document.querySelector('meta[name="dalapp-ui"]').getAttribute('content');
const pause = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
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

function lock(reason) {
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

async function post(path, body = {}) {
  if (locked) throw Error('expired');
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), path === 'shell' ? 180000 : 25000);
  let status, reply;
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
  const hard = { 401: 'expired', 403: 'disabled', 409: 'version' }[status];
  if (hard || locked) {
    if (hard) lock(local ? 'version' : hard);
    throw Error(hard || 'expired');
  }
  if (status === 413) throw Error('budget');
  if (!reply) throw Error('network');
  if ('error' in reply) throw Error(reply.error);
  if (!('ok' in reply)) throw Error('format');
  return reply.ok;
}

function promptLogin(note, label, run) {
  $('login').innerHTML =
    '<p>' + h(note) + '</p><button class="button primary" id="authButton">' + h(label) + '</button>';
  $('authButton').onclick = run;
}
function draw({ qr, check }) {
  $('login').innerHTML =
    '<p>' + h(auth.wait) + '</p><canvas id="scan"></canvas><strong>' + h(check) + '</strong>';
  paintCode($('scan'), qr);
}
export function paintCode(canvas, qr) {
  const scale = 6;
  canvas.width = canvas.height = (qr.length + 8) * scale;
  const ctx = canvas.getContext('2d');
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
async function read(op, data = {}) {
  for (const delay of [400, 1200, 0]) {
    try {
      return await post('use', { ...data, op });
    } catch (e) {
      if (!delay || !['network', 'retryable', 'busy'].includes(e.message)) throw e;
      await pause(delay);
    }
  }
}
/** @returns {Promise<DeskPort>} */
export function connect() {
  return new Promise((resolve) => {
    async function login(start = false) {
      $('login').textContent = auth.checking;
      try {
        let session = await post('session');
        if (!session?.grant && start) {
          draw(await post('start'));
          do {
            await pause(1800);
            session = await post('session');
          } while (session?.waiting);
        }
        if (!session?.grant) {
          if (!session?.waiting) clearScenes();
          promptLogin(start ? auth.ended : auth.intro, start ? auth.renew : auth.start, () => login(true));
          return;
        }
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
            const current = await post('session');
            if (current?.grant?.id !== grantId || current.home !== session.home)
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
          ...session,
          host: session.desktop ? pc.here : location.host,
          shell: session.desktop ? (op, data = {}) => post('shell', { ...data, op }) : undefined,
          read,
          key,
          active: () => !locked,
          write: (op, data = {}) => post('use', { ...data, op }),
          logout: async () => {
            await post('logout');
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
