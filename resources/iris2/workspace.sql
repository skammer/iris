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
