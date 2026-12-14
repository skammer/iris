CREATE TABLE IF NOT EXISTS culture_events (
 url TEXT PRIMARY KEY, city TEXT NOT NULL, title TEXT NOT NULL, venue TEXT,
 starts INTEGER NOT NULL, ends INTEGER, price TEXT, description TEXT,
 checked_at INTEGER NOT NULL, signature TEXT NOT NULL, source TEXT NOT NULL,
 cancelled INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS culture_dates ON culture_events(city,starts);
CREATE TABLE IF NOT EXISTS culture_sources(url TEXT PRIMARY KEY, city TEXT, checked_at INTEGER, error TEXT);
CREATE TABLE IF NOT EXISTS culture_feedback(url TEXT PRIMARY KEY, feedback TEXT, recorded_at INTEGER);
CREATE TABLE IF NOT EXISTS culture_sent(url TEXT, signature TEXT, sent_at INTEGER, PRIMARY KEY(url,signature));
CREATE TABLE IF NOT EXISTS culture_calendar(city TEXT PRIMARY KEY, upcoming INTEGER, next_start INTEGER);
CREATE TABLE IF NOT EXISTS goals(id TEXT PRIMARY KEY, source TEXT, objective TEXT, done_when TEXT,
 job_id TEXT, budget TEXT, status TEXT, next_step TEXT, updated_at INTEGER);

-- Accept the source's local time verbatim with explicit offset, never model arithmetic on epoch values.
CREATE VIEW IF NOT EXISTS culture_intake AS
SELECT url,city,title,venue,datetime(starts,'unixepoch')||'Z' AS start_iso,
       datetime(ends,'unixepoch')||'Z' AS end_iso,price,description,source,cancelled
FROM culture_events;
CREATE TRIGGER IF NOT EXISTS culture_intake_insert INSTEAD OF INSERT ON culture_intake
BEGIN
  SELECT CASE WHEN NEW.url NOT LIKE 'https://%' OR NEW.source NOT LIKE 'https://%'
    OR unixepoch(NEW.start_iso) IS NULL
    OR (NEW.start_iso NOT GLOB '*[+-][0-9][0-9]:[0-9][0-9]' AND NEW.start_iso NOT LIKE '%Z')
    OR (NEW.end_iso IS NOT NULL AND
       (unixepoch(NEW.end_iso) IS NULL OR unixepoch(NEW.end_iso)<unixepoch(NEW.start_iso)
        OR (NEW.end_iso NOT GLOB '*[+-][0-9][0-9]:[0-9][0-9]' AND NEW.end_iso NOT LIKE '%Z')))
    THEN RAISE(ABORT,'Require canonical HTTPS URLs and valid ISO timestamps with offset') END;
  INSERT INTO culture_events(url,city,title,venue,starts,ends,price,description,checked_at,signature,source,cancelled)
  VALUES(NEW.url,NEW.city,NEW.title,NEW.venue,unixepoch(NEW.start_iso),unixepoch(NEW.end_iso),NEW.price,
         NEW.description,unixepoch(),json_array(NEW.title,NEW.venue,unixepoch(NEW.start_iso),unixepoch(NEW.end_iso),
         NEW.price,coalesce(NEW.cancelled,0)),NEW.source,coalesce(NEW.cancelled,0))
  ON CONFLICT(url) DO UPDATE SET city=excluded.city,title=excluded.title,venue=excluded.venue,
    starts=excluded.starts,ends=excluded.ends,price=excluded.price,description=excluded.description,
    checked_at=excluded.checked_at,signature=excluded.signature,source=excluded.source,cancelled=excluded.cancelled;
END;
