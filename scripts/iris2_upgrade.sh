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
U=$HOME/.config/systemd/user
S=$C/skills/iris-workflows
cp "$W/scripts/workspace.mjs" "$U/iris-archive.service" "$S/SKILL.md" "$D/"
if test -f "$W/.calendar-scheduled"; then
  cp "$W/scripts/culture.py" "$D/"
  test "$(sha256sum "$D/culture.py" | cut -d' ' -f1)" = d370d6f0c8955565c45f7eda744080bccd96903e4ee8942ff7aa09322a7b2fa7
fi
test "$(sha256sum "$D/workspace.mjs" | cut -d' ' -f1)" = cad28266878ac2191dda3559ac687d5a916840923da46af00fa0d476c216d4a9
test "$(sha256sum "$D/SKILL.md" | cut -d' ' -f1)" = b27e5d9a41862c868d8a17de91f3b78c6f432ceb807913e4eaf6fcdfa49b88f1
java -cp "$R/iris.jar" clojure.main -m agent.workspace.archive "$W" "$D/snapshot"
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
  cp "$D/workspace.mjs" "$W/scripts/"
  cp "$D/SKILL.md" "$S/"
  cp "$D/iris-archive.service" "$U/"
  if test -f "$D/culture.py"; then cp "$D/culture.py" "$W/scripts/"; fi
  systemctl --user daemon-reload
  systemctl --user start iris
}
trap rollback EXIT
systemctl --user stop iris
idle
install -m 600 "$R/workspace.mjs" "$W/scripts/"
install -m 600 "$R/SKILL.md" "$S/"
install -m 600 "$R/iris-archive.service" "$U/"
if test -f "$D/culture.py"; then install -m 600 "$R/culture.py" "$W/scripts/"; fi
systemctl --user daemon-reload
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
    if test -f "$W/scripts/workspace.py" && test "$(sha256sum "$W/scripts/workspace.py" | cut -d' ' -f1)" = 61f25abd3d0434a31ed14d2b8b745cac75a63bd4664e394e558c1a90c7be8505; then
      mv "$W/scripts/workspace.py" "$D/"
    fi
    if test -f "$W/prompts/SKILL.md" && cmp -s "$D/SKILL.md" "$W/prompts/SKILL.md"; then
      mv "$W/prompts/SKILL.md" "$D/duplicate-SKILL.md"
    fi
    sha256sum "$J"
    systemctl --user show iris -p MainPID -p NRestarts
    exit 0
  fi
  sleep 1
done
exit 1
