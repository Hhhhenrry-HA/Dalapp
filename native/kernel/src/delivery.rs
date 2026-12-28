use crate::{
    Credential, Error, Grant, Home, Phase, Preview, Result, Ticket, Version, archive, digest,
    model, unique, work,
};
use rusqlite::params;

/// A synced file is not a delivery. Only a successful commit can issue a version.
#[must_use = "finish the delivery or interrupt it explicitly"]
pub struct Publication<'a> {
    home: &'a Home,
    assistant: String,
    version: Version,
    reviewer: i64,
    source_digest: String,
}

impl Home {
    pub fn preview(&self, reviewer: &Credential, run: i64) -> Result<Preview> {
        let state = self.state()?;
        let actor = Grant::reviewer(&state.db, reviewer, run)?;
        let preview = state.proposals.get(&run).ok_or(Error::Stale)?;
        if actor > preview.issued_through {
            return Err(Error::Stale);
        }
        Ok(preview.clone())
    }

    /// Consume an exact preview once. A refusal, stale target or revoked grant cannot write a file.
    pub fn decide(
        &self,
        reviewer: &Credential,
        ticket: &Ticket,
        approve: bool,
    ) -> Result<Option<Publication<'_>>> {
        let mut state = self.state()?;
        let run = ticket.run;
        let actor = Grant::reviewer(&state.db, reviewer, run)?;
        let proposal = state.proposals.get(&run).ok_or(Error::Stale)?;
        if &proposal.ticket != ticket || actor > proposal.issued_through {
            return Err(Error::Stale);
        }
        if !approve {
            work::transition(&state.db, run, Phase::AwaitingApproval, Phase::Rejected)?;
            state.proposals.remove(&run);
            return Ok(None);
        }
        let assistant: String =
            state
                .db
                .query_row("SELECT assistant FROM runs WHERE id=?", [run], |r| r.get(0))?;
        if !model::policy(&state.db, run)?
            || !self.source_matches(&state.db, run, &assistant, &proposal.source_digest)?
        {
            work::transition(&state.db, run, Phase::AwaitingApproval, Phase::Changed)?;
            state.proposals.remove(&run);
            return Err(Error::Stale);
        }
        let version = Version {
            run,
            id: unique()?,
            bytes: proposal.document.len(),
            digest: digest(proposal.document.as_bytes()),
        };
        if state.db.execute(
            "UPDATE runs SET phase=?,object=? WHERE id=? AND phase=?",
            params![Phase::Writing, version.id, run, Phase::AwaitingApproval],
        )? != 1
        {
            return Err(Error::Stale);
        }
        let proposal = state.proposals.remove(&run).ok_or(Error::Stale)?;
        if let Err(error) = archive::create(
            &self.root,
            archive::OBJECTS,
            &version.id,
            proposal.document.as_bytes(),
        ) {
            if !matches!(&error, Error::Io(e) if e.kind()==std::io::ErrorKind::AlreadyExists) {
                archive::discard(&self.root, &version.id)?;
            }
            state.db.execute(
                "UPDATE runs SET phase=?,object=NULL WHERE id=?",
                params![Phase::Interrupted, run],
            )?;
            return Err(error);
        }
        Ok(Some(Publication {
            home: self,
            assistant,
            version,
            reviewer: actor,
            source_digest: proposal.source_digest,
        }))
    }

    fn source_matches(
        &self,
        db: &rusqlite::Connection,
        run: i64,
        assistant: &str,
        expected: &str,
    ) -> Result<bool> {
        let base: Option<i64> =
            db.query_row("SELECT base_run FROM runs WHERE id=?", [run], |r| r.get(0))?;
        if let Some(base) = base
            && !archive::intact(&self.root, &archive::version(db, base, assistant)?)?
        {
            return Ok(false);
        }
        match archive::source(&self.root, assistant) {
            Ok(current) => Ok(digest(current.as_bytes()) == expected),
            Err(Error::Content) => Ok(false),
            Err(e) => Err(e),
        }
    }
}

impl Publication<'_> {
    pub fn commit(self) -> Result<Version> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        let version = self.version;
        let run = version.run;
        if work::phase(&tx, run)? != Phase::Writing {
            return Err(Error::Stale);
        }
        if !Grant::active(&tx, self.reviewer)?
            || !model::policy(&tx, run)?
            || !self
                .home
                .source_matches(&tx, run, &self.assistant, &self.source_digest)?
            || !archive::intact(&self.home.root, &version)?
        {
            archive::discard(&self.home.root, &version.id)?;
            tx.execute(
                "UPDATE runs SET phase=?,object=NULL WHERE id=?",
                params![Phase::Changed, run],
            )?;
            tx.commit()?;
            return Err(Error::Stale);
        }
        if tx.execute(
            "UPDATE runs SET phase=?,size=?,sha256=? WHERE id=? AND phase=? AND object=?",
            params![
                Phase::Delivered,
                version.bytes as i64,
                version.digest,
                run,
                Phase::Writing,
                version.id
            ],
        )? != 1
        {
            return Err(Error::Stale);
        }
        tx.execute(
            "INSERT INTO messages(assistant,run,reply) VALUES (?,?,1)",
            params![self.assistant, run],
        )?;
        crate::chat::invalidate(&tx, &self.assistant, false)?;
        tx.commit()?;
        Ok(version)
    }
}
