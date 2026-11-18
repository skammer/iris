CREATE TABLE user_answer_waits (
  id TEXT PRIMARY KEY,
  session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
  request_id TEXT NOT NULL UNIQUE REFERENCES chat_requests(request_id) ON DELETE CASCADE,
  step INTEGER NOT NULL,
  call_id TEXT NOT NULL,
  scope_json TEXT NOT NULL,
  question TEXT NOT NULL,
  choices_json TEXT NOT NULL,
  created_at TEXT NOT NULL,
  expires_at TEXT NOT NULL,
  phase TEXT NOT NULL DEFAULT 'waiting' CHECK (phase IN ('waiting', 'answered', 'cancelled')),
  answer_hash TEXT,
  continuation_request_id TEXT UNIQUE REFERENCES chat_requests(request_id),
  decided_at TEXT,
  delivery_started_at TEXT,
  continuation_delivery_started_at TEXT
);

CREATE INDEX idx_user_answer_waits_session ON user_answer_waits(session_id, phase);
