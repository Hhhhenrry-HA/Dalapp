-- One home, one writer. Names never participate in authorization or routing.
CREATE TABLE res_items (
    id TEXT PRIMARY KEY,
    kind TEXT NOT NULL CHECK(kind IN ('memory','skill','project','command','mcp','retrieval','web','office','vision','image','audio','video')),
    owner TEXT REFERENCES assistants(id),
    name TEXT NOT NULL,
    body TEXT NOT NULL,
    revision INTEGER NOT NULL CHECK(revision>0),
    share_new INTEGER NOT NULL DEFAULT 0 CHECK(share_new=0 OR (share_new=1 AND owner IS NULL AND kind IN ('memory','skill')))
) STRICT;
CREATE INDEX res_memory_page ON res_items(owner,name,id) WHERE kind='memory';
-- Before-images are temporary owner data. One change per live memory
-- version, never a duplicate of the current content or source transcript.
CREATE TABLE res_memory_undo (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    assistant TEXT NOT NULL, first_seq INTEGER NOT NULL, through_seq INTEGER NOT NULL,
    item TEXT NOT NULL UNIQUE REFERENCES res_items(id) ON DELETE CASCADE,
    created_ms INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
    prior_revision INTEGER, prior_body TEXT, revision INTEGER NOT NULL,
    CHECK((prior_revision IS NULL)=(prior_body IS NULL)),
    CHECK(first_seq>0 AND first_seq<=through_seq AND revision=coalesce(prior_revision,0)+1),
    FOREIGN KEY(assistant,through_seq) REFERENCES chat_checkpoints(assistant,through_seq) ON DELETE CASCADE
) STRICT;
CREATE INDEX res_recent_memory ON res_memory_undo(assistant,id);
CREATE INDEX res_memory_source ON res_memory_undo(assistant,through_seq);
CREATE INDEX res_memory_age ON res_memory_undo(created_ms);
CREATE TRIGGER forget_edited_memory AFTER UPDATE OF revision ON res_items
WHEN OLD.kind='memory' AND OLD.revision!=NEW.revision BEGIN
    DELETE FROM res_memory_undo WHERE item=OLD.id;
END;
-- Stable display identifiers can be reused after deletion; grants and read
-- receipts only refer to the non-reusable resource key.
CREATE TABLE res_skills (
    item TEXT PRIMARY KEY REFERENCES res_items(id) ON DELETE CASCADE,
    identifier TEXT NOT NULL UNIQUE, description TEXT NOT NULL
) STRICT;
-- All users of the managed project see the same tree, including empty folders.
-- Recreating a path cannot revive an open picker or a pending delete.
CREATE TABLE res_folders (
    project TEXT NOT NULL REFERENCES res_items(id) ON DELETE CASCADE,
    path TEXT NOT NULL,
    id TEXT NOT NULL UNIQUE,
    PRIMARY KEY(project,path)
) STRICT;
CREATE TABLE res_grants (
    assistant TEXT NOT NULL REFERENCES assistants(id),
    item TEXT NOT NULL REFERENCES res_items(id) ON DELETE CASCADE,
    epoch INTEGER NOT NULL CHECK(epoch>0),
    after_run INTEGER NOT NULL,
    access INTEGER NOT NULL CHECK(access IN (0,1,2)),
    PRIMARY KEY(assistant,item)
) STRICT;
-- A run gets at most one delivery destination. Withdrawal cannot rebind a run.
CREATE TABLE res_routes (
    run INTEGER PRIMARY KEY REFERENCES runs(id) ON DELETE CASCADE,
    audience TEXT NOT NULL,
    active INTEGER NOT NULL CHECK(active IN (0,1))
) STRICT;
-- This is the effects journal, not the transcript. Never persist a model's arguments,
-- process handles, approval capabilities, MCP sessions or live command output here.
CREATE TABLE res_actions (
    operation TEXT PRIMARY KEY,
    run INTEGER NOT NULL REFERENCES runs(id) ON DELETE CASCADE,
    call_id TEXT NOT NULL,
    tool TEXT NOT NULL,
    fingerprint TEXT NOT NULL,
    project TEXT REFERENCES res_items(id) ON DELETE SET NULL,
    state TEXT NOT NULL CHECK(state IN ('waiting','sent','stopping','unknown','stopped','rejected','failed','done','reconciled')),
    receipt TEXT,
    UNIQUE(run,call_id)
) STRICT;
-- Only the page operations admitted by Resources::reserve may share a run.
-- Review is serialized. Project and destination locks still apply.
CREATE UNIQUE INDEX res_run_fence ON res_actions(run) WHERE state IN ('waiting','sent','stopping','unknown')
    AND tool NOT IN ('browser_open','browser_read','browser_evaluate','browser_capture');
