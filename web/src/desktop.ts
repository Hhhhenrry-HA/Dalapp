import type { Common, Shell, PreferencesPages } from './port.js';
import type { Cursor, PairCode, Command, UpdateState, DesktopStatus, VisitDialog } from './generated/web.js';
import { isInvite } from './generated/web.js';
// Local-only controls for the shared desktop. All assistant data still uses DeskPort.
import { $, find, invalidate, h, icon, action, tool, row, modal, closeModal, replace, notice } from './view.js';
import { pc, code, word as w, fileWords as f, message } from './strings.js';
import { paintCode } from './session.js';
import { nonce } from './workspace.js';

const mark = `<svg class="mark" viewBox="0 0 64 64" aria-hidden="true"><rect width="64" height="64" rx="15" fill="#172129"/><g fill="#6d7f8e"><circle cx="25" cy="52" r="5"/><circle cx="40" cy="52" r="5"/></g><g fill="#fffbf2"><ellipse cx="22.5" cy="18" rx="4.8" ry="10.5"/><ellipse cx="41.5" cy="18" rx="4.8" ry="10.5"/><ellipse cx="32" cy="34.5" rx="15.5" ry="19.5"/></g><g fill="#354959"><ellipse cx="27" cy="28.5" rx="1.5" ry="2"/><ellipse cx="37" cy="28.5" rx="1.5" ry="2"/></g><g fill="#f4acb3"><ellipse cx="24.5" cy="34" rx="2.8" ry="1.5"/><ellipse cx="39.5" cy="34" rx="2.8" ry="1.5"/></g></svg>`;

function caption(shell: Shell, error: Common['error']) {
  const bar = $('bar');
  bar.hidden = false;
  bar.innerHTML =
    mark +
    'Dalapp<div class="window row">' +
    tool('minimize', 'min', pc.min, '', 16) +
    tool('maximize', 'max', pc.max, '', 16) +
    tool('hide', 'close', pc.close, '', 16, 'close') +
    '</div>';
  bar.onclick = (e) => {
    const button = e.target instanceof Element && e.target.closest('button');
    if (!button) return;
    e.stopPropagation();
    const op = button.dataset.do;
    if (op === 'minimize' || op === 'maximize' || op === 'hide') shell(op).catch(error);
  };
  const max = bar.querySelector<HTMLButtonElement>('[data-do="maximize"]');
  if (!max) throw Error('format');
  let frame = 0,
    seq = 0;
  const sync = () => {
    cancelAnimationFrame(frame);
    frame = requestAnimationFrame(async () => {
      const id = ++seq;
      const rect = max.getBoundingClientRect(),
        px = (n: number) => Math.round(n * devicePixelRatio);
      try {
        const { maximized } = await shell('window', {
          right: px(innerWidth - rect.right),
          width: px(rect.width),
          height: px(rect.height),
        });
        if (id !== seq) return;
        max.title = maximized ? pc.restore : pc.max;
        max.setAttribute('aria-label', max.title);
        replace(max, icon(maximized ? 'restore' : 'max', 16));
      } catch (e) {
        error(e);
      }
    });
  }
  new ResizeObserver(sync).observe(bar);
  window.addEventListener('resize', sync);
  window.addEventListener('dalapp-visible', sync);
}

const button = (op: string, label: string, id = '', style = 'button') => action('pc.' + op, label, style, '', id);
const field = (title: string, id: string, max = 100) =>
  '<label class="pc-field">' +
  title +
  '<input type="text" autocomplete="off" maxlength="' +
  max +
  '" id="' +
  id +
  '"></label>';
const primary = (op: string, label: string) => '<div class="actions">' + button(op, label, '', 'button primary') + '</div>';
const block = (label: string, body: string) =>
  '<section class="prefBlock"><h3>' + label + '</h3><div class="prefGroup">' + body + '</div></section>';
const copy = (title: string, info: string, control: string) =>
  '<div class="prefRow"><span><b>' +
  h(title) +
  '</b><small>' +
  h(info) +
  '</small></span>' +
  control +
  '</div>';
const note = (text: string) => '<p class="prefNote">' + icon('info', 16) + '<span>' + h(text) + '</span></p>';
const selector = (label: string, id: string, rows: {id: string; name: string}[], current: string | null) =>
  '<label class="pc-field">' +
  label +
  '<select id="' +
  id +
  '">' +
  rows
    .map(
      (p) =>
        '<option value="' +
        h(p.id) +
        '" ' +
        (p.id === current ? 'selected' : '') +
        '>' +
        h(p.name) +
        '</option>',
    )
    .join('') +
  '</select></label>';

