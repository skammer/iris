"""Public calendar adapter. A failed fetch never cancels previously seen events."""
from datetime import datetime
import hashlib
from html import unescape
from pathlib import Path
import re
import sqlite3
import time
from urllib.request import urlopen

SOURCE = "https://www.philharmonia.spb.ru/afisha/"


def field(article, pattern):
    m = re.search(pattern, article, re.S)
    if m:
        return " ".join(unescape(re.sub("<[^>]+>", " ", m[1])).split())


def events(page):
    for article in re.findall(r'<article\b[^>]*data-event-kind="concert"[^>]*>(.*?)</article>', page, re.S):
        date = field(article, r'<time[^>]+datetime="([^"]+)"')
        title = field(article, r'<h2 class="_title">(.*?)</h2>')
        eid = field(article, r'data-epts-event-id="(\d+)"')
        if not (date and title and eid):
            continue
        dt = datetime.fromisoformat(date)
        if not dt.tzinfo:
            continue
        hall = field(article, r'<div class="_hall">\s*(?:<div></div>)?(.*?)</div>') or ""
        venue = "Петербургская филармония " + hall
        price = field(article, r'<div class="it-buy-prices">(.*?)</div>')
        cancelled = int(bool(re.search(r'концерт отмен[её]н|отмена концерта',article,re.I)))
        sig = hashlib.sha256(repr((date,title,venue,price,cancelled)).encode()).hexdigest()
        yield (SOURCE+"#event-"+eid, "Санкт-Петербург", title, venue.strip(), int(dt.timestamp()),
               price, sig, SOURCE, cancelled)


def collect(db, fetch):
    now = int(time.time())
    error = None
    count = 0
    try:
        rows = list(events(fetch()))
        if not rows:
            raise ValueError("No recognized events")
        with db:
            db.executemany("""INSERT INTO culture_events
                (url,city,title,venue,starts,price,signature,source,cancelled,checked_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(url) DO UPDATE SET title=excluded.title, venue=excluded.venue,
                starts=excluded.starts, price=excluded.price, signature=excluded.signature,
                cancelled=excluded.cancelled, checked_at=excluded.checked_at""",[(*row,now) for row in rows])
            count = len(rows)
    except (OSError,ValueError) as exc:
        error = str(exc)[:200]
    with db:
        db.execute("""INSERT INTO culture_sources(url,city,checked_at,error) VALUES(?,?,?,?)
                      ON CONFLICT(url) DO UPDATE SET checked_at=excluded.checked_at,error=excluded.error""",
                   (SOURCE,"Санкт-Петербург",now,error))
    if error:
        raise RuntimeError(error)
    return count


def fetch():
    with urlopen(SOURCE, timeout=20) as response:
        return response.read(4000000).decode("utf8")


if __name__ == "__main__":
    with sqlite3.connect(Path(__file__).resolve().parents[1]/"data/workspace.db", timeout=10) as db:
        print("Events checked:",collect(db,fetch))
