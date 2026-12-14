#!/usr/bin/env bash
# Run only from systemd ExecStopPost. One owner alert per sustained outage.
set -euo pipefail
dir="$HOME/.local/state/iris-vault"
mkdir -p "$dir"
if [[ $SERVICE_RESULT == success ]]; then
  echo 0 > "$dir/failures"
  date -u +%FT%TZ > "$dir/last-success"
  exit 0
fi
count=$(cat "$dir/failures" 2>/dev/null || echo 0)
echo "$((count+1))" > "$dir/failures"
if [[ $count == 2 ]]; then
  exec systemctl --user start --no-block iris-vault-alert.service
fi