// A code exists only while its original pairing panel is visible. A polling
// failure or expiration requires a fresh gesture, never a background renewal.
function pairing(ctx: Common, shell: Shell) {
  let target: HTMLElement | null,
    challenge: PairCode | null,
    tick: number,
    poll: number,
    nonce = 0,
    attempted = false;
  const empty = () =>
    '<div id="pcIntro"><b>' +
    pc.pair +
    '</b><div class="pairing">' +
    w.load +
    '</div>' +
    button('friend', pc.new) +
    '</div>';
  const panel = () => ($('prefs').hidden ? find('pcIntro')?.querySelector<HTMLElement>('.pairing') : find('pcPair'));
  function end() {
    nonce++;
    clearTimeout(poll);
    clearInterval(tick);
    const old = challenge;
    challenge = null;
    if (old) ctx.write('pair_cancel', { check: old.check }).catch(ctx.error);
    if (target) target.replaceChildren();
    target = null;
  }
  async function show(ask = false) {
    const box = panel();
    if (!box || document.hidden || !box.getClientRects().length) {
      end();
      return;
    }
    if (target === box && !ask) return;
    end();
    target = box;
    invalidate(box);
    const id = nonce;
    const current = () => id === nonce && box === panel() && !document.hidden;
    const idle = (label = '') => {
      box.innerHTML = note(label || pc.scan) + button('pair', pc.renew);
    };
    const fail = (e: unknown) => {
      if (!current()) return;
      end();
      target = box;
      idle(message(e));
    }
    const check = async () => {
      const s = await ctx.read('pair_status');
      if (!current()) return;
      if (s.paired) {
        if (!s.phone || !s.generation) throw Error('format');
        const changed = Boolean(challenge);
        clearInterval(tick);
        challenge = null;
        const label = box.closest('#pcIntro')?.querySelector('b');
        if (label) label.textContent = pc.connected;
        replace(
          box,
          copy(pc.phone, s.phone.slice(-8), button('unpair', pc.unpair, s.generation)) +
            note(s.listening ? pc.services : pc.listener),
        );
        if (changed) ctx.refresh();
        poll = setTimeout(() => check().catch(fail), 7500);
      } else if (challenge && s.pending) {
        poll = setTimeout(() => check().catch(fail), 1800);
      } else {
        const label = box.closest('#pcIntro')?.querySelector('b');
        if (label) label.textContent = pc.pair;
        if (challenge) {
          clearInterval(tick);
          challenge = null;
          return idle(pc.expires);
        }
        if (!ask && attempted) return idle();
        const status = await shell('status');
        if (!current()) return;
        if (!status.visible) {
          end();
          return;
        }
        attempted = true;
        const issued = await ctx.write('pair_code').catch((e: unknown) => {
          throw code(e) === 'missing' ? Error('lan') : e;
        });
        if (!current()) {
          await ctx.write('pair_cancel', { check: issued.check }).catch(ctx.error);
          return;
        }
        const expires = Date.now() + issued.seconds * 1000;
        challenge = issued;
        invalidate(box);
        box.innerHTML =
          note(pc.scan) +
          '<canvas aria-label="' +
          pc.pair +
          '"></canvas><strong>' +
          pc.confirm +
          ' · ' +
          h(issued.check) +
          '</strong><div class="actions"><time></time>' +
          button('end', pc.end, '', 'link') +
          '</div>';
        const canvas = box.querySelector('canvas'), time = box.querySelector('time');
        if (!canvas || !time) throw Error('format');
        paintCode(canvas, issued.qr);
        const count = () => {
          const seconds = Math.ceil((expires - Date.now()) / 1000);
          if (seconds <= 0) {
            end();
            target = box;
            idle(pc.expires);
            return;
          }
          time.textContent =
            Math.floor(seconds / 60) + ':' + String(seconds % 60).padStart(2, '0');
        }
        count();
        tick = setInterval(count, 1000);
        poll = setTimeout(() => check().catch(fail), 1800);
      }
    }
    box.textContent = w.load;
    try {
      await check();
    } catch (e) {
      fail(e);
    }
  }
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) end();
  });
  window.addEventListener('pagehide', end);
  return { empty, show, end };
}

