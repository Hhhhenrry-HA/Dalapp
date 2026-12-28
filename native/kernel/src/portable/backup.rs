//! Selective, passphrase-encrypted product backup and verified import.
//!
//! Uses RFC 2898 PBKDF2-HMAC-SHA256 (`100_000` rounds, 32-byte random salt) to derive
//! independent encryption and MAC keys, RFC 8439 ChaCha20 for confidentiality, and
//! Encrypt-then-MAC HMAC-SHA256 verified in constant time before decryption.
//! No old credentials, active grants, pending approvals, or resumable automation
//! cursors are ever exported or restored.
use super::{Files, database, delivery_name, package, source_name, validate};
use crate::{Credential, Error, Grant, Home, Result, archive, digest, unique};
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs::{self, File},
    io::{Read, Write},
    path::Path,
};

const MAGIC: &[u8; 8] = b"DALAPPBK";
const FORMAT_VERSION: u8 = 1;
const PBKDF2_ROUNDS: u32 = 100_000;
const MIN_ROUNDS: u32 = 10_000;
const MAX_ROUNDS: u32 = 2_000_000;
const HEADER_LEN: usize = 8 + 1 + 4 + 32 + 12 + 32; // magic + ver + rounds + salt + nonce + tag
const MAX_ARCHIVE_BYTES: usize = 64 * 1024 * 1024;
const MIN_PASSPHRASE_BYTES: usize = 8;

/// Owner's explicit scope choice for an encrypted backup.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct BackupSelection {
    /// `None` backs up all assistants; `Some(ids)` backs up only the named assistant ids.
    pub assistants: Option<Vec<String>>,
    /// Include memories, skills, projects and sealed file versions.
    pub include_resources: bool,
    /// Include group chats, scheduled plans/logs and delegation records.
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

