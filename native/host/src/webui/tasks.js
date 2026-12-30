import { $, h, action, row, modal, closeModal, notify, avatar, icon } from './view.js';
import { sha, download } from './workspace.js';
import { jobs as j, word as w, pc, phase, fileWords as f } from './strings.js';

const headline = (text) => '<div class="list-heading">' + h(text) + '</div>';
const itemKey = (item) => String(item.run) + ':' + (item.operation || item.ticket?.revision || '');
const field = (title, content) => '<h4>' + h(title) + '</h4><pre class="detail">' + h(content) + '</pre>';
const text = (value) => (typeof value === 'string' ? value : JSON.stringify(value, null, 2));
const kind = (detail) =>
  detail.Publish
    ? j.send
    : detail.Execute
      ? j.run
      : detail.Delegate
        ? j.new
        : detail.file || detail.large
          ? j.write
          : detail.reply || detail.parts
            ? j.reply
            : j.tool;
const inspect = (id, label, size) =>
  action('part', icon('file', 15) + h(label) + ' · ' + h(size) + ' B', 'menuRow', f.preview, String(id)) +
  '<div id="part-' +
  id +
  '"></div>';
function details(a, ctx) {
  const d = a.detail;
  if (d.Publish) {
    const { room, text: body, parts, mentions } = d.Publish;
    return (
      field(j.send, ctx.room(room)) +
      field(w.group, body) +
      mentions.map((id) => '@' + h(ctx.name(id))).join(' ') +
      parts.map((p) => field(j.reply, p.file?.path || p.text || '')).join('')
    );
  }
  if (d.Execute)
    return (
      field(j.run, d.Execute.instruction) +
      (d.Execute.workspace ? field(w.access, d.Execute.workspace.name) : '')
    );
  if (d.Delegate)
    return field(j.to, ctx.name(d.Delegate.target)) + field(j.instructions, d.Delegate.instruction);
  if (d.large)
    return (
      field(j.write, d.large.project + ' / ' + d.large.path) +
      (d.large.previous ? inspect('before', j.before, d.large.previous.size) : '') +
      inspect('after', j.after, d.large.after_bytes)
    );
  if (d.parts)
    return (
      field(
        j.to,
        d.recipient.group ? ctx.room(d.recipient.group) : d.recipient === 'private' ? w.private : j.works,
      ) + d.parts.map((p) => inspect(p.position, p.path || j.reply, p.bytes)).join('')
    );
  if (d.file)
    return (
      field(j.write, d.file.project + ' / ' + d.file.path) +
      (d.file.before ? field(j.before, d.file.before.text) : '') +
      field(j.after, d.file.after)
    );
  if (d.reply)
    return d.reply
      .map((p, index) => (p.file ? inspect(index, p.file.path, p.file.size) : field(j.reply, p.text)))
      .join('');
  if (d.unavailable) return field(j.tool, w.different);
  const command = d.command;
  return (
    (command
      ? field(j.tool, command.name) + field(pc.location, command.folder) + field(pc.script, command.script)
      : field(j.tool, d.call.name)) + field(j.command, text(d.call.arguments))
  );
}

