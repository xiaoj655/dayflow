"""Exercise the read-only trend queries with synthetic records in memory."""
from datetime import date, datetime, timedelta
import importlib.util
import json
from pathlib import Path
import sqlite3
import unittest
from unittest.mock import patch

path = Path(__file__).resolve().parents[1] / 'skills/dayflow/scripts/tasks.py'
spec = importlib.util.spec_from_file_location('dayflow_trend_tasks', path)
tasks = importlib.util.module_from_spec(spec)
spec.loader.exec_module(tasks)


class TrendCursor:
    """Adapt placeholders and dates to match the driver's UTC DictCursor."""

    def __init__(self):
        self.db = sqlite3.connect(':memory:')
        self.db.row_factory = sqlite3.Row
        self.db.executescript('''
            CREATE TABLE la_sleep_sessions (id, wake_date, started_at, sleep_start, wake_at,
                sleep_seconds, awake_seconds, night_hr, valid);
            CREATE TABLE la_sleep_recovery (session_id, level, baseline_nights, details);
            CREATE TABLE la_focus_sessions (started_at, actual_seconds, status, kind);
        ''')

    def execute(self, query, values):
        assert query.startswith('SELECT ')
        self.result = self.db.execute(query.replace('%s', '?'), tuple(map(str, values)))

    def fetchall(self):
        for row in self.result:
            record = dict(row)
            for field in ('started_at', 'wake_at', 'sleep_start'):
                if field in record:
                    record[field] = datetime.fromisoformat(record[field])
            if 'wake_date' in record:
                record['wake_date'] = date.fromisoformat(record['wake_date'])
            yield record


class SleepTrendsTest(unittest.TestCase):
    day = date(2026, 12, 31)

    def setUp(self):
        self.cursor = TrendCursor()
        self.addCleanup(self.cursor.db.close)

    def sleep(self, day, seconds=25000, onset=-10, valid=True, name='main'):
        midnight = datetime.combine(day, datetime.min.time()) - timedelta(hours=8)
        start = midnight + timedelta(minutes=onset)
        wake = midnight + timedelta(hours=8)
        self.cursor.db.execute('INSERT INTO la_sleep_sessions VALUES (?,?,?,?,?,?,?,?,?)',
                               (name, str(day), str(start), str(start), str(wake), seconds, 300, 58, valid))
        return wake

    def focus(self, at, seconds=180, status='completed', kind='focus'):
        self.cursor.db.execute('INSERT INTO la_focus_sessions VALUES (?,?,?,?)',
                               (str(at), seconds, status, kind))

    def test_recovery_uses_longest_valid_night_and_never_substitutes_another_assessment(self):
        self.sleep(self.day, seconds=28000, valid=False, name='invalid')
        self.sleep(self.day, seconds=15000, name='short')
        self.sleep(self.day)
        self.cursor.db.execute("INSERT INTO la_sleep_recovery VALUES ('short','low',10,'{}')")
        self.assertIsNone(tasks.recovery(self.cursor, self.day))
        details = {'sleepDeltaSeconds': -300, 'hrDelta': None, 'flags': []}
        self.cursor.db.execute("INSERT INTO la_sleep_recovery VALUES ('main','stable',11,?)",
                               (json.dumps(details),))
        self.assertEqual(tasks.recovery(self.cursor, self.day), {
            'wake_date': self.day, 'session_id': 'main', 'level': 'stable',
            'baseline_nights': 11, 'details': details})

    def test_focus_includes_wake_and_excludes_next_onset_rest_short_and_pre_wake(self):
        wake = self.sleep(self.day)
        self.sleep(self.day + timedelta(days=1), onset=-60, name='next')
        self.focus(wake - timedelta(seconds=1))
        self.focus(wake)
        self.focus(wake + timedelta(minutes=20), seconds=179)
        self.focus(wake + timedelta(minutes=30), kind='rest')
        self.focus(wake + timedelta(hours=14, minutes=59), seconds=240, status='interrupted')
        self.focus(wake + timedelta(hours=15))
        result = tasks.sleep_trends(self.cursor, self.day, self.day)
        self.assertEqual(len(result['days']), 1)
        row = result['days'][0]
        self.assertEqual((row['focus_seconds'], row['focus_count'], row['interrupted_count']), (420, 2, 1))
        self.assertEqual(result['summary']['focus_seconds'], 420)
        self.assertEqual(row['onset_minutes'], -10)
        self.assertIsNone(row['recovery_level'])

    def test_midnight_cutoff_missing_focus_and_missing_sleep(self):
        wake = self.sleep(self.day)
        self.sleep(self.day + timedelta(days=1), onset=20, name='next')
        self.focus(wake + timedelta(hours=16))
        self.focus(wake + timedelta(days=2))
        result = tasks.sleep_trends(self.cursor, self.day, self.day + timedelta(days=2))
        self.assertEqual(result['days'][1]['onset_minutes'], 20)
        self.assertEqual(result['summary']['paired_days'], 0)
        self.assertEqual(result['summary']['missing_sleep_dates'], [self.day + timedelta(days=2)])
        self.assertEqual(result['summary']['missing_focus_dates'], [self.day, self.day + timedelta(days=1)])
        self.assertIsNone(result['summary']['focus_seconds'])
        self.assertTrue(all(row['focus_count'] is None for row in result['days']))

    def test_paired_rank_correlations_across_midnight_and_minimum_sample(self):
        for i in range(8):
            wake = self.sleep(self.day + timedelta(days=i), seconds=25000 - 60*i,
                              onset=i*10 - 30, name=str(i))
            if i != 4:
                self.focus(wake, seconds=180 + 60*i)
        few = tasks.sleep_trends(self.cursor, self.day, self.day + timedelta(days=6))['summary']
        self.assertEqual(few['paired_days'], 6)
        self.assertIsNone(few['sleep_focus_spearman'])
        enough = tasks.sleep_trends(self.cursor, self.day, self.day + timedelta(days=7))['summary']
        self.assertEqual(enough['paired_days'], 7)
        self.assertEqual(enough['sleep_focus_spearman'], -1.0)
        self.assertEqual(enough['onset_focus_spearman'], 1.0)
        self.assertEqual(tasks.ranks([3, 5, 3, 1]), [2.5, 4, 2.5, 1])
        self.assertIsNone(tasks.spearman([dict(x=1, focus_seconds=i) for i in range(7)], 'x'))

    def test_default_window_and_reversed_dates(self):
        with patch.object(tasks, 'today', return_value=str(self.day)):
            result = tasks.sleep_trends(self.cursor)
        self.assertEqual(len(result['days']), 28)
        self.assertEqual(result['start'], self.day - timedelta(days=27))
        self.assertEqual(result['end'], self.day)
        with self.assertRaises(ValueError):
            tasks.sleep_trends(self.cursor, self.day, self.day - timedelta(days=1))


if __name__ == '__main__':
    unittest.main()
