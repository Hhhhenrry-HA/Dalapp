//! Independent conversations owned by the executing assistant. Only the
//! address and title live here; all messages, effects and usage use the
//! ordinary runner's journal. A commission remains owned by its recipient.
use super::*;
use crate::chat::{Checkpoint, CompactionChoice, Record, Transcript, project_turn};
use serde::Deserialize;

const INPUT_PREFIX: &str = "work:input:";
pub(crate) fn input_key(request: &str) -> String {
    format!("{INPUT_PREFIX}{request}")
}

#[derive(serde::Serialize, Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct WorkSubmission {
    pub id: i64,
    pub expected: i64,
    pub selection: i64,
    pub policy: i64,
    pub request: String,
    pub text: String,
    pub compaction: crate::chat::CompactionChoice,
}

#[derive(serde::Serialize, Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct WorkCompression {
    pub id: i64,
    pub expected: i64,
    pub selection: i64,
    pub policy: i64,
    pub request: String,
    pub compaction: CompactionChoice,
}

#[derive(Debug, Serialize)]
pub struct WorkHead {
    pub id: i64,
    pub address: String,
    pub run: i64,
    pub title: String,
    pub assistant: String,
    pub phase: Phase,
    pub active: bool,
    pub approval: bool,
    pub handoff: Option<i64>,
    pub issuer: Option<String>,
}

#[derive(Debug, Serialize)]
pub struct WorkListing {
    pub items: Vec<WorkHead>,
    pub more: Option<i64>,
}

#[derive(Debug, Serialize)]
pub struct WorkPage {
    pub work: WorkHead,
    pub selection: i64,
    pub policy: i64,
    pub turns: Vec<Transcript>,
    pub next: Option<i64>,
    pub latest: i64,
    pub checkpoint: Option<Checkpoint>,
    pub can_compact: bool,
}

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<WorkHead> {
    let id = r.get("thread")?;
    Ok(WorkHead {
        id,
        address: crate::outbox::work_address(id),
        run: r.get("run")?,
        title: r.get("title")?,
        assistant: r.get("assistant")?,
        phase: r.get("phase")?,
        active: r.get::<_, Phase>("phase")?.running(),
        approval: r.get("approval")?,
        handoff: r.get("handoff")?,
        issuer: r.get("issuer")?,
    })
}

pub(super) fn head(db: &Connection, who: &str, id: i64, include_sent: bool) -> Result<WorkHead> {
    db.prepare_cached(
        "SELECT * FROM ch_inbox WHERE thread=?1 AND (assistant=?2 OR (?3 AND issuer=?2))",
    )?
    .query_row(params![id, who, include_sent], row)
    .optional()?
    .ok_or(Error::Missing)
}

/// A receipt identifies a particular attempt even when a later input has
/// advanced the head. Never grant write access through a historical receipt.
pub(super) fn attempt(db: &Connection, who: &str, id: i64, run: Option<i64>) -> Result<WorkHead> {
    let mut w = head(db, who, id, false)?;
    if let Some(expected) = run
        && expected != w.run
    {
        if work_thread(db, expected)? != Some(id) {
            return Err(Error::Stale);
        }
        w.run = expected;
        w.phase = work::phase(db, expected)?;
        w.active = w.phase.running();
        w.approval = false;
    }
    Ok(w)
}

pub(super) fn list(
    db: &Connection,
    who: &str,
    before: i64,
    limit: usize,
    include_sent: bool,
) -> Result<Vec<WorkHead>> {
    Ok(db
        .prepare_cached(
            "SELECT * FROM ch_inbox WHERE (assistant=?1 OR (?2 AND issuer=?1))
        AND run<?3 ORDER BY run DESC LIMIT ?4",
        )?
        .query_map(params![who, include_sent, before, limit as i64], row)?
        .collect::<rusqlite::Result<_>>()?)
}

pub(crate) fn work_thread(db: &Connection, run: i64) -> Result<Option<i64>> {
    Ok(db
        .prepare_cached("SELECT thread FROM ch_work_turns WHERE run=?")?
        .query_row([run], |r| r.get(0))
        .optional()?)
}

