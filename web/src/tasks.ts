import type { Common } from './port.js';
import type { Activation, Person, Approval, ApprovalRef, ApprovalDetail, Task, Tasks, WorkHead, Works, TasksInput, WorksInput } from './generated/web.js';

type Request = [string, 'works', WorksInput] | [string, 'tasks', TasksInput];
type Page = { first: string } & (
  | ({ op: 'works'; args: WorksInput } & Works)
  | ({ op: 'tasks'; args: TasksInput } & Tasks)
);
import { $, find, h, action, row, modal, closeModal, notify, avatar, icon } from './view.js';
import { sha, download } from './workspace.js';
import { message, reviewFields, jobs as j, word as w, pc, phase, fileWords as f } from './strings.js';

const headline = (text: string) => '<div class="list-heading">' + h(text) + '</div>';
const itemKey = (item: ApprovalRef) => String(item.run) + ':' + (item.operation || item.ticket?.revision || '');
const field = (title: string, content?: string) => '<h4>' + h(title) + '</h4><pre class="detail">' + h(content) + '</pre>';
const kind = (detail: ApprovalDetail) =>
  detail.unavailable ? j.detail : detail.Publish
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
const inspect = (id: number | string, label: string, size: number) =>
  action('part', icon('file', 15) + h(label) + ' · ' + h(size) + ' B', 'menuRow', f.preview, String(id)) +
  '<div id="part-' +
  id +
  '"></div>';
function recipient(d: ApprovalDetail, ctx: Common) {
  const to = d.recipient;
  if (to?.private) return w.private;
  if (to?.group != null) return `${ctx.room(to.group)} · #${to.group}`;
  if (to?.work != null) return `${j.works} #${to.work}`;
  if (to?.scheduled != null) return `${j.timers} #${to.scheduled}`;
  if (to?.delegated != null) return `${j.delegated} #${to.delegated}`;
  return j.recipientUnknown;
}
const project = (shared: boolean) => shared ? j.sharedProject : j.privateResource;
function details(a: Approval, ctx: Common) {
  const d = a.detail;
  if (d.unavailable) return field(j.detail, j.unavailable);
  if (d.Publish) {
    const { room, text: body, parts, mentions } = d.Publish;
    return (
      field(j.send, `${ctx.room(room)} · #${room}`) +
      field(j.author, ctx.name(d.Publish.author)) +
      field(j.roomReply, `#${d.Publish.reply_to}`) +
      (d.Publish.recovered ? headline(j.restored) : '') +
      field(w.group, body) +
      mentions.map((id) => '@' + h(ctx.name(id))).join(' ') +
      parts.map((p) => field(j.reply, p.file?.path || p.text || '')).join('')
    );
  }
  if (d.Execute) {
    const space = d.Execute.workspace;
    const access = space?.access === 'write' ? f.write : space?.access === 'read' ? f.read :
      space?.access === 'none' ? j.noAccess : j.unknownAccess;
    return field(`${j.run} #${d.Execute.plan}`, d.Execute.instruction) +
      (space ? field(project(space.shared), `${space.name} · ${access} · r${space.revision} · ${space.id}`) : '');
  }
  if (d.Delegate)
    return field(j.to, ctx.name(d.Delegate.target)) +
      field(`${d.Delegate.follow ? j.follow : j.new} #${d.Delegate.receipt}`, d.Delegate.instruction);
  if (d.large)
    return (
      field(project(d.large.shared), d.large.project) + field(j.write, d.large.path) +
      (d.large.previous ? inspect('before', j.before, d.large.previous.size) : '') +
      inspect('after', j.after, d.large.after_bytes)
    );
  if (d.parts)
    return (
      field(j.to, recipient(d, ctx)) + d.parts.map((p) => inspect(p.position,
        p.path ? `${p.project} / ${p.path} · r${p.revision}` : j.reply, p.bytes)).join('')
    );
  if (d.file)
    return (
      field(project(d.file.shared), d.file.project) + field(j.write, d.file.path) +
      (d.file.before ? field(j.before, d.file.before.text) : '') +
      field(j.after, d.file.after)
    );
  if (d.reply)
    return field(j.to, recipient(d, ctx)) + d.reply
      .map((p, index) => (p.file ? inspect(index, p.file.path, p.file.size) : field(j.reply, p.text)))
      .join('');
  if (!d.call) return field(j.tool, w.different);
  const command = d.command;
  return (
    (command
      ? field(j.tool, command.name) + field(pc.location, command.folder) + field(pc.script, command.script)
      : field(j.tool, d.call.name)) +
    (d.resources || []).map((r) => field(r.shared ? j.sharedResource : j.resource, `${r.name} · r${r.revision} · ${r.id}`)).join('') +
    d.call.facts.map(({ field: key, value }) => value ? field(reviewFields[key], value) : headline(reviewFields[key])).join('') +
    field(j.command, d.call.arguments)
  );
}

