CREATE TABLE telegram_outbox (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  id TEXT NOT NULL UNIQUE,
  bot_id TEXT NOT NULL,
  chat_id TEXT NOT NULL,
  thread_id INTEGER NOT NULL,
  kind TEXT NOT NULL,
  payload_json TEXT,
  attachment BLOB,
  state TEXT NOT NULL DEFAULT 'queued' CHECK (state IN ('queued', 'sending', 'sent', 'failed', 'unknown')),
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL,
  message_ids_json TEXT,
  error_type TEXT
);

CREATE INDEX telegram_outbox_ready_idx
  ON telegram_outbox(bot_id, state, seq);
CREATE INDEX telegram_outbox_destination_idx
  ON telegram_outbox(bot_id, chat_id, thread_id, seq)
  WHERE state IN ('queued', 'sending');
