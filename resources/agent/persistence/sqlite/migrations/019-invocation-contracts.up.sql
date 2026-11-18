CREATE TABLE chat_invocation_contracts (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  request_id TEXT NOT NULL REFERENCES chat_requests(request_id) ON DELETE CASCADE,
  attempt_id TEXT NOT NULL,
  step INTEGER NOT NULL CHECK (step >= 0),
  phase TEXT NOT NULL,
  contract_version INTEGER NOT NULL,
  contract_json TEXT NOT NULL,
  recorded_at TEXT NOT NULL
);

CREATE INDEX idx_chat_invocation_contracts_request
ON chat_invocation_contracts(request_id, id);
