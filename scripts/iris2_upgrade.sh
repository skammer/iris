#!/bin/bash
# Same-schema runtime refresh. No history or database replacement.
set -euo pipefail
umask 077
L=$HOME/.local/lib/iris2
R=$L/$1
C=$HOME/.config/iris
W=$C/data/workspace
J=$HOME/.local/bin/iris.jar
cd ~
test "$(sha256sum "$R/iris.jar"|cut -d' ' -f1)" = "$2"
test -f "$C/iris2.edn"
test -f "$W/data/workspace.db"
D=$(mktemp -d "$C/backups/iris2-runtime.XXXXXX")
echo "$D"
cp "$J" "$D/iris.jar"
S=$C/skills/iris-workflows
cp "$W/prompts/AUTONOMY.md" "$S/SKILL.md" "$D/"
cmp "$D/AUTONOMY.md" "$R/AUTONOMY.previous"
cmp "$D/SKILL.md" "$R/SKILL.previous"
idle() {
python3 - "$C/data/agent.db" <<'PY'
import sqlite3,sys
d=sqlite3.connect('file:'+sys.argv[1]+'?mode=ro',uri=True)
if d.execute("select max(version) from schema_migration_meta").fetchone()[0]!=30:raise SystemExit(2)
for table,where in [
 ('cron_runs',"status in ('running','claimed') or notification_status='pending'"),
 ('chat_requests',"phase not in ('failed','completed','cancelled')"),
 ('telegram_outbox',"state in ('queued','sending')"),
 ('channel_inbox',"status='received' and created_at > datetime('now','-1 day')"),
 ('user_answer_waits',"phase='waiting'")]:
    if d.execute("select count(*) from "+table+" where "+where).fetchone()[0]:
        raise SystemExit('Busy: '+table)
PY
}
idle
install -m 600 "$R/iris.jar" "$J.next"
rollback() {
  set +e
  cp "$D/iris.jar" "$J.next" && mv "$J.next" "$J"
  cp "$D/AUTONOMY.md" "$W/prompts/"
  cp "$D/SKILL.md" "$S/"
  systemctl --user start iris
}
trap rollback EXIT
systemctl --user stop iris
idle
install -m 600 "$R/AUTONOMY.md" "$W/prompts/"
install -m 600 "$R/SKILL.md" "$S/"
mv "$J.next" "$J"
trap - EXIT
systemctl --user start iris
for i in {1..75}; do
  if curl -fsS localhost:8689/health > "$D/health.json" 2>/dev/null && python3 - "$D/health.json" <<'PY'
import json,sys
h=json.load(open(sys.argv[1]))
if h['ok'] and h['storage']['details']['schema-version']==30 and h['channel-adapters']['healthy']:
    print('Healthy',h['provider'])
else:raise SystemExit(1)
PY
  then
    sha256sum "$J"
    systemctl --user show iris -p MainPID -p NRestarts
    exit 0
  fi
  sleep 1
done
exit 1