export function tasks(ctx: Common) {
  const { read, write, rights } = ctx;
  let approvals: Approval[] = [],
    snapshot: Approval | null = null,
    loading = 0;
  const lists = new Map<string, Page>();
  const reviewed = new Map<string, string>();
  function requiredParts(detail: ApprovalDetail): string[] {
    if (detail.large) return (detail.large.previous ? ['before'] : []).concat('after');
    if (detail.parts) return detail.parts.map((part) => String(part.position));
    if (detail.reply) return detail.reply.flatMap((part, index) => part.file ? [String(index)] : []);
    return [];
  }
  function updateDecision(detail: ApprovalDetail) {
    const complete = requiredParts(detail).every((id) => reviewed.has(id));
    const allow = find('reviewAllow');
    if (allow instanceof HTMLButtonElement) allow.disabled = !complete;
    const hint = find('reviewHint');
    if (hint) hint.hidden = complete;
  }
  const requests = (people: Person[]): Request[] => [
    ...people.map((p): Request => ['a:' + p.id, 'works', { assistant: p.id }]),
    ['active', 'tasks', { active: true }],
    ['finished', 'tasks', { active: false }],
  ];
  async function refresh(people: Person[], opened: boolean) {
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
          const request = queue.shift();
          if (!request) return;
          const [id, op, args] = request;
          const data = op === 'works'
            ? { op, args, ...await read(op, args) }
            : { op, args, ...await read(op, args) };
          if (seq !== loading) return;
          const first = JSON.stringify(data);
          if (first !== lists.get(id)?.first) lists.set(id, { ...data, first });
        }
      }
      await Promise.all([next(), next()]);
    }
  }
  function marker(run?: number | null) {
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
  function list(match: (value: string) => boolean) {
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
          const instruction = 'instruction' in item ? item.instruction : '';
          if (!match(name + item.title + instruction)) continue;
          const label = phase['phase' in item ? item.phase : item.status] || (item.active ? j.active : j.completed);
          const key = 'id' in item ? String(item.id) : String(item.run);
          body += action(
            works ? 'work' : 'scheduled',
            avatar(item.assistant, 34) +
              '<span class="lines"><span class="row"><b class="ellipsis">' +
              h(item.title || instruction) +
              '</b></span><span class="ellipsis snippet">' +
              h(name) +
              ' · ' +
              h(label) +
              '</span></span>',
            'contact' + ('id' in item && item.id === ctx.route()?.id ? ' active' : ''),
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

  async function command(verb: string, id: string) {
    switch (verb) {
      case 'more-tasks': {
        const page = lists.get(id);
        if (!page?.more) return;
        const cursor = page.more;
        if (page.op === 'works') {
          const data = await read(page.op, { ...page.args, before: page.more });
          if (page !== lists.get(id) || page.more !== cursor) throw Error('stale');
          page.items.push(...data.items);
          page.more = data.more;
        } else {
          const data = await read(page.op, { ...page.args, before: page.more });
          if (page !== lists.get(id) || page.more !== cursor) throw Error('stale');
          page.items.push(...data.items);
          page.more = data.more;
        }
        ctx.roster();
        return;
      }
      case 'work':
      case 'scheduled': {
        const work = verb === 'work';
        const found = Array.from(lists.values())
          .filter((p) => (p.op === 'works') === work)
          .flatMap<Task | WorkHead>((p) => p.items)
          .find((it) => String('id' in it ? it.id : it.run) === id);
        if (!found) throw Error('stale');
        if ('id' in found) return ctx.go({ assistant: found.assistant, id: found.id });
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
        reviewed.clear();
        snapshot = item;
        const needsReview = requiredParts(item.detail).length > 0;
        return modal(
          ctx.name(item.assistant) + ' · ' + j.detail,
          details(item, ctx) +
            (needsReview ? '<p id="reviewHint" role="status">' + h(j.inspectAll) + '</p>' : '') +
            '<div class="actions row">' +
            action('decision', j.deny, 'button', '', 'no') +
            (item.detail.unavailable ? '' : action('decision', j.allow, 'button primary', '', 'yes',
              'id="reviewAllow"' + (needsReview ? ' disabled' : ''))) +
            '</div>',
        );
      }

      case 'part': {
        if (!snapshot) throw Error('stale');
        const { detail: d, inline, ...ref } = snapshot;
        const panel = find('part-' + id);
        const index = Number(id);
        const content = d.large
          ? id === 'before'
            ? d.large.previous
            : { size: d.large.after_bytes, sha256: d.large.after_sha256 }
          : d.parts?.find((part) => part.position === index) || d.reply?.[index]?.file;
        if (!content || !panel) throw Error('stale');
        if (panel.getAttribute('aria-busy') === 'true') return;
        reviewed.delete(id);
        updateDecision(d);
        panel.setAttribute('aria-busy', 'true');
        panel.textContent = w.load;
        let offset = 0;
        try {
          const bytes = new Uint8Array('bytes' in content ? content.bytes : content.size);
          do {
            const chunk = await read('review_bytes', {
              ...ref,
              offset,
              ...(d.large ? { side: id === 'before' ? 'before' : 'after' } : { position: index }),
            });
            if (!panel.isConnected) return;
            if ((!chunk.length && offset < bytes.length) || bytes.length < offset + chunk.length)
              throw Error('reviewIntegrity');
            bytes.set(chunk, offset);
            offset += chunk.length;
          } while (offset < bytes.length);
          const digest = await sha(bytes);
          if (digest !== ('sha256' in content ? content.sha256 : content.digest)) throw Error('reviewIntegrity');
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
          button.onclick = () => download({ path: ('path' in content && content.path) || d.large?.path || 'reply.txt' }, bytes);
          panel.append(button);
          reviewed.set(id, digest);
          updateDecision(d);
        } catch (e) {
          if (panel.isConnected) panel.textContent = message(e);
        } finally {
          panel.removeAttribute('aria-busy');
        }
        return;
      }
      case 'decision': {
        if (!snapshot) throw Error('stale');
        const { detail, inline, ...ref } = snapshot;
        const current = approvals.find((a) => itemKey(a) === itemKey(ref));
        if (!current || JSON.stringify(current) !== JSON.stringify(snapshot)) throw Error('stale');
        const allow = id === 'yes';
        if (allow && (detail.unavailable || !find('reviewAllow') || !$('dialog').open)) throw Error('stale');
        const verified = allow ? requiredParts(detail).map((part) => {
          const digest = reviewed.get(part);
          if (!digest) throw Error('reviewIntegrity');
          return digest;
        }) : [];
        await write('decide', { ...ref, allow, ...(verified.length ? { verified } : {}) });
        snapshot = null;
        closeModal();
        notify(j.done);
        return ctx.refresh();
      }
      case 'commission': {
        const pending = ctx.store.queued.get('new');
        if (pending?.op === 'commission') {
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
          if (!find('jobText') || !confirm(ctx.name(assistant) + ' · ' + model + '\n' + j.hint)) return;
          result = await ctx.store.send('new', 'commission', { assistant, title, text, selection, policy });
        } else {
          const draft = ctx.store.queued.get('new');
          assistant = draft?.op === 'commission' ? draft.body.assistant : undefined;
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
  async function openRun({ run, review }: Activation) {
    const item = approvals.find((a) => a.run === run);
    if (review && item) return command('review', itemKey(item));
    for (const page of lists.values()) {
      const hit = page.items.find((i) => i.run === run);
      if (hit)
        return 'id' in hit ? command('work', String(hit.id)) : command('scheduled', String(run));
    }
    if (review) notify(j.done);
  }
  return { refresh, list, command, openRun, marker, pending: () => approvals.length };
}
