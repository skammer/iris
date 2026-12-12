CREATE INDEX IF NOT EXISTS idx_agent_events_type_id
ON agent_events(event_type, id DESC);
