# Iris Configuration

Iris has built-in defaults. User files should contain only intentional
overrides. Do not copy the full default map into every file.

## Locations and precedence

Configuration directory resolution:

1. `IRIS_CONFIG_DIR`
2. `$XDG_CONFIG_HOME/iris`
3. `~/.config/iris`

Merge order, lowest to highest precedence:

1. built-in `resources/config/default.edn`
2. global `~/.config/iris/config.edn` and its includes
3. optional global `iris2.edn` and its includes
4. project-local `./.iris/config.edn` and its includes
5. explicit `--config PATH` and its includes
6. supported environment variables

Maps deep-merge. Scalars, vectors, lists, and sets replace the earlier value.
Later include files override earlier includes; the including file overrides all
of them.

## Recommended layout

Keep the root small:

```clojure
{:iris/config-version 1
 :config/includes ["config/provider.edn"
                   "config/chat.edn"
                   "config/tools.edn"
                   "config/cron.edn"
                   "config/secrets.edn"]}
```

Each fragment should own a coherent area and include only overrides:

```clojure
;; config/chat.edn
{:chat {:max-steps 64}}
```

```clojure
;; config/cron.edn
{:cron {:timezone "UTC"
        :tool-profile :cron-observe}}
```

```clojure
;; config/tools.edn
{:tools {:shell {:roots ["/home/me"]
                 :working-dir "/home/me"}
         :profiles {:cron-observe
                    {:permissions [:filesystem-read :http-request]
                     :allowed-tools [:read :grep :find :ls :http]
                     :allowed-actions {:http [:get :head]}}}}}
```

EDN supports `;;` comments. Do not add synthetic `:doc` keys: unknown keys may
fail validation or accidentally become runtime data. `iris config set` rewrites
its target file and therefore does not preserve comments; keep durable
explanation here or beside manually maintained fragments.

## Providers and models

One provider is active globally. Cron and chat profiles may override it.

```clojure
{:llm {:active-provider :deepseek
       :providers
       {:deepseek {:type :openai-compatible
                   :api :responses
                   :base-url "https://api.example/v1"
                   :model "deepseek-v4-flash"
                   :api-key nil}}}}
```

Use `:api :responses` only for endpoints implementing `/responses`; otherwise
use `:chat-completions`. Keep API keys in an ignored, permission-restricted
`config/secrets.edn` or a supported environment variable. Never paste secrets
into chat, logs, prompts, or tool purposes.

Declare native input capabilities per model, for example:

```clojure
{:llm {:providers
       {:deepseek {:models
                   {"deepseek-v4-flash-vision-exp"
                    {:input-modalities #{:text :image}}}}}}}
```

OpenAI-compatible and OpenRouter models default to text input. Per-model
`:supports-vision`, `:supports-audio`, `:supports-video`, and `:supports-files`
flags also work and override the corresponding modality. Enable only inputs the
specific model and endpoint accept; image support does not imply PDF support.

Unsupported attachments become text references with a filename and local path
(or the original URL). Telegram's existing local copy is reused. Older inline
attachments are saved unchanged under the Iris data directory's `attachments/`
folder. Iris does not extract text, run OCR, or otherwise interpret these files;
the model chooses tools when it needs to read them. The original rich history is
preserved, and capabilities are checked separately for each fallback candidate.

## Tools, permissions, and profiles

These are different identifiers:

- tool name: callable operation, e.g. `cronjob`, `bash`, `read`;
- permission: capability granted to an entrypoint, e.g. `cron-read`,
  `cron-manage`, `shell-exec`;
- tool profile: allowlist used by a bounded runtime such as cron,
  e.g. `cron-observe` or `cron-automation`.

Do not add a tool name to `:tools :permissions`. To manage cron from chat, the
chat permission set needs both `:cron-read` and `:cron-manage`. A cron run's
profile independently controls tools available inside that run.

Approval authorizes one specific call within the active permission profile.
For direct API and UI calls Iris intersects the approved permissions with
`:tools :permissions :api` or `:ui` respectively. Grant `:shell-exec` explicitly
to the entrypoint if it needs to run approved shell commands. Parked chat calls
use the intersection of the original and current chat permissions. MAGI advises
the operator. A positive review still requires a human decision in Web UI
**Tools → Tool Approvals** or on the Telegram card. YOLO skips the prompt
while retaining permission checks, explicit denials and cron restrictions.

