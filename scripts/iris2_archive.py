"""Private rolling backup of application databases and receipt import for the calendar."""
import contextlib
import datetime as dt
import fcntl
import json
import os
from pathlib import Path
import sqlite3
import tempfile


def online(source, target):
    if not source.is_file() or source.is_symlink() or target.is_symlink():
        raise ValueError("Invalid database")
    with tempfile.TemporaryDirectory(dir=target.parent) as tmp:
        copy = Path(tmp) / 'copy.db'
        with contextlib.closing(sqlite3.connect(source.as_uri()+'?mode=ro', uri=True)) as db:
            with contextlib.closing(sqlite3.connect(copy)) as backup:
                db.backup(backup, pages=128)
                backup.execute("PRAGMA journal_mode=delete")
                if backup.execute("pragma integrity_check").fetchall() != [('ok',)]:
                    raise ValueError("Invalid SQLite copy")
        copy.replace(target)


def receipts(history, work):
    # A model proposal, a failed delivery or an uncertain one is not a receipt.
    with contextlib.closing(sqlite3.connect(history.as_uri()+'?mode=ro', uri=True)) as db:
        rows = db.execute("""SELECT notification_json,unixepoch(finished_at) FROM cron_runs
            WHERE job_id='iris2-culture' AND notification_status='succeeded' AND status='succeeded'
            ORDER BY finished_at DESC LIMIT 50""").fetchall()
    if not rows:
        return
    with contextlib.closing(sqlite3.connect(work.as_uri()+'?mode=rw',uri=True)) as data, data:
        data.execute("pragma trusted_schema=off")
        for payload, sent in reversed(rows):
            content = json.loads(payload)["content"]
            for url, sig, title, source in data.execute(
                    "SELECT url,signature,title,source FROM culture_events WHERE checked_at<=?",(sent,)):
                if url in content or ('#event-' in url and source in content and title in content):
                    data.execute("INSERT OR IGNORE INTO culture_sent VALUES(?,?,?)",(url,sig,sent))


def archive(config, pilot):
    data = config/'data'
    root = data/'workspace'
    work = root/'data/workspace.db'
    dest = config/'backups/workspace'
    dest.mkdir(mode=0o700,parents=True,exist_ok=True)
    with (dest/'.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        slot = dt.date.today().weekday()
        online(work, dest/f'workspace-{slot}.db')
        online(root/'vetka.db', dest/f'vetka-{slot}.db')
        if pilot:
            receipts(data/'agent.db', work)


if __name__ == '__main__':
    os.umask(0o077)
    home = Path.home()/'.config/iris'
    archive(home,(home/'data/workspace/.calendar-scheduled').is_file())
