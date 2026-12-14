---
name: iris-workflows
description: Create, test, schedule, inspect and pause private local Vetka workflows or Iris background research.
---

Use ~/.config/iris/data/workspace as cwd. Give private research jobs a done-when criterion, next-step and step-limit (2–32).
Use the workspace tool for ordinary SQL. Local equivalent from cwd
```sh
echo '{"action":"sql_query","sql":"select * from culture_calendar limit 10"}' | java -cp "$HOME/.local/bin/iris.jar" clojure.main -m agent.workspace.local "$PWD"
node --input-type=module -e 'import {workspace} from "./scripts/workspace.mjs"; console.log(workspace({action:"sql_query",sql:"select 1"}))'
```
Node is optional. For private AI work create cronjob with tool-profile iris-research, e.g.
```json
{"action":"create","name":"Inspect calendar","done-when":"Counts verified","next-step":"Query the rollup","step-limit":5,"schedule":{"kind":"at","at":"in 30s"},"tool-profile":"iris-research","prompt":"Read culture_calendar via workspace. Return upcoming counts via return_result.","notification":{"policy":"never"}}
```
Iris uses five fields and an IANA timezone. Use notification policy agent and target kind origin only for requested updates to the owner.

For deterministic data transforms use ~/.local/lib/iris2/vetka. Read workflows/calendar.toml first.
Author a new graph in workflows with unique id, fixed wasm basename in wasm/, explicit depends_on,
short timeout, no network or other external effects. Use a reviewed module. SQL permission normally
addresses only that workflow's own database. Only iris-culture has shared access. Never relink paths.
Keep the previous graph and module for rollback. Use a fresh private test directory, copy vetka.toml
and wasm/, use fixture data, then inspect task results. From the test directory run
```sh
V=$HOME/.local/lib/iris2/vetka
"$V" graph workflows/calendar.toml
"$V" execute --file workflows/calendar.toml
timeout -s INT 10 "$V" daemon
"$V" status
"$V" logs --scrollback 20
```
Execute queues work. Require success and expected database results twice. An existing daemon consumes
the queue on the live host. Check schedule list before registration. With a reviewed graph use
`vetka run workflows/calendar.toml --cron '0 0 8 * * *'` once, six fields UTC. Manage the exact ID
from `vetka schedule list` using schedule disable --id, schedule enable --id or schedule delete --id.
Disable before replacement, validate, restore the previous file and register it again on failure.
Never run a second timer for the same transform. Let Iris consume the resulting rows and do model
analysis with a private worker. Report only relevant changes. Never send directly from a workflow.

When a workflow fails, use the failed run ID and last successful revision. Check the graph for
missing dependencies and cycles, compare module basenames with the reviewed wasm directory, and
inspect failing inputs and SQL schema. Reproduce in a new private directory with synthetic data.
Fix the smallest relevant field in a copy. Never add permissions to get a passing run.
For a missing or misspelled module reference, restore the exact reviewed basename. Run graph,
execute and daemon twice. Verify both successful run records and expected output rows.
Keep changes as a proposal if the cause is ambiguous, external effects are involved, or either
check fails. Never replay a delivery. Update a live schedule only within the owner's authorization.
