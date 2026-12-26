#!/usr/bin/env python3
"""Dayflow task management and read-only focus and sleep queries for Hermes."""
import argparse
from datetime import date, datetime, timezone, timedelta
import hashlib
import json
from pathlib import Path
import re
import ssl
import statistics
import sys
import uuid

ROOT = Path(__file__).resolve().parents[1]
CHINA = timezone(timedelta(hours=8))
DETAIL_FIELDS = ('task_value', 'minimum_goal', 'completion_standard', 'start_action', 'estimated_minutes')


def apply_schema(cursor, path):
    """Execute the project's simple semicolon-separated DDL, one statement at a time."""
    schema = '\n'.join(line for line in path.read_text(encoding='utf-8').splitlines()
                       if not line.lstrip().startswith('--'))
    for statement in schema.split(';'):
        if statement.strip():
            cursor.execute(statement.strip())


def migrate_task_details(cursor):
    """Only add missing columns; never rewrite existing rows or snapshots."""
    added = []
    for table in ('la_task_templates', 'la_task_days'):
        cursor.execute('SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=%s', (table,))
        existing = {row['COLUMN_NAME'] for row in cursor.fetchall()}
        if not existing:
            raise ValueError(f'Missing table {table}; initialize the schema first')
        for field in DETAIL_FIELDS:
            if field not in existing:
                definition = 'SMALLINT UNSIGNED NULL' if field == 'estimated_minutes' else 'TEXT NULL'
                cursor.execute(f'ALTER TABLE {table} ADD COLUMN {field} {definition}')
                added.append(f'{table}.{field}')
        if 'steps' not in existing:
            cursor.execute(f'ALTER TABLE {table} ADD COLUMN steps LONGTEXT NULL')
            added.append(f'{table}.steps')
    if 'carried_from_date' not in existing:
        cursor.execute('ALTER TABLE la_task_days ADD COLUMN carried_from_date DATE NULL')
        added.append('la_task_days.carried_from_date')
    for table in ('la_task_templates', 'la_task_days', 'la_focus_sessions'):
        cursor.execute('SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=%s', (table,))
        columns = {row['COLUMN_NAME'] for row in cursor.fetchall()}
        if 'space' not in columns:
            cursor.execute(f"ALTER TABLE {table} ADD COLUMN space ENUM('life','work') NOT NULL DEFAULT 'life'")
            added.append(f'{table}.space')
    cursor.execute("SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='la_task_days'")
    columns = {row['COLUMN_NAME'] for row in cursor.fetchall()}
    if 'waiting' not in columns:
        cursor.execute('ALTER TABLE la_task_days ADD COLUMN waiting BOOLEAN NOT NULL DEFAULT FALSE')
        added.append('la_task_days.waiting')
    if 'step_progress' not in columns:
        cursor.execute('ALTER TABLE la_task_days ADD COLUMN step_progress LONGTEXT NULL')
        added.append('la_task_days.step_progress')
    return added


def stored_json(value, fallback):
    return fallback if value is None else json.loads(value) if isinstance(value, str) else value


def normalize_steps(value, existing=None):
    """Keep IDs stable through plain-text plan edits without importing progress."""
    if not isinstance(value, list) or len(value) > 20:
        raise ValueError('steps must be an array of at most 20 steps')
    previous = stored_json(existing, [])
    if not isinstance(previous, list):
        raise ValueError('Existing step definitions are invalid')
    reusable = {}
    for step in previous:
        reusable.setdefault(step['title'], []).append(step['id'])
    normalized, identities = [], set()
    for step in value:
        title = step if isinstance(step, str) else step.get('title') if isinstance(step, dict) else None
        if not isinstance(title, str) or not 1 <= len(title.strip()) <= 500:
            raise ValueError('Each step needs a title of 1–500 characters')
        title = title.strip()
        identity = step.get('id') if isinstance(step, dict) else None
        if identity is None:
            identity = next((item for item in reusable.get(title, []) if item not in identities), str(uuid.uuid4()))
        if not isinstance(identity, str) or re.fullmatch(r'[A-Za-z0-9_-]{1,64}', identity) is None:
            raise ValueError('Step IDs need 1–64 letters, digits, hyphens or underscores')
        if identity in identities:
            raise ValueError('Step IDs must be unique within a task')
        identities.add(identity)
        normalized.append({'id': identity, 'title': title})
    return normalized


