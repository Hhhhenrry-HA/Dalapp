import type { WithDesktop } from './port.js';
import type { Workspace, Scene, DraftFile, Delivery } from './state.js';
import type { FileRef, Folder, Space, Listing, Projects } from './generated/web.js';

type Bytes = Uint8Array<ArrayBuffer>;
import { $, find, h, icon, action, tool, row, modal, closeModal, notify } from './view.js';
import { auth, pc, code, fileWords as f, message } from './strings.js';

const base = (path: string) => path.slice(path.lastIndexOf('/') + 1);
const size = (bytes: number) =>
  bytes < 1024
    ? bytes + ' B'
    : bytes < 1048576
      ? Math.ceil(bytes / 1024) + ' KiB'
      : (bytes / 1048576).toFixed(1) + ' MiB';
export const nonce = () => crypto.randomUUID().replaceAll('-', '');
export async function sha(bytes: Bytes) {
  const hash = await crypto.subtle.digest('SHA-256', bytes);
  return Array.from(new Uint8Array(hash), (b) => b.toString(16).padStart(2, '0')).join('');
}
export function download(file: {path: string}, bytes: Bytes) {
  const link = document.createElement('a');
  link.href = URL.createObjectURL(new Blob([bytes], { type: 'application/octet-stream' }));
  link.download = base(file.path);
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 30000);
}
const imageType = (path: string) =>
  ({ png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', webp: 'image/webp', gif: 'image/gif' })[
    path.slice(path.lastIndexOf('.') + 1).toLowerCase()
  ];
function blank(note: string) {
  return '<div class="blank"><p>' + h(note) + '</p></div>';
}

export function workspace(ctx: WithDesktop & {
  checkAttach(): Scene;
  attach(file: DraftFile): void;
  open(): Promise<void>;
}) {
  const { read, write, rights } = ctx;
  let assistant: string | undefined,
    at: Workspace,
    revision = 0,
    projects: Projects | null,
    space: Space | null,
    writable: boolean,
    page: Listing | null,
    fileText: string | null,
    data: Bytes | null,
    objectUrl: string | null;
  const copyActions = new WeakMap<HTMLSelectElement, () => Promise<void>>();
  let uploading = false;
  function leave() {
    revision++;
    if (objectUrl) URL.revokeObjectURL(objectUrl);
    objectUrl = data = fileText = page = projects = space = null;
    $('artifact').replaceChildren();
    $('path').replaceChildren();
  }
  function bind(id: string | undefined, scene: Workspace) {
    if (scene === at) return;
    leave();
    at = scene;
    assistant = id;
    header();
  }
  function header() {
    const mode = ctx.mode();
    const tabs = [['doc', 'eye', f.preview], ...(assistant ? [['files', 'folder', f.files]] : [])];
    const controls =
      innerWidth <= 850
        ? ''
        : tool(
            'mode',
            mode === 'work' ? 'split' : 'expand',
            mode === 'work' ? f.split : f.expand,
            mode === 'work' ? 'split' : 'work',
            17,
          );
    $('worktabs').innerHTML =
      '<nav class="tabs" aria-label="' +
      f.tabTitle +
      '">' +
      tabs
        .map(([id, ic, label]) =>
          action(
            'fs.tab',
            icon(ic, 16) + label,
            'tab' + (at?.tab === id ? ' on' : ''),
            label,
            id,
            'aria-pressed="' + (at?.tab === id) + '"',
          ),
        )
        .join('') +
      '</nav><div class="row end">' +
      controls +
      tool('mode', 'close', f.close, 'chat', 19) +
      '</div>';
  }
  function folder(): Folder {
    if (!space || !page) throw Error('stale');
    return { ...space, directory: page.directory };
  }
  function fileArgs(): FileRef {
    if (!space || !at.entry || at.product) throw Error('stale');
    return { ...space, entry: at.entry };
  }
  function delivery(p: Delivery, offset: number) {
    const { assistant, room, post, run, id, attachment, position } = p;
    if (room != null && post != null && attachment) return read('group_attachment', { room, post, attachment, offset });
    if (!assistant) throw Error('stale');
    if (attachment) return read('attachment', { assistant, id, attachment, offset });
    if (run == null || position == null) throw Error('stale');
    return read('download', { assistant, room, run, id, position, digest: p.file.digest, offset });
  }
  function setContent(html: string, path: string, info = '') {
    $('artifact').innerHTML = html;
    $('path').innerHTML =
      icon('folder', 14) +
      '<span class="ellipsis" title="' +
      h(path) +
      '">' +
      h(path) +
      '</span><span class="end">' +
      h(info) +
      '</span>';
    const scroll = find('workScroll');
    if (scroll) {
      const key = at.tab === 'files' ? 'filesScroll' : 'docScroll';
      scroll.scrollTop = at[key] || 0;
      scroll.onscroll = () => {
        if (scroll.isConnected && ctx.mode() !== 'chat') {
          at[key] = scroll.scrollTop;
          ctx.save();
        }
      };
    }
  }
  function showList() {
    if (!projects || !space || !page) throw Error('stale');
    const { project } = space;
    const index = projects.items.findIndex((p) => p.space.project === project);
    const choose = action(
      'fs.project',
      h(projects.items[index].name) + icon('down', 14),
      'ellipsis',
      f.choose,
    );
    const up = at.path || at.query ? tool('fs.up', 'goBack', f.parent) : '';
    const tools =
      tool('fs.search', 'search', f.search) +
      tool('fs.refresh', 'reset', f.reload) +
      (writable && !at.query
        ? tool('fs.folder', 'folder', f.folder) + tool('fs.upload', 'plus', f.up)
        : '');
    const list = page.entries
      .map(({ key, directory, size: len }, i) =>
        action(
          'fs.open',
          icon(directory ? 'folder' : 'file', 20) +
            '<span class="fill ellipsis"><b>' +
            h(at.query ? key.path : base(key.path)) +
            '</b></span>' +
            (directory ? icon('right', 14) : '<small>' + size(len) + '</small>'),
          'entry',
          key.path,
          String(i),
        ),
      )
      .join('');
    const paging =
      (at.offsets?.length ? action('fs.prev', f.back, 'button') : '') +
      (page.next != null
        ? action('fs.next', f.next, 'button')
        : '');
    setContent(
      '<div class="docbar">' +
        up +
        choose +
        '<span class="end row">' +
        tools +
        '</span></div>' +
        '<div class="scroll panelPage" id="workScroll">' +
        (list || blank(f.empty)) +
        paging +
        '</div>',
      at.query ? f.result + ' · ' + at.query : '/' + at.path,
      writable ? f.write : f.read,
    );
  }
  async function bytesFor(ticket: number) {
    if (data) return data;
    const product = at.product;
    let file = product?.file, offset = 0, buffer: Bytes | undefined;
    do {
      let chunk: number[];
      if (product) {
        chunk = await delivery(product, offset);
      } else {
        const request = fileArgs();
        const block = await read('export', { ...request, offset });
        if (block.file.id !== request.entry.id || (file && block.file.digest !== file.digest))
          throw Error('stale');
        file = block.file;
        chunk = block.bytes;
      }
      if (ticket !== revision || !file) return;
      if (!buffer) buffer = new Uint8Array(file.size);
      if ((!chunk.length && file.size > offset) || chunk.length + offset > file.size)
        throw Error('integrity');
      buffer.set(chunk, offset);
      offset += chunk.length;
    } while (offset < file.size);
    if ((await sha(buffer)) !== file.digest) throw Error('integrity');
    if (ticket === revision) return (data = buffer);
    return undefined;
  }

  function showDoc() {
    const file = at.product?.file || at.entry;
    if (!file) return setContent(blank(f.open), f.project);
    let tools = tool('fs.download', 'out', f.download);
    if (!at.product) {
      if (rights.send) tools += tool('fs.quote', 'clip', f.quote) + action('fs.attach', f.attach, 'button');
      if (fileText != null && writable) {
        tools +=
          at.edit != null
            ? tool('fs.save', 'save', f.save) + tool('fs.discard', 'close', f.discard)
            : action('fs.edit', f.edit, 'button');
      }
    }
    const contents =
      at.edit != null
        ? '<textarea id="fileEditor" aria-label="' + f.edit + '"></textarea>'
        : objectUrl
          ? '<img alt="" src="' + h(objectUrl) + '">'
          : fileText != null
            ? '<pre class="detail">' + h(fileText) + '</pre>'
            : blank(f.binary);
    setContent(
      '<div class="docbar"><b class="ellipsis">' +
        h(base(file.path)) +
        '</b><span class="row end">' +
        tools +
        '</span></div>' +
        (at.edit != null ? contents : '<div id="workScroll" class="scroll">' + contents + '</div>'),
      file.path,
      at.product ? f.delivery : '',
    );
    if (at.edit != null && find('fileEditor')) {
      $('fileEditor').value = at.edit;
      $('fileEditor').oninput = () => {
        at.edit = $('fileEditor').value;
        ctx.save();
      };
    }
  }

  async function load() {
    if (!rights.files || (!assistant && !at?.product)) return;
    leave();
    const ticket = revision;
    at.tab ||= 'files';
    at.path ??= '';
    header();
    $('artifact').innerHTML = blank(f.loading);
    try {
      const available = assistant ? await read('projects', { assistant }) : null;
      if (ticket !== revision) return;
      projects = available;
      const chosen = at.project ? projects?.items.find((p) => p.space.project === at.project) : projects?.items[0];
      if (chosen && assistant) {
        if (chosen.space.assistant !== assistant) throw Error('stale');
        space = chosen.space;
        at.project = space.project;
        writable = chosen.writable;
      } else if (!at.product || at.tab !== 'doc') {
        if (at.project) throw Error('stale');
        return setContent(blank(f.none), f.project);
      }
      ctx.save();
      if (at.tab === 'files') {
        if (!space) throw Error('stale');
        const listing = await read('list', {
          ...space,
          path: at.path,
          query: at.query || '',
          offset: at.offsets?.at(-1) || 0,
        });
        if (ticket !== revision) return;
        page = listing;
        return showList();
      }
      const file = at.product?.file || at.entry;
      if (!file) return showDoc();
      const mime = imageType(file.path);
      if (mime || at.product) {
        const bytes = await bytesFor(ticket);
        if (ticket !== revision || !bytes) return;
        if (mime) objectUrl = URL.createObjectURL(new Blob([bytes], { type: mime }));
        else if (projects && bytes.length <= projects.max_preview && !bytes.includes(0)) {
          try {
            fileText = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
          } catch {
            fileText = null;
          } // Binary delivery: offer the verified original.
        }
      } else {
        try {
          const preview = await read('preview', fileArgs());
          if (ticket !== revision) return;
          fileText = preview.text;
        } catch (e) {
          if (ticket !== revision) return;
          if (!['content', 'budget'].includes(code(e))) throw e;
        }
      }
      showDoc();
    } catch (e) {
      if (ticket !== revision) return;
      const copy = at.edit == null ? '' : '<pre class="detail">' + h(at.edit) + '</pre>';
      setContent(
        '<div class="scroll panelPage"><p>' +
          h(at.edit != null && code(e) === 'stale' ? f.stale : message(e)) +
          '</p>' +
          action('fs.refresh', f.reload, 'button') +
          action('fs.reset', f.choose, 'button') +
          copy +
          '</div>',
        f.project,
      );
    }
  }
  function canReplace() {
    if (at.edit == null) return true;
    if (!window.confirm(f.dirty)) return false;
    delete at.edit;
    return true;
  }
  async function openProduct(product: Delivery) {
    if (!canReplace()) return;
    Object.assign(at, { product, tab: 'doc', docScroll: 0 });
    closeModal();
    ctx.open();
    await load();
  }
  async function browse(path: string, query = '') {
    Object.assign(at, { path, query, tab: 'files', offsets: [], filesScroll: 0 });
    await load();
  }
  async function transfer(file: File, dest: Folder, ticket: number, progress: (text: string) => void) {
    const bytes = new Uint8Array(await file.arrayBuffer());
    const request = {
      ...dest,
      name: file.name,
      request: nonce(),
      size: bytes.length,
      digest: await sha(bytes),
    };
    let offset = 0;
    while (ticket === revision) {
      const chunk = bytes.subarray(offset, offset + 131072);
      progress(f.progress + ' · ' + size(offset) + ' / ' + size(bytes.length));
      const result = await write('upload', { ...request, offset, bytes: Array.from(chunk) });
      if (result.file) {
        if (result.file.digest !== request.digest) throw Error('integrity');
        return result.file;
      }
      if (!chunk.length || result.offset !== offset + chunk.length) throw Error('integrity');
      offset = result.offset;
    }
    throw Error('stale');
  }
  async function upload(file: File | undefined) {
    if (!file || uploading || !projects) return;
    if (file.size > projects.max_input) return notify(f.limit);
    const ticket = revision;
    uploading = true;
    try {
      await transfer(file, folder(), ticket, (info) => ($('path').textContent = info));
      notify(f.done);
      if (ticket === revision) await load();
    } finally {
      uploading = false;
      if (ticket === revision) $('path').textContent = '/' + at.path;
      if (ctx.native) window.dispatchEvent(new Event('dalapp-file-finished'));
    }
  }

  async function offer(file: File) {
    if (!file || uploading || !assistant) throw Error('oneFile');
    const owner = assistant;
    const ticket = revision,
      draft = ctx.checkAttach();
    modal(f.attach, '<p id="choosing">' + f.loading + '</p>');
    const loading = $('choosing');
    const available = await read('projects', { assistant });
    if (!loading.isConnected) return;
    if (ticket !== revision || draft !== ctx.checkAttach()) throw Error('stale');
    if (file.size > available.max_input) {
      loading.textContent = f.limit;
      return;
    }
    const items = available.items.filter((p) => p.writable);
    if (!items.length) throw Error('destination');
    modal(
      f.attach,
      '<p>' +
        h(file.name) +
        ' · ' +
        size(file.size) +
        '</p><p>' +
        pc.copy +
        '</p><label class="pc-field">' +
        f.project +
        '<select id="copyTo">' +
        items
          .map(
            (item, i) =>
              '<option value="' +
              i +
              '" ' +
              (item.space.project === at.project ? 'selected' : '') +
              '>' +
              h(item.name) +
              '</option>',
          )
          .join('') +
        '</select></label><p id="copyState" role="status"></p><div class="actions">' +
        action('fs.copy', pc.sendFile, 'button primary') +
        '</div>',
    );
    const select = $('copyTo');
    copyActions.set(select, async () => {
      if (ticket !== revision || draft !== ctx.checkAttach()) throw Error('stale');
      const target = items[Number(select.value)].space;
      if (target.assistant !== owner) throw Error('stale');
      const progress = $('copyState');
      const accept = $('dialogBody').querySelector<HTMLButtonElement>('[data-do="fs.copy"]');
      if (!accept) throw Error('stale');
      let copied = false;
      uploading = accept.disabled = select.disabled = true;
      try {
        const { directory } = await read('list', { ...target, path: '', query: '', offset: 0 });
        if (ticket !== revision || draft !== ctx.checkAttach()) throw Error('stale');
        const saved = await transfer(
          file,
          { ...target, directory },
          ticket,
          (info) => (progress.textContent = info),
        );
        copied = true;
        progress.textContent = f.uploaded;
        if (ticket !== revision || draft !== ctx.checkAttach()) throw Error('stale');
        closeModal();
        ctx.attach({ file: { ...target, entry: { path: saved.path, id: saved.id } }, snapshot: true });
        notify(f.uploaded);
        if (at.tab === 'files' && at.project === target.project && ctx.mode() !== 'chat') await load();
      } catch (e) {
        if (!copied) {
          progress.textContent = '';
          if (!['uncertain', 'stale', 'integrity'].includes(code(e)))
            accept.disabled = select.disabled = false;
        }
        throw e;
      } finally {
        uploading = false;
      }
    });
  }
  if (ctx.native) {
    const thread = $('thread');
    const hover = (on: boolean) => {
      if (on) thread.dataset.drop = pc.drop;
      else delete thread.dataset.drop;
    };
    document.addEventListener('dragover', (event) => {
      if (!event.dataTransfer?.types.includes('Files')) return;
      event.preventDefault();
      const valid = !$('dialog').open && Boolean(assistant) && event.target instanceof Node && thread.contains(event.target);
      event.dataTransfer.dropEffect = valid ? 'copy' : 'none';
      hover(valid);
    });
    document.addEventListener('dragleave', (e) => {
      if (!e.relatedTarget) hover(false);
    });
    document.addEventListener('drop', (e) => {
      hover(false);
      if (!e.dataTransfer?.types.includes('Files')) return;
      e.preventDefault();
      if ($('dialog').open || !(e.target instanceof Node) || !thread.contains(e.target)) return;
      const files = e.dataTransfer.files;
      if (files.length !== 1 || e.dataTransfer.items[0]?.webkitGetAsEntry()?.isDirectory)
        return notify(message(Error('oneFile')));
      offer(files[0]).catch(ctx.error);
    });
  }

  async function command(verb: string, id: string) {
    if (uploading) return notify(f.uploading);
    const ticket = revision;
    switch (verb) {
      case 'local': {
        ctx.checkAttach();
        const input = document.createElement('input');
        input.type = 'file';
        input.onchange = () => {
          if (input.files?.length && ticket === revision && ctx.route()?.assistant === assistant)
            offer(input.files[0]).catch(ctx.error);
        };
        input.click();
        return;
      }
      case 'copy':
        return copyActions.get($('copyTo'))?.();
      case 'fileList':
        closeModal();
        return ctx.changeMode('split', true);
      case 'tab':
        if (id !== 'files' && id !== 'doc') throw Error('invalid');
        at.tab = id;
        return load();
      case 'refresh':
        return load();
      case 'reset':
        if (!canReplace()) return;
        Object.assign(at, { project: null, entry: null, product: null });
        return browse('');
      case 'project':
        if (!projects) throw Error('stale');
        return modal(
          f.choose,
          projects.items
            .map((item, i) =>
              row(
                'fs.pick',
                'folder',
                item.name,
                item.writable ? f.write : f.read,
                String(i),
                item.space.project === at.project,
              ),
            )
            .join(''),
        );
      case 'pick':
        if (!projects) throw Error('stale');
        if (!canReplace()) return;
        closeModal();
        Object.assign(at, { project: projects.items[Number(id)].space.project, entry: null, product: null });
        return browse('');
      case 'up':
        return browse(at.query ? at.path || '' : (at.path || '').split('/').slice(0, -1).join('/'));
      case 'open': {
        if (!page) throw Error('stale');
        const entry = page.entries[Number(id)];
        if (entry.directory) return browse(entry.key.path);
        if (!canReplace()) return;
        Object.assign(at, { entry: entry.key, tab: 'doc', product: null, docScroll: 0 });
        return load();
      }
      case 'next':
        if (page?.next == null) throw Error('stale');
        (at.offsets ??= []).push(page.next);
        at.filesScroll = 0;
        return load();
      case 'prev':
        at.offsets?.pop();
        at.filesScroll = 0;
        return load();
      case 'search':
      case 'folder':
        return modal(
          verb === 'search' ? f.search : f.folder,
          '<label class="field"><input id="fileValue" value="' +
            h(verb === 'search' ? at.query || '' : '') +
            '" placeholder="' +
            (verb === 'search' ? f.search : f.name) +
            '"></label><div class="actions">' +
            action('fs.apply', auth.confirm, 'button primary', '', verb) +
            '</div>',
        );

      case 'apply': {
        const name = $('fileValue').value;
        if (id === 'search') {
          closeModal();
          return browse(at.path || '', name.trim());
        }
        await write('folder', { ...folder(), name });
        if (ticket !== revision) return;
        closeModal();
        return load();
      }
      case 'upload': {
        const picker = document.createElement('input');
        picker.type = 'file';
        picker.onchange = () => {
          if (ticket === revision) upload(picker.files?.[0]).catch(ctx.error);
        };
        picker.click();
        return;
      }
      case 'download': {
        const bytes = await bytesFor(ticket);
        const file = at.product?.file || at.entry;
        if (bytes && file && ticket === revision) download(file, bytes);
        return;
      }
      case 'attach':
        ctx.attach({ file: fileArgs(), snapshot: true });
        return;
      case 'quote': {
        const file = fileArgs();
        const text = await read('quote', file);
        if (ticket === revision) ctx.attach({ file, text });
        return;
      }
      case 'edit':
        if (fileText == null) throw Error('stale');
        at.edit = fileText;
        ctx.save();
        showDoc();
        $('fileEditor').focus();
        return;
      case 'discard':
        if (canReplace()) {
          ctx.save();
          showDoc();
        }
        return;
      case 'save': {
        const text = at.edit,
          editor = $('fileEditor');
        if (text == null) throw Error('stale');
        editor.readOnly = true;
        try {
          const saved = await write('save', { ...fileArgs(), text });
          if (ticket !== revision) return;
          at.entry = { id: saved.id, path: saved.path };
          delete at.edit;
          ctx.save();
          notify(f.saved);
          return load();
        } finally {
          editor.readOnly = false;
        }
      }
    }
  }
  return {
    bind,
    header,
    load,
    command,
    openProduct,
    editing: () => at?.edit != null,
    uploading: () => uploading,
  };
}
