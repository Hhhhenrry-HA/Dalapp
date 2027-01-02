//! Actions from the Android WebView. Window and operation IDs are assigned by
//! the resident. Only the result of a page script has an open-ended shape.
use super::{Audience, Site, SiteClear};
use serde::Deserialize;
use serde_json::Value;
use std::collections::BTreeMap;

#[derive(Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum BrowserGesture {
    Take,
    Give,
    Upload,
    ClosePage,
    CloseTask,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct PageGesture {
    pub kind: BrowserGesture,
    pub assistant: String,
    pub run: i64,
    pub page: String,
    pub revision: u64,
    pub operation: Option<String>,
}

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
pub(super) enum BrowserCommand {
    ProfileCleanup,
    RetiredProfiles {
        names: Vec<String>,
    },
    Settings,
    SiteScope {
        input: String,
    },
    SiteTarget {
        profile: String,
        wipe: SiteClear,
    },
    SiteCleared {
        profile: String,
        wipe: SiteClear,
    },
    SaveLogin {
        revision: u64,
        enabled: bool,
    },
    Clear {
        revision: u64,
    },
    Revoke {
        revision: u64,
        grant: Site,
    },
    Erase {
        revision: u64,
        site: String,
        input: String,
    },
    Allow {
        window: u64,
        operation: String,
        remember: bool,
    },
    Attach {
        audience: Audience,
        assistant: Option<String>,
    },
    Detach {
        window: u64,
    },
    Gesture {
        window: u64,
        input: PageGesture,
    },
    Next {
        window: u64,
        running: Vec<String>,
        revisions: BTreeMap<String, u64>,
    },
    Resource {
        window: u64,
        page: String,
        url: String,
        method: String,
        main: bool,
        initial: bool,
        agent: Option<String>,
    },
    Navigation {
        window: u64,
        page: String,
        url: String,
    },
    Download {
        window: u64,
        page: String,
        operation: String,
    },
    Current {
        window: u64,
        operation: String,
    },
    Finish {
        window: u64,
        operation: String,
        failed: bool,
        revision: Option<u64>,
        result: Option<Value>,
    },
}
