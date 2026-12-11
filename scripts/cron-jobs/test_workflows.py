import tempfile
import unittest
from pathlib import Path

import daily
import office


class WorkflowTests(unittest.TestCase):
    def test_midnight_and_checked_append(self):
        with tempfile.TemporaryDirectory() as work:
            time = "2026-12-10T21:00:00Z"
            note = daily.note_path(Path(work), time, "scheduled")
            self.assertEqual(note.stem, "2026-12-10")
            self.assertEqual(daily.note_path(Path(work), time, "manual").stem, "2026-12-11")
            sections = ["нет данных", "тихий день", "нет данных", "итог"]
            self.assertEqual(daily.save(note, time, daily.digest(""), sections), "created")
            self.assertEqual(daily.save(note, time, daily.digest(""), sections), "already saved")
            with self.assertRaises(ValueError):
                daily.save(note, "2026-12-11T00:00:00Z", daily.digest(""), sections)
            revision = daily.digest(note.read_text())
            self.assertEqual(daily.save(note, "2026-12-11T00:00:00Z", revision,
                                        ["-", "Новая деталь", "-", "-"]), "updated")
            self.assertEqual(note.read_text().count("Новая деталь"), 1)

    def test_office_preview_and_replay(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            values = ["39", "24", "70", "41", "25", "null", "23", "45"]
            first = office.record(root, "2026-12-10T06:00:00Z", values)
            self.assertIsNone(first["current"]["plants"]["ficus"]["battery_pct"])
            result = office.record(root, "2026-12-11T06:00:00Z", values, preview=True)
            self.assertEqual(result["previous"], first["current"])
            self.assertFalse((root / "ha-report-2026-12-11.jsonl").exists())
            self.assertEqual(first, office.record(root, "2026-12-10T06:00:00Z", values))
            self.assertEqual(len(next(root.glob("*.jsonl")).read_text().splitlines()), 1)
