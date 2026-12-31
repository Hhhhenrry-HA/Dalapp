use super::{Connection, Error, Report, Result, database, history, library, parse, snapshot};
use rusqlite::{OptionalExtension, params};
use serde::Deserialize;
use std::path::Path;

#[derive(Default, Deserialize)]
#[serde(default)]
struct Expression {
    gender: String,
    appearance: String,
    portraits: Vec<Portrait>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Portrait {
    id: String,
    mime_type: String,
    size_bytes: usize,
}

#[derive(Deserialize)]
struct Profile {
    id: String,
    name: String,
    #[serde(default)]
    identity: String,
    #[serde(default)]
    soul: String,
    #[serde(default)]
    expression: Expression,
}

fn owner(db: &Connection, user: String) -> Result<()> {
    if !user.is_empty() {
        db.execute(
            "INSERT INTO owner_profile(singleton,body,revision) VALUES(1,?,1)",
            [user],
        )?;
    }
    Ok(())
}

pub(super) fn local_id(id: &str) -> String {
    id.replace('-', "").to_ascii_lowercase()
}

fn person(db: &Connection, profile: &Profile, report: &mut Report) -> Result<String> {
    let expr = &profile.expression;
    if !crate::chat::attachments::valid_id(&profile.id)
        || !crate::chat::valid_display_name(&profile.name)
    {
        return Err(Error::Content);
    }
    let id = local_id(&profile.id);
    db.execute("INSERT INTO assistants(id,name,has_source,persona,style,gender,appearance,profile_revision)
        VALUES(?,?,0,?,?,?,?,1)",params![id,profile.name,profile.identity,profile.soul,expr.gender,expr.appearance])?;
    report.assistants += 1;
    Ok(id)
}

fn photo(
    db: &Connection,
    id: &str,
    index: usize,
    reference: &Portrait,
    bytes: Vec<u8>,
) -> Result<()> {
    if bytes.len() != reference.size_bytes {
        return Err(Error::Content);
    }
    db.execute(
        "INSERT INTO res_portraits(assistant,slot,sha256,mime,bytes,preferred) VALUES(?,?,?,?,?,?)",
        params![
            id,
            index as i64,
            crate::digest(&bytes),
            reference.mime_type,
            bytes,
            index == 0
        ],
    )?;
    Ok(())
}

pub(super) fn phone(root: &Path, db: &Connection, r: &mut Report) -> Result<()> {
    let store = root.join("dalapp.db");
    let homes = root.join("assistants");
    if snapshot::present(&store)? {
        let old = database(&store, 17, 0)?;
        if let Some(user) = old
            .query_row(
                "SELECT user FROM assistant_home WHERE singleton=0",
                [],
                |row| row.get(0),
            )
            .optional()?
        {
            owner(db, user)?;
        }
        let mut people = old.prepare(
            "SELECT c.id,c.title,a.identity,a.soul,a.expressionJson,a.memoryKey,c.presetId
            FROM local_assistants a JOIN conversations c ON c.id=a.conversationId
            WHERE c.journalHomeKey IS NULL ORDER BY c.createdAt,c.id",
        )?;
        let mut rows = people.query([])?;
        let mut keys = std::collections::HashSet::new();
        while let Some(row) = rows.next()? {
            let profile = Profile {
                id: row.get(0)?,
                name: row.get(1)?,
                identity: row.get(2)?,
                soul: row.get(3)?,
                expression: parse(row.get::<_, Option<String>>(4)?.as_deref().unwrap_or("{}"))?,
            };
            let key: String = row.get(5)?;
            if !crate::chat::attachments::valid_id(&key) || !keys.insert(key.to_ascii_lowercase()) {
                return Err(Error::Content);
            }
            let id = person(db, &profile, r)?;
            for (slot, item) in profile.expression.portraits.iter().enumerate() {
                let bytes = old.query_row(
                    "SELECT bytes FROM assistant_portraits WHERE owner=? AND id=?",
                    params![profile.id, item.id],
                    |row| row.get(0),
                )?;
                photo(db, &id, slot, item, bytes)?;
            }
            super::models::select(db, &id, row.get(6)?)?;
            library::material(db, &homes.join(key), Some(&id), r)?;
            history::phone(&old, db, root, &profile.id, &id, r)?;
        }
        if r.assistants
            != old.query_row("SELECT count(*) FROM local_assistants", [], |row| {
                row.get::<_, i64>(0)
            })?
        {
            return Err(Error::Content);
        }
        super::tasks::plans(&old, db, false, r)?;
    } else if snapshot::present(&homes)? {
        return Err(Error::Missing);
    }
    library::material(db, &homes.join("shared"), None, r)?;
    library::phone_skills(db, &root.join("skills"), r)
}

pub(super) fn host(root: &Path, db: &Connection, r: &mut Report) -> Result<()> {
    let old = database(&root.join("server.sqlite"), 13, 0x44414c50)?;
    owner(
        db,
        old.query_row("SELECT user FROM device WHERE singleton=1", [], |row| {
            row.get(0)
        })?,
    )?;
    let homes = root.join("assistants");
    let mut people =
        old.prepare("SELECT id,profile FROM assistants WHERE profile IS NOT NULL ORDER BY id")?;
    let mut rows = people.query([])?;
    while let Some(row) = rows.next()? {
        let profile: Profile = parse(&row.get::<_, String>(1)?)?;
        if profile.id != row.get::<_, String>(0)? {
            return Err(Error::Conflict);
        }
        let id = person(db, &profile, r)?;
        for (slot, item) in profile.expression.portraits.iter().enumerate() {
            let bytes = old.query_row(
                "SELECT body FROM friend_portrait WHERE owner=? AND id=?",
                params![profile.id, item.id],
                |row| row.get(0),
            )?;
            photo(db, &id, slot, item, bytes)?;
        }
        library::material(db, &homes.join(&profile.id), Some(&id), r)?;
        history::host(&old, db, &profile.id, &id, r)?;
    }
    library::material(db, &homes.join("shared"), None, r)?;
    library::host_skills(db, &old, r)?;
    super::tasks::plans(&old, db, true, r)?;
    r.services_to_authorize=old.query_row("SELECT count(*) FROM sharing WHERE kind IN ('sync','service','mcp') AND payload IS NOT NULL",[],|row|row.get(0))?;
    Ok(())
}
