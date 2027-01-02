//! The project namespace lives in SQLite. A path is a label, never passed to OS APIs.
use super::{Kind, Resources, access};
use crate::{Error, Grant, Result, Target, digest, unique};
use rusqlite::{Connection, OptionalExtension, Row, params};
use serde::{Deserialize, Serialize};

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ImageIssue {
    #[serde(skip_serializing_if = "Option::is_none")]
    requested_format: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    missing_animation: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    missing_transparency: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    unavailable: Option<usize>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileImage {
    mime: String,
    extension: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    image_issue: Option<ImageIssue>,
}

/// Metadata only: never change the approved path, file identity or original bytes.
pub fn image_delivery(
    options: &serde_json::Value,
    info: &serde_json::Value,
    unavailable: usize,
) -> Result<FileImage> {
    let mime = info["mime"].as_str().ok_or(Error::Content)?;
    let extension = info["extension"].as_str().ok_or(Error::Content)?;
    let format = options["output_format"].as_str();
    let requested_format = format
        .filter(|fmt| mime != format!("image/{fmt}"))
        .map(str::to_ascii_uppercase);
    let missing_animation = format == Some("gif") && info["frames"].as_u64().unwrap_or(1) < 2;
    let missing_transparency = options["background"] == "transparent" && info["hasAlpha"] != true;
    let image_issue = (requested_format.is_some()
        || missing_animation
        || missing_transparency
        || unavailable > 0)
        .then_some(ImageIssue {
            requested_format,
            missing_animation: missing_animation.then_some(true),
            missing_transparency: missing_transparency.then_some(true),
            unavailable: (unavailable > 0).then_some(unavailable),
        });
    Ok(FileImage {
        mime: mime.into(),
        extension: extension.into(),
        image_issue,
    })
}

pub const MAX_FILE_BYTES: usize = 8 * 1024 * 1024;
/// Single owner input, also exported to the Android stream reader.
pub const MAX_INPUT_BYTES: usize = 20_971_520;

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct FileVersion {
    pub id: String,
    pub project: String,
    pub path: String,
    pub revision: i64,
    pub kind: String,
    pub digest: String,
    pub size: usize,
    pub source: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub image: Option<FileImage>,
}

impl FileVersion {
    /// Only stored metadata is displayed. A caller need not echo presentation notes.
    pub(super) fn matches_receipt(mut self, wanted: &Self) -> bool {
        self.image.clone_from(&wanted.image);
        self == *wanted
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct File {
    pub version: FileVersion,
    pub bytes: Vec<u8>,
}

pub(super) fn path_ok(path: &str) -> bool {
    !path.is_empty()
        && path.len() <= 512
        && !path.contains(['\\', ':'])
        && !path.chars().any(char::is_control)
        && path.split('/').all(|p| {
            !p.is_empty()
                && p.trim() == p
                && !p.ends_with('.')
                && p.len() <= 240
                && !p.starts_with(".dalapp-txn-")
        })
}

fn version(row: &Row<'_>) -> rusqlite::Result<FileVersion> {
    Ok(FileVersion {
        id: row.get(0)?,
        project: row.get(1)?,
        path: row.get(2)?,
        revision: row.get(3)?,
        kind: row.get(4)?,
        digest: row.get(5)?,
        size: row.get::<_, u32>(6)? as usize,
        source: row.get(7)?,
        image: row
            .get::<_, Option<String>>(8)?
            .map(|s| {
                serde_json::from_str(&s).map_err(|e| {
                    rusqlite::Error::FromSqlConversionFailure(
                        8,
                        rusqlite::types::Type::Text,
                        Box::new(e),
                    )
                })
            })
            .transpose()?,
    })
}

const COLUMNS: &str = "id,project,path,revision,kind,sha256,length(bytes),source,image_info";

pub(crate) fn portable_versions(db: &Connection) -> Result<Vec<FileVersion>> {
    let mut stmt = db.prepare(&format!(
        "SELECT {COLUMNS} FROM res_files WHERE private=0 ORDER BY project,path,revision"
    ))?;
    Ok(stmt
        .query_map([], version)?
        .collect::<rusqlite::Result<_>>()?)
}

/// A removal is a new, empty version of this kind. Earlier versions stay readable
/// by id; the path itself no longer has a head.
pub(super) const DELETED: &str = "deleted";

/// The latest version of each path, without removed paths.
pub(super) const CURRENT: &str = "FROM res_files f WHERE f.project=?1 AND f.private=0 AND f.kind!='deleted'
    AND NOT EXISTS (SELECT 1 FROM res_files t WHERE t.project=f.project AND t.path=f.path AND t.private=0 AND t.revision>f.revision)";

pub(super) fn head(db: &Connection, project: &str, path: &str) -> Result<Option<FileVersion>> {
    if !path_ok(path) {
        return Err(Error::Invalid);
    }
    let latest = db.query_row(&format!("SELECT {COLUMNS} FROM res_files WHERE project=? AND path=? AND private=0 ORDER BY revision DESC LIMIT 1"),
        params![project,path],version).optional()?;
    Ok(latest.filter(|v| v.kind != DELETED))
}

fn next_revision(db: &Connection, project: &str, path: &str) -> Result<i64> {
    Ok(db.query_row(
        "SELECT coalesce(max(revision),0)+1 FROM res_files WHERE project=? AND path=? AND private=0",
        params![project, path],
        |r| r.get(0),
    )?)
}

pub(super) fn list(db: &Connection, project: &str, query: &str) -> Result<Vec<FileVersion>> {
    Ok(page(db, project, query, 0, 128)?.0)
}

/// Current files whose path contains `query`, ordered by path. Returns the page
/// and the total number of matches.
pub(super) fn page(
    db: &Connection,
    project: &str,
    query: &str,
    offset: usize,
    limit: usize,
) -> Result<(Vec<FileVersion>, usize)> {
    if query.len() > 512 {
        return Err(Error::Invalid);
    }
    let total = db.query_row(
        &format!("SELECT count(*) {CURRENT} AND instr(f.path,?2)>0"),
        params![project, query],
        |r| r.get::<_, i64>(0),
    )? as usize;
    let mut stmt = db.prepare(&format!(
        "SELECT {} {CURRENT} AND instr(f.path,?2)>0 ORDER BY f.path LIMIT ?3 OFFSET ?4",
        COLUMNS_F
    ))?;
    let files = stmt
        .query_map(
            params![project, query, limit as i64, offset as i64],
            version,
        )?
        .collect::<rusqlite::Result<_>>()?;
    Ok((files, total))
}

pub(super) const PAGE_MAX: usize = 300;

pub(super) fn page_limit(limit: usize) -> Result<usize> {
    if limit == 0 || limit > PAGE_MAX {
        return Err(Error::Invalid);
    }
    Ok(limit)
}

const COLUMNS_F: &str =
    "f.id,f.project,f.path,f.revision,f.kind,f.sha256,length(f.bytes),f.source,f.image_info";

/// Current files whose path matches a case-insensitive glob. Returns the page
/// and the total number of matches.
pub(super) fn find(
    db: &Connection,
    project: &str,
    pattern: &str,
    offset: usize,
    limit: usize,
) -> Result<(Vec<FileVersion>, usize)> {
    if pattern.is_empty() || pattern.len() > 256 {
        return Err(Error::Invalid);
    }
    let mut stmt = db.prepare(&format!("SELECT {COLUMNS_F} {CURRENT} ORDER BY f.path"))?;
    let mut total = 0;
    let mut files = Vec::new();
    for row in stmt.query_map(params![project], version)? {
        let v = row?;
        if glob(pattern, &v.path) {
            if total >= offset && files.len() < limit {
                files.push(v);
            }
            total += 1;
        }
    }
    Ok((files, total))
}

/// `*` and `?` stay within one path segment, `**` spans segments and `**/`
/// also matches no directory. A pattern without `/` matches the file name.
pub(super) fn glob(pattern: &str, path: &str) -> bool {
    enum T {
        Lit(char),
        One,
        Star,
        Deep,
        Dirs,
    }
    let subject = if pattern.contains('/') {
        path
    } else {
        path.rsplit('/').next().unwrap_or(path)
    };
    let p: Vec<char> = pattern.to_lowercase().chars().collect();
    let s: Vec<char> = subject.to_lowercase().chars().collect();
    let mut tokens = Vec::new();
    let mut i = 0;
    while i < p.len() {
        tokens.push(match (p[i], p.get(i + 1), p.get(i + 2)) {
            ('*', Some('*'), Some('/')) => {
                i += 2;
                T::Dirs
            }
            ('*', Some('*'), _) => {
                i += 1;
                T::Deep
            }
            ('*', ..) => T::Star,
            ('?', ..) => T::One,
            (c, ..) => T::Lit(c),
        });
        i += 1;
    }
    let (m, n) = (tokens.len(), s.len());
    let at = |i: usize, j: usize| i * (n + 1) + j;
    let mut dp = vec![false; (m + 1) * (n + 1)];
    dp[at(m, n)] = true;
    for i in (0..m).rev() {
        for j in (0..=n).rev() {
            dp[at(i, j)] = match tokens[i] {
                T::Lit(c) => j < n && s[j] == c && dp[at(i + 1, j + 1)],
                T::One => j < n && s[j] != '/' && dp[at(i + 1, j + 1)],
                T::Star => dp[at(i + 1, j)] || (j < n && s[j] != '/' && dp[at(i, j + 1)]),
                T::Deep => dp[at(i + 1, j)] || (j < n && dp[at(i, j + 1)]),
                T::Dirs => dp[at(i + 1, j)] || (j..n).any(|k| s[k] == '/' && dp[at(i + 1, k + 1)]),
            };
        }
    }
    dp[at(0, 0)]
}

/// One matching line of a current file version.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileHit {
    pub path: String,
    pub version: String,
    pub line: usize,
    pub text: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct FileMatches {
    pub matches: Vec<FileHit>,
    /// Matches in the searched files, including those outside this page.
    pub total: usize,
    /// Current files under the prefix that were not searched: not UTF-8, or past the byte budget.
    pub skipped: Vec<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct FilePage {
    pub files: Vec<FileVersion>,
    pub total: usize,
}

/// Case-insensitive literal search, line by line, through current UTF-8 files
/// whose path starts with `prefix`. `total` counts matches in searched files.
pub(super) fn search(
    db: &Connection,
    project: &str,
    text: &str,
    prefix: &str,
    offset: usize,
    limit: usize,
) -> Result<FileMatches> {
    const BUDGET: usize = 32 * 1024 * 1024;
    const LINE: usize = 400;
    if text.is_empty() || text.len() > 1024 || prefix.len() > 512 {
        return Err(Error::Invalid);
    }
    let needle = text.to_lowercase();
    let mut stmt = db.prepare(&format!(
        "SELECT {COLUMNS_F},f.bytes {CURRENT} AND substr(f.path,1,length(?2))=?2 ORDER BY f.path"
    ))?;
    let mut rows = stmt.query(params![project, prefix])?;
    let mut found = FileMatches {
        matches: Vec::new(),
        total: 0,
        skipped: Vec::new(),
    };
    let mut used = 0usize;
    while let Some(row) = rows.next()? {
        let v = version(row)?;
        if used + v.size > BUDGET {
            found.skipped.push(v.path);
            continue;
        }
        let bytes: Vec<u8> = row.get(9)?;
        used += bytes.len();
        let Ok(body) = String::from_utf8(bytes) else {
            found.skipped.push(v.path);
            continue;
        };
        for (n, line) in body.lines().enumerate() {
            if line.to_lowercase().contains(&needle) {
                if found.total >= offset && found.matches.len() < limit {
                    let mut text = line.to_owned();
                    if text.len() > LINE {
                        let mut end = LINE;
                        while !text.is_char_boundary(end) {
                            end -= 1;
                        }
                        text.truncate(end);
                    }
                    found.matches.push(FileHit {
                        path: v.path.clone(),
                        version: v.id.clone(),
                        line: n + 1,
                        text,
                    });
                }
                found.total += 1;
            }
        }
    }
    Ok(found)
}

#[derive(Clone, Debug, PartialEq, Eq, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Replace {
    pub old: String,
    pub new: String,
}

/// Each `old` must occur exactly once in the base text and the replaced spans
/// must not overlap. Positions refer to the base, not to earlier replacements.
pub(super) fn apply(base: &str, edits: &[Replace]) -> Result<String> {
    if edits.is_empty() || edits.len() > 64 {
        return Err(Error::Invalid);
    }
    let mut spans = Vec::with_capacity(edits.len());
    for edit in edits {
        if edit.old.is_empty() {
            return Err(Error::Invalid);
        }
        let mut found = base.match_indices(edit.old.as_str());
        let (Some((start, _)), None) = (found.next(), found.next()) else {
            return Err(Error::Invalid);
        };
        spans.push((start, start + edit.old.len(), edit.new.as_str()));
    }
    spans.sort_by_key(|s| s.0);
    if spans.windows(2).any(|w| w[0].1 > w[1].0) {
        return Err(Error::Invalid);
    }
    let mut out = String::with_capacity(base.len());
    let mut at = 0;
    for (start, end, new) in spans {
        out.push_str(&base[at..start]);
        out.push_str(new);
        at = end;
    }
    out.push_str(&base[at..]);
    if out.len() > MAX_FILE_BYTES {
        return Err(Error::Invalid);
    }
    Ok(out)
}

/// A preview may only be inspected by the same run that created it.
pub(super) fn load(
    db: &Connection,
    project: &str,
    id: &str,
    preview_run: Option<i64>,
) -> Result<File> {
    let file=db.query_row(&format!("SELECT {COLUMNS},bytes FROM res_files WHERE id=? AND project=? AND length(bytes)<=? AND kind!='deleted'
        AND (private=0 OR producer IN (SELECT operation FROM res_actions WHERE run=? AND state='done'))"),
        params![id,project,MAX_INPUT_BYTES as i64,preview_run],|r|Ok(File{version:version(r)?,bytes:r.get(9)?}))
        .optional()?.ok_or(Error::Missing)?;
    if digest(&file.bytes) != file.version.digest {
        return Err(Error::Content);
    }
    Ok(file)
}

pub(super) fn unlocked(db: &Connection, project: &str, except: Option<&str>) -> Result<()> {
    if db.prepare("SELECT 1 FROM res_actions a WHERE a.project=?1 AND a.state IN ('sent','stopping','unknown')
        AND a.operation IS NOT ?2 AND NOT (a.tool='browser_capture' AND EXISTS (
            SELECT 1 FROM res_actions b WHERE b.operation=?2 AND b.run=a.run AND b.project=a.project
            AND b.tool='browser_capture' AND b.state='sent'
        ))")?
        .exists(params![project,except])? {return Err(Error::Busy);}
    Ok(())
}

#[derive(Clone, Debug, PartialEq, Eq, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Destination {
    pub project: String,
    pub path: String,
    pub base: Option<String>,
}

impl Destination {
    pub(super) fn check(&self, db: &Connection) -> Result<Option<FileVersion>> {
        super::workspace::check_file(db, &self.project, &self.path)?;
        let old = head(db, &self.project, &self.path)?;
        if old.as_ref().map(|v| &v.id) != self.base.as_ref() {
            return Err(Error::Stale);
        }
        if let Some(v) = &old {
            load(db, &self.project, &v.id, None)?;
        }
        Ok(old)
    }

    /// Extra products may create siblings in the approved folder only.
    /// An occupied file or folder is skipped, never replaced.
    pub(super) fn next_image(
        &self,
        db: &Connection,
        number: &mut usize,
        extension: &str,
    ) -> Result<Self> {
        if !matches!(extension, "png" | "jpg" | "jpeg" | "gif" | "webp") {
            return Err(Error::Content);
        }
        let (parent, file) = self
            .path
            .rsplit_once('/')
            .map_or(("", self.path.as_str()), |(_, file)| {
                (&self.path[..self.path.len() - file.len()], file)
            });
        let stem = file.rsplit_once('.').map_or(file, |(stem, _)| stem);
        loop {
            *number = number.checked_add(1).ok_or(Error::Budget)?;
            let suffix = format!("-{number}.{extension}");
            let limit = (512 - parent.len())
                .min(240)
                .checked_sub(suffix.len())
                .ok_or(Error::Budget)?;
            let mut end = limit.min(stem.len());
            while !stem.is_char_boundary(end) {
                end -= 1;
            }
            let stem = &stem[..end];
            let candidate = Self {
                project: self.project.clone(),
                path: format!("{parent}{stem}{suffix}"),
                base: None,
            };
            match candidate.check(db) {
                Ok(_) => return Ok(candidate),
                Err(Error::Conflict | Error::Stale) => continue,
                Err(e) => return Err(e),
            }
        }
    }

    pub(super) fn save(
        &self,
        db: &Connection,
        kind: &str,
        bytes: &[u8],
        source: Option<&str>,
        operation: Option<&str>,
        private: bool,
    ) -> Result<FileVersion> {
        if bytes.len()
            > if kind == "input" {
                MAX_INPUT_BYTES
            } else {
                MAX_FILE_BYTES
            }
        {
            return Err(Error::Content);
        }
        unlocked(db, &self.project, operation)?;
        self.check(db)?;
        if !private {
            super::workspace::ensure_parents(db, &self.project, &self.path)?;
        }
        let id = unique()?;
        // Preview names occupy a reserved, non-addressable namespace, not the destination.
        let path = if private {
            format!(":preview/{id}")
        } else {
            self.path.clone()
        };
        let v = FileVersion {
            id,
            project: self.project.clone(),
            path,
            revision: next_revision(db, &self.project, &self.path)?,
            kind: kind.to_owned(),
            digest: digest(bytes),
            size: bytes.len(),
            source: source.map(str::to_owned),
            image: None,
        };
        db.execute("INSERT INTO res_files(id,project,path,revision,kind,sha256,bytes,producer,source,private) VALUES (?,?,?,?,?,?,?,?,?,?)",
            params![v.id,v.project,v.path,v.revision,v.kind,v.digest,bytes,operation,v.source,private])?;
        Ok(v)
    }

    /// Records the removal of the exact base. The removal has no producer, so it
    /// can never be released as a product.
    pub(super) fn erase(&self, db: &Connection, operation: Option<&str>) -> Result<FileVersion> {
        unlocked(db, &self.project, operation)?;
        let old = self.check(db)?.ok_or(Error::Stale)?;
        let v = FileVersion {
            id: unique()?,
            project: self.project.clone(),
            path: self.path.clone(),
            revision: next_revision(db, &self.project, &self.path)?,
            kind: DELETED.into(),
            digest: digest(&[]),
            size: 0,
            source: Some(old.id),
            image: None,
        };
        db.execute("INSERT INTO res_files(id,project,path,revision,kind,sha256,bytes,producer,source,private) VALUES (?,?,?,?,?,?,X'',NULL,?,0)",
            params![v.id,v.project,v.path,v.revision,v.kind,v.digest,v.source])?;
        Ok(v)
    }
}

/// A file picker holds this projection only until it returns. No path outside
/// the managed namespace, access token or provider address is stored here.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ImportTarget {
    pub(super) target: Target,
    pub(super) project: String,
    pub(super) revision: i64,
    pub(super) grant: i64,
    pub(super) name: String,
    pub(super) base: Option<String>,
    pub(super) directory: Option<String>,
}

#[derive(Debug, Serialize)]
pub struct ProjectFiles {
    pub revision: i64,
    pub writable: bool,
    pub files: Vec<FileVersion>,
}

/// A private owner's work log, not a message attachment or a release route.
/// Do not infer output from the most recent file of the same name. This joins
/// the committed local write to its exact immutable version, including after a
/// subsequent model failure. The grant has to predate the original work.
const WRITTEN: &str = "FROM res_actions a JOIN runs r ON r.id=a.run
    JOIN res_files f ON f.producer=a.operation AND f.project=a.project
    JOIN res_grants g ON g.item=f.project AND g.assistant=r.assistant
    JOIN res_items i ON i.id=f.project AND i.kind='project'
    WHERE r.assistant=?1 AND r.id=?2 AND (r.scope=0 OR EXISTS(SELECT 1 FROM ch_work_turns w WHERE w.run=r.id AND w.handoff IS NULL))
    AND a.state='done' AND a.receipt IS NOT NULL
    AND a.tool IN ('file_write','file_edit') AND f.kind='text' AND f.private=0
    AND (i.owner IS NULL OR i.owner=r.assistant) AND g.access>0 AND g.after_run<r.id";

impl Resources<'_> {
    pub fn written_files(&self, target: &Target, run: i64) -> Result<Vec<FileVersion>> {
        let state = self.home.state()?;
        let db = &state.db;
        self.authorize(db, target)?;
        let mut query = db.prepare(&format!(
            "SELECT {COLUMNS_F}
             {WRITTEN} ORDER BY a.rowid"
        ))?;
        Ok(query
            .query_map(params![target.assistant, run], version)?
            .collect::<rusqlite::Result<_>>()?)
    }

    /// A chunk is never a grant for the next one. Clients verify the complete
    /// byte count and digest before displaying or saving the assembled file.
    pub fn written_chunk(
        &self,
        target: &Target,
        run: i64,
        wanted: &FileVersion,
        offset: usize,
    ) -> Result<Vec<u8>> {
        let state = self.home.state()?;
        let db = &state.db;
        self.authorize(db, target)?;
        if wanted.size > MAX_FILE_BYTES
            || offset >= wanted.size && (wanted.size != 0 || offset != 0)
        {
            return Err(Error::Invalid);
        }
        db.query_row(&format!(
            "SELECT coalesce(substr(f.bytes,?3,?4),X'') {WRITTEN} AND f.id=?5 AND f.project=?6 AND f.path=?7
             AND f.revision=?8 AND f.kind=?9 AND f.sha256=?10 AND length(f.bytes)=?11 AND f.source IS ?12"),
            params![target.assistant, run, offset as i64 + 1, crate::CHUNK_BYTES as i64,
                wanted.id, wanted.project, wanted.path, wanted.revision, wanted.kind,
                wanted.digest, wanted.size as i64, wanted.source],
            |r| r.get(0),
        ).optional()?.ok_or(Error::Stale)
    }

    pub fn project_files(
        &self,
        target: &Target,
        project: &str,
        query: &str,
    ) -> Result<ProjectFiles> {
        let state = self.home.state()?;
        let db = &state.db;
        self.authorize(db, target)?;
        let scope = access::project(db, target, project)?;
        Ok(ProjectFiles {
            revision: scope.item.revision,
            writable: scope.write,
            files: list(db, project, query)?,
        })
    }

    fn import_scope(&self, db: &Connection, target: &Target, project: &str) -> Result<(i64, i64)> {
        self.authorize(db, target)?;
        let scope = access::project(db, target, project)?;
        if !scope.write {
            return Err(Error::Denied);
        }
        // A picker presents a project by name. Another window can introduce a
        // collision without changing the original grant, revision or file head.
        if !access::unambiguous_project(db, target, &scope.item.name)? {
            return Err(Error::Stale);
        }
        Ok((scope.item.revision, scope.epoch))
    }

    pub fn prepare_import(
        &self,
        target: &Target,
        project: &str,
        name: &str,
        base: Option<&str>,
    ) -> Result<ImportTarget> {
        let state = self.home.state()?;
        let db = &state.db;
        let (revision, grant) = self.import_scope(db, target, project)?;
        unlocked(db, project, None)?;
        if head(db, project, name)?
            .as_ref()
            .map(|file| file.id.as_str())
            != base
        {
            return Err(Error::Stale);
        }
        Ok(ImportTarget {
            target: target.clone(),
            project: project.into(),
            revision,
            grant,
            name: name.into(),
            base: base.map(str::to_owned),
            directory: super::workspace::parent_id(db, project, name)?,
        })
    }

    /// Revocation, regrant, project change or a concurrent edit defeats the old
    /// selection. Check them inside the same transaction as the new version.
    /// Cross-home delivery may only create a new version at a vacant path.
    pub fn receive(
        &self,
        choice: &ImportTarget,
        bytes: &[u8],
        expected: &str,
    ) -> Result<FileVersion> {
        if choice.base.is_some() {
            return Err(Error::Conflict);
        }
        if digest(bytes) != expected {
            return Err(Error::Content);
        }
        self.import(choice, bytes)
    }

    pub fn import(&self, choice: &ImportTarget, bytes: &[u8]) -> Result<FileVersion> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        if self.import_scope(&tx, &choice.target, &choice.project)?
            != (choice.revision, choice.grant)
            || super::workspace::parent_id(&tx, &choice.project, &choice.name)? != choice.directory
        {
            return Err(Error::Stale);
        }
        let v = Destination {
            project: choice.project.clone(),
            path: choice.name.clone(),
            base: choice.base.clone(),
        }
        .save(&tx, "input", bytes, choice.base.as_deref(), None, false)?;
        tx.commit()?;
        Ok(v)
    }

    /// Owner import. A user-supplied input is never a product of a tool call.
    pub fn upload(
        &self,
        project: &str,
        path: &str,
        base: Option<&str>,
        bytes: &[u8],
    ) -> Result<FileVersion> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, self.owner)?;
        if access::by_id(&tx, project)?.kind != Kind::Project {
            return Err(Error::Invalid);
        }
        let v = Destination {
            project: project.into(),
            path: path.into(),
            base: base.map(str::to_owned),
        }
        .save(&tx, "input", bytes, base, None, false)?;
        tx.commit()?;
        Ok(v)
    }

    /// Owner view of current files matching a glob, one page at a time.
    pub fn find_files(
        &self,
        target: &Target,
        project: &str,
        pattern: &str,
        offset: usize,
        limit: usize,
    ) -> Result<FilePage> {
        let state = self.home.state()?;
        let db = &state.db;
        self.authorize(db, target)?;
        access::project(db, target, project)?;
        let (files, total) = find(db, project, pattern, offset, page_limit(limit)?)?;
        Ok(FilePage { files, total })
    }

    /// Owner content search through current files under `prefix`.
    pub fn search_files(
        &self,
        target: &Target,
        project: &str,
        text: &str,
        prefix: &str,
        offset: usize,
        limit: usize,
    ) -> Result<FileMatches> {
        let state = self.home.state()?;
        let db = &state.db;
        self.authorize(db, target)?;
        access::project(db, target, project)?;
        search(db, project, text, prefix, offset, page_limit(limit)?)
    }

    /// Owner removal of the exact current version. Earlier versions stay readable.
    pub fn remove_file(&self, project: &str, path: &str, base: &str) -> Result<FileVersion> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, self.owner)?;
        if access::by_id(&tx, project)?.kind != Kind::Project {
            return Err(Error::Invalid);
        }
        let v = Destination {
            project: project.into(),
            path: path.into(),
            base: Some(base.into()),
        }
        .erase(&tx, None)?;
        tx.commit()?;
        Ok(v)
    }

    pub fn head(&self, project: &str, path: &str) -> Result<Option<FileVersion>> {
        let state = self.home.state()?;
        Grant::owner(&state.db, self.owner)?;
        head(&state.db, project, path)
    }

    pub fn file(&self, target: &Target, wanted: &FileVersion) -> Result<Vec<u8>> {
        let state = self.home.state()?;
        let db = &state.db;
        self.authorize(db, target)?;
        access::project(db, target, &wanted.project)?;
        let file = load(db, &wanted.project, &wanted.id, None)?;
        if file.version != *wanted {
            return Err(Error::Stale);
        }
        Ok(file.bytes)
    }
}
