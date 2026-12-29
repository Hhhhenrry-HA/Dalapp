-- The work thread is its own transcript. No copy of the private chat is made.
CREATE TABLE IF NOT EXISTS jobs (
    id TEXT PRIMARY KEY, owner TEXT NOT NULL, issuer TEXT NOT NULL,
    handoff TEXT UNIQUE, title TEXT NOT NULL, state TEXT NOT NULL,
    run TEXT NOT NULL UNIQUE, binding INTEGER NOT NULL, updated INTEGER NOT NULL,
    editor TEXT, receipts TEXT NOT NULL DEFAULT '[]'
) STRICT;
CREATE INDEX IF NOT EXISTS jobs_by_owner ON jobs(owner,updated);
CREATE TRIGGER IF NOT EXISTS retire_job_outbox AFTER DELETE ON jobs
BEGIN
    DELETE FROM outgoing WHERE address=OLD.id;
END;
CREATE TABLE IF NOT EXISTS entries (
    position INTEGER PRIMARY KEY AUTOINCREMENT,
    job TEXT NOT NULL REFERENCES jobs ON DELETE CASCADE, run TEXT NOT NULL,
    id TEXT NOT NULL, body TEXT NOT NULL, draft INTEGER NOT NULL, assigned INTEGER NOT NULL,
    UNIQUE(job, id)
) STRICT;
CREATE INDEX IF NOT EXISTS messages_by_job ON entries(job,position);
-- No surviving lease can run a model, tool, or approval after reopening.
UPDATE jobs SET state='interrupted' WHERE state IN ('running','approval','stopping');
UPDATE entries SET body=json_set(body,'$.isStreaming',json('false'),'$.isError',json('true')),draft=0 WHERE draft;
