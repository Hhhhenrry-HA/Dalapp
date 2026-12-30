-- Only non-secret, versioned service metadata belongs here. A retired service keeps
-- its generation to prevent delayed configuration from restoring the old authority.
CREATE TABLE chat_services (
    id TEXT PRIMARY KEY, revision INTEGER NOT NULL, presets TEXT
) STRICT;
CREATE TABLE chat_selection (
    assistant TEXT PRIMARY KEY REFERENCES assistants(id), revision INTEGER NOT NULL,
    service TEXT REFERENCES chat_services(id), model TEXT,
    -- A private override belongs to this assistant and this chosen model only.
    effort TEXT CHECK(effort IS NULL OR model IS NOT NULL),
    CHECK((service IS NULL) = (model IS NULL))
) STRICT;
-- A run pins one revision of the requirements through recovery and replay.
CREATE TABLE chat_delivery (
    revision INTEGER PRIMARY KEY, enabled INTEGER NOT NULL CHECK(enabled IN (0,1)), requirements TEXT
) STRICT;
-- A question keeps its original identity and has exactly one live run.
-- replaces is the old dispatch ID for duplicate delivery checks, never a transcript.
CREATE TABLE chat_turns (
    run INTEGER PRIMARY KEY REFERENCES runs(id), root INTEGER NOT NULL UNIQUE REFERENCES runs(id),
    replaces INTEGER REFERENCES runs(id),
    reply_rule INTEGER REFERENCES chat_delivery(revision),
    selection INTEGER NOT NULL, service TEXT NOT NULL, model TEXT NOT NULL,
    -- Execution choice, needed to continue the same admitted attempt after
    -- a restart without silently switching services or thresholds.
    compaction TEXT CHECK(compaction IS NULL OR json_valid(compaction)),
    -- A manual compression is a billable run, not a question. Keep the
    -- observed revision for deduplication and recovery, never a history copy.
    manual_epoch INTEGER CHECK(manual_epoch IS NULL OR (manual_epoch>=0 AND compaction IS NOT NULL AND root=run)),
    resume_epoch INTEGER, resource_stamp INTEGER, edited INTEGER NOT NULL DEFAULT 0,
    -- The interrupted stream belongs to this run only, never to model context.
    partial TEXT, partial_reasoning TEXT,
    usage_source TEXT NOT NULL DEFAULT 'none' CHECK(usage_source IN ('reported','estimated','none')),
    input_tokens INTEGER, output_tokens INTEGER, cached_tokens INTEGER, reasoning_tokens INTEGER
) STRICT;
CREATE INDEX chat_rule_runs ON chat_turns(reply_rule) WHERE reply_rule IS NOT NULL;
CREATE TRIGGER forget_reply_rule AFTER DELETE ON chat_turns WHEN OLD.reply_rule IS NOT NULL BEGIN
    DELETE FROM chat_delivery WHERE revision=OLD.reply_rule AND revision<(SELECT max(revision) FROM chat_delivery)
        AND NOT EXISTS(SELECT 1 FROM chat_turns WHERE reply_rule=OLD.reply_rule);
