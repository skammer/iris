import os
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path
from iris2_prepare import prepare
from iris2_activate import activate
RES = Path(__file__).resolve().parents[1] / "resources/iris2"
sys.path.insert(0,str(RES))
from workspace import handle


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

    def call(self,action,**kw):
        return handle(self.root,dict(action=action,**kw))

    def test_import(self):
        self.assertIn("knowledge/import/test.md",self.call("list"))
        self.assertFalse(self.call("search",query="идея"))
        self.assertTrue(self.call("search",query="идея",**{"include-drafts":True}))
        for _ in range(2):
            activate(self.db,True)
        self.assertEqual(self.db.execute("select count(*) from cron_jobs").fetchone()[0],5)

    def test_notes(self):
        note = "projects/театр.md"
        rev = self.call("write",path=note,content="классика")
        self.assertEqual(rev,self.call("write",path=note,content="классика"))
        (self.root/"memory"/note).write_text("ручная правка")
        self.call("write",path=note,content="новое")
        self.assertIn("Preserve manual",self.call("history",path=note))
        self.call("restore",path=note,revision=rev)
        self.assertEqual("классика",self.call("read",path=note))
        self.call("archive",path=note)
        self.assertNotIn(note,self.call("list"))
        os.symlink(self.root,self.root/"memory/link")
        for path in ["../bad.md","link/bad.md","/bad.md",".git/config.md"]:
            with self.assertRaises(ValueError):
                self.call("write",path=path,content="x")

    @unittest.skipUnless(hasattr(sqlite3.Connection,"setlimit"),"Requires Python 3.11")
    def test_data(self):
        self.call("sql_execute",sql="create table if not exists t(k text primary key)")
        for _ in range(2):
            self.call("sql_execute",sql="insert into t values(?) on conflict do nothing",params=["театр"])
        with self.assertRaises(ValueError):
            self.call("sql_execute",sql="with recursive c(n) as (values(1) union all select n+1 from c where n<102) insert into t select n from c returning k")
        self.assertEqual(self.call("sql_query",sql="select * from t")["rows"],[("театр",)])
        for sql in ["attach ':memory:' as x","drop table t","delete from t","pragma journal_mode=off"]:
            with self.assertRaises(sqlite3.Error):
                self.call("sql_execute",sql=sql)
        with self.assertRaises(sqlite3.Error):
            self.call("sql_query",sql="update t set k='x'")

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
