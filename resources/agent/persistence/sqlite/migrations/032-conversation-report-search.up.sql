-- Mirror messages_fts. Each external-content table must own its rowids.
CREATE VIRTUAL TABLE conversation_reports_fts
USING fts5(content, content='conversation_reports', content_rowid='seq');

INSERT INTO conversation_reports_fts(conversation_reports_fts) VALUES('rebuild');

CREATE TRIGGER conversation_reports_fts_ai AFTER INSERT ON conversation_reports BEGIN
  INSERT INTO conversation_reports_fts(rowid,content) VALUES(new.seq,new.content);
END;

CREATE TRIGGER conversation_reports_fts_ad AFTER DELETE ON conversation_reports BEGIN
  INSERT INTO conversation_reports_fts(conversation_reports_fts,rowid,content)
  VALUES('delete',old.seq,old.content);
END;

CREATE TRIGGER conversation_reports_fts_au AFTER UPDATE ON conversation_reports BEGIN
  INSERT INTO conversation_reports_fts(conversation_reports_fts,rowid,content)
  VALUES('delete',old.seq,old.content);
  INSERT INTO conversation_reports_fts(rowid,content) VALUES(new.seq,new.content);
END;