function localProjects(ctx: Common & {shell: Shell}) {
  let chosen = '',
    current: {id: string; name: string}[] = [],
    registered: Command[] = [],
    epoch = 0;
  function page() {
    const people = ctx.people();
    if (!people.length) return note(pc.empty) + button('friend', pc.new);
    if (!people.some((p) => p.id === chosen)) chosen = ctx.route()?.assistant || people[0].id;
    return (
      selector(pc.manage, 'pcOwner', people, chosen) + '<section id="pcProjects">' + w.load + '</section>'
    );
  }
  async function load() {
    const panel = find('pcProjects');
    if (!panel) return;
    const seq = ++epoch;
    $('pcOwner').onchange = () => {
      chosen = $('pcOwner').value;
      load().catch(ctx.error);
    };
    const assistant = chosen;
    panel.textContent = w.load;
    try {
      const [spaces, list] = await Promise.all([
        ctx.read('projects', { assistant }),
        ctx.read('commands', { assistant }),
      ]);
      if (!panel.isConnected || seq !== epoch) return;
      current = spaces.items.filter((p) => p.writable).map((p) => ({id: p.space.project, name: p.name}));
      registered = list;
      const project = (id: string) => spaces.items.find((p) => p.space.project === id)?.name || f.stale;
      panel.innerHTML =
        block(
          f.project,
          spaces.items.map((p) => copy(p.name, p.writable ? f.write : f.read, '')).join('') +
            button('project', pc.project),
        ) +
        block(
          pc.commands,
          registered
            .map(
              (c) =>
                copy(c.name, project(c.project), button('forget', pc.remove, c.id)) +
                '<pre class="detail">' +
                h(c.folder) +
                '\n' +
                h(c.script) +
                '</pre>',
            )
            .join('') || note(pc.noCommands),
        ) +
        note(pc.note) +
        (current.length ? button('command', pc.command) : note(message(Error('destination'))));
    } catch (e) {
      if (panel.isConnected && seq === epoch)
        panel.innerHTML = note(message(e)) + button('reload', w.retry);
    }
  }

  async function act(op: string, id: string) {
    if (op === 'reload') return load();
    const assistant = chosen;
    if (op === 'project') {
      modal(pc.project, field(pc.projectName, 'pcName') + primary('saveProject', pc.project));
      return $('pcName').focus();
    }
    if (op === 'command') {
      modal(
        pc.command,
        selector(f.project, 'pcProject', current, null) +
          field(pc.operation, 'pcName') +
          '<label class="pc-field">' +
          pc.script +
          '<textarea rows="5" id="pcScript" maxlength="8192"></textarea></label>' +
          note(pc.note) +
          primary('register', pc.choose),
      );
      return $('pcName').focus();
    }
    if (op === 'forget') {
      const command = registered.find((c) => c.id === id);
      if (!command) throw Error('stale');
      await ctx.shell('forget', { assistant, id, revision: command.revision });
    } else {
      const name = $('pcName').value.trim();
      if (!name) throw Error('invalid');
      if (op === 'saveProject') await ctx.write('create_project', { assistant, name });
      else if (op === 'register') {
        const script = $('pcScript').value,
          project = $('pcProject').value;
        if (!script.trim() || !project) throw Error('invalid');
        await ctx.shell('register', { assistant, project, name, script });
      } else throw Error('invalid');
      closeModal();
    }
    await load();
  }
  return { page, load, act };
}

