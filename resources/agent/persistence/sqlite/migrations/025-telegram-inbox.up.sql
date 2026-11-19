ALTER TABLE channel_inbox ADD COLUMN partition_key TEXT;
ALTER TABLE channel_inbox ADD COLUMN album_id TEXT;
ALTER TABLE channel_inbox ADD COLUMN batch_id INTEGER;

CREATE INDEX idx_channel_inbox_pending_lane
ON channel_inbox (source, partition_key, update_id)
WHERE status = 'received' AND partition_key IS NOT NULL;

CREATE INDEX idx_channel_inbox_pending_album
ON channel_inbox (source, partition_key, album_id, batch_id)
WHERE status = 'received' AND album_id IS NOT NULL;

CREATE TABLE telegram_message_topics (
  bot_id TEXT NOT NULL,
  chat_id INTEGER NOT NULL,
  message_id INTEGER NOT NULL,
  thread_id INTEGER NOT NULL,
  seen_at INTEGER NOT NULL,
  PRIMARY KEY (bot_id, chat_id, message_id)
);

CREATE INDEX idx_telegram_message_topics_seen ON telegram_message_topics (seen_at);
CREATE INDEX idx_telegram_reactions_date ON telegram_reactions (happened_at);
