-- Local to this owner. Replacing or forgetting the source also forgets its
-- translation. No media permission or paid dispatch is an exportable grant.
CREATE TABLE chat_media_rules (
    assistant TEXT PRIMARY KEY REFERENCES assistants(id) ON DELETE CASCADE,
    revision INTEGER NOT NULL CHECK(revision>0),
    rules TEXT NOT NULL CHECK(json_valid(rules))
) STRICT;
CREATE TABLE chat_translations (
    question INTEGER NOT NULL REFERENCES messages(seq) ON DELETE CASCADE,
    line TEXT NOT NULL, source TEXT NOT NULL, operation TEXT NOT NULL UNIQUE,
    outcome TEXT NOT NULL CHECK(outcome IN ('sent','confirmed','failed','unknown')),
    translated TEXT, receipt TEXT, detail TEXT,
    service TEXT, model TEXT, created INTEGER,
    status INTEGER, duration INTEGER, usage TEXT CHECK(usage IS NULL OR json_valid(usage)),
    PRIMARY KEY(question,line)
) STRICT;
-- Display-only facts. They are not model batches, runnable operations or
-- authorization. Replacing the answer or deleting the source forgets them.
CREATE TABLE chat_history_details (
    question INTEGER PRIMARY KEY REFERENCES messages(seq) ON DELETE CASCADE,
    run INTEGER NOT NULL UNIQUE REFERENCES chat_turns(run) ON DELETE CASCADE,
    entries TEXT NOT NULL CHECK(json_valid(entries) AND json_type(entries)='array')
) STRICT;
-- Previously connected devices belong to a frozen roster. Keep their
-- private addressing out of both the public ledger and the model prompt.
CREATE TABLE chat_group_history (
    post INTEGER PRIMARY KEY REFERENCES ch_posts(id) ON DELETE CASCADE,
    members TEXT NOT NULL CHECK(json_valid(members) AND json_type(members)='array')
) STRICT;
