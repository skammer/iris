from pathlib import Path
import sqlite3
import tempfile
import unittest

import iris_snapshot as backup


class Rehearsal(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.path = self.root / "agent.db"
        self.snap = self.root / "snapshot"
        self.memory = self.root / "memory"
        self.memory.mkdir()
        (self.memory / "USER.md").write_text("Пример", encoding="utf-8")
        self.db = sqlite3.connect(self.path)
        self.addCleanup(self.db.close)
        self.db.execute("PRAGMA journal_mode=WAL")
        baseline = (Path(__file__).resolve().parents[1] /
                    "resources/agent/persistence/sqlite/migrations/001-baseline.up.sql")
        self.db.executescript(baseline.read_text())
        self.db.execute("INSERT INTO sessions(id,created_at) VALUES ('s','2026')")
        self.db.execute("INSERT INTO messages(session_id,role,content,created_at) VALUES ('s','user','театр','2026')")
        self.db.commit()

    def test_wal_restore_and_history_comparison(self):
        backup.snapshot(self.path, self.snap, [self.memory])
        self.assertEqual({"user": 1}, backup.verify(self.snap)["history"]["roles"])
        restored = self.root / "restored"
        backup.restore(self.snap, restored)
        self.assertEqual("Пример", (restored / "data/tree-0/USER.md").read_text())
        with self.assertRaises(FileExistsError):
            backup.restore(self.snap, restored)
        history = backup.inventory(restored / "data/agent.db")
        self.assertEqual(history, backup.inventory(self.path))
        self.db.execute("UPDATE messages SET content='changed'")
        self.db.commit()
        self.assertNotEqual(history["records"], backup.inventory(self.path)["records"])

    def test_corruption_and_incomplete_snapshot(self):
        backup.snapshot(self.path, self.snap, [self.memory])
        (self.snap / "data/tree-0/USER.md").write_text("modified")
        with self.assertRaises(ValueError):
            backup.restore(self.snap, self.root / "bad")
        self.assertFalse((self.root / "bad").exists())
        (self.snap / "manifest.json").unlink()
        with self.assertRaises(FileNotFoundError):
            backup.verify(self.snap)

    def test_no_recursive_or_symlink_copy(self):
        with self.assertRaises(ValueError):
            backup.snapshot(self.path, self.snap, [self.root])
        (self.memory / "other").symlink_to(self.path)
        with self.assertRaises(ValueError):
            backup.snapshot(self.path, self.snap, [self.memory])
        self.assertFalse((self.snap / "manifest.json").exists())
