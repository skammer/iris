ALTER TABLE user_answer_waits ADD COLUMN leaf_entry_id TEXT REFERENCES session_entries(id) ON DELETE SET NULL;

UPDATE user_answer_waits
SET leaf_entry_id = (
  SELECT e.id FROM session_entries e
  WHERE e.session_id = user_answer_waits.session_id
    AND e.type = 'message'
    AND json_extract(e.payload_json, '$.metadata."request-id"') = user_answer_waits.request_id
    AND json_extract(e.payload_json, '$.metadata."user-answer-wait-id"') = user_answer_waits.id
    AND json_extract(e.payload_json, '$.metadata."request-terminal"') = 'user-answer-required'
  ORDER BY e.created_at, e.rowid LIMIT 1
);

CREATE UNIQUE INDEX idx_user_answer_waits_checkpoint ON user_answer_waits(leaf_entry_id)
WHERE leaf_entry_id IS NOT NULL;
