-- These projections and hooks are installed on the single writer connection.
-- The rowid is the stable question/post address, not an execution version.
-- Only confirmed steps belonging to a completed answer are searchable.
-- Neither private reasoning nor the provider's replay envelope is a field.
CREATE TABLE IF NOT EXISTS private_order (
    owner TEXT NOT NULL, position INTEGER NOT NULL, PRIMARY KEY(owner,position)
) STRICT, WITHOUT ROWID;
-- Cross the page keys first. A long stretch of a worker's messages must
-- not be walked just to discover the last private question.
CREATE TEMP VIEW private_page AS
SELECT k.owner,k.position,h.* FROM private_order k
CROSS JOIN chat_history h ON h.seq=k.position AND h.assistant=k.owner;

CREATE TEMP VIEW private_trace AS
SELECT b.run,b.created_ms,CAST(coalesce(
          json_extract(j.value,'$.Assistant.text') || char(10) || json_extract(j.value,'$.Assistant.calls'),
          json_extract(j.value,'$.Tool.value')) AS TEXT) AS content
FROM chat_batches b, json_each(b.messages) j;
CREATE TEMP VIEW private_fts_source AS
SELECT h.seq AS id, CASE WHEN h.scope=0 THEN hex(h.assistant)
       ELSE 'w'||hex(h.assistant)||' t'||coalesce((SELECT thread FROM ch_work WHERE run=h.run),h.run) END AS scope,
       history_terms(h.question) || ' z ' || history_terms(h.answer) || ' z ' ||
       coalesce((SELECT group_concat(history_terms(i.fragment) || ' z ' || history_terms(i.content),' z ')
                 FROM chat_inputs i WHERE i.run=h.run AND i.content IS NOT NULL),'') ||
       CASE WHEN h.answer IS NULL THEN '' ELSE coalesce((
          SELECT group_concat(' z ' || history_terms(s.content),'') FROM private_trace s WHERE s.run=h.run),'') END AS body
FROM chat_journal h WHERE h.scope=0
    OR EXISTS(SELECT 1 FROM ch_work w WHERE w.run=h.run)
    OR EXISTS(SELECT 1 FROM ch_handoffs d WHERE d.worker=h.run);

CREATE TEMP TRIGGER index_work AFTER INSERT ON main.ch_work BEGIN
    INSERT OR REPLACE INTO private_fts(rowid,scope,body)
        SELECT * FROM private_fts_source WHERE id=(SELECT seq FROM messages WHERE run=NEW.run AND reply=0);
    UPDATE search_progress SET revision=revision+1 WHERE journal='private_fts';
END;
CREATE TEMP TRIGGER index_commission AFTER UPDATE OF worker ON main.ch_handoffs WHEN NEW.worker IS NOT NULL BEGIN
    INSERT OR REPLACE INTO private_fts(rowid,scope,body)
        SELECT * FROM private_fts_source WHERE id=(SELECT seq FROM messages WHERE run=NEW.worker AND reply=0);
    UPDATE search_progress SET revision=revision+1 WHERE journal='private_fts';
END;
CREATE TEMP TRIGGER index_work_result AFTER UPDATE OF answer ON main.ch_runs BEGIN
    INSERT OR REPLACE INTO private_fts(rowid,scope,body)
        SELECT * FROM private_fts_source WHERE id=(SELECT seq FROM messages WHERE run=NEW.run AND reply=0);
    UPDATE search_progress SET revision=revision+1 WHERE journal='private_fts';
END;

CREATE TEMP TRIGGER index_question AFTER INSERT ON main.messages WHEN NEW.reply=0 BEGIN
    INSERT INTO private_order SELECT assistant,seq FROM chat_history WHERE seq=NEW.seq;
    INSERT INTO private_fts(rowid,scope,body) SELECT * FROM private_fts_source WHERE id=NEW.seq;
    UPDATE search_progress SET revision=revision+1 WHERE journal='private_fts';
END;
CREATE TEMP TRIGGER replace_question AFTER UPDATE OF run,content ON main.messages WHEN NEW.reply=0 BEGIN
    DELETE FROM private_order WHERE owner=OLD.assistant AND position=OLD.seq;
    INSERT INTO private_order SELECT assistant,seq FROM chat_history WHERE seq=NEW.seq;
    DELETE FROM private_fts WHERE rowid=OLD.seq;
    INSERT INTO private_fts(rowid,scope,body) SELECT * FROM private_fts_source WHERE id=NEW.seq;
    UPDATE search_progress SET revision=revision+1 WHERE journal='private_fts';
END;
CREATE TEMP TRIGGER forget_question AFTER DELETE ON main.messages WHEN OLD.reply=0 BEGIN
    DELETE FROM private_order WHERE owner=OLD.assistant AND position=OLD.seq;
    DELETE FROM private_fts WHERE rowid=OLD.seq;
    UPDATE search_progress SET revision=revision+1 WHERE journal='private_fts';
END;
CREATE TEMP TRIGGER index_answer AFTER INSERT ON main.chat_answers BEGIN
    INSERT OR REPLACE INTO private_fts(rowid,scope,body)
        SELECT * FROM private_fts_source WHERE id=(SELECT seq FROM messages WHERE run=NEW.run AND reply=0);
    UPDATE search_progress SET revision=revision+1 WHERE journal='private_fts';
END;
CREATE TEMP TRIGGER reduce_trace AFTER UPDATE OF messages ON main.chat_batches BEGIN
    INSERT OR REPLACE INTO private_fts(rowid,scope,body)
        SELECT * FROM private_fts_source WHERE id=(SELECT seq FROM messages WHERE run=NEW.run AND reply=0);
    UPDATE search_progress SET revision=revision+1 WHERE journal='private_fts';
END;
CREATE TEMP TRIGGER index_addition AFTER INSERT ON main.chat_inputs WHEN NEW.content IS NOT NULL BEGIN
    INSERT OR REPLACE INTO private_fts(rowid,scope,body)
        SELECT * FROM private_fts_source WHERE id=(SELECT seq FROM messages WHERE run=NEW.run AND reply=0);
    UPDATE search_progress SET revision=revision+1 WHERE journal='private_fts';
END;
CREATE TEMP TRIGGER move_addition AFTER UPDATE OF run ON main.chat_inputs WHEN NEW.content IS NOT NULL BEGIN
    INSERT OR REPLACE INTO private_fts(rowid,scope,body)
        SELECT * FROM private_fts_source WHERE id=(SELECT seq FROM messages WHERE run=NEW.run AND reply=0);
    UPDATE search_progress SET revision=revision+1 WHERE journal='private_fts';
END;

CREATE TEMP VIEW group_fts_source AS
SELECT id, hex(room) AS scope, history_terms(body) AS body FROM ch_posts WHERE profile=0;
CREATE TEMP TRIGGER index_public_post AFTER INSERT ON main.ch_posts WHEN NEW.profile=0 BEGIN
    INSERT INTO group_fts(rowid,scope,body) SELECT * FROM group_fts_source WHERE id=NEW.id;
    UPDATE search_progress SET revision=revision+1 WHERE journal='group_fts';
END;
CREATE TEMP TRIGGER forget_public_post AFTER DELETE ON main.ch_posts WHEN OLD.profile=0 BEGIN
    DELETE FROM group_fts WHERE rowid=OLD.id;
    UPDATE search_progress SET revision=revision+1 WHERE journal='group_fts';
END;
