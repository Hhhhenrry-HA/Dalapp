//! Resource authority for an admitted run. Only the owning home may grant resources,
//! choose recipients, or install a host. Model arguments can only narrow that scope.
mod access;
mod catalog;
mod delivery;
mod dispatch;
mod effects;
mod files;
mod host;
mod tools;

use crate::{Credential, Error, Grant, Home, Phase, Result, Target};
use rusqlite::{Connection, OptionalExtension, params};
use std::{collections::HashMap, sync::Mutex};

pub use access::{Access, Entry, Item, Kind, ProjectPermission, ServiceEdit};
pub(crate) use access::{active_skills, authority, directory};
pub use delivery::{Audience, Part, Reply};
pub(crate) use delivery::{preview_parts, validate_release};
pub use effects::{ActionStatus, CommandTail, Effect};
pub(crate) use effects::{forget_run, reconcile, settled, untouched};
pub(crate) use files::portable_versions;
pub use files::{File, FileVersion, ImportTarget, MAX_FILE_BYTES, ProjectFiles};
pub use host::{Control, Decision, McpTool, Outcome, Request, ResourceHost, Review};
pub use tools::WriteSide;

/// Combined raw stdout and stderr bytes retained for a confirmed command.
pub const MAX_COMMAND_OUTPUT: usize = 256 * 1024;

pub(crate) const PORTABLE_TABLES: &[&str] = &[
    "res_items",
    "res_grants",
    "res_routes",
    "res_actions",
    "res_files",
    "res_parts",
];

/// Called in the caller's recovery transaction. No process-local proof of approval,
/// command termination or remote completion can be reconstructed after a crash.
/// A chat dispatch wraps resource preparation. Only the resource journal knows
/// whether the process died before dispatch, after dispatch, or after confirmation.
pub(crate) fn recover_operations(db: &Connection) -> Result<()> {
    db.execute_batch(
        "UPDATE chat_operations AS c SET
        outcome=CASE a.state WHEN 'done' THEN 'confirmed' ELSE 'failed' END,
        receipt=a.receipt FROM res_actions a
        WHERE c.outcome='sent' AND c.kind='tool' AND c.id=a.operation
        AND c.run=a.run AND c.call_id=a.call_id
        AND a.state IN ('waiting','stopped','rejected','failed','done');",
    )?;
    db.execute("UPDATE runs SET phase=? WHERE phase IN (?,?,?) AND EXISTS(
        SELECT 1 FROM res_actions a WHERE a.run=runs.id AND a.state IN ('sent','stopping','unknown'))",
        params![Phase::Unconfirmed,Phase::Accepted,Phase::Requesting,Phase::Stopping])?;
    Ok(())
}

pub(crate) fn recover(db: &Connection) -> Result<()> {
    db.execute_batch(
        "UPDATE res_actions SET state='stopped' WHERE state='waiting';
        UPDATE res_actions SET state='unknown' WHERE state IN ('sent','stopping');
        DELETE FROM res_files WHERE private=1;",
    )?;
    Ok(())
}

pub(crate) fn disarm(db: &Connection) -> Result<()> {
    recover(db)?;
    db.execute_batch(
        "UPDATE res_grants SET access=0 WHERE access!=0;
        UPDATE res_routes SET active=0 WHERE active!=0;",
    )?;
    Ok(())
}

/// The worker and its host are scoped to one execution session. Live output and MCP
/// discovery are disposable; neither is authority to execute a later run.
pub struct Resources<'a> {
    home: &'a Home,
    owner: &'a Credential,
    host: &'a dyn ResourceHost,
    mcp: Mutex<HashMap<(i64, String), catalog::Remote>>,
}

impl<'a> Resources<'a> {
    pub fn new(home: &'a Home, owner: &'a Credential, host: &'a dyn ResourceHost) -> Self {
        Self {
            home,
            owner,
            host,
            mcp: Mutex::default(),
        }
    }

    fn authorize(&self, db: &Connection, target: &Target) -> Result<()> {
        Grant::owner(db, self.owner)?;
        self.home.check_target(db, target)
    }

    fn live(&self, db: &Connection, target: &Target, run: i64, write: bool) -> Result<()> {
        self.authorize(db, target)?;
        let scoped = db
            .query_row(
                "SELECT r.scope FROM runs r JOIN assistants a ON a.id=r.assistant
             WHERE r.id=? AND r.assistant=? AND r.phase IN (?,?)
             AND (?=0 OR (a.writable=1 AND a.policy=r.policy))",
                params![
                    run,
                    target.assistant,
                    Phase::Accepted,
                    Phase::Requesting,
                    write
                ],
                |row| row.get::<_, bool>(0),
            )
            .optional()?
            .ok_or(Error::Stale)?;
        if scoped {
            crate::channels::validate_live(db, run)?;
            if write && !crate::channels::may_write(db, run)? {
                return Err(Error::Denied);
            }
        }
        Ok(())
    }
}
