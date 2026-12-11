"""Read daily-note inputs and apply a checked draft. Vault path is host configuration."""
import datetime as dt
import fcntl
import contextlib
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import sys
import tempfile
from urllib.parse import unquote
from zoneinfo import ZoneInfo

SECTIONS = ["Новости", "Что случилось за день", "Общение с Максимом", "Мысли и мудрости"]


def note_path(root, reference, trigger):
    time = dt.datetime.fromisoformat(reference.replace("Z", "+00:00")).astimezone(ZoneInfo("Europe/Moscow"))
    date = time.date()
    if trigger == "scheduled" and (time.hour, time.minute) == (0, 0):
        date -= dt.timedelta(days=1)
    if trigger not in ("manual", "scheduled"):
        raise ValueError("Unknown trigger")
    return root / "daily" / f"{date}.md"


def existing(file):
    if file.is_symlink() or file.parent.is_symlink():
        raise ValueError("Refusing symlink")
    if not file.exists():
        return ""
    if file.stat().st_size > 128 * 1024:
        raise ValueError("Note exceeds 128 KiB")
    return file.read_text()


def digest(text):
    return hashlib.sha256(text.encode()).hexdigest()


def context(file, reference, db):
    until = dt.datetime.fromisoformat(reference.replace("Z", "+00:00"))
    since = until - dt.timedelta(days=1)
    stamp = lambda time: time.astimezone(dt.timezone.utc).isoformat().replace("+00:00", "Z")
    rows = []
    for part in range(4):
        start = since + dt.timedelta(hours=6*part)
        rows.extend(db.execute("""select m.created_at,s.title,m.role,substr(m.content,1,650)
            from messages m join sessions s on s.id=m.session_id where s.kind='chat'
            and m.role in ('user','assistant') and m.created_at>=? and m.created_at<?
            and length(trim(m.content))>0 order by m.created_at desc limit 30""",
                               (stamp(start), stamp(start + dt.timedelta(hours=6)))))
    times = (stamp(since), stamp(until))
    runs = list(db.execute("""select j.name,r.status,substr(coalesce(r.error,r.output),1,650)
        from cron_runs r join cron_jobs j on j.id=r.job_id where r.finished_at>=? and r.finished_at<?
        and r.status in ('succeeded','failed') order by r.finished_at desc limit 50""", times))
    news = db.execute("""select r.output from cron_runs r join cron_jobs j on j.id=r.job_id
        where j.name='HN Daily Digest' and r.status='succeeded' and r.finished_at>=? and r.finished_at<?
        order by r.finished_at desc limit 1""", times).fetchone()
    text = existing(file)
    return {"date": file.stem, "revision": digest(text), "existing": text, "chat": rows,
            "jobs": runs, "headlines": [l for l in (news[0] if news else "").splitlines() if l.startswith("### ")]}


def save(file, reference, expected, paragraphs):
    if len(paragraphs) != 4 or any(not p.strip() for p in paragraphs):
        raise ValueError("Supply four section texts; use '-' for unchanged sections")
    file.parent.mkdir(parents=True, exist_ok=True)
    with contextlib.ExitStack() as stack:
        directory = os.open(file.parent, os.O_RDONLY)
        stack.callback(os.close, directory)
        fcntl.flock(directory, fcntl.LOCK_EX)
        old = existing(file)
        marker = f"<!-- iris-cron: {reference} -->"
        if marker in old:
            return "already saved"
        if digest(old) != expected:
            raise ValueError("Note has changed; read it again before writing")
        sections = [f"## {title}\n\n{p.strip()}" for title, p in zip(SECTIONS, paragraphs) if p != "-"]
        if not old and len(sections) != 4:
            raise ValueError("New note needs all four sections")
        if not sections:
            return "no changes"
        date = dt.date.fromisoformat(file.stem)
        months = "января февраля марта апреля мая июня июля августа сентября октября ноября декабря".split()
        days = "понедельник вторник среда четверг пятница суббота воскресенье".split()
        heading = f"# {date.day:02} {months[date.month-1]} {date.year}, {days[date.weekday()]}"
        text = "\n\n".join([old.rstrip() if old else heading, *sections, marker]) + "\n"
        with tempfile.NamedTemporaryFile(mode="w", dir=file.parent, delete=False) as tmp:
            try:
                tmp.write(text)
                tmp.flush()
                os.fsync(tmp.fileno())
                if existing(file) != old:
                    raise ValueError("Note changed before publish")
                os.replace(tmp.name, file)
            finally:
                Path(tmp.name).unlink(missing_ok=True)
        return "updated" if old else "created"


if __name__ == "__main__":
    argv = sys.argv[1:]
    preview = argv[:1] == ["--preview"]
    action, reference, trigger, *args = argv[1:] if preview else argv
    root = Path(Path(__file__).with_name("vault-path").read_text().strip())
    if not root.is_absolute():
        raise ValueError("Expected an absolute vault path")
    if preview:
        root = Path.home() / ".cache/iris-cron-preview"
    file = note_path(root, reference, trigger)
    if action == "context" and not args:
        database = Path.home() / ".config/iris/data/agent.db"
        with sqlite3.connect(database.as_uri() + "?mode=ro", uri=True) as db:
            print(json.dumps(context(file, reference, db), ensure_ascii=False))
    elif action == "save" and len(args) == 5:
        print(save(file, reference, args[0], [unquote(s) for s in args[1:]]))
    else:
        sys.exit("Expected context or save")
