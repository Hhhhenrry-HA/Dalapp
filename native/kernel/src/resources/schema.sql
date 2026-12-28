-- One home, one writer. Names never participate in authorization or routing.
CREATE TABLE res_items (
    id TEXT PRIMARY KEY,
    kind TEXT NOT NULL CHECK(kind IN ('memory','skill','project','command','mcp','retrieval','web','office','vision','image','audio','video')),
    owner TEXT REFERENCES assistants(id),
    name TEXT NOT NULL,
    body TEXT NOT NULL,
    revision INTEGER NOT NULL CHECK(revision>0)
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
CREATE UNIQUE INDEX res_run_fence ON res_actions(run) WHERE state IN ('waiting','sent','stopping','unknown');
CREATE UNIQUE INDEX res_project_fence ON res_actions(project) WHERE state IN ('sent','stopping','unknown');
-- Small, bounded, immutable versions. A BLOB and its receipt are committed together;
-- no filesystem staging, name-based recovery, or second copy for a delivered file.
CREATE TABLE res_files (
    id TEXT PRIMARY KEY,
    project TEXT NOT NULL REFERENCES res_items(id) ON DELETE CASCADE,
    path TEXT NOT NULL,
    revision INTEGER NOT NULL CHECK(revision>0),
    kind TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    bytes BLOB NOT NULL,
    producer TEXT REFERENCES res_actions(operation) ON DELETE SET NULL,
    source TEXT REFERENCES res_files(id) ON DELETE SET NULL,
    private INTEGER NOT NULL CHECK(private IN (0,1)),
    UNIQUE(project,path,revision)
) STRICT;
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
