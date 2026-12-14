# Operator cron jobs

The four Markdown files are initial job prompts. Edit the live job card to change a task. Iris does not load these files when running cron.

Install the scripts on each host under the service account:

| Installed path | Contents |
|---|---|
| `~/.local/bin/hn-digest` | Executable shell entry point from this directory |
| `~/.local/share/iris-tools/hn-digest/collect.py` | `../hn-digest-input.py`; uses the existing Trafilatura virtualenv |
| `~/.local/share/iris-tools/cron/` | `daily.py`, `office.py`, `reset.py` |
| `cron/vault-path` alongside the scripts | Absolute path to the host directory inside the vault, ending in `/agent` or `/miniagent` |

The script profile offers bash and tool_result_read. The office profile additionally offers homeassistant with get_states. Configure shell rules for the installed commands. The scheduler adds return_result itself and offers cron_notify according to the job’s delivery policy.

For a delivery-free check use a temporary job with notification policy never. The daily and office scripts accept --preview before their other arguments. Daily writes to a separate local vault, office reads the previous sample without appending.

## Obsidian sync

Both machines use the same HTTPS origin and master branch. Read the entire vault. Each host commits Markdown under its own hostname. Other tracked edits and a staged index block automatic sync. Before deployment verify that the host has its own Git identity and that noninteractive Git credentials work. Keep secrets out of the origin URL.

Install ../cron-vault-sync.sh as vault-sync.sh, vault-status.sh and vault_alert.clj in ~/.local/share/iris-tools/cron. Install ops/iris2/iris-vault-* units under ~/.config/systemd/user. Enable iris-vault-sync.timer and start iris-vault-sync.service once. Check journalctl --user -u iris-vault-sync.service and ~/.local/state/iris-vault/last-success. Three consecutive failed runs queue a private Iris alert. The next success resets the counter.

For the original two VM migration only, back up cron-grants.edn and the vault first. Stage vault_migrate.clj and daily.md together. Run the script with the deployed Iris JAR from the staged directory and pass the hostname. Review the generated vault-path and cron-grants.edn. Run again with a second argument apply to pause the old sync job and update daily generation. Install both generated files and restart Iris when idle. Retire sync.json, sync-daily and the restricted rsync identity after verifying both hosts. Keep old jobs paused for history.

Run bash test-vault.sh ../cron-vault-sync.sh on Linux to test two concurrent writers, conflicts and scope restrictions against a local bare remote.
