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

-- The first run owns the title. Later attempts borrow its address, never
-- another transcript. The scoped run already stores the actual answer.
CREATE TABLE ch_work (
    run INTEGER PRIMARY KEY REFERENCES ch_runs(run) ON DELETE CASCADE,
    thread INTEGER NOT NULL REFERENCES ch_runs(run) ON DELETE CASCADE,
    title TEXT,
    CHECK(thread <= run AND (thread=run)=(title IS NOT NULL))
) STRICT;
CREATE INDEX work_attempts ON ch_work(thread,run);
CREATE INDEX work_roots ON ch_work(thread) WHERE thread=run;

CREATE TABLE ch_groups (
    id INTEGER PRIMARY KEY AUTOINCREMENT, revision INTEGER NOT NULL,
    title TEXT NOT NULL, announcement TEXT NOT NULL, moderated INTEGER NOT NULL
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
    created_ms INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
    body TEXT NOT NULL, mentions TEXT NOT NULL, reply_to INTEGER REFERENCES ch_posts(id),
    profile INTEGER NOT NULL DEFAULT 0, closed INTEGER NOT NULL DEFAULT 0,
    anchor INTEGER, UNIQUE(room,request)
) STRICT;
CREATE INDEX ch_roster_at_post ON ch_posts(room,revision) WHERE profile=1;
CREATE INDEX ch_profile_history ON ch_posts(room,id) WHERE profile=1;
CREATE INDEX ch_group_anchors ON ch_posts(room,anchor) WHERE anchor IS NOT NULL;
CREATE INDEX ch_room_history ON ch_posts(room,id);
CREATE INDEX ch_open_posts ON ch_posts(room) WHERE closed=0;
-- The post itself is the queue item. Freezing its prefix consumes it;
-- closing it on stop or restart prevents dispatch.
CREATE INDEX ch_group_queue ON ch_posts(room,id)
    WHERE closed=0 AND anchor IS NULL AND author IS NOT NULL AND mentions<>'[]';
CREATE VIEW ch_group_queue_head AS
    SELECT room,min(id) AS event FROM ch_posts
    WHERE closed=0 AND anchor IS NULL AND author IS NOT NULL AND mentions<>'[]'
    GROUP BY room;
CREATE TABLE ch_group_work (
    run INTEGER PRIMARY KEY REFERENCES ch_runs(run) ON DELETE CASCADE,
    trigger_post INTEGER NOT NULL REFERENCES ch_posts(id) ON DELETE CASCADE,
    assistant TEXT NOT NULL REFERENCES assistants(id),
    notes TEXT NOT NULL DEFAULT '[]',
    -- A manual summary has a frozen head but cannot address a public reply.
    mentions TEXT NOT NULL DEFAULT '[]', reply_to INTEGER REFERENCES ch_posts(id),
    publication INTEGER UNIQUE REFERENCES ch_posts(id),
    decision TEXT CHECK(decision IN ('published','denied','expired')),
    CHECK(reply_to IS NOT NULL OR (publication IS NULL AND mentions='[]' AND notes='[]'))
) STRICT;
CREATE UNIQUE INDEX ch_group_recipient ON ch_group_work(trigger_post,assistant) WHERE reply_to IS NOT NULL;
CREATE INDEX ch_pending_group ON ch_group_work(run) WHERE decision IS NULL;
CREATE INDEX ch_unpublished_group ON ch_group_work(trigger_post)
    WHERE publication IS NULL AND (decision IS NULL OR decision='expired');
CREATE TABLE ch_group_checkpoints (
    room INTEGER NOT NULL, assistant TEXT NOT NULL,
    through_post INTEGER NOT NULL REFERENCES ch_posts(id) ON DELETE CASCADE,
    summary TEXT NOT NULL CHECK(length(summary)>0),
    PRIMARY KEY(room,assistant,through_post),
    FOREIGN KEY(room,assistant) REFERENCES ch_members(room,assistant) ON DELETE CASCADE
) STRICT;