pub(super) fn thread(db: &Connection, run: i64) -> Result<i64> {
    work_thread(db, run)?.ok_or(Error::Missing)
}

/// A summary owns the lane while it runs. The last dialogue address, used
/// to continue the work or retrieve its answer, stays unchanged.
fn lane(db: &Connection, id: i64) -> Result<(i64, Phase)> {
    Ok(db.query_row(
        "SELECT id,phase FROM runs WHERE id=coalesce((SELECT max(run) FROM ch_work WHERE thread=?1),?1)",
        [id],
        |r| Ok((r.get(0)?, r.get(1)?)),
    )?)
}

pub(super) fn start(
    db: &Connection,
    who: &str,
    previous: Option<(i64, i64)>,
    title: Option<&str>,
    request: &str,
    text: &str,
    attached: bool,
) -> Result<WorkHead> {
    if let Some((id, expected)) = previous {
        let w = head(db, who, id, false)?;
        if w.run != expected {
            return Err(Error::Stale);
        }
        if lane(db, id)?.1.occupies_slot() {
            return Err(Error::Busy);
        }
    } else if !title.is_some_and(|s| valid(s, 1024)) {
        return Err(Error::Invalid);
    }
    let stamp = authority(db, who)?;
    let run = work::admit_in_lane(db, who, request, text, attached)?;
    register(db, run, stamp)?;
    let id = previous.map_or(run, |p| p.0);
    db.execute(
        "INSERT INTO ch_work(run,thread,title) VALUES(?,?,?)",
        params![run, id, title],
    )?;
    head(db, who, id, false)
}

pub(crate) fn queue_work(
    db: &Connection,
    who: &str,
    id: i64,
    expected: i64,
    request: &str,
    text: &str,
    attached: bool,
) -> Result<i64> {
    Ok(start(
        db,
        who,
        Some((id, expected)),
        None,
        &input_key(request),
        text,
        attached,
    )?
    .run)
}

pub(super) fn transcript(
    db: &Connection,
    work: WorkHead,
    before: i64,
    limit: usize,
) -> Result<WorkPage> {
    // 'work' was resolved from the current inbox. Its root is the oldest
    // turn, stored either in ch_work or as an accepted commission. Bound
    // the (thread,run) seek before joining any answers or tool traces.
    let sql = format!(
        "{} WHERE h.assistant=?1 AND h.scope=1 ORDER BY page.run DESC",
        Record::select(
            "(SELECT run FROM ch_work_dialogue WHERE thread=?2 AND run>?2 AND run<?3
              UNION ALL SELECT ?2 AS run WHERE ?2<?3
              ORDER BY run DESC LIMIT ?4) page CROSS JOIN chat_journal h ON h.run=page.run"
        )
    );
    let mut stmt = db.prepare_cached(&sql)?;
    let mut rows = stmt.query(params![work.assistant, work.id, before, limit as i64 + 1])?;
    let mut turns: Vec<Transcript> = vec![];
    let mut bytes = 0;
    let mut next = None;
    while let Some(r) = rows.next()? {
        if turns.len() == limit {
            next = turns.last().and_then(|t| t.version);
            break;
        }
        let mut turn = project_turn(db, Record::read(db, &work.assistant, r)?)?;
        if let Some(question) = turn.lines.first_mut()
            && let Some(request) = question.id.strip_prefix(INPUT_PREFIX)
        {
            question.id = request.to_owned();
        }
        bytes += serde_json::to_vec(&turn).map_err(|_| Error::Storage)?.len();
        if bytes > 2 << 20 && !turns.is_empty() {
            next = turns.last().and_then(|t| t.version);
            break;
        }
        turns.push(turn);
    }
    let selection = db.query_row(
        "SELECT coalesce((SELECT revision FROM chat_selection WHERE assistant=?),0)",
        [&work.assistant],
        |r| r.get(0),
    )?;
    let (policy, _, _) = crate::chat::conditions(db, &work.assistant)?;
    let (latest, phase) = lane(db, work.id)?;
    let tail = before == i64::MAX;
    let checkpoint = if tail {
        Checkpoint::latest(db, &work.assistant, Some(work.id))?
    } else {
        None
    };
    // Keep the newest exchange, including when the root is a commission.
    let can_compact = tail
        && !phase.occupies_slot()
        && work.id != work.run
        && match &checkpoint {
            None => true,
            Some(c) => db
                .prepare_cached(
                    "SELECT 1 FROM ch_work_dialogue WHERE thread=?1 AND run<?2
                     AND run>(SELECT run FROM messages WHERE seq=?3)",
                )?
                .exists(params![work.id, work.run, c.through])?,
        };
    Ok(WorkPage {
        work,
        turns,
        next,
        selection,
        policy,
        latest,
        checkpoint,
        can_compact,
    })
}

