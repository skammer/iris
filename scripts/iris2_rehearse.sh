#!/bin/bash
set -euo pipefail
umask 077
L=$HOME/.local/lib/iris2
D=$(ls -dt ~/.config/iris/backups/iris2-rehearsal.*|head -1)
T=$(mktemp -d "$D/verify.XXXXXX")
echo "$T" > "$L/last-check"
cp "$D/snapshot/data/agent.db" "$T/agent.db"
python3 "$L/iris2_prepare.py" "$T/agent.db" ~/memory ~/.config/iris "$T/workspace" "$L"
W=$T/workspace
cd "$W"
if [ "$1" = miniagent ]; then
  python3 -I scripts/culture.py
  python3 -I scripts/culture.py
else
  node --input-type=module -e 'import {workspace} from "./scripts/workspace.mjs"; console.log(workspace({action:"sql_execute",sql:"insert into culture_events(url,city,title,starts,checked_at,signature,source) values(?,?,?,?,?,?,?)",params:["test","Москва","Тест",2100000000,1,"1","test"]}))'
fi
"$L/vetka" graph workflows/calendar.toml
"$L/vetka" run workflows/calendar.toml --cron '0 0 8 * * *'
"$L/vetka" execute -f workflows/calendar.toml
"$L/vetka" execute -f workflows/calendar.toml
timeout -k 5 -s INT 6 "$L/vetka" daemon || test $? = 124
python3 - <<'PY'
import sqlite3
db=sqlite3.connect('data/workspace.db')
print('calendar',db.execute("select city,upcoming from culture_calendar").fetchall())
assert db.execute('select count(*) from culture_events').fetchone()[0]>0
assert db.execute('select count(*) from culture_calendar').fetchone()[0]>0
assert sqlite3.connect("vetka.db").execute("select count(*) from workflow_runs where status='success'").fetchone()[0]==2
PY
cd ~
python3 "$L/iris2_activate.py" "$T/agent.db" "$1"
python3 "$L/iris2_activate.py" "$T/agent.db" "$1"
java -cp "$L/iris.jar" clojure.main "$L/iris2_check.clj" "$T/agent.db" "$W/iris2.edn"
python3 "$L/iris_snapshot.py" compare "$D/snapshot" "$T/agent.db"
echo 'Verified unchanged history'