export function desktopControls(shell: Shell, ctx: Common & {closePrefs(): void; busy(): boolean}) {
  caption(shell, ctx.error);
  const pair = pairing(ctx, shell);
  const projects = localProjects({ ...ctx, shell });
  const visitors = guestControls(ctx);
  const pages: PreferencesPages = {
    access: [
      pc.here,
      'phone',
      pc.access,
      '登录 开机 启动 配对 扫码 设备 通知 托盘',
      () =>
        block(pc.access, '<div id="pcPair" class="pairing">' + w.load + '</div>') +
        block(pc.scope, '<div id="pcSystem">' + w.load + '</div>'),
    ],
    commands: [pc.here, 'term', pc.commands, 'PowerShell 权限 项目 文件夹 工作区 命令', projects.page],
    visitors: [pc.here, 'people', pc.visitors, pc.visitorNote, visitors.page],
    version: [
      pc.here,
      'info',
      pc.version,
      '安装 下载 更新 版本',
      () => block(pc.version, '<div id="pcVersion">' + w.load + '</div>'),
    ],
  };
  let update: UpdateState | undefined,
    timer: number,
    request = 0;
  const updateLink = () =>
    update?.version && ['available', 'ready', 'downloading'].includes(update.phase)
      ? action('settings', h(pc.available + ' ' + update.version), 'link ellipsis', '', 'version')
      : '';
  function renderUpdate(status: DesktopStatus) {
    const { phase, version, size, bytes, http } = status.update;
    const up = (op: string, label: string) => button(op, label, version || '');
    const phases: Record<string, string> = pc.phases;
    let text = phases[phase] || '';
    if (http) text += ' (HTTP ' + http + ')';
    let controls = '';
    if (phase === 'downloading') {
      if (size) text += ' · ' + Math.floor((bytes * 100) / size) + '%';
      controls = up('cancel', pc.cancel);
    } else if (phase === 'ready') {
      controls = up('cancel', pc.later) + up('install', pc.install);
    } else if (['available', 'downloadFailed', 'installFailed'].includes(phase)) {
      controls = up('check', pc.check) + up('download', pc.download);
    } else if (!['installing', 'checking', 'development'].includes(phase)) {
      controls = up('check', pc.check);
    }
    return (
      copy(pc.current, status.version, '') +
      copy(version ? pc.available + ' ' + version : pc.version, text, '') +
      '<div class="actions">' +
      controls +
      '</div>'
    );
  }
  async function sync() {
    clearTimeout(timer);
    const id = ++request;
    if (document.hidden) return;
    let wait = 60000;
    try {
      const status = await shell('status');
      if (id !== request) return;
      const previous = updateLink();
      update = status.update;
      if (previous !== updateLink()) ctx.roster();
      if (['checking', 'downloading'].includes(update.phase)) wait = 650;
      if (find('pcVersion')) replace($('pcVersion'), renderUpdate(status));
      if (find('pcSystem'))
        replace(
          $('pcSystem'),
          (['startup', 'notifications'] as const)
            .map((k) =>
              copy(
                pc[k],
                k === 'startup' ? pc.startupInfo : pc.notifyInfo,
                button(k, status[k] ? pc.off : pc.on, status[k] ? 'off' : 'on'),
              ),
            )
            .join(''),
        );
    } catch (e) {
      if (id === request)
        for (const box of [find('pcVersion'), find('pcSystem')])
          if (box) replace(box, note(message(e)) + button('status', w.retry));
    } finally {
      if (id === request) timer = setTimeout(sync, wait);
    }
  }
  function page() {
    pair.show();
    if (find('pcProjects')) projects.load().catch(ctx.error);
    if (find('pcGuests')) visitors.load().catch(ctx.error);
    if (find('pcVersion') || find('pcSystem')) sync();
  }
  async function command(op: string, id: string) {
    if (op.startsWith('guest-')) return visitors.act(op.slice(6), id);
    switch (op) {
      case 'add':
        return modal(
          pc.choices,
          row('pc.friend', 'userplus', pc.new, pc.setup) +
            (ctx.people().length ? row('create', 'people', w.newGroup) : ''),
        );
      case 'friend':
        modal(pc.new, field(pc.name, 'pcName') + note(pc.setup) + primary('create', pc.add));
        return $('pcName').focus();
      case 'create': {
        const name = $('pcName').value.trim();
        if (!name) throw Error('invalid');
        const target = await ctx.write('create_assistant', { name });
        closeModal();
        ctx.closePrefs();
        await ctx.refresh();
        return ctx.go({ assistant: target.assistant });
      }
      case 'end':
        pair.end();
        return pair.show();
      case 'pair':
        return pair.show(true);
      case 'unpair':
        if (!confirm(pc.unpairNote)) return;
        await ctx.write('unpair', { generation: id });
        pair.end();
        return pair.show(true);
      case 'status':
        return sync();
      case 'startup':
      case 'notifications':
        await shell(op, { on: id === 'on' });
        return sync();
      case 'install':
        if (ctx.busy()) throw Error('busy');
      case 'check':
      case 'cancel':
      case 'download':
        try {
          await shell(op === 'download' ? 'download_update' : op, { version: id });
        } finally {
          await sync();
        }
        return;
      default:
        return projects.act(op, id);
    }
  }
  const add = $('addFriend');
  add.dataset.do = 'pc.add';
  add.title = pc.choices;
  add.setAttribute('aria-label', pc.choices);
  window.addEventListener('dalapp-visible', () => {
    sync();
    pair.show();
  });
  window.addEventListener('dalapp-presented', () => {
    sync();
    pair.show();
  });
  window.addEventListener('dalapp-hidden', pair.end);
  sync();
  return { pages, command, page, pair, updateLink };
}

