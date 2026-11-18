CREATE TABLE chat_workflows (
  id TEXT PRIMARY KEY,
  kind TEXT NOT NULL CHECK (kind IN ('magi', 'subagent')),
  session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
  request_id TEXT NOT NULL REFERENCES chat_requests(request_id) ON DELETE CASCADE,
  leaf_entry_id TEXT,
  step INTEGER NOT NULL,
  call_id TEXT NOT NULL,
  input_edn TEXT NOT NULL,
  scope_edn TEXT NOT NULL,
  child_session_id TEXT,
  created_at TEXT NOT NULL,
  UNIQUE (session_id, request_id, step, call_id)
);

CREATE TABLE chat_workflow_phases (
  workflow_id TEXT NOT NULL REFERENCES chat_workflows(id) ON DELETE CASCADE,
  phase TEXT NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('running', 'completed', 'cancelled')),
  claim_token TEXT NOT NULL,
  owner_pid INTEGER NOT NULL,
  owner_started_at TEXT,
  result_edn TEXT,
  claimed_at TEXT NOT NULL,
  settled_at TEXT,
  PRIMARY KEY (workflow_id, phase)
);
