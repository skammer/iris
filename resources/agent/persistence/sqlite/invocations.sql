-- :name append-invocation :? :1
insert into chat_invocation_contracts
  (request_id, attempt_id, step, phase, contract_version, contract_json, recorded_at)
select request_id, attempt_id, :step, :phase, :contract_version, :contract_json, :recorded_at
from chat_requests
where request_id = :request_id and session_id = :session_id and attempt_id = :attempt_id and phase = 'active'
returning *

-- :name list-invocations :? :*
select invocation.*
from chat_invocation_contracts invocation
join chat_requests request on request.request_id = invocation.request_id
where request.session_id = :session_id and invocation.request_id = :request_id and invocation.id > :after
order by invocation.id asc limit :limit

-- :name list-wait-phases :? :*
select wait.approval_id, wait.step, wait.phase, wait.owner_pid, wait.owner_started_at,
       wait.error_type, wait.created_at, wait.claimed_at, wait.settled_at, approval.status as decision
from approval_waits wait
join tool_approvals approval on approval.id = wait.approval_id
where wait.session_id = :session_id and wait.request_id = :request_id
order by wait.step, wait.created_at, wait.approval_id
limit 101