With an Iris workspace, protected calls still need confirmation under YOLO.
On a trusted isolated host, `:tools :workspace :owner-admin? true` together
with `:tools :yolo? true` exempts built-in bash, write, edit, system_reload and
prompt-only edits of local or owner-delivered cron jobs in the owner's direct
Telegram chat. Pass only action=update, id, revision, prompt and optional purpose.
A matching command grant stays bound to its unchanged scripts and arguments.
Changes to schedule, profile or recipient still require review. Off by default. Topics, workers,
cron and delegated calls stay restricted. The shell can use all service
account privileges, including network access, so this setting removes technical
enforcement of outbound approval for effects performed through shell commands.

Telegram message lookup requires `:memory-read`. It searches the current
conversation across recorded rotations, respecting topic, project and branch
boundaries. Delivered reports are included for the same route outside projects.
Migration 32 indexes existing reports and keeps them synchronized with FTS5.
In `message_search`, use `|` between alternative queries and spaces between
required terms. For example, `дайджест|digest|подборк новост` matches either
spelling or both stems together. Four or more characters match a word prefix.
The model can combine synonyms and translations in one call. The results share
one limit, with each matching message listed once.
Automatic retrieval from a full prompt can match any of its keywords. Add
`:message-read-all` to the chat profile only for trusted cross-session access.
Local document uploads require `:filesystem-read` and an allowed document root.

An allowlisted Telegram chat grants access to its members. Use only
`:allowlist :user-ids` if membership alone should grant no access.
By default only the initiating user can decide an approval. A non-empty
`:allowlist :approver-user-ids` replaces that default with an explicit reviewer
list. Reviewers still need access to the chat. The original sender must retain
access. Buttons apply only to their original bot, chat, topic, message and
active session. Manual reset and automatic rotation close outstanding cards.
After upgrading, old cards without a verified owner and message ID cannot
execute. Reissue those requests in the active conversation.

When a step needs several approvals, each button applies to one call. Iris
waits for the other calls to finish, be denied or expire before continuing.
It checks for expired cards every minute. A step with no executed tools, a
cancellation or an unknown outcome does not start another automatic turn.

A loop ends its automatic iterations when a step needs an answer or approval.
Responding to the card continues that step. Start a new loop to run further
iterations. Stopping a running command is cooperative. Already completed
external effects cannot be undone by `/stop`.

Telegram session keys include the bot ID, chat and topic. SQLite migration 29
keeps conversations whose recorded Telegram requests identify a single bot.
For older or mixed mappings, first verify ownership. Setting
`:channel-adapters :telegram :legacy-bot-id` to the numeric bot ID explicitly
assigns all remaining legacy mappings to that bot on startup. Remove this
setting after migration. Without it, ambiguous conversations stay archived.

Telegram file tools return a delivery ID and the current delivery state after
committing the send to SQLite. The sender preserves order within each chat or
topic and can send to other destinations while an upload is in flight.
`telegram_delivery_status` looks up a delivery in the current topic. A timed-out
or interrupted send is recorded as `unknown` when receipt by Telegram could not
be confirmed. Queued sends survive a restart. Before delivery, Iris rechecks
the original sender, chat and active session. A rate limit defers the remaining
parts of that delivery until Telegram's retry deadline.

Automatic Telegram session rotation is recorded as a system message in Web UI.
The next Telegram session receives up to 12 recent text messages from the
previous session in the same chat or topic, capped at 950 estimated tokens
and subject to the model's context budget. It receives the previous session ID
for targeted lookup with `message_search` and `message_get`. An explicit
`/reset` starts a fresh session.

Chat offers the Pi file tools that its permission profile allows. Use
`read` with line offsets, `edit` with unique text replacements, and `write`
for new files or full rewrites. Use `bash` for commands with an optional timeout
in seconds. `:tools :shell` configures the command policy and working directory.

```json
{"command":"git status --short","timeout":10,"purpose":"Inspect workspace changes"}
```

The old `fs_*` and `shell` names were removed. Update API calls and custom
cron allowlists to use the new names. Cron jobs that use command arguments
should submit the command as a Bash string.

