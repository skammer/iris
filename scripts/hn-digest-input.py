"""Collect the highest-scoring front-page stories and editorial source material."""

import argparse
import ipaddress
import json
import re
import socket
import time
from email.utils import parsedate_to_datetime
from threading import Lock
from concurrent.futures import ThreadPoolExecutor
from urllib.parse import urljoin, urlsplit

import trafilatura
import urllib3
from lxml import html


HN = "https://news.ycombinator.com/"
MAX_PAGE_BYTES = 2_000_000


class HTTPStatusError(ValueError):
    def __init__(self, status, url, retry_after):
        super().__init__(f"HTTP {status} fetching {url}" + (f" (Retry-After: {retry_after})" if retry_after else ""))
        self.status = status
        self.retry_after = retry_after


_hn_lock = Lock()
_next_hn_request = 0.0


def pace_hn():
    global _next_hn_request
    with _hn_lock:
        delay = _next_hn_request - time.monotonic()
        if delay > 0:
            time.sleep(delay)
        _next_hn_request = time.monotonic() + 5.0


def fetch(url):
    for _ in range(4):
        parts = urlsplit(url)
        port = {"http": 80, "https": 443}.get(parts.scheme)
        if not port or not parts.hostname or parts.port not in (None, port):
            raise ValueError("Expected a public HTTP(S) URL")
        addresses = socket.getaddrinfo(parts.hostname, port, type=socket.SOCK_STREAM)
        address = next(
            (entry[4][0] for entry in addresses if ipaddress.ip_address(entry[4][0]).is_global),
            None,
        )
        if address is None:
            raise ValueError("No public address")
        if parts.scheme == "https":
            pool = urllib3.HTTPSConnectionPool(
                address, port=port, server_hostname=parts.hostname, assert_hostname=parts.hostname
            )
        else:
            pool = urllib3.HTTPConnectionPool(address, port=port)
        try:
            if parts.hostname == "news.ycombinator.com":
                pace_hn()
            with pool.urlopen(
                "GET",
                parts.path + ("?" + parts.query if parts.query else "") or "/",
                headers={"Host": parts.hostname, "User-Agent": "Iris HN Daily Digest"},
                redirect=False,
                retries=False,
                timeout=urllib3.Timeout(connect=4, read=4),
                preload_content=False,
            ) as response:
                location = response.get_redirect_location()
                if location:
                    url = urljoin(url, location)
                    continue
                if response.status != 200:
                    raise HTTPStatusError(response.status, url, response.headers.get("Retry-After"))
                return response.read(MAX_PAGE_BYTES), url
        finally:
            pool.close()
    raise ValueError("Too many redirects")


def parse(page):
    return html.fromstring(page, parser=html.HTMLParser(encoding="utf-8"))


def excerpt(text, limit):
    text = " ".join(text.split())
    if len(text) > limit:
        return text[:limit - 1].rsplit(" ", 1)[0] + "…"
    return text


def count(text):
    match = re.match(r"\d+", text.strip())
    return int(match[0]) if match else 0


def retry_delay(header, backoff):
    if header:
        try:
            if re.fullmatch(r"[0-9]+", header.strip()):
                return max(backoff, int(header))
            return max(backoff, parsedate_to_datetime(header).timestamp() - time.time())
        except (ValueError, TypeError, OverflowError):
            pass
    return backoff


def listing(url, deadline):
    for attempt in range(3):
        try:
            return fetch(url)
        except HTTPStatusError as error:
            if attempt == 2 or error.status not in {429, 500, 502, 503, 504}:
                raise
            delay = retry_delay(error.retry_after, 2 ** (attempt + 1))
            if delay > deadline - time.monotonic():
                raise
            time.sleep(delay)


def stories():
    # Share a retry window across both mandatory pages within the cron shell timeout.
    deadline = time.monotonic() + 60
    page, _ = listing(HN, deadline)
    rows = parse(page).xpath("//tr[@class='athing submission']")
    if not rows:
        raise ValueError("HN front page contains no story rows")
    best_page, _ = listing(urljoin(HN, "best"), deadline)
    best_ids = set(parse(best_page).xpath("//tr[@class='athing submission']/@id"))
    if not best_ids:
        raise ValueError("HN Best contains no story rows")
    for row in rows:
        story_id = row.attrib["id"]
        if story_id not in best_ids:
            continue
        link = row.xpath(".//span[@class='titleline']/a[1]")[0]
        discussion = f"item?id={story_id}"
        details = row.getnext()
        yield {
            "title": link.text_content(),
            "url": urljoin(HN, link.attrib["href"]),
            "thread": urljoin(HN, discussion),
            "score": count(details.xpath("string(.//span[@class='score'])")),
            "comments": count(details.xpath("string(.//td[@class='subtext']/span/a[last()])")),
        }


def article(url):
    try:
        page, final_url = fetch(url)
        if url.startswith(HN + "item?"):
            text = parse(page).xpath("string(//div[contains(concat(' ', @class, ' '), ' toptext ')])")
            return excerpt(text, 4200) if text else None
        text = trafilatura.extract(page, url=final_url, include_comments=False, include_tables=False)
        return excerpt(text, 4200) if text else None
    except (OSError, ValueError, urllib3.exceptions.HTTPError):
        return None


def quotes(url):
    try:
        page, _ = fetch(url)
        comments = parse(page).xpath("//tr[td//td[@indent='0'] and contains(concat(' ', @class, ' '), ' comtr ')]//div[contains(concat(' ', @class, ' '), ' commtext ')]")
    except (OSError, ValueError, urllib3.exceptions.HTTPError):
        return []
    selected = []
    for comment in comments:
        for controls in comment.xpath(".//div[@class='reply']"):
            controls.drop_tree()
        text = " ".join(comment.text_content().split())
        if len(text) >= 40:
            selected.append(text)
        if len(selected) == 3:
            break
    return selected


def editorial_header(index, item):
    def url(text):
        return text.replace("(", "%28").replace(")", "%29")
    title = re.sub(r"([\\\[\]])", r"\\\1", item["title"])
    heading = f"### {index}. 🔧 [{title}]({url(item['url'])})"
    score = f"**SCORE ↑{item['score']} | [💬 {item['comments']}]({url(item['thread'])})**"
    return f"{heading}\n{score}"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--edition", action="store_true", help="Include ready-to-copy headings and compact editorial evidence")
    args = parser.parse_args()
    items = sorted(stories(), key=lambda s: s["score"], reverse=True)
    with ThreadPoolExecutor(max_workers=10) as pool:
        pending = [
            (pool.submit(article, item["url"]), pool.submit(quotes, item["thread"]))
            for item in items
        ]
        for index, (item, (article_task, quotes_task)) in enumerate(zip(items, pending), 1):
            item["article"] = article_task.result()
            item["quotes"] = quotes_task.result()
            record = ({"number": index, "title": item["title"], "article": excerpt(item["article"] or "", 2200),
                       "discussion": [excerpt(comment, 500) for comment in item["quotes"]]}
                      if args.edition else item)
            print(json.dumps(record, ensure_ascii=False), flush=True)

    if args.edition:
        print("\nЗаголовки и рейтинг для верстки:")
        for index, item in enumerate(items, 1):
            print(editorial_header(index, item))


if __name__ == "__main__":
    main()
