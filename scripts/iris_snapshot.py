"""Offline rehearsal: snapshot DB and quiescent file trees, verify, restore to a fresh directory."""
import argparse
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3

# Hash original records, including raw content blocks, tool calls and selected branches.
KEYS = {"sessions": "id", "messages": "id", "session_entries": "id",
        "session_leaf_selection": "session_id", "agent_events": "id",
        "channel_session_mappings": "source, external_chat_id"}


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            result.update(chunk)
    return result.hexdigest()


def read_db(path):
    return sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)


def inventory(path):
    with closing(read_db(path)) as db:
        db.execute("BEGIN")
        if db.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
            raise ValueError("SQLite integrity check failed")
        if db.execute("PRAGMA foreign_key_check").fetchone():
            raise ValueError("SQLite foreign key violation")
        records = {}
        for table, key in KEYS.items():
            checksum = hashlib.sha256()
            count = 0
            rows = db.execute(f"SELECT * FROM {table} ORDER BY {key}")
            columns = [column[0] for column in rows.description]
            for row in rows:
                checksum.update(json.dumps(row, ensure_ascii=False, separators=(",", ":")).encode())
                checksum.update(b"\n")
                count += 1
            records[table] = dict(rows=count, columns=columns, sha256=checksum.hexdigest())
        return dict(version=db.execute("PRAGMA user_version").fetchone()[0],
                    roles=dict(db.execute("SELECT role, count(*) FROM messages GROUP BY role")),
                    records=records)


def files(root):
    result = {}
    for path in sorted(root.rglob("*")):
        if path.is_symlink() or not (path.is_dir() or path.is_file()):
            raise ValueError(f"Unsupported path: {path}")
        if path.is_file():
            result[str(path.relative_to(root))] = [path.stat().st_size, digest(path)]
    return result


def snapshot(source, dest, trees):
    source = source.resolve(strict=True)
    dest = dest.resolve()
    for tree in trees:
        root = tree.resolve(strict=True)
        if not root.is_dir() or root in dest.parents or root in source.parents:
            raise ValueError("File trees must exclude the database and destination")
    dest.mkdir(mode=0o700, parents=True, exist_ok=False)
    data = dest / "data"
    data.mkdir()
    target = data / "agent.db"
    with closing(read_db(source)) as db, closing(sqlite3.connect(target)) as backup:
        db.backup(backup, pages=512)
        backup.execute("PRAGMA journal_mode=DELETE")
    history = inventory(target)
    origins = []
    for index, tree in enumerate(trees):
        before = files(tree)
        copy = data / f"tree-{index}"
        shutil.copytree(tree, copy, symlinks=True)
        if before != files(copy) or before != files(tree):
            raise ValueError("File tree changed during copy")
        origins.append(str(tree.resolve()))
    manifest = dict(format=1, history=history, trees=origins, files=files(data))
    # An interrupted directory has no completed manifest and cannot be restored.
    temp = dest / "manifest.tmp"
    temp.write_text(json.dumps(manifest, indent=2, ensure_ascii=False), encoding="utf-8")
    temp.rename(dest / "manifest.json")


def verify(source):
    manifest = json.loads((source / "manifest.json").read_text(encoding="utf-8"))
    data = source / "data"
    actual = files(data)
    if manifest["format"] != 1 or actual != manifest["files"]:
        changed = sorted(k for k in set(actual) | set(manifest["files"])
                         if actual.get(k) != manifest["files"].get(k))
        raise ValueError(f"Snapshot file mismatch ({len(changed)}): {changed[:5]}")
    if inventory(data / "agent.db") != manifest["history"]:
        raise ValueError("History mismatch")
    return manifest


def restore(source, dest):
    manifest = verify(source)
    if source.resolve() in dest.resolve().parents:
        raise ValueError("Restore outside snapshot")
    dest.mkdir(mode=0o700, parents=True, exist_ok=False)
    shutil.copytree(source / "data", dest / "data", symlinks=True)
    if (files(dest / "data") != manifest["files"]
            or inventory(dest / "data" / "agent.db") != manifest["history"]):
        raise ValueError("Restored data mismatch")


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    for action in ("snapshot", "verify", "restore", "compare"):
        sub = commands.add_parser(action)
        sub.add_argument("source", type=Path)
        if action != "verify":
            sub.add_argument("destination", type=Path)
        if action == "snapshot":
            sub.add_argument("--tree", action="append", type=Path, default=[])
    args = parser.parse_args()
    if args.action == "snapshot":
        snapshot(args.source, args.destination, args.tree)
    elif args.action == "restore":
        restore(args.source, args.destination)
    elif args.action == "compare":
        if verify(args.source)["history"]["records"] != inventory(args.destination)["records"]:
            raise ValueError("Original history changed")
    else:
        verify(args.source)
    print(args.action, "OK")


if __name__ == "__main__":
    main()
