ALTER TABLE approval_waits ADD COLUMN result_json TEXT;
ALTER TABLE approval_waits ADD COLUMN card_message_id INTEGER;
ALTER TABLE telegram_outbox ADD COLUMN retry_at INTEGER;
ALTER TABLE telegram_outbox ADD COLUMN progress_json TEXT;

-- Only an unambiguous original bot may inherit a pre-upgrade conversation.
WITH owners AS (
  SELECT session_id, min(substr(request_id, 10, instr(substr(request_id, 10), ':') - 1)) AS bot_id
  FROM chat_requests
  WHERE request_id GLOB 'telegram:[0-9]*:*'
  GROUP BY session_id
  HAVING count(DISTINCT substr(request_id, 10, instr(substr(request_id, 10), ':') - 1)) = 1
)
UPDATE channel_session_mappings AS m
SET external_chat_id = 'bot:' || owners.bot_id || ':' || m.external_chat_id
FROM owners
WHERE m.source = 'telegram' AND m.session_id = owners.session_id
  AND m.external_chat_id NOT LIKE 'bot:%';

-- Close abandoned actions in the same transaction that changes the mapping.
CREATE TRIGGER telegram_close_previous_session
AFTER UPDATE OF session_id ON channel_session_mappings
WHEN OLD.source = 'telegram' AND OLD.session_id <> NEW.session_id
BEGIN
  UPDATE tool_approvals SET status='denied', actor='system', decision_reason='Session reset',
    decided_at=NEW.updated_at
  WHERE status='pending' AND id IN (
    SELECT approval_id FROM approval_waits WHERE session_id=OLD.session_id AND phase='waiting'
  );
  UPDATE approval_waits SET phase='failed', error_type='session-reset', settled_at=NEW.updated_at
  WHERE session_id=OLD.session_id AND phase='waiting';
  UPDATE user_answer_waits SET phase='cancelled', decided_at=NEW.updated_at
  WHERE session_id=OLD.session_id AND phase='waiting';
END;
