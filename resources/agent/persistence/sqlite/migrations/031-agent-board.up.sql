CREATE TABLE board_members (
  root TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
  handle TEXT NOT NULL,
  sid TEXT NOT NULL UNIQUE REFERENCES sessions(id) ON DELETE CASCADE,
  route TEXT,
  cursor INTEGER NOT NULL DEFAULT 0,
  waiting TEXT,
  deadline INTEGER,
  stopped INTEGER NOT NULL DEFAULT 0,
  turns INTEGER NOT NULL DEFAULT 0,
  tokens INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY(root,handle)
);
CREATE TABLE board_tasks (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  root TEXT NOT NULL, owner TEXT NOT NULL, task TEXT NOT NULL,
  state TEXT NOT NULL, result TEXT,
  FOREIGN KEY(root,owner) REFERENCES board_members(root,handle) ON DELETE CASCADE
);
CREATE INDEX board_ready ON board_tasks(root,owner,state);
CREATE TABLE board_needs (
  task INTEGER REFERENCES board_tasks(id) ON DELETE CASCADE,
  needs INTEGER REFERENCES board_tasks(id) ON DELETE CASCADE,
  PRIMARY KEY(task,needs)
);
CREATE TABLE board_posts (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  root TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
  sender TEXT NOT NULL, recipient TEXT NOT NULL, kind TEXT NOT NULL,
  thread INTEGER, body TEXT NOT NULL, created TEXT NOT NULL
);
CREATE INDEX board_inbox ON board_posts(root,recipient,id);
CREATE TABLE board_jobs (
  sid TEXT PRIMARY KEY REFERENCES board_members(sid) ON DELETE CASCADE,
  request TEXT UNIQUE NOT NULL, task INTEGER REFERENCES board_tasks(id) ON DELETE CASCADE,
  prompt TEXT NOT NULL, until_ms INTEGER NOT NULL
);
CREATE TABLE board_calls (
  root TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
  call_key TEXT NOT NULL, response TEXT NOT NULL, PRIMARY KEY(root,call_key)
);
