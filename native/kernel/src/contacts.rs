//! Delete a contact without deleting other people's receipts or the task journal.
use crate::{
    Credential, Error, Grant, Home, Phase, Result, Target, archive, channels, device, resources,
    work,
};
use rusqlite::{Connection, params};

fn idle(db: &Connection, who: &str) -> Result<()> {
    work::all_idle(db, who)?;
    let mut pending = db.prepare(
        "SELECT h.decision,r.phase FROM ch_handoffs h JOIN runs s ON s.id=h.source
        LEFT JOIN runs r ON r.id=h.worker WHERE s.assistant=?1 OR h.target=?1",
    )?;
    let mut rows = pending.query([who])?;
    while let Some(row) = rows.next()? {
        if row.get::<_, Option<String>>(0)?.is_none()
            || row
                .get::<_, Option<Phase>>(1)?
                .is_some_and(Phase::occupies_slot)
        {
            return Err(Error::Busy);
        }
    }
    Ok(())
}

fn remove_personal(db: &Connection, who: &str) -> Result<()> {
    // A delegated receipt survives at both ends. Later questions the owner
    // asked the worker personally do not belong to that receipt.
    db.execute(
        "DELETE FROM ch_waiting WHERE source IN (SELECT id FROM runs WHERE assistant=?)",
        [who],
    )?;
    db.execute(
        "DELETE FROM ch_approvals WHERE run IN (SELECT id FROM runs WHERE assistant=?)",
        [who],
    )?;
    db.execute("DELETE FROM ch_handoffs WHERE worker IS NULL AND source IN (SELECT id FROM runs WHERE assistant=?)",[who])?;
    // Also retires every progress cursor and memory before-image recorded
    // by this contact, including those for shared entries that remain.
    db.execute("DELETE FROM chat_checkpoints WHERE assistant=?", [who])?;
    db.execute(
        "DELETE FROM messages WHERE assistant=? AND run IS NULL",
        [who],
    )?;
    let mut before = i64::MAX;
    loop {
        let ids = db
            .prepare_cached(
                "SELECT id FROM runs r WHERE assistant=? AND id<? AND phase!=?
             AND NOT EXISTS(SELECT 1 FROM ch_occurrences WHERE run=r.id)
             AND NOT EXISTS(SELECT 1 FROM ch_handoffs WHERE worker=r.id)
             AND NOT EXISTS(SELECT 1 FROM ch_group_work WHERE run=r.id AND publication IS NOT NULL)
             ORDER BY id DESC LIMIT 256",
            )?
            .query_map(params![who, before, Phase::Removed], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<i64>>>()?;
        if ids.is_empty() {
            break;
        }
        for id in ids {
            db.execute("DELETE FROM ch_runs WHERE run=?", [id])?;
            work::forget_run(db, id)?;
            before = id;
        }
    }
    Ok(())
}

fn remove_workspace(db: &Connection, who: &str) -> Result<()> {
    // A retained receipt can only cover the precise versions already
    // released. Never retain an unapproved or previously revoked file.
    let runs = db
        .prepare("SELECT t.run FROM res_routes t JOIN runs r ON r.id=t.run WHERE r.assistant=?")?
        .query_map([who], |r| r.get(0))?
        .collect::<rusqlite::Result<Vec<i64>>>()?;
    for run in runs {
        let delivered = matches!(
            resources::published_to(db, run)?,
            Some(resources::Audience::Delegated(_) | resources::Audience::Scheduled(_))
        );
        if delivered {
            match resources::validate_release(db, run) {
                Ok(()) => continue,
                Err(Error::Denied) => (),
                Err(e) => return Err(e),
            }
        }
        db.execute("DELETE FROM res_routes WHERE run=?", [run])?;
    }
    db.execute(
        "DELETE FROM res_files WHERE project IN (SELECT id FROM res_items WHERE owner=?)
        AND NOT EXISTS(SELECT 1 FROM res_parts WHERE file=res_files.id)",
        [who],
    )?;
    db.execute("DELETE FROM res_items WHERE owner=? AND NOT EXISTS(SELECT 1 FROM res_files WHERE project=res_items.id)",[who])?;
    db.execute("DELETE FROM res_folders WHERE project IN (SELECT id FROM res_items WHERE owner=?)
        AND NOT EXISTS(SELECT 1 FROM res_files f WHERE f.project=res_folders.project AND instr(f.path,res_folders.path||'/')=1)",[who])?;
    // The old project epoch is part of validating a release. The retired
    // identity has no credentials and cannot open even a read-only project.
    db.execute(
        "DELETE FROM res_grants WHERE assistant=? AND NOT EXISTS(
        SELECT 1 FROM res_parts p JOIN runs r ON r.id=p.run JOIN res_files f ON f.id=p.file
        WHERE r.assistant=res_grants.assistant AND f.project=res_grants.item)",
        [who],
    )?;
    db.execute(
        "UPDATE res_grants SET access=1 WHERE assistant=? AND access=2",
        [who],
    )?;
    Ok(())
}

impl Home {
    pub fn delete_contact(
        &self,
        owner: &Credential,
        target: &Target,
        name: &str,
        history: i64,
    ) -> Result<bool> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        let revoked = state
            .device(self)?
            .prepare("SELECT 1 FROM document_access WHERE address=?")?
            .exists([&target.assistant])?;
        let tx = state.db.transaction()?;
        let who = &target.assistant;
        let (matches, source): (bool, bool) = tx.query_row(
            "SELECT name=? AND history_epoch=?,has_source FROM active_contacts WHERE id=?",
            params![name, history, who],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        if !matches {
            return Err(Error::Stale);
        }
        channels::live(&tx)?;
        idle(&tx, who)?;
        channels::leave_all(&tx, &self.id, who)?;
        let objects = tx
            .prepare("SELECT object FROM runs WHERE assistant=? AND object IS NOT NULL")?
            .query_map([who], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<String>>>()?;
        tx.execute("UPDATE runs SET object=NULL,sha256=NULL,size=NULL WHERE assistant=? AND object IS NOT NULL",[who])?;
        remove_personal(&tx, who)?;
        remove_workspace(&tx, who)?;
        tx.execute(
            "UPDATE ch_plans SET paused=1,due=NULL,revision=revision+1 WHERE assistant=?",
            [who],
        )?;
        tx.execute("DELETE FROM ch_modes WHERE assistant=?", [who])?;
        tx.execute("DELETE FROM chat_media_rules WHERE assistant=?", [who])?;
        tx.execute("DELETE FROM res_portraits WHERE assistant=?", [who])?;
        tx.execute("DELETE FROM chat_selection WHERE assistant=?", [who])?;
        tx.execute("UPDATE grants SET verifier=NULL WHERE assistant=?", [who])?;
        tx.execute(
            "UPDATE assistants SET retired=1,writable=0,has_source=0,policy=policy+1,
            persona='',style='',gender='',appearance='',voice=NULL WHERE id=?",
            [who],
        )?;
        tx.commit()?;
        state.over_budget.remove(who);
        state.last_finished.remove(who);
        state.compression.reset(who);
        device::cleanup_retired(
            self,
            &state.db,
            state.device.as_ref().ok_or(Error::Storage)?,
            false,
        )?;
        for object in objects {
            archive::discard(&self.root, &object)?;
        }
        if source {
            archive::remove(&self.root, archive::SOURCES, who)?;
        }
        Ok(revoked)
    }
}