END;
CREATE TABLE chat_answers (
    run INTEGER PRIMARY KEY REFERENCES chat_turns(run) ON DELETE CASCADE,
    created_ms INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
    text TEXT NOT NULL, reasoning TEXT
) STRICT;
-- A model step can be resumed only after ALL its calls have confirmed results.
CREATE TABLE chat_batches (
    run INTEGER NOT NULL REFERENCES chat_turns(run) ON DELETE CASCADE,
    created_ms INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
    batch INTEGER NOT NULL, messages TEXT NOT NULL, replay TEXT, summary TEXT, PRIMARY KEY(run,batch)
) STRICT;
-- Only consumed owner inputs. Position relative to completed batches keeps
-- approvals and tool receipts before the correction, including on resume.
-- Forgetting removes all text and keeps only the same dedup identity as runs.
CREATE TABLE chat_inputs (
    position INTEGER PRIMARY KEY, run INTEGER NOT NULL REFERENCES runs(id) ON DELETE CASCADE,
    created_ms INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
    request TEXT NOT NULL UNIQUE, after_batch INTEGER NOT NULL CHECK(after_batch>=0),
    content TEXT, fragment TEXT, CHECK(content IS NOT NULL OR (fragment IS NULL AND after_batch=0))
) STRICT;
CREATE INDEX chat_input_order ON chat_inputs(run,position);
-- User files follow the question, assistant exports follow the replaceable run.
CREATE TABLE chat_attachments (
    id TEXT PRIMARY KEY, question INTEGER REFERENCES messages(seq) ON DELETE CASCADE,
    post INTEGER REFERENCES ch_posts(id) ON DELETE CASCADE,
    export_run INTEGER REFERENCES chat_turns(run) ON DELETE CASCADE,
    addition TEXT REFERENCES chat_inputs(request) ON DELETE CASCADE, ordinal INTEGER NOT NULL,
    name TEXT NOT NULL, mime TEXT NOT NULL, kind TEXT NOT NULL,
    sha256 TEXT NOT NULL, bytes BLOB NOT NULL,
    CHECK((question IS NOT NULL) + (post IS NOT NULL) + (export_run IS NOT NULL) = 1),
    CHECK(addition IS NULL OR question IS NOT NULL)
) STRICT;
CREATE UNIQUE INDEX export_attachment_order ON chat_attachments(export_run,ordinal) WHERE export_run IS NOT NULL;
CREATE UNIQUE INDEX group_attachment_order ON chat_attachments(post,ordinal);
CREATE UNIQUE INDEX chat_attachment_order ON chat_attachments(question,coalesce(addition,''),ordinal);
CREATE INDEX chat_attachment_addition ON chat_attachments(addition);
CREATE TRIGGER forget_input_files AFTER UPDATE OF content ON chat_inputs WHEN NEW.content IS NULL BEGIN
    DELETE FROM chat_attachments WHERE addition=NEW.request;
END;
-- Write intent before leaving SQLite. No draft, client key or raw transport in this log.
CREATE TABLE chat_operations (
    id TEXT PRIMARY KEY, run INTEGER NOT NULL REFERENCES runs(id),
    kind TEXT NOT NULL CHECK(kind IN ('model','tool','summary')), call_id TEXT,
    summary_key TEXT CHECK((kind='summary')=(summary_key IS NOT NULL)
        AND (summary_key IS NULL OR (length(summary_key)=64 AND summary_key NOT GLOB '*[^a-f0-9]*'))),
    summary_usage TEXT CHECK(summary_usage IS NULL OR (kind='summary' AND json_valid(summary_usage))),
    skill TEXT REFERENCES res_items(id) ON DELETE SET NULL CHECK(skill IS NULL OR (kind='tool' AND outcome='confirmed')),
    skill_revision INTEGER,
    outcome TEXT NOT NULL CHECK(outcome IN ('sent','confirmed','failed','unknown','reconciled','superseded')),
    summary_rejection TEXT CHECK(summary_rejection IS NULL OR (kind='summary' AND outcome='confirmed'
        AND summary_rejection IN ('Empty','NoSavings','Budget'))),
    receipt TEXT, UNIQUE(run,call_id),
    CHECK(outcome!='superseded' OR (kind='model' AND receipt IS NULL))
) STRICT;
CREATE INDEX chat_effects ON chat_operations(run,outcome);
CREATE INDEX chat_skill_reads ON chat_operations(skill,run) WHERE skill IS NOT NULL;
CREATE INDEX unsettled_dispatch ON chat_operations(id) WHERE outcome='sent';
CREATE INDEX summary_receipts ON chat_operations(summary_key,run)
    WHERE summary_key IS NOT NULL;
