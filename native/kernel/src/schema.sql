-- One isolated home, never opened by the Kotlin product.
CREATE TABLE home (singleton INTEGER PRIMARY KEY CHECK(singleton=1), identity TEXT NOT NULL) STRICT;
CREATE TABLE owner_profile (
    singleton INTEGER PRIMARY KEY CHECK(singleton=1),
    body TEXT NOT NULL, revision INTEGER NOT NULL CHECK(revision>0)
) STRICT;
CREATE TABLE assistants (
    id TEXT PRIMARY KEY, name TEXT NOT NULL, writable INTEGER NOT NULL DEFAULT 1,
    has_source INTEGER NOT NULL CHECK(has_source IN (0,1)),
    policy INTEGER NOT NULL DEFAULT 1, history_epoch INTEGER NOT NULL DEFAULT 0,
    -- The owner's standing description of this assistant; projected into each request.
    persona TEXT NOT NULL DEFAULT '', style TEXT NOT NULL DEFAULT '',
    gender TEXT NOT NULL DEFAULT '', appearance TEXT NOT NULL DEFAULT '',
    voice TEXT CHECK(voice IS NULL OR json_valid(voice)),
    profile_revision INTEGER NOT NULL DEFAULT 0,
    retired INTEGER NOT NULL DEFAULT 0 CHECK(retired IN (0,1))
) STRICT;
-- Historical tasks and other people's receipts keep their original author.
CREATE VIEW active_contacts AS SELECT * FROM assistants WHERE retired=0;
CREATE TABLE grants (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    verifier TEXT UNIQUE,
    scope TEXT NOT NULL CHECK(scope IN ('owner','review','forward')),
    assistant TEXT REFERENCES assistants(id),
    CHECK((scope='owner') = (assistant IS NULL))
) STRICT;
CREATE TABLE runs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    assistant TEXT NOT NULL REFERENCES assistants(id),
    origin INTEGER NOT NULL REFERENCES grants(id),
    request TEXT NOT NULL,
    base_run INTEGER REFERENCES runs(id),
    policy INTEGER NOT NULL,
    phase INTEGER NOT NULL,
    operation TEXT UNIQUE,
    model_receipt TEXT,
    object TEXT UNIQUE,
    sha256 TEXT,
    size INTEGER,
    scope INTEGER NOT NULL DEFAULT 0 CHECK(scope IN (0,1)),
    UNIQUE(scope,origin,request)
) STRICT;
CREATE INDEX assistant_tail ON runs(assistant,id);
CREATE INDEX private_tail ON runs(assistant,id) WHERE scope=0;
CREATE INDEX assistant_slot ON runs(assistant,phase);
CREATE INDEX work_by_phase ON runs(phase,id);
-- A question is stored once. A response refers to the actual immutable delivery.
CREATE TABLE messages (
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    assistant TEXT NOT NULL REFERENCES assistants(id),
    run INTEGER REFERENCES runs(id),
    content TEXT,
    created_ms INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
    reply INTEGER NOT NULL DEFAULT 0,
    pinned INTEGER NOT NULL DEFAULT 0 CHECK(pinned IN (0,1)),
    CHECK((content IS NULL) = (reply=1)),
    UNIQUE(run,reply)
) STRICT;
CREATE INDEX conversation ON messages(assistant,seq);
-- Only pins can cross a summary boundary. No sweep of archived messages.
CREATE INDEX pinned_messages ON messages(assistant,seq) WHERE pinned;
