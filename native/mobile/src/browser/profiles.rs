//! Only login approved for sharing is persistent. Each other WebView
//! partition belongs to a single assistant's task, not an individual tab.
use super::{Bridge, Code, profile};
use jni::JNIEnv;
use serde_json::Value;
use std::collections::BTreeMap;

#[derive(PartialEq, Eq, PartialOrd, Ord)]
enum Partition {
    Offline,
    Public,
    Private,
}

#[derive(Default)]
pub(super) struct Profiles {
    live: BTreeMap<(String, i64, Partition), String>,
    retired: Vec<String>,
}

impl Profiles {
    pub(super) fn for_page(&mut self, env: &mut JNIEnv, work: &Value) -> Bridge<String> {
        let partition = match work["mode"].as_str() {
            Some("offline") => Partition::Offline,
            Some("static" | "public") => Partition::Public,
            Some("interactive" | "incognito") => Partition::Private,
            _ => return Err(Code::Invalid),
        };
        let who = work["assistant"].as_str().ok_or(Code::Invalid)?;
        let run = work["run"].as_i64().ok_or(Code::Invalid)?;
        let key = (who.to_owned(), run, partition);
        if let Some(name) = self.live.get(&key) {
            return Ok(name.clone());
        }
        let name = profile(env, true)?;
        self.live.insert(key, name.clone());
        Ok(name)
    }

    pub(super) fn release(&mut self, finished: impl Fn(&str, i64) -> bool) {
        self.live.retain(|(owner, run, _), name| {
            if !finished(owner, *run) {
                return true;
            }
            self.retired.push(name.clone());
            false
        });
    }

    pub(super) fn take_retired(&mut self) -> Vec<String> {
        std::mem::take(&mut self.retired)
    }
}
