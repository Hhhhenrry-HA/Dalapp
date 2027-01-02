//! Resource authority for an admitted run. Only the owning home may grant resources,
//! choose recipients, or install a host. Model arguments can only narrow that scope.
mod access;
mod catalog;
mod delivery;
mod dispatch;
mod effects;
mod files;
mod host;
mod memory;
pub(crate) use memory::organizer;
mod portraits;
mod proposals;
mod references;
pub(crate) mod review_text;
pub use review_text::reviewable_command;
mod shell;
mod skills;
mod tools;
mod web;
pub(crate) mod workspace;
pub use workspace::{
    DocumentAction, EntryKey, PREVIEW_BYTES, TerminalBase, Workspace, WorkspaceAction, WorkspaceChoice,
    WorkspaceFile, WorkspaceNamePreview, WorkspaceNaming, WorkspaceRead,
};

use crate::{Credential, Error, Grant, Home, Phase, Result, Target};
use rusqlite::{Connection, OptionalExtension, params};
use std::{collections::HashMap, sync::Mutex};

pub(crate) use access::join_library;
pub use access::{Access, Item, Kind, ProjectPermission, ServiceEdit, TaskSpace};
pub(crate) use access::{active_skills, authority, directory, record_skill_reads};
pub use catalog::McpCost;
pub use delivery::{Audience, Part, Reply};
pub(crate) use delivery::{preview_parts, published_to, validate_release};
pub use effects::{ActionStatus, CommandTail, Effect};
pub(crate) use effects::{forget_run, reconcile, settled, untouched};
pub(crate) use files::portable_versions;
pub use files::{
    File, FileImage, FileVersion, ImportTarget, MAX_FILE_BYTES, MAX_INPUT_BYTES, ProjectFiles,
    image_delivery,
};
pub use host::{
    Control, Decision, ImageReference, McpTool, Outcome, PortraitPolicy, PublicReader, Request,
    ResourceHost, Review, VoiceGenerator,
};
pub use memory::{MemoryBook, MemoryCursor, MemoryDoc, MemoryEdit, MemoryKey, MemoryPage};
pub use portraits::{PortraitEdit, PortraitRequest};
pub use shell::{
    RemoteShell, ShellReview, ShellHistoryDetails, ShellHistoryOutput, ShellHistoryState,
    ShellHistoryTermination, ShellOutputInfo,
};
pub(crate) use shell::{ShellHistoryReceipt, ShellTool};
pub(crate) use skills::install_starters;
pub use skills::{MAX_SKILL_BYTES, Skill, SkillDraft, SkillLibrary, SkillSource};
pub(crate) use tools::encode_image;
pub(crate) use tools::vision_evidence;
pub use tools::{
    LargeWrite, MediaPart, MediaPreview, PartFile, ReviewDetail, ReviewedTransfer, ReviewSummary, ReviewedDevice, WritePreview,
    WriteSide,
};

/// Combined raw stdout and stderr bytes retained for a confirmed command.
pub const MAX_COMMAND_OUTPUT: usize = 256 * 1024;

pub const MAX_WEB_RESULTS: usize = 10;
/// File slots in a single reviewed reply, including a batch of generated images.
pub const MAX_REPLY_FILES: usize = 8;
pub const MAX_BROWSER_PAGES: usize = 6;

pub(crate) const PORTABLE_TABLES: &[&str] = &[
    "res_items",
    "res_skills",
    "res_folders",
    "res_grants",
    "res_routes",
    "res_actions",
    "res_files",
    "res_portraits",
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
        "UPDATE res_actions SET state=CASE state WHEN 'waiting' THEN 'stopped' ELSE 'unknown' END
          WHERE state IN ('waiting','sent','stopping');
        DELETE FROM res_files WHERE private=1;",
    )?;
    Ok(())
}

pub(crate) fn disarm(db: &Connection) -> Result<()> {
    recover(db)?;
    db.execute_batch(
        "UPDATE res_items SET share_new=0 WHERE share_new!=0;
        UPDATE res_grants SET access=0 WHERE access!=0;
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
    pages: Mutex<web::Pages>,
    // One decoded attachment per worker; ownership is rechecked on every page.
    document: Mutex<Option<(i64, String, String)>>,
    mcp: Mutex<HashMap<(i64, String), catalog::Remote>>,
}

impl<'a> Resources<'a> {
    pub fn new(home: &'a Home, owner: &'a Credential, host: &'a dyn ResourceHost) -> Self {
        Self {
            home,
            owner,
            host,
            mcp: Mutex::default(),
            pages: Mutex::default(),
            document: Mutex::default(),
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
