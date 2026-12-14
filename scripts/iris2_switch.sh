#!/bin/bash
# Single-host, first cutover. Never replace a live post-cutover database from backup.
set -euo pipefail
umask 077
case "$1" in agent|miniagent) ;; *) exit 2;; esac
L=$HOME/.local/lib/iris2
C=$HOME/.config/iris
W=$C/data/workspace
J=$HOME/.local/bin/iris.jar
cd "$C"
test "$(sha256sum "$L/iris.jar"|cut -d' ' -f1)" = "$2"
test ! -e "$W" && test ! -e iris2.edn || exit 3
test ! -e skills/iris-workflows
systemctl --user is-active iris
check_idle() {
python3 - <<'PY'
import sqlite3
d=sqlite3.connect('file:data/agent.db?mode=ro',uri=True)
for table,where in [
 ('cron_runs',"status in ('running','claimed') or notification_status='pending'"),
 ('chat_requests',"phase not in ('failed','completed','cancelled')"),
 ('telegram_outbox',"state in ('queued','sending')"),
 ('channel_inbox',"status='received' and created_at > datetime('now','-1 day')"),
 ('user_answer_waits',"phase='waiting'")]:
    n=d.execute("select count(*) from "+table+" where "+where).fetchone()[0]
    print(table,n)
    if n: raise SystemExit(4)
PY
}
check_idle
D=$(mktemp -d "$C/backups/iris2-final.XXXXXX")
echo "$D" > "$L/last-backup"
echo "$D"
cp -p "$J" "$D/iris.jar"
cp -p ./*.md config.edn "$D/"
restore=0
rollback() {
  set +e
  if [ "$restore" = 1 ]; then
    if [ -e "$D/original.db" ]; then
      if [ -e data/agent.db ]; then mv data/agent.db "$D/failed.db" || exit 5; fi
      for suffix in -wal -shm -journal; do
        if [ -e "$D/original.db$suffix" ]; then mv "$D/original.db$suffix" "data/agent.db$suffix" || exit 5; fi
      done
      mv "$D/original.db" data/agent.db || exit 5
    fi
    cp "$D/iris.jar" "$J.next" && mv "$J.next" "$J" || exit 6
    if [ -e iris2.edn ]; then mv iris2.edn "$D/"; fi
    if [ -d "$W" ]; then mv "$W" "$D/failed-workspace"; fi
    if [ -d skills/iris-workflows ]; then mv skills/iris-workflows "$D/"; fi
    for s in dream distill memory-vault; do
      if [ -d "$D/skills/$s" ]; then
        if [ -d "skills/$s" ]; then mv "skills/$s" "$D/new-$s"; fi
        mv "$D/skills/$s" skills/
      fi
    done
  fi
  systemctl --user start iris
}
trap rollback EXIT
systemctl --user stop iris
check_idle
python3 "$L/iris_snapshot.py" snapshot data/agent.db "$D/snapshot" --tree data/attachments --tree data/telegram-media --tree data/tool-results --tree "$HOME/memory" --tree skills --tree config
python3 "$L/iris_snapshot.py" verify "$D/snapshot"
cp "$D/snapshot/data/agent.db" "$D/next.db"
restore=1
python3 "$L/iris2_prepare.py" "$D/next.db" ~/memory "$C" "$W" "$L"
IRIS_JAR="$L/iris.jar" python3 -I "$L/iris2_links.py" "$W" --apply
python3 "$L/iris2_activate.py" "$D/next.db" "$1"
java -cp "$L/iris.jar" clojure.main "$L/iris2_check.clj" "$D/next.db" "$W/iris2.edn"
python3 "$L/iris2_history.py" "$D/next.db" > "$D/history-report.json"
python3 "$L/iris2_history.py" "$D/next.db" --check-receipts
python3 "$L/iris2_history.py" "$D/next.db" --import-receipts
python3 "$L/iris2_history.py" "$D/next.db" > "$D/history-after.json"
python3 "$L/iris_snapshot.py" compare "$D/snapshot" "$D/next.db"
python3 - "$D/next.db" <<'PYSQL'
import sqlite3,sys
d=sqlite3.connect(sys.argv[1])
assert d.execute('pragma wal_checkpoint(truncate)').fetchone()[0]==0
d.close()
PYSQL
test ! -s "$D/next.db-wal"
mkdir "$D/skills"
for s in dream distill memory-vault; do
  if [ -d "skills/$s" ]; then mv "skills/$s" "$D/skills/"; fi
  mkdir "skills/$s"
  case $s in
    dream) prompt=DREAM;;
    distill) prompt=DISTILL;;
    memory-vault) prompt=AUTONOMY;;
  esac
  printf '%s\n' '---' "name: $s" "description: Iris private $s using workspace files." '---' > "skills/$s/SKILL.md"
  cat "$W/prompts/$prompt.md" >> "skills/$s/SKILL.md"
done
mkdir skills/iris-workflows
cp "$L/SKILL.md" skills/iris-workflows/
install -m 600 "$W/iris2.edn" iris2.edn
install -m 600 "$L/iris.jar" "$J.next"
mv "$J.next" "$J"
mv data/agent.db "$D/original.db"
for suffix in -wal -shm -journal; do
  if [ -e "data/agent.db$suffix" ]; then mv "data/agent.db$suffix" "$D/original.db$suffix"; fi
done
mv "$D/next.db" data/agent.db
trap - EXIT
systemctl --user start iris
for i in {1..90}; do
  if curl -fsS localhost:8689/health > "$D/health.json" 2>/dev/null; then break; fi
  sleep 1
done
python3 - "$D/health.json" <<'PY'
import json,sys
h=json.load(open(sys.argv[1]))
s=h["storage"]["details"]
print(h["ok"],h["provider"],s["schema-version"],s["latest-schema-version"])
assert h["ok"] and s["schema-version"]==s["latest-schema-version"]==30
PY
sha256sum "$J"
systemctl --user show iris -p MainPID -p NRestarts
