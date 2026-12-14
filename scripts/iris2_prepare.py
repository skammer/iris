"""One-way, non-destructive import into a fresh private workspace. Runs offline."""
import argparse
import contextlib
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import tempfile


def private_route(db):
    rows = db.execute("""SELECT external_chat_id, json_extract(metadata_json,'$.chat.id')
        FROM channel_session_mappings WHERE source='telegram' AND external_chat_id LIKE 'bot:%'
        AND json_extract(metadata_json,'$.chat.type')='private'
        AND json_extract(metadata_json,'$.chat.thread-id') IS NULL""").fetchall()
    if len(rows) != 1 or not str(rows[0][1]).isdigit() or rows[0][0].split(":")[2:] != [str(rows[0][1])]:
        raise ValueError("Expected one verified private bot conversation")
    return rows[0]


def prepare(db, old, config, dest, resources):
    route, owner = private_route(db)
    if dest.exists():
        raise FileExistsError(dest)
    dest.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
        stage = Path(tmp) / "workspace"
        memory = stage / "memory"
        for folder in ["interests", "projects", "people", "knowledge", "journal", "inbox", "archive"]:
            (memory / folder).mkdir(parents=True)
        for folder in ["scripts", "projects", "workflows", "data", "reports", "downloads", "prompts"]:
            (stage / folder).mkdir()
        for f in resources.glob("*.md"):
            shutil.copyfile(f, stage / "prompts" / f.name)
        sources = {}
        for f in sorted(old.rglob("*.md")):
            rel = f.relative_to(old)
            if any(p.startswith(".") for p in rel.parts):
                continue
            if f.resolve() != f.absolute():
                raise ValueError("Symlink in memory")
            raw = f.read_bytes()
            row = db.execute("SELECT iris_status,iris_scope FROM vault_note_index WHERE path=?", (str(f),)).fetchone()
            status, scope = row or (None, None)
            section = "knowledge"
            if "rejected" in rel.parts or status in ("rejected","superseded") or "archive" in rel.parts:
                section = "archive"
            elif ("inbox" in rel.parts or status != "approved" or scope not in ("global", "agent")):
                section = "inbox"
            target = memory / section / "import" / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(raw)
            if target.read_bytes() != raw:
                raise ValueError("Copy mismatch")
            sources[str(target.relative_to(memory))] = hashlib.sha256(raw).hexdigest()
        for uid, body in db.execute("SELECT id,proposed_content FROM memory_note_updates WHERE status='pending'"):
            target = memory / "inbox" / ("proposal-" + hashlib.sha256(uid.encode()).hexdigest() + ".md")
            target.write_text(body)
        for name in ("USER.md", "MEMORY.md"):
            f = config / name
            if f.is_file():
                shutil.copyfile(f, memory / name)
            else:
                (memory / name).write_text("# " + name[:-3] + "\n")
        (memory / "NOW.md").write_text("# Текущие поручения\n")
        (memory / "interests/culture.md").write_text(
            "# Афиша\nСледить за выставками, театром и концертами в Москве, Петербурге и ближнем зарубежье. Конкретные жанры пока не уточнены.\n")
        (stage / "import.json").write_text(json.dumps(dict(route=route, files=sources), indent=2))
        for args in (["init", "-q"], ["add", "."], ["commit", "--allow-empty", "-qm", "Import original Iris memory"]):
            subprocess.run(["git", "-c", "core.hooksPath=/dev/null", "-c", "user.name=Iris",
                            "-c", "user.email=iris@localhost", *args], cwd=memory, check=True)
        shutil.copyfile(resources / "workspace.py", stage / "scripts/workspace.py")
        shutil.copyfile(resources / "workspace.mjs", stage / "scripts/workspace.mjs")
        shutil.copyfile(resources / "culture.py",stage / "scripts/culture.py")
        if (resources / "calendar.wasm").is_file():
            (stage / "wasm").mkdir()
            (stage / "outputs/user-sql").mkdir(parents=True)
            shutil.copyfile(resources / "calendar.wasm",stage / "wasm/calendar.wasm")
            shutil.copyfile(resources / "calendar.toml",stage / "workflows/calendar.toml")
            shutil.copyfile(resources / "vetka.toml",stage / "vetka.toml")
            sql_key = hashlib.sha256(b"iris-culture").hexdigest()
            (stage / "outputs/user-sql" / (sql_key+".db")).symlink_to("../../data/workspace.db")
        overlay = (resources / "iris2.edn").read_text().replace("__ROOT__",json.dumps(str(dest.resolve())))
        overlay = overlay.replace("__ROUTE__",json.dumps(route)).replace("__OWNER__",str(int(owner)))
        (stage / "iris2.edn").write_text(overlay)
        with contextlib.closing(sqlite3.connect(stage / "data/workspace.db")) as data:
            data.execute("PRAGMA journal_mode=WAL")
            data.executescript((resources / "workspace.sql").read_text())
        stage.rename(dest)
        print("Verified imported Markdown:", len(sources))
    return owner


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ["db", "old", "config", "dest", "resources"]:
        parser.add_argument(key, type=Path)
    opts = parser.parse_args()
    with sqlite3.connect(opts.db.resolve().as_uri() + "?mode=ro", uri=True) as db:
        prepare(db, opts.old.resolve(), opts.config, opts.dest, opts.resources)
