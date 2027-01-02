// Optional panels can disappear while awaiting the host. Required controls must exist when used.
function find(id: string) { return document.getElementById(id); }
function $(id: 'text' | 'fileEditor' | 'jobText' | 'pcCopyLetter' | 'pcScript'): HTMLTextAreaElement;
function $(id: 'copyTo' | 'assignee' | 'pcProject' | 'pcOwner' | 'pcInviteTarget'): HTMLSelectElement;
function $(id: 'prefSearch' | 'finder' | 'roomTitle' | 'pcName' | 'pcGuestText' | 'pcLetter' | 'jobName' | 'fileValue'): HTMLInputElement;
function $(id: 'dialog'): HTMLDialogElement;
function $(id: 'scan'): HTMLCanvasElement;
function $(id: 'send'): HTMLButtonElement;
function $(id: string): HTMLElement;
function $(id: string): HTMLElement {
  const element = find(id);
  if (!element) throw Error('stale');
  return element;
}
const h = (value: unknown) =>
  String(value).replace(
    /[&<>"']/g,
    (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c] ?? c,
  );
// Fixed paths and portrait artwork from the reviewed desktop design.
const icons: Record<string, string> = {
  sun: 'M16.5 12a4.5 4.5 0 1 1-9 0 4.5 4.5 0 0 1 9 0ZM12 2v2m0 16v2M2 12h2m16 0h2M4.8 4.8l1.5 1.5m11.4 11.4 1.5 1.5m0-14.4-1.5 1.5M6.3 17.7l-1.5 1.5',
  moon: 'M21 14a9.2 9.2 0 0 1-11-11A9.25 9.25 0 1 0 21 14ZM18 2v6m-3-3h6',
  palette:
    'M21.5 11.2c0 2.9-1.7 4.4-4.6 4.1l-2.4-.3c-1.2-.1-2 .8-1.4 2l.8 1.7C15 21 13 22 10.6 21.6 5.5 21 2 17 2 12a9.7 9.7 0 0 1 19.5-.8ZM7 10h.4M9.9 6.9h.4m4.1.4h.4m2.2 3.4h.4',
  bell: 'M5.5 10a6.5 6.5 0 0 1 13 0v2.3c0 1.8 1.3 3.1 1.9 4.4.3.6-.3 1.1-.9 1.1h-15c-.7 0-1.1-.5-.9-1.1.6-1.3 1.9-2.6 1.9-4.4ZM10 20.4a2.4 2.4 0 0 0 4 0M12 2v1.3',
  lock: 'M5 10h14a1 1 0 0 1 1 1v9a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1v-9a1 1 0 0 1 1-1ZM7.5 10V7a4.5 4.5 0 0 1 9 0v3M12 14v3',
  pin: 'm14 3 7 7-3 1-4 4-.5 4.5-9-9L9 10l4-4 1-3ZM9 15l-6 6',
  keyboard:
    'M4 5h16q2 0 2 2v10q0 2-2 2H4q-2 0-2-2V7q0-2 2-2ZM6 9h.1M10 9h.1M14 9h.1M18 9h.1M6 12h.1M10 12h.1M14 12h.1M18 12h.1M8 15.5h8',
  back: 'M14 5 7 12l7 7',
  goBack: 'M20 12H4m7-7-7 7 7 7',
  wifi: 'M2 9Q12 0 22 9M5 12Q12 6 19 12M8 15Q12 11 16 15M11.5 18h1',
  volume: 'M3 9h4l5-4v14l-5-4H3zM15 9q4 3 0 6M18 6q7 6 0 12',
  battery: 'M2 7h17v10H2ZM22 10v4M5 10v4m3-4v4m3-4v4m3-4v4',
  font: 'M3 8V4h18v4M12 4v16M8 20h8',
  textSize: 'M2 19 8 5l6 14m-9-5h6m4 5 4-9 4 9m-6-3h4',
  lines: 'M4 5h16M4 12h16M4 19h16',
  right: 'm9 5 7 7-7 7',
  down: 'm5 9 7 7 7-7',
  up: 'M12 20V4m-7 7 7-7 7 7',
  plus: 'M12 5v14M5 12h14',
  bolt: 'M13.8 2 4.5 13h6.1L9.4 22l10.1-12h-6.8z',
  model:
    'M12 7.5 16 9.75v4.5l-4 2.25-4-2.25v-4.5zM8 9.75V6a4 4 0 0 1 7.55-1.82M12 7.5l3.25-1.88A4 4 0 0 1 20.6 11M16 9.75l3.25 1.87A4 4 0 0 1 17.28 19M16 14.25V18a4 4 0 0 1-7.55 1.82M12 16.5l-3.25 1.88A4 4 0 0 1 3.4 13M8 14.25l-3.25-1.87A4 4 0 0 1 6.72 5',
  out: 'M6 18 18 6M6 6h12v12',
  table: 'M3 5h18v14H3zM3 10h18m-18 4.5h18M9 10v9',
  side: 'M4 4h16q1 0 1 1v14q0 1-1 1H4q-1 0-1-1V5q0-1 1-1zM9 4v16',
  close: 'm5 5 14 14M19 5 5 19',
  min: 'M4 12h16',
  max: 'M5 5h14v14H5z',
  restore: 'M9 8V4h11v11h-4M4 8h12v12H4z',
  reset: 'M3 4v6h6M3.5 10a8.5 8.5 0 1 1 2 8',
  info: 'M12 11v5m0-9v.1M21.5 12a9.5 9.5 0 1 1-19 0 9.5 9.5 0 1 1 19 0',
  chat: 'M20.8 11.3a8.7 8.7 0 0 1-9.1 8.5c-1.5 0-2.8-.2-4.1-.8l-4.7 1.5L4.2 16A8 8 0 0 1 3 11.3a8.7 8.7 0 0 1 9-8.5 8.7 8.7 0 0 1 8.8 8.5ZM7.9 11.5h.2m3.8 0h.2m3.8 0h.2',
  people:
    'M13 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0ZM2 20v-1a5 5 0 0 1 5-5h4a5 5 0 0 1 5 5v1m.5-15a3.5 3.5 0 0 1 0 6.8M18 14a5 5 0 0 1 4 5v1',
  tasks:
    'M9 4H6a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V6a2 2 0 0 0-2-2h-3M9 3h6v4H9zM8 14l3 3 5-6',
  devices:
    'M11 17H4a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h13a2 2 0 0 1 2 2v1M6 20h5m-2-3v3m7-10h5q1 0 1 1v9q0 1-1 1h-5q-1 0-1-1v-9q0-1 1-1ZM18 18h1',
  pc: 'M5 4h14a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2Zm7 13v3m-5 0h10',
  phone: 'M8 2h8a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2Zm3 17h2',
  cloud: 'M6.5 19a5 5 0 0 1-.8-9.9A6.5 6.5 0 0 1 18.4 10a4.5 4.5 0 0 1-.7 9Z',
  settings:
    'm10 2-.6 2.5-2.1 1.2-2.5-.6L2.6 9l1.8 1.8v2.4L2.6 15l2.2 3.9 2.5-.6 2.1 1.2L10 22h4l.6-2.5 2.1-1.2 2.5.6 2.2-3.9-1.8-1.8v-2.4L21.4 9l-2.2-3.9-2.5.6-2.1-1.2L14 2Zm5.4 10a3.4 3.4 0 1 1-6.8 0 3.4 3.4 0 1 1 6.8 0',
  search: 'M17.6 10.4a7.3 7.3 0 1 1-14.6 0 7.3 7.3 0 0 1 14.6 0ZM16 16l5.6 5.6',
  split:
    'M4.5 4h15A1.5 1.5 0 0 1 21 5.5v13a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 18.5v-13A1.5 1.5 0 0 1 4.5 4ZM12 4v16',
  work: 'M4.5 4h15A1.5 1.5 0 0 1 21 5.5v13a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 18.5v-13A1.5 1.5 0 0 1 4.5 4ZM8 4v16m4-11h5m-5 4h3',
  file: 'M6 2h8l5 5v13q0 2-2 2H6q-2 0-2-2V4q0-2 2-2ZM14 2v6h5M8 12h7m-7 4h5',
  folder: 'M3 6q0-2 2-2h5l2 3h7q2 0 2 2v9q0 2-2 2H5q-2 0-2-2ZM3 10h18',
  diff: 'M4 3h16q1 0 1 1v16q0 1-1 1H4q-1 0-1-1V4q0-1 1-1Zm4 6h8m-4-3v6m-4 4h8',
  term: 'M4 4h16q2 0 2 2v12q0 2-2 2H4q-2 0-2-2V6q0-2 2-2Zm2.5 4.5L10 12l-3.5 3.5m6.5 0h4.5',
  expand: 'M9 4H4v5m11-5h5v5M4 15v5h5m11-5v5h-5',
  more: 'M5 12a.75.75 0 1 0 .01 0M12 12a.75.75 0 1 0 .01 0M19 12a.75.75 0 1 0 .01 0',
  save: 'M12 3v12m-5-5 5 5 5-5M4 15v4q0 2 2 2h12q2 0 2-2v-4',
  clip: 'm20.5 10.5-9.3 9.3a5.6 5.6 0 0 1-7.9-7.9L12.5 3a4 4 0 0 1 5.6 5.7l-9.3 9.1a2 2 0 0 1-2.8-2.9l8.8-8.7',
  check: 'm4 12 5 5L20 6',
  done: 'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM8 12l3 3 5-6',
  shield: 'M12 2c2 1.6 5 2.8 8 3v6c0 4.7-3.1 8.6-8 11-4.9-2.4-8-6.3-8-11V5c3-.2 6-1.4 8-3Zm-4 9.5 3 3 5-6',
  spark: 'm10 3 2.5 7 6.5 2.5-6.5 2.5-2.5 7-2.5-7L1 12.5 7.5 10ZM19.5 2v5m-2.5-2.5h5',
  eye: 'M2 12Q6 5 12 5t10 7q-4 7-10 7T2 12Zm13.4 0a3.4 3.4 0 1 1-6.8 0 3.4 3.4 0 1 1 6.8 0',
  arrow: 'M5 12h14m-6-6 6 6-6 6',
  bulb: 'M8 16v-1c-5-3-4-12 4-12s9 9 4 12v1ZM9 20h6',
  clock: 'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0Zm-9-5v5l3 2',
  userplus: 'M13 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0ZM2 20v-1a5 5 0 0 1 5-5h4a5 5 0 0 1 5 5v1m3-13v6m-3-3h6',
  leaf: 'M4 18C0 9 10 5 20 4c1 10-5 18-14 14m-3 3L15 9',
  cup: 'M3 9h14v5a7 7 0 0 1-14 0V9Zm14 0h2a3 3 0 0 1 0 6h-2M7 6Q5 4 7 2m5 4q-2-2 0-4',
};
function icon(name: string, size = 18, cls = '') {
  return `<svg class="i ${cls}" style="--s:${size}px" width="${size}" height="${size}" viewBox="0 0 24 24" aria-hidden="true"><path d="${icons[name]}"/></svg>`;
}
function action(verb: string, content: string, cls = '', label = '', id: string | number = '', extra = '') {
  return `<button type="button" data-do="${verb}" data-id="${h(id)}" class="${cls}" ${label ? `title="${h(label)}" aria-label="${h(label)}"` : ''} ${extra}>${content}</button>`;
}
const tool = (verb: string, glyph: string, label: string, id: string | number = '', size = 18, cls = '') =>
  action(verb, icon(glyph, size), 'ico ' + cls, label, id);
function avatar(id: string, size = 44) {
  const code = Array.from(String(id)).reduce((n, c) => (31 * n + c.charCodeAt(0)) >>> 0, 0);
  const who = id === 'me' ? 'me' : ['lin', 'chen', 'ya', 'yu', 'bai', 'cat'][code % 6];
  const eyes = `<g fill="#282e30"><ellipse cx="32" cy="42" rx="1.6" ry="2.3"/><ellipse cx="49" cy="42" rx="1.6" ry="2.3"/></g><path d="M38 50q3 2.5 6-1" stroke="#8c4c35" stroke-width="1.5" fill="none" stroke-linecap="round"/><g fill="#ed9982" opacity=".68"><ellipse cx="28" cy="47" rx="3.6" ry="2"/><ellipse cx="53" cy="47" rx="3.6" ry="2"/></g>`;
  const glasses = `<g fill="none" stroke="#303536" stroke-width="1.9"><circle cx="31.5" cy="42" r="7.1"/><circle cx="49.5" cy="42" r="7.1"/><path d="M38.6 41h3.8m-18 0-5-2m37 2 5-2"/></g>`;
  const people: Record<string, string[]> = {
    lin: ['#cce8df', '#273a35', '#277e69'],
    chen: ['#d9e3f4', '#394052', '#475e80'],
    ya: ['#f7dfcc', '#50302a', '#c16545'],
    yu: ['#e7def9', '#38314b', '#8b76be'],
  };
  let shapes = '';
  if (people[who]) {
    const [bg, hair, shirt] = people[who];
    const girl = who === 'ya' || who === 'yu';
    shapes = `<rect width="80" height="80" fill="${bg}"/><circle cx="62" cy="14" r="12" fill="white" opacity=".22"/>${girl ? `<path fill="${hair}" d="M18 35Q18 9 40 10q23 0 23 27l5 29Q38 80 10 64Z"/>` : ''}${who === 'ya' ? `<circle cx="54" cy="14" r="12" fill="${hair}"/><path d="M44 17q8-9 17 0" fill="none" stroke="#da9466" stroke-width="4"/>` : ''}<path fill="${shirt}" d="M10 80q4-21 30-21t30 21"/><path fill="#fffaf2" d="m34 59 6 3 6-3 7 3-7 9-6-6-6 6-7-9Z"/><path fill="#edb491" d="M34 54h12v8l-6 4-6-4Z"/><g fill="#ffcfaa"><ellipse cx="21" cy="42" rx="4.5" ry="6"/><ellipse cx="59" cy="42" rx="4.5" ry="6"/><rect x="21" y="18" width="38" height="41" rx="18"/></g>`;
    if (who === 'lin')
      shapes += `<path d="M20 42Q11 31 19 23l-5-1 11-7-2-5 12 2Q50 3 57 15l6-1-2 5q9 9-1 24l-4-12-4-5q-8 8-21 9l5-6-12 5-1 8Z" fill="${hair}"/><path d="M24 23q6-5 13-6m6-1 6 1" fill="none" stroke="#496459" stroke-width="2" stroke-linecap="round"/>`;
    if (who === 'chen')
      shapes += `<path d="M20 41Q7 11 39 11q18-1 21 10 7 10 0 20l-4-8-4-8q-10 7-28 6Z" fill="${hair}"/><path d="M23 27q6-9 15-10" fill="none" stroke="#8e9ab1" stroke-width="3" stroke-linecap="round"/><path d="M23 48q5 6 10 4l3-5h9l3 5q5 3 10-5-5 15-18 15-12 0-17-14" fill="${hair}"/>`;
    if (girl)
      shapes += `<path fill="${hair}" d="M20 52Q8 16 39 12q32 1 21 41l-4-18q-7-3-11-11-5 8-21 11Z"/><g fill="#fff9ce"><circle cx="20" cy="48" r="2"/><circle cx="60" cy="48" r="2"/></g>${who === 'yu' ? '<path d="M20 23q6-9 19-9" stroke="#cda5ff" stroke-width="5" fill="none"/>' : '<path d="M52 22l6 7" stroke="#ffc759" stroke-width="3" stroke-linecap="round"/>'}`;
    shapes += eyes + (!girl ? glasses : '');
  } else if (who === 'bai')
    shapes = `<rect width="80" height="80" fill="#bcdff3"/><path fill="#fffaf2" d="M22 32Q11 0 26 7q8 3 9 18l10-1Q48 3 56 6q10 4 1 25C77 46 64 70 42 70S1 51 22 32Z"/><g fill="#f4bdba"><ellipse cx="26" cy="19" rx="3.3" ry="9" transform="rotate(-14 26 19)"/><ellipse cx="54" cy="18" rx="3.3" ry="9" transform="rotate(11 54 18)"/></g>${eyes}<path d="M20 62q20 7 40 0l-2 10H22Z" fill="#538db7"/>`;
  else if (who === 'cat')
    shapes = `<rect width="80" height="80" fill="#f3dfa8"/><path d="M16 38 19 12l16 11h12l15-11 2 25Q76 71 40 71T16 38" fill="#e39851"/><path d="m31 52 9-19 9 19Q66 62 43 69q-24-1-12-17" fill="#fff3de"/>${eyes}<path d="m36 48 4 4 4-4M24 49 8 46m48 3 16-3M26 54 9 56m46-2 16 2" fill="none" stroke="#734a30" stroke-width="1.7"/>`;
  else
    shapes = `<rect width="80" height="80" fill="#b3d5e5"/><circle cx="53" cy="25" r="11" fill="#fff0cf"/><path d="M0 51 19 33 28 42 38 27 63 52 80 40V80H0Z" fill="#618ba3"/><path d="m28 42 10-15 11 11-9-4-2 5-4-1Z" fill="#f5fbfe"/><path d="m0 54 22-9 28 16 30-12v31H0Z" fill="#315867"/><path d="M0 68q50 0 80-11v23H0Z" fill="#e0ebdf"/><path fill="#1e4245" d="M5 70 14 38l8 32m-6 4 10-26 8 26m28-5 8-31 8 31"/>`;
  return `<span class="avatar" style="--size:${size}px"><svg viewBox="0 0 80 80" aria-hidden="true">${shapes}</svg></span>`;
}
function usageRing(percent: number) {
  return `<svg class="i" style="--s:21px;stroke-width:2" aria-hidden="true" viewBox="0 0 24 24"><circle class="usageTrack" cx="12" cy="12" r="10"/><circle cx="12" cy="12" r="10" pathLength="100" stroke-dasharray="${percent} 100" transform="rotate(-90 12 12)" ${percent ? '' : 'stroke="none"'}/></svg>`;
}
let toastTimer: number;
function notify(text: string) {
  clearTimeout(toastTimer);
  $('toast').textContent = text;
  $('toast').classList.add('show');
  toastTimer = setTimeout(() => $('toast').classList.remove('show'), 2300);
}

function modal(title: string, content: string) {
  $('dialogTitle').textContent = title;
  $('dialogBody').innerHTML = content + '<p class="problem" role="alert" id="modalError" hidden></p>';
  if (!$('dialog').open) $('dialog').showModal();
  $('dialogBody').scrollTop = 0;
}
function closeModal() {
  $('dialog').close();
  $('dialogBody').replaceChildren();
}
function notice(text: string) {
  if ($('dialog').open && find('modalError')) {
    $('modalError').hidden = false;
    $('modalError').textContent = text;
  } else notify(text);
}
const row = (verb: string, glyph: string, label: string, desc = '', id: string | number = '', selected = false) =>
  action(
    verb,
    icon(glyph, 19) +
      '<span class="fill"><b>' +
      h(label) +
      '</b><small>' +
      h(desc) +
      '</small></span>' +
      icon(selected ? 'check' : 'right', 16, 'end'),
    'menuRow' + (selected ? ' active' : ''),
    '',
    id,
  );
const markup = new WeakMap<HTMLElement, string>();
function invalidate(element: HTMLElement) { markup.delete(element); }
function replace(element: HTMLElement, html: string) {
  if (markup.get(element) !== html) {
    element.innerHTML = html;
    markup.set(element, html);
  }
}
let drag = false;
function resizePane(x: number) {
  const { width } = $('desk').getBoundingClientRect();
  const w = Math.round(Math.max(342, Math.min(x, width - 385)));
  $('desk').style.setProperty('--pane', (w / width) * 100 + '%');
  $('splitter').setAttribute('aria-valuenow', String(Math.round((w / width) * 100)));
}
const split = $('splitter');
split.addEventListener('pointerdown', (e) => {
  if (e.button !== 0) return;
  drag = true;
  split.setPointerCapture(e.pointerId);
  document.body.classList.add('dragging');
});
split.addEventListener('pointermove', (e) => {
  if (drag) resizePane($('desk').getBoundingClientRect().right - e.clientX);
});
split.addEventListener('lostpointercapture', () => {
  drag = false;
  document.body.classList.remove('dragging');
});
split.addEventListener('dblclick', () => $('desk').style.removeProperty('--pane'));
split.addEventListener('keydown', (e) => {
  if (['ArrowLeft', 'ArrowRight'].includes(e.key)) {
    e.preventDefault();
    resizePane($('work').clientWidth + (e.key === 'ArrowLeft' ? 24 : -24));
  }
});
export {
  $,
  find,
  markup,
  invalidate,
  h,
  icon,
  avatar,
  usageRing,
  tool,
  action,
  row,
  notify,
  notice,
  modal,
  closeModal,
  replace,
  resizePane,
};