### Chat context

Iris uses the model window by default, falling back to 8192 tokens for an
unknown window. An explicit `:chat :compaction :max-context-tokens` can set
a lower target. Existing `:budgets` section limits have no effect. Private
workspace briefings include the full eligible MEMORY.md, USER.md and NOW.md
files (regular files up to 128 KiB each).

Starting with the second model call in a turn, Iris appends one temporary
`[iris]` line to each request. The context estimate includes the line itself.
Remaining space accounts for the output reserve. For an unchanged model,
system prompt, tool definitions and message prefix, Iris uses the last main
request's reported prompt tokens plus estimated changes, including replacement
of the meter. Otherwise it estimates the whole prompt. Cached tokens still
occupy context. Cumulative usage and cost include summary calls, even discarded
ones, when reported by the provider. The line stays out of stored history.

Each agent, including a delegated worker, can call `context` with
`{"action":"meter"}` for its own breakdown. The tool has no session selector
or access to workspace files, memory or databases. Owner-only `workspace`
aliases remain available for older prompts.

For selective editing, call `context` with `{"action":"read"}`. It returns
a revision and up to 50 blocks with local refs, roles, tool names, pin flags
and estimated token counts. A call batch and all its results share a ref.
When `next_offset` is present, pass it as `offset` with the same `revision`
to read the next page. A new read without a revision starts a fresh snapshot.

Send the complete desired list for that snapshot in one call. For instance,
if block 4 holds the current request, keep it and block 1, replacing blocks
2 and 3 with a working note.

```json
{"action":"replace","revision":1,"blocks":[{"ref":1},{"note":"Build passed. Keep release on hold pending review."},{"ref":4}]}
```

Omitted blocks leave the working prompt for this run. Iris preserves the
instruction prefix and newer tool exchanges automatically. Keep every pinned
ref and only reorder within the gaps between pins. A note is assistant text.
Use each ref at most once and keep any result IDs you still need. Changing
an early block can invalidate the subsequent prompt cache.

Iris checks for new user input or a changed prefix before applying the edit.
On a stale snapshot, read again. A rejected request leaves the previous view
intact. After a successful edit, further summaries stay local to the run.
The next run loads the original history, including ordinary tool calls and
receipts. Chat → Context shows removed refs, note positions and the estimated
size change for those blocks. This excludes the cost of the editing calls.

The default 80% warning is diagnostic. To request earlier compaction,
call `context` with a checkpoint of your own.

```json
{"action":"compact","summary":"Keep the release on hold. Tests passed. Check the latest report in message 87 before deciding."}
```

Iris considers the checkpoint on the next step without calling another model.
Include constraints and unresolved work from earlier summaries. A request
can be a no-op if there is no safe boundary or the result would grow the
context. Omit `summary` to let Iris summarize automatically. The next meter
reports whether the request was applied or skipped and the estimated token
savings.

Automatic compaction at the window boundary aims to free a quarter of the
window. The summary request includes original visible text and tool arguments.
Its input budget follows the model window after framing and output, subject
to any explicit `:summarizer-input-cap` or `:max-summary-input-tokens`.
The default `:summary-max-tokens` is 4096, bounded by the model output limit
and a quarter of the window. If necessary, an omission marker separates the
opening and closing excerpts. A failed model call can fall back to a text extract.

Iris keeps the current user request and latest tool group. Cuts covering
completed steps inside the current turn and emergency text extracts are
temporary. Iris commits a conversational summary only after successful
generation on the same branch, before the assistant response is stored.
Only if the prompt still
overflows does Iris shorten older tool results and finally omit recalled notes.
Saved tool references and original history remain available. A provider
overflow can trigger a single tighter retry.

### Workspace tool bundles

Set `:tool-bundle` on a chat profile to select `:coding` (`read`, `bash`,
`edit`, `write`) or `:read-only` (`read`, `grep`, `find`, `ls`). The
profile still requires its normal filesystem and shell permissions. Set
`:workspace-root` to a directory under the configured tool roots. A session
can use `tool_result_read` to recover its own large results.

