import os
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path
from iris2_prepare import prepare
from iris2_activate import activate
RES = Path(__file__).resolve().parents[1] / "ops/iris2"
sys.path.insert(0,str(RES))



class Workspace(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        base = Path(tmp.name).resolve()
        old = base / "old"
        old.mkdir()
        (old/"test.md").write_text("проба")
        db = self.db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.executescript("""
        create table vault_note_index (path,iris_status,iris_scope);
        create table memory_note_updates(id,status,proposed_content);
        insert into memory_note_updates values('a','pending','идея');
        create table channel_session_mappings(source, external_chat_id,metadata_json);
        insert into channel_session_mappings values('telegram','bot:7:8','{"chat":{"id":8,"type":"private"}}');
        create table cron_jobs(id primary key, name,prompt,schedule_json,timezone,status,notification_json,
           tool_profile,next_run_at,created_by,created_at,updated_at,revision default 1);
        """)
        db.execute("insert into vault_note_index values(?,'approved','global')",(str(old/'test.md'),))
        db.commit()
        self.root = base/"workspace"
        prepare(db, old, base, self.root, RES)

    def test_import(self):
        self.assertTrue((self.root/"memory/knowledge/import/test.md").is_file())
        self.assertTrue(list((self.root/"memory/inbox").glob("proposal-*.md")))
        for _ in range(2):
            activate(self.db,True)
        self.assertEqual(self.db.execute("select count(*) from cron_jobs").fetchone()[0],5)

    def test_calendar(self):
        from culture import collect
        with sqlite3.connect(self.root/"data/workspace.db") as data:
            page = ('<article data-event-kind="concert"><time datetime="2027-01-10T18:00:00+03:00">'
                    '</time><h2 class="_title">Концерт</h2><button data-epts-event-id="17"></button></article>')
            for _ in range(2):
                self.assertEqual(1,collect(data,lambda:page))
            first = data.execute("select signature from culture_events").fetchone()
            collect(data,lambda:page.replace("18:00","19:00"))
            with self.assertRaises(RuntimeError):
                collect(data,lambda:"unavailable")
            self.assertNotEqual(first,data.execute("select signature from culture_events").fetchone())
            self.assertEqual((1,),data.execute("select count(*) from culture_events").fetchone())
            self.assertTrue(data.execute("select error from culture_sources").fetchone()[0])

    def test_receipts(self):
        from culture import receipts
        work = self.root/'data/workspace.db'
        agent = self.root/'test.db'
        with sqlite3.connect(agent) as db:
            db.executescript("""
              create table cron_runs(job_id,status,notification_status,notification_json,finished_at);
              insert into cron_runs values('iris2-culture','succeeded','unknown','{"content":"https://example.org/e"}','2026-01-01');
            """)
        with sqlite3.connect(work) as data:
            data.execute("""insert into culture_events(url,city,title,starts,checked_at,signature,source)
                         values('https://example.org/e','Москва','Театр',1,1,'v1','source')""")
            data.commit()
            receipts(agent,work)
            self.assertEqual(0,data.execute("select count(*) from culture_sent").fetchone()[0])
            db.execute("update cron_runs set notification_status='succeeded'")
            db.commit()
            receipts(agent,work)
            receipts(agent,work)
            self.assertEqual([("v1",)],data.execute("select signature from culture_sent").fetchall())

    def test_timezones(self):
        from culture import opera,exhibitions
        from datetime import datetime,timezone
        theatre = '<a href="https://www.opera.am/public/en/details/7/Title" aria-label="Dance — 30.12.2026 19:00">'
        row = next(opera(theatre))
        self.assertEqual(datetime.fromtimestamp(row[4],timezone.utc).hour,15)
        show = ('<div class="gim-slide-text"><div class="gim-slide-text__type">Выставка</div>'
                '<div class="gim-slide-text__date">11 ноября 2026 года — 15 февраля 2027 года</div>'
                '<a href="/shows/1/">Часы</a></div>')
        row = next(exhibitions(show))
        self.assertEqual(datetime.fromtimestamp(row[-1],timezone.utc).isoformat(),"2027-02-15T20:59:59+00:00")
        self.assertEqual([],list(exhibitions(show.replace('/shows/','https://invalid.example/shows/'))))

    def test_explicit_private_link(self):
        from iris2_history import link
        self.db.executescript("""
        create table sessions(id,kind,metadata_json);
        insert into sessions values ('web','chat',null),('p','chat','{"project-id":"1"}'),
            ('g','chat',null),('c','cron',null),('legacy','chat','{"telegram-previous-session-id":"g"}');
        alter table channel_session_mappings add column session_id;
        insert into channel_session_mappings values('telegram','bot:7:-1','{}','g');
        create table chat_requests(session_id,request_id);
        create table conversation_sessions(session_id primary key,route,origin);
        """)
        for blocked in ("g","p","c","legacy","missing"):
            with self.assertRaises(ValueError):
                link(self.db,blocked)
        self.assertEqual(1,link(self.db,"web"))
        self.assertEqual(0,link(self.db,"web"))
        self.assertEqual(1,link(self.db,"web",True))
        self.assertEqual(0,link(self.db,"web",True))

    def test_legacy_receipts(self):
        from iris2_history import import_receipts
        self.db.executescript("""
        create table conversation_sessions(route);
        create table chat_requests(request_id);
        create table channel_inbox(source);
        create table telegram_outbox(bot_id);
        insert into channel_inbox values('telegram:7');
        insert into chat_requests values('telegram:7:1');
        create table cron_runs(id,status,notification_status,notification_json,finished_at);
        create table conversation_reports(run_id unique,route,content,delivered_at);
        """)
        import json
        for n,(recipient,status,topic) in enumerate([(8,'succeeded',None),(9,'succeeded',None),
                                                   (8,'unknown',None),(8,'succeeded',1)]):
            target = {"adapter":"telegram","recipient":recipient,"thread-id":topic}
            self.db.execute("insert into cron_runs values(?,'succeeded',?,?,'2026')",
                            (n,status,json.dumps(dict(content="report",target=target))))
        self.db.commit()
        self.assertEqual(1,import_receipts(self.db))
        self.assertEqual(1,import_receipts(self.db,True))
        self.assertEqual(0,import_receipts(self.db,True))
        self.db.execute("insert into telegram_outbox values('10')")
        self.db.commit()
        with self.assertRaises(ValueError):
            import_receipts(self.db,True)

    @unittest.skipUnless(os.environ.get("IRIS_JAR"),"Needs built Iris jar")
    def test_links(self):
        from iris2_links import repair
        import hashlib,json
        original="knowledge/import/test.md"
        second="inbox/import/another.md"
        body="[note](another.md#test)"
        for name,value in [(original,body),(second,"note")]:
            f=self.root/"memory"/name
            f.parent.mkdir(exist_ok=True,parents=True)
            f.write_text(value)
        paths={name:hashlib.sha256((self.root/'memory'/name).read_bytes()).hexdigest() for name in [original,second]}
        (self.root/'import.json').write_text(json.dumps(dict(files=paths)))
        self.assertEqual(1,repair(self.root,True)["saved"])
        self.assertEqual("[note](../../inbox/import/another.md#test)",(self.root/"memory"/original).read_text())
        self.assertEqual({"valid":1},repair(self.root,True))
