-- Losing the writer connection deliberately destroys capabilities, not results.
CREATE TEMP TABLE IF NOT EXISTS ch_approvals (
    ticket TEXT PRIMARY KEY, run INTEGER NOT NULL, subject TEXT NOT NULL,
    item INTEGER NOT NULL, issued_through INTEGER NOT NULL, digest TEXT NOT NULL, UNIQUE(subject,item)
) STRICT;
CREATE TEMP TABLE IF NOT EXISTS ch_resumed (run INTEGER PRIMARY KEY) STRICT;
CREATE TEMP TABLE IF NOT EXISTS ch_waiting (source INTEGER PRIMARY KEY, first_receipt INTEGER NOT NULL) STRICT;
CREATE TEMP TABLE IF NOT EXISTS ch_seen (
    recipient INTEGER NOT NULL, event TEXT NOT NULL, PRIMARY KEY(recipient,event)
) STRICT;
CREATE TEMP TABLE IF NOT EXISTS ch_session (after_run INTEGER NOT NULL) STRICT;
INSERT INTO ch_session SELECT coalesce(max(id),0) FROM runs HAVING NOT EXISTS (SELECT 1 FROM ch_session);