Set `:tool-discovery? true` to enable bounded discovery. Coding profiles can
name optional integrations in `:optional-tools`. Review and exploration
profiles expose their workspace bundle, configured MCP reads, and result recovery. Use
`:subagents? true` together with the `:agent-delegate` permission to enable
foreground delegation from a workspace profile. A child inherits the workspace,
uses its own transcript, and executes only the permissions delegated by its
parent and the host. MAGI file review uses the Read-only workspace tools.

Delegated shell commands and `bash` in an assigned workspace use an OS sandbox
with a clean environment, workspace writes, and network access denied. Darwin
uses `/usr/bin/sandbox-exec`. Linux uses `/usr/bin/bwrap` on x86-64 and arm64.
Bubblewrap preserves the assigned workspace's absolute path, mounts selected
system runtime directories read-only, and isolates processes, network, and IPC.
An additional seccomp filter blocks socket creation, including connections to
host Unix sockets inside the shared workspace. The assigned workspace contents
are shared with the host, including any existing hard links or nested mounts.

On Linux, install your distribution's supported Bubblewrap package and allow
the launcher to create unprivileged user namespaces under the Iris service
account. On Ubuntu with AppArmor namespace restrictions, the launcher needs a
profile that permits user namespaces. Missing backends return
`workspace-isolation-unavailable`. A kernel or policy refusal fails the launch
with the sandbox diagnostic. The filesystem tools remain available under
their own workspace checks.

### MCP servers

Enable Streamable HTTP servers under `:tools :mcp :servers`. Each tool is
registered as `server__tool`. Grant `:mcp-call` to the entrypoints that can
use these servers. Keep authorization headers in the protected config.

```clojure
{:tools {:mcp
         {:enabled true
          :servers [{:name "inventory"
                     :url "https://inventory.example/mcp"
                     :tool-policy
                     {"list_locations" {:operation :read
                                        :bundles #{:coding :read-only}
                                        :magi? true}
                      "add_item" {:operation :act :bundles #{:coding}}}}]}}}
```

The policy keys are remote tool names. A tool without an explicit read
policy requires approval. Review deployed integrations and declare their
read operations before upgrading. Bundle membership and MAGI evidence
are explicit per-tool grants. A delegated subagent also needs its parent's
permission and tool scope. Server annotations are informational.

The response limit defaults to 4 MiB and can be set via
`:max-response-bytes`. The deadline defaults to 30 seconds
(`:timeout-ms`) and the catalog refresh interval to 60 seconds
(`:catalog-ttl-ms`). Catalogs refresh in the background and on demand.
Session recovery prepares subsequent calls with a new session. A call
already sent upstream can have taken effect even after cancellation
or timeout. Iris reports the failure and keeps the recorded effect for
reconciliation. `/health` reports MCP server and catalog status.

### Tool result storage and recovery

Saved tool output uses these limits by default. Limits count stored result bytes,
including interrupted writes until reclaimed. A write that exceeds its quota
publishes no result ID. Shell receipts still show the captured preview and the
storage error.

```clojure
{:tools {:result-storage {:max-artifact-bytes 83886080
                          :max-session-bytes 536870912
                          :max-total-bytes 4294967296
                          :orphan-retention-days 30}}}
```

`iris artifacts prune` previews expired unreferenced files. Add `--apply` to
reclaim them. Session history, forks, compaction, effect receipts, and audit
records pin their referenced results. Older EDN results remain readable.

An authenticated API caller can inspect recorded effects with
`GET /v1/sessions/{session-id}/requests/{request-id}/effects` and recover an
eligible effect with `POST` to the same path plus `/{effect-key}/recover`.
Use the journal request ID. Recovery verifies the original arguments,
current tool policy, caller permissions, and the original authority. It
allows up to three claims for an uncertain effect. Repeated workspace reads
may observe newer workspace contents.

An HTTPS mutation can opt in through `:tools :http :replay-routes`. Each
route declares an exact `:method` and `:url`, a versioned `:contract`, and
the provider's guaranteed deduplication `:window-seconds`. Calls eligible for
this contract have no caller-supplied headers or query parameters. Iris sends
the original journal key in `Idempotency-Key`, and keyed calls terminate on a
redirect. Rotating the configured headers or contract invalidates recovery of
earlier calls. Keep the deduplication window within the provider guarantee.

### Explicit prompt templates