CREATE TABLE ch_plans (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    title TEXT NOT NULL, revision INTEGER NOT NULL,
    assistant TEXT REFERENCES assistants(id), local_kind TEXT CHECK(local_kind IN ('Reminder','Release')),
    instruction TEXT NOT NULL, is_check INTEGER NOT NULL,
    timing TEXT NOT NULL CHECK(json_valid(timing)),
    due INTEGER, paused INTEGER NOT NULL, automatic INTEGER NOT NULL,
    notice TEXT NOT NULL CHECK(notice IN ('all','errors','none')),
    policy INTEGER, selection INTEGER, mode_revision INTEGER,
    service TEXT, model TEXT,
    workspace TEXT CHECK(workspace IS NULL OR (assistant IS NOT NULL AND json_valid(workspace))),
    baseline TEXT,
    -- Set when this host could no longer resolve the plan's zone; cleared by a new timing.
    zone_lost INTEGER NOT NULL DEFAULT 0 CHECK(zone_lost IN (0,1) AND (zone_lost=0 OR paused=1)),
    CHECK((assistant IS NULL)=(local_kind IS NOT NULL)),
    CHECK(CASE WHEN assistant IS NULL THEN is_check=0 AND automatic=0 AND service IS NULL AND model IS NULL
        AND policy IS NULL AND selection IS NULL AND mode_revision IS NULL
        ELSE service IS NOT NULL AND model IS NOT NULL AND policy IS NOT NULL AND selection IS NOT NULL AND mode_revision IS NOT NULL END)
) STRICT;
CREATE INDEX ch_wake ON ch_plans(due,id) WHERE paused=0 AND due IS NOT NULL;
CREATE TABLE ch_occurrences (
    run INTEGER PRIMARY KEY REFERENCES ch_runs(run) ON DELETE CASCADE,
    plan INTEGER NOT NULL REFERENCES ch_plans(id) ON DELETE CASCADE,
    revision INTEGER NOT NULL, due INTEGER, manual TEXT,
    title TEXT NOT NULL, is_check INTEGER NOT NULL, notice TEXT NOT NULL,
    workspace TEXT CHECK(workspace IS NULL OR json_valid(workspace)),
    seen INTEGER NOT NULL DEFAULT 0,
    baseline TEXT, cursor TEXT, handed_through INTEGER NOT NULL DEFAULT 0,
    outcome TEXT CHECK(outcome IN ('completed','matched','clear','repeat','failed','unknown')),
    CHECK((manual IS NULL) != (due IS NULL)),
    UNIQUE(plan,revision,due), UNIQUE(plan,manual)
) STRICT;
CREATE INDEX ch_plan_runs ON ch_occurrences(plan,run);
-- Timers have no assistant, model turn or approval. A manual click and an
-- alarm reserve different identities, each durably before any public GET.
CREATE TABLE ch_clock_runs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    plan INTEGER NOT NULL REFERENCES ch_plans(id) ON DELETE CASCADE,
    revision INTEGER NOT NULL, due INTEGER, manual TEXT,
    title TEXT NOT NULL, kind TEXT NOT NULL CHECK(kind IN ('Reminder','Release')),
    instruction TEXT NOT NULL, notice TEXT NOT NULL,
    started INTEGER NOT NULL, outcome TEXT, result TEXT, seen INTEGER NOT NULL DEFAULT 0,
    CHECK((manual IS NULL) != (due IS NULL)),
    UNIQUE(plan,revision,due), UNIQUE(plan,manual)
) STRICT;
CREATE INDEX ch_task_unseen ON ch_occurrences(run) WHERE seen=0;
CREATE INDEX ch_clock_unseen ON ch_clock_runs(id) WHERE seen=0;
CREATE INDEX ch_clock_open ON ch_clock_runs(plan) WHERE outcome IS NULL;
CREATE INDEX ch_resumable ON ch_occurrences(run) WHERE cursor IS NOT NULL;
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
CREATE INDEX ch_pending_handoff ON ch_handoffs(id) WHERE decision IS NULL;
-- A received assignment is the same work for both participants. Never
-- manufacture a copy in the requester's private history.
-- A thread is an address, not an authority. The delegated run keeps its
-- original route; later owner questions never replace the sender's receipt.
CREATE VIEW ch_work_turns AS
SELECT w.run, w.thread, h.title, NULL AS handoff, NULL AS issuer
FROM ch_work w JOIN ch_work h ON h.run=w.thread AND h.thread=h.run
UNION ALL
SELECT h.worker, h.worker, substr(h.instruction,1,80), h.id, s.assistant
FROM ch_handoffs h JOIN runs s ON s.id=h.source WHERE h.decision='accepted'
UNION ALL
SELECT w.run, w.thread, substr(h.instruction,1,80), h.id, s.assistant
FROM ch_work w JOIN ch_handoffs h ON h.worker=w.thread JOIN runs s ON s.id=h.source
WHERE h.decision='accepted';

-- A manual fold has a run and an address for cancellation, but no new
-- question. Never replace a work receipt with the summarizer's operation.
CREATE VIEW ch_work_dialogue AS
SELECT w.* FROM ch_work w WHERE NOT EXISTS(
    SELECT 1 FROM chat_turns t WHERE t.run=w.run AND t.manual_epoch IS NOT NULL
);
-- Look up one tail per job, rather than checking every historical turn
-- against every later attempt. A delegated root has no ch_work row.
CREATE VIEW ch_inbox AS
WITH roots AS (
    SELECT thread,title,NULL AS handoff,NULL AS issuer FROM ch_work WHERE thread=run
    UNION ALL
    SELECT h.worker,substr(h.instruction,1,80),h.id,s.assistant
    FROM ch_handoffs h JOIN runs s ON s.id=h.source WHERE h.decision='accepted'
)
SELECT w.thread, r.id AS run, w.title, r.assistant, r.phase,
       EXISTS(SELECT 1 FROM res_actions a WHERE a.run=r.id AND a.state='waiting') AS approval,
       w.handoff, w.issuer
FROM roots w JOIN runs r ON r.id=coalesce(
    (SELECT max(run) FROM ch_work_dialogue WHERE thread=w.thread),w.thread);
CREATE TABLE ch_followups (
    source INTEGER PRIMARY KEY REFERENCES runs(id),
    run INTEGER UNIQUE NOT NULL REFERENCES ch_runs(run) ON DELETE CASCADE
) STRICT;
