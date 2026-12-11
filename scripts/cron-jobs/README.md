# Operator cron jobs

The five Markdown files are initial job prompts. Edit the live job card to change a task. Iris does not load these files when running cron.

Install the scripts on each host under the service account:

| Installed path | Contents |
|---|---|
| `~/.local/bin/hn-digest` | Executable shell entry point from this directory |
| `~/.local/share/iris-tools/hn-digest/collect.py` | `../hn-digest-input.py`; uses the existing Trafilatura virtualenv |
| `~/.local/share/iris-tools/cron/` | `daily.py`, `office.py`, `reset.py`, executable `sync-daily` |
| `cron/vault-path` alongside the scripts | Absolute path of this host’s vault |
| `cron/sync.json` alongside the scripts | JSON array containing the executable and arguments for this host’s sync command |

The script profile offers bash and tool_result_read. The office profile additionally offers homeassistant with get_states. Configure shell rules for the installed commands. The scheduler adds return_result itself and offers cron_notify according to the job’s delivery policy.

For a delivery-free check use a temporary job with notification policy never. The daily and office scripts accept --preview before their other arguments. Daily writes to a separate local vault, office reads the previous sample without appending, and sync-daily --preview uses rsync dry-run or Git status.
