import type { WithDesktop, DeskRoute } from './port.js';
import type { DraftFile, Delivery, Scene } from './state.js';
import type { Cursor, Dialog, Room, WorkPage, Post, Turn, Person, ModelChoice, Attachment, Product, DeliveredFile, Usage } from './generated/web.js';
import type { tasks } from './tasks.js';
import type { workspace } from './workspace.js';
import type { settings } from './settings.js';

type Page = Dialog | Room | WorkPage;
type Message = Post | Turn;

import {
  $,
  find,
  markup,
  invalidate,
  h,
  action,
  tool,
  row,
  icon,
  avatar,
  usageRing,
  replace,
  modal,
  closeModal,
  notice,
  notify,
} from './view.js';
import { auth, code, pc, word as w, errors, phase, jobs, fileWords as f } from './strings.js';

const working = (status?: string | null) =>
  !!status &&
  ['Accepted', 'Requesting', 'AwaitingApproval', 'Writing', 'Stopping'].includes(status);
function bubble(mine: boolean | undefined, name: string, text: string,  extra = '', label = false) {
  const who = mine ? w.me : h(name);
  return (
    '<div class="' +
    (mine ? 'me' : 'them') +
    '" aria-label="' +
    who +
    '">' +
    (label ? '<div class="author">' + who + '</div>' : '') +
    '<div class="bubble">' +
    h(text || '') +
    '</div>' +
    extra +
    '</div>'
  );
}
function choices(people: Person[], chosen: string[]) {
  return (
    '<div class="checkList">' +
    people
      .map(
        (p) =>
          '<label><input name="recipient" type="checkbox" value="' +
          h(p.id) +
          '"' +
          (chosen.includes(p.id) ? ' checked' : '') +
          '>' +
          avatar(p.id, 24) +
          h(p.name) +
          '</label>',
      )
      .join('') +
    '</div>'
  );
}
const checked = () =>
  Array.from(
    $('dialogBody').querySelectorAll<HTMLInputElement>('input:checked'),
    (input) => input.value,
  );

