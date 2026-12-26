"""Offline schema and Hermes sleep-query tests. No credentials or database needed."""
from datetime import date, datetime
import importlib.util
from pathlib import Path
import unittest
from unittest.mock import Mock

ROOT = Path(__file__).resolve().parents[1]
path = ROOT / 'skills/dayflow/scripts/tasks.py'
spec = importlib.util.spec_from_file_location('dayflow_sleep_tasks', path)
tasks = importlib.util.module_from_spec(spec)
spec.loader.exec_module(tasks)


class SleepSkillTest(unittest.TestCase):
    def test_init_and_migration_create_the_same_sleep_tables_without_touching_history(self):
        schema = ROOT / 'database/schema.sql'
        self.assertEqual(schema.read_bytes(), (tasks.ROOT / 'references/schema.sql').read_bytes())
        cursor = Mock()
        tasks.apply_schema(cursor, ROOT / 'database/migrations/007_sleep.sql')
        migration = [call.args[0] for call in cursor.execute.call_args_list]
        tables = ['la_sleep_sessions', 'la_sleep_epochs', 'la_sleep_recovery']
        self.assertEqual([sql.split(' (')[0] for sql in migration],
                         [f'CREATE TABLE IF NOT EXISTS {name}' for name in tables])
        self.assertIn('PRIMARY KEY (session_id, start_ms)', migration[1])
        self.assertIn('session_id CHAR(36) PRIMARY KEY', migration[2])
        for statement in migration[1:]:
            self.assertIn('FOREIGN KEY (session_id) REFERENCES la_sleep_sessions(id)', statement)
        cursor.reset_mock()
        tasks.apply_schema(cursor, schema)
        self.assertEqual([call.args[0] for call in cursor.execute.call_args_list][-3:], migration)

    def test_sleep_by_shanghai_wake_day_keeps_failed_attempts_and_separate_window_counts(self):
        day = date(2026, 12, 31)
        cursor = Mock()
        row = dict(id='first', started_at=datetime(2026, 12, 30, 15, 59),
                   ended_at=datetime(2026, 12, 30, 16, 5), sleep_start=None, wake_at=None,
                   valid=0, wake_date=day)
        valid = dict(row, id='second', valid=1, sleep_start=datetime(2026, 12, 30, 16, 10),
                     started_at=datetime(2026, 12, 30, 16, 8), wake_at=datetime(2026, 12, 30, 23),
                     ended_at=datetime(2026, 12, 30, 23, 1))
        cursor.fetchall.side_effect = [[row, valid], [
            dict(session_id='second', stage='sleep', windows_count=810),
            dict(session_id='second', stage='unknown', windows_count=2)]]
        first, second = tasks.sleep_sessions(cursor, day)
        self.assertIs(first['valid'], False)
        self.assertIsNone(first['wake_at'])
        self.assertEqual(first['stage_windows'], {})
        self.assertEqual(first['started_at'], '2026-12-30T23:59:00+08:00')
        self.assertEqual(second['sleep_start'], '2026-12-31T00:10:00+08:00')
        self.assertEqual(second['wake_at'], '2026-12-31T07:00:00+08:00')
        self.assertEqual(second['stage_windows'], {'sleep': 810, 'unknown': 2})
        for call in cursor.execute.call_args_list:
            query, values = call.args
            self.assertTrue(query.startswith('SELECT '))
            self.assertIn('wake_date=%s', query)
            self.assertEqual(values, (day,))

    def test_empty_day_and_invalid_dates(self):
        cursor = Mock()
        cursor.fetchall.return_value = []
        self.assertEqual(tasks.sleep_sessions(cursor, tasks.calendar_day('2024-02-29')), [])
        self.assertEqual(cursor.execute.call_count, 1)
        for value in ('2026-02-29', '20260101', '2026-W01-1', '2026-01-02; DELETE'):
            with self.subTest(value=value), self.assertRaises(ValueError):
                tasks.calendar_day(value)


if __name__ == '__main__':
    unittest.main()
