-- :name get-request :? :1
select * from chat_requests where request_id = :request_id

-- :name insert-request :! :n
insert into chat_requests (request_id, session_id, input_hash, phase, owner_id, owner_pid, owner_started_at, created_at)
values (:request_id, :session_id, :input_hash, 'admitted', :owner_id, :owner_pid, :owner_started_at, :now)
on conflict(request_id) do nothing

-- :name activate-request :! :n
update chat_requests
set phase = 'active', attempt_id = :attempt_id, branch_leaf_id = :branch_leaf_id, started_at = :now
where request_id = :request_id and owner_id = :owner_id and phase = 'admitted'
  and not exists (select 1 from chat_requests other
                  where other.session_id = chat_requests.session_id and other.phase = 'active')

-- :name session-pending :? :1
select 1 as pending from chat_requests where session_id = :session_id and phase in ('admitted', 'active') limit 1

-- :name settle-request :! :n
update chat_requests
set phase = :phase, result_json = :result_json, error = :error, settled_at = :now
where request_id = :request_id and owner_id = :owner_id and phase in ('admitted', 'active')

-- :name pending-owners :? :*
select distinct owner_id, owner_pid, owner_started_at from chat_requests where phase in ('admitted', 'active')

-- :name unsettled-requests :? :*
select * from chat_requests where owner_id = :owner_id and phase in ('admitted', 'active')

-- :name mark-effects-interrupted :! :n
update tool_effects
set phase = 'unknown', error_type = 'process-interrupted', settled_at = :now
where session_id = :session_id and request_id = :request_id and phase = 'intent'
  and (attempt_id = :attempt_id or attempt_id is null)

-- :name get-terminal-message :? :1
select content, metadata_json from messages
where session_id = :session_id and role = 'assistant'
  and json_valid(metadata_json)
  and json_extract(metadata_json, '$."request-id"') = :request_id
  and json_extract(metadata_json, '$."request-terminal"') is not null
order by id desc limit 1

-- :name interrupted-queued-messages :? :*
select id, metadata_json from messages
where session_id = :session_id and role = 'user' and json_valid(metadata_json)
  and json_extract(metadata_json, '$."request-id"') = :request_id
  and json_extract(metadata_json, '$.queued') = 1

-- :name project-terminal-tasks :! :n
update chat_tasks as task
set status = case req.phase
               when 'completed' then 'TASK_STATE_COMPLETED'
               when 'cancelled' then 'TASK_STATE_CANCELED'
               else 'TASK_STATE_FAILED'
             end,
    result_json = req.result_json,
    error = req.error,
    finished_at = req.settled_at,
    updated_at = req.settled_at
from chat_requests as req
where task.request_id = req.request_id and task.session_id = req.session_id and req.settled_at is not null
  and task.status in ('TASK_STATE_SUBMITTED', 'TASK_STATE_WORKING')
