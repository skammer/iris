"""Log one eight-sensor observation per scheduled instant and return the comparison."""
import datetime as dt
import fcntl
import json
import math
import os
from pathlib import Path
import sys
from zoneinfo import ZoneInfo


def measure(value):
    if value.lower() in {"null", "unknown", "unavailable", "none"}:
        return None
    n = float(value)
    return n if math.isfinite(n) else None


def records(lines):
    for line in lines:
        try:
            yield json.loads(line)
        except ValueError:
            continue


def record(directory, reference, values, preview=False):
    when = dt.datetime.fromisoformat(reference.replace("Z", "+00:00")).astimezone(ZoneInfo("Europe/Moscow"))
    a, b, c, d, e, f, g, h = map(measure, values)
    if all(v is None for v in (a, b, c, d, e, f, g, h)):
        raise ValueError("No sensor measurements")
    def plant(soil, temperature, battery):
        return dict(soil_moisture_pct=soil, temperature_c=temperature, battery_pct=battery)
    sample = dict(timestamp=when.isoformat(), plants=dict(dratsena=plant(a,b,c), ficus=plant(d,e,f)),
                  climate=dict(temperature_c=g, humidity_pct=h))
    yesterday = directory / f"ha-report-{when.date() - dt.timedelta(days=1)}.jsonl"
    previous = None
    if yesterday.exists():
        with yesterday.open() as stream:
            for previous in records(stream):
                pass
    if preview:
        return {"current": sample, "previous": previous}
    directory.mkdir(parents=True, exist_ok=True)
    with (directory / f"ha-report-{when.date()}.jsonl").open("a+") as stream:
        fcntl.flock(stream, fcntl.LOCK_EX)
        stream.seek(0)
        existing = next((r for r in records(stream) if r.get("timestamp") == sample["timestamp"]), None)
        if existing is None:
            stream.write(json.dumps(sample) + "\n")
            stream.flush()
            os.fsync(stream.fileno())
    return {"current": existing or sample, "previous": previous}


if __name__ == "__main__":
    args = sys.argv[1:]
    preview = args[0] == "--preview"
    if preview:
        args = args[1:]
    print(json.dumps(record(Path.home() / "iris/ha-logs", args[0], args[1:], preview)))
