import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:life_assistant/data/mysql_repository.dart';
import 'package:life_assistant/data/sleep_repository.dart';
import 'package:life_assistant/models/task.dart';
import 'package:mysql_client_plus/exception.dart';
import 'package:mysql_client_plus/mysql_client_plus.dart';

const _channel = MethodChannel('life_assistant/sleep');
final _start = DateTime.utc(2026, 12, 31, 15, 0, 0, 123).millisecondsSinceEpoch;

Map<String, dynamic> _night(String id, int count) => {
  'id': id,
  'revision': 3,
  'startedAt': _start,
  'endedAt': _start + 13 * 3600000,
  'coveragePct': 97.4,
  'hrCoveragePct': 90.0,
  'reason': '晨醒',
  'sleepStart': _start + 600000,
  'wakeAt': _start + 8 * 3600000,
  'sleepSeconds': 26400,
  'awakeSeconds': 1800,
  'nightHr': 56.75,
  'valid': true,
  'model': 'wake-v1',
  'epochs': List.generate(
    count,
    (i) => {
      'startMs': _start + i * 30000,
      'accMean': .02,
      'accStd': .013,
      'accMax': .18,
      'hr': i == 0 ? null : 57.4,
      'hrStd': i == 0 ? null : 2.0,
      'worn': i == 0 ? null : true,
      'accCount': 300,
      'hrCount': i == 0 ? 0 : 4,
    },
  ),
  'stages': List.generate(count, (i) => i == 0 ? 'unknown' : 'sleep'),
  'confidence': List.generate(count, (i) => i == 0 ? null : .9),
  'recovery': {
    'level': 'watch',
    'baselineNights': 18,
    'flags': ['short'],
  },
};

