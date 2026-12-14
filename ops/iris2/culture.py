"""Public calendar adapter. A failed fetch never cancels previously seen events."""
from datetime import datetime
from zoneinfo import ZoneInfo
from urllib.parse import urljoin
import contextlib
import json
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
               price, sig, SOURCE, cancelled, None)


MUSEUM = "https://shm.ru/"
OPERA = "https://www.opera.am/public/en"
MONTHS = "января февраля марта апреля мая июня июля августа сентября октября ноября декабря".split()


def exhibitions(page):
    for slide in page.split('class="gim-slide-text"')[1:]:
        slide = slide.split('</a>',1)[0] + '</a>'
        if not re.search(r'gim-slide-text__type[^>]*>\s*Выставка\s*<',slide):
            continue
        link = field(slide, r'<a href="([^"]+)"')
        title = field(slide, r'<a [^>]+>(.*?)</a>')
        dates = field(slide, r'gim-slide-text__date[^>]*>(.*?)</div>') or ""
        pair = re.findall(r'(\d{1,2}) ([а-я]+) (20\d\d)',dates)
        url = urljoin(MUSEUM,link or "")
        if not (url.startswith(MUSEUM+"shows/") and title and len(pair)==2):
            continue
        if not all(m in MONTHS for _,m,_ in pair):
            continue
        start,end = [int(datetime(int(y),MONTHS.index(m)+1,int(d),tzinfo=ZoneInfo("Europe/Moscow")).timestamp())
                     for d,m,y in pair]
        if start > end:
            continue
        sig = hashlib.sha256(repr((title,start,end)).encode()).hexdigest()
        yield (url,"Москва",title,"Государственный исторический музей",start,None,sig,url,0,end+86399)


def opera(page):
    for link,title,date in re.findall(
            r'<a\s+href="(https://www\.opera\.am/public/en/details/[^"]+)"\s+aria-label="([^"]+?) — (\d\d\.\d\d\.\d{4} \d\d:\d\d)"',page):
        dt = datetime.strptime(date,"%d.%m.%Y %H:%M").replace(tzinfo=ZoneInfo("Asia/Yerevan"))
        sig = hashlib.sha256(repr((title,date)).encode()).hexdigest()
        yield (unescape(link),"Ереван",unescape(title),"Театр оперы и балета им. Спендиарова",
               int(dt.timestamp()),None,sig,OPERA,0,None)


FEEDS = [(SOURCE,"Санкт-Петербург",events),(MUSEUM,"Москва",exhibitions),(OPERA,"Ереван",opera)]


def collect(db, fetch, feed=FEEDS[0]):
    source,city,parse = feed
    now = int(time.time())
    error = None
    count = 0
    try:
        rows = list({row[0]:row for row in parse(fetch())}.values())
        if not rows:
            raise ValueError("No recognized events")
        with db:
            db.executemany("""INSERT INTO culture_events
                (url,city,title,venue,starts,price,signature,source,cancelled,ends,checked_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(url) DO UPDATE SET title=excluded.title, venue=excluded.venue,
                starts=excluded.starts, ends=excluded.ends, price=coalesce(excluded.price,culture_events.price), signature=excluded.signature,
                cancelled=excluded.cancelled, checked_at=excluded.checked_at""",[(*row,now) for row in rows])
            count = len(rows)
    except (OSError,ValueError) as exc:
        error = str(exc)[:200]
    with db:
        db.execute("""INSERT INTO culture_sources(url,city,checked_at,error) VALUES(?,?,?,?)
                      ON CONFLICT(url) DO UPDATE SET checked_at=excluded.checked_at,error=excluded.error""",
                   (source,city,now,error))
    if error:
        raise RuntimeError(error)
    return count


def fetch(url=SOURCE):
    with urlopen(url, timeout=20) as response:
        return response.read(4000000).decode("utf8")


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


if __name__ == "__main__":
    root = Path(__file__).resolve().parents[1]
    work = root / "data/workspace.db"
    if (root / ".calendar-scheduled").is_file():
        receipts(root.parent / "agent.db", work)
    with sqlite3.connect(work, timeout=10) as db:
        failures = []
        for feed in FEEDS:
            try:
                print(feed[1],collect(db,lambda:fetch(feed[0]),feed))
            except RuntimeError as error:
                failures.append((feed[1],str(error)))
        if failures:
            raise SystemExit(str(failures))
