import 'dart:convert';
import 'dart:math';

import 'package:flutter/services.dart';
import 'package:mysql_client_plus/mysql_client_plus.dart';

import '../models/task.dart';
import 'mysql_repository.dart';

/// The watch keeps each night queued until its complete transaction commits.
class SleepSync {
  SleepSync({
    this.channel = const MethodChannel('life_assistant/sleep'),
    this.loadRepository = MySqlTaskRepository.load,
  });

  final MethodChannel channel;
  final Future<MySqlTaskRepository> Function() loadRepository;
  MySqlTaskRepository? _repository;
  Future<void>? _active;

  Future<void> flush() => _active ??= _drain().whenComplete(() {
    _active = null;
  });

  Future<void> _drain() async {
    while (true) {
      final night = await channel.invokeMapMethod<String, dynamic>('pending');
      if (night == null) return;
      // A separate connection queue keeps bulk uploads off the task queue.
      final db = _repository ??= await loadRepository();
      await db.transaction((tx) => _writeNight(tx, night));
      await channel.invokeMethod<void>('ack', {
        'id': night['id'],
        'revision': night['revision'],
      });
    }
  }
}

DateTime _utc(int milliseconds) =>
    DateTime.fromMillisecondsSinceEpoch(milliseconds, isUtc: true);

Future<void> _writeNight(MySQLConnection tx, Map<String, dynamic> night) async {
  final id = night['id'] as String;
  final ended = _utc(night['endedAt']);
  final wake = night['wakeAt'] as int?;
  final onset = night['sleepStart'] as int?;
  await tx.execute(
    '''INSERT INTO la_sleep_sessions
    (id, started_at, ended_at, wake_date, coverage_pct, hr_coverage_pct, reason,
     sleep_start, wake_at, sleep_seconds, awake_seconds, night_hr, valid, model)
    VALUES (:id, :start, :end, :date, :coverage, :hrCoverage, :reason,
     :onset, :wake, :sleep, :awake, :hr, :valid, :model)
    ON DUPLICATE KEY UPDATE started_at=VALUES(started_at), ended_at=VALUES(ended_at),
     wake_date=VALUES(wake_date), coverage_pct=VALUES(coverage_pct),
     hr_coverage_pct=VALUES(hr_coverage_pct), reason=VALUES(reason),
     sleep_start=VALUES(sleep_start), wake_at=VALUES(wake_at),
     sleep_seconds=VALUES(sleep_seconds), awake_seconds=VALUES(awake_seconds),
     night_hr=VALUES(night_hr), valid=VALUES(valid), model=VALUES(model)''',
    {
      'id': id,
      'start': sqlTime(_utc(night['startedAt'])),
      'end': sqlTime(ended),
      'date': dayKey(chinaNow(wake == null ? ended : _utc(wake))),
      'coverage': night['coveragePct'],
      'hrCoverage': night['hrCoveragePct'],
      'reason': night['reason'],
      'onset': onset == null ? null : sqlTime(_utc(onset)),
      'wake': wake == null ? null : sqlTime(_utc(wake)),
      'sleep': night['sleepSeconds'],
      'awake': night['awakeSeconds'],
      'hr': night['nightHr'],
      'valid': night['valid'],
      'model': night['model'],
    },
  );

  await _writeEpochs(
    tx,
    id,
    night['epochs'],
    night['stages'],
    night['confidence'],
  );
  final recovery = night['recovery'] as Map?;
  if (recovery != null) {
    await tx.execute(
      '''INSERT INTO la_sleep_recovery
      (session_id, level, baseline_nights, details) VALUES (:id, :level, :nights, :details)
      ON DUPLICATE KEY UPDATE level=VALUES(level), baseline_nights=VALUES(baseline_nights),
      details=VALUES(details)''',
      {
        'id': id,
        'level': recovery['level'],
        'nights': recovery['baselineNights'],
        'details': jsonEncode(recovery),
      },
    );
  }
}

Future<void> _writeEpochs(
  MySQLConnection tx,
  String id,
  List<dynamic> epochs,
  List<dynamic> stages,
  List<dynamic> confidence,
) async {
  if (epochs.length != stages.length || epochs.length != confidence.length) {
    throw const FormatException('睡眠分期与采样窗口数量不一致');
  }
  // Reuse a binary prepared statement for full batches and one for the tail.
  // Text parameter substitution in mysql_client_plus repeatedly copies the SQL.
  const batchSize = 250;
  const row = '(?,?,?,?,?,?,?,?,?,?,?,?)';
  const insert = '''INSERT INTO la_sleep_epochs
    (session_id, start_ms, acc_mean, acc_std, acc_max, hr, hr_std, worn,
     acc_count, hr_count, stage, confidence) VALUES ''';
  // Completed windows are immutable. Re-analysis only changes the predictions.
  const update = ''' ON DUPLICATE KEY UPDATE stage=VALUES(stage),
    confidence=VALUES(confidence)''';
  final statements = <int, PreparedStmt>{};
  try {
    for (var start = 0; start < epochs.length; start += batchSize) {
      final size = min(batchSize, epochs.length - start);
      final statement = statements[size] ??= await tx.prepare(
        insert + List.filled(size, row).join(',') + update,
      );
      final values = <Object?>[];
      for (var i = start; i < start + size; i++) {
        final epoch = epochs[i] as Map;
        values.addAll([
          id,
          epoch['startMs'],
          epoch['accMean'],
          epoch['accStd'],
          epoch['accMax'],
          epoch['hr'],
          epoch['hrStd'],
          epoch['worn'],
          epoch['accCount'],
          epoch['hrCount'],
          stages[i],
          confidence[i],
        ]);
      }
      await statement.execute(values);
    }
  } finally {
    for (final statement in statements.values) {
      await statement.deallocate();
    }
  }
}