export function conversation(ctx: WithDesktop & {
  files: ReturnType<typeof workspace>;
  tasks: ReturnType<typeof tasks>;
  prefsUi: ReturnType<typeof settings>;
}) {
  const { rights, read, write, store } = ctx;
  let key: string,
    route: DeskRoute | null,
    scene: Scene,
    head: Page | null,
    model: Dialog | null,
    cursor: Cursor | number | null,
    lines: Message[] = [],
    stamp = 0,
    version = 0,
    restored = false;
  let usage: (Usage & {units: number}) | null = null,
    usageTimer: number,
    modelMenu: { key: string; selection: number; choices: ModelChoice[] },
    posting = false,
    loadingOlder = false;
  const files = new Map<string, Delivery>();
  const group = () => head && 'group' in head ? head.group : undefined;
  const title = () => route?.room
    ? ctx.room(route.room)
    : (head && 'work' in head ? head.work.title : '') || ctx.name(route?.assistant);
  const running = (page = head) => !!page && ('running' in page ? page.running :
    'work' in page ? page.work.active : working(page.records[0]?.phase));
  const run = (page = head) => page && ('work' in page ? page.work.run :
    'records' in page ? page.records[0]?.run : undefined);
  const position = (item: Message) => 'id' in item ? item.id : item.seq;

  function bind(next: DeskRoute | null, address: string) {
    stamp++;
    key = address;
    route = next;
    scene = store.scene(key);
    restored = posting = loadingOlder = false;
    model = head = cursor = usage = null;
    lines = [];
    files.clear();
    clearTimeout(usageTimer);
    $('messages').innerHTML = route ? '<div class="emptyThread">' + w.load + '</div>' : '';
    $('text').value = scene.text || '';
    $('compose').hidden = true;
    $('offline').hidden = true;
    invalidate($('messages'));
    if (!route) paint();
    else ctx.native?.pair.show();
  }
  function fetchPage(target: DeskRoute, next: Cursor | number | null): Promise<Page> {
    if (target.room !== undefined) return read('room', { room: target.room, before: typeof next === 'number' ? next : null });
    if (target.id !== undefined) return read('work', { assistant: target.assistant, id: target.id, before: typeof next === 'number' ? next : null });
    return read('dialog', { assistant: target.assistant, after: typeof next === 'object' ? next : null });
  }
  async function refresh(older = false) {
    if (!route || loadingOlder || posting) return;
    const before = ++stamp;
    if (older) loadingOlder = true;
    try {
      const [page, info] = await Promise.all([
        fetchPage(route, older ? cursor : null),
        route.id && !older ? read('dialog', { assistant: route.assistant }) : null,
      ]);
      if (before !== stamp) return;
      const batch: Message[] = 'posts' in page ? page.posts : [...('records' in page ? page.records : page.turns)].reverse();
      const next = 'before' in page ? page.before : page.next;
      if (older) {
        const seen = new Set(lines.map(position));
        lines = batch.filter((item) => !seen.has(position(item))).concat(lines);
        cursor = next;
      } else {
        const cut = batch.length ? lines.findIndex((item) => position(batch[0]) === position(item)) : -1;
        const retain =
          cut > 0 && head && (
            ('history' in page && 'history' in head && page.history === head.history) ||
            ('group' in page && page.group.revision === group()?.revision) ||
            ('work' in page && 'work' in head && page.work.id === head.work.id));
        lines = retain ? lines.slice(0, cut).concat(batch) : batch;
        if (!retain) cursor = next;
        const updated = info || ('records' in page ? page : null);
        const changed = !head || model?.selection !== updated?.selection ||
          run() !== run(page) || running() !== running(page);
        const latest = batch.at(-1);
        const preview = latest && ('body' in latest ? latest.body : latest.lines.at(-1)?.text);
        ctx.previews.set(key, preview?.slice(0, 150));
        head = page;
        model = updated;
        if (changed) meter();
      }
      paint();
      ctx.title();
    } finally {
      if (before === stamp) loadingOlder = false;
    }
  }

  function entry(item: Message) {
    const post = 'id' in item ? item : undefined;
    function chip(product: Product | { attachment: string; file: DeliveredFile }) {
      const p = product.file;
      const token = [item.run || post?.id, 'attachment' in product ? product.attachment : product.position, p.digest].join(':');
      files.set(token, {
        ...product,
        ...route,
        assistant: route?.assistant || post?.author,
        post: post?.id,
        run: item.run,
      });
      return action(
        'product',
        icon('file', 17) +
          '<span class="ellipsis">' +
          h(p.path.split('/').at(-1)) +
          '</span>' +
          icon('out', 14),
        'fileChip',
        f.preview + ' · ' + p.path,
        token,
      );
    }
    function attachments(list?: Attachment[] | null) {
      return (list || [])
        .map((a) => chip({ attachment: a.id, file: { path: a.name, size: a.sizeBytes, digest: a.sha256 } }))
        .join('');
    }
    const products = (item.products || []).map(chip).join('');
    if ('body' in item) {
      const names = item.mentions.map((id) => '@' + ctx.name(id)).join(' ');
      return bubble(
        !item.author,
        item.name || ctx.name(item.author),
        [names, item.body].filter(Boolean).join('\n'),
        attachments(item.attachments) + products,
        Boolean(item.author),
      );
    }
    const name = ctx.name(route?.assistant);
    const lines = item.lines.map((l) => bubble(l.user, name, l.text, attachments(l.attachments))).join('');
    const extra = attachments(item.exports) + products + ctx.tasks.marker(item.run);
    const status = item.phase && !['Answered', 'Delivered'].includes(item.phase) ? phase[item.phase] : '';
    return lines + (status || extra ? bubble(false, name, status, extra) : '');
  }
  function paint() {
    if (route && !head) return;
    let body = cursor != null ? action('older', w.old, 'link earlier') : '';
    files.clear();
    body += lines.map(entry).join('');
    if (route?.room && running()) body += bubble(false, title(), w.answers);
    if (!body)
      body =
        '<div class="emptyThread">' +
        (route
          ? avatar(key, 68) + '<b>' + h(title()) + '</b>' + (route.room ? w.groupHint : w.start)
          : ctx.native?.pair.empty() || w.empty) +
        '</div>';
    const feed = $('feed'),
      messages = $('messages');
    if (markup.get(messages) !== body) {
      const oldTop = feed.scrollTop,
        height = feed.scrollHeight;
      replace(messages, body);
      feed.scrollTop = !restored
        ? scene.scroll || 0
        : oldTop < -3 && !loadingOlder
          ? oldTop - (feed.scrollHeight - height)
          : oldTop;
      restored = true;
    }
    if (!route) ctx.native?.pair.show();
    compose();
  }

  function compose() {
    const pending = store.queued.has(key);
    const warning =
      ctx.problem() ||
      (pending
        ? errors.pending
        : !route
          ? ctx.native
            ? ''
            : w.noPeople
          : !rights.send
            ? w.readOnly
            : !route.room && !model?.ready
              ? w.needModel
              : '');
    $('offline').hidden = !warning;
    replace(
      $('offline'),
      warning
        ? '<div class="offline-info">' +
            h(warning) +
            (ctx.problem()
              ? action('retry', w.retry, 'button')
              : pending && !store.busy.has(key)
                ? action('verify', w.check, 'button') + action('resend', w.sendAgain, 'button')
                : '') +
            '</div>'
        : '',
    );
    $('compose').hidden = !route || !head;
    if (!route || !head) return;
    const enabled = rights.send && !pending && !posting;
    const text = $('text');
    text.readOnly = !enabled;
    text.placeholder = route.room ? w.groupPrompt : route.id ? jobs.follow : w.prompt;
    const attachment = scene.attachment;
    replace(
      $('attachment'),
      route.room
        ? scene.mentions.map((id) => '<span class="ellipsis">@' + h(ctx.name(id)) + '</span>').join(' ')
        : attachment
          ? icon('file', 15) +
            '<span class="ellipsis">' +
            h(attachment.file.entry.path) +
            '</span>' +
            tool('remove', 'close', f.remove, '', 14)
          : '',
    );
    const left = !rights.send
      ? ''
      : route.room
        ? action('mention', '@', 'attach', w.invite)
        : rights.files
          ? tool('attach', 'plus', w.add, '', 20, 'attach')
          : '';
    const modelPicker =
      !route.room && rights.send
        ? tool('models', 'model', (model?.model || w.choose) + ' · ' + title(), '', 20, 'round')
        : '';
    const percent = usage ? Math.min(100, Math.round((100 * usage.units) / usage.limit)) : 0;
    const meterButton = usage
      ? action('usage', usageRing(percent), 'usage', w.usage + ' · ' + percent + '%')
      : '';
    const toggle = running()
      ? rights.stop
        ? action('stop', icon('max', 15), 'send stop', w.stop)
        : ''
      : rights.send
        ? action(
            'send',
            icon('up', 18),
            'send',
            w.send + ' · ' + ctx.prefsUi.sendKey() + '，' + ctx.prefsUi.lineKey() + ' ' + w.newLine,
            '',
            'id="send"',
          )
        : '';
    replace(
      $('composerBar'),
      left +
        tool('access', 'bolt', w.access, '', 19, 'round') +
        '<span class="end"></span>' +
        meterButton +
        modelPicker +
        toggle,
    );
    if (find('send'))
      $('send').disabled =
        !enabled ||
        Boolean(ctx.problem()) ||
        (!route.room && !model?.ready) ||
        !(text.value.trim() || attachment || scene.mentions.length);
  }
  function meter() {
    const ticket = ++version;
    clearTimeout(usageTimer);
    usage = null;
    if (!route?.assistant || scene.attachment?.snapshot || !model?.ready) return;
    const args = { ...route, text: (scene.attachment?.text || '') + scene.text };
    const original = scene;
    usageTimer = setTimeout(async () => {
      try {
        const value = await read('usage', args);
        if (ticket !== version || scene !== original) return;
        if (value.units != null && value.limit > 0) usage = { ...value, units: value.units };
        compose();
      } catch (e) {
        if (scene === original && ticket === version) {
          usage = null;
          if (!['stale', 'busy', 'missing'].includes(code(e))) ctx.error(e);
          compose();
        }
      }
    }, 650);
  }
  function checkAttach() {
    if (!route?.assistant || route.id || !head) throw Error('oneFile');
    if (store.queued.has(key) || posting) throw Error('busy');
    if (scene.attachment) throw Error('attachment');
    return scene;
  }
  function attach(attachment: DraftFile | null) {
    if (!route || route.room || store.queued.has(key)) return;
    scene.attachment = attachment;
    store.save(key);
    meter();
    compose();
    if (innerWidth <= 850) ctx.changeMode('chat');
    $('text').focus();
  }
  $('text').oninput = () => {
    scene.text = $('text').value;
    store.save(key);
    meter();
    compose();
    ctx.roster();
  };
  $('feed').onscroll = () => {
    if (restored && !$('feed').closest('[hidden]') && !ctx.prefsUi.shown() && $('feed').clientHeight) {
      scene.scroll = $('feed').scrollTop;
      store.save(key);
    }
  };
  function resetInput() {
    $('text').value = scene.text;
    $('feed').scrollTop = 0;
    meter();
    compose();
    ctx.roster();
  }
  async function submit(verb: string) {
    if (posting || !route || !head || ctx.problem()) return;
    if (verb === 'send' && (!find('send') || $('send').disabled)) return;
    if (verb === 'resend' && !confirm(w.resend)) return;
    const current = key;
    posting = true;
    compose();
    try {
      if (verb === 'send') {
        const currentPage = head, currentRoute = route;
        const file = scene.attachment?.snapshot ? scene.attachment.file : undefined;
        let text = scene.text;
        if (scene.attachment && !scene.attachment.snapshot) {
          const quote = await read('quote', scene.attachment.file);
          if (current !== key || quote !== scene.attachment.text) throw Error('stale');
          text = quote + '\n' + text;
        }
        if ('group' in currentPage) {
          await store.send(key, 'send', {
            room: currentPage.group.id, revision: currentPage.group.revision, mentions: scene.mentions, text,
          });
        } else {
          if (!currentRoute.assistant) throw Error('stale');
          const args = { assistant: currentRoute.assistant, selection: currentPage.selection, policy: currentPage.policy, text, file };
          if ('work' in currentPage) {
            await store.send(key, 'continue_work', { ...args, id: currentPage.work.id, expected: currentPage.latest });
          } else await store.send(key, 'send', { ...args, history: currentPage.history });
        }
      } else {
        const receipt = await store.reconcile(key, verb === 'resend');
        if (!receipt) throw Error('pending');
        notify(w.accepted);
      }
      if (key === current) resetInput();
    } finally {
      if (current === key) {
        posting = false;
        compose();
      }
    }
    await ctx.refresh();
    if (key === current) $('text').focus();
  }

  function deliveries() {
    const items = Array.from(files, ([id, item]) => row('product', 'file', item.file.path, f.preview, id));
    modal(f.products, items.join('') || '<p>' + f.noDelivery + '</p>');
  }
  function menu() {
    const links = [row('access', 'bolt', w.access)];
    if (rights.files && route?.assistant) {
      links.push(row('attach', 'folder', f.project));
      links.push(row('delivery', 'file', f.products));
    }
    if (rights.files && route?.room) links.push(row('delivery', 'file', f.products));
    if (rights.tasks && rights.send && route?.assistant) links.push(row('commission', 'tasks', jobs.new));
    if (ctx.native)
      links.push(
        row('pc.friend', 'userplus', pc.new),
        row('settings', 'term', pc.commands, '', 'commands'),
      );
    if (rights.groups && rights.send && ctx.people().length)
      links.push(row('create', 'people', w.newGroup));
    links.push(row('settings', 'settings', w.settings));
    modal(title() || 'Dalapp', links.join(''));
  }
  function access() {
    if (!route) return;
    const names = route.room ? (group()?.members || []).map(ctx.name).join('、') : '';
    const info = (label: string, value: string) => '<div><dt>' + h(label) + '</dt><dd>' + h(value) + '</dd></div>';
    modal(
      title(),
      '<dl class="infoGrid">' +
        info(w.server, ctx.host) +
        (route.room
          ? info(w.group, names)
          : info(w.model, model?.model || w.none) +
            info(w.policy, model?.mode === 'Automatic' ? w.automatic : w.ask)) +
        '</dl>' +
        (route.room ? '<p class="detail">' + h(group()?.announcement || w.groupHint) + '</p>' : '') +
        row('settings', 'shield', w.grant, ctx.native ? pc.access : auth.sessions, 'access'),
    );
  }

  async function command(verb: string, id: string) {
    switch (verb) {
      case 'verify':
      case 'resend':
      case 'send':
        return submit(verb);
      case 'stop':
        if (!running() || !confirm(jobs.stopped)) return;
        if (route?.room && head && 'group' in head) {
          await write('stop_group', { room: route.room, revision: head.group.revision });
        } else {
          const runningId = run();
          if (!route?.assistant || runningId == null) throw Error('stale');
          await write('stop', { ...route, run: runningId });
        }
        return ctx.refresh();
      case 'older':
        return refresh(true);
      case 'more':
        return menu();
      case 'profile':
      case 'access':
        return route ? access() : ctx.prefsUi.open('access');
      case 'usage':
        return modal(
          w.usage,
          usage
            ? '<p>' +
                usage.units.toLocaleString() +
                ' / ' +
                usage.limit.toLocaleString() +
                (usage.tokens ? ' tokens' : ' ' + w.units) +
                '</p><p>' +
                w.estimate +
                '</p>'
            : w.noUsage,
        );
      case 'models':
        if (!model) throw Error('stale');
        const picked = model;
        modelMenu = { key, selection: model.selection, choices: model.choices };
        return modal(
          w.choose,
          model.choices
            .map((choice, i) =>
              row(
                'choose',
                'model',
                choice.name,
                choice.service,
                String(i),
                picked.model === choice.name && choice.service === picked.service,
              ),
            )
            .join('') ||
            '<p>' +
              w.none +
              '</p>' +
              (ctx.native ? row('settings', 'phone', pc.access, pc.services, 'access') : ''),
        );
      case 'choose':
        if (!route?.assistant || key !== modelMenu.key) throw Error('stale');
        await write('choose', {
          assistant: route.assistant,
          selection: modelMenu.selection,
          ...modelMenu.choices[Number(id)],
        });
        closeModal();
        return ctx.refresh();
      case 'attach':
        if (ctx.native && !route?.id)
          return modal(
            f.attach,
            row('fs.local', 'plus', pc.localFile, pc.copy) +
              row('fs.fileList', 'folder', f.files, f.quoteHint),
          );
        closeModal();
        if (rights.send) notify(f.quoteHint);
        return ctx.changeMode('split', true);
      case 'remove':
        return attach(null);
      case 'delivery':
        return deliveries();
      case 'product':
        const file = files.get(id);
        if (!file) throw Error('stale');
        return ctx.files.openProduct(file);
      case 'mention':
        return modal(
          w.selectMembers,
          '<p>' +
            w.groupHint +
            '</p>' +
            choices(
              ctx.people().filter((p) => group()?.members.includes(p.id)),
              scene.mentions,
            ) +
            '<div class="actions">' +
            action('invite', auth.confirm, 'button primary') +
            '</div>',
        );
      case 'invite':
        scene.mentions = checked();
        closeModal();
        compose();
        store.save(key);
        $('text').focus();
        return;
      case 'create':
        return modal(
          w.newGroup,
          '<label class="field">' +
            w.groupName +
            '<input id="roomTitle"></label><p>' +
            w.members +
            '</p>' +
            choices(ctx.people(), []) +
            '<div class="actions">' +
            action('create-room', w.newGroup, 'button primary') +
            '</div>',
        );
      case 'create-room': {
        const members = checked(),
          title = $('roomTitle').value.trim();
        if (!members.length) return notice(w.chooseMembers);
        if (!title) throw Error('invalid');
        const room = await write('create_group', { members, title });
        closeModal();
        return ctx.go({ room: room.id });
      }
    }
  }
  return { bind, refresh, command, running, title, attach, checkAttach, resetInput, paint };
}