def task_with_steps(row):
    result = dict(row)
    progress = stored_json(result.get('step_progress'), {})
    definitions = stored_json(result.get('steps'), [])
    if not isinstance(progress, dict) or not isinstance(definitions, list):
        raise ValueError('Stored task steps or progress are invalid')
    result['steps'] = [{**step, 'completed': progress.get(step['id']) is True} for step in definitions]
    result['step_progress'] = progress
    return result


def set_step_completed(cursor, task_id, step_id, completed=True):
    cursor.execute('SELECT steps, step_progress FROM la_task_days WHERE id=%s FOR UPDATE', (task_id,))
    row = cursor.fetchone()
    if row is None:
        raise ValueError('No task with this ID; list its date first')
    definitions = stored_json(row.get('steps'), [])
    if not isinstance(definitions, list) or not any(step.get('id') == step_id for step in definitions):
        raise ValueError('No step with this ID in the task')
    progress = stored_json(row.get('step_progress'), {})
    if not isinstance(progress, dict):
        raise ValueError('Stored step progress is invalid')
    progress[step_id] = bool(completed)
    cursor.execute('UPDATE la_task_days SET step_progress=%s WHERE id=%s',
                   (json.dumps(progress, ensure_ascii=False), task_id))
    return {'id': task_id, 'step_id': step_id, 'completed': bool(completed)}


def today():
    return datetime.now(CHINA).date().isoformat()


def calendar_day(value):
    day = date.fromisoformat(value)
    if day.isoformat() != value:
        raise ValueError('Expected YYYY-MM-DD')
    return day


def sleep_summary(row):
    result = dict(row)
    for key in ('started_at', 'ended_at', 'sleep_start', 'wake_at'):
        if result[key] is not None:
            result[key] = result[key].replace(tzinfo=timezone.utc).astimezone(CHINA).isoformat()
    result['valid'] = bool(result['valid'])
    return result


def sleep_sessions(cursor, day):
    cursor.execute('''SELECT * FROM la_sleep_sessions WHERE wake_date=%s
        ORDER BY started_at, id''', (day,))
    sessions = [sleep_summary(row) for row in cursor.fetchall()]
    if sessions:
        windows = {row['id']: {} for row in sessions}
        cursor.execute('''SELECT e.session_id, e.stage, COUNT(*) AS windows_count
            FROM la_sleep_epochs e JOIN la_sleep_sessions s ON s.id=e.session_id
            WHERE s.wake_date=%s AND e.start_ms>=UNIX_TIMESTAMP(s.sleep_start)*1000
              AND e.start_ms<UNIX_TIMESTAMP(s.wake_at)*1000
            GROUP BY e.session_id, e.stage''', (day,))
        for row in cursor.fetchall():
            windows[row['session_id']][row['stage']] = row['windows_count']
        for session in sessions:
            session['stage_windows'] = windows[session['id']]
    return sessions


def main_nights(cursor, start, end):
    """Use one valid main sleep per wake date, with an optional watch assessment."""
    cursor.execute('''SELECT s.id, s.wake_date, s.sleep_start, s.wake_at, s.sleep_seconds,
        s.awake_seconds, s.night_hr, r.level, r.baseline_nights, r.details
        FROM la_sleep_sessions s LEFT JOIN la_sleep_recovery r ON r.session_id=s.id
        WHERE s.valid=1 AND s.sleep_start IS NOT NULL AND s.wake_at IS NOT NULL
          AND s.wake_date BETWEEN %s AND %s
        ORDER BY s.wake_date, s.sleep_seconds DESC, s.started_at, s.id''', (start, end))
    nights = {}
    for row in cursor.fetchall():
        nights.setdefault(row['wake_date'], row)
    return nights