CREATE INDEX res_project_fence ON res_actions(project) WHERE state IN ('sent','stopping','unknown');
-- Every live operation starts waiting. Only captures sent in the same
-- transaction, with disjoint destinations checked by the scheduler, share a project.
CREATE TRIGGER res_project_send BEFORE UPDATE OF state ON res_actions
WHEN NEW.state='sent' AND NEW.project IS NOT NULL AND EXISTS (
    SELECT 1 FROM res_actions a WHERE a.project=NEW.project AND a.operation!=NEW.operation
    AND a.state IN ('sent','stopping','unknown')
    AND NOT (a.tool='browser_capture' AND NEW.tool='browser_capture' AND a.run=NEW.run AND a.state='sent')
)
BEGIN SELECT RAISE(ABORT, 'project busy'); END;
CREATE INDEX res_interrupted ON res_actions(state) WHERE state IN ('waiting','sent','stopping');
-- Small, bounded, immutable versions. A BLOB and its receipt are committed together;
-- no filesystem staging, name-based recovery, or second copy for a delivered file.
CREATE TABLE res_portraits (
    assistant TEXT NOT NULL REFERENCES assistants(id) ON DELETE CASCADE,
    slot INTEGER NOT NULL CHECK(slot BETWEEN 0 AND 3),
    sha256 TEXT NOT NULL,
    mime TEXT NOT NULL CHECK(mime IN ('image/jpeg','image/png','image/webp')),
    bytes BLOB NOT NULL CHECK(length(bytes) BETWEEN 1 AND 8388608),
    preferred INTEGER NOT NULL DEFAULT 0 CHECK(preferred IN (0,1)),
    PRIMARY KEY(assistant,slot), UNIQUE(assistant,sha256)
) STRICT;
CREATE UNIQUE INDEX res_main_portrait ON res_portraits(assistant) WHERE preferred=1;
CREATE TABLE res_files (
    id TEXT PRIMARY KEY,
    project TEXT NOT NULL REFERENCES res_items(id) ON DELETE CASCADE,
    path TEXT NOT NULL,
    revision INTEGER NOT NULL CHECK(revision>0),
    kind TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    bytes BLOB NOT NULL,
    image_info TEXT,
    -- Spoken words are part of this immutable recording, not a playback request.
    spoken_text TEXT CHECK(spoken_text IS NULL OR (kind='audio' AND length(spoken_text)>0)),
    producer TEXT REFERENCES res_actions(operation) ON DELETE SET NULL,
    source TEXT REFERENCES res_files(id) ON DELETE SET NULL,
    private INTEGER NOT NULL CHECK(private IN (0,1)),
    UNIQUE(project,path,revision)
) STRICT;
CREATE INDEX res_private_files ON res_files(id) WHERE private=1;
CREATE TABLE res_parts (
    run INTEGER NOT NULL REFERENCES res_routes(run) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    operation TEXT NOT NULL REFERENCES res_actions(operation) ON DELETE CASCADE,
    text TEXT,
    file TEXT REFERENCES res_files(id),
    CHECK((text IS NULL) != (file IS NULL)),
    PRIMARY KEY(run,position),
    UNIQUE(run,file)
) STRICT;