#[derive(Serialize)]
pub struct WorkHit {
    pub id: i64,
    pub run: i64,
    pub text: String,
}
pub(super) fn search(
    db: &Connection,
    who: &str,
    query: &str,
    before: i64,
    limit: usize,
) -> Result<Vec<WorkHit>> {
    let key = crate::search::literal(query)?;
    let mut stmt = db.prepare_cached(
        "SELECT q.seq,q.run
         FROM private_fts CROSS JOIN messages q ON q.seq=private_fts.rowid
         CROSS JOIN runs r ON r.id=q.run
         WHERE private_fts MATCH ('scope : w' || hex(?1) || ' AND ' || ?2)
           AND q.assistant=?1 AND q.reply=0 AND r.scope=1 AND q.run<?3
           ORDER BY private_fts.rowid DESC",
    )?;
    let mut rows = stmt.query(params![who, key, before])?;
    let query = query.to_lowercase();
    let mut hits = Vec::new();
    while let Some(row) = rows.next()? {
        let run = row.get(1)?;
        if let Some(id) = work_thread(db, run)?
            && let Some(found) = journal::fragment(db, row.get(0)?, &query)?
        {
            hits.push(WorkHit {
                id,
                run,
                text: found.text,
            });
            if hits.len() == limit {
                break;
            }
        }
    }
    Ok(hits)
}

impl Home {
    /// A work fold is scoped like a follow-up but never enters the dialogue.
    /// Claim the exact displayed lane before making a paid request.
    pub fn compact_work(
        &self,
        key: &Credential,
        target: &Target,
        input: &WorkCompression,
        installed: &[(&str, i64)],
    ) -> Result<i64> {
        let mut state = self.state()?;
        Grant::owner(&state.db, key)?;
        self.check_target(&state.db, target)?;
        if !valid(&input.request, 128) {
            return Err(Error::Invalid);
        }
        let choice = crate::chat::preference(state.device(self)?)?;
        let tx = state.db.transaction()?;
        let who = &target.assistant;
        let request = format!("work:summary:{}", input.request);
        if let Some((run, same)) = tx
            .query_row(
                "SELECT r.id, r.assistant=?2 AND w.thread=?3 AND t.manual_epoch IS ?4
                 AND t.selection=?5 AND r.policy+c.mode_revision=?6
             FROM runs r JOIN ch_work w ON w.run=r.id JOIN ch_runs c ON c.run=r.id
             JOIN chat_turns t ON t.run=r.id WHERE r.scope=1 AND r.request=?1",
                params![
                    request,
                    who,
                    input.id,
                    input.expected,
                    input.selection,
                    input.policy
                ],
                |r| Ok((r.get(0)?, r.get::<_, bool>(1)?)),
            )
            .optional()?
        {
            return if same { Ok(run) } else { Err(Error::Conflict) };
        }
        let work = head(&tx, who, input.id, false)?;
        let (latest, phase) = lane(&tx, input.id)?;
        let stamp = authority(&tx, who)?;
        let (policy, _, _) = crate::chat::conditions(&tx, who)?;
        if latest != input.expected
            || stamp.selection != input.selection
            || policy != input.policy
            || input.compaction != choice
        {
            return Err(Error::Stale);
        }
        if phase.occupies_slot() {
            return Err(Error::Busy);
        }
        work::require_transport(&tx, who, installed)?;
        let run = work::reserve_in_lane(&tx, who, &request)?;
        crate::chat::bind_turn(&tx, who, run, true)?;
        choice.bind(&tx, run)?;
        if let Some(summary) =
            crate::chat::CompactionPolicy::read(&tx, run)?.and_then(|p| p.summary)
            && !installed.contains(&(summary.service.as_str(), summary.revision))
        {
            return Err(Error::Missing);
        }
        tx.execute(
            "UPDATE chat_turns SET manual_epoch=? WHERE run=?",
            params![latest, run],
        )?;
        register(&tx, run, stamp)?;
        tx.execute(
            "INSERT INTO ch_work(run,thread) VALUES(?,?)",
            params![run, work.id],
        )?;
        tx.commit()?;
        Ok(run)
    }

