"""Private audit of legacy lanes. Link a named personal session only by explicit owner decision."""
import argparse
import json
from pathlib import Path
import sqlite3

from iris2_prepare import private_route


def audit(db):
    result = {}
    for key,query in {
        "legacy_mappings":"""SELECT session_id FROM channel_session_mappings
            WHERE source='telegram' AND external_chat_id NOT LIKE 'bot:%'""",
        "unassigned_telegram":"""SELECT DISTINCT r.session_id FROM chat_requests r
            LEFT JOIN conversation_sessions c ON r.session_id=c.session_id
            WHERE r.request_id LIKE 'telegram:%' AND c.session_id IS NULL""",
        "unattributed_deliveries":"""SELECT id FROM cron_runs WHERE notification_status='succeeded'
            AND json_extract(notification_json,'$.route') IS NULL
            AND NOT EXISTS (SELECT 1 FROM conversation_reports WHERE run_id=cron_runs.id)""",
        "explicit_links":"""SELECT session_id FROM conversation_sessions WHERE origin='owner'"""
    }.items():
        result[key] = sorted(row[0] for row in db.execute(query))
    return result


def import_receipts(db, commit=False):
    """Project exact private Telegram recipients only in a single-bot installation."""
    with db:
        db.execute("BEGIN IMMEDIATE")
        route,owner = private_route(db)
        bot = route.split(":")[1]
        known = {str(r[0]) for r in db.execute("""SELECT DISTINCT substr(source,10) FROM channel_inbox
            WHERE source GLOB 'telegram:[0-9]*' UNION SELECT DISTINCT bot_id FROM telegram_outbox
            UNION SELECT DISTINCT substr(request_id,10,instr(substr(request_id,10),':')-1)
            FROM chat_requests WHERE request_id GLOB 'telegram:[0-9]*:*'""")}
        known.update(r[0].split(":")[1] for r in db.execute(
            "SELECT DISTINCT route FROM conversation_sessions WHERE route LIKE 'bot:%'"))
        if not bot.isdigit() or known != {bot}:
            raise ValueError("Multiple or ambiguous bot identities")
        n = db.execute("""INSERT INTO conversation_reports(run_id,route,content,delivered_at)
            SELECT id,?,json_extract(notification_json,'$.content'),finished_at FROM cron_runs
            WHERE notification_status='succeeded' AND finished_at IS NOT NULL
              AND json_type(notification_json,'$.content')='text'
              AND json_extract(notification_json,'$.route') IS NULL
              AND json_extract(notification_json,'$.target.adapter')='telegram'
              AND CAST(json_extract(notification_json,'$.target.recipient') AS TEXT)=?
              AND json_extract(notification_json,'$.target.thread-id') IS NULL
              AND json_extract(notification_json,'$.target.thread_id') IS NULL
              AND NOT EXISTS (SELECT 1 FROM conversation_reports WHERE run_id=cron_runs.id)
            ORDER BY finished_at,id""",(route,str(owner))).rowcount
        if not commit:
            db.rollback()
        return n


def link(db, sid, remove=False):
    with db:
        db.execute("BEGIN IMMEDIATE")
        route,_ = private_route(db)
        if remove:
            return db.execute("""DELETE FROM conversation_sessions
                              WHERE session_id=? AND route=? AND origin='owner'""",(sid,route)).rowcount
        candidate = db.execute("""SELECT 1 FROM sessions s WHERE s.id=? AND s.kind='chat'
            AND json_extract(s.metadata_json,'$.project-id') IS NULL
            AND json_extract(s.metadata_json,'$.telegram-previous-session-id') IS NULL
            AND NOT EXISTS (SELECT 1 FROM channel_session_mappings WHERE session_id=s.id)
            AND NOT EXISTS (SELECT 1 FROM chat_requests WHERE session_id=s.id AND request_id LIKE 'telegram:%')
            AND NOT EXISTS (SELECT 1 FROM conversation_sessions WHERE session_id=s.id AND
                            (route<>? OR origin<>'owner'))""",(sid,route)).fetchone()
        if not candidate:
            raise ValueError("Expected standalone personal session without a project, channel or ancestor")
        return db.execute("""INSERT INTO conversation_sessions(session_id,route,origin)
                          VALUES(?,?,'owner') ON CONFLICT(session_id) DO NOTHING""",(sid,route)).rowcount


if __name__ == "__main__":
    cli=argparse.ArgumentParser(description=__doc__)
    cli.add_argument('database',type=Path)
    opt=cli.add_mutually_exclusive_group()
    opt.add_argument('--link-personal')
    opt.add_argument('--unlink-personal')
    opt.add_argument('--check-receipts',action='store_true')
    opt.add_argument('--import-receipts',action='store_true')
    args=cli.parse_args()
    sid=args.link_personal or args.unlink_personal
    with sqlite3.connect(args.database.resolve().as_uri()+'?mode='+('rw' if sid or args.import_receipts or args.check_receipts else 'ro'),uri=True) as db:
        if args.import_receipts or args.check_receipts:
            print("Projected receipts",import_receipts(db,args.import_receipts))
        elif sid:
            print("Changed",link(db,sid,bool(args.unlink_personal)))
        else:
            print(json.dumps(audit(db),indent=2))
