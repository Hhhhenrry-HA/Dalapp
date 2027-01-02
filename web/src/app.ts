import type { Activation, Person, Group } from './generated/web.js';
import type { Common, DeskPort, DeskRoute, Write } from './port.js';
import { desktopControls } from './desktop.js';
import { connect } from './session.js';
import { state } from './state.js';
import { settings } from './settings.js';
import { workspace } from './workspace.js';
import { tasks } from './tasks.js';
import { conversation } from './conversation.js';
import {
  $,
  find as panel,
  h,
  icon,
  action,
  avatar,
  tool,
  row,
  replace,
  modal,
  closeModal,
  notice,
  resizePane,
} from './view.js';
import { auth, pc, word as w, nav, modes, message, code } from './strings.js';

const keyOf = (r: DeskRoute | null) => (!r ? '' : r.room ? 'g:' + r.room : r.id ? 'w:' + r.id : 'a:' + r.assistant);

async function mount(port: DeskPort) {
  const store = state(port);
  const { desktop, prefs } = store;
  const { rights } = port.grant;
  const { host } = port;
  const sections = Object.entries(nav).filter(([key]) => key !== 'tasks' || rights.tasks || rights.review);
  const taskActions = [
    'work',
    'scheduled',
    'commission',
    'review',
    'part',
    'decision',
    'start-job',
    'more-tasks',
    'verify-job',
    'retry-job',
  ];
  if (!sections.some(([id]) => id === desktop.section)) desktop.section = 'chat';
  let route: DeskRoute | null = null;
  let key = '',
    drawer = false,
    mode = 'chat';
  let people: Person[] = [],
    rooms: Group[] = [],
    search = '',
    problem = '',
    cycle = 0,
    timer: number,
    failures = 0;
  let composing = false;
  const checked = new Set<string>();
  const name = (id?: string | null) => people.find((item) => item.id === id)?.name || id || '';
  const room = (id: number) => rooms.find((item) => item.id === id)?.title || w.group;
  const canWork = () =>
    rights.files && Boolean(route?.assistant || (route?.room && store.scene(key).desk.product));
  const needsDrawer = () => mode === 'work' || (innerWidth <= 1100 && mode !== 'chat') || innerWidth <= 690;
  const save = () => store.save(key);
  const error = (e: unknown) => notice(message(e));
  const write: Write = async (op, ...args) => {
    try {
      return await port.write(op, ...args);
    } catch (e) {
      if (code(e) === 'network') throw Error('uncertain');
      throw e;
    }
  };
  const common: Common = {
    previews: new Map(),
    store,
    read: port.read,
    write,
    rights,
    save,
    name,
    room,
    host,
    error,
    go,
    roster,
    refresh,
    hideList,
    changeMode,
    title,
    route: () => route,
    people: () => people,
    problem: () => problem,
    mode: () => mode,
  };
  const native = port.shell
    ? desktopControls(port.shell, {
        ...common,
        closePrefs: () => prefsUi.close(),
        busy: () => files.uploading() || store.busy.size > 0 || store.queued.size > 0,
      })
    : null;
  const prefsUi = settings({
    native,
    ...common,
    grant: port.grant,
    prefs,
    changed: () => {
      roster();
      chat.paint();
    },
  });
  const jobs = tasks(common);
  const files = workspace({
    native,
    checkAttach: () => chat.checkAttach(),
    ...common,
    attach: (a) => chat.attach(a),
    open: () => changeMode('split', false, false),
  });
  const chat = conversation({ ...common, native, prefsUi, files, tasks: jobs });
  const contact = (r: DeskRoute, label: string) => {
    const id = keyOf(r);
    const draft = store.scene(id).text;
    const preview = store.queued.has(id)
      ? w.pending
      : desktop.section === 'people'
        ? host
        : !prefs.previews
          ? ''
          : draft
            ? w.draft + draft
            : common.previews.get(id) || (r.room ? w.group : host);
    return action(
      'select',
      avatar(id, 34) +
        '<span class="lines"><span class="row"><b class="ellipsis">' +
        h(label) +
        '</b><time class="end">' +
        (r.room ? w.group : '') +
        '</time></span>' +
        (preview ? '<span class="snippet ellipsis">' + h(preview) + '</span>' : '') +
        '</span>',
      'contact' + (id === key ? ' active' : ''),
      label,
      id,
    );
  };

  function navigation() {
    replace(
      $('rail'),
      sections
        .map(([id, label]) =>
          action(
            'section',
            label + (id === 'tasks' && jobs.pending() ? '<i class="alert"></i>' : ''),
            'nav ' + (desktop.section === id ? 'active' : ''),
            label,
            id,
            'aria-pressed="' + (desktop.section === id) + '"',
          ),
        )
        .join(''),
    );
    $('finder').placeholder = w.search + nav[desktop.section];
    $('addFriend').hidden = !native && !(rights.groups && rights.send && people.length);
    replace(
      $('listFoot'),
      action('settings', avatar('me', 27) + (native ? pc.here : w.mine), 'self', '', 'access') +
        (native?.updateLink() || '') +
        tool('settings', 'settings', w.settings, '', 19),
    );
    $('app').dataset.drawer = drawer ? '1' : '0';
  }
  function roster() {
    navigation();
    const match = (value: string) => String(value).toLowerCase().includes(search);
    let html = '';
    if (desktop.section === 'devices') {
      if (match(host))
        html = row('settings', native ? 'pc' : 'cloud', host, native ? pc.access : auth.sessions, 'access');
    } else if (desktop.section === 'tasks') html = jobs.list(match);
    else {
      for (const p of people) if (match(p.name)) html += contact({ assistant: p.id }, p.name);
      for (const g of rooms) if (match(g.title)) html += contact({ room: g.id }, g.title);
    }
    replace(
      $('roster'),
      html || '<p class="noMatch">' + (search ? w.matches : native ? pc.empty : w.noPeople) + '</p>',
    );
  }
  function title() {
    const controls = canWork()
      ? '<div class="modes end" role="group" aria-label="' +
        w.layout +
        '">' +
        Object.entries(modes)
          .map(([id, label], i) =>
            action('mode', icon(id, 19), '', label + w.view + ' · Alt+' + (i + 1), id),
          )
          .join('') +
        '</div>'
      : '<span class="end"></span>';
    replace(
      $('friend'),
      tool('list', 'side', w.list, '', 19, 'listToggle') +
        '<button class="person" type="button" data-do="profile" id="person"></button>' +
        controls +
        tool('more', 'more', w.more, '', 20),
    );
    replace(
      $('person'),
      '<b class="ellipsis">' +
        h(chat.title() || 'Dalapp') +
        '</b><small>' +
        h(host) +
        '</small>' +
        icon('down', 14),
    );
    layout();
  }

  function layout() {
    $('app').dataset.mode = mode;
    $('app').toggleAttribute('data-collapsed', needsDrawer());
    $('work').inert = mode === 'chat';
    $('thread').inert = mode === 'work' && innerWidth <= 850;
    if (drawer && !needsDrawer()) hideList();
    for (const button of $('friend').querySelectorAll<HTMLButtonElement>('[data-do="mode"]'))
      button.setAttribute('aria-pressed', String(button.dataset.id === mode));
  }
  function hideList() {
    drawer = false;
    $('app').dataset.drawer = '0';
  }
  async function changeMode(next: string, list = false, load = true) {
    if (!Object.hasOwn(modes, next) || (next !== 'chat' && !canWork())) return;
    if (files.uploading() && list) throw Error('busy');
    const previous = mode;
    mode = innerWidth <= 850 && next === 'split' ? 'work' : next;
    desktop.mode = mode;
    hideList();
    if (previous !== mode) $('desk').style.removeProperty('--pane');
    layout();
    files.header();
    if (list) store.scene(key).desk.tab = 'files';
    save();
    if (
      (mode === 'chat' && $('work').contains(document.activeElement)) ||
      ($('thread').inert && $('thread').contains(document.activeElement))
    )
      $('person').focus();
    if (mode !== 'chat' && load && (list || !$('artifact').childElementCount)) await files.load();
  }
  function select(next: DeskRoute | null, restore = false) {
    const address = keyOf(next);
    if (key !== address || (!route && !panel('pcIntro'))) {
      key = address;
      route = next;
      desktop.route = next;
      chat.bind(route, key);
      files.bind(route?.assistant, store.scene(key).desk);
      const initial = restore && canWork() && Object.hasOwn(modes, desktop.mode) ? desktop.mode : 'chat';
      title();
      changeMode(initial).catch(error);
      save();
    }
    hideList();
    roster();
  }
  async function go(next: DeskRoute) {
    if (files.uploading()) throw Error('busy');
    closeModal();
    desktop.section = next.id ? 'tasks' : 'chat';
    $('finder').value = search = '';
    select(next);
    await refresh();
  }

  function schedule() {
    clearTimeout(timer);
    if (!port.active() || document.hidden || failures >= 3) return;
    const interval = failures ? Math.min(30000, 1500 * 2 ** failures) : chat.running() ? 2200 : 7500;
    timer = setTimeout(() => refresh(), interval);
  }
  async function refresh() {
    if (!port.active()) return;
    const ticket = ++cycle;
    clearTimeout(timer);
    try {
      const directory = await port.read('directory');
      if (cycle !== ticket) return;
      people = directory.people;
      rooms = directory.rooms;
      const requested = route || desktop.route;
      const exists = requested?.room
        ? rooms.some((g) => g.id === requested.room)
        : people.some((p) => p.id === requested?.assistant) && (!requested?.id || rights.tasks);
      if (!route || !exists) {
        if (requested && !exists) notice(w.noAccess);
        const first = people.length ? { assistant: people[0].id } : null;
        select(exists ? requested : first, exists);
      }
      problem = '';
      const attempt = store.queued.get(key)?.body.request;
      if (attempt && !checked.has(attempt) && !store.busy.has(key)) {
        const received = await store.reconcile(key);
        if (cycle !== ticket) return;
        checked.add(attempt);
        if (received) chat.resetInput();
      }
      await Promise.all([chat.refresh(), jobs.refresh(people, desktop.section === 'tasks')]);
      if (cycle !== ticket) return;
      failures = 0;
      if (!prefsUi.shown()) chat.paint();
      title();
      roster();
    } catch (e) {
      if (ticket !== cycle || !port.active()) return;
      failures = ['network', 'busy', 'retryable'].includes(code(e)) ? failures + 1 : 3;
      problem = message(e);
      $('offline').hidden = false;
      replace(
        $('offline'),
        '<div class="offline-info">' + h(problem) + action('retry', w.retry, 'button') + '</div>',
      );
      roster();
    } finally {
      if (ticket === cycle) schedule();
    }
  }

  function find() {
    if (prefsUi.shown()) {
      $('prefs').dataset.level = 'list';
      native?.pair.show();
      $('prefSearch').focus();
      $('prefSearch').select();
    } else {
      drawer = needsDrawer();
      navigation();
      $('finder').focus();
      $('finder').select();
    }
  }
  async function command(verb: string, id: string) {
    switch (verb) {
      case 'select': {
        const g = rooms.find((g) => 'g:' + g.id === id);
        const p = people.find((p) => 'a:' + p.id === id);
        if (g) return go({ room: g.id });
        if (p) return go({ assistant: p.id });
        throw Error('stale');
      }
      case 'section':
        if (!sections.some(([key]) => key === id)) throw Error('stale');
        desktop.section = id;
        $('finder').value = search = '';
        roster();
        save();
        if (id === 'tasks') return refresh();
        return;
      case 'hide-list':
        return hideList();
      case 'list':
        drawer = needsDrawer();
        navigation();
        return;
      case 'end-search':
        $('finder').value = search = '';
        roster();
        return find();
      case 'dismiss':
        return closeModal();
      case 'mode':
        return changeMode(id);
      case 'settings':
      case 'close-prefs':
      case 'pref-page':
      case 'pref-back':
      case 'clear-prefs-search':
        closeModal();
        return prefsUi.command(verb, id);
      case 'logout':
        return modal(
          auth.logout,
          '<p>' +
            auth.logoutNote +
            '</p><div class="actions">' +
            action('dismiss', auth.cancel, 'button') +
            action('exit', auth.confirm, 'button primary') +
            '</div>',
        );
      case 'exit':
        return port.logout();
      case 'retry':
        failures = 0;
        return refresh();
    }
    if (native && verb.startsWith('pc.')) return native.command(verb.slice(3), id);
    if (verb.startsWith('fs.')) return files.command(verb.slice(3), id);
    if (taskActions.includes(verb)) return jobs.command(verb, id);
    return chat.command(verb, id);
  }

  const mutations = new Set([
    'decision',
    'choose',
    'create-room',
    'start-job',
    'retry-job',
    'send',
    'resend',
    'stop',
    'exit',
    'fs.save',
    'fs.copy',
    'fs.apply',
  ]);
  let committing = false;
  let pendingActivation = false,
    taking = false,
    destination: Activation | null = null;
  async function perform(verb: string, id = '') {
    if (!port.active() || committing) return;
    const changing = mutations.has(verb) || verb.startsWith('pc.');
    if (changing) committing = true;
    try {
      await command(verb, id);
    } catch (e) {
      notice(message(e));
      if (['pending', 'stale', 'network', 'uncertain'].includes(code(e))) {
        if (code(e) === 'pending' && verb === 'start-job') jobs.command('commission', '');
        await refresh();
      }
    } finally {
      if (changing) committing = false;
      if (native && (pendingActivation || destination)) activate();
    }
  }

  $('finder').title = w.search + ' · Ctrl+K';
  $('searchIcon').innerHTML = icon('search', 16);
  $('endSearch').innerHTML = tool('end-search', 'close', w.clear, '', 15);
  $('addFriend').innerHTML = icon('plus', 20);
  $('dismiss').innerHTML = icon('close');
  $('finder').oninput = () => {
    search = $('finder').value.trim().toLowerCase();
    roster();
  };
  $('text').addEventListener('compositionstart', () => {
    composing = true;
  });
  $('text').addEventListener('compositionend', () => {
    composing = false;
    if (native) activate();
  });
  $('dialog').oncancel = (event) => {
    if (committing) event.preventDefault();
  };
  document.addEventListener('click', (e) => {
    const element = e.target instanceof Element && e.target.closest('button[data-do]');
    if (element instanceof HTMLButtonElement && !element.disabled && element.dataset.do)
      perform(element.dataset.do, element.dataset.id);
  });
  document.addEventListener('keydown', (e) => {
    if (e.isComposing || composing || e.keyCode === 229 || e.defaultPrevented || !port.active()) return;
    if ($('dialog').open) return;
    if (e.ctrlKey && e.key.toLowerCase() === 'k') {
      e.preventDefault();
      find();
    } else if (e.ctrlKey && e.key === ',') {
      e.preventDefault();
      perform('settings');
    } else if (e.key === 'Escape') {
      if (prefsUi.shown()) prefsUi.close();
      else if (drawer) hideList();
      else if (mode !== 'chat') perform('mode', 'chat');
    } else if (!prefsUi.shown() && e.altKey && ['1', '2', '3'].includes(e.key)) {
      e.preventDefault();
      perform('mode', Object.keys(modes)[Number(e.key) - 1]);
    } else if (
      e.target === $('text') &&
      e.key === 'Enter' &&
      !e.shiftKey &&
      !e.altKey &&
      (prefs.sendKey === 'enter' ? !e.ctrlKey : e.ctrlKey)
    ) {
      e.preventDefault();
      if (!e.repeat) perform('send');
    }
  });
  window.addEventListener('resize', () => {
    if (innerWidth <= 850 && mode === 'split') perform('mode', 'chat');
    layout();
    native?.pair.show();
    files.header();
    if ($('desk').style.getPropertyValue('--pane') && $('work').offsetWidth && !prefsUi.shown())
      resizePane($('work').offsetWidth);
  });
  document.addEventListener('visibilitychange', () => {
    if (!port.active()) return;
    if (document.hidden) {
      clearTimeout(timer);
      save();
    }
  });
  window.addEventListener('pagehide', save);
  window.addEventListener('online', refresh);
  window.addEventListener('dalapp-visible', refresh);
  window.addEventListener('beforeunload', (e) => {
    if (files.uploading() && port.active()) e.preventDefault();
  });

  navigation();
  title();
  await refresh();
  function occupied() {
    return (
      document.hidden ||
      $('dialog').open ||
      committing ||
      composing ||
      files.uploading() ||
      files.editing() ||
      prefsUi.shown() ||
      !port.active()
    );
  }
  async function activate() {
    if (!native || !port.shell || taking || occupied() || (!pendingActivation && !destination)) return;
    taking = true;
    try {
      if (!destination) {
        pendingActivation = false;
        destination = await port.shell('activation');
      }
      if (!destination || occupied()) return;
      if (destination.assistant || destination.room) {
        const next: DeskRoute = destination.assistant
          ? { assistant: destination.assistant }
          : { room: destination.room! };
        destination = null;
        await go(next);
      } else {
        desktop.section = 'tasks';
        $('finder').value = search = '';
        await refresh();
        if (occupied() || problem) return;
        const dest = destination;
        destination = null;
        await jobs.openRun(dest);
      }
    } catch (e) {
      error(e);
    } finally {
      taking = false;
      if (pendingActivation && !destination) activate();
    }
  }
  if (native) {
    const receive = () => {
      pendingActivation = true;
      activate();
    };
    window.addEventListener('dalapp-activated', () => {
      if (occupied() && !document.hidden) notice(pc.wait);
      receive();
    });
    window.addEventListener('dalapp-visible', receive);
    $('dialog').addEventListener('close', activate);
    window.addEventListener('dalapp-preferences-closed', activate);
    window.addEventListener('dalapp-file-finished', activate);
    receive();
  }
  $('app').classList.add('ready');
}
connect()
  .then(mount)
  .catch((e) => notice(message(e)));