    /// An owner follow-up is a new model request in the same thread. The
    /// work head, not the unrelated private history, is its concurrency token.
    pub fn continue_work(
        &self,
        key: &Credential,
        target: &Target,
        input: &WorkSubmission,
        installed: &[(&str, i64)],
    ) -> Result<i64> {
        self.continue_with_file(key, target, input, installed, None)
    }

    pub fn continue_with_file(
        &self,
        key: &Credential,
        target: &Target,
        input: &WorkSubmission,
        installed: &[(&str, i64)],
        file: Option<&crate::resources::WorkspaceFile>,
    ) -> Result<i64> {
        use crate::chat::attachments::InputFiles;
        let mut state = self.state()?;
        let files = file.map_or(InputFiles::Device(&[]), InputFiles::Workspace);
        self.continue_work_locked(&mut state, key, target, input, installed, files)
    }

    pub(crate) fn continue_work_locked(
        &self,
        state: &mut crate::home::Inner,
        key: &Credential,
        target: &Target,
        input: &WorkSubmission,
        installed: &[(&str, i64)],
        files: crate::chat::attachments::InputFiles<'_>,
    ) -> Result<i64> {
        Grant::owner(&state.db, key)?;
        self.check_target(&state.db, target)?;
        if input.request.trim().is_empty() || input.request.len() > 128 {
            return Err(Error::Invalid);
        }
        if crate::chat::input::reserved(state, &input.request)? {
            return Err(Error::Conflict);
        }
        let tx = state.db.transaction()?;
        let who = &target.assistant;
        // Only an identical retry can recover a receipt. Never advance a
        // newer head because the phone lost the first response.
        if let Some((run, same)) = tx.query_row(
            "SELECT r.id, w.thread=?2 AND r.assistant=?3 AND m.content=?4
                AND coalesce((SELECT max(run) FROM ch_work_dialogue WHERE thread=?2 AND run<r.id),?2)=?5
             FROM runs r JOIN ch_work w ON w.run=r.id JOIN messages m ON m.run=r.id AND m.reply=0
             WHERE r.scope=1 AND r.request=?1 AND r.origin=(SELECT id FROM grants WHERE scope='owner')",
            params![input_key(&input.request), input.id, who, input.text, input.expected],
            |r| Ok((r.get(0)?, r.get::<_, bool>(1)?)),
        ).optional()? {
            return if same { Ok(run) } else { Err(Error::Conflict) };
        }
        work::require_transport(&tx, who, installed)?;
        let stamp = authority(&tx, who)?;
        let (policy, _, _) = crate::chat::conditions(&tx, who)?;
        if stamp.selection != input.selection || policy != input.policy {
            return Err(Error::Stale);
        }
        let run = queue_work(
            &tx,
            who,
            input.id,
            input.expected,
            &input.request,
            &input.text,
            !files.is_empty(),
        )?;
        files.commit(self, &tx, target, run)?;
        input.compaction.bind(&tx, run)?;
        tx.commit()?;
        Ok(run)
    }