-- Not included in portable data. Clearing diagnostics never deletes an effect.
CREATE TABLE request_log (
    op TEXT UNIQUE REFERENCES chat_operations(id) ON DELETE CASCADE,
    memory_id TEXT UNIQUE, memory_owner TEXT, memory_through INTEGER,
    memory_outcome TEXT CHECK(memory_outcome IN ('sent','confirmed','failed','unknown')),
    created INTEGER NOT NULL, service TEXT NOT NULL, model TEXT NOT NULL,
    status INTEGER, duration INTEGER, usage TEXT CHECK(usage IS NULL OR json_valid(usage)),
    provider_error TEXT CHECK(length(provider_error)<=2049),
    CHECK((op IS NULL)=(memory_id IS NOT NULL) AND (op IS NULL)=(memory_owner IS NOT NULL)
        AND (op IS NULL)=(memory_through IS NOT NULL) AND (op IS NULL)=(memory_outcome IS NOT NULL)),
    FOREIGN KEY(memory_owner,memory_through) REFERENCES chat_checkpoints(assistant,through_seq) ON DELETE CASCADE
) STRICT;
CREATE INDEX memory_request_source ON request_log(memory_owner,memory_through) WHERE memory_owner IS NOT NULL;
CREATE TABLE chat_checkpoints (
    assistant TEXT NOT NULL REFERENCES assistants(id), through_seq INTEGER NOT NULL,
    thread INTEGER REFERENCES ch_runs(run) ON DELETE CASCADE,
    created_ms INTEGER NOT NULL DEFAULT (CAST(unixepoch('subsec') * 1000 AS INTEGER)),
    summary TEXT NOT NULL, PRIMARY KEY(assistant,through_seq)
) STRICT;
CREATE INDEX chat_prefix ON chat_checkpoints(assistant,thread,through_seq);
CREATE INDEX chat_topics ON chat_checkpoints(assistant,through_seq) WHERE thread IS NULL AND summary='';
-- One durable cursor per owner conversation. A completed lane has no
-- pending checkpoint and therefore no entry in the scheduler's index.
CREATE TABLE chat_memory_progress (
    assistant TEXT NOT NULL, lane INTEGER NOT NULL CHECK(lane>=0),
    through_seq INTEGER, pending INTEGER, dispatch TEXT,
    PRIMARY KEY(assistant,lane),
    CHECK(through_seq IS NOT NULL OR pending IS NOT NULL),
    CHECK(pending IS NULL OR pending>coalesce(through_seq,0)),
    CHECK(dispatch IS NULL OR (pending IS NOT NULL AND dispatch IN ('sent','unknown','partial'))),
    FOREIGN KEY(assistant,through_seq) REFERENCES chat_checkpoints(assistant,through_seq) ON DELETE CASCADE,
    FOREIGN KEY(assistant,pending) REFERENCES chat_checkpoints(assistant,through_seq) ON DELETE CASCADE
) STRICT;
CREATE INDEX chat_memory_anchor ON chat_memory_progress(assistant,through_seq);
CREATE INDEX chat_memory_due ON chat_memory_progress(assistant,pending) WHERE pending IS NOT NULL;
CREATE INDEX chat_memory_billing ON chat_memory_progress(dispatch) WHERE dispatch IS NOT NULL;

-- Restores insert the existing cursors before their referenced checkpoints
-- under deferred foreign keys. Never rewind them or clear an uncertain bill.
CREATE TRIGGER enqueue_memory AFTER INSERT ON chat_checkpoints
WHEN NEW.thread IS NULL OR EXISTS(
    SELECT 1 FROM ch_work w JOIN runs r ON r.id=w.run
    WHERE w.thread=NEW.thread AND w.run=w.thread AND r.assistant=NEW.assistant
) BEGIN
    INSERT INTO chat_memory_progress(assistant,lane,pending)
    VALUES(NEW.assistant,coalesce(NEW.thread,0),NEW.through_seq)
    ON CONFLICT(assistant,lane) DO UPDATE SET pending=excluded.pending
    WHERE excluded.pending>coalesce(through_seq,0)
      AND (pending IS NULL OR excluded.pending<pending);