class _Result implements IResultSet {
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _Statement implements PreparedStmt {
  _Statement(this.db, this.sql);
  final _Connection db;
  final String sql;
  bool closed = false;

  @override
  Future<IResultSet> execute(List<dynamic> params) async {
    expect(closed, isFalse);
    expect(params.length, '?'.allMatches(sql).length);
    db.batches.add(params);
    if (db.batches.length == db.failBatch) throw StateError('offline');
    return _Result();
  }

  @override
  Future<void> deallocate() async => closed = true;
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _Connection implements MySQLConnection {
  final statements = <_Statement>[];
  final batches = <List<dynamic>>[];
  final sessions = <Map<String, dynamic>>[];
  final recovery = <Map<String, dynamic>>[];
  int failBatch = -1, commits = 0;

  @override
  Future<void> connect({int timeoutMs = 10000}) async {}
  @override
  Future<void> close() async {}
  @override
  Future<T> transactional<T>(
    FutureOr<T> Function(MySQLConnection) callback,
  ) async {
    final result = await callback(this);
    commits++;
    return result;
  }

  @override
  Future<PreparedStmt> prepare(String sql, [bool iterable = false]) async {
    expect(sql, startsWith('INSERT INTO la_sleep_epochs'));
    expect(sql, contains('ON DUPLICATE KEY UPDATE stage=VALUES(stage)'));
    statements.add(_Statement(this, sql));
    return statements.last;
  }

  @override
  Future<IResultSet> execute(
    String sql, [
    Map<String, dynamic>? params,
    bool iterable = false,
    Duration? queryTimeout,
  ]) async {
    expect(sql, isNot(startsWith('DELETE')));
    if (sql.startsWith('INSERT INTO la_sleep_sessions')) sessions.add(params!);
    if (sql.startsWith('INSERT INTO la_sleep_recovery')) recovery.add(params!);
    return _Result();
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  late List<Map<String, dynamic>> queue;
  late SleepSync sync;
  late _Connection db;
  late int loads;
  setUp(() {
    loads = 0;
    db = _Connection();
    queue = [];
    messenger.setMockMethodCallHandler(_channel, (call) async {
      if (call.method == 'pending') return queue.firstOrNull;
      expect(call.method, 'ack');
      expect(call.arguments, {
        'id': queue.first['id'],
        'revision': queue.first['revision'],
      });
      queue.removeAt(0);
      return null;
    });
    sync = SleepSync(
      loadRepository: () async {
        loads++;
        return MySqlTaskRepository({
          'allowInsecureConnection': true,
        }, connectionFactory: () async => db);
      },
    );
  });
  tearDown(() => messenger.setMockMethodCallHandler(_channel, null));

  test('No pending nights means no database access', () async {
    await sync.flush();
    expect(loads, 0);
  });

  test(
    'One flush drains multiple nights, crossing a Shanghai year boundary',
    () async {
      final first = _night('first', 1560);
      queue.addAll([
        first,
        _night('interrupted', 0)..addAll({
          'endedAt': _start + 3600000,
          'wakeAt': null,
          'sleepStart': null,
          'valid': false,
          'recovery': null,
        }),
      ]);
      await Future.wait([sync.flush(), sync.flush()]);
      expect(queue, isEmpty);
      expect(loads, 1);
      expect(db.commits, 2);
      expect(db.sessions.first['wake'], '2026-12-31 23:00:00.123');
      expect(db.sessions.first['date'], '2027-01-01');
      expect(db.sessions.last['date'], '2027-01-01');
      expect(db.sessions.last['wake'], isNull);
      expect(jsonDecode(db.recovery.single['details']), first['recovery']);
      expect(db.statements, hasLength(2));
      expect(db.statements.every((s) => s.closed), isTrue);
      expect(db.batches, hasLength(7));
      expect(db.batches.first.take(12), [
        'first',
        _start,
        .02,
        .013,
        .18,
        null,
        null,
        null,
        300,
        0,
        'unknown',
        null,
      ]);
      expect(db.batches.last.length, 60 * 12);
      expect(db.batches.last[1], _start + 1500 * 30000);
    },
  );

  test('A partial upload remains queued and retries the whole night', () async {
    queue.add(_night('retry', 501));
    db.failBatch = 2;
    await expectLater(sync.flush(), throwsStateError);
    expect(db.commits, 0);
    expect(db.statements.single.closed, isTrue);
    expect(queue, hasLength(1));
    await sync.flush();
    expect(queue, isEmpty);
    expect(db.batches, hasLength(5));
    expect(db.commits, 1);
  });

  test('Mismatched classifications do not dequeue a night', () async {
    queue.add(_night('invalid', 2)..['stages'] = ['sleep']);
    await expectLater(sync.flush(), throwsFormatException);
    expect(queue, hasLength(1));
    expect(db.commits, 0);
  });

  // The runner creates and drops a throwaway loopback database with migration
  // 007. The application account needs only SELECT, INSERT and UPDATE.
  final port = int.tryParse(Platform.environment['SLEEP_TEST_PORT'] ?? '');
  final pin = Platform.environment['SLEEP_TEST_PIN'];
  final password = Platform.environment['SLEEP_TEST_PASS'];
  test(
    'MySQL 8 binary batch, retry and failed re-analysis rollback',
    () async {
      final repo = MySqlTaskRepository({
        'host': '127.0.0.1',
        'port': port,
        'user': 'sleep_test',
        'password': password,
        'database': 'dayflow_test',
        'certificateSha256': pin,
      });
      final id = newId();
      final live = SleepSync(loadRepository: () async => repo);
      final night = _night(id, 1560);
      final updated = _night(id, 1560)..['recovery'] = null;
      updated['stages'][1] = 'light';
      updated['confidence'][1] = .83;
      queue.addAll([night, night, updated]);
      await live.flush();
      expect(queue, isEmpty);
      final invalid = _night(id, 1560)..['model'] = 'broken';
      invalid['stages'][1559] = 'bad-stage';
      queue.add(invalid);
      await expectLater(
        live.flush(),
        throwsA(
          isA<MySQLServerException>().having(
            (error) => error.errorCode,
            'invalid stage in final batch',
            1265,
          ),
        ),
      );
      expect(queue, hasLength(1));
      await repo.transaction((tx) async {
        final result = await tx.execute(
          '''SELECT model, wake_date, level,
          (SELECT COUNT(*) FROM la_sleep_epochs WHERE session_id=:id) AS n,
          (SELECT COUNT(*) FROM la_sleep_epochs WHERE session_id=:id AND hr IS NULL) AS missing,
          (SELECT COUNT(*) FROM la_sleep_epochs WHERE session_id=:id AND stage='light' AND confidence=.83) AS updated,
          (SELECT MAX(start_ms) FROM la_sleep_epochs WHERE session_id=:id) AS last_ms
          FROM la_sleep_sessions JOIN la_sleep_recovery ON id=session_id WHERE id=:id''',
          {'id': id},
        );
        final row = result.rows.single.assoc();
        expect(row['model'], 'wake-v1');
        expect(row['wake_date'], '2027-01-01');
        expect(row['level'], 'watch');
        expect(row['n'], '1560');
        expect(row['missing'], '1');
        expect(row['updated'], '1');
        expect(row['last_ms'], (_start + 1559 * 30000).toString());
      });
    },
    tags: 'database',
    skip: port == null || password == null || pin == null,
  );
}