    /// A live offer becomes a receipt only once the input has actually
    /// entered the journal. A deleted work or a sibling cannot acknowledge it.
    pub fn lookup_work(
        &self,
        key: &Credential,
        target: &Target,
        id: i64,
        request: &str,
    ) -> Result<i64> {
        let state = self.state()?;
        Grant::owner(&state.db, key)?;
        self.check_target(&state.db, target)?;
        state
            .db
            .prepare_cached(
                "SELECT r.id FROM runs r JOIN ch_work w ON w.run=r.id
             WHERE r.scope=1 AND r.origin=(SELECT id FROM grants WHERE scope='owner')
             AND r.request=?1 AND r.assistant=?2 AND w.thread=?3
             UNION ALL SELECT i.run FROM chat_inputs i JOIN ch_work_turns w ON w.run=i.run
             JOIN runs r ON r.id=i.run
             WHERE i.request=?4 AND i.content IS NOT NULL AND r.assistant=?2 AND w.thread=?3",
            )?
            .query_row(
                params![input_key(request), target.assistant, id, request],
                |r| r.get(0),
            )
            .optional()?
            .ok_or(Error::Missing)
    }

    pub fn work_list(
        &self,
        key: &Credential,
        target: &Target,
        before: Option<i64>,
        limit: usize,
    ) -> Result<WorkListing> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, key)?;
        self.check_target(db, target)?;
        if !(1..=100).contains(&limit) {
            return Err(Error::Invalid);
        }
        let mut items = list(
            db,
            &target.assistant,
            before.unwrap_or(i64::MAX),
            limit + 1,
            true,
        )?;
        let more = (items.len() > limit).then(|| items[limit - 1].run);
        items.truncate(limit);
        Ok(WorkListing { items, more })
    }

    pub fn work_page(
        &self,
        key: &Credential,
        target: &Target,
        id: i64,
        before: Option<i64>,
        limit: usize,
    ) -> Result<WorkPage> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, key)?;
        self.check_target(db, target)?;
        if !(1..=100).contains(&limit) {
            return Err(Error::Invalid);
        }
        let work = head(db, &target.assistant, id, true)?;
        transcript(db, work, before.unwrap_or(i64::MAX), limit)
    }

    pub fn locate_work(
        &self,
        key: &Credential,
        target: &Target,
        id: i64,
        seq: i64,
        limit: usize,
    ) -> Result<WorkPage> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, key)?;
        self.check_target(db, target)?;
        if !(1..=100).contains(&limit) {
            return Err(Error::Invalid);
        }
        let work = head(db, &target.assistant, id, false)?;
        let run: i64 = db.query_row(
            "SELECT run FROM messages WHERE seq=? AND assistant=? AND reply=0 AND run IS NOT NULL",
            params![seq, target.assistant],
            |r| r.get(0),
        ).optional()?.ok_or(Error::Missing)?;
        if work_thread(db, run)? != Some(id) {
            return Err(Error::Missing);
        }
        let last: Option<i64> = db.query_row(
            "SELECT max(run) FROM (SELECT run FROM ch_work_dialogue
             WHERE thread=? AND run>? ORDER BY run LIMIT ?)",
            params![id, run, ((limit - 1) / 2) as i64],
            |r| r.get(0),
        )?;
        let mut page = transcript(db, work, last.unwrap_or(run).saturating_add(1), limit)?;
        // A later large tool result can fill the page before the requested turn.
        if !page.turns.iter().any(|t| t.seq == seq) {
            page = transcript(db, page.work, run.saturating_add(1), limit)?;
            if page.turns.first().map(|t| t.seq) != Some(seq) {
                return Err(Error::Missing);
            }
        }
        Ok(page)
    }

    pub fn search_work(
        &self,
        key: &Credential,
        target: &Target,
        query: &str,
        before: Option<i64>,
        limit: usize,
    ) -> Result<Vec<WorkHit>> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, key)?;
        self.check_target(db, target)?;
        if !(1..=100).contains(&limit) {
            return Err(Error::Invalid);
        }
        search(
            db,
            &target.assistant,
            query,
            before.unwrap_or(i64::MAX),
            limit,
        )
    }
    pub fn delete_work(
        &self,
        key: &Credential,
        target: &Target,
        id: i64,
        expected: i64,
    ) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, key)?;
        self.check_target(&tx, target)?;
        let work = head(&tx, &target.assistant, id, false)?;
        if work.run != expected || work.handoff.is_some() {
            return Err(Error::Stale);
        }
        let runs = tx
            .prepare("SELECT run FROM ch_work WHERE thread=? ORDER BY run DESC")?
            .query_map([id], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        forget_runs(&tx, &runs)?;
        tx.commit()?;
        crate::device::forget_threads(self, &mut state, &[id])
    }
}

