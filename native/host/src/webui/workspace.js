import { $, h, icon, action, tool, row, modal, closeModal, notify } from './view.js';
import { auth, pc, fileWords as f, message } from './strings.js';

const base = (path) => path.split('/').at(-1);
const size = (bytes) =>
  bytes < 1024
    ? bytes + ' B'
    : bytes < 1048576
      ? Math.ceil(bytes / 1024) + ' KiB'
      : (bytes / 1048576).toFixed(1) + ' MiB';
export const nonce = () => crypto.randomUUID().replaceAll('-', '');
export async function sha(bytes) {
  const hash = await crypto.subtle.digest('SHA-256', bytes);
  return Array.from(new Uint8Array(hash), (b) => b.toString(16).padStart(2, '0')).join('');
}
export function download(file, bytes) {
  const link = document.createElement('a');
  link.href = URL.createObjectURL(new Blob([bytes], { type: 'application/octet-stream' }));
  link.download = base(file.path);
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 30000);
}
const imageType = (path) =>
  ({ png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', webp: 'image/webp', gif: 'image/gif' })[
    path.split('.').at(-1).toLowerCase()
  ];
function blank(note) {
  return '<div class="blank"><p>' + h(note) + '</p></div>';
}

export function workspace(ctx) {
  const { read, write, rights } = ctx;
  let assistant,
    at,
    revision = 0,
    projects,
    space,
    writable,
    page,
    fileText,
    data,
    objectUrl;
  let uploading = false;
  function leave() {
    revision++;
    if (objectUrl) URL.revokeObjectURL(objectUrl);
    objectUrl = data = fileText = page = projects = space = null;
    $('artifact').replaceChildren();
    $('path').replaceChildren();
  }
  function bind(id, scene) {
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
  const folder = () => ({ ...space, directory: page.directory });
  function fileArgs() {
    const p = at.product;
    return p
      ? {
          assistant: p.assistant,
          id: p.id,
          room: p.room,
          post: p.post,
          run: p.run,
          position: p.position,
          attachment: p.attachment,
          digest: p.file.digest,
        }
      : { ...space, entry: at.entry };
  }
  function setContent(html, path, info = '') {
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
    if ($('workScroll')) {
      $('workScroll').scrollTop = at[at.tab + 'Scroll'] || 0;
      $('workScroll').onscroll = (e) => {
        if (e.target.isConnected && ctx.mode() !== 'chat') {
          at[at.tab + 'Scroll'] = e.target.scrollTop;
          ctx.save();
        }
      };
    }
  }
  function showList() {
    const index = projects.items.findIndex((p) => p.item.id === space.project);
    const choose = action(
      'fs.project',
      h(projects.items[index].item.name) + icon('down', 14),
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
      (page.total > (at.offsets?.at(-1) || 0) + page.entries.length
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
  async function bytesFor(ticket) {
    if (data) return data;
    const product = at.product,
      request = fileArgs();
    let file = product?.file,
      offset = 0,
      buffer;
    do {
      const op = product?.attachment
        ? product.room
          ? 'group_attachment'
          : 'attachment'
        : product
          ? 'download'
          : 'export';
      const block = await read(op, { ...request, offset });
      if (ticket !== revision) return;
      if (!file) file = block.file;
      if (!product && (block.file.id !== request.entry.id || block.file.digest !== file.digest))
        throw Error('stale');
      if (!buffer) buffer = new Uint8Array(file.size);
      const chunk = product ? block : block.bytes;
      if ((!chunk.length && file.size > offset) || chunk.length + offset > file.size)
        throw Error('integrity');
      buffer.set(chunk, offset);
      offset += chunk.length;
    } while (offset < file.size);
    if ((await sha(buffer)) !== file.digest) throw Error('integrity');
    if (ticket === revision) return (data = buffer);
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
    if ($('fileEditor')) {
      $('fileEditor').value = at.edit;
      $('fileEditor').oninput = (e) => {
        at.edit = e.target.value;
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
      const available = assistant ? await read('projects', { assistant }) : { items: [] };
      if (ticket !== revision) return;
      projects = available;
      const chosen = at.project ? projects.items.find((p) => p.item.id === at.project) : projects.items[0];
      if (chosen) {
        at.project = chosen.item.id;
        space = { assistant, project: at.project, revision: chosen.item.revision, epoch: chosen.epoch };
        writable = rights.write && chosen.access === 'write';
      } else if (!at.product || at.tab !== 'doc') {
        if (at.project) throw Error('stale');
        return setContent(blank(f.none), f.project);
      }
      ctx.save();
      if (at.tab === 'files') {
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
        if (ticket !== revision) return;
        if (mime) objectUrl = URL.createObjectURL(new Blob([bytes], { type: mime }));
        else if (bytes.length <= projects.max_preview && !bytes.includes(0)) {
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
          if (!['content', 'budget'].includes(e.message)) throw e;
        }
      }
      showDoc();
    } catch (e) {
      if (ticket !== revision) return;
      const copy = at.edit == null ? '' : '<pre class="detail">' + h(at.edit) + '</pre>';
      setContent(
        '<div class="scroll panelPage"><p>' +
          h(at.edit != null && e.message === 'stale' ? f.stale : message(e)) +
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
  async function openProduct(product) {
    if (!canReplace()) return;
    Object.assign(at, { product, tab: 'doc', docScroll: 0 });
    closeModal();
    ctx.open();
    await load();
  }
  async function browse(path, query = '') {
    Object.assign(at, { path, query, tab: 'files', offsets: [], filesScroll: 0 });
    await load();
  }
  async function transfer(file, dest, ticket, progress) {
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
  async function upload(file) {
    if (!file || uploading) return;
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

  async function offer(file) {
    if (!file || uploading) throw Error('oneFile');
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
    const items = available.items.filter((p) => p.access === 'write');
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
            ({ item }, i) =>
              '<option value="' +
              i +
              '" ' +
              (item.id === at.project ? 'selected' : '') +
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
    select.copy = async () => {
      if (ticket !== revision || draft !== ctx.checkAttach()) throw Error('stale');
      const { item, epoch } = items[Number(select.value)];
      const target = { assistant, project: item.id, revision: item.revision, epoch };
      const progress = $('copyState');
      const accept = $('dialogBody').querySelector('[data-do="fs.copy"]');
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
        if (at.tab === 'files' && at.project === item.id && ctx.mode() !== 'chat') await load();
      } catch (e) {
        if (!copied) {
          progress.textContent = '';
          if (!['uncertain', 'stale', 'integrity'].includes(e.message))
            accept.disabled = select.disabled = false;
        }
        throw e;
      } finally {
        uploading = false;
      }
    };
  }
  if (ctx.native) {
    const thread = $('thread');
    const hover = (on) => {
      if (on) thread.dataset.drop = pc.drop;
      else delete thread.dataset.drop;
    };
    document.addEventListener('dragover', (event) => {
      if (!event.dataTransfer.types.includes('Files')) return;
      event.preventDefault();
      const valid = !$('dialog').open && Boolean(assistant) && thread.contains(event.target);
      event.dataTransfer.dropEffect = valid ? 'copy' : 'none';
      hover(valid);
    });
    document.addEventListener('dragleave', (e) => {
      if (!e.relatedTarget) hover(false);
    });
    document.addEventListener('drop', (e) => {
      hover(false);
      if (!e.dataTransfer.types.includes('Files')) return;
      e.preventDefault();
      if ($('dialog').open || !thread.contains(e.target)) return;
      const files = e.dataTransfer.files;
      if (files.length !== 1 || e.dataTransfer.items[0]?.webkitGetAsEntry()?.isDirectory)
        return notify(message(Error('oneFile')));
      offer(files[0]).catch(ctx.error);
    });
  }

  async function command(verb, id) {
    if (uploading) return notify(f.uploading);
    const ticket = revision;
    switch (verb) {
      case 'local': {
        ctx.checkAttach();
        const input = document.createElement('input');
        input.type = 'file';
        input.onchange = () => {
          if (input.files.length && ticket === revision && ctx.route()?.assistant === assistant)
            offer(input.files[0]).catch(ctx.error);
        };
        input.click();
        return;
      }
      case 'copy':
        return $('copyTo').copy();
      case 'fileList':
        closeModal();
        return ctx.changeMode('split', true);
      case 'tab':
        at.tab = id;
        return load();
      case 'refresh':
        return load();
      case 'reset':
        if (!canReplace()) return;
        Object.assign(at, { project: null, entry: null, product: null });
        return browse('');
      case 'project':
        return modal(
          f.choose,
          projects.items
            .map(({ item, access }, i) =>
              row(
                'fs.pick',
                'folder',
                item.name,
                access === 'write' && rights.write ? f.write : f.read,
                String(i),
                item.id === at.project,
              ),
            )
            .join(''),
        );
      case 'pick':
        if (!canReplace()) return;
        closeModal();
        Object.assign(at, { project: projects.items[Number(id)].item.id, entry: null, product: null });
        return browse('');
      case 'up':
        return browse(at.query ? at.path : at.path.split('/').slice(0, -1).join('/'));
      case 'open': {
        const entry = page.entries[Number(id)];
        if (entry.directory) return browse(entry.key.path);
        if (!canReplace()) return;
        Object.assign(at, { entry: entry.key, tab: 'doc', product: null, docScroll: 0 });
        return load();
      }
      case 'next':
        (at.offsets ??= []).push((at.offsets.at(-1) || 0) + page.entries.length);
        at.filesScroll = 0;
        return load();
      case 'prev':
        at.offsets.pop();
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
        const name = $('fileValue').value.trim();
        if (id === 'search') {
          closeModal();
          return browse(at.path, name);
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
          if (ticket === revision) upload(picker.files[0]).catch(ctx.error);
        };
        picker.click();
        return;
      }
      case 'download': {
        const bytes = await bytesFor(ticket);
        if (bytes && ticket === revision) download(at.product?.file || at.entry, bytes);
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