def recovery(cursor, day):
    night = main_nights(cursor, day, day).get(day)
    if not night or night['level'] is None:
        return None
    return {'wake_date': day, 'session_id': night['id'], 'level': night['level'],
            'baseline_nights': night['baseline_nights'], 'details': stored_json(night['details'], {})}


def utc_midnight(day):
    return datetime.combine(day, datetime.min.time(), CHINA).astimezone(timezone.utc).replace(tzinfo=None)


def focus_after_waking(cursor, start, end, nights):
    cursor.execute('''SELECT started_at, actual_seconds, status FROM la_focus_sessions
        WHERE kind='focus' AND actual_seconds>=180 AND started_at>=%s AND started_at<%s''',
        (utc_midnight(start), utc_midnight(end + timedelta(days=1))))
    totals = {}
    for row in cursor.fetchall():
        at = row['started_at']
        day = at.replace(tzinfo=timezone.utc).astimezone(CHINA).date()
        night = nights.get(day)
        following = nights.get(day + timedelta(days=1))
        if not night or at < night['wake_at'] or (following and at >= following['sleep_start']):
            continue
        entry = totals.setdefault(day, {'focus_seconds': 0, 'focus_count': 0, 'interrupted_count': 0})
        entry['focus_seconds'] += row['actual_seconds']
        entry['focus_count'] += 1
        entry['interrupted_count'] += int(row['status'] == 'interrupted')
    return totals


def ranks(values):
    """Assign tied observations their average rank for Spearman's rho."""
    ordered = sorted(range(len(values)), key=values.__getitem__)
    result = [0] * len(values)
    left = 0
    while left < len(values):
        right = left + 1
        while right < len(values) and values[ordered[right]] == values[ordered[left]]:
            right += 1
        for index in ordered[left:right]:
            result[index] = (left + 1 + right) / 2
        left = right
    return result


def spearman(rows, metric):
    x = [row[metric] for row in rows]
    y = [row['focus_seconds'] for row in rows]
    if len(x) < 7 or len(set(x)) < 2 or len(set(y)) < 2:
        return None
    return round(statistics.correlation(ranks(x), ranks(y)), 4)


def sleep_trends(cursor, start=None, end=None):
    end = end or date.fromisoformat(today())
    start = start or end - timedelta(days=27)
    if start > end:
        raise ValueError('The start date must not follow the end date')
    # Include the following night to stop counting at its onset on the final day.
    nights = main_nights(cursor, start, end + timedelta(days=1))
    focus = focus_after_waking(cursor, start, end, nights)
    days, missing_sleep, missing_focus = [], [], []
    for offset in range((end - start).days + 1):
        day = start + timedelta(days=offset)
        night = nights.get(day)
        entry = {'wake_date': day, 'sleep_seconds': None, 'onset_minutes': None,
                 'awake_seconds': None, 'night_hr': None, 'recovery_level': None,
                 'focus_seconds': None, 'focus_count': None, 'interrupted_count': None}
        days.append(entry)
        if not night:
            missing_sleep.append(day)
            continue
        onset = night['sleep_start'].replace(tzinfo=timezone.utc).astimezone(CHINA)
        entry.update(sleep_seconds=night['sleep_seconds'], awake_seconds=night['awake_seconds'],
                     night_hr=night['night_hr'], recovery_level=night['level'],
                     onset_minutes=(onset.hour * 60 + onset.minute + 720) % 1440 - 720)
        if day in focus:
            entry.update(focus[day])
        else:
            missing_focus.append(day)
    paired = [row for row in days if row['focus_seconds'] is not None]
    durations = [row['sleep_seconds'] for row in days if row['sleep_seconds'] is not None]
    summary = {'valid_nights': len(durations), 'missing_sleep_dates': missing_sleep,
               'mean_sleep_seconds': round(statistics.mean(durations)) if durations else None,
               'missing_focus_dates': missing_focus, 'paired_days': len(paired),
               'sleep_focus_spearman': spearman(paired, 'sleep_seconds'),
               'onset_focus_spearman': spearman(paired, 'onset_minutes')}
    for key in ('focus_seconds', 'focus_count', 'interrupted_count'):
        summary[key] = sum(row[key] for row in paired) if paired else None
    return {'start': start, 'end': end, 'summary': summary, 'days': days,
            'note': '专注时长仅反映有记录的行为，不能代替精力自评。相关性不能证明因果关系。'}


