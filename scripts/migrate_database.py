#!/usr/bin/env python3
"""Upgrade existing Dayflow tables and create missing sleep tables."""
import importlib.util
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
source = ROOT / 'skills/dayflow/scripts/tasks.py'
spec = importlib.util.spec_from_file_location('life_tasks', source)
skill = importlib.util.module_from_spec(spec)
spec.loader.exec_module(skill)

if __name__ == '__main__':
    connection = skill.connect()
    try:
        with connection.cursor() as cursor:
            added = skill.migrate_task_details(cursor)
            skill.apply_schema(cursor, ROOT / 'database/migrations/007_sleep.sql')
        connection.commit()
        print(f'Migration complete: {len(added)} columns added, sleep tables ready.')
    finally:
        connection.close()
