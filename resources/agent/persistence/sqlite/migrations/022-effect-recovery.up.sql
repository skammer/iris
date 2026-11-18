CREATE TABLE tool_effect_recovery (
  effect_key TEXT PRIMARY KEY,
  session_id TEXT NOT NULL,
  request_id TEXT NOT NULL,
  step INTEGER NOT NULL,
  call_id TEXT NOT NULL,
  strategy TEXT NOT NULL CHECK (strategy IN ('repeat-read', 'idempotent', 'resume')),
  contract TEXT NOT NULL,
  input_json TEXT NOT NULL,
  scope_json TEXT NOT NULL,
  expires_at TEXT,
  resume_json TEXT,
  attempts INTEGER NOT NULL DEFAULT 0,
  claim_id TEXT,
  owner_pid INTEGER,
  owner_started_at TEXT,
  result_json TEXT,
  UNIQUE (session_id, request_id, step, call_id),
  FOREIGN KEY (session_id, request_id, step, call_id)
    REFERENCES tool_effects (session_id, request_id, step, call_id) ON DELETE CASCADE
);