END;

CREATE TRIGGER rewind_memory BEFORE DELETE ON chat_checkpoints BEGIN
    DELETE FROM chat_memory_progress WHERE assistant=OLD.assistant AND lane=coalesce(OLD.thread,0)
        AND NOT EXISTS(SELECT 1 FROM chat_checkpoints WHERE assistant=OLD.assistant
            AND thread IS OLD.thread AND through_seq<>OLD.through_seq);
    UPDATE chat_memory_progress SET through_seq=(
        SELECT max(through_seq) FROM chat_checkpoints
        WHERE assistant=OLD.assistant AND thread IS OLD.thread AND through_seq<OLD.through_seq
    ) WHERE assistant=OLD.assistant AND through_seq=OLD.through_seq;
    UPDATE chat_memory_progress SET pending=(
        SELECT min(through_seq) FROM chat_checkpoints
        WHERE assistant=OLD.assistant AND thread IS OLD.thread AND through_seq>OLD.through_seq
    ),dispatch=NULL WHERE assistant=OLD.assistant AND pending=OLD.through_seq;
END;
-- A pending reduction names only the read-only parts certified at dispatch.
-- It is removed in the same transaction as the reduction or the batch.
CREATE TABLE chat_large_parts (
    run INTEGER NOT NULL, batch INTEGER NOT NULL, question INTEGER NOT NULL REFERENCES messages(seq) ON DELETE CASCADE,
    parts TEXT NOT NULL, assistant TEXT NOT NULL,
    PRIMARY KEY(run,batch), FOREIGN KEY(run,batch) REFERENCES chat_batches(run,batch) ON DELETE CASCADE
) STRICT;
CREATE INDEX chat_large_pending ON chat_large_parts(assistant,question);
-- A correction can invalidate only summaries that include it. Keep earlier
-- checkpoints usable, including when the latest response is regenerated.
CREATE TRIGGER rewrite_prefix AFTER UPDATE OF content,run ON messages
WHEN OLD.reply=0 AND (OLD.run IS NULL OR (SELECT scope FROM runs WHERE id=OLD.run)=0) BEGIN
    DELETE FROM chat_checkpoints WHERE assistant=OLD.assistant AND thread IS NULL AND through_seq>=OLD.seq;
END;
CREATE TRIGGER forget_prefix AFTER DELETE ON messages
WHEN OLD.reply=0 AND (OLD.run IS NULL OR (SELECT scope FROM runs WHERE id=OLD.run)=0) BEGIN
    DELETE FROM chat_checkpoints WHERE assistant=OLD.assistant AND thread IS NULL AND through_seq>=OLD.seq;
END;
-- Keyset order never moves a question when the owner edits or retries. This projection
-- includes P1 document pointers and imported user text, but never another domain.
CREATE VIEW chat_journal AS
SELECT q.assistant, q.seq, q.pinned, coalesce(t.root,q.run) AS root, q.run, q.content AS question,
       r.phase, r.origin, coalesce(a.text,c.answer) AS answer, a.reasoning, t.selection,
       coalesce(r.scope,0) AS scope,
       t.service, t.model, t.usage_source, t.input_tokens, t.output_tokens,
       t.cached_tokens, t.reasoning_tokens,
       CASE WHEN EXISTS(SELECT 1 FROM chat_batches b WHERE b.run=q.run) THEN q.run END AS tool_run,
       EXISTS(SELECT 1 FROM chat_inputs i WHERE i.run=q.run AND i.content IS NOT NULL) AS has_inputs,
       t.reply_rule IS NOT NULL AS review_reply
FROM messages q
LEFT JOIN chat_turns t ON t.run=q.run
LEFT JOIN runs r ON r.id=q.run
LEFT JOIN chat_answers a ON a.run=q.run
LEFT JOIN ch_runs c ON c.run=q.run
WHERE q.reply=0;

CREATE VIEW chat_history AS SELECT * FROM chat_journal WHERE scope=0;
