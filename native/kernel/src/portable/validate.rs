//! A valid foreign key alone does not prove an assistant, audience or version match.
use super::{Files, delivery_name, source_name};
use crate::{Error, Phase, Result, Version, archive, digest};
use rusqlite::{Connection, Params, params};

pub(super) fn hex(value: &str, length: usize) -> bool {
    value.len() == length
        && value
            .bytes()
            .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

fn reject(db: &Connection, query: &str, values: impl Params) -> Result<()> {
    if db.prepare(query)?.exists(values)? {
        return Err(Error::Storage);
    }
    Ok(())
}

pub(super) fn references(db: &Connection) -> Result<()> {
    reject(db,
        "SELECT 1 FROM chat_operations o JOIN runs r ON r.id=o.run
         WHERE (o.id GLOB ?1 || '*' AND (o.kind!='summary' OR r.scope!=0
            OR NOT EXISTS(SELECT 1 FROM grants g WHERE g.id=r.origin AND g.scope='owner')))
         OR (o.summary_rejection IS NOT NULL AND (o.receipt IS NULL OR NOT EXISTS(
              SELECT 1 FROM chat_operations prior WHERE prior.run=o.run AND prior.rowid<o.rowid
                AND prior.summary_key=o.summary_key AND prior.outcome='confirmed')))",
        [crate::chat::OPTIONAL_SUMMARY],
    )?;
    reject(db,
        "SELECT 1 FROM chat_memory_progress p
         WHERE EXISTS(SELECT 1 FROM chat_checkpoints c WHERE c.assistant=p.assistant
            AND c.through_seq IN (p.through_seq,p.pending) AND coalesce(c.thread,0)!=p.lane)
         OR p.pending IS NOT (SELECT min(through_seq) FROM chat_checkpoints
            WHERE assistant=p.assistant AND thread IS nullif(p.lane,0)
            AND through_seq>coalesce(p.through_seq,0))
         OR (p.lane!=0 AND NOT EXISTS(
            SELECT 1 FROM ch_work w JOIN runs r ON r.id=w.run WHERE w.run=p.lane
            AND w.thread=w.run AND r.assistant=p.assistant))",
        [],
    )?;
    let mut voices = db.prepare("SELECT id FROM assistants WHERE voice IS NOT NULL")?;
    for assistant in voices.query_map([], |r| r.get::<_, String>(0))? {
        crate::chat::contact_voice(db, &assistant?)?;
    }
    for phase in db
        .prepare("SELECT DISTINCT phase FROM runs")?
        .query_map([], |row| row.get::<_, Phase>(0))?
    {
        phase?;
    }
    reject(
        db,
        "SELECT count(*) FROM grants WHERE scope='owner' HAVING count(*)!=1",
        [],
    )?;
    reject(
        db,
        "SELECT 1 FROM grants WHERE verifier IS NOT NULL OR id<=0",
        [],
    )?;
    reject(
        db,
        "SELECT 1 FROM messages m LEFT JOIN runs r ON r.id=m.run
        WHERE m.seq<=0 OR m.reply NOT IN (0,1) OR (m.reply=1 AND m.run IS NULL)
        OR m.assistant!=r.assistant",
        [],
    )?;
    // A removed intent is a tombstone. Neither a visible question nor a valid
    // file identifier on another assistant may turn it back into live history.
    reject(db, "SELECT 1 FROM runs r JOIN grants g ON g.id=r.origin
         LEFT JOIN runs b ON b.id=r.base_run
         LEFT JOIN messages q ON q.run=r.id AND q.reply=0
         LEFT JOIN messages a ON a.run=r.id AND a.reply=1
         LEFT JOIN ch_runs c ON c.run=r.id
         LEFT JOIN chat_turns manual ON manual.run=r.id AND manual.manual_epoch IS NOT NULL
         WHERE r.id<=0 OR length(r.request)=0 OR g.scope='review'
            OR (g.assistant IS NOT NULL AND g.assistant!=r.assistant)
            OR (r.scope=1 AND g.scope!='owner')
            OR (r.base_run IS NOT NULL AND (b.id>=r.id OR b.assistant!=r.assistant OR b.phase!=?1))
            OR (r.phase=?2 OR manual.run IS NOT NULL)!=(q.seq IS NULL)
            OR (manual.run IS NOT NULL AND (g.scope!='owner' OR r.base_run IS NOT NULL
                OR (r.scope=1 AND NOT EXISTS(SELECT 1 FROM ch_group_work w WHERE w.run=r.id AND w.reply_to IS NULL)
                    AND NOT EXISTS(SELECT 1 FROM ch_work w WHERE w.run=r.id AND w.run>w.thread
                        AND manual.manual_epoch=coalesce((SELECT max(prev.run) FROM ch_work prev
                             WHERE prev.thread=w.thread AND prev.run<w.run),w.thread)))
                OR r.phase IN (?1,?2,?3)
                OR EXISTS(SELECT 1 FROM chat_operations op WHERE op.run=r.id AND op.kind!='summary')
                OR EXISTS(SELECT 1 FROM chat_inputs i WHERE i.run=r.id)
                OR EXISTS(SELECT 1 FROM chat_batches b WHERE b.run=r.id)))
            OR (r.phase IN (?4,?5) AND manual.run IS NULL)
            OR (r.phase=?1)!=(a.seq IS NOT NULL) OR a.seq<=q.seq
            OR (r.phase=?1 AND (r.scope!=0 OR r.size IS NULL OR r.sha256 IS NULL OR r.object IS NULL))
            OR (r.phase!=?1 AND (r.size IS NOT NULL OR r.sha256 IS NOT NULL OR r.object IS NOT NULL))
            OR (r.scope=1 AND r.phase!=?2)!=(c.run IS NOT NULL)
            OR (r.phase=?2 AND (r.base_run IS NOT NULL OR r.operation IS NOT NULL
                OR r.model_receipt IS NOT NULL OR EXISTS (SELECT 1 FROM chat_turns WHERE run=r.id)
                OR EXISTS (SELECT 1 FROM chat_operations WHERE run=r.id)
                OR EXISTS (SELECT 1 FROM res_actions WHERE run=r.id)
                OR EXISTS (SELECT 1 FROM res_routes WHERE run=r.id)))",
        params![Phase::Delivered,Phase::Removed,Phase::Answered,Phase::Compacted,Phase::Unchanged])?;
    reject(db, "SELECT 1 FROM runs r JOIN assistants a ON a.id=r.assistant
        WHERE a.has_source=0 AND r.phase!=? AND NOT EXISTS(SELECT 1 FROM chat_turns t WHERE t.run=r.id)", [Phase::Removed])?;
    chat(db)?;
    resources(db)?;
    channels(db)
}

fn chat(db: &Connection) -> Result<()> {
    reject(
        db,
        "SELECT 1 FROM chat_attachments f JOIN ch_posts p ON p.id=f.post
         WHERE p.profile OR p.author IS NOT NULL OR length(f.bytes)>? OR f.ordinal<0",
        [crate::chat::attachments::MAX_BYTES as i64],
    )?;
    reject(
        db,
        "SELECT 1 FROM chat_attachments f JOIN messages q ON q.seq=f.question
         LEFT JOIN chat_inputs i ON i.request=f.addition
         WHERE q.reply!=0 OR length(f.bytes)>? OR f.ordinal<0
            OR (f.addition IS NOT NULL AND (i.content IS NULL OR i.run!=q.run))",
        [crate::chat::attachments::MAX_BYTES as i64],
    )?;
    reject(
        db,
        "SELECT 1 FROM chat_attachments f JOIN runs r ON r.id=f.export_run
         JOIN grants g ON g.id=r.origin LEFT JOIN ch_work_turns w ON w.run=r.id
         WHERE g.scope!='owner' OR (r.scope!=0 AND (w.thread IS NULL OR w.handoff IS NOT NULL))
            OR length(f.bytes) NOT BETWEEN 1 AND ? OR f.ordinal<0",
        [crate::chat::attachments::MAX_BYTES as i64],
    )?;
    reject(db,"SELECT 1 FROM chat_inputs i JOIN runs r ON r.id=i.run JOIN grants g ON g.id=r.origin
        WHERE (r.scope!=0 AND r.phase!=?1 AND NOT EXISTS(SELECT 1 FROM ch_work_turns w WHERE w.run=i.run))
           OR g.scope!='owner' OR i.position<=0 OR (length(trim(i.content))=0 AND NOT EXISTS(SELECT 1 FROM chat_attachments f WHERE f.addition=i.request))
           OR (r.phase=?1)!=(i.content IS NULL) OR (r.phase!=?1 AND NOT EXISTS(SELECT 1 FROM chat_turns t WHERE t.run=i.run))
           OR length(trim(i.request))=0 OR i.after_batch>(SELECT count(*) FROM chat_batches b WHERE b.run=i.run)
           OR EXISTS(SELECT 1 FROM runs v WHERE v.scope=0 AND v.origin=r.origin AND v.request=i.request)",[Phase::Removed])?;
    for run in db
        .prepare("SELECT DISTINCT run FROM chat_batches")?
        .query_map([], |row| row.get::<_, i64>(0))?
    {
        crate::chat::batch_messages(db, run?)?;
    }
    reject(
        db,
        "SELECT 1 FROM runs r LEFT JOIN chat_turns t ON t.run=r.id
        WHERE (r.phase=? OR (r.scope=1 AND r.phase!=?)) AND t.run IS NULL",
        params![Phase::Answered, Phase::Removed],
    )?;
    reject(db, "SELECT 1 FROM chat_turns t JOIN runs r ON r.id=t.run
        JOIN runs root ON root.id=t.root JOIN grants g ON g.id=root.origin LEFT JOIN runs b ON b.id=t.replaces
        LEFT JOIN chat_answers a ON a.run=t.run
        WHERE root.assistant!=r.assistant OR root.scope!=r.scope OR t.root>t.run OR root.origin!=r.origin
           OR (t.run=t.root)!=(t.replaces IS NULL)
           OR (t.replaces IS NOT NULL AND (g.scope!='owner' OR r.scope!=0 OR root.phase!=?2
               OR b.id IS NULL OR b.phase!=?2 OR b.origin!=r.origin OR b.assistant!=r.assistant
               OR b.scope!=0 OR b.id<t.root OR b.id>=t.run))
           OR (a.run IS NOT NULL)!=(r.scope=0 AND r.phase=?1)",params![Phase::Answered,Phase::Removed])
}

fn resources(db: &Connection) -> Result<()> {
    // Disarming a destination must not erase its provenance. Check it against
    // the actual originating record, not a live membership or download grant.
    let mut stmt =
        db.prepare("SELECT t.run,r.scope,t.audience FROM res_routes t JOIN runs r ON r.id=t.run")?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        let expected = if row.get::<_, bool>(1)? {
            crate::channels::recorded_audience(db, row.get(0)?)?
        } else {
            crate::resources::Audience::Private
        };
        let stored: crate::resources::Audience =
            serde_json::from_str(&row.get::<_, String>(2)?).map_err(|_| Error::Content)?;
        if stored != expected {
            return Err(Error::Content);
        }
    }
    reject(
        db,
        "SELECT 1 FROM res_grants g JOIN res_items i ON i.id=g.item WHERE i.owner!=g.assistant",
        [],
    )?;
    reject(
        db,
        "SELECT 1 FROM res_skills s JOIN res_items i ON i.id=s.item
        WHERE i.kind!='skill' OR i.owner IS NOT NULL",
        [],
    )?;
    reject(
        db,
        "SELECT 1 FROM res_files f JOIN res_items i ON i.id=f.project
         WHERE i.kind!='project' OR f.private!=0 OR length(f.bytes)>CASE WHEN f.kind='input' THEN ? ELSE ? END",
        [crate::resources::MAX_INPUT_BYTES as i64,crate::resources::MAX_FILE_BYTES as i64],
    )?;
    crate::resources::workspace::validate_tree(db)?;
    reject(
        db,
        "SELECT 1 FROM res_parts GROUP BY run HAVING min(position)!=0 OR max(position)+1!=count(*)",
        [],
    )?;
    // Even a matching file digest cannot substitute for a missing release
    // receipt, or attach a different run's product to this ordered reply.
    reject(db, "SELECT 1 FROM res_parts p JOIN res_actions a ON a.operation=p.operation
        LEFT JOIN res_files f ON f.id=p.file LEFT JOIN res_actions b ON b.operation=f.producer
        WHERE a.run!=p.run OR a.state!='done' OR a.tool!='release_reply' OR a.receipt IS NULL
           OR (p.file IS NOT NULL AND (b.run IS NOT p.run OR b.state!='done' OR b.receipt IS NULL))",[])
}

fn channels(db: &Connection) -> Result<()> {
    reject(
        db,
        "SELECT 1 FROM ch_work w JOIN runs r ON r.id=w.run
        JOIN runs h ON h.id=w.thread LEFT JOIN ch_work_turns head ON head.run=h.id
        WHERE head.thread IS NOT w.thread OR h.assistant!=r.assistant OR r.scope!=1
           OR length(trim(head.title))=0",
        [],
    )?;
    reject(db, "SELECT 1 FROM ch_group_work w JOIN runs r ON r.id=w.run
       JOIN ch_posts t ON t.id=w.trigger_post LEFT JOIN ch_posts q ON q.id=w.reply_to
       JOIN chat_turns c ON c.run=w.run
       LEFT JOIN ch_posts p ON p.id=w.publication
       WHERE r.assistant!=w.assistant OR t.room!=q.room OR t.room!=p.room
       OR (w.reply_to IS NULL)!=(c.manual_epoch IS NOT NULL)
       OR (w.decision='published')!=(p.id IS NOT NULL) OR p.author IS NOT NULL AND p.author!=w.assistant",[])?;
    reject(db,"SELECT 1 FROM ch_group_checkpoints c JOIN ch_members m ON m.room=c.room AND m.assistant=c.assistant
        JOIN ch_posts p ON p.id=c.through_post WHERE p.room!=c.room OR m.joined>c.through_post OR p.profile=1",[])?;
    reject(
        db,
        "SELECT 1 FROM ch_occurrences o JOIN runs r ON r.id=o.run
          JOIN ch_plans p ON p.id=o.plan JOIN messages q ON q.run=o.run AND q.reply=0
          WHERE p.revision=o.revision AND (p.assistant IS NOT r.assistant OR p.is_check!=o.is_check OR p.instruction!=q.content)",
        [],
    )?;
    reject(
        db,
        "SELECT 1 FROM ch_handoffs h JOIN runs s ON s.id=h.source LEFT JOIN runs r ON r.id=h.worker
          WHERE s.scope!=0 OR s.assistant=h.target OR r.assistant!=h.target
          OR (h.worker IS NULL AND h.decision='accepted')",
        [],
    )?;
    reject(
        db,
        "SELECT 1 FROM ch_followups f JOIN runs s ON s.id=f.source JOIN runs r ON r.id=f.run
          WHERE s.scope!=0 OR s.assistant!=r.assistant",
        [],
    )
}

/// Enumerate references, never the original storage directory. Unreferenced files,
/// unsynced writes and private previews are not portable originals.
pub(super) fn documents(
    db: &Connection,
    files: &mut Files,
    mut read: impl FnMut(&str, &str, Option<&Version>) -> Result<Vec<u8>>,
) -> Result<()> {
    let mut remaining = super::package::FILES_LIMIT;
    for bytes in files.values() {
        remaining = remaining.checked_sub(bytes.len()).ok_or(Error::Budget)?;
    }
    let mut add = |name, bytes: Vec<u8>| -> Result<()> {
        remaining = remaining.checked_sub(bytes.len()).ok_or(Error::Budget)?;
        if bytes.is_empty()
            || bytes.len() > archive::MAX_BYTES
            || std::str::from_utf8(&bytes).is_err()
        {
            return Err(Error::Content);
        }
        files.insert(name, bytes);
        Ok(())
    };
    let mut assistants = db.prepare("SELECT id,has_source FROM assistants")?;
    for row in assistants.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, bool>(1)?)))? {
        let (id, has_source) = row?;
        if !hex(&id, 32) {
            return Err(Error::Storage);
        }
        if has_source {
            let name = source_name(&id);
            let bytes = read(&name, &id, None)?;
            add(name, bytes)?;
        }
    }
    let mut sql = db.prepare("SELECT id,assistant FROM runs WHERE phase=?")?;
    let mut rows = sql.query([Phase::Delivered])?;
    while let Some(row) = rows.next()? {
        let assistant = row.get::<_, String>(1)?;
        let version = archive::version(db, row.get(0)?, &assistant)?;
        if !hex(&version.id, 32) {
            return Err(Error::Storage);
        }
        let name = delivery_name(&version.id);
        let bytes = read(&name, &assistant, Some(&version))?;
        if bytes.len() != version.bytes || digest(&bytes) != version.digest {
            return Err(Error::Content);
        }
        add(name, bytes)?;
    }
    Ok(())
}
