CREATE TABLE telegram_reactions (
  bot_id TEXT NOT NULL,
  update_id INTEGER NOT NULL,
  chat_id INTEGER NOT NULL,
  message_id INTEGER NOT NULL,
  happened_at INTEGER NOT NULL,
  details_json TEXT NOT NULL,
  PRIMARY KEY (bot_id, update_id)
);

CREATE INDEX idx_telegram_reactions_chat
ON telegram_reactions (bot_id, chat_id, happened_at DESC, update_id DESC);

CREATE INDEX idx_telegram_reactions_message
ON telegram_reactions (bot_id, chat_id, message_id, happened_at DESC, update_id DESC);