fn apply_selection(db: &mut Connection, selection: &BackupSelection) -> Result<usize> {
    let all_assistants: BTreeSet<String> = {
        let mut stmt = db.prepare("SELECT id FROM assistants ORDER BY id")?;
        stmt.query_map([], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?
    };
    let keep: BTreeSet<String> = match &selection.assistants {
        None => all_assistants.clone(),
        Some(chosen) => {
            if chosen.is_empty() {
                return Err(Error::Invalid);
            }
            let mut set = BTreeSet::new();
            for id in chosen {
                if !all_assistants.contains(id) {
                    return Err(Error::Missing);
                }
                set.insert(id.clone());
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
            DELETE FROM chat_answers WHERE run IN (SELECT id FROM runs WHERE scope=1);
            DELETE FROM chat_turns WHERE run IN (SELECT id FROM runs WHERE scope=1);
            DELETE FROM messages WHERE run IN (SELECT id FROM runs WHERE scope=1);
            DELETE FROM runs WHERE scope=1;",
        )?;
    }
    if !selection.include_resources {
        tx.execute_batch(
            "DELETE FROM res_parts;
            DELETE FROM res_files;
            DELETE FROM res_actions;
            DELETE FROM res_routes;
            DELETE FROM res_grants;
            DELETE FROM res_items;",
        )?;
    }

    for dropped in all_assistants.difference(&keep) {
        tx.execute(
            "DELETE FROM ch_followups WHERE source IN (SELECT id FROM runs WHERE assistant=?1) OR run IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute(
            "DELETE FROM ch_handoffs WHERE target=?1 OR source IN (SELECT id FROM runs WHERE assistant=?1) OR worker IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute(
            "DELETE FROM ch_batches WHERE run IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute(
            "DELETE FROM ch_occurrences WHERE plan IN (SELECT id FROM ch_plans WHERE assistant=?1) OR run IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute("DELETE FROM ch_plans WHERE assistant=?1", [dropped])?;
        tx.execute(
            "DELETE FROM ch_group_work WHERE assistant=?1 OR run IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute("DELETE FROM ch_posts WHERE author=?1", [dropped])?;
        tx.execute("DELETE FROM ch_members WHERE assistant=?1", [dropped])?;
        tx.execute(
            "DELETE FROM ch_runs WHERE run IN (SELECT id FROM runs WHERE assistant=?1)",
            [dropped],
        )?;
        tx.execute("DELETE FROM ch_modes WHERE assistant=?1", [dropped])?;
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
    // Remove empty groups left with zero members after assistant filtering.
    tx.execute_batch(
        "DELETE FROM ch_group_work WHERE trigger_post IN (SELECT id FROM ch_posts WHERE room NOT IN (SELECT DISTINCT room FROM ch_members));
        DELETE FROM ch_posts WHERE room NOT IN (SELECT DISTINCT room FROM ch_members);
        DELETE FROM ch_groups WHERE id NOT IN (SELECT DISTINCT room FROM ch_members);",
    )?;
    database::check_integrity(&tx)?;
    validate::references(&tx)?;
    tx.commit()?;
    Ok(keep.len())
}

impl Home {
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
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        let schema = database::check_live(&tx, &self.id)?;
        database::check_integrity(&tx)?;
        let mut db = {
            let mut blobs = Files::new();
            let original = database::collect(&tx, &mut blobs)?;
            database::rebuild_unlocked(&unique()?, &schema, &original, &blobs)?
        };
        let assistant_count = apply_selection(&mut db, selection)?;
        let mut files = Files::new();
        let records = database::collect(&db, &mut files)?;
        validate::documents(&db, &mut files, |_, assistant, version| match version {
            None => Ok(archive::source(&self.root, assistant)?.into_bytes()),
            Some(v) => archive::sealed(&self.root, v),
        })?;
        tx.commit()?;

        let file_count = files.len();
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
        let mut payload = serde_json::to_vec(&envelope).map_err(|_| Error::Content)?;
        if payload.len() > MAX_ARCHIVE_BYTES - HEADER_LEN {
            return Err(Error::Budget);
        }

        let mut salt = [0u8; 32];
        let mut nonce = [0u8; 12];
        getrandom::fill(&mut salt).map_err(|_| Error::Storage)?;
        getrandom::fill(&mut nonce).map_err(|_| Error::Storage)?;
        let (enc_key, mac_key) = pbkdf2_hmac_sha256(passphrase.as_bytes(), &salt, PBKDF2_ROUNDS);
        chacha20_xor(&enc_key, &nonce, &mut payload);

        let rounds_be = PBKDF2_ROUNDS.to_be_bytes();
        let ver_byte = [FORMAT_VERSION];
        let tag = hmac_sha256(
            &mac_key,
            &[MAGIC, &ver_byte, &rounds_be, &salt, &nonce, &payload],
        );

        let mut archive_bytes = Vec::with_capacity(HEADER_LEN + payload.len());
        archive_bytes.extend_from_slice(MAGIC);
        archive_bytes.push(FORMAT_VERSION);
        archive_bytes.extend_from_slice(&rounds_be);
        archive_bytes.extend_from_slice(&salt);
        archive_bytes.extend_from_slice(&nonce);
        archive_bytes.extend_from_slice(&tag);
        archive_bytes.extend_from_slice(&payload);
        let archive_sha256 = digest(&archive_bytes);

        let mut file = File::create_new(out_file)?;
        file.write_all(&archive_bytes)?;
        file.sync_all()?;

        Ok(BackupReceipt {
            source_home: self.id.clone(),
            archive_sha256,
            assistant_count,
            file_count,
            ciphertext_bytes: payload.len(),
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
    if passphrase.len() < MIN_PASSPHRASE_BYTES {
        return Err(Error::Denied);
    }
    if new_home_dir.try_exists()? {
        return Err(Error::Conflict);
    }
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

    let mut plaintext = ciphertext.to_vec();
    chacha20_xor(&enc_key, &nonce, &mut plaintext);
    let envelope: Envelope = serde_json::from_slice(&plaintext).map_err(|_| Error::Content)?;
    if envelope.version != FORMAT_VERSION || !validate::hex(&envelope.source_home, 32) {
        return Err(Error::Content);
    }

    let mut files = Files::new();
    let mut total_bytes = 0usize;
    for (name, hex_val) in &envelope.files {
        let decoded = hex_decode(hex_val)?;
        total_bytes = total_bytes.saturating_add(decoded.len());
        if total_bytes > package::FILES_LIMIT {
            return Err(Error::Budget);
        }
        files.insert(name.clone(), decoded);
    }

    // Validate the entire logical database in memory BEFORE touching `new_home_dir`.
    let validated = database::rebuild(&unique()?, &envelope.schema, &envelope.records, &files)?;
    let mut verify_files = Files::new();
    validate::documents(&validated, &mut verify_files, |_, assistant, version| {
        let key = match version {
            None => source_name(assistant),
            Some(v) => delivery_name(&v.id),
        };
        files.get(&key).cloned().ok_or(Error::Content)
    })?;
    let imported_assistants: Vec<String> = {
        let mut stmt = validated.prepare("SELECT id FROM assistants ORDER BY id")?;
        stmt.query_map([], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?
    };

    // Now create the fresh isolated home with a brand-new identity and fresh owner grant.
    let home = Home::create(new_home_dir, owner)?;
    let apply_result = (|| -> Result<usize> {
        let mut state = home.state()?;
        let tx = state.db.transaction()?;
        // Preserve the newly generated owner grant & home identity, then load disarmed records.
        let new_owner_verifier: String = tx.query_row(
            "SELECT verifier FROM grants WHERE scope='owner' AND verifier IS NOT NULL",
            [],
            |r| r.get(0),
        )?;
        tx.execute("DELETE FROM grants", [])?;
        database::load_into_live(&tx, &envelope.records, &files)?;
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

        // Copy validated source & delivery documents into the new home archive directories.
        let mut written_files = 0usize;
        for (name, bytes) in &verify_files {
            if let Some(rest) = name
                .strip_prefix("source-")
                .and_then(|s| s.strip_suffix(".txt"))
            {
                archive::create(&home.root, archive::SOURCES, rest, bytes)?;
                written_files += 1;
            } else if let Some(rest) = name
                .strip_prefix("delivery-")
                .and_then(|s| s.strip_suffix(".txt"))
            {
                archive::create(&home.root, archive::OBJECTS, rest, bytes)?;
                written_files += 1;
            }
        }
        Ok(written_files + files.keys().filter(|k| k.starts_with("resource-")).count())
    })();

    match apply_result {
        Ok(imported_files) => {
            let imported_home = home.identity(owner)?.to_owned();
            Ok((
                home,
                ImportSummary {
                    source_home: envelope.source_home,
                    imported_home,
                    imported_assistants,
                    imported_files,
                },
            ))
        }
        Err(err) => {
            drop(home);
            let _ = fs::remove_dir_all(new_home_dir);
            Err(err)
        }
    }
}
