CREATE TABLE approval_waits (
  approval_id TEXT PRIMARY KEY REFERENCES tool_approvals(id) ON DELETE CASCADE,
  session_id TEXT NOT NULL,
  request_id TEXT NOT NULL,
  step INTEGER NOT NULL,
  call_id TEXT NOT NULL,
  effect_hash TEXT NOT NULL,
  raw_input_json TEXT NOT NULL,
  scope_json TEXT NOT NULL,
  leaf_entry_id TEXT,
  phase TEXT NOT NULL DEFAULT 'waiting' CHECK (phase IN ('waiting', 'claimed', 'succeeded', 'failed', 'unknown')),
  claim_token TEXT,
  owner_pid INTEGER,
  owner_started_at TEXT,
  created_at TEXT NOT NULL,
  claimed_at TEXT,
  settled_at TEXT,
  output_ref TEXT,
  error_type TEXT,
  UNIQUE (session_id, request_id, step, call_id)
);

CREATE INDEX idx_approval_wait_checkpoint
ON approval_waits(session_id, request_id)
WHERE phase = 'waiting' AND leaf_entry_id IS NULL;