export function tasks(ctx) {
  const { read, write, rights } = ctx;
  let approvals = [],
    snapshot = null,
    loading = 0;
  const lists = new Map();
  const requests = (people) => [
    ...people.map((p) => ['a:' + p.id, 'works', { assistant: p.id }]),
    ['active', 'tasks', { active: true }],
    ['finished', 'tasks', { active: false }],
  ];
  async function refresh(people, opened) {
    const seq = ++loading;
    if (rights.review) {
      const current = await read('approvals');
      if (seq !== loading) return;
      approvals = current;
    }
    if (opened && rights.tasks) {
      // Limit simultaneous requests so the chat and phone can still use the host.
      const queue = requests(people);
      async function next() {
        while (queue.length && seq === loading) {
          const [id, op, args] = queue.shift();
          const data = await read(op, args);
          if (seq !== loading) return;
          const prev = lists.get(id);
          const same = prev && JSON.stringify(data) === prev.first;
          if (!same) lists.set(id, { op, args, ...data, first: JSON.stringify(data) });
        }
      }
      await Promise.all([next(), next()]);
    }
  }
  function marker(run) {
    const found = approvals.filter((a) => a.run === run);
    return found
      .map(
        (a) =>
          '<section class="approval"><div class="destination"><p>' +
          kind(a.detail) +
          '</p></div>' +
          action('review', j.detail, 'button', '', itemKey(a)) +
          '</section>',
      )
      .join('');
  }
  function list(match) {
    let result = '';
    const cards = approvals
      .filter((a) => match(ctx.name(a.assistant) + kind(a.detail)))
      .map((a) => row('review', 'shield', kind(a.detail), ctx.name(a.assistant), itemKey(a)))
      .join('');
    if (cards) result = headline(j.approvals) + cards;
    if (rights.tasks) {
      if (rights.send && ctx.people().length) result += row('commission', 'plus', j.new);
      for (const [id] of requests(ctx.people())) {
        const page = lists.get(id);
        if (!page) continue;
        const works = page.op === 'works';
        let body = '';
        for (const item of page.items) {
          const name = ctx.name(item.assistant);
          if (!match(name + item.title + (item.instruction || ''))) continue;
          const label = phase[item.phase || item.status] || (item.active ? j.active : j.completed);
          const key = works ? String(item.id) : String(item.run);
          body += action(
            works ? 'work' : 'scheduled',
            avatar(item.assistant, 34) +
              '<span class="lines"><span class="row"><b class="ellipsis">' +
              h(item.title || item.instruction) +
              '</b></span><span class="ellipsis snippet">' +
              h(name) +
              ' · ' +
              h(label) +
              '</span></span>',
            'contact' + (works && item.id === ctx.route()?.id ? ' active' : ''),
            j.open,
            key,
          );
        }
        if (page.more) body += action('more-tasks', j.more, 'link', '', id);
        if (body)
          result +=
            headline(
              works
                ? j.works + ' · ' + ctx.name(page.args.assistant)
                : j.timers + ' · ' + (id === 'active' ? j.active : j.completed),
            ) + body;
      }
    }
    return result || '<p class="noMatch">' + j.empty + '</p>';
  }

  async function command(verb, id) {
    switch (verb) {
      case 'more-tasks': {
        const page = lists.get(id);
        if (!page?.more) return;
        const cursor = page.more;
        const data = await read(page.op, { ...page.args, before: cursor });
        if (page !== lists.get(id) || page.more !== cursor) throw Error('stale');
        page.items.push(...data.items);
        page.more = data.more;
        ctx.roster();
        return;
      }
      case 'work':
      case 'scheduled': {
        const work = verb === 'work';
        const found = Array.from(lists.values())
          .filter((p) => (p.op === 'works') === work)
          .flatMap((p) => p.items)
          .find((it) => String(work ? it.id : it.run) === id);
        if (!found) throw Error('stale');
        if (work) return ctx.go({ assistant: found.assistant, id: found.id });
        modal(
          found.title,
          field(ctx.name(found.assistant), found.instruction) +
            (found.answer ? field(phase[found.status] || j.completed, found.answer) : '') +
            marker(found.run),
        );
        return;
      }
      case 'review': {
        const item = approvals.find((a) => itemKey(a) === id);
        if (!item) throw Error('stale');
        snapshot = item;
        return modal(
          ctx.name(item.assistant) + ' · ' + j.detail,
          details(item, ctx) +
            '<div class="actions row">' +
            action('decision', j.deny, 'button', '', 'no') +
            (item.detail.unavailable ? '' : action('decision', j.allow, 'button primary', '', 'yes')) +
            '</div>',
        );
      }

      case 'part': {
        const { detail: d, ...ref } = snapshot;
        const panel = $('part-' + id);
        const index = Number(id);
        const content = d.large
          ? id === 'before'
            ? d.large.previous
            : { size: d.large.after_bytes, sha256: d.large.after_sha256 }
          : d.parts?.[index] || d.reply?.[index]?.file;
        if (!content || !panel) throw Error('stale');
        const bytes = new Uint8Array(content.bytes ?? content.size);
        panel.textContent = w.load;
        let offset = 0;
        try {
          do {
            const chunk = await read('review_bytes', {
              ...ref,
              offset,
              ...(d.large ? { side: id } : { position: index }),
            });
            if (!panel.isConnected) return;
            if ((!chunk.length && offset < bytes.length) || bytes.length < offset + chunk.length)
              throw Error('integrity');
            bytes.set(chunk, offset);
            offset += chunk.length;
          } while (offset < bytes.length);
          if ((await sha(bytes)) !== (content.sha256 || content.digest)) throw Error('integrity');
          if (!panel.isConnected) return;
          panel.replaceChildren();
          if (!bytes.includes(0)) {
            try {
              const pre = document.createElement('pre');
              pre.className = 'detail';
              pre.textContent = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
              panel.append(pre);
            } catch {
              panel.textContent = f.binary;
            }
          } else panel.textContent = f.binary;
          const button = document.createElement('button');
          button.className = 'button';
          button.textContent = f.download;
          button.onclick = () => download({ path: content.path || d.large?.path || 'reply.txt' }, bytes);
          panel.append(button);
        } catch (e) {
          panel.replaceChildren();
          throw e;
        }
        return;
      }
      case 'decision': {
        if (!snapshot) throw Error('stale');
        const { detail, ...ref } = snapshot;
        if (!approvals.some((a) => itemKey(a) === itemKey(ref))) throw Error('stale');
        await write('decide', { ...ref, allow: id === 'yes' });
        snapshot = null;
        closeModal();
        notify(j.done);
        return ctx.refresh();
      }
      case 'commission': {
        const pending = ctx.store.queued.get('new');
        if (pending) {
          return modal(
            w.pending,
            field(pending.body.title, pending.body.text) +
              action('verify-job', w.check, 'button') +
              action('retry-job', w.sendAgain, 'button'),
          );
        }
        const options = ctx
          .people()
          .map(
            (p) =>
              '<option value="' +
              h(p.id) +
              '"' +
              (p.id === ctx.route()?.assistant ? ' selected' : '') +
              '>' +
              h(p.name) +
              '</option>',
          )
          .join('');
        return modal(
          j.new,
          '<p>' +
            j.hint +
            '</p><label class="field">' +
            j.to +
            '<span class="combo"><select id="assignee">' +
            options +
            '</select>' +
            icon('down', 15) +
            '</span></label>' +
            '<label class="field">' +
            j.title +
            '<input id="jobName"></label><label class="field">' +
            j.instructions +
            '<textarea id="jobText" rows="5"></textarea></label><div class="actions">' +
            action('start-job', j.create, 'button primary') +
            '</div>',
        );
      }
      case 'start-job':
      case 'verify-job':
      case 'retry-job': {
        let assistant, result;
        if (verb === 'start-job') {
          assistant = $('assignee').value;
          const title = $('jobName').value.trim(),
            text = $('jobText').value.trim();
          if (!title || !text) throw Error('invalid');
          const { selection, policy, ready, model } = await read('dialog', { assistant });
          if (!ready) return notify(w.needModel);
          if (!$('jobText') || !confirm(ctx.name(assistant) + ' · ' + model + '\n' + j.hint)) return;
          result = await ctx.store.send('new', 'commission', { assistant, title, text, selection, policy });
        } else {
          assistant = ctx.store.queued.get('new')?.body.assistant;
          if (!assistant) throw Error('stale');
          if (verb === 'retry-job' && !confirm(w.resend)) return;
          result = await ctx.store.reconcile('new', verb === 'retry-job');
          if (!result) throw Error('pending');
        }
        closeModal();
        return ctx.go({ assistant, id: result });
      }
    }
  }
  async function openRun({ run, review }) {
    const item = approvals.find((a) => a.run === run);
    if (review && item) return command('review', itemKey(item));
    for (const page of lists.values()) {
      const hit = page.items.find((i) => i.run === run);
      if (hit)
        return page.op === 'works' ? command('work', String(hit.id)) : command('scheduled', String(run));
    }
    if (review) notify(j.done);
  }
  return { refresh, list, command, openRun, marker, pending: () => approvals.length };
}
