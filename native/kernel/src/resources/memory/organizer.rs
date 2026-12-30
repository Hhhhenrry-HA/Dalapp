//! A consolidation has its own narrowly scoped tool host. No operation
//! reaches the interactive approval or delivery path. Reads see earlier
//! staged edits; the only SQLite writes happen in the final transaction.
use super::{Error, Item, Kind, Result, Target, access};
use crate::chat::{ToolCall, ToolSpec};
use rusqlite::{Connection, params};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::{BTreeMap, BTreeSet};

const SEARCH: &str = "memory_search";
const CREATE: &str = "memory_create";
const SAVE: &str = "memory_save";

pub(crate) fn specs() -> Vec<ToolSpec> {
    let string = json!({"type":"string"});
    let tool = |name: &str, description: &str, properties: Value, required: &[&str]| ToolSpec {
        name: name.into(),
        description: description.into(),
        parameters: json!({"type":"object","properties":properties,"required":required,"additionalProperties":false}),
    };
    vec![
        tool(
            SEARCH,
            "Find authorized entries by literal name or body. Read before updating. Returns items with id, name, owner (null for shared), body and revision.",
            json!({"query":string}),
            &["query"],
        ),
        tool(
            CREATE,
            "Create one Markdown memory under a stable name. Use shared=true only for facts useful to any assistant. Returns id, name and revision.",
            json!({"name":string,"body":string,"shared":{"type":"boolean"}}),
            &["name", "body", "shared"],
        ),
        tool(
            SAVE,
            "Update an existing entry from memory_search or memory_create. Preserve its name, scope and unrelated content. Supply the entire new Markdown body.",
            json!({"id":string,"revision":{"type":"integer"},"name":string,"body":string}),
            &["id", "revision", "name", "body"],
        ),
    ]
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Search {
    query: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Create {
    name: String,
    body: String,
    shared: bool,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Save {
    id: String,
    revision: i64,
    name: String,
    body: String,
}

fn parse<T: serde::de::DeserializeOwned>(call: &ToolCall) -> Result<T> {
    serde_json::from_value(call.arguments.clone()).map_err(|_| Error::Format)
}

pub(crate) struct Draft {
    target: Target,
    index: String,
    observed: BTreeMap<String, access::Permit>,
    edits: BTreeMap<String, (Item, i64)>,
    uncited: BTreeSet<(Option<String>, String)>,
}

fn citation(body: &str, sources: &[i64]) -> Option<i64> {
    let record = |part: &str| {
        if part.starts_with('0') || !part.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        part.parse::<i64>()
            .ok()
            .filter(|n| sources.binary_search(n).is_ok())
    };
    body.split("[#")
        .skip(1)
        .filter_map(|part| part.split_once(']'))
        .find_map(|(span, _)| {
            if let Some((start, end)) = span.split_once('-') {
                let first = record(start)?;
                (first <= record(end)?).then_some(first)
            } else {
                record(span)
            }
        })
}

fn index(db: &Connection, target: &Target) -> Result<String> {
    let (entries, _) = access::directory(db, &target.assistant, None, 2400, false)?;
    Ok(entries
        .into_iter()
        .filter(|e| e.kind == Kind::Memory)
        .map(|e| e.line)
        .collect::<Vec<_>>()
        .join("\n"))
}

impl Draft {
    pub(crate) fn new(db: &Connection, target: Target) -> Result<Self> {
        Ok(Self {
            index: index(db, &target)?,
            target,
            observed: BTreeMap::new(),
            edits: BTreeMap::new(),
            uncited: BTreeSet::new(),
        })
    }

    pub(crate) fn directory(&self) -> String {
        let mut header = format!(
            "Memory directory (use memory_search for full entries):\n{}",
            self.index
        );
        for (item, _) in self.edits.values() {
            header.push('\n');
            header.push_str(
                &json!({"name":item.name,"scope":if item.owner.is_none(){"shared"}else{"private"}})
                    .to_string(),
            );
        }
        header
    }
    pub(crate) fn check(&self, db: &Connection) -> Result<()> {
        if index(db, &self.target)? != self.index {
            return Err(Error::Stale);
        }
        for (id, previous) in &self.observed {
            if access::memory_permit(db, &self.target, id)? != *previous {
                return Err(Error::Stale);
            }
        }
        Ok(())
    }

    fn search(&mut self, db: &Connection, query: &str) -> Result<Value> {
        let mut entries = access::search(db, &self.target, None, Kind::Memory, query)?;
        entries.retain(|item| !self.edits.contains_key(&item.id));
        for item in &entries {
            if !self.observed.contains_key(&item.id) {
                self.observed.insert(
                    item.id.clone(),
                    access::memory_permit(db, &self.target, &item.id)?,
                );
            }
        }
        let changed = self
            .edits
            .values()
            .map(|(item, _)| item)
            .filter(|item| item.name.contains(query) || item.body.contains(query));
        Ok(json!({"items":changed.chain(&entries).take(32).collect::<Vec<_>>()}))
    }

    fn unique(&self, db: &Connection, item: &Item) -> Result<()> {
        if db
            .prepare_cached(
                "SELECT 1 FROM res_items WHERE owner IS ? AND kind='memory' AND name=?",
            )?
            .exists(params![item.owner, item.name])?
        {
            return Err(Error::Conflict);
        }
        Ok(())
    }

    pub(crate) fn needs_citations(&self) -> bool {
        !self.uncited.is_empty()
    }

    pub(crate) fn apply(
        &mut self,
        db: &Connection,
        call: &ToolCall,
        sources: &[i64],
    ) -> Result<Value> {
        let item = match call.name.as_str() {
            SEARCH => return self.search(db, &parse::<Search>(call)?.query),
            CREATE => {
                let Create { name, body, shared } = parse(call)?;
                let item = Item {
                    id: crate::unique()?,
                    kind: Kind::Memory,
                    owner: (!shared).then(|| self.target.assistant.clone()),
                    name: super::new_path(&name)?,
                    body,
                    revision: 1,
                };
                self.unique(db, &item)?;
                if self
                    .edits
                    .values()
                    .any(|(e, _)| e.owner == item.owner && e.name == item.name)
                {
                    return Err(Error::Conflict);
                }
                item
            }
            SAVE => {
                let Save {
                    id,
                    revision,
                    name,
                    body,
                } = parse(call)?;
                let mut item = if let Some((edited, _)) = self.edits.get(&id) {
                    edited.clone()
                } else {
                    let read = self.observed.get(&id).ok_or(Error::Denied)?;
                    if !read.write {
                        return Err(Error::Denied);
                    }
                    read.item.clone()
                };
                if item.name != name || item.revision != revision {
                    return Err(Error::Stale);
                }
                if let Some(old) = self.observed.get(&id) {
                    item.revision = old.item.revision + i64::from(body != old.item.body);
                }
                item.body = body;
                item
            }
            _ => return Err(Error::Denied),
        };
        access::validate(Kind::Memory, &item.name, &item.body)?;
        if item.body.trim().is_empty() {
            return Err(Error::Invalid);
        }
        let topic = (item.owner.clone(), item.name.clone());
        let Some(first) = citation(super::split(&item.body).1, sources) else {
            self.uncited.insert(topic);
            return Ok(
                json!({"error":"citation_required","instruction":"Nothing saved. Retry this entry citing an actual record from this block, as [#number] or [#start-end]."}),
            );
        };
        self.uncited.remove(&topic);
        let response = json!({"id":item.id,"name":item.name,"revision":item.revision});
        self.edits.insert(item.id.clone(), (item, first));
        Ok(response)
    }

    pub(crate) fn commit(self, db: &Connection, through: i64) -> Result<usize> {
        self.check(db)?;
        let mut count = 0;
        for (item, first) in self.edits.values() {
            let old = self.observed.get(&item.id).map(|p| &p.item);
            if let Some(old) = old {
                if old.body == item.body {
                    continue;
                }
                access::update(db, old, old.revision, &item.name, &item.body)?;
            } else {
                self.unique(db, item)?;
                access::insert_with_id(
                    db,
                    &item.id,
                    Kind::Memory,
                    item.owner.as_deref(),
                    &item.name,
                    &item.body,
                )?;
                if item.owner.is_none() {
                    access::share_library(db, &item.id, true)?;
                }
            }
            db.execute("INSERT INTO res_memory_undo(assistant,first_seq,through_seq,item,prior_revision,prior_body,revision)
                VALUES(?,?,?,?,?,?,?)",params![self.target.assistant,first,through,item.id,
                    old.map(|i|i.revision),old.map(|i|&i.body),item.revision])?;
            count += 1;
        }
        Ok(count)
    }
}

pub(crate) fn undo(
    db: &Connection,
    assistant: &str,
    item: &str,
    revision: i64,
    before: Option<&str>,
) -> Result<()> {
    let current = access::by_id(db, item)?;
    if current.kind != Kind::Memory || current.owner.as_ref().is_some_and(|who| who != assistant) {
        return Err(Error::Denied);
    }
    if current.revision != revision {
        return Err(Error::Stale);
    }
    if let Some(original) = before {
        access::update(db, &current, revision, &current.name, original)?;
    } else {
        access::remove(db, item, revision)?;
    }
    Ok(())
}
