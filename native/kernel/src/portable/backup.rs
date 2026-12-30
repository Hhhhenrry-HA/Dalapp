//! Selective, passphrase-encrypted product backup and verified import.
//!
//! Uses RFC 2898 PBKDF2-HMAC-SHA256 (`100_000` rounds, 32-byte random salt) to derive
//! independent encryption and MAC keys, RFC 8439 ChaCha20 for confidentiality, and
//! Encrypt-then-MAC HMAC-SHA256 verified in constant time before decryption.
//! No old credentials, active grants, pending approvals, or resumable automation
//! cursors are ever exported or restored.
use super::{Files, database, package, validate};
use crate::{Credential, Error, Grant, Home, Result, archive, digest, unique};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs::{self, File},
    io::{Read, Write},
    path::Path,
};

const MAGIC: &[u8; 8] = b"DALAPPBK";

fn first_entry(bytes: &[u8]) -> Option<&[u8]> {
    if !bytes.starts_with(b"PK\x03\x04") || bytes.len() < 30 {
        return None;
    }
    let size = usize::from(u16::from_le_bytes([bytes[26], bytes[27]]));
    bytes.get(30..30 + size)
}

pub(crate) fn manifest_first(bytes: &[u8]) -> bool {
    first_entry(bytes) == Some(package::MANIFEST.as_bytes())
}

/// Protect encrypted archives, our readable ZIP and the existing Android
/// exports from being sent as attachments, even after renaming the file.
pub(crate) fn private_archive(bytes: &[u8]) -> bool {
    let contains = |name: &str| bytes.windows(name.len()).any(|s| s == name.as_bytes());
    bytes.starts_with(MAGIC)
        || first_entry(bytes) == Some(&b"dalapp-aes-gcm-v1"[..])
        || manifest_first(bytes)
            && (contains("conversations.json")
                || contains("assistant_home.json")
                || contains(super::readable::HISTORY) && contains(super::readable::GUIDE_NAME))
}
const FORMAT_VERSION: u8 = 1;
const PBKDF2_ROUNDS: u32 = 100_000;
const MIN_ROUNDS: u32 = 10_000;
const MAX_ROUNDS: u32 = 2_000_000;
const HEADER_LEN: usize = 8 + 1 + 4 + 32 + 12 + 32; // magic + ver + rounds + salt + nonce + tag
pub const MAX_ARCHIVE_BYTES: usize = 64 * 1024 * 1024;
pub const MIN_PASSPHRASE_BYTES: usize = 8;

/// Owner's explicit scope choice for an encrypted backup.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct BackupSelection {
    /// `None` backs up all assistants; `Some(ids)` backs up only the named assistant ids.
    pub assistants: Option<Vec<String>>,
    /// Include memories, skills, projects and sealed file versions.
    pub include_resources: bool,
    /// Include group chats, scheduled plans/logs and delegation records.
    /// These histories are indivisible and require every active assistant.
    pub include_channels: bool,
}