Use `/template review <task>` or `/template plan <task>` in chat. Iris expands
the template once for that request, keeps the user's original message in the
transcript, and records the template source revision in prompt diagnostics.

## Cron-specific configuration

Global cron defaults select scheduler behavior and the default model/profile:

```clojure
{:cron {:enabled true
        :poll-interval-seconds 15
        :max-concurrency 2
        :run-timeout-seconds 1800
        :misfire-grace-seconds 3600
        :timezone "UTC"
        :provider nil
        :model nil
        :tool-profile :cron-observe}}
```

A job prompt is always required. Mention `/skill-name` directly in the prompt;
skills add instructions but not permissions. Describe scripts in the prompt and
grant a profile containing `bash`. Every run gets a fresh persisted session.
Telegram notification targets are fixed in the job snapshot; `cron_notify`
cannot redirect them.

Full cron usage: `~/.config/iris/docs/cron-jobs.md` after deployment, or
`obsidian/guides/cron-jobs.md` in the repository.

## Web settings and agent inspection

Open `/settings` with the usual Iris login. The editor also requires
`IRIS_ADMIN_KEY`. If unset, opening Settings creates a random owner-only
`admin.key` in the global config directory. Unlock with its contents.
On a trusted browser, leave **Remember on this device until locked** checked.
Iris stores a random Settings token in local storage for this origin, with no
timeout. The token grants editor access, so uncheck this on shared devices.
The admin key itself stays out of local storage. **Lock** clears the token in
this browser and revokes it on the server. Clearing browser data alone only
removes the local copy. To revoke all devices, remove the owner-only token
markers under `.settings-sessions/` in the global config directory. Changing
the admin key also makes tokens issued for the previous key invalid.

The file list covers the loaded EDN chain, global and project Markdown,
and configured workspace prompts and memory. The global config form shows
inherited values. Editing one creates an override in that file. Later files
and environment variables can still override it. Effective config and Owner
prompt preview the files on disk. Reload separately to apply runtime changes.

EDN is normalized on save, including removal of comments. Include paths and
masked credentials must be edited outside the web editor. Markdown is shown
verbatim to the administrator. Changes are checked against the loaded revision,
backed up under `.changes` in the global directory and replaced atomically.
History restores a draft for review. Keep backups private, since they include
the original file contents.

In Chat, open Team to start a discussion from the current parent. Questions
wake idle agents. Informational posts are quiet. Retry creates a new task.
Activity merges recent messages and model calls across the team. Context
shows calls for the selected session. Composition estimates and streamed
time to first content are available for newly recorded calls only.

Default board limits can be overridden independently under `:chat`:

```clojure
{:chat {:board? true
        :agents {:max-agents 8
                 :max-pending 24
                 :max-steps 12
                 :max-turns 48
                 :max-tokens 500000
                 :lease-seconds 900
                 :wait-seconds 600}}}
```

Optional `:provider` (configured keyword) and `:model` (string) inside
`:agents` change the child worker selection. The parent keeps its own model.
Turns and tokens are shared across the team. Child agents cannot spawn.

## Commands and reloads

```bash
iris config init
iris config validate
iris config set chat.max-steps 64
iris config set llm.active-provider :deepseek
iris config set llm.providers.deepseek.api :responses
```

`config init` creates a minimal override file plus context templates. `config
set` edits the highest-precedence source already owning that path; new paths go
to explicit `--config`, then project-local config, then global config.

Always run `iris config validate` immediately before restart or reload. Proceed
only on exit code 0 and `:status :valid`; validation reads the complete effective
config, including includes, local/explicit files, and environment overrides,
without printing secrets.

The Web/API/tool reload path performs the same validation synchronously before
a full reload is scheduled. Both reload modes keep the old runtime alive when
validation fails.

Use soft reload for normal provider, model, tool, skill, cron, and prompt config
changes. It preserves the active chat queue. Use full reload only when a
component cannot be safely hot-swapped. A scheduled full reload ends the
requesting turn without another model call. `resume_message` starts a new turn
after the replacement runtime and Telegram adapter have started.

Full reload rebuilds components inside the existing JVM. It does not restart
the OS process or load a replacement JAR. For a process restart, persist a
`system_handoff` first, then restart the service externally. Telegram drains
outgoing replies before `Agent stopped.` and sends `Agent started.` before
polling for new updates or dispatching a pending handoff.

