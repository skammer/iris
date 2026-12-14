"""Private Iris workspace protocol. Read a single JSON request on stdin."""
import contextlib
import fcntl
import json
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import sys
import tempfile
import time

MAX_BYTES = 131072


def run(root, *args):
    return subprocess.run(args, cwd=root, check=True, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, timeout=10, text=True,
                          env={"PATH":os.environ["PATH"],"GIT_LITERAL_PATHSPECS":"1","LANG":"C.UTF-8"}).stdout


def git(root, *args):
    if not (root / ".git").is_dir() or (root / ".git").is_symlink():
        raise ValueError("Missing private memory repository")
    return run(root, "git", "-c", "core.hooksPath=/dev/null", "-c", "user.name=Iris",
               "-c", "user.email=iris@localhost", *args)


def note_path(root, name):
    parts = name.split("/")
    if not name.endswith(".md") or any(not p or p.startswith(".") or "\\" in p for p in parts):
        raise ValueError("Use a relative Markdown path")
    path = root
    for part in parts:
        path = path / part
        if path.is_symlink():
            raise ValueError("Symlink rejected")
    return path


def atomic(path, content):
    if len(content.encode()) > MAX_BYTES:
        raise ValueError("Note too large")
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile("w", dir=path.parent, delete=False, encoding="utf-8") as f:
        try:
            f.write(content)
            f.flush()
            os.fsync(f.fileno())
            os.replace(f.name, path)
        finally:
            Path(f.name).unlink(missing_ok=True)


def sql(root, req):
    # The authorizer runs inside SQLite even for nested statements and CTEs.
    write = req["action"] == "sql_execute"
    dbfile = root / "data" / "workspace.db"
    if dbfile.is_symlink() or dbfile.parent.is_symlink():
        raise ValueError("Invalid database path")
    allowed = {sqlite3.SQLITE_SELECT, sqlite3.SQLITE_READ, sqlite3.SQLITE_FUNCTION, sqlite3.SQLITE_RECURSIVE}
    if write:
        allowed.update({sqlite3.SQLITE_INSERT, sqlite3.SQLITE_UPDATE, sqlite3.SQLITE_CREATE_TABLE,
                        sqlite3.SQLITE_CREATE_INDEX, sqlite3.SQLITE_REINDEX})
    def authorize(op, arg, detail, database, trigger):
        if (op not in allowed or database not in (None, "main")
                or (op == sqlite3.SQLITE_FUNCTION and (detail or "").lower() in
                    {"load_extension", "writefile", "readfile", "fts3_tokenizer"})):
            return sqlite3.SQLITE_DENY
        return sqlite3.SQLITE_OK
    with contextlib.closing(sqlite3.connect(dbfile, timeout=3)) as db:
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("PRAGMA max_page_count=131072")
        db.setlimit(sqlite3.SQLITE_LIMIT_LENGTH, MAX_BYTES)
        db.setlimit(sqlite3.SQLITE_LIMIT_SQL_LENGTH, 32768)
        end = time.monotonic() + 4
        db.set_progress_handler(lambda: time.monotonic() > end, 1000)
        with db:
            db.execute("BEGIN IMMEDIATE" if write else "BEGIN")
            db.set_authorizer(authorize)
            try:
                cur = db.execute(req["sql"], req.get("params", []))
                result = {"columns": [c[0] for c in cur.description or []], "rows": []}
                size = 0
                for row in cur:
                    size += len(json.dumps(row, ensure_ascii=False).encode())
                    if len(result["rows"]) >= 100 or size > MAX_BYTES:
                        raise ValueError("Use LIMIT and narrower columns")
                    result["rows"].append(row)
                result["changed"] = db.total_changes
                return result
            finally:
                db.set_authorizer(None)


def handle(root, req):
    action = req["action"]
    if action in ("sql_query", "sql_execute"):
        return sql(root, req)
    memory = root / "memory"
    if memory.is_symlink():
        raise ValueError("Invalid memory root")
    if action in ("list", "search"):
        needle = req.get("query", "").casefold()
        matches = []
        for f in sorted(memory.rglob("*.md")):
            name = f.relative_to(memory).as_posix()
            if name.startswith((".", "archive/", "inbox/")) and not req.get("include-drafts"):
                continue
            if f.is_symlink() or not f.is_file() or f.stat().st_size > MAX_BYTES:
                continue
            if action == "list":
                matches.append(name)
            else:
                for line in f.read_text().splitlines():
                    if needle and needle in line.casefold():
                        matches.append([name, line[:500]])
                        break
            if len(matches) >= 300:
                break
        return matches
    path = note_path(memory, req["path"])
    name = path.relative_to(memory).as_posix()
    if action == "read":
        if path.stat().st_size > MAX_BYTES:
            raise ValueError("Note too large")
        return path.read_text()
    if action == "diff":
        return git(memory, "diff", "HEAD", "--", name)[:MAX_BYTES]
    if action == "history":
        return git(memory, "log", "-20", "--format=%H %cI %s", "--", name)
    git(memory, "rev-parse", "HEAD")
    with (root / ".notes.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if action == "archive":
            dest = note_path(memory, "archive/" + name)
            if dest.exists():
                raise ValueError("Archive already exists")
            dest.parent.mkdir(parents=True, exist_ok=True)
            path.rename(dest)
            paths = [name, "archive/" + name]
        elif action in ("write", "restore"):
            if action == "restore":
                rev = req["revision"]
                if not re.fullmatch("[a-f0-9]{40}", rev):
                    raise ValueError("Expected Git commit")
                content = git(memory, "show", rev + ":" + name)
            else:
                content = req["content"]
            if not content.strip():
                raise ValueError("Empty note")
            if path.exists() and path.read_text() != content:
                git(memory, "add", "--", name)
                if git(memory, "diff", "--cached", "--name-only", "--", name):
                    git(memory, "commit", "-qm", "Preserve manual changes", "--", name)
            atomic(path, content)
            paths = [name]
        else:
            raise ValueError("Unknown action")
        git(memory, "add", "-A", "--", *paths)
        if git(memory, "diff", "--cached", "--name-only", "--", *paths):
            git(memory, "commit", "-qm", "Iris " + action + " " + name, "--", *paths)
        return git(memory, "rev-parse", "HEAD").strip()


if __name__ == "__main__":
    os.umask(0o077)
    try:
        print(json.dumps(handle(Path(sys.argv[1]), json.load(sys.stdin)), ensure_ascii=False))
    except (OSError, ValueError, KeyError, TypeError, sqlite3.Error, subprocess.SubprocessError) as error:
        print(str(error)[:500], file=sys.stderr)
        sys.exit(1)