// A cross-home commission is addressed by the recipient's own work thread.
// Never mint a local assistant or a private conversation for the sender.
fn commissioned(
    db: &Connection,
    who: &str,
    request: &str,
) -> Result<Option<(i64, String, String)>> {
    if !valid(request, 128) {
        return Err(Error::Invalid);
    }
    Ok(db.query_row(
        "SELECT w.thread,w.title,m.content FROM runs r JOIN ch_work w ON w.run=r.id
         JOIN messages m ON m.run=r.id AND m.reply=0 WHERE r.scope=1 AND w.thread=r.id
         AND r.origin=(SELECT id FROM grants WHERE scope='owner') AND r.request=? AND r.assistant=?",
        params![format!("work:peer:{request}"),who], |r| Ok((r.get(0)?,r.get(1)?,r.get(2)?))
    ).optional()?)
}

impl Home {
    /// Only the initially commissioned exchange, never later owner replies
    /// or the worker's private attachments and tool receipts.
    pub fn commission_state(
        &self,
        key: &Credential,
        target: &Target,
        request: &str,
    ) -> Result<Option<(i64, CommissionView)>> {
        let state = self.state()?;
        Grant::owner(&state.db, key)?;
        self.check_target(&state.db, target)?;
        let Some((id, _, _)) = commissioned(&state.db, &target.assistant, request)? else {
            return Ok(None);
        };
        let (phase, answer): (Phase, Option<String>) = state.db.query_row(
            "SELECT r.phase,c.answer FROM runs r JOIN ch_runs c ON c.run=r.id WHERE r.id=?",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        Ok(Some((
            id,
            CommissionView {
                phase,
                answer,
                active: phase.occupies_slot(),
            },
        )))
    }

    pub fn commission_receipt(
        &self,
        key: &Credential,
        target: &Target,
        request: &str,
    ) -> Result<i64> {
        let state = self.state()?;
        Grant::owner(&state.db, key)?;
        self.check_target(&state.db, target)?;
        commissioned(&state.db, &target.assistant, request)?
            .map(|r| r.0)
            .ok_or(Error::Missing)
    }

    pub fn commission(
        &self,
        key: &Credential,
        input: &crate::Submission,
        title: &str,
        selection: i64,
        policy: i64,
        installed: &[(&str, i64)],
    ) -> Result<i64> {
        let target = &input.target;
        let mut state = self.state()?;
        Grant::owner(&state.db, key)?;
        self.check_target(&state.db, target)?;
        let choice = crate::chat::preference(state.device(self)?)?;
        let tx = state.db.transaction()?;
        let who = &target.assistant;
        if let Some((id, label, content)) = commissioned(&tx, who, &input.request)? {
            return if label == title && content == input.text {
                Ok(id)
            } else {
                Err(Error::Conflict)
            };
        }
        live(&tx)?;
        work::require_transport(&tx, who, installed)?;
        if authority(&tx, who)?.selection != selection
            || crate::chat::conditions(&tx, who)?.0 != policy
        {
            return Err(Error::Stale);
        }
        let work = start(
            &tx,
            who,
            None,
            Some(title),
            &format!("work:peer:{}", input.request),
            &input.text,
            false,
        )?;
        choice.bind(&tx, work.run)?;
        tx.commit()?;
        Ok(work.id)
    }
}