def connect():
    import pymysql
    config = json.loads((ROOT / 'connection.json').read_text())
    insecure = config.get('allowInsecureConnection', False)
    pin = config.get('certificateSha256')
    if type(insecure) is not bool:
        raise ValueError('allowInsecureConnection must be a boolean')
    if insecure:
        if pin is not None:
            raise ValueError('Remove certificateSha256 when allowInsecureConnection is true')
        transport = {'ssl_disabled': True}
    else:
        if not isinstance(pin, str) or not pin:
            raise ValueError('certificateSha256 is required for TLS')
        context = ssl.create_default_context(cafile=str(ROOT / 'mysql-server.pem'))
        context.check_hostname = False  # Identity is the pinned leaf certificate below.
        # MySQL-generated certificates may omit AKI. Keep chain/date verification.
        context.verify_flags &= ~ssl.VERIFY_X509_STRICT
        context.verify_flags |= ssl.VERIFY_X509_PARTIAL_CHAIN
        transport = {'ssl': context}
    connection = pymysql.connect(host=config['host'], port=config['port'], user=config['user'],
        password=config['password'], database=config['database'], charset='utf8mb4',
        cursorclass=pymysql.cursors.DictCursor, connect_timeout=8,
        read_timeout=8, write_timeout=8, autocommit=False, **transport)
    try:
        if not insecure:
            sock = connection._sock
            if (not isinstance(sock, ssl.SSLSocket) or
                    hashlib.sha256(sock.getpeercert(binary_form=True)).hexdigest() != pin):
                raise RuntimeError('Database certificate does not match the configured pin')
        with connection.cursor() as cursor:
            cursor.execute("SET time_zone = '+00:00'")
    except Exception:
        connection.close()
        raise
    return connection


def materialize(cursor, day):
    weekday = date.fromisoformat(day).isoweekday()
    cursor.execute('''INSERT IGNORE INTO la_task_days
        (id, template_id, task_date, title, content, tutorial,
         task_value, minimum_goal, completion_standard, start_action, estimated_minutes, sort_order, space, steps)
        SELECT CONCAT(id, ':', %s), id, %s, title, content, tutorial,
        task_value, minimum_goal, completion_standard, start_action, estimated_minutes, sort_order, space, steps
        FROM la_task_templates WHERE space = 'life' AND active = TRUE AND start_date <= %s
        AND ((recurrence = 'once' AND start_date = %s) OR recurrence = 'daily'
          OR (recurrence = 'weekly' AND FIND_IN_SET(%s, weekdays) > 0))''',
        (day, day, day, day, weekday))


def list_tasks(cursor, day):
    materialize(cursor, day)
    cursor.execute('''SELECT d.*, t.recurrence, t.weekdays FROM la_task_days d
        JOIN la_task_templates t ON d.template_id = t.id WHERE d.space = 'life' AND d.task_date = %s
        AND (%s < %s OR d.completed_at IS NOT NULL OR d.carried_from_date IS NOT NULL OR (t.active = TRUE AND t.start_date <= %s
          AND ((t.recurrence = 'once' AND t.start_date = %s) OR t.recurrence = 'daily'
            OR (t.recurrence = 'weekly' AND FIND_IN_SET(%s, t.weekdays) > 0))))
        ORDER BY d.completed_at IS NOT NULL, d.sort_order, d.id''',
        (day, day, today(), day, day, date.fromisoformat(day).isoweekday()))
    return [task_with_steps(row) for row in cursor.fetchall()] + work_tasks(cursor)


