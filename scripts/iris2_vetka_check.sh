#!/bin/bash
# Verify one reviewed synthetic graph twice, without the live store or schedule.
set -euo pipefail
umask 077
L=$HOME/.local/lib/iris2
W=$HOME/.config/iris/data/workspace
[[ "$1" =~ ^$HOME/\.config/iris/backups/iris2-accept\.[A-Za-z0-9]+$ ]]
cd "$1"
test ! -e vetka.db
cmp wasm/calendar.wasm "$W/wasm/calendar.wasm"
cmp vetka.toml "$W/vetka.toml"
python3 - "$W" <<'PY'
from pathlib import Path
import hashlib,sqlite3,sys,tomllib
w=Path(sys.argv[1])
graph=tomllib.loads(Path('fixed.toml').read_text())
assert graph==tomllib.loads((w/'workflows/calendar.toml').read_text())
assert graph['workflow']['id']=='iris-culture'
assert [t['permissions'] for t in graph['tasks']]==[{'sql':True}]
key=hashlib.sha256(b'iris-culture').hexdigest()
dest=Path('outputs/user-sql')/(key+'.db')
assert not dest.exists() and not dest.is_symlink()
with sqlite3.connect(dest) as db:
    db.executescript("""
      create table culture_events(city,starts,ends,cancelled);
      create table culture_calendar(city primary key,upcoming,next_start);
      insert into culture_events values ('test',unixepoch()+3600,null,0),('test',unixepoch()+60,null,1);
    """)
PY
"$L/vetka" graph fixed.toml
for n in 1 2; do
  "$L/vetka" execute --file fixed.toml
  timeout -s INT -k 5 7 "$L/vetka" daemon >"daemon-$n.log" 2>&1 || test $? = 124
  python3 - "$n" <<'PY'
import sqlite3,sys,hashlib
key=hashlib.sha256(b'iris-culture').hexdigest()
with sqlite3.connect('file:vetka.db?mode=ro',uri=True) as db:
    assert db.execute('select status from workflow_runs').fetchall()==[('success',)]*int(sys.argv[1])
with sqlite3.connect('file:outputs/user-sql/'+key+'.db?mode=ro',uri=True) as db:
    assert db.execute('select city,upcoming from culture_calendar').fetchall()==[('test',1)]
print('Verified run',sys.argv[1])
PY
done
