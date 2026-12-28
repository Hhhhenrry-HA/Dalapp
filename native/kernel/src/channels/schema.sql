-- Channel records live in the same transaction as admission and the model receipt.
-- The authority to approve or wake a sender is connection-local (live.sql).
CREATE TABLE ch_modes (
    assistant TEXT PRIMARY KEY REFERENCES assistants(id),
    revision INTEGER NOT NULL, automatic INTEGER NOT NULL CHECK(automatic IN (0,1))
) STRICT;
CREATE TABLE ch_runs (
    run INTEGER PRIMARY KEY REFERENCES runs(id),
    selection INTEGER NOT NULL, mode_revision INTEGER NOT NULL,
    answer TEXT
) STRICT;

CREATE TABLE ch_groups (
    id INTEGER PRIMARY KEY AUTOINCREMENT, revision INTEGER NOT NULL,
    title TEXT NOT NULL, moderated INTEGER NOT NULL
) STRICT;
CREATE TABLE ch_members (
    room INTEGER NOT NULL REFERENCES ch_groups(id) ON DELETE CASCADE,
    assistant TEXT NOT NULL REFERENCES assistants(id),
    joined INTEGER NOT NULL, PRIMARY KEY(room,assistant)
) STRICT;
-- A roster change is an event. A rejoined member starts at the new roster, not at creation.
CREATE TABLE ch_posts (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    room INTEGER NOT NULL REFERENCES ch_groups(id) ON DELETE CASCADE,
    revision INTEGER NOT NULL, request TEXT, author TEXT, author_name TEXT,
    body TEXT NOT NULL, mentions TEXT NOT NULL, reply_to INTEGER REFERENCES ch_posts(id),
    profile INTEGER NOT NULL DEFAULT 0, closed INTEGER NOT NULL DEFAULT 0,
    anchor INTEGER, UNIQUE(room,request)
) STRICT;
CREATE INDEX ch_room_history ON ch_posts(room,id);
CREATE TABLE ch_group_work (
    run INTEGER PRIMARY KEY REFERENCES ch_runs(run) ON DELETE CASCADE,
    trigger_post INTEGER NOT NULL REFERENCES ch_posts(id) ON DELETE CASCADE,
    assistant TEXT NOT NULL REFERENCES assistants(id),
    notes TEXT NOT NULL DEFAULT '[]',
    mentions TEXT NOT NULL DEFAULT '[]', reply_to INTEGER NOT NULL REFERENCES ch_posts(id),
    publication INTEGER UNIQUE REFERENCES ch_posts(id),
    decision TEXT CHECK(decision IN ('published','denied','expired')),
    UNIQUE(trigger_post,assistant)
) STRICT;

CREATE TABLE ch_plans (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    assistant TEXT NOT NULL REFERENCES assistants(id), revision INTEGER NOT NULL,
    instruction TEXT NOT NULL, is_check INTEGER NOT NULL,
    timing TEXT NOT NULL CHECK(json_valid(timing)),
    due INTEGER, paused INTEGER NOT NULL, automatic INTEGER NOT NULL,
    notice TEXT NOT NULL CHECK(notice IN ('all','errors','none')),
    policy INTEGER NOT NULL, selection INTEGER NOT NULL, mode_revision INTEGER NOT NULL,
    service TEXT NOT NULL, model TEXT NOT NULL,
    baseline TEXT,
    -- Set when this host could no longer resolve the plan's zone; cleared by a new timing.
    zone_lost INTEGER NOT NULL DEFAULT 0 CHECK(zone_lost IN (0,1) AND (zone_lost=0 OR paused=1))
) STRICT;
CREATE INDEX ch_wake ON ch_plans(due,id) WHERE paused=0 AND due IS NOT NULL;
CREATE TABLE ch_occurrences (
    run INTEGER PRIMARY KEY REFERENCES ch_runs(run) ON DELETE CASCADE,
    plan INTEGER NOT NULL REFERENCES ch_plans(id) ON DELETE CASCADE,
    revision INTEGER NOT NULL, due INTEGER, manual TEXT,
    baseline TEXT, cursor TEXT, handed_through INTEGER NOT NULL DEFAULT 0,
    outcome TEXT CHECK(outcome IN ('completed','matched','clear','repeat','failed','unknown')),
    CHECK((manual IS NULL) != (due IS NULL)),
    UNIQUE(plan,revision,due), UNIQUE(plan,manual)
) STRICT;
-- Each row is one indivisible, ordered batch of paired actions and receipts.
CREATE TABLE ch_batches (
    run INTEGER NOT NULL REFERENCES ch_occurrences(run) ON DELETE CASCADE,
    number INTEGER NOT NULL, body TEXT NOT NULL, digest TEXT NOT NULL,
    PRIMARY KEY(run,number)
) STRICT;

CREATE TABLE ch_handoffs (
    id INTEGER PRIMARY KEY AUTOINCREMENT, source INTEGER NOT NULL REFERENCES runs(id),
    request TEXT NOT NULL, target TEXT NOT NULL REFERENCES assistants(id),
    instruction TEXT NOT NULL, follow INTEGER NOT NULL,
    sender_selection INTEGER NOT NULL, sender_mode INTEGER NOT NULL,
    target_selection INTEGER NOT NULL, target_mode INTEGER NOT NULL, target_policy INTEGER NOT NULL,
    worker INTEGER UNIQUE REFERENCES ch_runs(run),
    decision TEXT CHECK(decision IN ('accepted','denied','expired','revoked')),
    UNIQUE(source,request)
) STRICT;
CREATE TABLE ch_followups (
    source INTEGER PRIMARY KEY REFERENCES runs(id),
    run INTEGER UNIQUE NOT NULL REFERENCES ch_runs(run) ON DELETE CASCADE
) STRICT;