def work_tasks(cursor, completed=False):
    cursor.execute("""INSERT IGNORE INTO la_task_days
        (id, template_id, task_date, title, content, tutorial, task_value, minimum_goal,
         completion_standard, start_action, estimated_minutes, sort_order, space, steps)
        SELECT CONCAT(t.id, ':', t.start_date), t.id, t.start_date, t.title, t.content,
         t.tutorial, t.task_value, t.minimum_goal, t.completion_standard, t.start_action,
         t.estimated_minutes, t.sort_order, t.space, t.steps FROM la_task_templates t
        WHERE t.space='work' AND t.active=TRUE AND t.start_date <= %s
        AND NOT EXISTS (SELECT 1 FROM la_task_days d WHERE d.template_id=t.id AND d.space='work')""", (today(),))
    cursor.execute("""SELECT d.*, t.recurrence, t.weekdays FROM la_task_days d
        JOIN la_task_templates t ON t.id=d.template_id
        WHERE d.space='work' AND d.task_date <= %s
        AND (d.completed_at IS NOT NULL OR (t.active=TRUE AND NOT EXISTS
          (SELECT 1 FROM la_task_days newer WHERE newer.template_id=d.template_id
           AND newer.space='work' AND newer.task_date>d.task_date AND newer.task_date <= %s)))
        ORDER BY d.completed_at IS NOT NULL, d.waiting, d.sort_order, d.id""", (today(), today()))
    rows = cursor.fetchall()
    week = datetime.now(CHINA).date()
    start = datetime.combine(week - timedelta(days=week.weekday()), datetime.min.time(), CHINA).astimezone(timezone.utc).replace(tzinfo=None)
    end = start + timedelta(days=7)
    return [task_with_steps(r) for r in rows if (r['completed_at'] is not None if completed else
        r['completed_at'] is None or start <= r['completed_at'] < end)]



