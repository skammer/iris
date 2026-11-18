CREATE TABLE tool_effects (
  session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
  request_id TEXT NOT NULL,
  attempt_id TEXT,
  step INTEGER NOT NULL CHECK (step >= 0),
  call_id TEXT NOT NULL,
  tool_name TEXT NOT NULL,
  input_hash TEXT NOT NULL,
  replay TEXT NOT NULL CHECK (replay IN ('read', 'unsafe')),
  phase TEXT NOT NULL CHECK (phase IN ('intent', 'succeeded', 'failed', 'unknown')),
  output_ref TEXT,
  error_type TEXT,
  started_at TEXT NOT NULL,
  settled_at TEXT,
  PRIMARY KEY (session_id, request_id, step, call_id)
);
