-- Keep original sessions and all message identifiers untouched. Only an exact
-- bot/update join can associate a formerly reset session with a Telegram lane.
CREATE TABLE conversation_sessions (
  session_id TEXT PRIMARY KEY REFERENCES sessions(id) ON DELETE CASCADE,
  route TEXT NOT NULL,
  origin TEXT NOT NULL
);
CREATE INDEX conversation_route ON conversation_sessions(route);

INSERT INTO conversation_sessions(session_id,route,origin)
SELECT session_id,min(external_chat_id),'mapping' FROM channel_session_mappings
WHERE source='telegram' GROUP BY session_id HAVING count(*)=1;

WITH evidence AS (
  SELECT r.session_id, 'bot:' || substr(i.source,10) || ':' || i.partition_key AS route
  FROM channel_inbox i JOIN chat_requests r ON r.request_id=i.source || ':' || i.update_id
  WHERE i.source GLOB 'telegram:[0-9]*' AND i.partition_key IS NOT NULL
    AND i.partition_key NOT LIKE '!%'
)
INSERT OR IGNORE INTO conversation_sessions(session_id,route,origin)
SELECT session_id,min(route),'inbox' FROM evidence
GROUP BY session_id HAVING count(DISTINCT route)=1;

CREATE TRIGGER conversation_new AFTER INSERT ON channel_session_mappings
WHEN NEW.source='telegram'
BEGIN
  INSERT OR IGNORE INTO conversation_sessions VALUES(NEW.session_id,NEW.external_chat_id,'mapping');
END;

CREATE TRIGGER conversation_rotate AFTER UPDATE ON channel_session_mappings
WHEN NEW.source='telegram' AND (OLD.session_id<>NEW.session_id OR OLD.external_chat_id<>NEW.external_chat_id)
BEGIN
  INSERT INTO conversation_sessions VALUES(NEW.session_id,NEW.external_chat_id,'mapping')
  ON CONFLICT(session_id) DO UPDATE SET route=excluded.route,origin='mapping';
END;

-- Project only confirmed deliveries. Unknown and suppressed sends stay out.
CREATE TABLE conversation_reports (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  run_id TEXT NOT NULL UNIQUE,
  route TEXT NOT NULL,
  content TEXT NOT NULL,
  delivered_at TEXT NOT NULL
);
CREATE INDEX conversation_report_route ON conversation_reports(route,delivered_at);

CREATE TRIGGER conversation_delivery AFTER UPDATE OF notification_status ON cron_runs
WHEN NEW.notification_status='succeeded' AND json_extract(NEW.notification_json,'$.route') IS NOT NULL
BEGIN
  INSERT OR IGNORE INTO conversation_reports(run_id,route,content,delivered_at)
  VALUES(NEW.id,json_extract(NEW.notification_json,'$.route'),json_extract(NEW.notification_json,'$.content'),strftime('%Y-%m-%dT%H:%M:%f000000Z','now'));
END;