def put_task(cursor, payload, task_id=None):
    updating_steps = 'steps' in payload
    existing = None
    if task_id:
        cursor.execute('SELECT * FROM la_task_templates WHERE id = %s FOR UPDATE', (task_id,))
        existing = cursor.fetchone()
        if not existing:
            raise ValueError('No template with this ID')
        base = dict(existing)
        base['date'] = str(base['start_date'])
        base['weekdays'] = [int(x) for x in base['weekdays'].split(',') if x]
        base.update(payload)
        payload = base
    title = payload.get('title', '').strip()
    content = payload.get('content', '').strip()
    if not title or len(title) > 200 or not content:
        raise ValueError('A title (1–200 characters) and task content are required')
    day = payload.get('date', today())
    date.fromisoformat(day)
    repeat = payload.get('recurrence', 'once')
    weekdays = sorted(set(payload.get('weekdays', [])))
    if repeat not in ('once', 'daily', 'weekly') or any(type(x) is not int or x not in range(1, 8) for x in weekdays):
        raise ValueError('Invalid recurrence or weekdays')
    if repeat == 'weekly' and not weekdays:
        raise ValueError('Weekly tasks need weekdays (Monday=1 ... Sunday=7)')
    tutorial = (payload.get('tutorial') or '').strip() or None
    details = [(payload.get(field) or '').strip() or None for field in DETAIL_FIELDS[:-1]]
    estimate = payload.get('estimated_minutes')
    if estimate is not None and (type(estimate) is not int or not 1 <= estimate <= 1440):
        raise ValueError('estimated_minutes must be an integer between 1 and 1440, or null')
    details.append(estimate)
    task_id = task_id or str(uuid.uuid4())
    space = payload.get('space', 'life')
    if space not in ('life', 'work'): raise ValueError('space must be life or work')
    if space == 'work': repeat, weekdays = 'once', []
    order = int(payload.get('sort_order', 0))
    steps = (normalize_steps(payload['steps'], existing.get('steps') if existing else None)
             if updating_steps else stored_json(existing.get('steps'), []) if existing else [])
    encoded_steps = json.dumps(steps, ensure_ascii=False)
    cursor.execute('''INSERT INTO la_task_templates
        (id, title, content, tutorial, task_value, minimum_goal, completion_standard,
         start_action, estimated_minutes, recurrence, start_date, weekdays, sort_order, space, steps)
        VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s) ON DUPLICATE KEY UPDATE
        title=VALUES(title), content=VALUES(content), tutorial=VALUES(tutorial),
        task_value=VALUES(task_value), minimum_goal=VALUES(minimum_goal),
        completion_standard=VALUES(completion_standard), start_action=VALUES(start_action),
        estimated_minutes=VALUES(estimated_minutes), recurrence=VALUES(recurrence),
        start_date=VALUES(start_date), weekdays=VALUES(weekdays),
        sort_order=VALUES(sort_order), space=VALUES(space), steps=VALUES(steps)''',
        (task_id, title, content, tutorial, *details, repeat, day, ','.join(map(str, weekdays)), order, space, encoded_steps))
    cursor.execute("SELECT id FROM la_task_days WHERE template_id=%s AND space='work' AND task_date <= %s ORDER BY task_date DESC LIMIT 1", (task_id, today()))
    current_work = cursor.fetchone()
    steps_assignment = ', steps=%s' if updating_steps else ''
    cursor.execute('''UPDATE la_task_days SET title=%s, content=%s, tutorial=%s, sort_order=%s,
        task_value=%s, minimum_goal=%s, completion_standard=%s, start_action=%s, estimated_minutes=%s, space=%s'''
        + steps_assignment + ''' WHERE template_id=%s AND (task_date >= %s OR (space='work' AND id=%s)) AND completed_at IS NULL''',
        (title, content, tutorial, order, *details, space, *((encoded_steps,) if updating_steps else ()),
         task_id, today(), current_work['id'] if current_work else ''))
    return {'template_id': task_id, 'title': title, 'date': day, 'recurrence': repeat}


