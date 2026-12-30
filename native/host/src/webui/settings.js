import { $, h, icon, action, tool, row } from './view.js';
import { auth, rightNames } from './strings.js';

export function settings(ctx) {
  const { grant, prefs } = ctx;
  /** @type {Record<string,[string,string,string,string,()=>string]>} */
  const prefPages = {
    appearance: [
      '桌面',
      'palette',
      '外观',
      '主题 深色 浅色 系统 强调色 字体 字号 列表 间距 密度',
      appearancePage,
    ],
    chat: ['桌面', 'keyboard', '聊天与快捷键', '输入 发送 按键 消息 预览 Enter Ctrl 搜索', chatPage],
    access: ['安全', 'shield', auth.sessions, '登录 授权 权限 会话 退出 浏览器 设备', accessPage],
  };
  if (ctx.native) Object.assign(prefPages, ctx.native.pages);
  const systemNight = matchMedia('(prefers-color-scheme: dark)');
  const night = () => prefs.theme === 'night' || (prefs.theme === 'system' && systemNight.matches);
  const sendKey = () => (prefs.sendKey === 'enter' ? 'Enter' : 'Ctrl + Enter');
  const lineKey = () => (prefs.sendKey === 'enter' ? 'Shift + Enter' : 'Enter');
  function applyAppearance() {
    const { accent, font, size, density } = prefs;
    Object.assign(document.documentElement.dataset, {
      theme: night() ? 'night' : 'day',
      reading: night(),
      accent,
      font,
      size,
      density,
    });
  }
  systemNight.addEventListener('change', () => {
    if (prefs.theme === 'system') {
      applyAppearance();
    }
  });
  let prefPage = 'appearance';
  const prefBlock = (title, body) => `<section class="prefBlock"><h3>${title}</h3>${body}</section>`;
  const prefGroup = (...rows) => `<div class="prefGroup">${rows.join('')}</div>`;
  const prefCopy = (label, detail) =>
    `<span><b>${label}</b>${detail ? `<small>${detail}</small>` : ''}</span>`;

  const controlIcons = {
    theme: 'moon',
    accent: 'palette',
    density: 'lines',
    font: 'font',
    size: 'textSize',
    sendKey: 'keyboard',
    previews: 'chat',
  };
  const prefRow = (label, detail, control, key = '') =>
    `<div class="prefRow">${controlIcons[key] ? icon(controlIcons[key], 20) : ''}${prefCopy(label, detail)}${control}</div>`;
  const prefNote = (text, glyph = 'info') =>
    `<p class="prefNote">${icon(glyph, 16)}<span>${text}</span></p>`;
  const prefSwitch = (key, label, detail, enabled = true) =>
    `<label class="prefRow">${icon(controlIcons[key], 20)}${prefCopy(label, detail)}<input class="switch" type="checkbox" role="switch" name="${key}" aria-label="${label}" ${prefs[key] ? 'checked' : ''} ${enabled ? '' : 'disabled'}></label>`;
  const dropdown = (key, label, options, detail = '') =>
    prefRow(
      label,
      detail,
      `<span class="combo"><select name="${key}" aria-label="${label}">${options.map(([id, name]) => `<option value="${id}" ${id === prefs[key] ? 'selected' : ''}>${name}</option>`).join('')}</select>${icon('down', 15)}</span>`,
      key,
    );
  function appearancePage() {
    const tones = [
      ['ink', '墨色'],
      ['lake', '蓝色'],
      ['sea', '青色'],
      ['jade', '绿色'],
      ['iris', '紫色'],
      ['plum', '洋红'],
      ['rose', '玫红'],
    ];
    const themes = [
      ['day', '浅色'],
      ['night', '深色'],
      ['system', '跟随系统'],
    ];
    return (
      prefBlock(
        '界面',
        prefGroup(
          dropdown('theme', '应用主题', themes),
          dropdown('accent', '强调色', tones),
          dropdown('density', '消息列表间距', [
            ['compact', '紧凑'],
            ['normal', '标准'],
          ]),
        ),
      ) +
      prefBlock(
        '聊天文字',
        prefGroup(
          dropdown('font', '字体', [
            ['system', '系统默认'],
            ['serif', '宋体'],
          ]),
          dropdown('size', '字号', [
            ['small', '小'],
            ['normal', '标准'],
            ['large', '大'],
          ]),
        ) +
          `<div class="row previewLine">${icon('eye', 18)}<div class="bubble">聊天正文使用所选的字体和字号。</div></div>`,
      )
    );
  }
  function chatPage() {
    const keys = [
      ['搜索消息', 'Ctrl + K'],
      ['打开设置', 'Ctrl + ,'],
      innerWidth <= 850 ? ['聊天 / 工作', 'Alt + 1 / 3'] : ['聊天 / 并排 / 工作', 'Alt + 1 / 2 / 3'],
      ['收起弹窗', 'Esc'],
    ];
    return (
      prefBlock(
        '输入消息',
        prefGroup(
          dropdown(
            'sendKey',
            '发送按键',
            [
              ['enter', 'Enter'],
              ['ctrl', 'Ctrl + Enter'],
            ],
            `用 ${lineKey()} 换行。`,
          ),
          prefSwitch('previews', '消息预览', '在消息列表显示对话摘要和草稿。'),
        ),
      ) +
      prefBlock(
        '常用快捷键',
        prefGroup(...keys.map(([title, key]) => prefRow(title, '', `<kbd>${key}</kbd>`))),
      ) +
      (innerWidth > 850 ? prefNote('拖动聊天和工作现场之间的分隔线调整宽度，双击还原。', 'bulb') : '')
    );
  }
  function accessPage() {
    const scope = Object.entries(rightNames)
      .filter(([key]) => grant.rights[key])
      .map(([, name]) => name);
    return (
      prefBlock(
        auth.here,
        prefGroup(
          prefRow(h(ctx.host), h(grant.label), '<kbd>' + h(grant.id.slice(0, 8)) + '</kbd>'),
          prefRow(auth.until, h(new Date(grant.expires * 1000).toLocaleString()), ''),
          prefRow(auth.scope, h(grant.rights.assistants.map(ctx.name).join('、')), ''),
          ...scope.map((label) => prefRow(label, '', icon('check', 16))),
        ),
      ) +
      prefNote(auth.manage) +
      row('logout', 'out', auth.logout, auth.logoutNote)
    );
  }
  const shown = () => !$('prefs').hidden;
  let previousFocus, snapshot;
  function renderPrefList() {
    const query = $('prefSearch').value.trim().toLowerCase();
    let previous = '',
      body = '';
    for (const [id, [group, glyph, label, keywords]] of Object.entries(prefPages)) {
      if (!`${group} ${label} ${keywords}`.toLowerCase().includes(query)) continue;
      if (group !== previous) body += `<div class="list-heading">${group}</div>`;
      previous = group;
      body += action(
        'pref-page',
        icon(glyph, 18) + label,
        'prefLink',
        '',
        id,
        id === prefPage ? 'aria-current="page"' : '',
      );
    }
    $('prefList').innerHTML =
      body || '<p class="noMatch">没有匹配的设置</p>' + action('clear-prefs-search', '清空搜索', 'link');
  }
  function renderPrefPage(preserve = false) {
    const contents = $('prefContents');
    const top = preserve ? contents.scrollTop : 0;
    const focus =
      preserve && contents.contains(document.activeElement)
        ? /** @type {HTMLInputElement} */ (document.activeElement).name
        : null;
    const [, , label, , render] = prefPages[prefPage];
    $('prefHeading').textContent = label;
    contents.innerHTML = render();
    ctx.native?.page();
    contents.scrollTop = top;
    if (focus)
      contents
        .querySelector(
          `input[name="${focus}"]:checked, input[type="checkbox"][name="${focus}"],select[name="${focus}"]`,
        )
        ?.focus({ preventScroll: true });
  }

  function open(id = '') {
    if (!shown()) {
      previousFocus = document.activeElement;
      snapshot = [
        $('feed').scrollTop,
        $('workScroll')?.scrollTop,
        $('text').selectionStart,
        $('text').selectionEnd,
      ];
      ctx.hideList();
      $('prefs').hidden = false;
    }
    if (id) prefPage = id;
    $('prefSearch').value = '';
    $('prefs').dataset.level = id ? 'page' : 'list';
    renderPrefList();
    renderPrefPage();
    if (innerWidth <= 760 && id) $('prefHeading').focus();
    else $('prefList').querySelector('[aria-current]')?.focus();
  }
  function close() {
    if (!shown()) return;
    $('prefs').hidden = true;
    ctx.native?.pair.show();
    if ($('workScroll')) $('workScroll').scrollTop = snapshot[1] || 0;
    $('feed').scrollTop = snapshot[0];
    $('text').setSelectionRange(snapshot[2], snapshot[3]);
    const back =
      previousFocus?.isConnected &&
      previousFocus?.getClientRects?.().length &&
      getComputedStyle(previousFocus).visibility !== 'hidden'
        ? previousFocus
        : $('person');
    back?.focus({ preventScroll: true });
    if (ctx.native) window.dispatchEvent(new Event('dalapp-preferences-closed'));
  }
  function command(verb, id) {
    switch (verb) {
      case 'settings':
        return open(id);
      case 'pref-page':
        return open(id);
      case 'close-prefs':
        return close();
      case 'pref-back':
        $('prefs').dataset.level = 'list';
        ctx.native?.pair.show();
        $('prefList').querySelector('[aria-current]')?.focus();
        return;
      case 'clear-prefs-search':
        $('prefSearch').value = '';
        renderPrefList();
        $('prefSearch').focus();
        return;
    }
  }
  $('prefContents').onchange = ({ target }) => {
    if (!Object.hasOwn(prefs, target.name)) return;
    prefs[target.name] = target.type === 'checkbox' ? target.checked : target.value;
    applyAppearance();
    ctx.save();
    renderPrefPage(true);
    ctx.changed();
  };
  $('prefFilter').insertAdjacentHTML('afterbegin', icon('search', 16));
  $('prefBack').innerHTML = '设置' + icon('right', 16);
  $('prefSearch').addEventListener('input', renderPrefList);
  $('prefTitle').innerHTML = tool('close-prefs', 'goBack', '返回对话') + '设置';
  applyAppearance();
  return { shown, open, close, command, sendKey, lineKey };
}
