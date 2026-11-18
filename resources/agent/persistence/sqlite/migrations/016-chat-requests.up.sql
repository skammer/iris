CREATE TABLE chat_requests (
  request_id TEXT PRIMARY KEY,
  session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
  input_hash TEXT NOT NULL,
  phase TEXT NOT NULL CHECK (phase IN ('admitted', 'active', 'completed', 'failed', 'cancelled', 'interrupted', 'unknown')),
  owner_id TEXT NOT NULL,
  owner_pid INTEGER NOT NULL,
  owner_started_at TEXT,
  attempt_id TEXT,
  branch_leaf_id TEXT,
  result_json TEXT,
  error TEXT,
  created_at TEXT NOT NULL,
  started_at TEXT,
  settled_at TEXT
);

CREATE INDEX idx_chat_requests_unsettled ON chat_requests(owner_id, phase)
WHERE phase IN ('admitted', 'active');

CREATE INDEX idx_chat_requests_session_pending ON chat_requests(session_id, created_at)
WHERE phase IN ('admitted', 'active');

CREATE UNIQUE INDEX idx_chat_requests_session_owner ON chat_requests(session_id)
WHERE phase = 'active';