def carry_to_today(cursor, task_id):
    day = today()
    cursor.execute('SELECT * FROM la_task_days WHERE id=%s FOR UPDATE', (task_id,))
    source = cursor.fetchone()
    if not source or source['space'] == 'work' or source['completed_at'] is not None or str(source['task_date']) == day:
        raise ValueError('Only unfinished tasks from another date can be added to today')
    cursor.execute('''INSERT INTO la_task_days
        (id, template_id, task_date, carried_from_date, title, content, tutorial,
         task_value, minimum_goal, completion_standard, start_action, estimated_minutes, sort_order, space, steps, step_progress)
        SELECT CONCAT(template_id, ':', %s), template_id, %s, task_date,
          title, content, tutorial, task_value, minimum_goal, completion_standard,
          start_action, estimated_minutes, sort_order, space, steps, step_progress
        FROM la_task_days AS source_task WHERE id=%s
        ON DUPLICATE KEY UPDATE carried_from_date=IF(la_task_days.completed_at IS NULL,
          COALESCE(la_task_days.carried_from_date, VALUES(carried_from_date)), la_task_days.carried_from_date)''', (day, day, task_id))
    return {'id': f"{source['template_id']}:{day}", 'date': day, 'carried_from_date': str(source['task_date'])}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    commands.add_parser('init')
    listing = commands.add_parser('list'); listing.add_argument('--date', default=today()); listing.add_argument('--space', choices=['life','work'])
    put = commands.add_parser('put'); put.add_argument('--input', type=Path, required=True); put.add_argument('--id')
    complete = commands.add_parser('complete'); complete.add_argument('--id', required=True); complete.add_argument('--undo', action='store_true')
    waiting = commands.add_parser('waiting'); waiting.add_argument('--id', required=True); waiting.add_argument('--undo', action='store_true')
    step = commands.add_parser('step'); step.add_argument('--id', required=True); step.add_argument('--step', required=True); step.add_argument('--undo', action='store_true')
    commands.add_parser('work-history')
    carry = commands.add_parser('carry'); carry.add_argument('--id', required=True)
    archive = commands.add_parser('archive'); archive.add_argument('--id', required=True)
    history = commands.add_parser('history'); history.add_argument('--limit', type=int, default=30)
    sleep = commands.add_parser('sleep', help='Read sleep sessions by Shanghai wake date')
    sleep.add_argument('--date', type=calendar_day, required=True, metavar='YYYY-MM-DD')
    assessment = commands.add_parser('recovery', help='Read the main sleep recovery assessment')
    assessment.add_argument('--date', type=calendar_day, required=True, metavar='YYYY-MM-DD')
    trends = commands.add_parser('sleep-trends', help='Compare sleep and focus by Shanghai wake day')
    trends.add_argument('--start', type=calendar_day, metavar='YYYY-MM-DD')
    trends.add_argument('--end', type=calendar_day, metavar='YYYY-MM-DD')
    args = parser.parse_args()
    connection = connect()
    try:
        with connection.cursor() as cursor:
            if args.command == 'init':
                apply_schema(cursor, ROOT / 'references/schema.sql')
                added = migrate_task_details(cursor)
                output = {'schema': 'ready', 'added_columns': added}
            elif args.command == 'list': output = [row for row in list_tasks(cursor, args.date) if args.space is None or row['space'] == args.space]
            elif args.command == 'put': output = put_task(cursor, json.loads(args.input.read_text()), args.id)
            elif args.command == 'step': output = set_step_completed(cursor, args.id, args.step, not args.undo)
            elif args.command == 'work-history': output = work_tasks(cursor, completed=True)
            elif args.command == 'sleep': output = sleep_sessions(cursor, args.date)
            elif args.command == 'recovery': output = recovery(cursor, args.date)
            elif args.command == 'sleep-trends': output = sleep_trends(cursor, args.start, args.end)
            elif args.command == 'waiting':
                cursor.execute("UPDATE la_task_days SET waiting=%s WHERE id=%s AND space='work' AND completed_at IS NULL", (not args.undo, args.id))
                cursor.execute("SELECT id, waiting FROM la_task_days WHERE id=%s AND space='work' AND completed_at IS NULL", (args.id,))
                output = cursor.fetchone()
                if output is None: raise ValueError('No unfinished work task with this ID')
            elif args.command == 'carry': output = carry_to_today(cursor, args.id)
            elif args.command == 'complete':
                cursor.execute('UPDATE la_task_days SET completed_at=%s WHERE id=%s',
                    (None if args.undo else datetime.now(timezone.utc).replace(tzinfo=None), args.id))
                if not cursor.rowcount:
                    cursor.execute('SELECT id FROM la_task_days WHERE id=%s', (args.id,))
                    if not cursor.fetchone(): raise ValueError('No daily task with this ID; list its date first')
                output = {'id': args.id, 'completed': not args.undo}
            elif args.command == 'archive':
                cursor.execute('UPDATE la_task_templates SET active=FALSE WHERE id=%s', (args.id,))
                if not cursor.rowcount:
                    cursor.execute('SELECT id FROM la_task_templates WHERE id=%s', (args.id,))
                    if not cursor.fetchone(): raise ValueError('No template with this ID')
                output = {'template_id': args.id, 'active': False}
            else:
                cursor.execute('SELECT * FROM la_focus_sessions ORDER BY started_at DESC LIMIT %s',
                    (max(1, min(args.limit, 200)),))
                output = cursor.fetchall()
        connection.commit()
        print(json.dumps(output, ensure_ascii=False, default=str, indent=2))
    except Exception:
        connection.rollback()
        raise
    finally: connection.close()


if __name__ == '__main__':
    try: main()
    except Exception as error:
        print(f'Operation failed: {error}', file=sys.stderr)
        sys.exit(1)
