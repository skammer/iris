"""Install new jobs on an offline migrated Iris database."""
import datetime as dt
import json
from pathlib import Path
import sqlite3
import sys
from iris2_prepare import private_route


def activate(db, pilot):
    owner = int(private_route(db)[1])
    now = dt.datetime.now(dt.timezone.utc).replace(microsecond=0)
    zone = dt.timezone(dt.timedelta(hours=3))
    def iso(t):
        return t.astimezone(dt.timezone.utc).isoformat().replace("+00:00", "Z")
    jobs = [
        ("dream", "Dream", "DREAM.md changes", "iris-dream", "7,37 * * * *", False),
        ("distill", "Distill", "DISTILL.md changes", "iris-dream", "19 4 * * 0", False),
        ("heartbeat", "Heartbeat", "HEARTBEAT.md wake", "iris-research", "13,43 9-21 * * *", True)]
    if pilot:
        jobs.extend([
            ("culture", "Афиша", "AFISHA.md always", "iris-research", "20 11 * * *", True),
            ("sources", "Источники афиши", "SOURCES.md always", "iris-research", "30 9 * * 1", False)])
    with db:
        db.execute("BEGIN IMMEDIATE")
        db.execute("""UPDATE cron_jobs SET status='paused', revision=revision+1, next_run_at=NULL, updated_at=?
                    WHERE status='active' AND tool_profile='cron-memory'
                    AND name IN ('Memory daily grooming','Memory weekly skill distillation')""", (iso(now),))
        for key, name, prompt, profile, expression, send in jobs:
            mins, hours, _, _, weekday = expression.split()
            next_time = now.astimezone(zone).replace(second=0)
            for _ in range(10081):
                next_time += dt.timedelta(minutes=1)
                if (str(next_time.minute) in mins.split(",") and
                    (hours == "*" or hours == str(next_time.hour) or hours == "9-21" and 9 <= next_time.hour <= 21)
                    and weekday in ("*", str(next_time.isoweekday() % 7))):
                    break
            else:
                raise ValueError(expression)
            notify = {"policy": "never"}
            if send:
                notify = {"policy":"agent","target":{"kind":"channel","adapter":"telegram","recipient":owner},
                          "notify-on-error":False}
            db.execute("""INSERT INTO cron_jobs(id,name,prompt,schedule_json,timezone,status,notification_json,
                tool_profile,next_run_at,created_by,created_at,updated_at)
                VALUES (?,?,?,?,'Europe/Moscow','active',?,?,?,'iris2',?,?) ON CONFLICT(id) DO NOTHING""",
                ("iris2-"+key, name, "@prompt "+prompt, json.dumps(dict(kind="cron",expression=expression)),
                 json.dumps(notify),profile,iso(next_time),iso(now),iso(now)))


if __name__ == "__main__":
    with sqlite3.connect(Path(sys.argv[1]).resolve().as_uri()+"?mode=rw",uri=True) as db:
        activate(db, sys.argv[2] == "miniagent")
