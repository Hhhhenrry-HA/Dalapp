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
-- A replacement is invisible until the whole answer commits. The question itself
-- remains in messages; root is the stable original question, run is a version.
CREATE TABLE chat_turns (
    run INTEGER PRIMARY KEY REFERENCES runs(id), root INTEGER NOT NULL REFERENCES runs(id),
    based_on INTEGER REFERENCES runs(id), current INTEGER NOT NULL CHECK(current IN (0,1)),
    selection INTEGER NOT NULL, service TEXT NOT NULL, model TEXT NOT NULL,
    resume_epoch INTEGER, resource_stamp INTEGER, edited INTEGER NOT NULL DEFAULT 0,
    usage_source TEXT NOT NULL DEFAULT 'none' CHECK(usage_source IN ('reported','estimated','none')),
    input_tokens INTEGER, output_tokens INTEGER, cached_tokens INTEGER, reasoning_tokens INTEGER
) STRICT;
CREATE UNIQUE INDEX one_visible_answer ON chat_turns(root) WHERE current=1;
CREATE INDEX chat_versions ON chat_turns(root,run);
CREATE TABLE chat_answers (
    run INTEGER PRIMARY KEY REFERENCES chat_turns(run) ON DELETE CASCADE,
    text TEXT NOT NULL, reasoning TEXT
) STRICT;
-- A successful edit archives an unanswered question's wording. A plain retry of
-- that same wording creates no empty version. Failed candidates never count.
CREATE VIEW chat_archived_versions AS
SELECT t.root,t.run,t.current,m.assistant,m.content AS question,a.text AS answer
FROM chat_turns t JOIN messages m ON m.run=t.run AND m.reply=0
LEFT JOIN chat_answers a ON a.run=t.run
WHERE a.run IS NOT NULL OR (t.run=t.root AND t.current=0 AND EXISTS (
    SELECT 1 FROM chat_turns e JOIN chat_answers b ON b.run=e.run
    JOIN messages q ON q.run=e.run AND q.reply=0
    WHERE e.root=t.root AND e.based_on=t.run AND e.edited=1 AND q.content<>m.content));

-- A model step can be resumed only after ALL its calls have confirmed results.
CREATE TABLE chat_batches (
    run INTEGER NOT NULL REFERENCES chat_turns(run) ON DELETE CASCADE,
    batch INTEGER NOT NULL, messages TEXT NOT NULL, replay TEXT, PRIMARY KEY(run,batch)
) STRICT;
-- Write intent before leaving SQLite. No draft, client key or raw transport in this log.
CREATE TABLE chat_operations (
    id TEXT PRIMARY KEY, run INTEGER NOT NULL REFERENCES runs(id),
    kind TEXT NOT NULL CHECK(kind IN ('model','tool')), call_id TEXT,
    outcome TEXT NOT NULL CHECK(outcome IN ('sent','confirmed','failed','unknown','reconciled')),
    receipt TEXT, UNIQUE(run,call_id)
) STRICT;
CREATE INDEX chat_effects ON chat_operations(run,outcome);
CREATE TABLE chat_checkpoints (
    assistant TEXT PRIMARY KEY REFERENCES assistants(id), through_seq INTEGER NOT NULL,
    summary TEXT NOT NULL
) STRICT;
-- Keyset order never moves a question when another version wins. This projection
-- includes P1 document pointers and imported user text, but never another domain.
CREATE VIEW chat_history AS
SELECT q.assistant, q.seq, q.pinned, q.run AS root, v.run, v.content AS question,
       r.phase, r.origin, a.text AS answer, a.reasoning, t.selection,
       t.service, t.model, t.usage_source, t.input_tokens, t.output_tokens,
       t.cached_tokens, t.reasoning_tokens
FROM messages q
LEFT JOIN chat_turns t ON t.root=q.run AND t.current=1
JOIN messages v ON v.seq=coalesce((SELECT seq FROM messages WHERE run=t.run AND reply=0),q.seq)
LEFT JOIN runs r ON r.id=v.run
LEFT JOIN chat_answers a ON a.run=v.run
WHERE q.reply=0 AND (q.run IS NULL OR (r.scope=0 AND
      NOT EXISTS(SELECT 1 FROM chat_turns alt WHERE alt.run=q.run AND alt.based_on IS NOT NULL)));