### Reload boundaries

| Component / setting | Soft reload | Full reload |
|---|---|---|
| Providers, model registry, MAGI tools | Rebuilt using shared startup factories | Rebuilt |
| Tools, filesystem policy, skills including WASM bundle skills | Rebuilt | Rebuilt |
| Memory, user profile, prompts | Rebuilt/refreshed | Rebuilt |
| Observer, trace and event sink | Rebuilt together | Rebuilt |
| Cron and memory background services | Recreated; running services restarted | Recreated and started with API |
| Telegram | Replaced only when adapter config changes | Replaced |
| Chat queue, active turns, executor capacity | Retained | Replaced; old turns may be interrupted |
| Chat turn policy / model settings | New turns use refreshed config | Refreshed |
| SQLite store, broker, telemetry collector, UI state | Retained | Replaced |
| HTTP listener address/port | Retained | Rebound |
| Logging | Reconfigured | Reconfigured |

Changes to `:chat` executor/queue limits (`:max-concurrent-turns`,
`:max-active-sessions`, `:max-queued-per-session`, `:max-pending-turns`), storage,
HTTP binding or telemetry collector settings require full reload. An active turn
can retain references captured before a soft reload; refreshing configuration
is not an instruction to restart that turn.

Construction and partial startup close acquired resources in reverse order on
failure. Soft reload restores the old system reference and background services
if replacement startup fails. Full reload keeps the old chat queue available
until the new API/runtime starts. If startup fails, the new runtime is closed
and the old API/services are restarted. If that recovery also fails, both sets
of resources are closed; external restart is required. The reload state reports
failure, not successful replacement. A committed full replacement is not rolled back just
because the subsequent audit-event write fails.

See [development and lifecycle](development.md) and [event contracts](events.md)
before changing these boundaries.

## Debug checklist

1. Read root `config.edn` and its `:config/includes`; do not guess filenames.
2. Check project-local `.iris/config.edn` and explicit `--config` use.
3. Check environment overrides.
4. Distinguish tool names, permissions, and profiles.
5. Validate provider `:api`, model, URL, and model metadata as one unit.
6. Run `iris config validate`; stop on any error.
7. Soft reload, then verify `/health`, active provider/model, tool registry, and
   scheduler health.
8. For approval failures, inspect latest approval record and event sequence;
   do not assume an approved record is still pending.


### LLM retries and fallback chain

Set `:llm :fallbacks` to an ordered vector of explicit provider/model pairs.
All entries must reference configured providers. An empty vector disables fallback.
The same chain applies to chat, Cron, MAGI and memory extraction, including calls
that override the primary provider. Each invocation starts with its primary;
duplicate identical provider/model pairs are removed.

```clojure
{:llm
 {:fallbacks [{:provider :deepseek :model "deepseek-v4-flash-vision-exp"}]}}
```

Choose fallback models that support the tools, structured output and input
modalities required by your workloads. Each fallback uses its own provider API,
credentials and model settings. Embeddings never switch providers, since doing
so would mix incompatible vector spaces.

Provider options:
- `:connect-timeout-ms`: TCP connection timeout; defaults to `:timeout-ms`
  when supplied, otherwise 10000 ms. Set explicitly for a short connection
  deadline independent of generation time.
- `:timeout-ms`: socket/read timeout.
- `:max-retries`: retries after the initial HTTP attempt (default 3).
- `:initial-delay` / `:max-delay`: backoff milliseconds (1000 / 60000).
  Retry-After is capped at max-delay.

Connection failures, DNS failures, socket failures/timeouts and HTTP
408/429/500/502/503/504 are retried. After retries are exhausted, generation
tries the next fallback. Authentication, invalid requests, TLS errors and
cancellation do not trigger fallback. The HTTP client's implicit retries are
disabled so this budget is authoritative.

Fallback never replays a conversation turn or tool execution; it resends only
the current LLM request with the existing history. Once content or thinking
has reached a streaming callback, failure is returned without switching.
An unanswered request can still incur provider charges.

Successful turns and telemetry include actual `:provider`, `:model` and
`:llm-attempts`; exhausted chains carry attempts in exception data.
Health checks describe the primary provider, not fallback readiness.
