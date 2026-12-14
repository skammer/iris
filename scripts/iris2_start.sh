#!/bin/bash
set -euo pipefail
umask 077
L=$HOME/.local/lib/iris2
W=$HOME/.config/iris/data/workspace
U=$HOME/.config/systemd/user
cd "$W"
mkdir -p "$U"
install -m 600 "$L/iris-vetka.service" "$U/"
if [ "$1" = miniagent ]; then
  install -m 600 "$L/iris-culture.service" "$L/iris-culture.timer" "$U/"
fi
install -m 600 "$L"/iris-archive.* "$U/"
systemctl --user daemon-reload
if [ "$1" = miniagent ]; then
  systemctl --user start iris-culture.service
  systemctl --user enable --now iris-culture.timer
  if ! test -e .calendar-scheduled; then
    "$L/vetka" run workflows/calendar.toml --cron '0 0 8 * * *'
    touch .calendar-scheduled
  fi
fi
"$L/vetka" execute -f workflows/calendar.toml
systemctl --user enable --now iris-vetka.service
sleep 5
systemctl --user is-active iris-vetka.service
python3 - <<'PY'
import sqlite3
d=sqlite3.connect('file:vetka.db?mode=ro',uri=True)
row=d.execute("select status from workflow_runs where workflow_id='iris-culture' order by rowid desc limit 1").fetchone()
print('Vetka',row)
assert row==('success',)
w=sqlite3.connect('file:data/workspace.db?mode=ro',uri=True)
print('calendar',w.execute('select city,upcoming from culture_calendar').fetchall())
PY
systemctl --user enable --now iris-archive.timer
systemctl --user start iris-archive.service
