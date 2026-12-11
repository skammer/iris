"""Fetch the reset tracker once and recover the last reported timestamp, read-only."""
from pathlib import Path
import sqlite3
import re
from urllib.request import Request, urlopen
import json

if __name__ == "__main__":
    path = Path.home() / ".config/iris/data/agent.db"
    with sqlite3.connect(path.as_uri() + "?mode=ro", uri=True) as db:
        last = db.execute("""select r.output,r.usage_json from cron_runs r join cron_jobs j on j.id=r.job_id
            where j.name='Codex reset check' and r.status='succeeded'
            order by r.finished_at desc limit 1""").fetchone()
    previous = None
    if last:
        previous = (json.loads(last[1] or "{}") or {}).get("source-reset-at")
        if not previous:
            match = re.search(r"Последний ресет:\s*([\d.]+, [\d:]+)", last[0] or "")
            previous = match[1] + " МСК" if match else None
    with urlopen(Request("https://codex-resets.com/index.md", headers={"User-Agent": "iris/0.1"}), timeout=15) as page:
        document = page.read(131072).decode()
    def section(title):
        match = re.search(r"(?ms)^## " + re.escape(title) + r"\s*\n(.*?)(?=^## |\Z)", document)
        return match[1].strip() if match else None
    latest, status = section("Latest Codex limit reset"), section("Current status")
    print(json.dumps({"previous": previous, "latest": latest, "status": status,
                      "fragment": document[:500] if not (latest and status) else None}, ensure_ascii=False))
