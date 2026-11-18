-- :name create-tool-approval :! :n
insert into tool_approvals (id, tool_name, status, input_json, input_hash, requested_permissions_json, requested_by, reason, actor, decision_reason, expires_at, created_at, decided_at)
values (:id, :tool_name, 'pending', :input_json, :input_hash, :requested_permissions_json, :requested_by, :reason, null, null, :expires_at, :created_at, null)

-- :name get-tool-approval :? :1
select a.*, w.phase as wait_phase, w.owner_pid as wait_owner_pid, w.owner_started_at as wait_owner_started_at,
       w.session_id as wait_session_id, w.request_id as wait_request_id,
       w.call_id as wait_call_id, w.leaf_entry_id as wait_leaf_entry_id, w.output_ref as wait_output_ref
from tool_approvals a left join approval_waits w on w.approval_id = a.id
where a.id = :id

-- :name list-tool-approvals :? :*
select a.*, w.phase as wait_phase, w.owner_pid as wait_owner_pid, w.owner_started_at as wait_owner_started_at,
       w.session_id as wait_session_id, w.request_id as wait_request_id,
       w.call_id as wait_call_id, w.leaf_entry_id as wait_leaf_entry_id, w.output_ref as wait_output_ref
from tool_approvals a left join approval_waits w on w.approval_id = a.id
where (:status is null or a.status = :status)
order by a.created_at desc
limit :limit

-- :name decide-tool-approval :! :n
update tool_approvals
set status = :status,
    actor = :actor,
    decision_reason = :decision_reason,
    decided_at = :decided_at
where id = :id
  and status = 'pending'

-- :name count-tool-approvals :? :1
select count(*) as n
from tool_approvals