impl Default for BackupSelection {
    fn default() -> Self {
        Self {
            assistants: None,
            include_resources: true,
            include_channels: true,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct BackupReceipt {
    pub source_home: String,
    pub archive_sha256: String,
    pub assistant_count: usize,
    pub file_count: usize,
    pub ciphertext_bytes: usize,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ImportSummary {
    pub source_home: String,
    pub imported_home: String,
    pub imported_assistants: Vec<String>,
    pub imported_files: usize,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Envelope {
    version: u8,
    source_home: String,
    schema: String,
    selection: BackupSelection,
    records: database::Records,
    files: BTreeMap<String, String>,
}

fn hmac_sha256(key: &[u8], parts: &[&[u8]]) -> [u8; 32] {
    let mut block = [0u8; 64];
    if key.len() > 64 {
        let hashed = Sha256::digest(key);
        block[..32].copy_from_slice(&hashed);
    } else {
        block[..key.len()].copy_from_slice(key);
    }
    let mut ipad = [0x36u8; 64];
    let mut opad = [0x5cu8; 64];
    for i in 0..64 {
        ipad[i] ^= block[i];
        opad[i] ^= block[i];
    }
    let mut inner = Sha256::new();
    inner.update(ipad);
    for p in parts {
        inner.update(p);
    }
    let inner_hash = inner.finalize();
    let mut outer = Sha256::new();
    outer.update(opad);
    outer.update(inner_hash);
    outer.finalize().into()
}

fn pbkdf2_hmac_sha256(passphrase: &[u8], salt: &[u8], rounds: u32) -> ([u8; 32], [u8; 32]) {
    let derive_block = |block_index: u32| -> [u8; 32] {
        let idx = block_index.to_be_bytes();
        let mut u = hmac_sha256(passphrase, &[salt, &idx]);
        let mut out = u;
        for _ in 1..rounds {
            u = hmac_sha256(passphrase, &[&u]);
            for i in 0..32 {
                out[i] ^= u[i];
            }
        }
        out
    };
    (derive_block(1), derive_block(2))
}

fn ct_eq(a: &[u8; 32], b: &[u8; 32]) -> bool {
    let mut diff = 0u8;
    for i in 0..32 {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

#[inline]
fn quarter_round(s: &mut [u32; 16], a: usize, b: usize, c: usize, d: usize) {
    s[a] = s[a].wrapping_add(s[b]);
    s[d] ^= s[a];
    s[d] = s[d].rotate_left(16);
    s[c] = s[c].wrapping_add(s[d]);
    s[b] ^= s[c];
    s[b] = s[b].rotate_left(12);
    s[a] = s[a].wrapping_add(s[b]);
    s[d] ^= s[a];
    s[d] = s[d].rotate_left(8);
    s[c] = s[c].wrapping_add(s[d]);
    s[b] ^= s[c];
    s[b] = s[b].rotate_left(7);
}

fn chacha20_block(key: &[u8; 32], counter: u32, nonce: &[u8; 12]) -> [u8; 64] {
    let mut state = [0u32; 16];
    state[0] = 0x6170_7865;
    state[1] = 0x3320_646e;
    state[2] = 0x7962_2d32;
    state[3] = 0x6b20_6574;
    for i in 0..8 {
        state[4 + i] = u32::from_le_bytes(key[i * 4..(i + 1) * 4].try_into().unwrap());
    }
    state[12] = counter;
    for i in 0..3 {
        state[13 + i] = u32::from_le_bytes(nonce[i * 4..(i + 1) * 4].try_into().unwrap());
    }
    let mut working = state;
    for _ in 0..10 {
        quarter_round(&mut working, 0, 4, 8, 12);
        quarter_round(&mut working, 1, 5, 9, 13);
        quarter_round(&mut working, 2, 6, 10, 14);
        quarter_round(&mut working, 3, 7, 11, 15);
        quarter_round(&mut working, 0, 5, 10, 15);
        quarter_round(&mut working, 1, 6, 11, 12);
        quarter_round(&mut working, 2, 7, 8, 13);
        quarter_round(&mut working, 3, 4, 9, 14);
    }
    let mut out = [0u8; 64];
    for i in 0..16 {
        let word = working[i].wrapping_add(state[i]).to_le_bytes();
        out[i * 4..(i + 1) * 4].copy_from_slice(&word);
    }
    out
}

fn chacha20_xor(key: &[u8; 32], nonce: &[u8; 12], data: &mut [u8]) {
    let mut counter = 1u32;
    for chunk in data.chunks_mut(64) {
        let stream = chacha20_block(key, counter, nonce);
        for (dst, src) in chunk.iter_mut().zip(stream.iter()) {
            *dst ^= *src;
        }
        counter = counter.wrapping_add(1);
    }
}

fn hex_encode(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

fn hex_decode(s: &str) -> Result<Vec<u8>> {
    if !s.len().is_multiple_of(2) {
        return Err(Error::Content);
    }
    let mut out = Vec::with_capacity(s.len() / 2);
    let bytes = s.as_bytes();
    let nibble = |c: u8| -> Result<u8> {
        match c {
            b'0'..=b'9' => Ok(c - b'0'),
            b'a'..=b'f' => Ok(c - b'a' + 10),
            b'A'..=b'F' => Ok(c - b'A' + 10),
            _ => Err(Error::Content),
        }
    };
    let (pairs, rem) = bytes.as_chunks::<2>();
    if !rem.is_empty() {
        return Err(Error::Content);
    }
    for pair in pairs {
        out.push((nibble(pair[0])? << 4) | nibble(pair[1])?);
    }
    Ok(out)
}

pub(super) fn apply_selection(db: &mut Connection, selection: &BackupSelection) -> Result<usize> {
    let all_assistants: BTreeSet<String> = {
        let mut stmt = db.prepare("SELECT id FROM active_contacts ORDER BY id")?;
        stmt.query_map([], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?
    };
    let keep: BTreeSet<String> = match &selection.assistants {
        None => all_assistants.clone(),
        Some(chosen) => {
            if chosen.is_empty() && !all_assistants.is_empty() {
                return Err(Error::Invalid);
            }
            let mut set = BTreeSet::new();
            for id in chosen {
                if !all_assistants.contains(id) {
                    return Err(Error::Missing);
                }
                set.insert(id.clone());
            }
            if selection.include_channels && set != all_assistants {
                return Err(Error::Stale);
            }
            set
        }
    };
    let tx = db.transaction()?;
    tx.execute_batch("PRAGMA defer_foreign_keys=ON;")?;

    if !selection.include_channels {
        // Delete scoped channel runs and all channel tables.
        tx.execute_batch(
            "DELETE FROM ch_followups;
            DELETE FROM ch_handoffs;
            DELETE FROM ch_batches;
            DELETE FROM ch_occurrences;
            DELETE FROM ch_plans;
            DELETE FROM ch_group_work;
            DELETE FROM ch_posts;
            DELETE FROM ch_members;
            DELETE FROM ch_groups;
            DELETE FROM ch_runs;
            DELETE FROM ch_modes;
            DELETE FROM res_parts WHERE run IN (SELECT id FROM runs WHERE scope=1);
            DELETE FROM res_routes WHERE run IN (SELECT id FROM runs WHERE scope=1);
            DELETE FROM res_actions WHERE run IN (SELECT id FROM runs WHERE scope=1);
            DELETE FROM chat_operations WHERE run IN (SELECT id FROM runs WHERE scope=1);
            DELETE FROM chat_batches WHERE run IN (SELECT id FROM runs WHERE scope=1);
            DELETE FROM chat_inputs WHERE run IN (SELECT id FROM runs WHERE scope=1);
            DELETE FROM chat_answers WHERE run IN (SELECT id FROM runs WHERE scope=1);
            DELETE FROM chat_turns WHERE run IN (SELECT id FROM runs WHERE scope=1);
            DELETE FROM messages WHERE run IN (SELECT id FROM runs WHERE scope=1);
            DELETE FROM runs WHERE scope=1;",
        )?;
    }
    if !selection.include_resources {
        tx.execute_batch(
            "DELETE FROM res_portraits;
            DELETE FROM res_parts;
            DELETE FROM res_files;
            DELETE FROM res_actions;
            DELETE FROM res_routes;
            DELETE FROM res_grants;
            DELETE FROM res_items;",
        )?;
    }

    // Published receipts may still name retired contacts, even when a group
    // has no current members. Preserve the whole journal or none of it.
    let dropped = if selection.include_channels {
        Vec::new()
    } else {
        tx.prepare("SELECT id FROM assistants ORDER BY id")?
            .query_map([], |r| r.get::<_, String>(0))?
            .collect::<rusqlite::Result<Vec<_>>>()?
    };
    for dropped in dropped.iter().filter(|id| !keep.contains(*id)) {
        tx.execute(
            "DELETE FROM res_parts WHERE run IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute(
            "DELETE FROM res_routes WHERE run IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute(
            "DELETE FROM res_files WHERE project IN (SELECT id FROM res_items WHERE owner=?1) OR producer IN (SELECT operation FROM res_actions WHERE run IN (SELECT id FROM runs WHERE assistant=?1))",
            [dropped],
        )?;
        tx.execute(
            "DELETE FROM res_actions WHERE run IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute(
            "DELETE FROM res_grants WHERE assistant=?1 OR item IN (SELECT id FROM res_items WHERE owner=?1)",
            [dropped],
        )?;
        tx.execute("DELETE FROM res_items WHERE owner=?1", [dropped])?;
        tx.execute(
            "DELETE FROM chat_operations WHERE run IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute(
            "DELETE FROM chat_batches WHERE run IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute(
            "DELETE FROM chat_inputs WHERE run IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute(
            "DELETE FROM chat_answers WHERE run IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute(
            "DELETE FROM chat_turns WHERE run IN (SELECT id FROM runs WHERE assistant=?1) OR root IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute("DELETE FROM chat_checkpoints WHERE assistant=?1", [dropped])?;
        tx.execute("DELETE FROM chat_selection WHERE assistant=?1", [dropped])?;
        tx.execute("DELETE FROM messages WHERE assistant=?1", [dropped])?;
        tx.execute("DELETE FROM runs WHERE assistant=?1", [dropped])?;
        tx.execute("DELETE FROM grants WHERE assistant=?1", [dropped])?;
        tx.execute("DELETE FROM assistants WHERE id=?1", [dropped])?;
    }
    database::check_integrity(&tx)?;
    tx.commit()?;
    Ok(keep.len())
}

impl Home {
    /// The author of a retained group or delegation receipt may have since
    /// left the address book. This lookup does not restore contact access.
    pub fn archive_author(&self, owner: &Credential, assistant: &str) -> Result<String> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        state
            .db
            .query_row("SELECT name FROM assistants WHERE id=?", [assistant], |r| {
                r.get(0)
            })
            .optional()?
            .ok_or(Error::Missing)
    }

    /// Only the exact attachment shown by the isolated reader. No project,
    /// pending delivery, local draft or live device path is addressable here.
    pub fn archive_attachment(
        &self,
        owner: &Credential,
        attachment: &str,
        expected: &str,
    ) -> Result<Vec<u8>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let bytes: Vec<u8> = state
            .db
            .query_row(
                "SELECT bytes FROM chat_attachments WHERE id=? AND sha256=? AND length(bytes)<=?",
                params![
                    attachment,
                    expected,
                    crate::chat::attachments::MAX_BYTES as i64
                ],
                |r| r.get(0),
            )
            .optional()?
            .ok_or(Error::Missing)?;
        if digest(&bytes) != expected {
            return Err(Error::Content);
        }
        Ok(bytes)
    }

    /// Export a selective, passphrase-encrypted backup archive to a new file path.
    /// Does not modify the live home and never exports credentials, active grants,
    /// pending approvals, or resumable automation cursors.
    pub fn export_backup(
        &self,
        owner: &Credential,
        selection: &BackupSelection,
        passphrase: &str,
        out_file: &Path,
    ) -> Result<BackupReceipt> {
        if passphrase.len() < MIN_PASSPHRASE_BYTES {
            return Err(Error::Invalid);
        }
        if out_file.try_exists()? {
            return Err(Error::Conflict);
        }
        let super::Snapshot {
            schema,
            records,
            files,
            assistant_count,
            ..
        } = self.capture(owner, selection)?;

        let file_count = files.len();
        // The archive stores two hex digits per byte. Reject an impossible
        // selection before materializing a second, larger copy on a phone.
        if files.values().map(Vec::len).sum::<usize>() > (MAX_ARCHIVE_BYTES - HEADER_LEN) / 2 {
            return Err(Error::Budget);
        }
        let encoded_files: BTreeMap<String, String> = files
            .into_iter()
            .map(|(k, v)| (k, hex_encode(&v)))
            .collect();
        let envelope = Envelope {
            version: FORMAT_VERSION,
            source_home: self.id.clone(),
            schema,
            selection: selection.clone(),
            records,
            files: encoded_files,
        };
        let mut archive_bytes = vec![0; HEADER_LEN];
        serde_json::to_writer(&mut archive_bytes, &envelope).map_err(|_| Error::Content)?;
        drop(envelope);
        if archive_bytes.len() > MAX_ARCHIVE_BYTES {
            return Err(Error::Budget);
        }
        let (mut header, payload) = archive_bytes.split_at_mut(HEADER_LEN);
        let ciphertext_bytes = payload.len();

        let mut salt = [0u8; 32];
        let mut nonce = [0u8; 12];
        getrandom::fill(&mut salt).map_err(|_| Error::Storage)?;
        getrandom::fill(&mut nonce).map_err(|_| Error::Storage)?;
        let (enc_key, mac_key) = pbkdf2_hmac_sha256(passphrase.as_bytes(), &salt, PBKDF2_ROUNDS);
        chacha20_xor(&enc_key, &nonce, payload);

        let rounds_be = PBKDF2_ROUNDS.to_be_bytes();
        let ver_byte = [FORMAT_VERSION];
        let tag = hmac_sha256(
            &mac_key,
            &[MAGIC, &ver_byte, &rounds_be, &salt, &nonce, payload],
        );

        for field in [MAGIC.as_slice(), &ver_byte, &rounds_be, &salt, &nonce, &tag] {
            header.write_all(field)?;
        }
        let archive_sha256 = digest(&archive_bytes);

        let mut file = File::create_new(out_file)?;
        let write = (|| -> Result<()> {
            file.write_all(&archive_bytes)?;
            file.sync_all()?;
            drop(file);
            drop(archive_bytes);
            let mut stored = File::open(out_file)?.take((MAX_ARCHIVE_BYTES + 1) as u64);
            let mut hasher = Sha256::new();
            let mut buffer = [0u8; archive::CHUNK_BYTES];
            loop {
                let n = stored.read(&mut buffer)?;
                if n == 0 {
                    break;
                }
                hasher.update(&buffer[..n]);
            }
            if crate::hex_digest(&hasher.finalize()) != archive_sha256 {
                return Err(Error::Content);
            }
            #[cfg(unix)]
            if let Some(parent) = out_file.parent().filter(|dir| !dir.as_os_str().is_empty()) {
                File::open(parent)?.sync_all()?;
            }
            Ok(())
        })();
        if let Err(error) = write {
            fs::remove_file(out_file)?;
            return Err(error);
        }

        Ok(BackupReceipt {
            source_home: self.id.clone(),
            archive_sha256,
            assistant_count,
            file_count,
            ciphertext_bytes,
        })
    }
}

/// Authenticate, decrypt, validate, and import an encrypted backup archive into a
/// brand-new isolated writable home owned by `owner`. Any wrong passphrase, tampering,
/// missing file, or integrity failure aborts BEFORE creating `new_home_dir`.
pub fn import_backup(
    backup_file: &Path,
    passphrase: &str,
    new_home_dir: &Path,
    owner: &Credential,
) -> Result<(Home, ImportSummary)> {
    prepare_backup(backup_file, passphrase)?.restore(new_home_dir, owner)
}

/// A verified, disarmed snapshot held only for this import. The host can
/// check its source before allocating the new account's private directory.
pub struct PreparedBackup {
    receipt: BackupReceipt,
    imported_assistants: Vec<String>,
    records: database::Records,
    files: Files,
}

pub fn prepare_backup(backup_file: &Path, passphrase: &str) -> Result<PreparedBackup> {
    if passphrase.len() < MIN_PASSPHRASE_BYTES {
        return Err(Error::Denied);
    }
    archive::require(backup_file, false)?;
    let mut raw = Vec::new();
    File::open(backup_file)?
        .take((MAX_ARCHIVE_BYTES + 1) as u64)
        .read_to_end(&mut raw)?;
    if raw.len() < HEADER_LEN || raw.len() > MAX_ARCHIVE_BYTES {
        return Err(Error::Content);
    }
    if &raw[0..8] != MAGIC || raw[8] != FORMAT_VERSION {
        return Err(Error::Content);
    }
    let rounds = u32::from_be_bytes(raw[9..13].try_into().unwrap());
    if !(MIN_ROUNDS..=MAX_ROUNDS).contains(&rounds) {
        return Err(Error::Content);
    }
    let salt: [u8; 32] = raw[13..45].try_into().unwrap();
    let nonce: [u8; 12] = raw[45..57].try_into().unwrap();
    let expected_tag: [u8; 32] = raw[57..89].try_into().unwrap();
    let ciphertext = &raw[89..];

    let (enc_key, mac_key) = pbkdf2_hmac_sha256(passphrase.as_bytes(), &salt, rounds);
    let computed_tag = hmac_sha256(&mac_key, &[&raw[0..57], ciphertext]);
    if !ct_eq(&computed_tag, &expected_tag) {
        return Err(Error::Denied);
    }

    let archive_sha256 = digest(&raw);
    let plaintext = &mut raw[HEADER_LEN..];
    let ciphertext_bytes = plaintext.len();
    chacha20_xor(&enc_key, &nonce, plaintext);
    let envelope: Envelope = serde_json::from_slice(plaintext).map_err(|_| Error::Content)?;
    drop(raw);
    if envelope.version != FORMAT_VERSION || !validate::hex(&envelope.source_home, 32) {
        return Err(Error::Content);
    }

    let mut files = Files::new();
    let mut total_bytes = 0usize;
    for (name, hex_val) in envelope.files {
        let decoded = hex_decode(&hex_val)?;
        total_bytes = total_bytes.saturating_add(decoded.len());
        if total_bytes > package::FILES_LIMIT {
            return Err(Error::Budget);
        }
        files.insert(name, decoded);
    }

    // Validate the entire logical database in memory BEFORE touching `new_home_dir`.
    let validated =
        database::verified_snapshot(&unique()?, &envelope.schema, &envelope.records, &files)?;
    let imported_assistants: Vec<String> = {
        let mut stmt = validated.prepare("SELECT id FROM active_contacts ORDER BY id")?;
        stmt.query_map([], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?
    };
    drop(validated);
    Ok(PreparedBackup {
        receipt: BackupReceipt {
            source_home: envelope.source_home,
            archive_sha256,
            assistant_count: imported_assistants.len(),
            file_count: files.len(),
            ciphertext_bytes,
        },
        imported_assistants,
        records: envelope.records,
        files,
    })
}

impl PreparedBackup {
    pub fn receipt(&self) -> &BackupReceipt {
        &self.receipt
    }

    pub fn restore(self, new_home_dir: &Path, owner: &Credential) -> Result<(Home, ImportSummary)> {
        if new_home_dir.try_exists()? {
            return Err(Error::Conflict);
        }
        let Self {
            receipt,
            imported_assistants,
            records,
            files,
        } = self;
        let home = Home::create(new_home_dir, owner)?;
        let apply_result = (|| -> Result<Home> {
            let mut state = home.state()?;
            let tx = state.db.transaction()?;
            // Preserve the newly generated owner grant & home identity, then load disarmed records.
            let new_owner_verifier: String = tx.query_row(
                "SELECT verifier FROM grants WHERE scope='owner' AND verifier IS NOT NULL",
                [],
                |r| r.get(0),
            )?;
            tx.execute("DELETE FROM grants", [])?;
            database::load_into_live(&tx, &records, &files)?;
            database::check_integrity(&tx)?;
            validate::references(&tx)?;
            // Bind the single owner grant to the caller's fresh credential; all other grants stay revoked (verifier NULL).
            let bound = tx.execute(
                "UPDATE grants SET verifier=?1 WHERE scope='owner'",
                params![new_owner_verifier],
            )?;
            if bound != 1 {
                return Err(Error::Storage);
            }
            database::check_integrity(&tx)?;
            tx.commit()?;
            drop(state);

            // Copy validated source & delivery documents into the new home archive directories.
            for (name, bytes) in &files {
                if let Some(rest) = name
                    .strip_prefix("source-")
                    .and_then(|s| s.strip_suffix(".txt"))
                {
                    archive::create(&home.root, archive::SOURCES, rest, bytes)?;
                } else if let Some(rest) = name
                    .strip_prefix("delivery-")
                    .and_then(|s| s.strip_suffix(".txt"))
                {
                    archive::create(&home.root, archive::OBJECTS, rest, bytes)?;
                }
            }
            let id = home.identity(owner)?.to_owned();
            drop(home);
            let reopened = Home::open_expected(new_home_dir, owner, Some(&id))?;
            // Compare the persisted rows, sequence high water marks and the
            // actual bytes, not just the number of contacts that appeared.
            let state = reopened.state()?;
            database::check_integrity(&state.db)?;
            database::verify_contents(&state.db, &records, &files, |_, assistant, version| {
                match version {
                    None => Ok(archive::source(&reopened.root, assistant)?.into_bytes()),
                    Some(v) => archive::sealed(&reopened.root, v),
                }
            })?;
            drop(state);
            Ok(reopened)
        })();

        match apply_result {
            Ok(home) => {
                let imported_home = home.identity(owner)?.to_owned();
                Ok((
                    home,
                    ImportSummary {
                        source_home: receipt.source_home,
                        imported_home,
                        imported_assistants,
                        imported_files: files.len(),
                    },
                ))
            }
            Err(err) => {
                fs::remove_dir_all(new_home_dir)?;
                Err(err)
            }
        }
    }
}
