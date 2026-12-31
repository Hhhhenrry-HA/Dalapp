use crate::{Error, Home, Result, Target, digest, random};
use rusqlite::{Connection, OptionalExtension, params};

/// Held by the authenticated client or host key store, never by the submission payload.
/// No Debug/Serialize/Display: keep secrets out of traces and responses.
pub struct Credential([u8; 32]);

impl Drop for Credential {
    fn drop(&mut self) {
        // Best effort for this owned buffer, not a guarantee about OS/FFI copies.
        self.0.fill(0);
        std::hint::black_box(&self.0);
    }
}

impl Credential {
    pub fn issue() -> Result<Self> {
        random().map(Self)
    }
    pub fn restore(bytes: [u8; 32]) -> Self {
        Self(bytes)
    }
    pub fn key_bytes(&self) -> &[u8; 32] {
        &self.0
    }
    pub(crate) fn verifier(&self) -> String {
        digest(&self.0)
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Scope {
    Forward,
    Review,
}

pub struct Grant {
    pub id: i64,
    pub credential: Credential,
}

pub(crate) struct Actor {
    pub id: i64,
    pub scope: Option<Scope>,
}

impl Grant {
    pub(crate) fn owner(db: &Connection, credential: &Credential) -> Result<()> {
        if !db
            .prepare("SELECT 1 FROM grants WHERE verifier=? AND scope='owner'")?
            .exists([credential.verifier()])?
        {
            return Err(Error::Denied);
        }
        Ok(())
    }

    pub(crate) fn for_assistant(
        db: &Connection,
        credential: &Credential,
        assistant: &str,
    ) -> Result<Actor> {
        let (id, scope): (i64, String) = db
            .query_row(
                "SELECT id,scope FROM grants WHERE verifier=? AND (assistant=? OR scope='owner')",
                params![credential.verifier(), assistant],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or(Error::Denied)?;
        let scope = match scope.as_str() {
            "owner" => None,
            "forward" => Some(Scope::Forward),
            "review" => Some(Scope::Review),
            _ => return Err(Error::Denied),
        };
        Ok(Actor { id, scope })
    }

    /// Bind the final commit to the grant that approved it, never the forwarding grant.
    /// Grants cannot be repurposed; a replacement is always issued a new id.
    pub(crate) fn active(db: &Connection, id: i64) -> Result<bool> {
        Ok(db
            .prepare("SELECT 1 FROM grants WHERE id=? AND verifier IS NOT NULL")?
            .exists([id])?)
    }

    pub(crate) fn reviewer(db: &Connection, credential: &Credential, run: i64) -> Result<i64> {
        db.query_row("SELECT g.id FROM grants g JOIN runs r ON r.id=?
            WHERE g.verifier=? AND (g.scope='owner' OR (g.scope='review' AND g.assistant=r.assistant))",
            params![run,credential.verifier()],|r|r.get(0)).optional()?.ok_or(Error::Denied)
    }
}

impl Home {
    pub(crate) fn check_target(&self, db: &Connection, target: &Target) -> Result<()> {
        if target.home != self.id
            || !db
                .prepare("SELECT 1 FROM active_contacts WHERE id=?")?
                .exists([&target.assistant])?
        {
            return Err(Error::Denied);
        }
        Ok(())
    }

    pub fn bind(&self, owner: &Credential, target: &Target, scope: Scope) -> Result<Grant> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        let credential = Credential::issue()?;
        let label = match scope {
            Scope::Forward => "forward",
            Scope::Review => "review",
        };
        state.db.execute(
            "INSERT INTO grants(verifier,scope,assistant) VALUES (?,?,?)",
            params![credential.verifier(), label, target.assistant],
        )?;
        Ok(Grant {
            id: state.db.last_insert_rowid(),
            credential,
        })
    }

    /// Keep the origin id on old records but destroy its ability to authenticate.
    pub fn revoke(&self, owner: &Credential, id: i64) -> Result<()> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        if state.db.execute(
            "UPDATE grants SET verifier=NULL WHERE id=? AND scope!='owner'",
            [id],
        )? != 1
        {
            return Err(Error::Denied);
        }
        Ok(())
    }

    /// Revocation is idempotent for this grant only. Its id stays on old turns;
    /// never invalidate a replacement grant, an approver, or the admitted work.
    pub fn revoke_forwarder(&self, owner: &Credential, target: &Target, origin: i64) -> Result<()> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        // A retired contact has already lost its grants. Its owner must still
        // be able to finish removing the matching device from their vault.
        if target.home != self.id {
            return Err(Error::Denied);
        }
        if state.db.execute(
            "UPDATE grants SET verifier=NULL WHERE id=? AND assistant=? AND scope='forward'",
            params![origin, target.assistant],
        )? != 1
        {
            return Err(Error::Denied);
        }
        Ok(())
    }

    /// List revocable origins without exposing any key material. A disconnected
    /// client must not be required to come back online to be revoked.
    pub fn forwarders(&self, owner: &Credential, target: &Target, after: i64) -> Result<Vec<i64>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        let mut q = state.db.prepare(
            "SELECT id FROM grants WHERE assistant=? AND scope='forward' AND verifier IS NOT NULL
             AND id>? ORDER BY id LIMIT 64",
        )?;
        Ok(q.query_map(params![target.assistant, after], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?)
    }

    /// Changing the resource policy, even back to its old value, invalidates outstanding previews.
    pub fn allow_writes(&self, owner: &Credential, target: &Target, allow: bool) -> Result<()> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        state.db.execute(
            "UPDATE assistants SET writable=?1,policy=policy+1 WHERE id=?2 AND writable!=?1",
            params![allow, target.assistant],
        )?;
        Ok(())
    }
}
