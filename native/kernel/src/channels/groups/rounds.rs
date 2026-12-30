//! One public post starts one round. The projection and the scheduler read
//! the same publication queue; reading the group never wakes an assistant.
use super::*;

pub struct MemberActivity {
    pub assistant: String,
    pub run: i64,
    pub phase: Phase,
    pub question: String,
    pub compacting: bool,
}

pub struct GroupActivity {
    pub active: Vec<MemberActivity>,
    pub waiting: Vec<String>,
    pub recoverable: Vec<MemberActivity>,
}

fn member(r: &rusqlite::Row<'_>) -> rusqlite::Result<MemberActivity> {
    Ok(MemberActivity {
        assistant: r.get(0)?,
        run: r.get(1)?,
        phase: r.get(2)?,
        question: r.get(3)?,
        compacting: r.get(4)?,
    })
}

pub(super) fn active(db: &Connection, room: i64) -> Result<Vec<MemberActivity>> {
    Ok(db.prepare_cached(
        "SELECT w.assistant,w.run,r.phase,p.body,w.reply_to IS NULL OR
         EXISTS(SELECT 1 FROM chat_operations o WHERE o.run=w.run AND o.kind='summary' AND o.outcome='sent')
         FROM ch_group_work w
         CROSS JOIN runs r ON r.id=w.run CROSS JOIN ch_posts p ON p.id=w.trigger_post
         WHERE p.room=? AND w.decision IS NULL AND r.phase IN (?,?,?,?,?,?)
         UNION ALL
         SELECT w.assistant,w.run,r.phase,p.body,0 FROM runs r
         JOIN ch_group_work w ON w.run=r.id JOIN ch_posts p ON p.id=w.trigger_post
         WHERE r.phase=? AND p.room=? ORDER BY 2",
    )?.query_map(params![room,Phase::Requesting,Phase::Accepted,Phase::Stopping,
        Phase::Answered,Phase::AwaitingApproval,Phase::Writing, Phase::Unconfirmed,room], member)?
        .collect::<rusqlite::Result<_>>()?)
}

pub(super) fn next(db: &Connection, room: i64) -> Result<Option<(i64, Vec<String>)>> {
    db.prepare_cached(
        "SELECT p.id,p.mentions FROM ch_group_queue_head q JOIN ch_posts p ON p.id=q.event WHERE q.room=?")?
        .query_row([room], |r| Ok((r.get(0)?, r.get::<_,String>(1)?))).optional()?
        .map(|(id,s)| Ok((id,decode(&s)?))).transpose()
}

pub(super) fn blocked(db: &Connection, room: i64, event: i64) -> Result<bool> {
    if next(db, room)?.is_some_and(|(first, _)| first < event) {
        return Ok(true);
    }
    Ok(db.prepare_cached(
        "SELECT 1 FROM ch_group_work w CROSS JOIN runs r ON r.id=w.run CROSS JOIN ch_posts p ON p.id=w.trigger_post
         WHERE p.room=? AND p.id<>? AND w.decision IS NULL AND r.phase IN (?,?,?,?,?,?)")?
        .exists(params![room,event,Phase::Requesting,Phase::Accepted,Phase::Stopping,
            Phase::Answered,Phase::AwaitingApproval,Phase::Writing])?)
}

impl Home {
    /// Only an approved, published peer address may launch another turn.
    /// Check each lane before writing under the same lock. Unavailable peers
    /// do not consume a lane or roll back the rest of the frozen round.
    pub fn claim_group_rounds(&self, owner: &Credential, installed: &[(&str, i64)]) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let rooms = state
            .db
            .prepare_cached("SELECT room FROM ch_group_queue_head ORDER BY event")?
            .query_map([], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<i64>>>()?;
        if rooms.is_empty() {
            return Ok(());
        }
        let choice = crate::chat::preference(state.device(self)?)?;
        let tx = state.db.transaction()?;
        // A configured summary model can disappear after publication. Settle
        // such mentions as unavailable, just like a missing chat transport;
        // neither suspend the home nor dispatch them later on another model.
        let can_bind = match choice.resolve(&tx) {
            Ok(_) => true,
            Err(Error::Missing | Error::Conflict) => false,
            Err(error) => return Err(error),
        };
        for room in rooms {
            let group = load(&tx, &self.id, room)?;
            while let Some((event, mentions)) = next(&tx, room)? {
                if blocked(&tx, room, event)? {
                    break;
                }
                let mut admitted = false;
                for assistant in mentions.into_iter().filter(|_| can_bind) {
                    let target = Target {
                        home: self.id.clone(),
                        assistant,
                    };
                    match work::require_transport(&tx, &target.assistant, installed)
                        .and_then(|()| work::idle(&tx, &target.assistant))
                    {
                        Ok(()) => (),
                        Err(Error::Busy | Error::Missing) => continue,
                        Err(error) => return Err(error),
                    }
                    self.admit_member(&tx, &group, event, &target, &choice)?;
                    admitted = true;
                }
                if admitted {
                    break;
                }
                // No service was available. Do not charge later on an unrelated wake.
                tx.execute("UPDATE ch_posts SET closed=1,anchor=id WHERE id=?", [event])?;
            }
        }
        tx.commit()?;
        Ok(())
    }

    pub fn group_activity(&self, owner: &Credential, room: i64) -> Result<GroupActivity> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        let waiting = next(db, room)?.map(|(_, ids)| ids).unwrap_or_default();
        // Offer a review, never a delivery. Opening it rechecks the original
        // operation, receipt, versions and grants before a ticket can exist.
        let recoverable = db.prepare_cached(
            "SELECT w.assistant,w.run,r.phase,p.body,0 FROM ch_group_work w
             JOIN runs r ON r.id=w.run JOIN ch_posts p ON p.id=w.trigger_post
             JOIN ch_groups g ON g.id=p.room AND g.revision=p.revision
             JOIN ch_members m ON m.room=p.room AND m.assistant=w.assistant AND m.joined<=p.id
             WHERE p.room=? AND w.publication IS NULL AND (w.decision IS NULL OR w.decision='expired')
             AND r.phase IN (?,?,?) AND EXISTS(SELECT 1 FROM res_parts x WHERE x.run=w.run AND x.file IS NOT NULL)
             AND NOT EXISTS(SELECT 1 FROM chat_operations o WHERE o.run=w.run AND o.outcome IN ('unknown','sent','reconciled'))
             ORDER BY w.run DESC")?
            .query_map(params![room,Phase::Failed,Phase::Stopped,Phase::Interrupted],member)?
            .collect::<rusqlite::Result<_>>()?;
        Ok(GroupActivity {
            active: active(db, room)?,
            waiting,
            recoverable,
        })
    }
}
