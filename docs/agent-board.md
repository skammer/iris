# Research agents

An unrestricted web chat or a private Telegram chat can start a research team.
When an Iris workspace owner is configured, Telegram delegation is limited to
that owner's direct chat outside topics. Set `:chat {:board? false}` to disable
the new tools and suspend dispatch. The server runs the dispatcher. It shares
the local Iris database and does not connect to other Iris installations.

Try asking Iris to have one agent collect evidence, another check it independently,
and a third compare their findings. Ask it to wait for the results. Open **Agents**
in the chat or use **/agents** in Telegram for status. **Stop chat and agents**
and **/stop** cancel outstanding work. **/reset** cancels the old Telegram team.

## Tool contract

- `spawn_agent` creates a named peer and its first task, returning a session
  and a task ID. The handle is unique within this parent session.
- `task` lists tasks, cancels by ID or assigns another task to an existing
  agent. Both creation tools accept `needs`, a list of earlier task IDs.
  All must finish successfully. A failed or cancelled dependency fails its
  dependants. Use `stop_agent` to retire a peer.
- `send_message` targets @parent, @root, @name or @all. Addressing controls
  delivery. Anyone on the same board can read shared posts with `read_thread`
  using a task ID and optional post cursor. Avoid posting secrets.
- `inbox` reads and acknowledges a page. `list_agents` shows peers and tasks.
  Questions wake idle peers. Answers, questions, blockages and results resume
  waiting participants. Information, progress and broadcasts stay quiet.
- Call `wait_for` alone. It ends the current turn, frees the worker, and resumes
  on unread events or timeout (1–3600 seconds, default 600). A result that
  arrived before the wait counts. The parent must wait to get an automatic
  follow-up. Otherwise the result remains available in the inbox.
- Children report final text automatically. A resumed parent can use the team
  and research tools. Only the parent's final response goes to the originating
  chat. Telegram rechecks the bot, access and session before delivery.

## Limits and recovery

Research turns use the configured provider and can use web search, extraction,
tool result retrieval and team communication. Only the parent can manage peers.
There are at most eight named peers and 24 pending tasks per parent session.
Each wake has 12 model steps and a 15-minute lease. Stop admitting child work
after 48 background turns or 500,000 reported tokens per team. Token accounting
runs on settlement, so concurrent jobs can overshoot and missing usage is not
counted. Start a fresh session for a fresh team.

SQLite migration 31 stores membership, posts, task dependencies, call receipts
and pending jobs. Dispatch uses the ordinary per-session queue. The request ID
fences late writes. Startup reconciles the previous process's requests. A job
that never started can resume with its original ID, a settled result can be
collected again without duplicating its post, and an uncertain active attempt
fails instead of repeating its actions. Assign another task after reviewing
such failures. Retrying Telegram delivery uses the same outbox ID.