function guestControls(ctx: Common) {
  let dialog: (VisitDialog & {id: string}) | null = null, reading = 0, sending = false;
  const page = () => block(pc.visitors, '<section id="pcGuests">' + w.load + '</section>');
  async function load() {
    const pane = find('pcGuests');
    if (!pane) return;
    const data = await ctx.read('visits');
    const people = ctx.people();
    const controls = data.invited.map((v) => copy(
      people.find((p) => p.id === v.assistant)?.name || v.assistant.slice(-8),
      v.peer.slice(-8),
      button(v.send ? 'guest-limit' : 'guest-allow', v.send ? pc.readOnly : pc.allowSend, v.id) +
        button('guest-revoke', pc.takeBack, v.id)
    ));
    const other = data.clients.map((v) => copy(v.home.slice(-8), v.assistant.slice(-8),
      button('guest-chat', pc.openGuest, v.id) + button('guest-leave', pc.leave, v.id)));
    if (!pane.isConnected) return;
    replace(pane, note(pc.visitorNote) + controls.join('') + button('guest-refresh', pc.visitorRefresh) +
      (people.length ? selector(pc.manage, 'pcInviteTarget', people, people[0].id) + primary('guest-offer', pc.offer)
                     : note(pc.empty)) +
      block(pc.visitorHost, other.join('') + field(pc.letter,'pcLetter',4096) + primary('guest-accept', pc.join)));
  }
  async function open(id: string, after?: Cursor | null) {
    const seq = ++reading;
    const result = await ctx.read('visit_dialog', { id, request: { op:'dialog', after } });
    if (reading !== seq || !find('pcGuests')?.isConnected) return;
    const lines = result.records.flatMap((r) => r.lines.map((line) =>
        '<p class="prefNote"><b>' + h(line.user ? w.me : pc.visitorHost) + '</b> ' + h(line.text) + '</p>'));
    dialog = {id, ...result};
    modal(pc.openGuest, lines.join('') + button('guest-chat', pc.visitorRefresh, id) +
      (result.next != null ? button('guest-more', pc.visitorMore, id) : '') +
      (result.send && result.ready
        ? field(pc.visitorText,'pcGuestText',8000) + primary('guest-send',pc.visitorSend)
        : note(pc.visitorReading)));
  }
  async function act(op: string, id: string) {
    try {
      if (op === 'offer') {
        if (!(await ctx.read('pair_status')).paired) return notice(pc.needPhone);
        const invite = await ctx.write('invite_visitor', { assistant: $('pcInviteTarget').value });
        modal(pc.offer, note(pc.expiresSoon) + '<textarea id="pcCopyLetter" readonly></textarea>');
        $('pcCopyLetter').value = JSON.stringify(invite);
        $('pcCopyLetter').select();
        return;
      }
      if (op === 'accept') {
        let invite: unknown;
        try { invite = JSON.parse($('pcLetter').value); }
        catch { return notice(pc.visitorInvalid); }
        if (!isInvite(invite)) return notice(pc.visitorInvalid);
        await ctx.write('join_visitor', { invite });
      }
      if (op === 'leave') {
        if (!confirm(pc.visitorLeave)) return;
        await ctx.write('forget_visit', {id});
        if (dialog?.id === id) dialog = null;
      }
      if (['revoke','allow','limit'].includes(op)) {
        if (op === 'revoke' && !confirm(pc.takeBackNote)) return;
        await ctx.write('visitor_rights', {id, send:op === 'allow', revoke:op === 'revoke'});
      }
      if (op === 'chat') return await open(id);
      if (op === 'more' && dialog) return await open(id, dialog.next);
      if (op === 'send') {
        if (sending || !dialog?.send) return;
        const text = $('pcGuestText').value.trim();
        if (!text) return;
        const current = dialog, request = nonce();
        const {id, selection, policy, history} = current;
        const input = $('pcGuestText');
        sending = true;
        input.disabled = true;
        try {
          await ctx.write('visit_send', {id, request:{op:'send', request, selection, policy, history, text}});
          current.send = false;
          input.value = '';
        } catch (error) {
          if (!['uncertain','unconfirmed','format','version'].includes(code(error))) {
            input.disabled = false;
            throw error;
          }
          current.send = false;
          return notice(pc.visitorUnknown + request);
        } finally { sending = false; }
        if (current === dialog && input.isConnected) return await open(id);
        return;
      }
      return await load();
    } catch (e) {
      if (code(e) === 'denied') { dialog = null; closeModal(); return notice(pc.visitorGone); }
      if (code(e) === 'missing') return notice(pc.visitorOffline);
      throw e;
    }
  }
  return {page, load, act};
}
